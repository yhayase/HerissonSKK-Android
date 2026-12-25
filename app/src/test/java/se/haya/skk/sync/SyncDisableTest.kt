package se.haya.skk.sync

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.CancellationSignal
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.dictionary.SyncSchedule

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 30, 35])
class SyncDisableTest {
    @Test fun `世代の削除に失敗しても予約と認証情報を破棄し再起動後の古い仕事を拒否する`() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("sync_scheduler_fresh", Context.MODE_PRIVATE)
        val generation = UUID.randomUUID().toString()
        prefs.edit().putString("generation", generation).putString("binding", "old").commit()
        val credentials = app.getSharedPreferences("drive_access_fresh", Context.MODE_PRIVATE)
        credentials.edit().putString("account", "old").putString("key", "sealed").commit()
        if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
        val work = WorkManager.getInstance(app)
        SyncScheduler.recover(app, SyncSchedule(System.currentTimeMillis() + 3600000, 1, 60))
        fun periodic() = work.getWorkInfosForUniqueWork("drive-sync-periodic").get(5, TimeUnit.SECONDS).single { !it.state.isFinished }
        fun changed() = work.getWorkInfosByTag(SyncScheduler.CHANGED).get(5, TimeUnit.SECONDS).single { !it.state.isFinished }
        val periodicId = periodic().id
        val changedId = changed().id

        val failing = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                if (name != "sync_scheduler_fresh") return super.getSharedPreferences(name, mode)
                return object : SharedPreferences by prefs {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = prefs.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun remove(key: String): SharedPreferences.Editor {
                                editor.remove(key)
                                return this
                            }
                            override fun commit(): Boolean {
                                editor.commit()
                                return false
                            }
                        }
                    }
                }
            }
        }
        assertThrows(SyncDisableException::class.java) { SyncScheduler.disable(failing) }
        assertEquals(WorkInfo.State.CANCELLED, work.getWorkInfoById(periodicId).get(5, TimeUnit.SECONDS)!!.state)
        assertEquals(WorkInfo.State.CANCELLED, work.getWorkInfoById(changedId).get(5, TimeUnit.SECONDS)!!.state)
        assertNull(credentials.getString("account", null))
        assertNull(credentials.getString("key", null))

        // 再起動時にディスクから削除前の世代が読み込まれた場合を再現します。
        prefs.edit().putString("generation", generation).commit()
        val result = SyncScheduler.run(app, generation, UUID.randomUUID(), 0, CancellationSignal(), false)
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(SyncError.AUTH.name, prefs.getString("error", null))
    }
}
