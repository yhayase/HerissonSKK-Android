package se.haya.skk.sync.shared

import java.io.EOFException
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.sync.checkpoint.*
import se.haya.skk.core.sync.shared.*
import se.haya.skk.core.sync.shared.PublicationResult.*
import se.haya.skk.core.sync.shared.SharedChange.*
import se.haya.skk.core.sync.shared.SharedStore.Creation
import se.haya.skk.core.sync.shared.SharedStore.Read
import se.haya.skk.sync.drive.DriveCrypto
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.drive.DriveKeyException

class EncryptedSharedStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val drive = Fake()
    private val key = DriveCrypto.recoveryKey(null, DriveCrypto.generate())
    private fun client() = EncryptedSharedStore(drive, "privateGroup", key)
    private val first = client()
    private val now = SharedTime(0) { 0L }
    private val word = CheckpointRow.Word(Candidate("personal", "かな", 1, "仮名", null, null))
    private val large = CheckpointRow.Setting("秘密", "あ".repeat(2048))

    private fun bootstrap(): VerifiedManifest {
        val id = drive.generateId()
        val files = first.files(null, id)
        val checkpoint = SharedCheckpoint(temporary.newFolder(), files)
        val index = checkpoint.build(CheckpointMetadata(0, emptyMap()), sequenceOf(word, large))
        val initial = SharedManifest.initial("privateGroup", id, drive.generateId(), "A", "端末A", files.writeIndex(index))
        return (first.bootstrap(initial, first.prepare(initial)) as Read.Found).value
    }

    private fun VerifiedManifest.proposal(
        action: SharedChange, actor: String = "A", proposalId: String = drive.generateId(), time: SharedTime = now,
    ) = requireNotNull(propose(actor, proposalId, drive.generateId(), time, action))

    private fun EncryptedSharedStore.confirm(proposal: SharedProposal) =
        (publish(proposal, prepare(proposal.candidate)) as Confirmed).value

    @Test fun coldDiscoveryAndUnchangedPollDoNotFetchDictionaryBodies() {
        val root = bootstrap()
        val joined = first.confirm(root.proposal(Join("端末B", 0), "B"))
        val second = client()
        drive.reads.clear()
        assertEquals(Read.Found(joined), second.latest())
        assertEquals(setOf(root.manifest.id, joined.manifest.id, joined.manifest.nextId), drive.reads.toSet())
        drive.reads.clear()
        assertEquals(Read.Found(joined), second.latest(joined))
        assertEquals(listOf(joined.manifest.nextId), drive.reads)
        assertEquals(3, drive.names.values.toSet().size)
        for (privateValue in listOf("privateGroup", "端末A", "仮名", "秘密", root.digest)) {
            assertFalse(drive.names.values.any { privateValue in it })
            assertFalse(drive.data.values.any { privateValue in it.decodeToString() })
        }
        drive.hidden = joined.manifest.id
        assertEquals(Read.Found(joined), second.latest())
        drive.legacy = true
        assertSame(Read.Invalid, second.latest())
        assertThrows(DriveDataException::class.java) { second.files(joined, "blocked") }
    }

    @Test fun competingClientsAndLostResponseReconcileByExactSlotAfterRestart() {
        val root = bootstrap()
        val second = client()
        val winner = root.proposal(Join("端末B", 0), "B")
        val other = root.proposal(Join("端末C", 0), "C")
        drive.beforeCreate = { second.confirm(winner) }
        val conflict = first.publish(other, first.prepare(other.candidate)) as Superseded
        assertEquals(winner.candidate, conflict.winner.manifest)
        assertEquals(1, drive.conflicts)
        val parent = conflict.winner
        val payload = "履歴消去".encodeToByteArray()
        val file = first.files(parent, "p1").writeDelta(payload)
        val change = parent.proposal(Publish(file, 0, 1L..1L), proposalId = "p1")
        val saved = first.prepare(change.candidate)
        drive.dropResponse = true
        assertSame(Pending, first.publish(change, saved))
        val writes = drive.creates
        val restored = client()
        val confirmed = restored.publish(change, saved) as Confirmed
        assertEquals(change.candidate, confirmed.value.manifest)
        assertEquals(writes, drive.creates)
        assertArrayEquals(payload, restored.readDelta(file))
        assertEquals(Read.Found(confirmed.value), second.latest(root))
        assertEquals(conflict, first.publish(other, first.prepare(other.candidate)))
        assertEquals(writes, drive.creates)
    }

    @Test fun directCheckpointPreservesTombstoneClearGenerationAndReusableBaseAcrossClients() {
        val root = bootstrap()
        val previous = first.readIndex(root.manifest.checkpoint.file)
        val files = first.files(root, "replace")
        val deleted = word.copy(generation = 1, deleted = true)
        val updated = SharedCheckpoint(temporary.newFolder(), files).update(
            previous, CheckpointMetadata(1, mapOf("A" to 3), historyGeneration = 1), sequenceOf(deleted),
        )
        assertEquals(previous.chunkIds, previous.chunkIds.intersect(updated.chunkIds))
        assertEquals(1, updated.newChunksSince(previous).size)
        val change = root.proposal(Publish(files.writeIndex(updated), 0, 1L..3L, direct = true), proposalId = "replace")
        first.confirm(change)
        val other = client()
        val head = (other.latest() as Read.Found).value.manifest
        val index = other.readIndex(head.checkpoint.file)
        assertEquals(1, index.metadata.historyGeneration)
        assertEquals(previous, other.readIndex(checkNotNull(head.previous).file))
        val reader = SharedCheckpoint(temporary.newFolder(), other.reader)
        repeat(2) {
            val rows = buildList { reader.read(index) { add(it) } }
            assertEquals(setOf(large, deleted), rows.toSet())
            assertEquals(2, rows.size)
        }
    }

    @Test fun refusesWrongOriginAndUnverifiedGoneDataDuringRetirement() {
        val root = bootstrap()
        val file = first.files(root, "publish").writeDelta(byteArrayOf(7))
        val action = Publish(file, 0, 1L..1L)
        val wrong = root.proposal(action, proposalId = "wrong")
        assertSame(Stopped, first.publish(wrong, first.prepare(wrong.candidate)))
        val published = first.confirm(root.proposal(action, proposalId = "publish"))
        val old = first.readIndex(root.manifest.checkpoint.file)
        val files = first.files(published, "integrate")
        val checkpoint = old.copy(metadata = CheckpointMetadata(1, mapOf("A" to 1)))
        val compacted = first.confirm(published.proposal(Compact(files.writeIndex(checkpoint)), proposalId = "integrate"))
        val applied = first.confirm(compacted.proposal(Applied(1)))
        val retire = applied.proposal(Retire)
        val chunk = old.chunks.single().id
        val original = drive.data.getValue(chunk)
        drive.data[chunk] = original.copyOf(original.size - 1)
        assertSame(Stopped, first.publish(retire, first.prepare(retire.candidate)))
        drive.data[chunk] = original
        val retired = first.confirm(retire)
        val deletion = retired.proposal(Deleted(setOf(file.id)), time = SharedTime(86_400_000L) { 0L })
        drive.data.remove(file.id)
        assertSame(Stopped, first.publish(deletion, first.prepare(deletion.candidate)))
        assertEquals(Read.Found(retired), client().latest())
    }

    @Test fun rejectsSwappedObjectsWrongKeysTruncationAndForkedRoots() {
        val root = bootstrap()
        val file = root.manifest.checkpoint.file
        val chunk = first.readIndex(file).chunks.single()
        assertThrows(DriveKeyException::class.java) { first.reader.open(ChunkKind.OVERLAY, chunk.id) }
        assertThrows(IllegalArgumentException::class.java) { first.readIndex(file.copy(digest = "f".repeat(64))) }
        assertThrows(IllegalArgumentException::class.java) { first.readIndex(file.copy(bytes = file.bytes + 1)) }
        assertSame(Read.Invalid, EncryptedSharedStore(drive, "other", key).latest())
        val wrongKey = DriveCrypto.recoveryKey(null, DriveCrypto.generate())
        assertSame(Read.Invalid, EncryptedSharedStore(drive, "privateGroup", wrongKey).latest())
        val original = drive.data.getValue(root.manifest.id)
        drive.data[root.manifest.nextId] = original
        assertSame(Read.Invalid, first.latest(root))
        drive.data.remove(root.manifest.nextId)
        drive.data[root.manifest.id] = original.copyOf(original.size - 1)
        assertSame(Read.Invalid, client().latest())
        drive.data[root.manifest.id] = original
        val fork = SharedManifest.initial("privateGroup", "otherRoot", "otherNext", "X", "別端末", file)
        drive.create(fork.id, drive.names.getValue(root.manifest.id), first.prepare(fork))
        assertSame(Read.Invalid, client().latest())
        assertSame(Read.Invalid, first.latest(root))
        val proposal = root.proposal(Join("別端末", 0), "B")
        assertSame(Stopped, first.publish(proposal, first.prepare(proposal.candidate)))
        assertFalse(drive.data.containsKey(root.manifest.nextId))
    }

    @Test fun cachedDescendantRejectsASingleDifferentRootEvenWhenItsOwnRootIsHidden() {
        val root = bootstrap()
        val join = root.proposal(Join("端末B", 0), "B")
        val joined = first.confirm(join)
        val second = client()
        val head = (second.latest() as Read.Found).value
        val change = head.proposal(Join("端末C", 0), "C")
        val saved = second.prepare(change.candidate)
        val fork = SharedManifest.initial("privateGroup", "different", "forkNext", "X", "別端末",
            root.manifest.checkpoint.file)
        drive.create(fork.id, drive.names.getValue(root.manifest.id), first.prepare(fork))
        drive.hidden = root.manifest.id
        val writes = drive.creates
        assertSame(Read.Invalid, second.latest(head))
        assertSame(Read.Invalid, client().latest())
        assertThrows(IllegalArgumentException::class.java) { second.files(head, "blocked") }
        assertSame(Stopped, second.publish(change, saved))
        assertSame(Stopped, second.publish(join, second.prepare(join.candidate)))
        assertEquals(writes, drive.creates)
        drive.hidden = fork.id
        assertEquals(Read.Found(joined), second.latest(head))
        assertEquals(change.candidate, (second.publish(change, saved) as Confirmed).value.manifest)
    }

    @Test fun transportEofDuringReadbackRemainsPendingButTruncatedAuthenticatedManifestStops() {
        val root = bootstrap()
        val change = root.proposal(Join("端末B", 0), "B")
        val saved = first.prepare(change.candidate)
        drive.beforeCreate = { drive.readError = EOFException() }
        assertSame(Pending, first.publish(change, saved))
        val writes = drive.creates
        val second = client()
        assertEquals(change.candidate, (second.publish(change, saved) as Confirmed).value.manifest)
        assertEquals(writes, drive.creates)
        val id = change.candidate.id
        val aad = label(root.manifest.group, "manifest", id)
        val bytes = DriveCrypto.unseal(key, aad, saved)
        drive.data[id] = DriveCrypto.seal(key, aad, bytes.copyOf(bytes.size - 1))
        assertSame(Read.Invalid, second.read(id))
        assertSame(Stopped, second.publish(change, saved))
        assertEquals(writes, drive.creates)
    }

    @Test fun concurrentInitialGroupsCannotBeConfirmedByAStaleListing() {
        val id = drive.generateId()
        val files = first.files(null, id)
        val empty = CheckpointIndex(CheckpointMetadata(0, emptyMap()), emptyList())
        val initial = SharedManifest.initial("privateGroup", id, drive.generateId(), "A", "端末A", files.writeIndex(empty))
        drive.beforeCreate = {
            bootstrap()
            drive.hidden = id
        }
        assertSame(Read.Invalid, first.bootstrap(initial, first.prepare(initial)))
        drive.hidden = null
        assertSame(Read.Invalid, first.latest())
    }

    @Test fun abortedCreateRetriesSameBytesAndRefusesAnotherParent() {
        val root = bootstrap()
        val proposal = root.proposal(Join("端末B", 0), "B")
        val ciphertext = first.prepare(proposal.candidate)
        drive.rejectAttempt = true
        assertSame(Pending, first.publish(proposal, ciphertext))
        val second = client()
        val head = (second.publish(proposal, ciphertext) as Confirmed).value
        assertArrayEquals(drive.rejected, drive.data[head.manifest.id])
        val staleFile = first.files(root, "same").writeDelta(byteArrayOf(1))
        val stale = head.proposal(Publish(staleFile, 0, 1L..1L), proposalId = "same")
        assertSame(Stopped, second.publish(stale, second.prepare(stale.candidate)))
        assertEquals(Read.Found(head), second.latest())
    }

    private class Fake : SharedObjectTransport {
        val data = mutableMapOf<String, ByteArray>()
        val names = mutableMapOf<String, String>()
        val reads = mutableListOf<String>()
        var legacy = false
        var hidden: String? = null
        var creates = 0
        var conflicts = 0
        var beforeCreate: (() -> Unit)? = null
        var rejectAttempt = false
        var rejected: ByteArray? = null
        var dropResponse = false
        var readError: IOException? = null
        private var serial = 0

        override fun generateId() = "id${++serial}"
        override fun requireNoLegacyFiles() { if (legacy) throw DriveDataException() }
        override fun list(name: String) = names.filterValues { it == name }.keys.reversed().asSequence().filter { it != hidden }
        override fun create(id: String, name: String, ciphertext: ByteArray): Creation {
            beforeCreate?.let { beforeCreate = null; it() }
            creates++
            if (rejectAttempt) {
                rejectAttempt = false
                rejected = ciphertext.copyOf()
                return Creation.UNKNOWN
            }
            if (id in data) {
                conflicts++
                return Creation.CONFLICT
            }
            data[id] = ciphertext.copyOf()
            names[id] = name
            if (dropResponse) {
                dropResponse = false
                readError = IOException()
                throw IOException()
            }
            return Creation.CREATED
        }

        override fun read(id: String, maxBytes: Int): ByteArray? {
            reads.add(id)
            readError?.let { readError = null; throw it }
            return data[id]?.also { if (it.size > maxBytes) throw DriveDataException() }?.copyOf()
        }
    }
}
