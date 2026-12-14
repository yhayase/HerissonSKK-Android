package se.haya.skk.dictionary

import android.content.Context
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.dictionary.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PredictionHistoryTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val name = "history-${UUID.randomUUID()}.db"
    private val repository = SQLiteDictionaryRepository(context, name)
    private val tasks = ArrayDeque<Runnable>()
    private val manager = DictionaryManager(repository, Executor(tasks::addLast), Executor { it.run() })
    private fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }

    @After fun close() {
        manager.close()
        drain()
        context.deleteDatabase(name)
    }

    @Test fun `前方一致と完全一致と直前語を区別し辞書にない通常語は再提示しない`() {
        manager.loadAsync()
        drain()
        val input = manager.captureInputWriteContext()
        repeat(2) {
            manager.recordPredictionHistory("かな", "カナ", "前", true, true, input) {
                assertEquals(PersonalWriteResult.Applied, it)
            }
        }
        manager.recordPredictionHistory("かなう", "叶う", "別", false, true, input) {}
        drain()
        assertThrows(DeferredDictionaryReadException::class.java) { manager.predictionHistory("かな") }
        val items = manager.readBlocking { manager.predictionHistory("かな") }
        assertEquals(listOf("叶う", "カナ"), items.map { it.surface })
        assertFalse(items.first().katakana)
        assertEquals(listOf(items.last()), manager.readBlocking { manager.predictionHistory("かな", exact = true) })
        val pairs = manager.readBlocking { manager.predictionHistory("", "前") }
        assertEquals(listOf(null, "前"), pairs.map { it.previousWord })
        assertEquals(listOf(2, 2), pairs.map { it.count })
        assertEquals(listOf(true, false), pairs.map { it.katakana })
        assertTrue(manager.readBlocking { manager.predictionHistory("") }.isEmpty())
        assertTrue(repository.exportPersonal().decodeToString().let { "カナ" !in it && "叶う" !in it })
        SQLiteDictionaryRepository(context, name).use { reopened ->
            assertEquals(pairs, reopened.predictionHistory("", "前", false, reopened.dictionaryRevision()))
        }
    }

    @Test fun `保護入力と許可の取り消しと消去前の入力世代からの保存を拒否する`() {
        manager.loadAsync()
        drain()
        val input = manager.captureInputWriteContext()
        val results = mutableListOf<PersonalWriteResult>()
        fun save(allowed: Boolean) = manager.recordPredictionHistory("かな", "カナ", null, true, allowed, input) {
            results.add(it)
        }
        save(false)
        save(true)
        manager.personalDataPolicy.setAllowed(false)
        manager.personalDataPolicy.setAllowed(true)
        drain()
        assertEquals(List(2) { PersonalWriteResult.Failed(PersonalWriteFailure.POLICY_REJECTED) }, results)
        save(true)
        manager.clearPredictionHistory { assertTrue(it is DictionaryManagerWriteResult.Applied) }
        save(true)
        drain()
        assertEquals(PersonalWriteResult.Applied, results[2])
        assertEquals(PersonalWriteResult.Failed(PersonalWriteFailure.CONFLICT), results.last())
        assertTrue(manager.readBlocking { manager.predictionHistory("か") }.isEmpty())
    }

    @Test fun `完全バックアップは履歴を置換し旧版では空にする`() {
        repository.recordPredictionHistory("かな", "カナ", "前", true) { true }
        val output = ByteArrayOutputStream()
        assertEquals(2, repository.writeCompleteBackup(output, emptyList(), "test").historyCount)
        repository.clearPredictionHistory()
        fun restore(bytes: ByteArray) = ValidatedDictionaryBackup.prepare(context, bytes.inputStream()).use {
            repository.restoreComplete(it, repository.dictionaryRevision())
        }
        restore(output.toByteArray())
        fun history() = repository.predictionHistory("か", "前", false, repository.dictionaryRevision())
        assertEquals(listOf(
            PredictionHistoryEntry("かな", "カナ", lastUsedSequence = 1, katakana = true),
            PredictionHistoryEntry("かな", "カナ", "前", lastUsedSequence = 1),
        ), history())
        val old = ByteArrayOutputStream()
        CompleteDictionaryBackupCodec().write(sequenceOf(
            BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 5, "旧版"),
            BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0),
            BackupRecord.SourceVersion("personal", 0),
            BackupRecord.End(1, 0, 0, 1),
        ), old)
        restore(old.toByteArray())
        assertTrue(history().isEmpty())
    }

    @Test fun `復元後の使用順が上限に達しても同順位と前後関係を保って学習を続ける`() {
        for (latest in listOf(Long.MAX_VALUE, Long.MAX_VALUE - 1)) {
            val output = ByteArrayOutputStream()
            val word = PredictionHistoryEntry("かな", "カナ", count = 5, lastUsedSequence = latest, katakana = true)
            CompleteDictionaryBackupCodec().write(sequenceOf(
                BackupRecord.Header(COMPLETE_DICTIONARY_BACKUP_FORMAT, 6, "test"),
                BackupRecord.Source("personal", "個人", BackupSourceKind.PERSONAL, 0, true, 0),
                BackupRecord.SourceVersion("personal", 0),
                BackupRecord.History(PredictionHistoryEntry("かた", "型", lastUsedSequence = 7)),
                BackupRecord.History(word),
                BackupRecord.History(word.copy(previousWord = "前", katakana = false)),
                BackupRecord.End(1, 0, 0, 1, historyCount = 3),
            ), output)
            ValidatedDictionaryBackup.prepare(context, output.toByteArray().inputStream()).use {
                repository.restoreComplete(it, repository.dictionaryRevision())
            }
            fun history() = repository.predictionHistory("か", "前", false, repository.dictionaryRevision())
            repository.recordPredictionHistory("かね", "金", null, false) { true }
            if (latest < Long.MAX_VALUE) assertEquals(Long.MAX_VALUE, history().first().lastUsedSequence)
            repository.recordPredictionHistory("かみ", "紙", null, false) { true }
            val items = history()
            assertEquals(listOf("紙", "金", "カナ", "カナ", "型"), items.map { it.surface })
            assertEquals(listOf(4L, 3L, 2L, 2L, 1L), items.map { it.lastUsedSequence })
            assertEquals(word.copy(lastUsedSequence = 2), items[2])
        }
    }

    @Test fun `上限を超えると古い集計から削除し更新済みの単語は残す`() {
        repository.recordPredictionHistory("かな", "カナ", null, true) { true }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.beginTransaction()
            try {
                for (i in 2..PredictionHistoryEntry.MAX_ENTRIES) {
                    db.insertHistory(PredictionHistoryEntry("よみ$i", "語$i", lastUsedSequence = i.toLong()))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        repository.recordPredictionHistory("かな", "カナ", "前", false) { true }
        val revision = repository.dictionaryRevision()
        assertTrue(repository.predictionHistory("よみ2", null, true, revision).isEmpty())
        assertEquals(PredictionHistoryEntry.MAX_ENTRIES - 2,
            repository.predictionHistory("よみ", null, false, revision).size)
        val entry = repository.predictionHistory("かな", null, true, revision).single()
        assertEquals(2, entry.count)
        assertTrue(entry.katakana)
    }

    @Test fun `版7からの移行は個人辞書を保持し新しい履歴だけを空で作る`() {
        repository.replacePersonal(SkkDictionaryCodec.parseText("かな /仮名/"))
        repository.close()
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use {
            it.execSQL("DROP TABLE prediction_history")
            it.version = 7
        }
        SQLiteDictionaryRepository(context, name).use {
            assertTrue("仮名" in it.exportPersonal().decodeToString())
            assertTrue(it.predictionHistory("か", null, false, it.dictionaryRevision()).isEmpty())
        }
    }
}
