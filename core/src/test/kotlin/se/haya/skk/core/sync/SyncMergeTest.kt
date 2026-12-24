package se.haya.skk.core.sync

import org.junit.Assert.*
import org.junit.Test
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.BackupRecord.Usage
import se.haya.skk.core.dictionary.SkkDictionarySection
import se.haya.skk.core.sync.SyncMerge.merge

class SyncMergeTest {
    private val a = Candidate("personal", "かな", 0, "仮名", "注記", null, annotationIsPersonal = true)
    private val b = a.copy(text = "かな")
    private val c = a.copy(text = "カナ")
    private val use = Usage("かな", "仮名", null, "仮名", 1)
    private val initial = SyncData(listOf(a), listOf(use), history(3), mapOf("色" to "白", "future" to "opaque"))
    private val first = merge("A", null, initial, emptyList())
    private fun history(n: Int) = listOf(PredictionHistoryEntry("かな", "仮名", count = n, lastUsedSequence = 1))
    private fun SyncReplica.increment(n: Int) = data.copy(history = history(data.history.single().count + n))

    @Test fun concurrentPendingClearDropsLearningBeforeReceiptButStillClearsRemoteLearning() {
        val b = merge("B", null, initial, listOf(first))
        val clear = SyncChanges(clearHistory = true)
        val restore = SyncChanges(restore = true)
        val a = merge("A", first, initial.copy(history = history(2)), emptyList(), clear)
        val learned = initial.copy(history = history(1))
        val applied = merge("B", b, learned, listOf(a), clear)
        assertTrue(applied.historyEpoch > a.historyEpoch)
        assertTrue(applied.data.history.isEmpty())
        assertTrue(merge("A", a, a.data, listOf(applied)).data.history.isEmpty())
        assertEquals(history(1), merge("B", applied, learned, listOf(a)).data.history)
        assertEquals(history(1), merge("B", b, learned, listOf(first), clear).data.history)
        assertEquals(history(1), merge("B", b, learned, listOf(a), restore).data.history)
        val restored = merge("A", first, initial, emptyList(), restore)
        assertEquals(history(1), merge("B", b, learned, listOf(restored), clear).data.history)
    }

    @Test fun relearningAfterEvictionAddsAllUsesOnceEvenWhenLocalCountMatchesOrExceedsBaseline() {
        val previous = merge("A", first, first.increment(2), emptyList())
        for (n in listOf(1, 5, 6, Int.MAX_VALUE)) {
            val local = previous.data.copy(history = history(n))
            val changes = SyncChanges(insertedHistory = local.history.toSet())
            val uploaded = merge("A", previous, local, emptyList(), changes)
            val retry = merge("A", previous, local, listOf(SyncCodec.decode(SyncCodec.encode(uploaded))), changes)
            assertEquals(minOf(5L + n, Int.MAX_VALUE.toLong()).toInt(), uploaded.data.history.single().count)
            assertEquals(uploaded.data.history, retry.data.history)
        }
    }

    @Test fun relearningAfterSyncedEvictionContinuesOwnCounterRetainedByPeer() {
        val joined = merge("A", null, SyncData(), emptyList())
        val learned = merge("A", joined, SyncData(history = history(2)), emptyList())
        val peer = merge("B", null, SyncData(), listOf(learned))
        val newer = List(PredictionHistoryEntry.MAX_ENTRIES) { index ->
            PredictionHistoryEntry("かな", "語$index", lastUsedSequence = index + 2L)
        }
        val trimmed = merge("A", learned, SyncData(history = newer), listOf(peer))
        assertFalse(trimmed.data.history.any { it.surface == "仮名" })
        val entry = history(1).single().copy(lastUsedSequence = newer.size + 1L)
        val local = SyncData(history = trimmed.data.history.drop(1) + entry)
        val changes = SyncChanges(insertedHistory = setOf(entry))
        val updated = merge("B", peer, peer.increment(3), emptyList())
        for ((survivor, expected) in listOf(peer to 3, updated to 6)) {
            val uploaded = merge("A", trimmed, local, listOf(survivor), changes)
            assertEquals(expected, uploaded.data.history.last().count)
            val retry = merge("A", trimmed, local, listOf(uploaded, survivor), changes)
            assertEquals(uploaded.data.history, retry.data.history)
            val repeated = merge("A", uploaded, uploaded.data, listOf(survivor))
            assertEquals(uploaded.data.history, repeated.data.history)
        }
    }

    @Test fun predictionContextsShareCommitRankAcrossRoundTripAndRetry() {
        val word = PredictionHistoryEntry("かな", "仮名", lastUsedSequence = 12)
        val later = PredictionHistoryEntry("あと", "後", lastUsedSequence = 18)
        val local = SyncData(history = listOf(later, word.copy(previousWord = "前"), word.copy(suffix = "前"), word))
        val base = merge("A", null, SyncData(), emptyList())
        val uploaded = merge("A", base, local, emptyList())
        val decoded = SyncCodec.decode(SyncCodec.encode(uploaded))
        val retry = merge("A", base, local, listOf(decoded))
        for (replica in listOf(uploaded, decoded, retry)) {
            assertEquals(listOf(1L, 1L, 1L, 2L), replica.data.history.map { it.lastUsedSequence })
            assertEquals("後", replica.data.history.last().surface)
            assertTrue(replica.data.history.all { it.count == 1 })
        }
        val other = merge("B", null, SyncData(history = listOf(
            PredictionHistoryEntry("べつ", "別", lastUsedSequence = 18)
        )), listOf(retry))
        assertEquals(listOf(1L, 1L, 1L, 2L, 3L), other.data.history.map { it.lastUsedSequence })
    }

    @Test fun historyCapacityPrefersBaseEntryOverTiedContexts() {
        val word = PredictionHistoryEntry("かな", "仮名", lastUsedSequence = 1)
        val contexts = listOf(word.copy(previousWord = "前"), word.copy(suffix = "尾"), word.copy(opening = true))
        val newer = List(PredictionHistoryEntry.MAX_ENTRIES - 1) { index ->
            PredictionHistoryEntry("かな", "語$index", lastUsedSequence = index + 2L)
        }
        val olderReplica = merge("A", null, SyncData(history = listOf(word) + contexts), emptyList())
        val newerReplica = merge("B", null, SyncData(history = newer), listOf(merge("A", null, SyncData(), emptyList())))
        val peers = listOf(olderReplica, newerReplica)
        val merged = merge("C", null, SyncData(), peers)
        assertEquals(listOf(word) + newer, merged.data.history)
        assertArrayEquals(SyncCodec.encode(merged), SyncCodec.encode(merge("C", null, SyncData(), peers.reversed())))
    }

    @Test fun noChangesKeepIdenticalSnapshot() {
        val same = merge("A", first, initial, listOf(first))
        assertArrayEquals(SyncCodec.encode(first), SyncCodec.encode(same))
    }

    @Test fun join() {
        val local = initial.copy(
            candidates = listOf(b, a.copy(annotation = "別の注記", ordinal = 1)),
            history = history(5), settings = mapOf("色" to "赤"),
        )
        val joined = merge("B", null, local, listOf(first))
        assertEquals(initial.copy(candidates = listOf(a, b.copy(ordinal = 1)), history = history(5)), joined.data)
        assertEquals(initial, merge("B", null, local, listOf(first), takeShared = true).data)
        val edited = merge("B", joined, joined.data.copy(settings = mapOf("色" to "黒")), listOf(first))
        assertEquals(mapOf("色" to "黒", "future" to "opaque"), edited.data.settings)
    }

    @Test fun joinReregistrationPreservesOrderOfConcurrentCandidatesWithSameOrdinal() {
        val other = merge("B", null, SyncData(listOf(b)), emptyList())
        val peers = listOf(first, other)
        val expected = listOf(b, a.copy(ordinal = 1))
        assertEquals(expected, merge("C", null, SyncData(), peers).data.candidates)
        val joined = merge("C", null, SyncData(listOf(a)), peers,
            SyncChanges(deleted = listOf(a), registered = listOf(a)), confirmedJoin = true)
        assertEquals(expected, joined.data.candidates)
        val synced = merge("A", first, first.data, listOf(other, joined))
        assertEquals(expected, synced.data.candidates)
        assertTrue(synced.data.usage.isEmpty())
        assertTrue(synced.data.history.isEmpty())
    }

    @Test fun concurrentJoinReregistrationsChooseSameAnnotationRegardlessOfPeerOrder() {
        fun join(id: String, candidate: Candidate) = merge(id, null, SyncData(listOf(candidate)), listOf(first),
            SyncChanges(deleted = listOf(a), registered = listOf(candidate)), confirmedJoin = true)
        fun checkOrder(left: Candidate, right: Candidate) {
            val peers = listOf(join("B", left), join("C", right))
            for (order in listOf(peers, peers.reversed())) {
                assertEquals(listOf(right), merge("D", null, SyncData(), order).data.candidates)
            }
        }
        checkOrder(a.copy(annotation = "注記1"), a.copy(annotation = "注記2", annotationIsPersonal = false))
        checkOrder(a.copy(annotationIsPersonal = false), a)
    }

    @Test fun joinComparesTotalsIncludingSharedIncrements() {
        val learned = merge("A", first, first.increment(5), emptyList())
        val smaller = merge("B", null, initial.copy(history = history(7)), listOf(learned))
        val larger = merge("C", null, initial.copy(history = history(9)), listOf(smaller))
        assertEquals(history(8), smaller.data.history)
        assertEquals(history(9), larger.data.history)
        assertEquals(history(10), merge("A", learned, learned.increment(1), listOf(larger)).data.history)
    }

    @Test fun concurrentLearningAndFailedLocalCommit() {
        val joined = merge("B", null, SyncData(), listOf(first))
        val updated = merge("B", joined, joined.increment(2), listOf(first))
        val uploaded = merge("A", first, first.increment(4), listOf(updated))
        assertEquals(history(9), uploaded.data.history)
        val retry = merge("A", first, first.increment(5), listOf(updated, uploaded))
        assertEquals(history(10), retry.data.history)
        val peers = listOf(updated, retry, uploaded, first)
        assertArrayEquals(SyncCodec.encode(merge("C", null, SyncData(), peers)),
            SyncCodec.encode(merge("C", null, SyncData(), peers.reversed())))
        assertEquals(history(10), merge("B", updated, updated.data, peers).data.history)
    }

    @Test fun deletionAndExplicitRegistration() {
        val deleted = merge("A", first, initial.copy(candidates = emptyList()), emptyList())
        val stale = merge("B", null, initial, listOf(first))
        val changed = stale.data.copy(candidates = listOf(a.copy(annotation = "変更")))
        val learned = merge("B", stale, changed, listOf(deleted))
        assertTrue(learned.data.candidates.isEmpty())
        val restored = merge("B", learned, initial, listOf(deleted), SyncChanges(registered = listOf(a)))
        assertEquals(listOf(a), merge("A", deleted, deleted.data, listOf(restored, stale)).data.candidates)
    }

    @Test fun replacementRetainsOnlyExplicitOfflineAddition() {
        val replaced = merge("A", first, initial.copy(candidates = listOf(b)), emptyList(),
            SyncChanges(replaceDictionary = true))
        val offline = merge("B", null, initial, listOf(first))
        val pending = initial.copy(candidates = listOf(a, c.copy(ordinal = 1)))
        val result = merge("B", offline, pending, listOf(replaced), SyncChanges(registered = listOf(c)))
        assertEquals(initial.copy(candidates = listOf(b, c.copy(ordinal = 1))), result.data)
    }

    @Test fun clearAndRestoreDiscardUnseenHistory() {
        val offline = merge("B", null, initial, listOf(first))
        val pending = initial.copy(history = history(6) + PredictionHistoryEntry("あ", "亜"))
        val cleared = merge("A", first, initial.copy(history = emptyList()), emptyList(),
            SyncChanges(clearHistory = true))
        assertEquals(cleared.data, merge("B", offline, pending, listOf(cleared)).data)
        val restored = merge("A", cleared, SyncData(), emptyList(), SyncChanges(restore = true))
        assertEquals(SyncData(settings = initial.settings), merge("B", offline, pending, listOf(restored)).data)
    }

    @Test fun deletionResetsExpandedUsageAndAllContextsAcrossReplacement() {
        val expanded = use.copy(committedText = "展開", lastUsedSequence = 2)
        val date = use.copy(dateExpression = true, lastUsedSequence = 3)
        val okuri = use.copy(okuriCondition = "く", lastUsedSequence = 4)
        val contexts = history(3) + history(2).single().copy(previousWord = "前") +
            history(1).single().copy(opening = true) + history(4).single().copy(suffix = "尾")
        val start = merge("A", null, initial.copy(usage = listOf(use, expanded, date, okuri),
            history = contexts), emptyList())
        val stale = merge("B", null, start.data, listOf(start))
        val retained = listOf(date.copy(lastUsedSequence = 1), okuri.copy(lastUsedSequence = 2))
        val after = SyncData(usage = retained, settings = initial.settings)
        val deleted = merge("A", start, after, emptyList(), SyncChanges(deleted = listOf(a)))
        assertEquals(after, deleted.data)
        val replaced = merge("A", deleted, after.copy(candidates = listOf(b)), listOf(stale),
            SyncChanges(replaceDictionary = true))
        val decoded = SyncCodec.decode(SyncCodec.encode(replaced))
        val recovered = merge("B", stale, stale.data.copy(history = history(99)), listOf(decoded))
        assertEquals(after.copy(candidates = listOf(b)), recovered.data)
    }

    @Test fun deletionOrderRelativeToReplacementDeterminesWhetherCandidateSurvives() {
        val local = initial.copy(history = history(1))
        for (restore in listOf(false, true)) {
            val before = SyncChanges(replaceDictionary = !restore, restore = restore, deleted = listOf(a))
            val replaced = merge("A", first, local, emptyList(), before)
            assertEquals(initial.copy(usage = emptyList(), history = emptyList()), replaced.data)

            val after = before.copy(deletedAfterReplace = listOf(a))
            val promoted = merge("A", first, local, emptyList(), after)
            assertEquals(SyncData(settings = initial.settings), promoted.data)
            assertTrue(merge("A", promoted, local, listOf(first)).data.candidates.isEmpty())

            val registered = merge("A", first, local, emptyList(), after.copy(registered = listOf(a)))
            assertEquals(local, registered.data)
        }
    }

    @Test fun ordinaryLearningBeforeUploadCannotUndoPendingDeletion() {
        val promoted = initial.copy(
            candidates = listOf(a.copy(annotation = null, annotationIsPersonal = false)),
            usage = listOf(use.copy(committedText = "展開")),
            history = history(1) + history(1).single().copy(previousWord = "前"),
        )
        val deleted = merge("A", first, promoted, emptyList(), SyncChanges(deleted = listOf(a)))
        val expected = SyncData(settings = initial.settings)
        assertEquals(expected, deleted.data)
        assertEquals(expected, merge("B", null, SyncData(), listOf(first, deleted)).data)
    }

    @Test fun registrationAllowsFreshLearningWithoutRevivingStaleCounts() {
        val deleted = merge("A", first, SyncData(), emptyList(), SyncChanges(deleted = listOf(a)))
        val fresh = initial.copy(history = history(1))
        val registered = merge("A", deleted, fresh, listOf(first), SyncChanges(registered = listOf(a)))
        assertEquals(fresh, merge("C", null, SyncData(), listOf(first, registered)).data)
        val sameBatch = merge("A", first, fresh, emptyList(),
            SyncChanges(registered = listOf(a), deleted = listOf(a)))
        assertEquals(fresh, sameBatch.data)
    }

    @Test fun oldDeletionDoesNotEraseLearningAfterRegistration() {
        val offline = merge("B", null, initial, listOf(first))
        val deletion = SyncChanges(deleted = listOf(a))
        val published = merge("B", offline, SyncData(), emptyList(), deletion)
        val deleted = merge("A", first, SyncData(), emptyList(), deletion)
        val fresh = initial.copy(history = history(1))
        val separate = merge("A", deleted, fresh, emptyList(), SyncChanges(registered = listOf(a)))
        val together = merge("A", first, fresh, emptyList(), deletion.copy(registered = listOf(a)))
        for (replica in listOf(separate, together)) {
            val current = SyncCodec.decode(SyncCodec.encode(replica))
            assertEquals(fresh, merge("B", offline, SyncData(), listOf(current), deletion).data)
            assertEquals(fresh, merge("A", current, fresh, listOf(published)).data)
            assertEquals(fresh, merge("B", published, published.data, listOf(current)).data)
            val again = merge("A", current, SyncData(), listOf(published), deletion)
            assertTrue(again.data.history.isEmpty())
            assertTrue(again.data.usage.isEmpty())
        }
    }

    @Test fun replacementWithoutDeletionRetainsStats() {
        val replaced = merge("A", first, initial.copy(candidates = emptyList()), emptyList(),
            SyncChanges(replaceDictionary = true))
        assertEquals(initial.copy(candidates = emptyList()), replaced.data)
        for (special in listOf(a.copy(dateExpression = true), a.copy(okuriCondition = "く"))) {
            val deleted = merge("A", first, initial, emptyList(), SyncChanges(deleted = listOf(special)))
            assertEquals(initial, deleted.data)
        }
    }

    @Test fun codecRoundTripAndRejection() {
        val date = a.copy(entryKey = "かk", text = "(skk-current-date)", okuriCondition = "く",
            dateExpression = true, section = SkkDictionarySection.OKURI_ARI)
        val replica = merge("A", first, first.increment(2).copy(candidates = listOf(date)), emptyList())
        val encoded = SyncCodec.encode(replica)
        val decoded = SyncCodec.decode(encoded)
        assertEquals(replica.data, decoded.data)
        assertArrayEquals(encoded, SyncCodec.encode(decoded))
        assertThrows(IllegalArgumentException::class.java) { SyncCodec.decode(encoded + 0.toByte()) }
        assertThrows(IllegalArgumentException::class.java) { SyncCodec.decode(encoded.clone().apply { this[7] = 2 }) }
        assertThrows(Exception::class.java) { SyncCodec.decode(encoded.copyOf(encoded.size - 1)) }
        assertThrows(IllegalArgumentException::class.java) { SyncCodec.decode(ByteArray(SyncCodec.MAX_BYTES + 1)) }
    }
}
