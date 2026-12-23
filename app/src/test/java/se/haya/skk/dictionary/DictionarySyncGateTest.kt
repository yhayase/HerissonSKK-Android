package se.haya.skk.dictionary

import android.content.Context
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.sync.SyncData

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
                assertTrue(manager.applySyncSnapshot(latest, latest.data, "a", byteArrayOf(2)))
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
}
