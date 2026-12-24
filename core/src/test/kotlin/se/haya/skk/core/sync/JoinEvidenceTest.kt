package se.haya.skk.core.sync

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.BackupRecord.Candidate
import se.haya.skk.core.dictionary.BackupRecord.Usage
import se.haya.skk.core.sync.SyncMerge.merge

class JoinEvidenceTest {
    private val a = Candidate("personal", "かな", 0, "仮名", null, null)
    private val b = a.copy(text = "カナ", ordinal = 1)
    private val use = Usage(a.entryKey, a.text, null, a.text, 1)
    private val history = PredictionHistoryEntry(a.entryKey, a.text, count = 3, lastUsedSequence = 1)
    private val data = SyncData(listOf(a, b), listOf(use), listOf(history))
    private val first = merge("A", null, data, emptyList())
    private val confirmed = first.reregister(a, b)

    private fun SyncReplica.reregister(vararg candidates: Candidate) = merge(id, this, data, emptyList(),
        SyncChanges(deleted = candidates.toList(), registered = candidates.toList()))

    private fun evidence(vararg peers: SyncReplica) = JoinEvidence.decode(JoinEvidence.capture(peers.toList()).encode())

    @Test fun unrelatedRemoteEditsStillAllowDeletionOfConfirmedGeneration() {
        val changed = merge("A", confirmed, data.copy(settings = mapOf("色" to "白")), emptyList())
        val peers = listOf(first, changed)
        val deletion = SyncChanges(deleted = listOf(a.copy(annotation = "手元の注記", ordinal = 2)))
        val joined = merge("B", null, SyncData(), peers, evidence(confirmed).filter(peers, deletion), confirmedJoin = true)
        assertEquals(SyncData(listOf(b.copy(ordinal = 0)), settings = changed.data.settings), joined.data)
        assertEquals(joined.data, merge("A", changed, changed.data, listOf(joined)).data)
    }

    @Test fun localReregistrationAfterDeletionReplacesOldLearning() {
        val peers = listOf(confirmed)
        val fresh = data.copy(history = listOf(history.copy(count = 1)))
        val changes = SyncChanges(deleted = listOf(a), registered = listOf(a))
        val joined = merge("B", null, fresh, peers, evidence(confirmed).filter(peers, changes), confirmedJoin = true)
        assertEquals(fresh, joined.data)
        assertEquals(fresh, merge("A", confirmed, confirmed.data, listOf(joined)).data)
    }

    @Test fun mixedDeletionsKeepOnlyReregisteredWordAndItsNewLearning() {
        val current = confirmed.reregister(a)
        val peers = listOf(current, confirmed)
        val deletion = SyncChanges(deleted = listOf(a, b))
        val changes = evidence(confirmed).filter(peers, deletion)
        assertEquals(listOf(b), changes.deleted)
        val joined = merge("B", null, SyncData(), peers, changes, confirmedJoin = true)
        assertEquals(data.copy(candidates = listOf(a)), joined.data)
        assertEquals(current.resets[a.key()], joined.resets[a.key()])
        assertEquals(joined.data, merge("A", current, current.data, listOf(joined)).data)
    }

    @Test fun tombstoneGenerationSurvivesConfirmationAndLaterRegistrationIsProtected() {
        val deletion = SyncChanges(deleted = listOf(a))
        val deleted = merge("A", confirmed, SyncData(listOf(b)), emptyList(), deletion)
        val tombstone = evidence(confirmed, deleted)
        assertEquals(deletion, tombstone.filter(listOf(deleted), deletion))
        val current = merge("A", deleted, data, emptyList(), SyncChanges(registered = listOf(a)))
        assertTrue(tombstone.filter(listOf(current), deletion).deleted.isEmpty())
        assertTrue(tombstone.filter(listOf(first), deletion).deleted.isEmpty())
        assertTrue(evidence(first).filter(listOf(confirmed), deletion).deleted.isEmpty())
    }

    @Test fun dictionaryReplacementProtectsGenerationZeroAndKeepsIndependentOperations() {
        val replacement = merge("A", confirmed, data, emptyList(), SyncChanges(replaceDictionary = true))
        val peers = listOf(confirmed, replacement)
        val changes = SyncChanges(deleted = listOf(a), clearHistory = true, registered = listOf(b))
        for (prior in listOf(first, confirmed)) {
            val filtered = evidence(prior).filter(peers, changes)
            assertEquals(changes.copy(deleted = emptyList()), filtered)
            val joined = merge("B", null, SyncData(), peers, filtered, confirmedJoin = true)
            assertEquals(data.copy(history = emptyList()), joined.data)
        }
        for (restore in listOf(true, false)) {
            val local = changes.copy(restore = restore, replaceDictionary = !restore, deletedAfterReplace = listOf(a))
            assertEquals(local, evidence(first).filter(peers, local))
        }
        assertEquals(changes, evidence(confirmed, replacement).filter(peers.reversed(), changes))
    }

    @Test fun identitySeparatesFieldBoundariesOkuriAndDateExpressions() {
        val words = listOf(a, a.copy(entryKey = "か", text = "な仮名"), a.copy(okuriCondition = "く"),
            a.copy(dateExpression = true))
        val source = merge("A", null, SyncData(words), emptyList()).reregister(*words.toTypedArray())
        val current = source.reregister(a)
        val changes = SyncChanges(deleted = words)
        assertEquals(words.drop(1), evidence(source).filter(listOf(current), changes).deleted)
    }

    @Test fun encodingIsCanonicalBoundedAndRejectsInvalidRecords() {
        val bytes = JoinEvidence.capture(listOf(first, confirmed)).encode()
        assertArrayEquals(bytes, evidence(confirmed, first).encode())
        assertFalse(bytes.decodeToString().contains(a.entryKey))
        assertFalse(bytes.decodeToString().contains(a.text))
        fun reject(invalid: ByteArray) {
            assertThrows(IllegalArgumentException::class.java) { JoinEvidence.decode(invalid) }
        }
        reject(bytes + 0.toByte())
        reject(bytes.copyOf(bytes.size - 1))
        reject(ByteArray(JoinEvidence.MAX_BYTES + 1))
        reject(bytes.clone().apply { ByteBuffer.wrap(this).putInt(0, 2) })
        reject(bytes.clone().apply { ByteBuffer.wrap(this).putLong(4, 1L) })
        reject(bytes.clone().apply { ByteBuffer.wrap(this).putInt(16, Int.MAX_VALUE) })
        reject(bytes.clone().apply { ByteBuffer.wrap(this).putLong(size - 8, 0L) })
        reject(bytes.clone().apply { copyInto(this, size - 40, size - 80, size - 40) })
    }
}
