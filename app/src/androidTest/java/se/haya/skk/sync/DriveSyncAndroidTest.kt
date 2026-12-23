package se.haya.skk.sync

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import se.haya.skk.SyncSettingsActivity
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.BasicSkkEffect
import se.haya.skk.core.BasicSkkEngine
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.RegistrationPolicy
import se.haya.skk.core.RegistrationSaveCompletion
import se.haya.skk.core.RegistrationSaveOutcome
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.dictionary.SkkDictionarySection
import se.haya.skk.dictionary.DictionaryManager
import se.haya.skk.dictionary.DictionaryManagerStatus
import se.haya.skk.dictionary.DictionaryManagerWriteResult
import se.haya.skk.dictionary.PersonalWriteResult
import se.haya.skk.dictionary.SQLiteDictionaryRepository
import se.haya.skk.sync.drive.DriveCrypto
import se.haya.skk.sync.drive.DriveFile
import se.haya.skk.sync.drive.DriveSession
import se.haya.skk.sync.drive.DriveTransport
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DriveSyncAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val drive = MemoryDrive()
    private val recovery = DriveCrypto.generate()
    private val key = DriveCrypto.recoveryKey(recovery, recovery)

    private class MemoryDrive : DriveTransport {
        val files = mutableMapOf<DriveFile, ByteArray>()
        var writes = 0
        var failAfterWrite = false
        @Volatile var readGate: Pair<CountDownLatch, CountDownLatch>? = null

        override fun list() = files.keys.toSet()
        override fun read(file: DriveFile): ByteArray {
            readGate?.let { (entered, release) ->
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS))
            }
            return files.getValue(file)
        }

        override fun write(name: String, previous: DriveFile?, encrypted: ByteArray) {
            if (previous != null) files.remove(previous)
            files[DriveFile(previous?.id ?: name, name, (++writes).toString())] = encrypted.copyOf()
            if (failAfterWrite) throw IOException()
        }
    }

    // 端末ごとに専用 SQLite ファイル、書込キュー、入力状態を持たせます。
    private inner class Device(private val id: String) : Closeable {
        private val name = "sync-e2e-${UUID.randomUUID()}.db"
        private val executor = Executors.newSingleThreadExecutor()
        val manager = DictionaryManager(SQLiteDictionaryRepository(context, name), executor,
            Executor { it.run() }, ownedExecutor = executor)

        init {
            assertTrue(await<DictionaryManagerStatus> { manager.loadAsync(it) } is DictionaryManagerStatus.Ready)
        }

        fun sync(): Boolean = manager.withSync {
            val settings = emptyMap<String, String>()
            SyncCoordinator(
                snapshot = manager::syncSnapshot,
                apply = { original, merged, binding, baseline, _, resetPredictionHistory ->
                    manager.applySyncSnapshot(original, merged, binding, baseline, resetPredictionHistory)
                },
                settingsGeneration = { 0L },
                readSettings = { settings },
                applySettings = { _, _ -> },
                validateSettings = { _, _ -> },
                checkBinding = {},
            ).sync(id, "fixture-account", false, manager.syncSnapshot().revision,
                SyncScheduler.settingsDigest(settings), confirmedRemote = null, session = DriveSession(drive, key))
        }

        fun lookup(reading: String): List<String> =
            manager.readBlocking { manager.lookup(DictionaryQuery(reading)).map { it.text } }

        fun register(reading: String, text: String) {
            assertEquals(PersonalWriteResult.Applied, await<PersonalWriteResult> { callback ->
                manager.savePersonalCandidate(reading, SkkDictionaryCandidate(text), true,
                    manager.captureInputWriteContext(), explicitlyRegistered = true, callback = callback)
            })
        }

        fun recordHistory() {
            assertEquals(PersonalWriteResult.Applied, await<PersonalWriteResult> { callback ->
                manager.recordPredictionHistory("よみ", "履歴", null, false, true,
                    manager.captureInputWriteContext(), callback = callback)
            })
        }

        fun historyCount() = manager.readBlocking { manager.allPredictionHistory().single().count }

        fun replace() {
            assertTrue(await<DictionaryManagerWriteResult<*>> { callback ->
                manager.replacePersonal(SkkDictionaryCodec.parseText("こうしん /更新/\n"), callback = callback)
            } is DictionaryManagerWriteResult.Applied<*>)
        }

        fun clearHistory() {
            assertTrue(await<DictionaryManagerWriteResult<Unit>>(manager::clearPredictionHistory) is DictionaryManagerWriteResult.Applied<*>)
        }

        override fun close() {
            manager.close()
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS))
            context.deleteDatabase(name)
        }
    }

    private fun <T> await(start: ((T) -> Unit) -> Unit): T {
        val future = CompletableFuture<T>()
        start { future.complete(it) }
        return future.get(10, TimeUnit.SECONDS)
    }

    @Test fun registrationRetryReplacementAndHistoryClearConverge() {
        Device("a").use { a ->
            Device("b").use { b ->
                a.register("とうろく", "登録")
                a.recordHistory()
                assertTrue(a.sync())
                assertTrue(b.sync())
                assertEquals(listOf("登録"), b.lookup("とうろく"))
                assertEquals(1, b.historyCount())

                a.register("とうろく", "登録")
                a.recordHistory()
                drive.failAfterWrite = true
                assertThrows(IOException::class.java) { a.sync() }
                drive.failAfterWrite = false
                val writesAfterFailure = drive.writes
                assertTrue(a.sync())
                assertEquals(writesAfterFailure, drive.writes)
                assertTrue(b.sync())
                assertTrue(b.sync())
                assertEquals(listOf("登録"), b.lookup("とうろく"))
                assertEquals(2, b.historyCount())
                assertEquals(2, drive.files.size)

                // B が置換を知らない間に行った新規登録だけが新世代に残ります。
                b.register("おふらいん", "新規")
                b.recordHistory()
                a.replace()
                a.clearHistory()
                assertTrue(a.sync())
                assertTrue(b.sync())
                assertTrue(a.sync())
                for (device in listOf(a, b)) {
                    assertTrue(device.lookup("とうろく").isEmpty())
                    assertEquals(listOf("更新"), device.lookup("こうしん"))
                    assertEquals(listOf("新規"), device.lookup("おふらいん"))
                    assertTrue(device.manager.readBlocking { device.manager.allPredictionHistory() }.isEmpty())
                }
            }
        }
    }

    @Test fun blockedDriveDoesNotBlockColdLookupPredictionOrRecursiveRegistration() {
        Device("a").use { a ->
            Device("b").use { b ->
                a.register("つめたい", "冷たい")
                assertTrue(a.sync())
                assertTrue(b.sync())

                val writeContext = a.manager.captureInputWriteContext()
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                drive.readGate = entered to release
                val workers = Executors.newFixedThreadPool(2)
                try {
                    val syncing = workers.submit<Boolean> { a.sync() }
                    assertTrue("Drive の読み込み開始", entered.await(10, TimeUnit.SECONDS))
                    val input = workers.submit {
                        assertEquals(listOf("冷たい"), a.lookup("つめたい"))
                        val prediction = a.manager.readBlocking {
                            a.manager.predict(PredictionQuery("つめ"))
                        } as PredictionSearchResult.Ready
                        assertTrue(prediction.items.any { it.committedText == "冷たい" })

                        val engine = BasicSkkEngine(a.manager, RegistrationPolicy(enabled = true))
                        fun dispatch(action: BasicSkkAction) = a.manager.readBlocking { engine.dispatch(action) }
                        "Michi oyaKo ko".forEach { dispatch(BasicSkkAction.Text(it.toString())) }
                        assertEquals(2, engine.state.registrationDepth)
                        fun save() = (dispatch(BasicSkkAction.Enter).effects.single() as BasicSkkEffect.SaveRegistration)
                            .request.let { request ->
                                assertEquals(PersonalWriteResult.Applied, await<PersonalWriteResult> { callback ->
                                    a.manager.savePersonalCandidate(request.readingKey,
                                        SkkDictionaryCandidate(request.candidateText, okuriCondition = request.okuriCondition),
                                        true, writeContext, explicitlyRegistered = true,
                                        section = if (request.commonReading && request.okuriCondition == null)
                                            SkkDictionarySection.OKURI_NASI else null, callback = callback)
                                })
                                a.manager.readBlocking {
                                    engine.completeRegistration(RegistrationSaveCompletion(request.token, RegistrationSaveOutcome.Applied))
                                }
                            }
                        assertNull(save().commit)
                        assertEquals(1, engine.state.registrationDepth)
                        assertEquals("おやこ", save().commit)
                        assertEquals(listOf("こ"), a.lookup("こ"))
                        assertEquals(listOf("おやこ"), a.lookup("みち"))
                    }
                    input.get(15, TimeUnit.SECONDS)
                    assertTrue(a.manager.isInputWriteContextCurrent(writeContext))
                    assertFalse("通信はまだ解放していません", syncing.isDone)
                    release.countDown()
                    assertTrue(syncing.get(15, TimeUnit.SECONDS))
                    assertTrue(b.sync())
                    assertEquals(listOf("こ"), b.lookup("こ"))
                    assertEquals(listOf("おやこ"), b.lookup("みち"))
                } finally {
                    release.countDown()
                    drive.readGate = null
                    workers.shutdownNow()
                    assertTrue(workers.awaitTermination(35, TimeUnit.SECONDS))
                }
            }
        }
    }

    @Test fun disabledSyncRequiresExplicitConsent() {
        assertFalse(SyncScheduler.status(context).enabled)
        assertNull(SyncScheduler.status(context).account)
        ActivityScenario.launch(SyncSettingsActivity::class.java).use {
            onView(withText("同期は無効です")).check(matches(isDisplayed()))
            onView(withText("同期を設定する")).perform(click())
            onView(withText("個人データを同期しますか？")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText("キャンセル")).inRoot(isDialog()).perform(click())
            onView(withText("同期は無効です")).check(matches(isDisplayed()))
            assertFalse(SyncScheduler.status(context).enabled)
            assertNull(SyncScheduler.status(context).account)
        }
    }
}
