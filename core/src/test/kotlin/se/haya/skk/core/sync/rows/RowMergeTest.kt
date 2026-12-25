package se.haya.skk.core.sync.rows

import org.junit.Assert.*
import org.junit.Test
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.BackupRecord.Usage
import se.haya.skk.core.sync.checkpoint.CheckpointRow.History
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Setting
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Use
import se.haya.skk.core.sync.checkpoint.CheckpointRow.Word
import se.haya.skk.core.sync.delta.VersionVector
import se.haya.skk.core.sync.rows.RowMerge.local
import se.haya.skk.core.sync.rows.RowMerge.merge

class RowMergeTest {
    private val epochs = RowEpochs()
    private val first = RowStamp(1, "A")
    private val second = RowStamp(2, "B")
    private val third = RowStamp(3, "C")
    private val word = Word(Candidate("personal", "かな", 3, "仮名", "共有", null, entryOrder = 8))
    private val use = Use(Usage("かな", "仮名", null, "展開", 5))
    private val history = History(PredictionHistoryEntry("かな", "仮名", count = 3, lastUsedSequence = 5))
    private val saved = local(word, first, epochs)!!
    private val baseline = local(history, first, epochs, joining = true)!!
    private val deleted = local(word.copy(deleted = true), second, epochs, saved)!!
    private val marker = RowMerge.reset(deleted)!!
    private val SyncRow.count get() = (record as History).value.count

    @Test fun joinKeepsSharedOrderAndSettingsAndAddsUniqueWords() {
        val edited = word.copy(value = word.value.copy(ordinal = 0, entryOrder = 1, annotation = "端末"))
        assertEquals(saved, local(edited, second, epochs, saved, joining = true))
        val other = local(word.copy(value = word.value.copy(ordinal = 4, text = "かな")), second, epochs, joining = true)!!
        val tied = local(word.copy(value = word.value.copy(text = "カナ")), third, epochs)!!
        val order = listOf(tied, saved, other)
        assertEquals(order, order.reversed().sortedWith(RowMerge.wordOrder))
        assertEquals(order, order.sortedWith(RowMerge.wordOrder))

        val shared = local(Setting("色", "白"), first, epochs)!!
        val setting = Setting("色", "青")
        assertEquals(shared, local(setting, second, epochs, shared, joining = true))
        val a = local(Setting("色", null), RowStamp(2, "A"), epochs, shared)!!
        val b = local(setting, second, epochs, shared)!!
        assertEquals(b, merge(a, b, epochs))
        assertEquals(b, merge(b, a, epochs))
        assertEquals(a, merge(shared, a, epochs))
    }

    @Test fun sharingHistoryUsesMaximumThenAddsOnlyFreshIncrementsOnce() {
        val learned = local(history, second, epochs, baseline, increment = 5)!!
        val smaller = local(history.copy(value = history.value.copy(count = 7)), third, epochs, learned, joining = true)!!
        assertEquals(8, smaller.count)
        val larger = local(history.copy(value = history.value.copy(count = 9)), RowStamp(4, "C"),
            epochs, smaller, joining = true)!!
        assertEquals(9, larger.count)
        val a = local(history, RowStamp(5, "A"), epochs, larger, increment = 3)!!
        val b = local(history, RowStamp(5, "B"), epochs, larger, increment = 2)!!
        val b2 = local(history, RowStamp(6, "B"), epochs, b, increment = 1)!!
        val inputs = listOf(a, b, learned, baseline, b2, smaller, b2, a)
        val merged = inputs.reduce { left, right -> merge(left, right, epochs)!! }
        assertEquals(15, merged.count)
        assertEquals(merged, inputs.reversed().reduce { left, right -> merge(left, right, epochs)!! })
        assertEquals(merged, merge(a, merge(b2, larger, epochs)!!, epochs))
        assertEquals(merged, merge(merged, merged, epochs))
        val saturated = local(history, RowStamp(7, "A"), epochs, merged, increment = Int.MAX_VALUE)!!
        assertEquals(Int.MAX_VALUE, merge(saturated, b2, epochs)!!.count)
    }

    @Test fun deletionSuppressesStaleLearningUntilAnObservedExplicitRegistration() {
        val pending = local(word, third, epochs, saved, registered = true)!!
        assertEquals(deleted, merge(pending, deleted, epochs))
        assertEquals(deleted, merge(deleted, pending, epochs))
        assertEquals(deleted, local(word, third, epochs, deleted, marker))
        assertEquals(deleted, local(word, third, epochs, deleted, marker, registered = true, observedReset = RowStamp()))
        val registered = local(word, third, epochs, deleted, marker, registered = true)!!
        assertEquals(1L, (registered.record as Word).generation)
        val renewed = RowMerge.reset(registered)!!
        val late = local(word.copy(deleted = true), RowStamp(10, "D"), epochs, saved)!!
        assertEquals(registered, merge(registered, late, epochs))
        assertEquals(renewed, merge(RowMerge.reset(late), renewed, epochs))
        assertEquals(renewed, merge(renewed, RowMerge.reset(late)!!, epochs))
        val newHistory = local(history, RowStamp(4, "A"), epochs, baseline, renewed, increment = 1)!!
        assertEquals(1, newHistory.count)
        assertEquals(newHistory, merge(newHistory, baseline, epochs, renewed))
        assertEquals(newHistory, merge(baseline, newHistory, epochs, renewed))
        assertEquals(newHistory, local(history, RowStamp(9, "D"), epochs, newHistory, renewed,
            observedReset = RowStamp(), increment = 10))
    }

    @Test fun joinDoesNotAttributeExistingLocalLearningToSharedReregistration() {
        val registered = local(word, third, epochs, deleted, marker, registered = true)!!
        val renewed = RowMerge.reset(registered)!!
        val now = RowStamp(5, "D")
        for (record in listOf(use, history)) {
            assertNull(local(record, now, epochs, origin = renewed, joining = true))
            val fresh = local(record, now, epochs, origin = renewed, joining = true, observedReset = renewed.stamp)!!
            assertEquals(record, fresh.record)
            assertEquals(renewed.stamp, fresh.reset)
        }
        val shared = local(history, RowStamp(4, "C"), epochs, origin = renewed, increment = 1)!!
        assertEquals(shared, local(history, now, epochs, shared, renewed, joining = true))
        assertEquals(3, local(history, now, epochs, shared, renewed, joining = true, observedReset = renewed.stamp)!!.count)
    }

    @Test fun resetMatchesExpandedUsesAndEveryPredictionContextEvenAfterDictionaryReplacement() {
        val entries = listOf(use, use.copy(value = use.value.copy(committedText = "別の展開")), history,
            History(history.value.copy(previousWord = "前")), History(history.value.copy(suffix = "尾")),
            History(history.value.copy(opening = true)))
        val replacement = epochs.copy(dictionary = third)
        for (record in entries) {
            val value = local(record, first, epochs)!!
            assertEquals(saved.key, value.originKey)
            assertEquals(saved.key, marker.originKey)
            assertNull(merge(value, value, epochs, marker))
            assertNull(local(record, third, epochs, origin = marker))
            assertNull(merge(null, value, replacement, marker))
            assertEquals(value, merge(null, value, replacement))
        }
        val conditional = local(Use(use.value.copy(okuriCondition = "く")), first, epochs)!!
        assertNotEquals(saved.key, conditional.originKey)
        assertEquals(conditional, merge(null, conditional, epochs))
        assertEquals(marker, merge(null, marker, replacement))
        val fresh = local(use, RowStamp(4, "B"), replacement, origin = marker)!!
        assertEquals(fresh, merge(null, fresh, replacement, marker))
    }

    @Test fun onlyPendingExplicitRegistrationMayCrossReplacementAndRestoreDropsAllDictionaryData() {
        val replacement = epochs.copy(dictionary = second)
        assertNull(merge(null, saved, replacement))
        assertNull(local(word, third, replacement, saved, observed = epochs))
        assertNull(local(word.copy(deleted = true), third, replacement, saved, observed = epochs))
        val explicit = local(word, third, replacement, saved, registered = true, observed = epochs)!!
        assertEquals(replacement, explicit.epochs)
        assertEquals(explicit, merge(explicit, deleted, replacement))
        assertEquals(baseline, merge(null, baseline, replacement))
        val restored = replacement.copy(restore = third)
        for (row in listOf(explicit, deleted, marker, baseline, local(use, first, epochs)!!)) {
            assertNull(merge(null, row, restored))
        }
        assertNull(local(word, RowStamp(4, "D"), restored, registered = true, observed = epochs))
        val setting = local(Setting("未知", "保存"), first, epochs)!!
        assertEquals(setting, merge(null, setting, restored))
    }

    @Test fun pendingRegistrationPreservesReplacementOrderAndAnnotationForDuplicateWord() {
        val replacement = epochs.copy(dictionary = second)
        val shared = local(word, second, replacement)!!
        val pending = word.copy(value = word.value.copy(ordinal = 0, entryOrder = 1, annotation = "端末"))
        assertEquals(shared, local(pending, third, replacement, shared, registered = true, observed = epochs))
        assertEquals(pending, local(pending, third, replacement, shared, registered = true)!!.record)
    }

    @Test fun simultaneousClearsInvalidateBothLearningBranchesButKeepUsage() {
        val a = RowEpochs(clears = VersionVector(mapOf("A" to 2)))
        val b = RowEpochs(clears = VersionVector(mapOf("B" to 3)))
        val both = RowEpochs(clears = a.clears.merge(b.clears))
        val fromA = local(history, second, a, baseline, increment = 1)!!
        val fromB = local(history, third, b, baseline, increment = 2)!!
        assertNull(merge(fromA, fromB, both))
        assertNull(merge(fromB, fromA, both))
        assertNull(local(history, third, both, fromA, increment = 8, observed = a))
        val newHistory = local(history, RowStamp(4, "A"), both, fromB, increment = 1)!!
        assertEquals(1, newHistory.count)
        assertEquals(newHistory, merge(newHistory, fromA, both))
        val usage = local(use, first, epochs)!!
        assertEquals(usage, merge(null, usage, both))
    }

    @Test fun cutoffIsMonotonicAcrossReplacementAndResetsWithHistory() {
        val base = RowMerge.cutoff(baseline)
        val later = RowMerge.cutoff(local(history, second, epochs)!!)
        assertEquals(base, RowCodec.decode(RowCodec.encode(base)))
        assertTrue(RowMerge.discarded(baseline, base))
        assertFalse(RowMerge.discarded(local(history, second, epochs)!!, base))
        val replaced = epochs.copy(dictionary = third)
        assertEquals(later, merge(base, later, replaced))
        assertEquals(later, merge(later, base, replaced))
        assertNull(merge(base, later, epochs.copy(clears = VersionVector(mapOf("C" to 1L)))))
        assertNull(merge(base, later, epochs.copy(restore = third)))
        val context = RowMerge.cutoff(local(History(history.value.copy(previousWord = "前")), first, epochs)!!)
        assertEquals(base, merge(base, context, epochs))
        assertEquals(base, merge(context, base, epochs))
    }
}
