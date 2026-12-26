package se.haya.skk.core.sync.delta

import org.junit.Assert.*
import org.junit.Test

class DeltaProtocolTest {
    private val members = Membership(setOf("A", "B", "C"))
    private val empty = ReplicaState(members)
    private fun vector(vararg entries: Pair<String, Long>) = VersionVector(mapOf(*entries))

    private fun ReplicaState.accept(header: DeltaHeader) = (decide(header, "bytes") as Receipt.Apply).state

    @Test fun missingPredecessorAndIndirectDependencyCannotAdvanceAck() {
        val first = empty.next("A")
        val onA = empty.accept(first)
        val second = onA.next("A")
        val dependent = onA.next("B")
        val db = MemoryStore(empty)
        for (header in listOf(second, dependent)) {
            assertSame(Receipt.Missing, db.receive(header, "content", 2))
        }
        assertEquals(empty, db.acknowledgement()!!.state)
        db.receive(first, "one", 1)
        assertSame(Receipt.Duplicate, db.receive(first, "one", 1))
        assertSame(Receipt.Conflict, db.receive(first, "other", 10))
        db.receive(second, "two", 2)
        db.receive(dependent, "three", 3)
        assertEquals(6, db.count)
        assertEquals(vector("A" to 2L, "B" to 1L), db.acknowledgement()!!.state.applied)
        // 統合後に照合用の値を捨てても、古い再送を加算しません。
        db.digests.clear()
        assertSame(Receipt.Duplicate, db.receive(first, "one", 1))
        assertEquals(6, db.count)
    }

    @Test fun lostUploadResponseRetriesSealedPacketAfterReceivingConcurrentClear() {
        val db = MemoryStore(empty)
        val sealed = empty.next("A")
        db.receive(sealed, "sealed-bytes", 1)
        val clear = empty.next("B", clear = true)
        val sender = empty.accept(sealed).accept(clear)
        // 最初の作成は成功しましたが、応答が失われたため別のファイルとして同じ差分が届きます。
        db.receive(clear, "clear", 0)
        assertSame(Receipt.Duplicate, db.receive(sealed, "sealed-bytes", 1))
        assertEquals(0, db.count)
        val following = sender.next("A")
        assertEquals(Dot("A", 2), following.dot)
        db.receive(following, "following", 1)
        assertEquals(1, db.count)
        assertEquals(sender.accept(following), db.acknowledgement()!!.state)
    }

    @Test fun restartBetweenMutationAndCommitCannotAcknowledgeOrDoubleCount() {
        val db = MemoryStore(empty)
        val header = empty.next("A")
        db.failCommit = true
        assertThrows(IllegalStateException::class.java) { db.receive(header, "bytes", 3) }
        assertEquals(0, db.count)
        assertEquals(empty, db.acknowledgement()!!.state)
        db.failCommit = false
        db.receive(header, "bytes", 3)
        db.projectionPending = true
        assertNull(db.acknowledgement())
        db.projectionPending = false
        assertEquals(1, db.acknowledgement()!!.state.applied["A"])
        assertEquals(3, db.count)
    }

    @Test fun concurrentPublishedLearningDoesNotSurviveTheOtherClearInEitherOrder() {
        val clearA = empty.next("A", clear = true)
        val clearB = empty.next("B", clear = true)
        val learnedA = empty.accept(clearA).next("A")
        val learnedB = empty.accept(clearB).next("B")
        val left = listOf(clearA, learnedA)
        val right = listOf(clearB, learnedB)
        fun interleave(a: List<DeltaHeader>, b: List<DeltaHeader>): List<List<DeltaHeader>> = when {
            a.isEmpty() || b.isEmpty() -> listOf(a + b)
            else -> interleave(a.drop(1), b).map { listOf(a.first()) + it } +
                interleave(a, b.drop(1)).map { listOf(b.first()) + it }
        }
        for (order in interleave(left, right)) {
            val db = MemoryStore(empty)
            for (header in order) db.receive(header, "bytes", if (header in listOf(learnedA, learnedB)) 1 else 0)
            val merged = db.acknowledgement()!!.state
            assertEquals(vector("A" to 1L, "B" to 1L), merged.clears)
            assertEquals(0, db.count)
            db.receive(merged.next("C"), "after", 1)
            assertEquals(1, db.count)
        }
    }

    @Test fun malformedAndUnobservedClearsNeverAdvanceCoverage() {
        val a = Dot("A", 1)
        assertThrows(IllegalArgumentException::class.java) { DeltaHeader(a, vector("A" to 1L), VersionVector()) }
        assertThrows(IllegalArgumentException::class.java) { DeltaHeader(a, VersionVector(), vector("B" to 1L)) }
        val observed = empty.accept(empty.next("A"))
        val invented = DeltaHeader(Dot("B", 1), observed.applied, observed.applied)
        assertSame(Receipt.Conflict, observed.decide(invented, "bytes"))
        assertThrows(ArithmeticException::class.java) {
            empty.copy(applied = vector("A" to Long.MAX_VALUE)).next("A")
        }
    }

    @Test fun delayedRemovalFencesDirectIndirectAndPreviouslyAppliedSuffixes() {
        val prior = empty.accept(empty.next("B"))
        val suffix = prior.next("B")
        val mixed = prior.accept(suffix)
        val removed = prior.copy(membership = members.merge(Membership(setOf("B"), mapOf("B" to 1L))))
        assertSame(Receipt.Fenced, removed.decide(suffix, "bytes"))
        assertSame(Receipt.Fenced, removed.decide(mixed.next("C"), "bytes"))
        assertThrows(IllegalArgumentException::class.java) { removed.next("B") }
        assertEquals(removed, prior.observeMembership(removed.membership))
        assertNull(mixed.observeMembership(removed.membership))
        assertNull(removed.mergeCheckpoint(mixed))
        assertNull(mixed.mergeCheckpoint(removed))
        assertEquals(removed, removed.mergeCheckpoint(prior))
        assertEquals(removed, empty.copy(membership = removed.membership).accept(empty.next("B")))
        val self = MemoryStore(prior.copy(membership = Membership(members.joined, mapOf("C" to 0L))))
        assertNull(self.acknowledgement())
        assertSame(Receipt.Fenced, self.receive(prior.next("A"), "bytes", 1))
    }

    @Test fun mutationOfInputMapsCannotChangeSealedHeaderOrRestoreRemovedMembers() {
        val values = mutableMapOf("A" to 1L)
        val joined = mutableSetOf("A", "B")
        val cuts = mutableMapOf("B" to 0L)
        val member = Membership(joined, cuts)
        val header = ReplicaState(member, VersionVector(values)).next("A")
        values.clear()
        joined.clear()
        cuts.clear()
        assertEquals(1L, header.context["A"])
        assertEquals(setOf("A"), member.active)
        assertEquals(0L, member.cuts["B"])
    }

    private class MemoryStore(var committed: ReplicaState) : DeltaStore<Int> {
        override val actor = "C"
        var count = 0
        val digests = mutableMapOf<Dot, String>()
        var failCommit = false
        var projectionPending = false
        override fun committedState() = committed.takeUnless { projectionPending }

        override fun transaction(block: DeltaTransaction<Int>.() -> Receipt): Receipt {
            var staged = committed
            var total = count
            val retained = digests.toMutableMap()
            val result = object : DeltaTransaction<Int> {
                override val state get() = staged
                override fun retainedDigest(dot: Dot) = retained[dot]
                override fun apply(header: DeltaHeader, digest: String, payload: Int, result: Receipt.Apply) {
                    if (result.state.clears != staged.clears) total = 0
                    if (result.keepLearning) total += payload
                    retained[header.dot] = digest
                    staged = result.state
                }
            }.block()
            check(!failCommit)
            committed = staged
            count = total
            digests.putAll(retained)
            return result
        }
    }
}
