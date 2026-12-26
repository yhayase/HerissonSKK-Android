package se.haya.skk.dictionary

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.dictionary.BackupRecord
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.dictionary.SkkDictionaryDocument
import se.haya.skk.core.dictionary.SkkDictionaryEncoding
import se.haya.skk.core.sync.SyncCodec
import se.haya.skk.core.sync.SyncMerge
import se.haya.skk.core.sync.SyncData
import se.haya.skk.sync.PendingBaseline
import se.haya.skk.sync.SyncConfirmation
import se.haya.skk.sync.SyncScheduler
import se.haya.skk.sync.joinStore
import se.haya.skk.sync.SyncSetup
import se.haya.skk.sync.drive.DriveDataException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class LocalSyncRepositoryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val name = "sync-${UUID.randomUUID()}.db"

    @After fun cleanup() { context.deleteDatabase(name) }

    @Test fun `同期用の履歴を消去できないときは消去全体を取り消す`() {
        SQLiteDictionaryRepository(context, name).use { repository ->
            repository.recordPredictionHistory("かな", "カナ", null, true) { true }
            val initial = repository.syncSnapshot()
            assertTrue(repository.applySyncSnapshot(initial.revision, initial.data, "account", byteArrayOf(1)))
            val before = repository.syncSnapshot()
            assertThrows(DriveDataException::class.java) { repository.clearPredictionHistory() }
            val after = repository.syncSnapshot()
            assertEquals(before.data.history, after.data.history)
            assertEquals(before.revision, after.revision)
            assertFalse(after.changes.clearHistory)
        }
    }

    @Test fun `同期停止中でも消去後の再起動時には同期用の履歴と接尾辞も残らない`() {
        val uploaded = SQLiteDictionaryRepository(context, name).use { repository ->
            repository.recordPredictionHistory("かな", "カナ", "前", true, suffix = "甲😀乙") { true }
            val snapshot = repository.syncSnapshot()
            val replica = SyncMerge.merge("local", null, snapshot.data, emptyList(), snapshot.changes)
            val bytes = SyncCodec.encode(replica)
            val baseline = PendingBaseline(replica, bytes, emptyList(), mapOf("key" to "value")).encode()
            assertTrue(baseline.decodeToString().contains("甲😀乙"))
            assertTrue(repository.applySyncSnapshot(snapshot.revision, replica.data, "account", baseline))
            repeat(2) { repository.clearPredictionHistory() }
            bytes
        }
        SQLiteDictionaryRepository(context, name).use { repository ->
            val snapshot = repository.syncSnapshot()
            assertEquals("account", snapshot.accountBinding)
            assertTrue(snapshot.changes.clearHistory)
            assertTrue(snapshot.data.history.isEmpty())
            val bytes = checkNotNull(snapshot.baseline)
            assertFalse(bytes.decodeToString().contains("甲😀乙"))
            val baseline = PendingBaseline.decode(bytes)
            assertTrue(baseline.replica.data.history.isEmpty())
            assertTrue(baseline.matches(uploaded))
            assertEquals(mapOf("key" to "value"), baseline.originalSettings)
        }
    }

    @Test fun `明示登録と学習を区別して再起動後も同期の対象を保持する`() {
        SQLiteDictionaryRepository(context, name).use { repository ->
            repository.promotePersonalCandidate("とうろく", SkkDictionaryCandidate("登録"), explicitlyRegistered = true)
            repository.promotePersonalCandidate("がくしゅう", SkkDictionaryCandidate("学習"))
        }
        SQLiteDictionaryRepository(context, name).use { repository ->
            val snapshot = repository.syncSnapshot()
            assertEquals(setOf("登録", "学習"), snapshot.data.candidates.map { it.text }.toSet())
            assertEquals(listOf("登録"), snapshot.changes.registered.map { it.text })
            assertNull(snapshot.baseline)
        }
    }

    @Test fun `削除した語の再登録と置換の後も削除履歴を保持する`() {
        SQLiteDictionaryRepository(context, name).use { repository ->
            val candidate = SkkDictionaryCandidate("仮名")
            fun register() = repository.promotePersonalCandidate("かな", candidate, explicitlyRegistered = true)
            fun delete() {
                val generation = repository.listSources().single().generation
                repository.deleteCandidate(DeleteCandidateRequest(generation, listOf(
                    StoredCandidateOriginRef("personal", generation, CandidateOriginKind.PERSONAL, "かな", "仮名", null),
                )), emptyMap())
            }
            register()
            assertTrue(repository.acknowledgeSyncSnapshot(repository.syncSnapshot().revision, "account", byteArrayOf(1)))
            delete()
            register()
            assertEquals(listOf("仮名"), repository.syncSnapshot().changes.deleted.map { it.text })
            assertEquals(listOf("仮名"), repository.syncSnapshot().changes.registered.map { it.text })
            delete()
            assertTrue(repository.syncSnapshot().changes.registered.isEmpty())
            assertEquals(listOf("仮名"), repository.syncSnapshot().changes.deleted.map { it.text })
            register()
            repository.replacePersonal(se.haya.skk.core.dictionary.SkkDictionaryCodec.parseText("かな /仮名/"))
        }
        SQLiteDictionaryRepository(context, name).use { repository ->
            val snapshot = repository.syncSnapshot()
            assertEquals(listOf("仮名"), snapshot.changes.deleted.map { it.text })
            assertTrue(snapshot.changes.registered.isEmpty())
            assertTrue(snapshot.changes.replaceDictionary)
        }
    }

    @Test fun `削除送信後の通常学習に続く明示登録も記録する`() {
        SQLiteDictionaryRepository(context, name).use { repository ->
            val candidate = SkkDictionaryCandidate("仮名")
            val generation = repository.promotePersonalCandidate("かな", candidate, explicitlyRegistered = true).generation
            assertTrue(repository.acknowledgeSyncSnapshot(repository.syncSnapshot().revision, "account", byteArrayOf(1)))
            repository.deleteCandidate(DeleteCandidateRequest(generation, listOf(
                StoredCandidateOriginRef("personal", generation, CandidateOriginKind.PERSONAL, "かな", "仮名", null),
            )), emptyMap())
            assertTrue(repository.acknowledgeSyncSnapshot(repository.syncSnapshot().revision, "account", byteArrayOf(2)))
            repository.promotePersonalCandidate("かな", candidate)
            assertTrue(repository.syncSnapshot().changes.registered.isEmpty())
            repository.promotePersonalCandidate("かな", candidate, explicitlyRegistered = true)
            assertEquals(listOf("仮名"), repository.syncSnapshot().changes.registered.map { it.text })
        }
    }

    @Test fun `置換前と置換後の削除を区別し通常学習後も保持する`() {
        SQLiteDictionaryRepository(context, name).use { repository ->
            fun delete(reading: String) {
                val generation = repository.listSources().single().generation
                repository.deleteCandidate(DeleteCandidateRequest(generation, listOf(
                    StoredCandidateOriginRef("personal", generation, CandidateOriginKind.PERSONAL, reading, reading, null),
                )), emptyMap())
            }
            repository.promotePersonalCandidate("まえ", SkkDictionaryCandidate("まえ"))
            assertTrue(repository.acknowledgeSyncSnapshot(repository.syncSnapshot().revision, "account", byteArrayOf(1)))
            val confirmedRevision = repository.syncSnapshot().revision
            delete("まえ")
            repository.replacePersonal(se.haya.skk.core.dictionary.SkkDictionaryCodec.parseText("まえ /まえ/\nあと /あと/"))
            val replacementRevision = repository.syncSnapshot().revision
            delete("あと")
            repository.promotePersonalCandidate("あと", SkkDictionaryCandidate("あと"))
            val snapshot = repository.syncSnapshot()
            assertEquals(setOf("まえ", "あと"), snapshot.changes.deleted.map { it.text }.toSet())
            assertEquals(listOf("あと"), snapshot.changes.deletedAfterReplace.map { it.text })
            assertEquals(listOf("あと"), snapshot.changesSince(confirmedRevision).deletedAfterReplace.map { it.text })
            val afterReplacement = snapshot.changesSince(replacementRevision)
            assertFalse(afterReplacement.replaceDictionary)
            assertEquals(listOf("あと"), afterReplacement.deleted.map { it.text })
            assertTrue(afterReplacement.deletedAfterReplace.isEmpty())
        }
    }

    @Test fun `確認後の操作だけを初回同期の変更として取得する`() {
        var enabled = false
        SQLiteDictionaryRepository(context, name, DictionaryWriteFailpoint { }, DictionaryDatabaseConfigurator { },
            syncEnabled = { enabled }).use { repository ->
            fun register(reading: String) = repository.promotePersonalCandidate(reading, SkkDictionaryCandidate(reading), explicitlyRegistered = true)
            fun delete(reading: String) {
                val generation = repository.listSources().single().generation
                repository.deleteCandidate(DeleteCandidateRequest(generation, listOf(
                    StoredCandidateOriginRef("personal", generation, CandidateOriginKind.PERSONAL, reading, reading, null),
                )), emptyMap())
            }
            repository.replacePersonal(se.haya.skk.core.dictionary.SkkDictionaryCodec.parseText("まえ /まえ/"))
            repository.clearPredictionHistory()
            register("ふるい")
            register("けす")
            delete("けす")
            assertTrue(repository.syncSnapshot().changes.deleted.isEmpty())
            val confirmed = repository.syncSnapshot().revision
            enabled = true
            delete("まえ")
            repository.promotePersonalCandidate("まえ", SkkDictionaryCandidate("まえ"))
            register("まえ")
            val after = repository.syncSnapshot().changesSince(confirmed)
            assertEquals(listOf("まえ"), after.deleted.map { it.text })
            assertEquals(listOf("まえ"), after.registered.map { it.text })
            assertFalse(after.clearHistory)
            assertFalse(after.replaceDictionary)
            repository.clearPredictionHistory()
            repository.replacePersonal(se.haya.skk.core.dictionary.SkkDictionaryCodec.parseText("まえ /まえ/"))
            val replaced = repository.syncSnapshot().changesSince(confirmed)
            assertTrue(replaced.clearHistory)
            assertTrue(replaced.replaceDictionary)
            assertTrue(replaced.registered.isEmpty())
            assertEquals(listOf("まえ"), replaced.deleted.map { it.text })
        }
    }

    @Test fun `初回統合の確定前に停止しても確認後の削除だけを予約せず再開まで保持する`() {
        val prefs = context.getSharedPreferences("sync_scheduler_v2", android.content.Context.MODE_PRIVATE)
        fun open() = SQLiteDictionaryRepository(context, name, DictionaryWriteFailpoint { }, DictionaryDatabaseConfigurator { },
            syncEnabled = { SyncScheduler.isEnabled(context) }, pendingMerge = { SyncScheduler.hasPendingMerge(context) })
        fun SQLiteDictionaryRepository.delete(reading: String) {
            val generation = listSources().single().generation
            deleteCandidate(DeleteCandidateRequest(generation, listOf(
                StoredCandidateOriginRef("personal", generation, CandidateOriginKind.PERSONAL, reading, reading, null),
            )), emptyMap())
        }
        val remote = open().use { repository ->
            for (word in listOf("同意前", "置換", "統合")) {
                repository.promotePersonalCandidate(word, SkkDictionaryCandidate(word))
            }
            repository.delete("同意前")
            val shared = listOf(SyncMerge.merge("peer", null, repository.syncSnapshot().data, emptyList()))
            fun confirmAndPause(replace: Boolean) {
                val revision = repository.syncSnapshot().revision
                val store = SyncScheduler.joinStore(context)
                val confirmation = SyncConfirmation(revision, "settings", "remote", SyncSetup.Attempt("A"),
                    join = store.preview("A", revision, shared))
                val token = UUID.randomUUID().toString()
                val edit = prefs.edit().putString("generation", token)
                store.stage(edit, token, confirmation, replace)
                assertTrue(edit.commit())
                assertTrue(prefs.edit().remove("generation").commit())
            }
            confirmAndPause(replace = true)
            repository.delete("置換")
            assertTrue(repository.syncSnapshot().changes.deleted.isEmpty())
            confirmAndPause(replace = false)
            shared
        }
        open().use { repository ->
            assertFalse(SyncScheduler.isEnabled(context))
            assertNull(repository.syncSnapshot().accountBinding)
            repository.delete("統合")
            repository.clearPredictionHistory()
        }
        open().use { repository ->
            assertNull(repository.syncSchedule().earliest)
            val snapshot = repository.syncSnapshot()
            val store = SyncScheduler.joinStore(context)
            val resumed = store.preview("A", snapshot.revision, remote)
            val changes = resumed.evidence.filter(remote, snapshot.changesSince(resumed.revision))
            assertEquals(listOf("統合"), changes.deleted.map { it.text })
            assertTrue(changes.clearHistory)
            val merged = SyncMerge.merge("local", null, snapshot.data, remote, changes, confirmedJoin = true)
            assertEquals(listOf("置換"), merged.data.candidates.map { it.text })
            val other = store.preview("B", snapshot.revision, remote)
            assertTrue(snapshot.changesSince(other.revision).deleted.isEmpty())
        }
    }

    @Test fun `システム候補の抑止は同期せず再受信した履歴を検索から除外する`() {
        SQLiteDictionaryRepository(context, name).use { repository ->
            val system = repository.importSystem("system", "試験辞書", SkkDictionaryCodec.parseText("かな /カナ/"))
            val target = PredictionHistoryTarget("かな", "カナ", null, "カナ")
            repository.promotePersonalCandidate("かな", SkkDictionaryCandidate("カナ"), target)
            repository.recordPredictionHistory("かな", "カナ", "前", true) { true }
            repository.replacePersonal(SkkDictionaryDocument(emptyList(), SkkDictionaryEncoding.UTF8))
            val initial = repository.syncSnapshot()
            assertTrue(initial.data.candidates.isEmpty())
            val previous = SyncMerge.merge("local", null, initial.data, emptyList(), initial.changes)
            assertEquals(1, previous.data.usage.size)
            assertEquals(2, previous.data.history.size)
            assertTrue(repository.applySyncSnapshot(initial.revision, previous.data, "account", SyncCodec.encode(previous)))

            val generation = repository.listSources().first { it.kind == DictionarySourceKind.PERSONAL }.generation
            repository.deleteCandidate(DeleteCandidateRequest(generation, listOf(
                StoredCandidateOriginRef(system.id, system.generation, CandidateOriginKind.STORED_SYSTEM, "かな", "カナ", null),
            )), emptyMap())
            val suppressed = repository.syncSnapshot()
            assertTrue(suppressed.data.usage.isEmpty())
            assertTrue(suppressed.data.history.isEmpty())
            assertTrue(suppressed.changes.deleted.isEmpty())
            assertFalse(suppressed.changes.replaceDictionary)

            val peer = SyncMerge.merge("peer", null, SyncData(), listOf(previous), takeShared = true)
            val merged = SyncMerge.merge("local", previous, suppressed.data, listOf(peer), suppressed.changes)
            assertEquals(previous.data, merged.data)
            assertTrue(repository.applySyncSnapshot(suppressed.revision, merged.data, "account", SyncCodec.encode(merged)))
            assertEquals(1, repository.listCandidateSuppressions().suppressions.size)
            assertEquals(merged.data, repository.syncSnapshot().data)

            fun prefixHistory(): List<se.haya.skk.core.PredictionHistoryEntry> {
                val dictionary = SQLiteSkkDictionary(repository, repository.loadMetadata(), emptyList())
                val deferred = assertThrows(DeferredDictionaryReadException::class.java) {
                    dictionary.predictionHistory("かな", "前", exact = true)
                }
                deferred.load()
                return dictionary.predictionHistory("かな", "前", exact = true)
            }
            val hiddenHistory = prefixHistory()
            val revision = repository.dictionaryRevision()
            assertTrue(repository.allPredictionHistory(revision).isEmpty())
            assertTrue(repository.katakanaPredictionHistory("かな", true, revision).isEmpty())
            assertEquals(PredictionSearchResult.ConfirmedEmpty, repository.predict(PredictionQuery("かな"), revision))

            val suppression = repository.listCandidateSuppressions()
            repository.restoreCandidateSuppression(suppression.suppressions.single().key, suppression.personalGeneration)
            val restoredRevision = repository.dictionaryRevision()
            assertEquals(2, prefixHistory().size)
            assertEquals(2, repository.allPredictionHistory(restoredRevision).size)
            assertEquals(1, repository.katakanaPredictionHistory("かな", true, restoredRevision).size)
            val prediction = repository.predict(PredictionQuery("かな"), restoredRevision) as PredictionSearchResult.Ready
            assertEquals("カナ", prediction.items.single().committedText)
            assertEquals(merged.data.usage.single().lastUsedSequence, prediction.items.single().lastUsedSequence)
            assertTrue(hiddenHistory.isEmpty())
        }
    }

    @Test fun `同期中に新しい登録がされた場合は古い適用を拒否し送信済みだけ確定する`() {
        SQLiteDictionaryRepository(context, name).use { repository ->
            repository.promotePersonalCandidate("ふるい", SkkDictionaryCandidate("古い"), explicitlyRegistered = true)
            repository.recordPredictionHistory("ふるい", "古い", null, false) { true }
            val sent = repository.syncSnapshot()
            repository.recordPredictionHistory("あたらしい", "新しい", null, false) { true }
            repository.promotePersonalCandidate("あたらしい", SkkDictionaryCandidate("新しい"), explicitlyRegistered = true)
            assertFalse(repository.applySyncSnapshot(sent.revision, SyncData(), "account", byteArrayOf(1)))
            assertEquals(setOf("古い", "新しい"), repository.syncSnapshot().changes.registered.map { it.text }.toSet())
            assertTrue(repository.acknowledgeSyncSnapshot(sent.revision, "account", byteArrayOf(1)))
            val current = repository.syncSnapshot()
            assertEquals(listOf("新しい"), current.changes.registered.map { it.text })
            assertEquals(listOf("新しい"), current.changes.insertedHistory.map { it.surface })
            assertEquals(setOf("古い", "新しい"), current.data.candidates.map { it.text }.toSet())
            assertArrayEquals(byteArrayOf(1), current.baseline)
        }
    }

    @Test fun `同期適用の失敗は候補と履歴と同期情報を同時に取り消す`() {
        var fail = false
        SQLiteDictionaryRepository(context, name) { point ->
            if (fail && point == DictionaryWritePoint.BEFORE_PUBLICATION) error("試験用の失敗")
        }.use { repository ->
            repository.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"), explicitlyRegistered = true)
            repository.recordPredictionHistory("かな", "仮名", null, false) { true }
            val before = repository.syncSnapshot()
            fail = true
            assertThrows(IllegalStateException::class.java) {
                repository.applySyncSnapshot(before.revision, SyncData(), "account", byteArrayOf(2))
            }
            assertEquals(before, repository.syncSnapshot())
            fail = false
            assertTrue(repository.applySyncSnapshot(before.revision, SyncData(), "account", byteArrayOf(2)))
            val after = repository.syncSnapshot()
            assertTrue(after.data.candidates.isEmpty())
            assertTrue(after.data.history.isEmpty())
            assertTrue(after.changes.registered.isEmpty())
            assertArrayEquals(byteArrayOf(2), after.baseline)
        }
    }

    @Test fun `大きな候補と使用履歴を読み戻せないと同期を取り消し再試行できる`() {
        lateinit var db: android.database.sqlite.SQLiteDatabase
        SQLiteDictionaryRepository(context, name, DictionaryWriteFailpoint { }, DictionaryDatabaseConfigurator { db = it }).use { repository ->
            repository.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"), explicitlyRegistered = true)
            val before = repository.syncSnapshot()
            val text = "仮名".repeat(40_000)
            val updated = before.data.copy(
                candidates = listOf(before.data.candidates.single().copy(text = text)),
                usage = listOf(BackupRecord.Usage("かな", text, null, text, 1)),
            )
            fun apply() = repository.applySyncSnapshot(before.revision, updated, "account", byteArrayOf(1))
            for (table in listOf("dictionary_candidates", "candidate_usage")) {
                db.execSQL("CREATE TEMP TRIGGER remove_row AFTER INSERT ON $table BEGIN DELETE FROM $table WHERE rowid=NEW.rowid; END")
                assertThrows(IllegalStateException::class.java) { apply() }
                db.execSQL("DROP TRIGGER remove_row")
                assertEquals(before, repository.syncSnapshot())
            }
            assertTrue(apply())
            assertEquals(updated, repository.syncSnapshot().data)
        }
    }

    @Test fun `同期差分の適用は別の候補を維持し同一内容の適用で辞書世代を進めない`() {
        SQLiteDictionaryRepository(context, name).use { repository ->
            repository.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            repository.promotePersonalCandidate("べつ", SkkDictionaryCandidate("別"))
            val initial = repository.syncSnapshot()
            val revision = repository.dictionaryRevision()
            val generation = repository.listSources().single().generation
            assertTrue(repository.applySyncSnapshot(initial.revision, initial.data, "account", byteArrayOf(1), initial.data))
            assertEquals(revision, repository.dictionaryRevision())
            assertEquals(generation, repository.listSources().single().generation)
            val current = repository.syncSnapshot()
            val updated = current.data.copy(candidates = current.data.candidates.map {
                if (it.entryKey == "かな") it.copy(annotation = "注釈") else it
            })
            assertTrue(repository.applySyncSnapshot(current.revision, updated, "account", byteArrayOf(2), current.data))
            assertEquals(updated.candidates, repository.syncSnapshot().data.candidates)
            assertEquals(generation + 1, repository.listSources().single().generation)
        }
    }

    @Test fun `上限で消えた同期済みの履歴を再学習すると以前の回数に加算する`() {
        SQLiteDictionaryRepository(context, name).use { repository ->
            repeat(3) { repository.recordPredictionHistory("かな", "仮名", null, false) { true } }
            context.openOrCreateDatabase(name, android.content.Context.MODE_PRIVATE, null).use { db ->
                db.beginTransaction()
                try {
                    for (i in 2..PredictionHistoryEntry.MAX_ENTRIES) {
                        db.insertHistory(PredictionHistoryEntry("よみ$i", "語$i", lastUsedSequence = i + 2L))
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            val initial = repository.syncSnapshot()
            val previous = SyncMerge.merge("A", null, initial.data, emptyList())
            assertTrue(repository.acknowledgeSyncSnapshot(initial.revision, "account", byteArrayOf(1)))
            repository.recordPredictionHistory("あと", "後", null, false) { true }
            assertTrue(repository.predictionHistory("かな", null, true, repository.dictionaryRevision()).isEmpty())
            repository.recordPredictionHistory("かな", "仮名", null, false) { true }
            val local = repository.syncSnapshot()
            val merged = SyncMerge.merge("A", previous, local.data, emptyList(), local.changes)
            assertEquals(PredictionHistoryEntry.MAX_ENTRIES, merged.data.history.size)
            assertEquals("仮名", merged.data.history.last().surface)
            assertEquals(4, merged.data.history.last().count)
            assertTrue(repository.applySyncSnapshot(local.revision, merged.data, "account", byteArrayOf(2), local.data))
            val saved = repository.syncSnapshot()
            assertTrue(saved.changes.insertedHistory.isEmpty())
            assertEquals(4, SyncMerge.merge("A", merged, saved.data, emptyList(), saved.changes).data.history.last().count)
        }
    }

    @Test fun `版9の辞書と予測履歴を保持して同期情報を追加する`() {
        SQLiteDictionaryRepository(context, name).use { repository ->
            repository.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            repository.recordPredictionHistory("かな", "仮名", "前", false) { true }
        }
        context.openOrCreateDatabase(name, android.content.Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("DROP TABLE sync_metadata")
            db.execSQL("DROP TABLE sync_candidate_changes")
            db.execSQL("DROP TABLE sync_baseline")
            db.execSQL("ALTER TABLE prediction_history RENAME TO current_history")
            db.execSQL("DROP INDEX history_recency")
            db.createPredictionHistory()
            db.execSQL("""
                INSERT INTO prediction_history
                SELECT reading,surface,previous_word,uses,sequence,katakana,suffix,opening FROM current_history
            """.trimIndent())
            db.execSQL("DROP TABLE current_history")
            db.version = 9
        }
        SQLiteDictionaryRepository(context, name).use { repository ->
            val snapshot = repository.syncSnapshot()
            assertEquals("仮名", snapshot.data.candidates.single().text)
            assertEquals(setOf(null, "前"), snapshot.data.history.map { it.previousWord }.toSet())
            assertTrue(snapshot.changes.registered.isEmpty())
            assertNull(snapshot.baseline)
            assertEquals(0L, snapshot.revision)
        }
    }

    @Test fun `大きな同期情報を再起動後にも読み取る`() {
        val baseline = ByteArray(3 * 1024 * 1024) { it.toByte() }
        SQLiteDictionaryRepository(context, name).use { repository ->
            assertTrue(repository.acknowledgeSyncSnapshot(repository.syncSnapshot().revision, "account", baseline))
        }
        SQLiteDictionaryRepository(context, name).use { repository ->
            assertArrayEquals(baseline, repository.syncSnapshot().baseline)
            assertEquals("account", repository.syncSnapshot().accountBinding)
        }
    }
}
