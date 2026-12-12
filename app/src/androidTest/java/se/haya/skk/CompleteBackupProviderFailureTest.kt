package se.haya.skk

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.IdlingRegistry
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.idling.CountingIdlingResource
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.dictionary.DictionaryManager
import se.haya.skk.dictionary.DictionaryManagerStatus
import se.haya.skk.dictionary.SQLiteDictionaryRepository
import org.hamcrest.Matchers.containsString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 別プロセスの ContentProvider pipe が正常な本文の後に I/O エラーを返す境界を検証します。 */
@RunWith(AndroidJUnit4::class)
class CompleteBackupProviderFailureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun providerReadErrorCannotPrepareOrApplyRestore() {
        val fixtureId = UUID.randomUUID().toString()
        val databaseName = "backup-provider-failure-$fixtureId.db"
        val repository = SQLiteDictionaryRepository(context, databaseName)
        val serial = Executors.newSingleThreadExecutor()
        val main = Handler(Looper.getMainLooper())
        val work = CountingIdlingResource("障害 provider を使った復元の検証")
        IdlingRegistry.getInstance().register(work)
        val manager = DictionaryManager(
            repository,
            work.track(serial),
            work.track(Executor { check(main.post(it)) }),
            ownedExecutor = serial,
        )
        var scenario: ActivityScenario<CompleteDictionaryBackupActivity>? = null
        try {
            repository.replacePersonal(SkkDictionaryCodec.parseText("かな /既存候補;注釈/\n"))
            load(manager)
            val revision = repository.dictionaryRevision()
            val candidates = manager.readBlocking { manager.lookup(DictionaryQuery("かな")) }.map { it.text to it.annotation }
            val backup = ByteArrayOutputStream().also {
                repository.writeCompleteBackup(it, emptyList(), "provider-failure-test")
            }.toByteArray()
            assertTrue("試験用バックアップが異常に大きいです", backup.size in 1..32 * 1024)
            val uri = Uri.Builder().scheme("content").authority(CompleteBackupFaultProvider.AUTHORITY)
                .appendPath("read-error").appendPath(fixtureId)
                .appendQueryParameter("payload", Base64.encodeToString(backup,
                    Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
                .build()
            val opensBefore = providerOpenCount(uri)
            val stagedBefore = stagedFiles()

            CompleteDictionaryBackupActivity.managerFactoryForTest = { manager }
            val launched = ActivityScenario.launch(CompleteDictionaryBackupActivity::class.java)
            scenario = launched
            launched.onActivity { activity ->
                // picker の結果だけを直接渡し、復元の ContentResolver と provider transport は実物を通します。
                val pending = activity.javaClass.getDeclaredField("pendingPicker").apply { isAccessible = true }
                pending.set(activity, 702)
                val result = activity.javaClass.getDeclaredMethod(
                    "onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java,
                ).apply { isAccessible = true }
                result.invoke(activity, 702, Activity.RESULT_OK, Intent().setData(uri))
            }

            val failureText = "バックアップの読み書きに失敗しました。"
            val statusView = withId(R.id.settings_status)
            awaitSettingsDraw(statusView, "障害 provider から読み込んだ後の結果表示", failureText) {
                (it as TextView).text.contains(failureText)
            }
            onView(statusView)
                .check(matches(withText(containsString(failureText))))
                .check(matches(isDisplayed()))
            assertEquals("対象 Activity が障害 provider を一度だけ開いていません",
                opensBefore + 1, providerOpenCount(uri))
            assertEquals("別の試験用 URI が開かれました", fixtureId,
                context.contentResolver.call(uri, "read-stats", null, null)?.getString("lastFixtureId"))
            launched.onActivity { activity ->
                assertFalse("成功状態を表示しました", status(activity).contains("復元し、入力へ反映"))
                assertNull("失敗入力から復元確認を作りました", privateField(activity, "prepared"))
                assertNull("失敗入力で確認画面を開きました", privateField(activity, "preview"))
            }
            assertEquals(revision, repository.dictionaryRevision())
            assertEquals(candidates, manager.readBlocking { manager.lookup(DictionaryQuery("かな")) }.map { it.text to it.annotation })
            assertEquals("検証用の一時 DB が残っています", stagedBefore, stagedFiles())
        } finally {
            var failure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (error: Throwable) {
                    if (failure == null) failure = error else failure!!.addSuppressed(error)
                }
            }
            IdlingRegistry.getInstance().unregister(work)
            cleanup { scenario?.close() }
            CompleteDictionaryBackupActivity.managerFactoryForTest = null
            cleanup { manager.close() }
            cleanup {
                serial.shutdown()
                val terminated = serial.awaitTermination(10, TimeUnit.SECONDS)
                assertTrue("障害 provider の後始末の期待値=辞書管理器の終了、最後の観測値=$serial", terminated)
            }
            cleanup { context.deleteDatabase(databaseName) }
            failure?.let { throw it }
        }
    }

    private fun load(manager: DictionaryManager) {
        val complete = CountDownLatch(1)
        var status: DictionaryManagerStatus? = null
        manager.loadAsync { status = it; complete.countDown() }
        val delivered = complete.await(10, TimeUnit.SECONDS)
        assertTrue("障害 provider の準備での期待値=Ready の通知、観測値=通知:$delivered, status:${manager.status}",
            delivered && status is DictionaryManagerStatus.Ready)
    }

    private fun status(activity: Activity): String =
        activity.findViewById<TextView>(R.id.settings_status).text.toString()

    private fun privateField(activity: Activity, name: String): Any? =
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun stagedFiles(): Set<String> =
        File(context.cacheDir, "dictionary-restore").listFiles()?.map { it.name }?.toSet().orEmpty()

    private fun providerOpenCount(uri: Uri): Int =
        requireNotNull(context.contentResolver.call(uri, "read-stats", null, null)).getInt("openCount")
}
