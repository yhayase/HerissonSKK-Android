package se.haya.skk

import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.preference.PreferenceCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import se.haya.skk.sync.SyncScheduler

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncSettingsActivityTest {
    @Test fun `辞書設定から端末間同期の画面を開ける`() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_content) as SettingsIndexFragment
            val screen = fragment.preferenceScreen
            val category = (0 until screen.preferenceCount).map { screen.getPreference(it) }
                .filterIsInstance<PreferenceCategory>().single { it.title == "辞書" }
            val sync = (0 until category.preferenceCount).map { category.getPreference(it) }
                .single { it.title == "端末間同期" }
            sync.performClick()
            assertEquals(SyncSettingsActivity::class.java.name,
                Shadows.shadowOf(activity).nextStartedActivity.component?.className)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `初期値は同期無効で同意を取り消しても設定されない`() {
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val children = activity.window.decorView.descendants().filterIsInstance<TextView>()
            assertTrue(children.any { it.text == "同期は無効です" })
            assertFalse(SyncScheduler.status(activity).enabled)
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            children.single { it.text == "同期を設定する" }.performClick()
            val dialog = ShadowDialog.getLatestDialog()
            assertNotNull(dialog)
            val consent = dialog.window!!.decorView.descendants().filterIsInstance<TextView>()
            val message = consent.single { it.text.contains("末尾1〜3文字") }.text
            listOf("初回の統合が終わる前", "他の端末", "全置換", "完全復元", "候補使用履歴と予測履歴",
                "未送信の候補", "消去を受信するまで").forEach { assertTrue(it, message.contains(it)) }
            consent.single { it.text == "キャンセル" }.performClick()
            assertFalse(SyncScheduler.status(activity).enabled)
            assertEquals(null, SyncScheduler.status(activity).account)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `認証結果待ち以外はアカウントを復元せず同期結果の表示を更新する`() {
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        val saved = Bundle()
        ReflectionHelpers.setField(controller.get(), "account", "user@example.invalid")
        controller.pause().saveInstanceState(saved).stop().destroy()
        assertFalse(saved.containsKey("account"))
        val restored = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup(saved)
        try {
            val activity = restored.get()
            activity.getSharedPreferences("sync_scheduler_fresh", android.content.Context.MODE_PRIVATE)
                .edit().putLong("lastSuccess", System.currentTimeMillis()).commit()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(activity.window.decorView.descendants().filterIsInstance<TextView>()
                .any { it.text.startsWith("前回の同期") })
        } finally {
            restored.pause().stop().destroy()
        }
    }

    @Test fun `外部認証結果待ちだけは再作成後もアカウントと再認証の状態を保持する`() {
        val state = Bundle().apply {
            putBoolean("awaitingAuthorization", true)
            putString("account", "user@example.invalid")
            putBoolean("authenticating", true)
        }
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup(state)
        val saved = Bundle()
        controller.pause().saveInstanceState(saved).stop().destroy()
        assertTrue(saved.getBoolean("awaitingAuthorization"))
        assertTrue(saved.getBoolean("authenticating"))
        assertEquals("user@example.invalid", saved.getString("account"))
    }

    @Test fun `同期再開時の全端末への影響を確認しキャンセルできる`() {
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            var resumed = false
            fun show(): List<TextView> {
                activity.confirmResume("user@example.invalid") { resumed = true }
                return ShadowDialog.getLatestDialog().window!!.decorView.descendants().filterIsInstance<TextView>()
            }
            val views = show()
            val message = views.single { it.text.contains("user@example.invalid") }.text
            listOf("全端末", "停止中", "送信に失敗", "個人辞書と候補順", "復元", "候補使用履歴と予測履歴",
                "消去を受信するまで", "他の端末で加えた変更", "マージ").forEach {
                assertTrue(it, message.contains(it))
            }
            views.single { it.text == "キャンセル" }.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(resumed)
            assertFalse(SyncScheduler.status(activity).enabled)
            assertEquals(null, SyncScheduler.status(activity).account)
            show().single { it.text == "全端末に反映して再開" }.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(resumed)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `前回の記録がない場合は再登録した共有候補も削除し得ることを明示する`() {
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            var resumed = false
            controller.get().confirmResume("user@example.invalid", missingEvidence = true) { resumed = true }
            val views = ShadowDialog.getLatestDialog().window!!.decorView.descendants().filterIsInstance<TextView>()
            val message = views.single { it.text.contains("user@example.invalid") }.text
            assertTrue(message.contains("今回の共有内容を基準"))
            assertTrue(message.contains("古い候補や履歴が全端末に戻る"))
            assertTrue(message.contains("再登録された場合"))
            assertTrue(message.contains("今回確認した共有データから削除"))
            views.single { it.text == "キャンセル" }.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(resumed)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun View.descendants(): List<View> = listOf(this) +
        if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).descendants() } else emptyList()
}
