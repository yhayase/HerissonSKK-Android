package se.haya.skk.dictionary

import android.content.Context
import android.database.sqlite.SQLiteDatabase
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

    @Test fun `統計記録の停止は待機中の予測履歴を取り消し個人辞書の保存許可は保つ`() {
        manager.loadAsync()
        drain()
        val input = manager.captureInputWriteContext()
        val skkPermit = requireNotNull(manager.personalDataPolicy.request(true))
        val results = mutableListOf<PersonalWriteResult>()
        fun save() = manager.recordPredictionHistory("はな", "花", null, false, true, input) { results.add(it) }
        save()
        manager.predictionStatsPolicy.setAllowed(false)
        save()
        manager.predictionStatsPolicy.setAllowed(true)
        drain()
        assertEquals(List(2) { PersonalWriteResult.Failed(PersonalWriteFailure.POLICY_REJECTED) }, results)
        assertTrue(manager.personalDataPolicy.accepts(skkPermit))
        assertTrue(manager.readBlocking { manager.allPredictionHistory() }.isEmpty())
    }

    @Test fun `保護入力と許可の取り消しと消去前の入力世代からの保存を拒否する`() {
        manager.loadAsync()
        drain()
        val input = manager.captureInputWriteContext()
        val results = mutableListOf<PersonalWriteResult>()
        fun save(allowed: Boolean) = manager.recordPredictionHistory(
            "かな", "カナ", null, true, allowed, input, suffix = "直前", opening = true,
        ) {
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
        assertTrue(manager.readBlocking { manager.allPredictionHistory() }.isEmpty())
    }

    @Test fun `単語と直前語と NFC の末尾と文頭は独立し一度の確定で同じ使用順を記録する`() {
        manager.loadAsync()
        drain()
        val input = manager.captureInputWriteContext()
        manager.recordPredictionHistory("かな", "カナ", null, true, true, input, opening = true) {
            assertEquals(PersonalWriteResult.Applied, it)
        }
        manager.recordPredictionHistory("かな", "カナ", "前", false, true, input, suffix = "😀か\u3099") {
            assertEquals(PersonalWriteResult.Applied, it)
        }
        drain()
        assertThrows(DeferredDictionaryReadException::class.java) { manager.allPredictionHistory() }
        val single = PredictionHistoryEntry("かな", "カナ", count = 2, lastUsedSequence = 2, katakana = true)
        val contextual = single.copy(count = 1, katakana = false)
        val pair = contextual.copy(previousWord = "前")
        assertEquals(listOf(
            single, contextual.copy(suffix = "が"), contextual.copy(suffix = "😀が"), pair,
            contextual.copy(opening = true, lastUsedSequence = 1),
        ), manager.readBlocking { manager.allPredictionHistory() })
        assertEquals(listOf(single, pair), manager.readBlocking { manager.predictionHistory("か", "前") })
        assertEquals(listOf(single), manager.readBlocking { manager.katakanaPredictionHistory("か", exact = false) })
        assertTrue(manager.readBlocking { manager.katakanaPredictionHistory("か", exact = true) }.isEmpty())
    }

    @Test fun `同じ確定の集計は書き込みの途中で失敗するとすべて取り消す`() {
        var fail = false
        val failpoint = DictionaryWriteFailpoint { point ->
            if (fail && point == DictionaryWritePoint.AFTER_ROWS_CHANGED) error("書き込み失敗")
        }
        SQLiteDictionaryRepository(context, name, failpoint).use { repo ->
            repo.recordPredictionHistory("かな", "カナ", null, true, opening = true) { true }
            val revision = repo.dictionaryRevision()
            val original = repo.allPredictionHistory(revision)
            fail = true
            assertThrows(IllegalStateException::class.java) {
                repo.recordPredictionHistory("かな", "カナ", "前", false, suffix = "直前") { true }
            }
            assertEquals(original, repo.allPredictionHistory(revision))
        }
    }

    @Test fun `履歴の読み出しはテーブルの列順と同期用の列に依存しない`() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("""
                CREATE TABLE prediction_history (
                    delta_key TEXT, opening INTEGER, suffix TEXT, katakana INTEGER,
                    sequence INTEGER, uses INTEGER, previous_word TEXT, surface TEXT, reading TEXT
                )
            """.trimIndent())
            val single = PredictionHistoryEntry("かな", "カナ", count = 3, lastUsedSequence = 18, katakana = true)
            val contextual = single.copy(count = 2, lastUsedSequence = 19, katakana = false, suffix = "前")
            db.insertHistory(single)
            db.insertHistory(contextual)
            db.execSQL("UPDATE prediction_history SET delta_key='同期用'")

            assertEquals(listOf(single), db.readHistory("か", null, false, "1"))
            assertEquals(listOf(contextual, single), db.readAllHistory("1"))
            assertEquals(listOf(single), db.readKatakanaHistory("かな", true, "1"))
        }
    }

    @Test fun `完全バックアップ版7は全種類の履歴を復元し版6は単語と直前語を復元する`() {
        repository.recordPredictionHistory("かな", "カナ", null, true, opening = true) { true }
        repository.recordPredictionHistory("かな", "カナ", "前", true, suffix = "甲😀乙") { true }
        val output = ByteArrayOutputStream()
        fun history() = repository.allPredictionHistory(repository.dictionaryRevision())
        val original = history()
        assertEquals(6, repository.writeCompleteBackup(output, emptyList(), "test").historyCount)
        repository.clearPredictionHistory()
        fun restore(bytes: ByteArray) = ValidatedDictionaryBackup.prepare(context, bytes.inputStream()).use {
            repository.restoreComplete(it, repository.dictionaryRevision())
        }
        restore(output.toByteArray())
        assertEquals(original, history())
        val legacyV6 = """
            {"type":"header","format":"$COMPLETE_DICTIONARY_BACKUP_FORMAT","version":6,"producerVersion":"旧版"}
            {"type":"source","id":"personal","name":"個人","kind":"personal","generation":0,"enabled":true,"order":0,"originUrl":null}
            {"type":"sourceVersion","sourceId":"personal","lastGeneration":0}
            {"type":"history","reading":"かな","surface":"カナ","previousWord":null,"count":11,"lastUsedSequence":43,"katakana":true}
            {"type":"history","reading":"かな","surface":"カナ","previousWord":"前","count":4,"lastUsedSequence":39,"katakana":false}
            {"type":"end","sourceCount":1,"candidateCount":0,"suppressionCount":0,"sourceVersionCount":1,"usageCount":0,"historyCount":2}
        """.trimIndent() + "\n"
        restore(legacyV6.encodeToByteArray())
        assertEquals(listOf(
            PredictionHistoryEntry("かな", "カナ", count = 11, lastUsedSequence = 43, katakana = true),
            PredictionHistoryEntry("かな", "カナ", "前", count = 4, lastUsedSequence = 39),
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

    @Test fun `同順位では単語と大きい同期キーと大きい rowid を優先する`() {
        repository.dictionaryRevision()
        fun word(surface: String) = PredictionHistoryEntry("どうじ", surface, lastUsedSequence = 1)
        val tied = listOf(
            word("直前語の組").copy(previousWord = "前") to "z",
            word("末尾の組").copy(suffix = "末") to null,
            word("文頭の集計").copy(opening = true) to "zz",
            word("単語の大きいキー") to "z",
            word("単語の小さいキー") to "a",
            word("単語の古い行") to null,
            word("単語の新しい行") to null,
        )
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("""
                WITH RECURSIVE rows(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM rows WHERE n<?)
                INSERT INTO prediction_history (reading,surface,previous_word,uses,sequence,katakana,suffix,opening)
                SELECT 'よみ' || n,'語' || n,'',1,n+1,0,'',0 FROM rows
            """.trimIndent(), arrayOf(PredictionHistoryEntry.MAX_ENTRIES - tied.size))
            for ((entry, deltaKey) in tied) {
                db.insertHistory(entry)
                db.execSQL("UPDATE prediction_history SET delta_key=? WHERE rowid=last_insert_rowid()", arrayOf(deltaKey))
            }
            fun remaining() = db.rawQuery("SELECT surface FROM prediction_history WHERE reading='どうじ'", null).use {
                buildSet { while (it.moveToNext()) add(it.getString(0)) }
            }
            val expected = tied.map { it.first.surface }.toMutableSet()
            fun save(surface: String, previousWord: String?, vararg victims: String) {
                repository.recordPredictionHistory("ついか", surface, previousWord, false) { true }
                expected.removeAll(victims.toSet())
                assertEquals(expected, remaining())
                assertEquals(PredictionHistoryEntry.MAX_ENTRIES.toLong(), db.scalar("SELECT COUNT(*) FROM prediction_history"))
            }
            save("一", null, "末尾の組")
            save("二", "前", "文頭の集計", "直前語の組")
            save("三", null, "単語の古い行")
            save("四", null, "単語の新しい行")
            save("五", null, "単語の小さいキー")
        }
    }

    @Test fun `版7からの移行は個人辞書を保持し新しい履歴だけを空で作る`() {
        repository.replacePersonal(SkkDictionaryCodec.parseText("かな /仮名/"))
        repository.close()
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use {
            it.execSQL("DROP TABLE prediction_history")
            it.execSQL("DROP TABLE sync_metadata")
            it.execSQL("DROP TABLE sync_candidate_changes")
            it.execSQL("DROP TABLE sync_baseline")
            it.version = 7
        }
        SQLiteDictionaryRepository(context, name).use {
            assertTrue("仮名" in it.exportPersonal().decodeToString())
            assertTrue(it.predictionHistory("か", null, false, it.dictionaryRevision()).isEmpty())
        }
    }

    @Test fun `版8からの移行は単語と組の回数と使用順と q の記録をそのまま保持する`() {
        repository.replacePersonal(SkkDictionaryCodec.parseText("かな /仮名/"))
        repository.close()
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use {
            it.execSQL("DROP TABLE prediction_history")
            it.execSQL("DROP TABLE sync_metadata")
            it.execSQL("DROP TABLE sync_candidate_changes")
            it.execSQL("DROP TABLE sync_baseline")
            it.execSQL("""
                CREATE TABLE prediction_history (
                    reading TEXT NOT NULL, surface TEXT NOT NULL, previous_word TEXT NOT NULL,
                    uses INTEGER NOT NULL, sequence INTEGER NOT NULL, katakana INTEGER NOT NULL,
                    PRIMARY KEY(reading,surface,previous_word)
                )
            """.trimIndent())
            it.execSQL("CREATE INDEX history_recency ON prediction_history(sequence DESC)")
            it.execSQL("INSERT INTO prediction_history VALUES ('かな','カナ','',11,43,1), ('かな','カナ','前',4,43,0)")
            it.version = 8
        }
        SQLiteDictionaryRepository(context, name).use {
            val single = PredictionHistoryEntry("かな", "カナ", count = 11, lastUsedSequence = 43, katakana = true)
            val pair = PredictionHistoryEntry("かな", "カナ", "前", count = 4, lastUsedSequence = 43)
            assertTrue("仮名" in it.exportPersonal().decodeToString())
            assertEquals(listOf(single, pair), it.allPredictionHistory(it.dictionaryRevision()))
            it.recordPredictionHistory("かな", "カナ", "前", false, suffix = "前") { true }
            assertEquals(listOf(
                single.copy(count = 12, lastUsedSequence = 44),
                PredictionHistoryEntry("かな", "カナ", suffix = "前", lastUsedSequence = 44),
                pair.copy(count = 5, lastUsedSequence = 44),
            ), it.allPredictionHistory(it.dictionaryRevision()))
        }
    }
}
