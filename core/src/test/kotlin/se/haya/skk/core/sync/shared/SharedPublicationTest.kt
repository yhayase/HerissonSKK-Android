package se.haya.skk.core.sync.shared

import org.junit.Assert.*
import org.junit.Test
import se.haya.skk.core.sync.shared.PublicationResult.*
import se.haya.skk.core.sync.shared.SharedChange.*
import se.haya.skk.core.sync.shared.SharedStore.Creation
import se.haya.skk.core.sync.shared.SharedStore.Read

class SharedPublicationTest {
    private val day = 86_400_000L
    private var now = 0L
    private val times = mutableMapOf("m0" to now)
    private val time get() = SharedTime(now, times::get)
    private var serial = 0
    private fun file(id: String, bytes: Long = 1024) = SharedFile(id, bytes, "digest-$id")
    private var head = VerifiedManifest(
        SharedManifest.initial("group", "m0", "m1", "A", "スマートフォン", file("base")), "digest-m0",
    )
    private val state get() = head.manifest
    private val slots = mutableMapOf("m0" to head)
    private var creations = 0
    private var canVerify = true
    private var beforeCreate: (() -> Unit)? = null
    private var response: Creation? = null
    private var nextRead: Read? = null
    private var afterCreate: Read? = null
    private val store = object : SharedStore {
        override fun read(id: String): Read {
            nextRead?.let { nextRead = null; return it }
            return slots[id]?.let { Read.Found(it) } ?: Read.Absent
        }

        override fun verifyReferences(proposal: SharedProposal) = canVerify

        override fun create(proposal: SharedProposal): Creation {
            creations++
            beforeCreate?.let { beforeCreate = null; it() }
            if (response == Creation.UNUSABLE) return Creation.UNUSABLE
            val child = proposal.candidate
            val value = VerifiedManifest(child, "digest-${child.id}")
            if (slots.putIfAbsent(child.id, value) != null) return Creation.CONFLICT
            times[child.id] = now
            nextRead = afterCreate
            return response ?: Creation.CREATED
        }
    }

    private fun prepare(actor: String, change: SharedChange): SharedProposal? {
        serial++
        return head.propose(actor, "p$serial", "m${serial + 1}", time, change)
    }

    private fun commit(actor: String, change: SharedChange) {
        val proposal = checkNotNull(prepare(actor, change))
        val result = SharedPublication.publish(store, proposal)
        head = (result as Confirmed).value
    }

    private fun publish(id: String, bytes: Long = 1024, direct: Boolean = false) {
        val sequence = state.members.getValue("A").accepted + 1
        commit("A", Publish(file(id, bytes), state.position, sequence..sequence, direct))
    }

    @Test fun responseLossAndRestartReconcileOnlyTheDesignatedSlot() {
        val proposal = prepare("A", Publish(file("one"), 0, 1L..3L))!!
        response = Creation.UNKNOWN
        afterCreate = Read.Unknown
        assertSame(Pending, SharedPublication.publish(store, proposal))
        assertEquals(0L, state.position)
        head = (SharedPublication.publish(store, proposal) as Confirmed).value
        assertEquals("m1", state.id)
        assertEquals("digest-m0", state.parentDigest)
        assertEquals(1L, state.position)
        assertEquals(3L, state.members.getValue("A").accepted)
        assertEquals(0L, state.members.getValue("A").applied)
        assertEquals(1, creations)
        assertThrows(IllegalArgumentException::class.java) { prepare("A", Publish(file("two"), 1, 3L..4L)) }
        assertThrows(IllegalArgumentException::class.java) { prepare("A", Publish(file("two"), 1, 5L..5L)) }
        assertThrows(IllegalArgumentException::class.java) { prepare("A", Publish(file("two"), 0, 4L..4L)) }
    }

    @Test fun invalidOrUnverifiableFilesAndExpiredSlotsNeverBranch() {
        val candidate = prepare("A", Publish(file("one"), 0, 1L..1L))!!
        nextRead = Read.Unknown
        assertSame(Pending, SharedPublication.publish(store, candidate))
        nextRead = Read.Invalid
        assertSame(Stopped, SharedPublication.publish(store, candidate))
        canVerify = false
        assertSame(Stopped, SharedPublication.publish(store, candidate))
        assertEquals(0, creations)
        canVerify = true
        response = Creation.UNUSABLE
        assertSame(Stopped, SharedPublication.publish(store, candidate))
        assertEquals(setOf("m0"), slots.keys)
        assertThrows(IllegalArgumentException::class.java) { prepare("A", Publish(file("base"), 0, 1L..1L)) }
        assertThrows(IllegalArgumentException::class.java) { prepare("A", Publish(file("m1"), 0, 1L..1L)) }
        for (invalid in listOf(
            candidate.candidate.copy(proposalId = "other", parentDigest = "wrong"),
            candidate.candidate.copy(proposalId = "other", group = "other"),
            candidate.candidate.copy(proposalId = "other", rootId = "other"),
            candidate.candidate.copy(proposalId = "other", generation = 2),
            candidate.candidate.copy(nextId = "altered"),
        )) {
            nextRead = Read.Found(VerifiedManifest(invalid, "invalid"))
            assertSame(Stopped, SharedPublication.publish(store, candidate))
        }
    }

    @Test fun raceWithRemovalRejectsOldAuthorAndLateProposalAfterTwoGenerations() {
        commit("B", Join("タブレット", 0))
        commit("B", Publish(file("shared"), 0, 1L..2L))
        val old = prepare("B", Publish(file("late"), 1, 3L..3L))!!
        assertThrows(IllegalArgumentException::class.java) { prepare("A", Remove("B")) }
        beforeCreate = { commit("A", Remove("B", file("integrated"))) }
        val result = SharedPublication.publish(store, old) as Superseded
        assertEquals(head, result.winner)
        assertEquals(2L, state.removed.getValue("B"))
        assertEquals(1L, state.checkpoint.position)
        assertThrows(IllegalArgumentException::class.java) { prepare("B", Join("旧端末", 1)) }
        assertThrows(IllegalArgumentException::class.java) { prepare("B", Publish(file("late"), 1, 3L..3L)) }
        assertThrows(IllegalArgumentException::class.java) { prepare("C", Join("新端末", 0)) }
        commit("C", Join("新端末", 1))
        publish("later")
        val latest = head
        assertTrue(SharedPublication.publish(store, old) is Superseded)
        assertEquals(latest, head)
        assertEquals(listOf("shared", "later"), state.deltas.map { it.file.id })
    }

    @Test fun threeDevicesRequireBothConfirmedApplicationAndCheckpointCoverage() {
        commit("B", Join("B", 0))
        commit("C", Join("C", 0))
        publish("one")
        commit("A", Applied(1))
        commit("B", Applied(1))
        commit("B", Compact(file("through-one")))
        assertNull(prepare("B", Retire))
        commit("C", Applied(1))
        commit("B", Retire)
        assertTrue(state.deltas.isEmpty())
        assertNull(prepare("C", Applied(1)))
        assertEquals(1L, state.position)
        assertEquals(8L, state.generation)
        publish("two")
        for (id in listOf("A", "B", "C")) commit(id, Applied(2))
        assertNull(prepare("C", Retire))
        assertFalse(state.needsCompaction(time))
        now = day
        assertTrue(state.needsCompaction(time))
        commit("C", Compact(file("through-two")))
        commit("C", Retire)
        assertEquals("through-one", state.previous!!.file.id)
        assertEquals(setOf("base", "one", "two"), state.retiring.keys)
        assertEquals(setOf("one"), state.deletable(time))
        assertNull(prepare("A", Applied(2)))
    }

    @Test fun graceStartsAtPublicationAndAReservationProtectsUntilItsDeadline() {
        commit("B", Join("B", 0))
        publish("one")
        commit("A", Applied(1))
        commit("B", Applied(1))
        commit("A", Compact(file("cp")))
        commit("B", Reserve(setOf("one")))
        val retire = prepare("A", Retire)!!
        now = 2 * day
        head = (SharedPublication.publish(store, retire) as Confirmed).value
        assertThrows(IllegalArgumentException::class.java) { prepare("B", Reserve(setOf("one"))) }
        now = 7 * day - 1
        assertTrue(state.deletable(time).isEmpty())
        now++
        assertEquals(setOf("one"), state.deletable(time))
        canVerify = false
        val deleted = prepare("A", Deleted(setOf("one")))!!
        assertSame(Stopped, SharedPublication.publish(store, deleted))
        assertEquals(setOf("one"), state.retiring.keys)
        canVerify = true
        head = (SharedPublication.publish(store, deleted) as Confirmed).value
        assertTrue(state.retiring.isEmpty())
        assertTrue(state.reservations.isEmpty())
    }

    @Test fun inactiveIsNotRemovedAndReturnsViaCheckpointBeforePublishing() {
        commit("B", Join("B", 0))
        publish("one")
        commit("A", Applied(1))
        commit("A", Compact(file("cp")))
        now = 89 * day
        commit("A", Applied(1))
        now = 90 * day - 1
        assertNull(prepare("A", Retire))
        now++
        assertTrue(state.members.getValue("B").inactive(time))
        assertFalse(state.members.getValue("B").inactive(SharedTime(now) { null }))
        assertThrows(IllegalArgumentException::class.java) { prepare("B", Publish(file("two"), 1, 1L..1L)) }
        assertThrows(IllegalArgumentException::class.java) { prepare("B", Applied(0)) }
        val retire = prepare("A", Retire)!!
        now += 2 * day
        head = (SharedPublication.publish(store, retire) as Confirmed).value
        assertTrue(state.deletable(time).isEmpty())
        now += day
        assertEquals(setOf("one"), state.deletable(time))
        assertEquals("cp", state.downloads("B", 0, time).checkpoint!!.file.id)
        assertTrue("B" in state.members)
        commit("B", Applied(1))
        commit("B", Publish(file("two"), 1, 1L..1L))
        assertEquals(2L, state.position)
    }

    @Test fun missedDeltaFallsBackOnlyIfCheckpointCanBridgeTheGap() {
        commit("B", Join("B", 0))
        publish("one")
        commit("A", Compact(file("cp")))
        publish("two")
        assertNull(state.downloads("B", 0, time).checkpoint)
        val plan = state.downloads("B", 0, time, setOf("one"))
        assertEquals("cp", plan.checkpoint!!.file.id)
        assertEquals(listOf("two"), plan.deltas.map { it.file.id })
        assertEquals(plan, state.downloads("joining", 0, time))
        assertThrows(IllegalStateException::class.java) { state.downloads("B", 0, time, setOf("two")) }
        assertThrows(IllegalStateException::class.java) { state.downloads("B", 0, time, setOf("one", "cp")) }
        publish("three", direct = true)
        assertEquals("three", state.downloads("B", 0, time).checkpoint!!.file.id)
    }

    @Test fun activeReadersStopIfAnyRequiredFileIsKnownMissingEvenBeforeTheirLocalPosition() {
        publish("one")
        commit("A", Compact(file("cp")))
        publish("two")
        publish("three")
        for (applied in 2L..3L) {
            for (missing in listOf("cp", "two")) {
                assertThrows(IllegalStateException::class.java) {
                    state.downloads("A", applied, time, setOf(missing))
                }
            }
        }
        assertEquals(listOf("three"), state.downloads("A", 2, time, setOf("one")).deltas.map { it.file.id })
    }

    @Test fun catchUpReadersCanReserveBeforeJoiningOrReactivatingThroughTwoCompactions() {
        commit("B", Join("B", 0))
        commit("D", Join("D", 0))
        commit("A", Remove("D"))
        now = 89 * day
        publish("one")
        now += day
        val before = state.members
        commit("B", Reserve(setOf("base")))
        commit("C", Reserve(setOf("one")))
        assertThrows(IllegalArgumentException::class.java) { prepare("D", Reserve(setOf("base"))) }
        assertEquals(before, state.members)
        assertTrue(state.members.getValue("B").inactive(time))
        assertFalse("C" in state.members)
        commit("A", Compact(file("cp1")))
        publish("two")
        commit("A", Compact(file("cp2")))
        commit("A", Applied(2))
        commit("A", Retire)
        assertEquals(setOf("base", "one", "two"), state.retiring.keys)
        assertThrows(IllegalArgumentException::class.java) { prepare("C", Reserve(setOf("base"))) }
        now += 7 * day - 1
        assertEquals(setOf("two"), state.deletable(time))
        now++
        assertEquals(setOf("base", "one", "two"), state.deletable(time))
    }

    @Test fun countAndByteBudgetsIncludeCoveredButUnacknowledgedDeltas() {
        commit("B", Join("B", 0))
        repeat(31) { publish("first-$it", 1) }
        assertFalse(state.needsCompaction(time))
        publish("32", 1)
        assertTrue(state.needsCompaction(time))
        commit("A", Compact(file("cp")))
        repeat(32) { publish("second-$it", 1) }
        assertTrue(state.needsDirectCheckpoint(1))
        assertThrows(IllegalArgumentException::class.java) { publish("over", 1) }
        publish("direct", direct = true)
        assertEquals(64, state.deltas.size)
        assertEquals(65L, state.checkpoint.position)
        assertFalse(state.needsCompaction(time))
        commit("B", Applied(65))
        commit("A", Applied(65))
        commit("A", Retire)
        val mib = 1024L * 1024
        publish("4MiB", 4 * mib)
        assertTrue(state.needsCompaction(time))
        assertFalse(state.needsDirectCheckpoint(4 * mib))
        publish("8MiB", 4 * mib)
        assertTrue(state.needsDirectCheckpoint(1))
        assertTrue(state.needsDirectCheckpoint(Long.MAX_VALUE))
    }

    @Test fun joiningAndCollectionCannotBothWinAndOldestPendingDeltaSchedulesCompaction() {
        commit("B", Join("B", 0))
        publish("one")
        now = 7 * day - 1
        assertFalse(state.needsCompaction(time))
        now++
        assertTrue(state.needsCompaction(time))
        commit("B", Compact(file("cp")))
        commit("A", Applied(1))
        commit("B", Applied(1))
        val old = prepare("C", Join("C", 1))!!
        commit("A", Retire)
        assertTrue(SharedPublication.publish(store, old) is Superseded)
        assertFalse("C" in state.members)
        assertEquals("cp", state.downloads("C", 0, time).checkpoint!!.file.id)
        commit("C", Join("C", 1))
        assertTrue(state.deltas.isEmpty())
        assertNull(prepare("B", Applied(1)))
    }

    @Test fun tenThousandSixHourlyChecksKeepDataTransfersAndRetentionBounded() {
        commit("B", Join("B", 0))
        commit("C", Join("C", 0))
        var downloadedBytes = 0L
        var retainedBytes = 0L
        var peakFiles = 0
        var peakRetiring = 0
        var unchanged = 0
        val size = 16_384L
        repeat(10_000) { tick ->
            now = tick * (day / 4)
            if (tick % 4 == 0) publish("delta-$tick", size)
            for (device in listOf("A", "B", "C")) {
                val applied = state.members.getValue(device).applied
                val plan = state.downloads(device, applied, time)
                val bytes = (plan.checkpoint?.file?.bytes ?: 0L) + plan.deltas.sumOf { it.file.bytes }
                if (applied == state.position) {
                    unchanged++
                    assertEquals(0L, bytes)
                }
                downloadedBytes += bytes
                if (applied < state.position) commit(device, Applied(state.position))
            }
            if (state.needsCompaction(time)) commit("B", Compact(file("cp-$tick", size)))
            if (state.deltas.isNotEmpty() && state.deltas.last().position <= state.checkpoint.position) {
                commit("C", Retire)
            }
            val eligible = state.deletable(time)
            if (eligible.isNotEmpty()) commit("C", Deleted(eligible))
            peakFiles = maxOf(peakFiles, state.liveFiles().size + state.retiring.size)
            peakRetiring = maxOf(peakRetiring, state.retiring.size)
            retainedBytes = maxOf(retainedBytes, state.deltas.sumOf { it.file.bytes })
        }
        assertEquals(2_500L, state.position)
        assertEquals(22_500, unchanged)
        assertEquals(3 * 2_500 * size, downloadedBytes)
        assertTrue(peakFiles <= 7)
        assertTrue(peakRetiring <= 3)
        assertTrue(retainedBytes <= size)
        println("同期確認 10000 回、変更のない端末の確認 $unchanged 回、受信 $downloadedBytes バイト、" +
            "最大データファイル $peakFiles 件、最大回収待ち $peakRetiring 件、最大保持差分 $retainedBytes バイト")
    }
}
