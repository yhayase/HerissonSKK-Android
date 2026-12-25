package se.haya.skk.sync.transfer

import java.io.IOException
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.delta.Membership
import se.haya.skk.core.sync.delta.ReplicaState
import se.haya.skk.core.sync.delta.VersionVector
import se.haya.skk.core.sync.rows.*
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.shared.V2File
import se.haya.skk.sync.shared.V2Writer
import se.haya.skk.sync.shared.validateV2Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class V2RecoveryTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences(UUID.randomUUID().toString(), 0)
    private val names = mutableMapOf<String, String>()
    private val bytes = mutableMapOf<String, ByteArray>()
    private val hidden = mutableSetOf<String>()
    private var afterCreate: (String) -> Unit = {}
    private var beforeDelete: (String) -> Unit = {}
    private var afterDelete: (String) -> Unit = {}
    private val drive = object : V2Writer {
        override fun listNames() = names.asSequence().filter { it.key !in hidden }.map { V2File(it.key, it.value) }
        override fun listV2Files() = validateV2Files(listNames())
        override fun read(id: String, maxBytes: Int) = bytes[id]?.also { check(it.size <= maxBytes) }
        override fun create(name: String, bytes: ByteArray): String {
            val id = UUID.randomUUID().toString()
            names[id] = name
            this@V2RecoveryTest.bytes[id] = bytes
            afterCreate(id)
            return id
        }
        override fun delete(id: String) {
            beforeDelete(id)
            checkNotNull(names.remove(id))
            bytes.remove(id)
            afterDelete(id)
        }
    }

    private fun restart(binding: String = "account") = V2Transfer(drive, V2Proofs(binding, prefs))
    private val state = ReplicaState(Membership(setOf("A")))
    private val header = state.next("A")
    private val epochs = RowEpochs()
    private val row = RowMerge.local(Setting("a", "x".repeat(PART_BYTES + 64)), RowStamp(1, "A"), epochs)!!
    private val page: Page = { after, _ -> if (after == null) listOf(row) else emptyList() }
    private val digest = DeltaDigest.delta(header, epochs).apply { add(row) }.finish()

    private fun root() = restart().publishRoot("g", state, epochs, page)
    private fun delta(time: Long = 1) = restart().publishDelta("g", header, epochs, digest, time, page)
    private fun covering() = restart().publishRoot("g", state.copy(applied = VersionVector(mapOf("A" to 1L))), epochs, page)
    private fun resume(binding: String = "account") = restart(binding).run { resumeCleanup(scan("g")) }

    @Test fun lostPartResponsesAcrossRestartsReuseTheVerifiedPrefix() {
        afterCreate = { throw IOException() }
        repeat(2) { assertThrows(IOException::class.java) { root() } }
        val prefix = names.keys.toSet()
        assertEquals(2, prefix.size)
        afterCreate = {}
        val root = root()
        assertEquals(prefix, root.body.parts.map { it.file.id }.toSet())
        assertEquals(3, names.size)
        restart().download(restart().scan().roots.single())
    }

    @Test fun hiddenPartFromALostResponseBelongsToTheRetriedPublication() {
        root()
        afterCreate = { throw IOException() }
        assertThrows(IOException::class.java) { delta() }
        val delayed = names.keys.last()
        hidden.add(delayed)
        afterCreate = {}
        val published = delta()
        hidden.clear()
        val discovered = restart().scan().deltas.single()
        assertEquals(published.body.owner, discovered.body.owner)
        val first = discovered.body.parts.first()
        assertEquals(2, first.copies.size + 1)
        assertTrue(delayed in (first.copies + first.file).map { it.id })
        covering()
        restart().delete(discovered)
        assertFalse(delayed in names)
    }

    @Test fun hiddenSuccessfulManifestIsNeverTreatedAsAnAbandonedUpload() {
        root()
        afterCreate = { id ->
            if (names.getValue(id).startsWith("${PREFIX}manifest-")) {
                hidden.add(id)
                throw IOException()
            }
        }
        assertThrows(IOException::class.java) { delta() }
        val first = hidden.single()
        val stored = names.toMap()
        resume()
        assertEquals(stored, names)
        afterCreate = {}
        val retry = delta(99)
        assertArrayEquals(bytes[first], bytes[retry.id])
        assertEquals(1L, retry.timeMillis)
        assertEquals(stored.size + 1, names.size)
        hidden.clear()
        restart().scan().deltas.forEach { restart().download(it) }
    }

    @Test fun abandonedPartsAreBoundToTheAccountAndNeverRepublishedByCleanup() {
        val kept = root()
        afterCreate = { throw IOException() }
        assertThrows(IOException::class.java) { delta() }
        val part = names.keys.last()
        assertThrows(IOException::class.java) { restart("other").publishDelta("g", header, epochs, digest, 2, page) }
        val foreign = names.keys.last()
        hidden.add(part)
        resume()
        assertTrue(part in names)
        hidden.clear()
        resume()
        assertFalse(part in names)
        assertTrue(foreign in names)
        assertTrue(restart().scan().deltas.isEmpty())
        restart().download(kept)
    }

    @Test fun lostDeleteResponseRequiresTheTargetToBeGoneAndCoverageToRemainValid() {
        root()
        val delta = delta()
        val proof = covering()
        val parts = delta.body.parts.map { it.file.id }
        beforeDelete = { throw IOException() }
        assertThrows(IOException::class.java) { restart().delete(delta) }
        hidden.add(delta.id)
        resume()
        assertTrue(names.keys.containsAll(parts))
        hidden.clear()
        beforeDelete = {}
        afterDelete = { throw IOException() }
        assertThrows(IOException::class.java) { restart().delete(delta) }
        assertFalse(delta.id in names)
        hidden.add(proof.id)
        resume()
        assertTrue(names.keys.containsAll(parts))
        hidden.clear()
        val evidence = bytes.getValue(proof.body.parts.first().file.id)
        evidence[0]++
        assertThrows(DriveDataException::class.java) { resume() }
        evidence[0]--
        assertThrows(IOException::class.java) { resume() }
        assertEquals(1, parts.count { it in names })
        afterDelete = {}
        resume()
        assertTrue(parts.none { it in names })
        resume()
        restart().download(proof)
    }

    @Test fun recoveryCanUseANewerCoveringCheckpointAfterRootRemoval() {
        val target = root()
        val old = covering()
        afterDelete = { throw IOException() }
        assertThrows(IOException::class.java) { restart().delete(target) }
        afterDelete = {}
        val newer = restart().publishRoot("g", state.copy(applied = VersionVector(mapOf("A" to 2L))), epochs, page)
        restart().delete(old)
        resume()
        assertTrue(target.body.parts.none { it.file.id in names })
        restart().download(newer)
    }

    @Test fun staleListingDuringAbandonedUploadCleanupKeepsTheUnseenPartRecorded() {
        root()
        val existing = names.keys.toSet()
        afterCreate = { throw IOException() }
        repeat(2) { assertThrows(IOException::class.java) { delta() } }
        val parts = names.keys - existing
        hidden.add(parts.last())
        resume()
        assertEquals(existing + parts.last(), names.keys)
        hidden.clear()
        resume()
        assertEquals(existing, names.keys)
    }

    @Test fun abandonedSamePartRetriesRemainRecoverableWhenOnlyOneCopyIsVisible() {
        root()
        val kept = names.toMap()
        afterCreate = { throw IOException() }
        assertThrows(IOException::class.java) { delta() }
        val hiddenCopy = names.keys.last()
        hidden.add(hiddenCopy)
        assertThrows(IOException::class.java) { delta() }
        val visibleCopy = names.keys.last()
        assertNotEquals(hiddenCopy, visibleCopy)
        assertEquals(names[hiddenCopy], names[visibleCopy])
        resume()
        assertFalse(visibleCopy in names)
        assertTrue(hiddenCopy in names)
        resume()
        hidden.clear()
        resume()
        assertEquals(kept, names)
    }

    @Test fun failedCreateWithNoRemoteCopyDoesNotBlockLaterPublication() {
        root()
        val kept = names.toMap()
        afterCreate = { id ->
            names.remove(id)
            bytes.remove(id)
            throw IOException()
        }
        assertThrows(IOException::class.java) { delta() }
        afterCreate = { throw IOException() }
        assertThrows(IOException::class.java) { delta() }
        repeat(2) { resume() }
        assertEquals(kept, names)
        afterCreate = {}
        val published = delta()
        resume()
        restart().download(published)
    }

    @Test fun aLatePhysicalCopyProtectsItsPartsDuringRecovery() {
        root()
        val delta = delta()
        covering()
        val copy = drive.create(names.getValue(delta.id), bytes.getValue(delta.id))
        hidden.add(copy)
        afterDelete = { throw IOException() }
        assertThrows(IOException::class.java) { restart().delete(delta) }
        hidden.clear()
        resume()
        restart().download(restart().scan().deltas.single())
    }
}
