package se.haya.skk.sync.transfer

import java.io.EOFException
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.delta.Acknowledgement
import se.haya.skk.core.sync.delta.Membership
import se.haya.skk.core.sync.delta.ReplicaState
import se.haya.skk.core.sync.delta.VersionVector
import se.haya.skk.core.sync.rows.*
import se.haya.skk.sync.SyncConflictException
import se.haya.skk.sync.drive.DriveDataException
import se.haya.skk.sync.delta.devices
import se.haya.skk.sync.shared.V2File
import se.haya.skk.sync.shared.V2Writer
import se.haya.skk.sync.shared.validateV2Files

class V2TransferTest {
    private class Drive : V2Writer {
        val names = linkedMapOf<String, String>()
        val bodies = mutableMapOf<String, ByteArray>()
        val hidden = mutableSetOf<String>()
        val reads = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val versions = mutableMapOf<String, Long>()
        val times = mutableMapOf<String, Long>()
        var afterCreate: (String) -> Unit = {}
        var eof: String? = null
        fun duplicate(id: String) = create(names.getValue(id), bodies.getValue(id))
        var count = 0
        override fun listNames() = names.entries.reversed().asSequence()
            .filter { it.key !in hidden }.map { V2File(it.key, it.value, versions[it.key], times[it.key]) }
        override fun listV2Files() = validateV2Files(listNames())
        override fun read(id: String, maxBytes: Int): ByteArray? {
            reads.add(id)
            if (eof == id) throw EOFException()
            return bodies[id]?.also { if (it.size > maxBytes) throw DriveDataException() }
        }
        override fun create(name: String, bytes: ByteArray): String {
            val id = "file_${++count}"
            names[id] = name
            bodies[id] = bytes.copyOf()
            afterCreate(id)
            return id
        }
        override fun delete(id: String) {
            deleted.add(id)
            names.remove(id)
            bodies.remove(id)
        }
    }

    private val drive = Drive()
    private val transfer = V2Transfer(drive)
    private val state = ReplicaState(Membership(setOf("A", "B")))
    private val header = state.next("A")
    private val epochs = RowEpochs()
    private fun row(key: String, value: String = "入力") =
        RowMerge.local(Setting(key, value), RowStamp(1, "A"), epochs)!!
    private val rows = listOf(row("a"), row("b")).sortedBy { it.key }
    private fun page(values: List<SyncRow>): Page = { after, limit ->
        values.dropWhile { it.key <= after.orEmpty() }.take(limit)
    }
    private fun digest(values: List<SyncRow>) = DeltaDigest.delta(header, epochs).apply {
        values.forEach(::add)
    }.finish()
    private fun root() = transfer.publishRoot("g", state, epochs, page(rows))
    private fun delta(values: List<SyncRow> = rows) =
        transfer.publishDelta("g", header, epochs, digest(values), 123L, page(values))

    @Test fun metadataOnlyScanAndRoundTrip() {
        assertNull(transfer.scan().datasetId)
        val member = transfer.member("g", "A", "端末", 1)
        val root = root()
        val delta = delta()
        val ack = transfer.ack("g", Acknowledgement("A", state), 2)
        val cut = transfer.cut("g", "B", state, epochs, page(rows))
        drive.reads.clear()
        val index = transfer.scan()
        assertEquals(index, transfer.scan("g"))
        assertEquals("g", index.datasetId)
        assertEquals(member, index.members.single())
        assertEquals(setOf(root.id, cut.id), index.roots.map { it.id }.toSet())
        assertEquals(root, index.roots.single { it.id == root.id })
        assertEquals(delta, index.deltas.single())
        assertEquals(ack, index.acks.single())
        assertEquals(cut, index.cuts.single())
        assertEquals(setOf("A"), index.membership.active)
        assertTrue(drive.reads.none { drive.names.getValue(it).startsWith("${PREFIX}data-") })
        val received = mutableListOf<SyncRow>()
        assertEquals(cut.id, transfer.download(index.roots.single { it.id == cut.id }) { received.addAll(it) }.id)
        assertEquals(rows, received)
        received.clear()
        transfer.download(index.deltas.single()) { received.addAll(it) }
        assertEquals(rows, received)
        assertEquals(123L, delta.timeMillis)
        assertTrue(delta.bytes > 0L)
        assertEquals(ack, transfer.ack("g", ack.ack, 4))
    }

    @Test fun cutChecksTheLogicalStateAndReadsBackItsOwnPartsBeforePublication() {
        root()
        val before = drive.names.toMap()
        assertThrows(SyncConflictException::class.java) {
            transfer.cut("g", "B", state, epochs, page(listOf(row("other"))))
        }
        assertEquals(before, drive.names)
        drive.afterCreate = { drive.bodies.getValue(it)[0]++ }
        assertThrows(DriveDataException::class.java) { transfer.cut("g", "B", state, epochs, page(rows)) }
        assertTrue(transfer.scan().cuts.isEmpty())
        assertEquals(setOf("A", "B"), transfer.scan().membership.active)
    }

    @Test fun cutRemainsCompleteAndProtectedWhenItIsTheOnlyCheckpoint() {
        val ordinary = root()
        val cut = transfer.cut("g", "B", state, epochs, page(rows))
        val protected = transfer.scan().roots.single { it.id == cut.id }
        val part = protected.body.parts.single().file.id
        drive.hidden.add(part)
        assertThrows(IOException::class.java) { transfer.scan() }
        drive.hidden.clear()
        transfer.delete(ordinary)
        assertEquals(protected, transfer.scan().roots.single())
        assertEquals(cut, transfer.scan().cuts.single())
        transfer.download(protected)
        assertThrows(DriveDataException::class.java) { transfer.delete(protected) }
    }

    @Test fun interruptedCutsKeepTheirOwnPartsSeparateFromAnUnpublishedRootAndEachOther() {
        root()
        val next = ReplicaState(Membership(setOf("A", "B", "C")))
        drive.afterCreate = { throw IOException() }
        assertThrows(IOException::class.java) { transfer.publishRoot("g", next, epochs, page(rows)) }
        val abandoned = drive.names.keys.last()
        assertThrows(IOException::class.java) { transfer.cut("g", "B", next, epochs, page(rows)) }
        val resumed = drive.names.keys.last()
        assertNotEquals(abandoned, resumed)
        assertTrue(transfer.scan().cuts.isEmpty())
        drive.afterCreate = {}
        val c = transfer.cut("g", "C", next, epochs, page(rows))
        val b = transfer.cut("g", "B", next, epochs, page(rows))
        transfer.resumeCleanup(transfer.scan())
        assertFalse(abandoned in drive.names)
        val roots = transfer.scan().roots.associateBy { it.id }
        assertEquals(resumed, roots.getValue(b.id).body.parts.single().file.id)
        assertNotEquals(roots.getValue(c.id).body.owner, roots.getValue(b.id).body.owner)
        roots.values.forEach { transfer.download(it) }
    }

    @Test fun cutRechecksBeforePublicationAndRecoversHiddenSuccessWithoutDeletingItsParts() {
        root()
        val initial = drive.names.keys.toSet()
        val guarded = transfer.guarded { if (it.files.any { file -> file.id !in initial }) throw IOException() }
        assertThrows(IOException::class.java) { guarded.cut("g", "B", state, epochs, page(rows)) }
        val part = (drive.names.keys - initial).single()
        assertTrue(transfer.scan().cuts.isEmpty())
        drive.afterCreate = { id ->
            if (drive.names.getValue(id).startsWith("${PREFIX}cut-")) {
                drive.hidden.add(id)
                throw IOException()
            }
        }
        assertThrows(IOException::class.java) { transfer.cut("g", "B", state, epochs, page(rows)) }
        transfer.resumeCleanup(transfer.scan())
        assertTrue(part in drive.names)
        drive.afterCreate = {}
        val retry = transfer.cut("g", "B", state, epochs, page(rows))
        assertArrayEquals(drive.bodies.getValue(drive.hidden.single()), drive.bodies.getValue(retry.id))
        drive.hidden.clear()
        val index = transfer.scan()
        assertEquals(2, index.cuts.size)
        for (cut in index.cuts) {
            val checkpoint = index.roots.single { it.id == cut.id }
            assertEquals(part, checkpoint.body.parts.single().file.id)
            transfer.download(checkpoint)
            assertThrows(DriveDataException::class.java) { transfer.delete(checkpoint) }
        }
        val created = drive.count
        transfer.cut("g", "B", state, epochs, page(rows))
        assertEquals(created, drive.count)
    }

    @Test fun splitRowsAndAggregateLargerThanEightMegabytes() {
        val values = (0..300).map { row("$it", "x".repeat(if (it == 0) PART_BYTES + 9 else 30000)) }.sortedBy { it.key }
        var calls = 0
        val root = transfer.publishRoot("g", state, epochs) { after, limit ->
            calls++
            assertTrue(limit in 1..128)
            page(values)(after, 17)
        }
        assertTrue(calls > 15)
        assertTrue(root.body.parts.size > 8)
        assertTrue(root.body.parts.all { it.length <= PART_BYTES + 1024 })
        var received = 0
        transfer.download(transfer.scan().roots.single()) { batch ->
            assertTrue(batch.size in 1..128)
            assertEquals(values.subList(received, received + batch.size), batch)
            received += batch.size
        }
        assertEquals(values.size, received)
    }

    @Test fun interruptedBootstrapAndLostManifestResponse() {
        drive.afterCreate = { throw IOException() }
        assertThrows(IOException::class.java) { root() }
        assertThrows(DriveDataException::class.java) { transfer.scan() }
        assertThrows(DriveDataException::class.java) { transfer.scan("foreign", true) }
        assertTrue(transfer.scan("g", true).roots.isEmpty())
        drive.afterCreate = {}
        val root = root()
        assertEquals(root, root())
        drive.afterCreate = { if (drive.names.getValue(it).startsWith("${PREFIX}manifest-")) throw IOException() }
        assertThrows(IOException::class.java) { delta() }
        val count = drive.count
        val recovered = delta()
        assertEquals(count, drive.count)
        assertEquals(recovered, transfer.scan().deltas.single())
    }

    @Test fun staleListingCreatesIndependentCopiesAndConflictIsPreserved() {
        root()
        val first = delta()
        drive.hidden.add(first.id)
        val second = delta()
        assertNotEquals(first.id, second.id)
        assertNotEquals(first.body.owner, second.body.owner)
        drive.hidden.clear()
        assertEquals(2, transfer.scan().deltas.size)
        val other = listOf(row("c"))
        assertThrows(SyncConflictException::class.java) { delta(other) }
        drive.hidden.addAll(listOf(first.id, second.id))
        delta(other)
        drive.hidden.clear()
        assertThrows(SyncConflictException::class.java) { transfer.scan() }
        assertTrue(drive.deleted.isEmpty())
    }

    @Test fun noManifestUntilDataAndLogicalDigestAreVerified() {
        root()
        drive.afterCreate = { drive.bodies.getValue(it)[0]++ }
        assertThrows(DriveDataException::class.java) { delta() }
        drive.afterCreate = {}
        assertThrows(DriveDataException::class.java) {
            transfer.publishDelta("g", header, epochs, digest(emptyList()), page = page(rows))
        }
        assertThrows(IllegalArgumentException::class.java) {
            transfer.publishDelta("g", header, epochs, digest(rows), page = page(rows.reversed()))
        }
        assertTrue(transfer.scan().deltas.isEmpty())
    }

    @Test fun missingCorruptAndForeignFilesFailClosed() {
        val root = root()
        val part = root.body.parts.single().file
        assertThrows(DriveDataException::class.java) { transfer.scan("foreign") }
        drive.hidden.add(part.id)
        assertThrows(IOException::class.java) { transfer.scan() }
        drive.hidden.clear()
        assertEquals(root, transfer.scan().roots.single())
        val bytes = drive.bodies.remove(part.id)!!
        assertThrows(IOException::class.java) { transfer.download(root) }
        drive.bodies[part.id] = bytes.dropLast(1).toByteArray()
        assertThrows(DriveDataException::class.java) { transfer.download(root) }
        drive.bodies[part.id] = bytes
        bytes[bytes.lastIndex]++
        assertThrows(DriveDataException::class.java) { transfer.download(root) }
        drive.names[root.id] = drive.names.getValue(root.id).replace("root-", "manifest-")
        assertThrows(DriveDataException::class.java) { transfer.scan("g", true) }
        drive.names[part.id] = "herisson-sync-v1-old"
        assertThrows(DriveDataException::class.java) { transfer.scan("g", true) }
    }

    @Test fun emptyCheckpointAndClearOnlyDeltaKeepEpochsWithoutDataFiles() {
        val empty = transfer.publishRoot("g", state, epochs, page(emptyList()))
        val clear = state.next("A", clear = true)
        val next = RowEpochs(clears = clear.clears)
        val sent = transfer.publishDelta("g", clear, next, DeltaDigest.delta(clear, next).finish(), page = page(emptyList()))
        val index = transfer.scan()
        assertEquals(empty, index.roots.single())
        assertEquals(sent, index.deltas.single())
        transfer.download(empty) { fail() }
        transfer.download(sent) { fail() }
        assertEquals(2, drive.names.size)
        assertThrows(SyncConflictException::class.java) { root() }
        drive.hidden.add(empty.id)
        root()
        drive.hidden.clear()
        assertThrows(SyncConflictException::class.java) { transfer.scan() }
    }

    private fun coveringRoot() = transfer.publishRoot("g", state.copy(applied = VersionVector(mapOf("A" to 1L))),
        epochs, page(rows))

    @Test fun lateManifestDuplicateNeedsIndependentVerifiedCoverage() {
        root()
        val target = delta()
        val hidden = drive.duplicate(target.id)
        drive.hidden.add(hidden)
        val current = coveringRoot()
        transfer.delete(target)
        assertEquals(listOf(target.id, target.body.parts.single().file.id), drive.deleted)
        drive.hidden.clear()
        drive.reads.clear()
        assertTrue(transfer.scan().deltas.isEmpty())
        val proof = current.body.parts.single().file.id
        assertTrue(proof in drive.reads)
        drive.hidden.add(current.id)
        assertThrows(IOException::class.java) { transfer.scan() }
        drive.hidden.clear()
        drive.bodies.getValue(proof)[0]++
        assertThrows(DriveDataException::class.java) { transfer.scan() }
    }

    @Test fun missingCurrentChangeCannotBeSkippedOrCollected() {
        root()
        val target = delta()
        assertThrows(IOException::class.java) { transfer.delete(target) }
        assertTrue(drive.deleted.isEmpty())
        val part = target.body.parts.single().file.id
        drive.hidden.add(part)
        assertThrows(IOException::class.java) { transfer.scan() }
        drive.hidden.clear()
        assertEquals(target, transfer.scan().deltas.single())
    }

    @Test fun lateRootDuplicateCanUseSameStateWithIndependentVerifiedBody() {
        val target = root()
        val hidden = drive.duplicate(target.id)
        drive.hidden.addAll(listOf(hidden, target.id))
        val replacement = root()
        drive.hidden.remove(target.id)
        transfer.delete(target)
        drive.hidden.clear()
        assertEquals(listOf(replacement), transfer.scan().roots)
        assertTrue(target.body.parts.single().file.id in drive.deleted)
        drive.hidden.add(replacement.body.parts.single().file.id)
        assertThrows(IOException::class.java) { transfer.scan() }
    }

    @Test fun duplicatePartUsesLogicalDescriptorAndVerifiesAndCollectsEachCopy() {
        root()
        val target = delta()
        val original = target.body.parts.single().file.id
        val copy = drive.duplicate(original)
        val found = transfer.scan().deltas.single()
        assertEquals(target.bytes, found.bytes)
        val received = mutableListOf<SyncRow>()
        transfer.download(found) { received.addAll(it) }
        assertEquals(rows, received)
        drive.hidden.add(original)
        transfer.download(transfer.scan().deltas.single())
        drive.hidden.clear()
        drive.bodies.getValue(copy)[0]++
        assertThrows(DriveDataException::class.java) { transfer.scan() }
        drive.bodies.getValue(copy)[0]--
        val name = drive.names.getValue(copy)
        drive.names[copy] = name.dropLast(1) + if (name.last() == '0') '1' else '0'
        assertThrows(DriveDataException::class.java) { transfer.scan() }
        drive.names[copy] = name
        coveringRoot()
        transfer.delete(found)
        assertEquals(setOf(target.id, original, copy), drive.deleted.toSet())
    }

    @Test fun networkEofOnLaterPartIsRetryableButTruncatedBytesAreInvalid() {
        val root = transfer.publishRoot("g", state, epochs, page(listOf(row("a", "x".repeat(PART_BYTES + 64)))))
        val id = root.body.parts[1].file.id
        drive.eof = id
        val failure = assertThrows(IOException::class.java) { transfer.download(root) }
        assertTrue(failure.cause is EOFException)
        drive.eof = null
        transfer.download(root)
        drive.bodies[id] = drive.bodies.getValue(id).copyOf(5)
        assertThrows(DriveDataException::class.java) { transfer.download(root) }
    }

    @Test fun unchangedDuplicatePartsReuseProofButDeletionAlwaysRechecksCopies() {
        root()
        val sent = delta()
        val original = sent.body.parts.single().file.id
        val copy = drive.duplicate(original)
        coveringRoot()
        drive.names.keys.forEach { drive.versions[it] = 1 }
        val found = transfer.scan().deltas.single()
        drive.reads.clear()
        repeat(3) { transfer.guarded {}.scan() }
        assertFalse(original in drive.reads || copy in drive.reads)
        drive.bodies.getValue(copy)[0]++
        assertThrows(DriveDataException::class.java) { transfer.delete(found) }
        assertTrue(drive.deleted.isEmpty())
        assertThrows(DriveDataException::class.java) { transfer.scan() }
        drive.bodies.getValue(copy)[0]--
        transfer.scan()
        drive.versions[copy] = 2
        drive.bodies.getValue(copy)[0]++
        assertThrows(DriveDataException::class.java) { transfer.scan() }
    }

    @Test fun coveredOrphanReusesOnlyAnUnchangedVersionedInventory() {
        val baseline = root()
        val sent = delta()
        val proof = coveringRoot().body.parts.single().file.id
        transfer.publishRoot("g", state.copy(applied = VersionVector(mapOf("A" to 2L))), epochs, page(rows))
        drive.hidden.add(sent.body.parts.single().file.id)
        drive.names.keys.forEach { drive.versions[it] = 1 }
        assertTrue(transfer.scan().deltas.isEmpty())
        drive.reads.clear()
        val reversed = drive.names.entries.reversed().associate { it.key to it.value }
        drive.names.clear()
        drive.names.putAll(reversed)
        repeat(3) { transfer.scan("g") }
        assertTrue(drive.reads.none { drive.names.getValue(it).startsWith("${PREFIX}data-") })
        drive.hidden.add(baseline.id)
        transfer.scan()
        assertTrue(proof in drive.reads)
        drive.versions.remove(proof)
        repeat(2) {
            drive.reads.clear()
            transfer.scan()
            assertTrue(proof in drive.reads)
        }
        drive.versions[proof] = 2
        transfer.scan()
        drive.versions[proof] = 3
        drive.bodies.getValue(proof)[0]++
        assertThrows(DriveDataException::class.java) { transfer.scan() }
    }

    @Test fun recommendationsUseDriveTimeEvenWhenSenderClocksAreWrong() {
        val day = 86_400_000L
        val now = 200 * day
        root()
        val member = transfer.member("g", "A", "端末", 1)
        val sent = delta()
        val ack = transfer.ack("g", Acknowledgement("A", state), Long.MAX_VALUE)
        fun device() = transfer.scan().devices(now).single { it.actor == "A" }
        drive.times[member.id] = now - 100 * day
        drive.times[sent.id] = now - 90 * day
        assertNull(device().lastContact)
        assertFalse(device().recommendRemoval)
        drive.times[ack.id] = now - 91 * day
        assertEquals(now - 90 * day, device().lastContact)
        assertTrue(device().recommendRemoval)
        drive.times[sent.id] = now
        assertFalse(device().recommendRemoval)
        assertEquals(now, device().lastContact)
    }

    @Test fun cleanupChecksOwnershipAndRemovesMetadataFirst() {
        val baseline = root()
        val older = delta()
        val newer = transfer.publishRoot("g", state.copy(applied = VersionVector(mapOf("A" to 1L))),
            epochs, page(rows))
        val cut = transfer.cut("g", "B", state, epochs, page(rows))
        val protected = transfer.scan().roots.single { it.id == cut.id }
        assertThrows(DriveDataException::class.java) { transfer.delete(protected) }
        assertThrows(DriveDataException::class.java) { transfer.delete(older.copy(body = newer.body)) }
        assertTrue(drive.deleted.isEmpty())
        val duplicate = drive.create(drive.names.getValue(older.id), drive.bodies.getValue(older.id))
        transfer.delete(older)
        assertEquals(listOf(older.id), drive.deleted)
        val remaining = transfer.scan().deltas.single()
        transfer.download(remaining)
        transfer.delete(remaining)
        assertEquals(listOf(older.id, duplicate, older.body.parts.single().file.id), drive.deleted)
        assertTrue(transfer.scan().deltas.isEmpty())
        transfer.download(newer)
        transfer.download(baseline)
        val ack = transfer.ack("g", Acknowledgement("A", state), 10L)
        assertThrows(DriveDataException::class.java) { transfer.delete(ack.copy(id = newer.id)) }
        transfer.delete(ack)
        assertTrue(transfer.scan().acks.isEmpty())
    }
}
