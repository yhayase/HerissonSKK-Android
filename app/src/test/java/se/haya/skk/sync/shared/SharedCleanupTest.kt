package se.haya.skk.sync.shared

import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import se.haya.skk.core.sync.checkpoint.CheckpointMetadata
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.checkpoint.SharedCheckpoint
import se.haya.skk.core.sync.shared.*
import se.haya.skk.core.sync.shared.SharedStore.Creation
import se.haya.skk.core.sync.shared.SharedStore.Read
import se.haya.skk.sync.drive.DriveCrypto
import se.haya.skk.sync.drive.DriveKeyException

class SharedCleanupTest {
    @get:Rule val temporary = TemporaryFolder()
    private val data = mutableMapOf<String, ByteArray>()
    private val drive = object : SharedObjectTransport {
        var serial = 0
        val names = mutableMapOf<String, String>()
        override fun generateId() = "id${++serial}"
        override fun requireNoLegacyFiles() = Unit
        override fun list(name: String) = names.filterValues { it == name }.keys.asSequence()
        override fun read(id: String, maxBytes: Int) = data[id]?.also { require(it.size <= maxBytes) }
        override fun create(id: String, name: String, ciphertext: ByteArray): Creation {
            names[id] = name
            check(data.put(id, ciphertext) == null)
            return Creation.CREATED
        }
    }
    private val key = DriveCrypto.recoveryKey(null, DriveCrypto.generate())
    private fun client() = EncryptedSharedStore(drive, "group", key)
    private val store = client()
    private fun time(days: Long) = SharedTime(days * 86_400_000L) { 0L }

    private fun VerifiedManifest.applyChange(proposalId: String, change: SharedChange): VerifiedManifest {
        val proposal = requireNotNull(propose("A", proposalId, drive.generateId(), time(0), change))
        return (store.publish(proposal, store.prepare(proposal.candidate)) as PublicationResult.Confirmed).value
    }

    private fun compactTwice(replaceBase: Boolean = false): Pair<VerifiedManifest, VerifiedManifest> {
        val id = drive.generateId()
        val files = store.files(null, id)
        val builder = SharedCheckpoint(temporary.newFolder(), files)
        val metadata = CheckpointMetadata(0, emptyMap())
        val base = builder.build(metadata, sequenceOf(Setting("固定", "a".repeat(4096))))
        val first = builder.update(base, metadata, sequenceOf(Setting("変更", "0")))
        val initial = SharedManifest.initial("group", id, drive.generateId(), "A", "端末", files.writeIndex(first))
        val root = (store.bootstrap(initial, store.prepare(initial)) as Read.Found).value
        var head = root.applyChange("reserve", SharedChange.Reserve(setOf(initial.checkpoint.file.id)))
        for (i in 1L..2L) {
            val writer = store.files(head, "compact$i")
            val parent = store.readIndex(head.manifest.checkpoint.file)
            val checkpoint = SharedCheckpoint(temporary.newFolder(), writer)
            val next = CheckpointMetadata(i, mapOf("A" to i))
            val published = if (replaceBase && i == 2L) {
                checkpoint.build(next, sequenceOf(Setting("固定", "b".repeat(4096)), Setting("変更", "2")))
            } else {
                checkpoint.update(parent, next, sequenceOf(Setting("変更", i.toString()))).also {
                    assertTrue(it.chunkIds.containsAll(base.chunkIds))
                }
            }
            head = head.applyChange("compact$i", SharedChange.Publish(writer.writeIndex(published), i - 1, i..i, direct = true))
        }
        return root to head
    }

    @Test fun authenticatedIntermediateWithDifferentRootStopsCleanupEvenAfterReturningToOriginalRoot() {
        val (root, originalHead) = compactTwice()
        fun read(id: String) = (store.read(id) as Read.Found).value
        // 同じ長さの ASCII フィールドだけ差し替え、再認証した管理情報を読み戻します。
        fun rewrite(manifest: SharedManifest, from: String, to: String): VerifiedManifest {
            require(from.length == to.length)
            val encoded = SharedManifestCodec.encode(manifest).toString(Charsets.ISO_8859_1)
            val changed = SharedManifestCodec.decode(encoded.replaceFirst(from, to).toByteArray(Charsets.ISO_8859_1))
            data[manifest.id] = store.prepare(changed)
            return read(manifest.id)
        }
        val anchor = read(root.manifest.nextId)
        val originalMiddle = read(anchor.manifest.nextId)
        val rootId = root.manifest.rootId
        val middle = rewrite(originalMiddle.manifest, rootId, "B".repeat(rootId.length))
        val head = rewrite(originalHead.manifest, originalMiddle.digest, middle.digest)
        assertEquals(rootId, anchor.manifest.rootId)
        assertNotEquals(rootId, middle.manifest.rootId)
        assertEquals(rootId, head.manifest.rootId)
        assertEquals(anchor.digest, middle.manifest.parentDigest)
        assertEquals(middle.digest, head.manifest.parentDigest)
        assertEquals(Read.Found(head), store.latest(head))
        for (start in listOf(anchor, middle)) {
            assertThrows(IllegalArgumentException::class.java) {
                SharedCleanup(store).plan(start, head, time(7), root.manifest.checkpoint.file.id)
            }
        }
    }

    @Test fun reservedRetiredIndexAloneProtectsSharedBase() {
        val (root, second) = compactTwice(replaceBase = true)
        val old = root.manifest.checkpoint.file
        val reserved = requireNotNull(second.manifest.previous).file
        val waiting = second.applyChange("reserveSecond", SharedChange.Reserve(setOf(reserved.id)))
        val writer = store.files(waiting, "compact3")
        val latest = SharedCheckpoint(temporary.newFolder(), writer).update(
            store.readIndex(waiting.manifest.checkpoint.file), CheckpointMetadata(3, mapOf("A" to 3L)),
            sequenceOf(Setting("変更", "3")),
        )
        val head = waiting.applyChange("compact3", SharedChange.Publish(writer.writeIndex(latest), 2, 3L..3L, direct = true))
        val partition = store.readIndex(old).partitions.single()
        val shared = partition.base.single().id
        assertTrue(shared in store.readIndex(reserved).chunkIds)
        assertFalse(shared in store.readIndex(requireNotNull(head.manifest.previous).file).chunkIds)
        assertFalse(shared in latest.chunkIds)
        assertEquals(setOf(old.id, reserved.id), head.manifest.retiring.keys)
        assertEquals(setOf(old.id), head.manifest.deletable(time(1)))
        assertEquals(listOf(partition.overlay.single().id, old.id), SharedCleanup(store).plan(root, head, time(1), old.id))
    }

    @Test fun onlyExclusiveOverlayThenIndexAfterReservationAndConfirmedRestart() {
        val (root, head) = compactTwice()
        val old = root.manifest.checkpoint.file
        val overlay = store.readIndex(old).partitions.single().overlay.single().id
        val cleanup = SharedCleanup(store)
        assertThrows(IllegalArgumentException::class.java) { cleanup.plan(root, head, time(6), old.id) }
        assertEquals(listOf(overlay, old.id), cleanup.plan(root, head, time(7), old.id))
        data.remove(overlay)
        assertThrows(IOException::class.java) { cleanup.plan(root, head, time(7), old.id) }
        val restarted = client()
        assertEquals(listOf(old.id), SharedCleanup(restarted).plan(root, head, time(7), old.id, listOf(overlay)))
        data.remove(old.id)
        for (ref in listOf(head.manifest.checkpoint, requireNotNull(head.manifest.previous))) {
            val rows = mutableListOf<Any>()
            SharedCheckpoint(temporary.newFolder(), restarted.reader).read(restarted.readIndex(ref.file)) { rows.add(it) }
            assertTrue(Setting("変更", ref.position.toString()) in rows)
            assertTrue(Setting("固定", "a".repeat(4096)) in rows)
        }
    }

    @Test fun retiredDeltaRequiresKnownPublicationAndFullGracePeriod() {
        val (root, compacted) = compactTwice()
        val delta = store.files(compacted, "delta").writeDelta(byteArrayOf(1))
        val published = compacted.applyChange("delta", SharedChange.Publish(delta, 2, 3L..3L))
        val files = store.files(published, "compact3")
        val index = SharedCheckpoint(temporary.newFolder(), files).update(
            store.readIndex(published.manifest.checkpoint.file), CheckpointMetadata(3, mapOf("A" to 3L)),
            sequenceOf(Setting("変更", "3")),
        )
        val head = published.applyChange("compact3", SharedChange.Compact(files.writeIndex(index)))
            .applyChange("ack", SharedChange.Applied(3))
            .applyChange("retire", SharedChange.Retire)
        val cleanup = SharedCleanup(store)
        for (time in listOf(SharedTime(86_400_000L) { null }, SharedTime(86_399_999L) { 0L })) {
            assertThrows(IllegalArgumentException::class.java) { cleanup.plan(root, head, time, delta.id) }
        }
        assertEquals(listOf(delta.id), cleanup.plan(root, head, time(1), delta.id))
        assertThrows(IllegalArgumentException::class.java) { cleanup.plan(compacted, head, time(1), delta.id) }
    }

    @Test fun missingProofUnknownFilesAndBrokenRequiredChunksStopCleanup() {
        val (root, head) = compactTwice()
        val old = root.manifest.checkpoint.file.id
        val orphan = store.files(head, "loser").writeDelta(byteArrayOf(1))
        val cleanup = SharedCleanup(store)
        for (id in listOf(root.manifest.id, head.manifest.id, orphan.id, head.manifest.checkpoint.file.id)) {
            assertThrows(IllegalArgumentException::class.java) { cleanup.plan(root, head, time(8), id) }
        }
        assertThrows(IllegalArgumentException::class.java) { cleanup.plan(root, head, time(8), old, listOf(orphan.id)) }
        assertThrows(IllegalArgumentException::class.java) { cleanup.plan(head, head, time(8), old) }
        val previous = requireNotNull(head.manifest.previous)
        val chunk = store.readIndex(previous.file).partitions.single().overlay.single().id
        val bytes = requireNotNull(data.remove(chunk))
        assertThrows(IOException::class.java) { cleanup.plan(root, head, time(8), old) }
        data[chunk] = data.getValue(old)
        assertThrows(DriveKeyException::class.java) { cleanup.plan(root, head, time(8), old) }
        data[chunk] = bytes
        data.remove(old)
        assertThrows(IOException::class.java) { cleanup.plan(root, head, time(8), old) }
    }
}
