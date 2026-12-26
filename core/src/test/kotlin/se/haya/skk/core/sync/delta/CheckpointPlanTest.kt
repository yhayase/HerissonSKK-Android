package se.haya.skk.core.sync.delta

import org.junit.Assert.*
import org.junit.Test

class CheckpointPlanTest {
    private val members = Membership(setOf("A", "B", "C"))
    private val a = ReplicaState(members, VersionVector(mapOf("A" to 1L)))
    private val b = ReplicaState(members, VersionVector(mapOf("B" to 2L)))
    private val union = a.mergeCheckpoint(b)!!
    private val first = VerifiedCheckpoint("first", a, "digest-a")
    private val second = VerifiedCheckpoint("second", b, "digest-b")
    private val combined = VerifiedCheckpoint("combined", union, "digest-both")
    private val dot = Dot("A", 1)
    private val day = 86_400_000L

    private fun acks(state: ReplicaState) = state.membership.active.map { Acknowledgement(it, state) }

    @Test fun noSingleVerifiedRootUntilIncomparableBranchesAreMerged() {
        for (order in listOf(listOf(first, second), listOf(second, first))) {
            val partial = CheckpointPlan(members, order, acks(union))
            assertEquals(order.toSet(), partial.roots)
            assertFalse(partial.canDeleteDelta(dot, day))
            val full = CheckpointPlan(members, order + combined, acks(union))
            assertEquals(setOf(combined), full.roots)
            assertTrue(full.canDeleteCheckpoint("first", day))
            assertFalse(full.canDeleteCheckpoint("combined", day))
            assertFalse(full.canDeleteCheckpoint("unknown", day))
        }
        val stale = CheckpointPlan(members, listOf(second), acks(union))
        assertFalse(stale.canDeleteDelta(dot, day))
    }

    @Test fun equalCoverageRequiresEqualSemanticDigestBeforeStableTieBreak() {
        val copy = first.copy(id = "other")
        for (order in listOf(listOf(first, copy), listOf(copy, first))) {
            val duplicate = CheckpointPlan(members, order, acks(a))
            assertEquals(setOf(first), duplicate.roots)
            assertTrue(duplicate.canDeleteCheckpoint("other", day))
        }
        val fault = first.copy(id = "fault", stateDigest = "different")
        val conflict = CheckpointPlan(members, listOf(first, fault, combined), acks(union))
        assertEquals(setOf(first, fault, combined), conflict.roots)
        assertFalse(conflict.canDeleteDelta(dot, day))
    }

    @Test fun allDurableAcksAndGraceAreRequiredEvenAfterNinetyDays() {
        val missingC = acks(union).dropLast(1)
        for (partial in listOf(missingC, missingC + Acknowledgement("C", b))) {
            assertFalse(CheckpointPlan(members, listOf(combined), partial).canDeleteDelta(dot, 365 * day))
        }
        assertFalse(recommendRemoval(null))
        assertFalse(recommendRemoval(90 * day - 1))
        assertTrue(recommendRemoval(90 * day))
        val complete = CheckpointPlan(members, listOf(combined), acks(union))
        assertFalse(complete.canDeleteDelta(dot, day - 1))
        assertTrue(complete.canDeleteDelta(dot, day))
        assertFalse(complete.canDeleteDelta(Dot("A", 2), day))
    }

    @Test fun staleListCannotForgetJoinedActorOrUndoRemovalAndMixedRootBlocksGc() {
        val removed = Membership(members.joined, mapOf("C" to 0L))
        val joined = Membership(setOf("C", "D"))
        val known = removed.merge(joined)
        assertEquals(known, joined.merge(removed))
        assertEquals(setOf("A", "B", "D"), known.active)
        assertFalse(CheckpointPlan(known, listOf(first), acks(a)).canDeleteDelta(dot, day))
        val updated = first.copy(id = "new", state = a.copy(membership = known))
        val current = CheckpointPlan(known, listOf(first, updated), acks(updated.state))
        assertTrue(current.canDeleteDelta(dot, day))
        val mixed = first.copy(id = "mixed", state = a.copy(applied = a.applied.advance(Dot("C", 1))))
        val blocked = CheckpointPlan(known, listOf(mixed, updated), acks(updated.state))
        assertEquals(setOf(mixed, updated), blocked.roots)
        assertFalse(blocked.canDeleteDelta(dot, day))
        val mutual = Membership(setOf("A", "B", "C"), mapOf("A" to 1L, "B" to 0L, "C" to 0L))
        val isolated = first.copy(state = a.copy(membership = mutual))
        assertFalse(CheckpointPlan(mutual, listOf(isolated), emptyList()).canDeleteDelta(dot, day))
    }

    @Test fun earlierAckDoesNotHideAnAppliedSuffixPastTheCut() {
        val removed = Membership(members.joined, mapOf("C" to 0L))
        val root = first.copy(state = a.copy(membership = removed))
        val stale = a.copy(applied = a.applied.advance(Dot("C", 1)))
        val notices = acks(root.state) + Acknowledgement("B", stale)
        val plan = CheckpointPlan(removed, listOf(root), notices)
        assertFalse(plan.canDeleteDelta(dot, day))
    }

    @Test fun incompatibleAckBlocksGcEvenWhenAnotherAckCoversTheClear() {
        val cleared = first.copy(state = a.copy(clears = a.applied))
        val missingClear = a.copy(applied = a.applied.advance(Dot("A", 2)))
        // A3 の消去だけを調べても、A2 まで適用した B が A1 の消去を失ったことは分かりません。
        val third = missingClear.applied.advance(Dot("A", 3))
        val latest = VerifiedCheckpoint("latest", ReplicaState(members, third, third), "digest-third")
        val notices = acks(cleared.state) + Acknowledgement("B", missingClear)
        for (order in listOf(notices, notices.reversed())) {
            for (checkpoints in listOf(listOf(cleared), listOf(cleared, latest))) {
                val plan = CheckpointPlan(members, checkpoints, order)
                assertEquals(checkpoints.toSet(), plan.roots)
                assertFalse(plan.coveredAndAcknowledged(dot))
                assertFalse(plan.canDeleteDelta(dot, day))
                assertFalse(plan.canDeleteCheckpoint(cleared.id, day))
            }
        }
    }

    @Test fun laterClearInOnlyRootDoesNotHideContradictionBetweenAcks() {
        val firstClear = a.copy(clears = a.applied)
        val missingClear = a.copy(applied = a.applied.advance(Dot("A", 2)))
        val third = missingClear.applied.advance(Dot("A", 3))
        val latest = VerifiedCheckpoint("latest", ReplicaState(members, third, third), "digest-third")
        val notices = acks(latest.state).filterNot { it.actor == "B" } + Acknowledgement("B", firstClear)
        val contradictory = notices + Acknowledgement("B", missingClear)
        for (order in listOf(contradictory, contradictory.reversed())) {
            val plan = CheckpointPlan(members, listOf(latest), order)
            assertFalse(plan.coveredAndAcknowledged(dot))
            assertFalse(plan.canDeleteDelta(dot, day))
        }
        // A2 の時点で A1 の消去を保持していれば、A3 の消去をまだ知らなくても矛盾しません。
        val consistent = notices + Acknowledgement("B", missingClear.copy(clears = firstClear.clears))
        assertTrue(CheckpointPlan(members, listOf(latest), consistent).canDeleteDelta(dot, day))
    }

    @Test fun graceForAcknowledgedCheckpointContinuesAsCommonRootAdvances() {
        val next = a.copy(applied = a.applied.advance(Dot("A", 2)))
        val middle = VerifiedCheckpoint("middle", next, "digest-middle")
        val last = next.copy(applied = next.applied.advance(Dot("A", 3)))
        val latest = VerifiedCheckpoint("latest", last, "digest-latest")
        for (checkpoints in listOf(listOf(first, middle), listOf(first, middle, latest))) {
            val root = checkpoints.last()
            val notices = acks(root.state).filterNot { it.actor == "B" } + Acknowledgement("B", a)
            val plan = CheckpointPlan(members, checkpoints, notices)
            assertEquals(setOf(root), plan.roots)
            assertTrue(plan.checkpointCoveredAndAcknowledged(first.id))
            assertFalse(plan.canDeleteCheckpoint(first.id, day - 1))
            assertTrue(plan.canDeleteCheckpoint(first.id, day))
            assertFalse(plan.checkpointCoveredAndAcknowledged(middle.id))
            assertFalse(plan.canDeleteCheckpoint(middle.id, day))
            assertFalse(plan.checkpointCoveredAndAcknowledged(root.id))
            assertFalse(plan.canDeleteCheckpoint(root.id, day))
        }
    }

    @Test fun newClearReplacesOnlyLearningFromOlderEpochsWhenMergingCheckpoints() {
        val cleared = a.copy(clears = a.applied)
        val joined = b.mergeCheckpoint(cleared)!!
        assertEquals(cleared.mergeCheckpoint(b), joined)
        assertEquals(cleared.clears, joined.clears)
        assertFalse(joined.keepLearning(b.clears))
        assertTrue(joined.keepLearning(cleared.clears))
        val bad = first.copy(id = "forgot-clear")
        val valid = combined.copy(state = joined)
        assertFalse(CheckpointPlan(members, listOf(valid, bad), acks(joined)).canDeleteDelta(dot, day))
    }
}
