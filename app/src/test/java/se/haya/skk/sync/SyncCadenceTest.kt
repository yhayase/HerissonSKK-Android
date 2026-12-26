package se.haya.skk.sync

import android.content.Context
import androidx.work.WorkManager
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.dictionary.SyncSchedule
import se.haya.skk.settings.SyncSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SyncCadenceTest {
    @Test fun `再起動で定期実行と学習の予約を復元し共有設定の保存で前倒しする`() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("sync_scheduler_v2", Context.MODE_PRIVATE)
        prefs.edit().putString("generation", UUID.randomUUID().toString()).commit()
        if (!WorkManager.isInitialized()) WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
        val work = WorkManager.getInstance(context)
        val start = System.currentTimeMillis()
        val stored = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val acknowledged = SyncSettings.read(context)
        prefs.edit().putString("acknowledgedSettings", SyncScheduler.settingsDigest(acknowledged)).commit()
        stored.edit().putBoolean("save_personal_data", false).commit()
        val pending = SyncSchedule(start + 3600000, 1, 60)
        SyncScheduler.recover(context, pending)
        SyncScheduler.schedule(context, pending.copy(earliest = start + 3601000).reservation())
        val periodic = work.getWorkInfosForUniqueWork("drive-sync-periodic").get(5, TimeUnit.SECONDS).single { !it.state.isFinished }
        assertEquals(TimeUnit.HOURS.toMillis(6), periodic.periodicityInfo!!.repeatIntervalMillis)
        fun reservations() = work.getWorkInfosByTag(SyncScheduler.CHANGED).get(5, TimeUnit.SECONDS).filterNot { it.state.isFinished }
        assertEquals(1, reservations().size)
        // 設定保存直後のプロセス終了を再現するため保存通知は呼びません。
        val key = "basic.confirm_only_enter"
        SyncSettings.apply(context, acknowledged, acknowledged + (key to (!acknowledged.getValue(key).toBoolean()).toString()))
        SyncScheduler.recover(context, pending)
        val due = prefs.getLong("settingsDeadline", 0)
        assertTrue(due in start + 900000..System.currentTimeMillis() + 900000)
        SyncScheduler.changed(context)
        assertEquals(due, prefs.getLong("settingsDeadline", 0))
        assertEquals(2, reservations().size)
        work.cancelAllWork().result.get(5, TimeUnit.SECONDS)
    }
}
