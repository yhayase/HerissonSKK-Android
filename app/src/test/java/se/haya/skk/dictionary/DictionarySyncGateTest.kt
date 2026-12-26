package se.haya.skk.dictionary

import android.content.Context
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.sync.SyncData
import se.haya.skk.core.sync.SyncLearningReset
import se.haya.skk.core.sync.SyncMerge
import se.haya.skk.core.sync.SyncCodec
import se.haya.skk.sync.PendingBaseline
import se.haya.skk.sync.SyncPreview
import se.haya.skk.sync.delta.DeltaSetup
import se.haya.skk.settings.SyncSettings
import se.haya.skk.sync.SyncConflictException
import se.haya.skk.sync.SyncScheduler

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DictionarySyncGateTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val name = "gate-${UUID.randomUUID()}.db"
    private val serial = Executors.newSingleThreadExecutor()
    private val worker = Executors.newSingleThreadExecutor()
    private val repository = SQLiteDictionaryRepository(context, name)
    private val manager = DictionaryManager(repository, serial, Executor { it.run() }, deferReads = false)

    @After fun close() {
        worker.shutdownNow()
        worker.awaitTermination(5, SECONDS)
        manager.close()
        serial.shutdown()
        serial.awaitTermination(5, SECONDS)
        context.deleteDatabase(name)
    }

    @Test fun `初回統合の確定より先の削除は再確認を求め確定中の削除は未送信として保持する`() {
        val queue = LinkedBlockingQueue<Runnable>()
        fun next() = checkNotNull(queue.poll(5, SECONDS))
        SQLiteDictionaryRepository(context, name, DictionaryWriteFailpoint { }, DictionaryDatabaseConfigurator { },
            syncEnabled = { SyncScheduler.isEnabled(context) }).use { tracked ->
            val paused = DictionaryManager(tracked, Executor { queue.add(it) }, Executor { it.run() }, deferReads = false)
            for (word in listOf("先", "後")) tracked.promotePersonalCandidate(word, SkkDictionaryCandidate(word))
            paused.loadAsync()
            next().run()
            fun delete(word: String) {
                val generation = tracked.listSources().single().generation
                paused.deleteCandidate(DeleteCandidateRequest(generation, listOf(
                    StoredCandidateOriginRef("personal", generation, CandidateOriginKind.PERSONAL, word, word, null),
                )), true) { assertEquals(PersonalWriteResult.Applied, it) }
            }
            fun preview(): SyncPreview {
                val local = paused.deltaStore("binding", "actor").localPreview(SyncSettings.read(context))
                return SyncPreview("A", DeltaSetup(null, local, null, "remote", emptyList()), false, "actor",
                    false, "dataset", checkNotNull(SyncScheduler.beginSetup(context, "A")), false)
            }
            fun commit(confirmation: SyncPreview) = worker.submit<String> {
                paused.withSync { SyncScheduler.commitSetup(context, paused, confirmation, false) }
            }

            val stale = preview()
            delete("先")
            val earlier = next()
            val rejected = commit(stale)
            val check = next()
            earlier.run()
            check.run()
            val failure = assertThrows(ExecutionException::class.java) { rejected.get(5, SECONDS) }
            assertTrue(failure.cause is SyncConflictException)
            assertFalse(SyncScheduler.isEnabled(context))
            assertTrue(paused.syncSnapshot().changes.deleted.isEmpty())

            val current = preview()
            val enabled = commit(current)
            val commitTask = next()
            delete("後")
            commitTask.run()
            assertEquals(enabled.get(5, SECONDS), SyncScheduler.generation(context))
            next().run()
            assertEquals(listOf("後"), paused.syncSnapshot().changesSince(current.setup.local.revision).deleted.map { it.text })
        }
    }

    @Test fun `同期設定の確認が失敗したら元の例外を返して版を進めない`() {
        val original = manager.syncSnapshot()
        assertThrows(IllegalStateException::class.java) {
            manager.withSync {
                manager.applySyncSnapshot(original, SyncData(), "a", byteArrayOf(1)) {
                    error("同期設定の確認に失敗しました")
                }
            }
        }
        assertEquals(original.revision, manager.syncSnapshot().revision)
    }

    @Test fun `履歴が空でも同期前に受け付けた保存を再計算して消去しその後の学習は残す`() {
        val queue = LinkedBlockingQueue<Runnable>()
        fun next() = checkNotNull(queue.poll(5, SECONDS))
        val paused = DictionaryManager(repository, Executor { queue.add(it) }, Executor { it.run() }, deferReads = false)
        paused.loadAsync()
        next().run()
        fun learn(surface: String) {
            paused.recordPredictionHistory("かな", surface, null, false, true, paused.captureInputWriteContext()) {
                assertEquals(PersonalWriteResult.Applied, it)
            }
        }
        val original = paused.syncSnapshot()
        assertTrue(original.data.history.isEmpty())
        learn("仮名")
        val save = next()
        val sync = worker.submit {
            paused.withSync {
                assertFalse(paused.applySyncSnapshot(original, SyncData(), "a", byteArrayOf(1)))
                val latest = paused.syncSnapshot()
                assertEquals("仮名", latest.data.history.single().surface)
                assertTrue(paused.applySyncSnapshot(latest, SyncData(), "a", byteArrayOf(2)))
            }
        }
        val firstAttempt = next()
        save.run()
        firstAttempt.run()
        next().run()
        sync.get(5, SECONDS)
        assertTrue(paused.allPredictionHistory().isEmpty())
        learn("かな")
        next().run()
        assertEquals("かな", paused.syncSnapshot().data.history.single().surface)
    }

    @Test fun `同期確定の後ろに並んだ予測履歴だけを消去し登録と確定後の学習は残す`() {
        val queue = LinkedBlockingQueue<Runnable>()
        fun next() = checkNotNull(queue.poll(5, SECONDS))
        val paused = DictionaryManager(repository, Executor { queue.add(it) }, Executor { it.run() }, deferReads = false)
        paused.loadAsync()
        next().run()
        val input = paused.captureInputWriteContext()
        val original = paused.syncSnapshot()
        fun apply() = worker.submit<Boolean> {
            paused.withSync {
                paused.applySyncSnapshot(original, SyncData(), "a", byteArrayOf(1), SyncLearningReset(history = true))
            }
        }
        val results = mutableListOf<PersonalWriteResult>()
        fun learn(surface: String) {
            paused.recordPredictionHistory("かな", surface, null, false, true, input) { results.add(it) }
        }
        val sync = apply()
        val commit = next()
        learn("仮名")
        paused.saveConfirmedCandidate("かな", SkkDictionaryCandidate("仮名"),
            PredictionHistoryTarget("かな", "仮名", null, "仮名"), true, input) { results.add(it) }
        paused.savePersonalCandidate("こ", SkkDictionaryCandidate("子"), true, input,
            explicitlyRegistered = true) { results.add(it) }
        commit.run()
        assertTrue(sync.get(5, SECONDS))
        next().run()
        next().run()
        next().run()
        assertEquals(listOf(PersonalWriteResult.Failed(PersonalWriteFailure.POLICY_REJECTED),
            PersonalWriteResult.Applied, PersonalWriteResult.Applied), results)
        val current = paused.syncSnapshot()
        assertTrue(current.data.history.isEmpty())
        assertEquals(setOf("仮名", "子"), current.data.candidates.map { it.text }.toSet())
        assertEquals("仮名", current.data.usage.single().committedText)
        assertEquals("子", current.changes.registered.single().text)

        // 古い版の適用に失敗しても、新たに受け付けた履歴を取り消しません。
        val stale = apply()
        val rejected = next()
        learn("かな")
        rejected.run()
        assertFalse(stale.get(5, SECONDS))
        next().run()
        assertEquals(PersonalWriteResult.Applied, results.last())
        assertEquals("かな", paused.syncSnapshot().data.history.single().surface)
    }

    @Test fun `全置換の確定待ちに受け付けた通常学習は候補を戻さず使用履歴と予測履歴を残す`() =
        checkQueuedLearning(restore = false)

    @Test fun `完全復元の確定待ちに受け付けた通常学習と両履歴を破棄して明示登録を残す`() =
        checkQueuedLearning(restore = true)

    private fun checkQueuedLearning(restore: Boolean) {
        val queue = LinkedBlockingQueue<Runnable>()
        fun next() = checkNotNull(queue.poll(5, SECONDS))
        SQLiteDictionaryRepository(context, name, DictionaryWriteFailpoint { }, DictionaryDatabaseConfigurator { },
            syncEnabled = { true }).use { tracked ->
            val paused = DictionaryManager(tracked, Executor { queue.add(it) }, Executor { it.run() }, deferReads = false)
            tracked.promotePersonalCandidate("かな", SkkDictionaryCandidate("仮名"))
            paused.loadAsync()
            next().run()
            val input = paused.captureInputWriteContext()
            val original = paused.syncSnapshot()
            val reset = SyncLearningReset(dictionary = true, usage = restore, history = restore)
            fun apply() = worker.submit<Boolean> {
                paused.withSync { paused.applySyncSnapshot(original, SyncData(), "a", byteArrayOf(1), reset) }
            }
            val results = mutableListOf<PersonalWriteResult>()
            fun learn(text: String) {
                paused.savePersonalCandidate("かな", SkkDictionaryCandidate(text), true, input,
                    PredictionHistoryTarget("かな", text, null, text)) { results.add(it) }
            }
            val sync = apply()
            val commit = next()
            learn("仮名")
            paused.savePersonalCandidate("こ", SkkDictionaryCandidate("古"), true, input) { results.add(it) }
            paused.recordPredictionHistory("かな", "仮名", null, false, true, input) { results.add(it) }
            paused.savePersonalCandidate("こ", SkkDictionaryCandidate("子"), true, input,
                explicitlyRegistered = true) { results.add(it) }
            commit.run()
            assertTrue(sync.get(5, SECONDS))
            val generation = tracked.listSources().single().generation
            next().run()
            next().run()
            assertEquals(generation, tracked.listSources().single().generation)
            assertEquals(if (restore) 0 else 1, paused.syncSchedule().count)
            next().run()
            next().run()
            val rejected = PersonalWriteResult.Failed(PersonalWriteFailure.POLICY_REJECTED)
            val history = if (restore) rejected else PersonalWriteResult.Applied
            assertEquals(listOf(history, rejected, history, PersonalWriteResult.Applied), results)
            val current = paused.syncSnapshot()
            assertEquals("子", current.changes.registered.single().text)
            assertEquals("子", current.data.candidates.single().text)
            val expected = if (restore) emptyList() else listOf("仮名")
            assertEquals(expected, current.data.usage.map { it.committedText })
            assertEquals(expected, current.data.history.map { it.surface })

            // 同じ入力欄での新しい学習と、版が競合して確定しなかった場合の学習を保存します。
            learn("カナ")
            next().run()
            val stale = apply()
            val conflict = next()
            learn("佳奈")
            conflict.run()
            assertFalse(stale.get(5, SECONDS))
            next().run()
            assertEquals(listOf(PersonalWriteResult.Applied, PersonalWriteResult.Applied), results.takeLast(2))
            val fresh = paused.syncSnapshot().data
            assertEquals(setOf("子", "カナ", "佳奈"), fresh.candidates.map { it.text }.toSet())
            assertEquals(expected + listOf("カナ", "佳奈"), fresh.usage.sortedBy { it.lastUsedSequence }.map { it.committedText })
        }
    }

    @Test fun `オフラインでも予測履歴の消去には通信確認を要求しない`() {
        manager.loadAsync()
        manager.beforeReplace = { throw se.haya.skk.sync.NetworkWaitException(se.haya.skk.sync.NetworkWait.OFFLINE) }
        val cleared = CountDownLatch(1)
        manager.clearPredictionHistory { if (it is DictionaryManagerWriteResult.Applied) cleared.countDown() }
        assertTrue(cleared.await(5, SECONDS))
    }

    @Test fun `通信待ち中に子と親の登録を保存でき履歴消去だけが同期終了まで待つ`() {
        manager.loadAsync()
        val context = manager.captureInputWriteContext()
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val cleared = CountDownLatch(1)
        val changes = CountDownLatch(3)
        manager.onLocalChange = { changes.countDown() }
        val sync = worker.submit {
            manager.withSync {
                val original = manager.syncSnapshot()
                started.countDown()
                assertTrue(resume.await(5, SECONDS))
                assertFalse(manager.applySyncSnapshot(original, SyncData(), "a", byteArrayOf(1)))
                val latest = manager.syncSnapshot()
                assertEquals(setOf("子", "親"), latest.changes.registered.map { it.text }.toSet())
                val replica = SyncMerge.merge("a", null, latest.data, emptyList(), latest.changes)
                val baseline = PendingBaseline(replica, SyncCodec.encode(replica), latest.changes.registered, emptyMap())
                assertTrue(manager.applySyncSnapshot(latest, latest.data, "a", baseline.encode()))
                assertTrue(manager.isInputWriteContextCurrent(context))
                assertEquals(1L, cleared.count)
            }
        }
        assertTrue(started.await(5, SECONDS))
        manager.clearPredictionHistory { if (it is DictionaryManagerWriteResult.Applied) cleared.countDown() }
        val saved = CountDownLatch(3)
        for ((key, text) in listOf("こ" to "子", "おや" to "親", "がくしゅう" to "学習")) {
            manager.savePersonalCandidate(key, SkkDictionaryCandidate(text), true, context,
                explicitlyRegistered = text != "学習") {
                if (it == PersonalWriteResult.Applied) saved.countDown()
            }
        }
        assertTrue(saved.await(5, SECONDS))
        assertTrue(changes.await(5, SECONDS))
        assertEquals("子", manager.lookup(DictionaryQuery("こ")).first().text)
        resume.countDown()
        sync.get(5, SECONDS)
        assertTrue(cleared.await(5, SECONDS))
        assertFalse(manager.isInputWriteContextCurrent(context))
    }

    @Test fun `設定の置換確認中は同期を待たせ失敗時に解放する`() {
        val checking = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val failed = CountDownLatch(1)
        manager.beforeReplace = {
            checking.countDown()
            resume.await(5, SECONDS)
            error("通信失敗")
        }
        val draft = manager.createSettingsDraft(emptyList())
        draft.stagePersonal(SkkDictionaryCodec.parseText("こ /子/"), 0, merge = false)
        manager.applySettingsDraft(draft.id) { if (it == DictionaryManagerWriteResult.Failed) failed.countDown() }
        assertTrue(checking.await(5, SECONDS))
        val entered = CountDownLatch(1)
        val sync = worker.submit {
            manager.withSync {
                entered.countDown()
                assertEquals(0L, failed.count)
                assertTrue(manager.syncSnapshot().data.candidates.isEmpty())
            }
        }
        assertFalse(entered.await(100, MILLISECONDS))
        resume.countDown()
        sync.get(5, SECONDS)
        assertEquals(0L, entered.count)
    }

    @Test fun `同期設定の変更前に確認した消去と置換と復元を待機解除後に実行しない`() {
        val restore = prepareRestore()
        val before = manager.syncSnapshot()
        val input = manager.captureInputWriteContext()
        val draft = manager.createSettingsDraft(emptyList())
        val document = SkkDictionaryCodec.parseText("こ /子/")
        draft.stagePersonal(document, 0, merge = false)
        var generation: Long? = null
        val confirmed = generation
        val consentCurrent = { generation == confirmed }
        val failures = CountDownLatch(5)
        var checks = 0
        manager.beforeReplace = { checks++; true }
        manager.withSync {
            manager.clearPredictionHistory(consentCurrent) {
                if (it == DictionaryManagerWriteResult.Failed) failures.countDown()
            }
            manager.replacePersonal(document, 0, consentCurrent) {
                if (it == DictionaryManagerWriteResult.Failed) failures.countDown()
            }
            manager.applySettingsDraft(draft.id, consentCurrent) {
                if (it == DictionaryManagerWriteResult.Failed) failures.countDown()
            }
            manager.reattachSettingsDraft(draft.id) {
                if (it == DictionaryManagerWriteResult.Failed) failures.countDown()
            }
            manager.restoreComplete(restore, consentCurrent) {
                if (it == CompleteBackupResult.Failed(CompleteBackupFailure.CONFLICT)) failures.countDown()
            }
            generation = 1L
        }
        assertTrue(failures.await(5, SECONDS))
        assertEquals(0, checks)
        assertEquals(before.revision, manager.syncSnapshot().revision)
        assertTrue(manager.isInputWriteContextCurrent(input))
        val reattached = CountDownLatch(1)
        manager.reattachSettingsDraft(draft.id) {
            if (it == DictionaryManagerWriteResult.Failed) reattached.countDown()
        }
        assertTrue(reattached.await(5, SECONDS))
        assertEquals(0, checks)
    }

    @Test fun `通信確認に成功してもその間に同期設定が変われば置換と復元を拒否する`() {
        val restore = prepareRestore()
        val revision = manager.syncSnapshot().revision
        val input = manager.captureInputWriteContext()
        val document = SkkDictionaryCodec.parseText("こ /子/")
        val draft = manager.createSettingsDraft(emptyList())
        draft.stagePersonal(document, 0, merge = false)
        val generation = java.util.concurrent.atomic.AtomicInteger()
        manager.beforeReplace = { generation.incrementAndGet(); true }

        fun verify(write: (() -> Boolean, () -> Unit) -> Unit) {
            val confirmed = generation.get()
            val rejected = CountDownLatch(1)
            write({ generation.get() == confirmed }, { rejected.countDown() })
            assertTrue(rejected.await(5, SECONDS))
            assertEquals(confirmed + 1, generation.get())
            assertEquals(revision, manager.syncSnapshot().revision)
            assertTrue(manager.isInputWriteContextCurrent(input))
        }

        verify { consent, rejected ->
            manager.replacePersonal(document, 0, consent) {
                if (it == DictionaryManagerWriteResult.Failed) rejected()
            }
        }
        verify { consent, rejected ->
            manager.applySettingsDraft(draft.id, consent) {
                if (it == DictionaryManagerWriteResult.Failed) rejected()
            }
        }
        verify { consent, rejected ->
            manager.restoreComplete(restore, consent) {
                if (it == CompleteBackupResult.Failed(CompleteBackupFailure.CONFLICT)) rejected()
            }
        }
    }

    private fun prepareRestore(): PreparedDictionaryRestore {
        val backup = java.io.ByteArrayOutputStream()
        repository.writeCompleteBackup(backup, emptyList(), "test")
        val prepared = java.util.concurrent.CompletableFuture<PreparedDictionaryRestore>()
        manager.prepareCompleteRestore(context, { backup.toByteArray().inputStream() }) {
            if (it is CompleteBackupResult.Applied) prepared.complete(it.value)
            else prepared.completeExceptionally(IllegalStateException(it.toString()))
        }
        return prepared.get(5, SECONDS)
    }
}
