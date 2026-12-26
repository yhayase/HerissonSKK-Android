package se.haya.skk

import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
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
import se.haya.skk.dictionary.DeltaPreview
import se.haya.skk.sync.SyncMembers
import se.haya.skk.sync.Participation
import se.haya.skk.sync.SyncPreview
import se.haya.skk.sync.SyncScheduler
import se.haya.skk.sync.SyncSetup
import se.haya.skk.sync.delta.DeltaMember
import se.haya.skk.sync.delta.DeltaSetup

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
            val message = consent.single { it.text.contains("appDataFolder") }.text
            listOf("Google Drive", "暗号化は Google が管理", "アプリ独自の暗号鍵は使いません",
                "直前に直接入力した1〜3文字", "個人辞書と候補順", "候補の使用履歴", "予測履歴", "共通設定",
                "個別に選べません", "同期する端末にも反映").forEach { assertTrue(it, message.contains(it)) }
            assertFalse(message.contains("復旧キー"))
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
            activity.getSharedPreferences("sync_scheduler_v2", android.content.Context.MODE_PRIVATE)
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

    @Test fun `共有データがないアカウントではこの端末のデータで同期を開始する`() {
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val choices = mutableListOf<Boolean>()
            controller.get().showPreview(preview(hasShared = false), choices::add)
            assertTrue(dialogViews().any { it.text.contains("共有データはまだありません") })
            assertFalse(dialogViews().any { it.text == "共有データで置換" })
            clickDialog("同期を開始")
            assertEquals(listOf(false), choices)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `共有データの件数を表示し統合と置換を選べる`() {
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val choices = mutableListOf<Boolean>()
            activity.showPreview(preview(), choices::add)
            val summary = dialogViews().single { it.text.contains("この端末　") }.text
            listOf("個人辞書 3 件、使用履歴 5 件、予測履歴 7 件",
                "個人辞書 11 件、使用履歴 13 件、予測履歴 17 件",
                "共通設定は共有側を優先", "重複する学習回数は大きい方", "以後の学習は加算").forEach {
                assertTrue(it, summary.contains(it))
            }
            clickDialog("統合して開始")
            assertEquals(listOf(false), choices)

            activity.showPreview(preview(), choices::add)
            clickDialog("共有データで置換")
            val warning = dialogViews().single { it.text.contains("未送信の変更") }.text
            assertTrue(warning.contains("この端末だけのデータや未送信の変更は失われます"))
            assertEquals(listOf(false), choices)
            clickDialog("置き換えて開始")
            assertEquals(listOf(false, true), choices)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `除外済み端末は共有内容の置換を明示的に確認して再参加する`() {
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val choices = mutableListOf<Boolean>()
            activity.showPreview(preview(replaceRequired = true), choices::add)
            assertTrue(dialogViews().any { it.text.contains("参加端末から除外されています") })
            assertFalse(dialogViews().any { it.text == "統合して開始" || it.text == "再開時の影響を確認" })
            clickDialog("共有データで置換")
            clickDialog("キャンセル")
            assertTrue(choices.isEmpty())
            activity.showPreview(preview(replaceRequired = true), choices::add)
            clickDialog("共有データで置換")
            clickDialog("置き換えて再参加")
            assertEquals(listOf(true), choices)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `同期再開時の全端末への影響を確認しキャンセルできる`() {
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            val choices = mutableListOf<Boolean>()
            fun show() {
                activity.showPreview(preview(linked = true), choices::add)
                assertFalse(dialogViews().any { it.text == "共有データで置換" })
                clickDialog("再開時の影響を確認")
            }
            show()
            val message = dialogViews().single { it.text.contains("user@example.invalid") }.text
            listOf("全端末", "停止中", "送信に失敗", "個人辞書と候補順", "復元", "候補使用履歴と予測履歴",
                "消去を受信するまで").forEach { assertTrue(it, message.contains(it)) }
            clickDialog("キャンセル")
            assertTrue(choices.isEmpty())
            assertFalse(SyncScheduler.status(activity).enabled)
            show()
            clickDialog("全端末に反映して再開")
            assertEquals(listOf(false), choices)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `参加端末は自端末と除外済みを無効にし未接続の端末を案内する`() {
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val removals = mutableListOf<String>()
            val members = SyncMembers("here", listOf(
                DeltaMember("here", "手元の端末", 1, recommendRemoval = false, removed = false),
                DeltaMember("old", "以前の端末", 1, recommendRemoval = true, removed = false),
                DeltaMember("gone", "除外した端末", null, recommendRemoval = false, removed = true),
            ), "generation", Participation.ACTIVE)
            controller.get().showMembers(SyncMembers("here", members.members, "generation", Participation.PENDING), removals::add)
            assertTrue(dialogViews().any { it.text.contains("初回同期が完了") })
            assertFalse(dialogViews().any { it.text.contains("以前の端末") })
            clickDialog("閉じる")
            val blocked = members.members.map { if (it.actor == "here") it.copy(removed = true) else it }
            controller.get().showMembers(SyncMembers("here", blocked, "generation", Participation.BLOCKED), removals::add)
            val readOnly = (ShadowDialog.getLatestDialog() as AlertDialog).listView
            assertTrue(dialogViews().any { it.text.contains("閲覧のみ") })
            for (i in blocked.indices) assertFalse(readOnly.adapter.isEnabled(i))
            for (i in listOf(0, 2)) {
                assertTrue((readOnly.adapter.getView(i, null, readOnly) as TextView).text.contains("除外済み"))
            }
            clickDialog("閉じる")
            controller.get().showMembers(members, removals::add)
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            val list = dialog.listView
            assertFalse(list.adapter.isEnabled(0))
            assertTrue(list.adapter.isEnabled(1))
            assertFalse(list.adapter.isEnabled(2))
            val row = list.adapter.getView(1, null, list) as TextView
            assertTrue(row.text.contains("90日以上接続がありません"))
            assertTrue(row.text.contains("最終接続"))
            list.performItemClick(row, 1, list.adapter.getItemId(1))
            val warning = dialogViews().single { it.text.contains("アクセス権") }.text
            listOf("未送信の変更", "共有データで置き換える", "アクセス権は取り消されません").forEach {
                assertTrue(it, warning.contains(it))
            }
            assertTrue(removals.isEmpty())
            clickDialog("端末を除外")
            assertEquals(listOf("old"), removals)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `共有データの旧形式と破損を案内する`() {
        val controller = Robolectric.buildActivity(SyncSettingsActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.getSharedPreferences("sync_scheduler_v2", android.content.Context.MODE_PRIVATE)
                .edit().putString("error", "DATA").commit()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            val message = activity.window.decorView.descendants().filterIsInstance<TextView>()
                .single { it.text.contains("共有データを読み取れませんでした") }.text
            listOf("旧形式の暗号化データ", "新旧の形式が混在", "破損", "データは保持", "自動移行は行われません").forEach {
                assertTrue(it, message.contains(it))
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun preview(linked: Boolean = false, replaceRequired: Boolean = false, hasShared: Boolean = true): SyncPreview {
        val account = "user@example.invalid"
        val local = DeltaPreview(0, 3, 5, 7, emptyMap())
        val shared = if (hasShared) DeltaPreview(0, 11, 13, 17, emptyMap()) else null
        val setup = DeltaSetup("dataset".takeIf { hasShared }, local, shared, "digest", emptyList())
        return SyncPreview(account = account, datasetId = "dataset", setup = setup,
            linked = linked, actor = "here", replaceRequired = replaceRequired, attempt = SyncSetup.Attempt(account), partial = false)
    }

    private fun dialogViews() = ShadowDialog.getLatestDialog().window!!.decorView.descendants().filterIsInstance<TextView>()

    private fun clickDialog(label: String) {
        dialogViews().single { it.text == label }.performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun View.descendants(): List<View> = listOf(this) +
        if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).descendants() } else emptyList()
}
