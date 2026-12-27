package se.haya.skk.dictionary

import android.content.Context
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.SkkDictionaryCodec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PredictionHistoryDeltaTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val name = "history-delta-${UUID.randomUUID()}.db"

    @After fun cleanup() { context.deleteDatabase(name) }

    @Test fun `確定した可視行と書込前後の版と同期期限を返す`() {
        open().use { repository ->
            repository.recordPredictionHistory("かな", "カナ", null, false) { true }
            repository.recordPredictionHistory("べつ", "別", null, false) { true }
            val baseRevision = repository.dictionaryRevision()

            val delta = repository.recordPredictionHistoryDelta(
                "かな", "カナ", "前", true, suffix = "末尾", opening = true,
            ) { true }

            assertEquals(baseRevision, delta.baseRevision)
            assertEquals(baseRevision + 1, delta.targetRevision)
            assertEquals(repository.dictionaryRevision(), delta.targetRevision)
            assertFalse(delta.invalidate)
            assertTrue(delta.removed.isEmpty())
            assertEquals(repository.syncSchedule().reservation(), delta.syncDeadline)
            assertNotNull(delta.syncDeadline)
            val single = PredictionHistoryEntry("かな", "カナ", lastUsedSequence = 3)
            assertEquals(setOf(
                single.copy(count = 2, katakana = true),
                single.copy(previousWord = "前"),
                single.copy(suffix = "尾"),
                single.copy(suffix = "末尾"),
                single.copy(opening = true),
            ), delta.upserts.toSet())
            assertEquals(repository.allPredictionHistory(delta.targetRevision).filter { it.reading == "かな" }.toSet(),
                delta.upserts.toSet())
        }
    }

    @Test fun `非表示の学習行と押し出した非表示行を差分に含めない`() {
        open().use { repository ->
            val system = repository.importSystem("system", "辞書", SkkDictionaryCodec.parseText("かな /非表示/"))
            val personal = repository.listSources().single { it.id == "personal" }
            repository.deleteCandidate(DeleteCandidateRequest(personal.generation, listOf(
                StoredCandidateOriginRef(system.id, system.generation, CandidateOriginKind.STORED_SYSTEM, "かな", "非表示", null),
            )), emptyMap())
            val hidden = repository.recordPredictionHistoryDelta("かな", "非表示", null, false) { true }
            assertTrue(hidden.upserts.isEmpty())
            assertTrue(hidden.removed.isEmpty())
            val visible = PredictionHistoryEntry("よみ2", "語2", lastUsedSequence = 2)
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use {
                it.execSQL("""
                    WITH RECURSIVE rows(n) AS (VALUES(2) UNION ALL SELECT n+1 FROM rows WHERE n<?)
                    INSERT INTO prediction_history (reading,surface,previous_word,uses,sequence,katakana,suffix,opening)
                    SELECT 'よみ' || n,'語' || n,'',1,n,0,'',0 FROM rows
                """.trimIndent(), arrayOf(PredictionHistoryEntry.MAX_ENTRIES))
            }

            val delta = repository.recordPredictionHistoryDelta("ついか", "追加", "前", false) { true }

            assertEquals(listOf(visible), delta.removed)
            assertEquals(2, delta.upserts.size)
            val history = repository.allPredictionHistory(delta.targetRevision)
            assertEquals(PredictionHistoryEntry.MAX_ENTRIES, history.size)
            assertFalse(visible in history)
            assertTrue(history.containsAll(delta.upserts))
        }
    }

    @Test fun `使用順の詰め直しは再読み込みを要求し次の差分へ引き継がない`() {
        open().use { repository ->
            repository.recordPredictionHistory("かな", "カナ", "前", true) { true }
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use {
                it.execSQL("UPDATE prediction_history SET sequence=?", arrayOf(Long.MAX_VALUE))
            }

            val rollover = repository.recordPredictionHistoryDelta("かね", "金", null, false) { true }
            assertTrue(rollover.invalidate)
            assertEquals(listOf(2L, 1L, 1L),
                repository.allPredictionHistory(rollover.targetRevision).map { it.lastUsedSequence })

            val next = repository.recordPredictionHistoryDelta("かな", "カナ", null, false) { true }
            assertFalse(next.invalidate)
            assertEquals(rollover.targetRevision, next.baseRevision)
            assertEquals(PredictionHistoryEntry("かな", "カナ", count = 2, lastUsedSequence = 3, katakana = true),
                next.upserts.single())
        }
    }

    @Test fun `許可されない書込と行更新後の故障は版も同期期限も進めない`() {
        val failpoint = DictionaryWriteFailpoint {
            if (it == DictionaryWritePoint.AFTER_ROWS_CHANGED) error("行更新後の故障")
        }
        open(failpoint).use { repository ->
            val revision = repository.dictionaryRevision()
            val schedule = repository.syncSchedule()
            val syncRevision = repository.syncSetupState().first
            assertThrows(PersonalDataPolicyRejectedException::class.java) {
                repository.recordPredictionHistoryDelta("かな", "カナ", null, true) { false }
            }
            val failure = assertThrows(IllegalStateException::class.java) {
                repository.recordPredictionHistoryDelta("かな", "カナ", "前", true) { true }
            }
            assertEquals("行更新後の故障", failure.message)
            assertEquals(revision, repository.dictionaryRevision())
            assertEquals(syncRevision, repository.syncSetupState().first)
            assertEquals(schedule, repository.syncSchedule())
            assertTrue(repository.allPredictionHistory(revision).isEmpty())
        }
    }

    private fun open(failpoint: DictionaryWriteFailpoint = DictionaryWriteFailpoint {}) =
        SQLiteDictionaryRepository(context, name, failpoint, DictionaryDatabaseConfigurator {}, syncEnabled = { true })
}
