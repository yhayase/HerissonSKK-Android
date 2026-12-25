package se.haya.skk.core.sync.rows

import org.junit.Assert.*
import org.junit.Test
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.sync.checkpoint.CheckpointRow.History
import se.haya.skk.core.sync.checkpoint.CheckpointRow.HistoryCutoff
import se.haya.skk.core.sync.delta.VersionVector
import se.haya.skk.core.sync.rows.RowMerge.local
import se.haya.skk.core.sync.rows.RowMerge.merge
import se.haya.skk.core.sync.rows.RowMerge.prune

class HistoryPruningTest {
    private val epochs = RowEpochs()
    private val entry = PredictionHistoryEntry("かな", "カナ", lastUsedSequence = 5)
    private val x = History(entry)
    private val a = RowStamp(1, "A")
    private val b = RowStamp(1, "B")
    private val c = RowStamp(1, "C")
    private val boundary = RowMerge.cutoff(local(History(entry.copy(surface = "別")), b, epochs)!!)

    private fun receive(vararg rows: SyncRow): SyncRow? {
        var cutoff: SyncRow? = null
        var result: SyncRow? = null
        for (row in rows) {
            if (row.record is HistoryCutoff) {
                cutoff = merge(cutoff, row, epochs)!!
                if (result != null) result = prune(result, cutoff)
            } else {
                val incoming = if (cutoff != null) prune(row, cutoff) ?: continue else row
                result = merge(result, incoming, epochs)
            }
        }
        return result
    }

    @Test fun cutoffAndTwoConcurrentActorsConvergeInEveryOrderAndAcrossCheckpoint() {
        for (joining in listOf(false, true)) {
            val left = local(History(entry.copy(katakana = true, count = if (joining) 9 else 1)),
                a, epochs, joining = joining)!!
            val right = local(x, c, epochs, joining = joining)!!
            val merged = merge(left, right, epochs)!!
            val combined = (merged.record as History).value
            assertEquals(if (joining) 9 else 2, combined.count)
            assertTrue(combined.katakana)
            val checkpoint = RowCodec.decode(RowCodec.encode(merged))
            val permutations = listOf(
                arrayOf(left, right, boundary), arrayOf(right, left, boundary),
                arrayOf(left, boundary, right), arrayOf(right, boundary, left),
                arrayOf(boundary, left, right), arrayOf(boundary, right, left),
                arrayOf(checkpoint, boundary), arrayOf(boundary, checkpoint),
                arrayOf(boundary, left, checkpoint, right, left, boundary),
            )
            for (order in permutations) {
                val result = receive(*order)!!
                assertEquals(setOf("C"), result.historyActors)
                assertEquals(x, result.record)
                assertArrayEquals(RowCodec.encode(right), RowCodec.encode(result))
            }
        }
    }

    @Test fun ownNewLearningDoesNotAdoptForeignCountBaseOrKatakanaAndCanRestartAfterPruning() {
        val baseline = local(History(entry.copy(katakana = true, count = 12)), a, epochs, joining = true)!!
        val learned = local(baseline.record, c, epochs, baseline, increment = 3, katakanaLearned = false)!!
        val retained = prune(learned, boundary)!!
        assertEquals(entry.copy(count = 3), (retained.record as History).value)
        assertEquals(0, retained.base)
        val repeated = local(x, RowStamp(2, "A"), epochs, retained, increment = 1)!!
        val expected = entry.copy(count = 4)
        assertEquals(expected, (repeated.record as History).value)
        assertEquals(repeated, receive(learned, boundary, repeated, learned))
        assertEquals(repeated, receive(repeated, baseline, learned, boundary))
        assertEquals(1L, repeated.increments["A"])
        assertEquals(3L, repeated.increments["C"])
        assertEquals(0, repeated.base)
    }

    @Test fun cutoffUsesEachActorsOwnSequenceAndIgnoresOtherClearAndRestoreEpochs() {
        val earlier = local(History(entry.copy(lastUsedSequence = 4)), b, epochs, increment = 7)!!
        val later = local(History(entry.copy(lastUsedSequence = 6)), b, epochs, increment = 7)!!
        val survivor = local(x, c, epochs, increment = 2)!!
        val merged = merge(earlier, survivor, epochs)!!
        assertEquals(survivor, prune(merged, boundary))
        assertEquals(merge(later, survivor, epochs), receive(later, survivor, boundary))
        assertNull(prune(earlier, RowMerge.cutoff(earlier)))
        for (other in listOf(epochs.copy(restore = a), epochs.copy(clears = VersionVector(mapOf("A" to 1L))))) {
            val otherBoundary = RowMerge.cutoff(local(x, b, other)!!)
            assertEquals(merged, prune(merged, otherBoundary))
        }
    }

    @Test fun fullyCoveredJoinDoesNotRefreshForeignContribution() {
        val learned = local(x, a, epochs, increment = 7)!!
        val duplicate = local(History(entry.copy(count = 5)), c, epochs, learned, joining = true)!!
        assertEquals(learned, duplicate)
        val katakana = local(History(entry.copy(count = 5, katakana = true)), c, epochs, learned, joining = true)!!
        assertEquals(learned.stamp, katakana.stamp)
        assertEquals(learned.increments, katakana.increments)
        assertEquals(entry.copy(count = 7, katakana = true), (katakana.record as History).value)
        assertNull(prune(katakana, boundary))
    }

    @Test fun coveredKatakanaJoinUsesTheObservedIncrementRankAndConvergesAcrossCutoff() {
        val replay = History(entry.copy(katakana = true))
        val increment = local(x, a, epochs, increment = 1)!!
        val base = local(x, a, epochs, joining = true)!!
        val joined = local(replay, c, epochs, increment, joining = true)!!
        val independent = local(replay, c, epochs, base, joining = true)!!
        assertEquals(replay, independent.record)
        assertEquals(independent.record, joined.record)
        assertEquals(increment.increments, joined.increments)
        assertEquals(0, joined.base)
        assertEquals(setOf("A", "C"), joined.historyActors)
        val checkpoint = RowCodec.decode(RowCodec.encode(joined))
        assertEquals(joined, checkpoint)
        assertNull(prune(checkpoint, boundary))
        assertEquals(replay, prune(independent, boundary)!!.record)
        val other = local(x, RowStamp(2, "D"), epochs, increment = 1)!!
        val combined = merge(checkpoint, other, epochs)!!
        for (inputs in listOf(
            arrayOf(checkpoint, other, boundary), arrayOf(other, checkpoint, boundary),
            arrayOf(checkpoint, boundary, other), arrayOf(other, boundary, checkpoint),
            arrayOf(boundary, checkpoint, other), arrayOf(boundary, other, checkpoint),
            arrayOf(combined, boundary), arrayOf(boundary, combined),
        )) {
            assertEquals(other, receive(*inputs))
        }
    }

    @Test fun laterPlainLearningByJoiningActorDoesNotPromoteCoveredKatakana() {
        val learned = local(x, a, epochs, increment = 1)!!
        val joined = local(History(entry.copy(katakana = true)), c, epochs, learned, joining = true)!!
        val later = RowStamp(2, "C")
        val plain = local(x, later, epochs, increment = 1)!!
        val updated = local(joined.record, later, epochs, joined, increment = 1, katakanaLearned = false)!!
        assertEquals(entry.copy(count = 2, katakana = true), (updated.record as History).value)
        val checkpoint = RowCodec.decode(RowCodec.encode(updated))
        assertEquals(updated, checkpoint)
        assertEquals(updated, merge(joined, plain, epochs))
        assertEquals(updated, merge(plain, joined, epochs))
        for (inputs in listOf(
            arrayOf(joined, plain, boundary), arrayOf(plain, joined, boundary),
            arrayOf(joined, boundary, plain), arrayOf(plain, boundary, joined),
            arrayOf(boundary, joined, plain), arrayOf(boundary, plain, joined),
            arrayOf(checkpoint, boundary), arrayOf(boundary, checkpoint),
            arrayOf(checkpoint, joined, boundary, checkpoint, plain, joined),
        )) {
            assertArrayEquals(RowCodec.encode(plain), RowCodec.encode(receive(*inputs)!!))
        }
        val actual = local(x, RowStamp(3, "C"), epochs, updated, increment = 1, katakanaLearned = true)!!
        val retained = receive(checkpoint, actual, boundary, joined, checkpoint)!!
        assertEquals(entry.copy(count = 2, katakana = true), (retained.record as History).value)
        assertEquals(setOf("C"), retained.historyActors)
    }

    @Test fun newerIncrementFromSupportingActorDoesNotRefreshCoveredRank() {
        val learned = local(x, a, epochs)!!
        val joined = local(History(entry.copy(katakana = true)), c, epochs, learned, joining = true)!!
        val later = local(x, RowStamp(2, "A"), epochs, joined, increment = 1, katakanaLearned = false)!!
        assertEquals(setOf("A", "C"), later.historyActors)
        val retained = prune(later, boundary)!!
        assertEquals(setOf("A"), retained.historyActors)
        assertEquals(entry.copy(count = 2), (retained.record as History).value)
    }

    @Test fun coveredKatakanaEvidenceCannotExistWithoutItsSupportingRank() {
        val learned = local(x, a, epochs, increment = 2)!!
        val joined = local(History(entry.copy(katakana = true)), c, epochs, learned, joining = true)!!
        val evidence = joined.coveredKatakana!!
        for (invalid in listOf(evidence.copy(support = RowStamp(1, "Z")), evidence.copy(sequence = evidence.sequence + 1))) {
            assertThrows(IllegalArgumentException::class.java) { joined.copy(coveredKatakana = invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { evidence.copy(support = c) }
    }
}
