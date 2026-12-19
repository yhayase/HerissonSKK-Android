package se.haya.skk

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.util.TypedValue
import android.view.LayoutInflater
import android.widget.Button
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.materialswitch.MaterialSwitch
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import org.junit.After
import org.junit.Assert.*
import com.mikepenz.iconics.IconicsDrawable
import com.mikepenz.iconics.typeface.library.googlematerial.GoogleMaterial
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import android.os.Looper
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import se.haya.skk.settings.BasicSetting
import se.haya.skk.settings.BasicSettingsStore
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class BasicSettingsActivityTest {
    private val tasks = ArrayDeque<Runnable>()
    private lateinit var store: BasicSettingsStore
    @Before fun prepare() {
        val preferences = RuntimeEnvironment.getApplication().getSharedPreferences("basic-ui-test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        store = BasicSettingsStore(preferences, Executor { tasks += it }, Executor { it.run() }, {})
        BasicSettingsActivity.storeFactoryForTest = { store }
    }
    @After fun cleanup() { BasicSettingsActivity.storeFactoryForTest = null }

    @Test fun `追加学習の停止は標準でオフになり保存済みの許可を反転して表示する`() {
        val key = BasicSetting.SAVE_PERSONAL_DATA
        val initial = activity("learning").setup()
        val initialPage = initial.get()
        val stopLearning = learningSwitch(initialPage)
        assertEquals("追加学習を停止する", stopLearning.title)
        assertFalse(stopLearning.isChecked)
        assertTrue(stopLearning.callChangeListener(true))
        assertTrue(store.snapshot().getValue(key).savedValue)
        initialPage.findViewById<Button>(R.id.settings_save).performClick()
        tasks.removeFirst().run()
        assertFalse(store.snapshot().getValue(key).savedValue)
        initial.pause().stop().destroy()

        val reopened = activity("learning").setup()
        val reopenedPage = reopened.get()
        assertTrue(learningSwitch(reopenedPage).isChecked)
        reopenedPage.findViewById<Button>(R.id.settings_defaults).performClick()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog)
            .getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(learningSwitch(reopenedPage).isChecked)
        reopened.pause().stop().destroy()
    }

    @Test fun `追加学習を停止すると記録をオフ表示にして下書きと保存済みの選択を保持する`() {
        val key = BasicSetting.RECORD_PREDICTION_STATS
        val controller = activity("learning").setup()
        val page = controller.get()
        val statistics = statisticsSwitch(page)
        assertEquals("予測用の個人統計を記録する", statistics.title)
        val screen = statistics.parent!!
        assertEquals(listOf(BasicSetting.SAVE_PERSONAL_DATA, key, BasicSetting.DYNAMIC_COMPLETION)
            .map { it.preferenceKey }, (0 until screen.preferenceCount).map { screen.getPreference(it).key })
        assertEquals(key.defaultValue, statistics.isChecked)
        assertTrue(statistics.isEnabled)
        assertTrue(statistics.callChangeListener(true))
        assertTrue(learningSwitch(page).callChangeListener(true))
        assertFalse(statistics.isEnabled)
        assertFalse(statistics.isChecked)
        assertFalse(statistics.callChangeListener(false))
        assertEquals(true, page.draft[key])
        assertEquals(key.defaultValue, store.snapshot().getValue(key).savedValue)

        controller.recreate()
        val recreated = controller.get()
        assertTrue(learningSwitch(recreated).isChecked)
        assertFalse(statisticsSwitch(recreated).isChecked)
        assertFalse(statisticsSwitch(recreated).isEnabled)
        assertEquals(true, recreated.draft[key])
        recreated.findViewById<Button>(R.id.settings_save).performClick()
        tasks.removeFirst().run()
        assertTrue(recreated.isFinishing)
        assertTrue(store.snapshot().getValue(key).savedValue)
        controller.pause().stop().destroy()

        val reopened = activity("learning").setup()
        val reopenedPage = reopened.get()
        assertFalse(statisticsSwitch(reopenedPage).isChecked)
        assertFalse(statisticsSwitch(reopenedPage).isEnabled)
        assertTrue(learningSwitch(reopenedPage).callChangeListener(false))
        assertTrue(statisticsSwitch(reopenedPage).isEnabled)
        assertTrue(statisticsSwitch(reopenedPage).isChecked)
        reopened.pause().stop().destroy()
    }

    @Test fun `追加学習の停止を解除すると記録オフの選択を復元して標準に戻せる`() {
        val key = BasicSetting.RECORD_PREDICTION_STATS
        val controller = activity("learning").setup()
        val page = controller.get()
        val statistics = statisticsSwitch(page)
        assertTrue(statistics.callChangeListener(false))
        assertTrue(learningSwitch(page).callChangeListener(true))
        assertFalse(statistics.isEnabled)
        assertTrue(learningSwitch(page).callChangeListener(false))
        assertTrue(statistics.isEnabled)
        assertFalse(statistics.isChecked)
        assertTrue(learningSwitch(page).callChangeListener(true))
        page.findViewById<Button>(R.id.settings_defaults).performClick()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog)
            .getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(learningSwitch(page).isChecked)
        assertTrue(statistics.isEnabled)
        assertEquals(key.defaultValue, statistics.isChecked)
        assertEquals(key.defaultValue, page.draft[key])
        controller.pause().stop().destroy()
    }

    @Test fun `変更を保存するまでは公開値が変わらず保存成功で戻る`() {
        val controller = activity().setup()
        val page = controller.get()
        change(page, false)
        assertTrue(store.snapshot().getValue(BasicSetting.HIDE_TOUCH_WITH_HARDWARE).savedValue)
        page.findViewById<Button>(R.id.settings_save).performClick()
        assertFalse(page.isFinishing)
        tasks.removeFirst().run()
        assertTrue(page.isFinishing)
        assertFalse(store.snapshot().getValue(BasicSetting.HIDE_TOUCH_WITH_HARDWARE).savedValue)
        controller.pause().stop().destroy()
    }

    @Test fun `未保存で戻ると保存と破棄とキャンセルを選べる`() {
        val controller = activity().setup()
        val page = controller.get()
        change(page, false)
        page.requestPageClose()
        val dialog = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        assertEquals("保存して閉じる", dialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertEquals("破棄", dialog.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(page.isFinishing)
        page.requestPageClose()
        (ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog)
            .getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(store.snapshot().getValue(BasicSetting.HIDE_TOUCH_WITH_HARDWARE).savedValue)
        assertTrue(page.isFinishing)
        controller.pause().stop().destroy()
    }

    @Test fun `回転しても未保存の下書きを保持する`() {
        val controller = activity().setup()
        change(controller.get(), false)
        controller.recreate()
        assertEquals(false, controller.get().draft[BasicSetting.HIDE_TOUCH_WITH_HARDWARE])
        assertTrue(store.snapshot().getValue(BasicSetting.HIDE_TOUCH_WITH_HARDWARE).savedValue)
        controller.pause().stop().destroy()
    }

    @Test fun `保存中の回転後も完了を受けて閉じる`() {
        val controller = activity().setup()
        change(controller.get(), false)
        controller.get().findViewById<Button>(R.id.settings_save).performClick()
        controller.recreate()
        tasks.removeFirst().run()
        assertTrue(controller.get().isFinishing)
        assertFalse(store.snapshot().getValue(BasicSetting.HIDE_TOUCH_WITH_HARDWARE).savedValue)
        controller.pause().stop().destroy()
    }

    @Test fun `物理キーボード中に隠す対象を画面の文字キーとして表示する`() {
        val controller = activity().setup()
        val fragment = controller.get().supportFragmentManager
            .findFragmentById(R.id.settings_content) as BasicSettingsFragment
        val row = fragment.findPreference<Preference>(BasicSetting.HIDE_TOUCH_WITH_HARDWARE.preferenceKey)!!

        assertEquals("物理キーボード接続中は画面の文字キーを隠す", row.title)
        assertEquals("候補とモードはポップアップで表示します", row.summary)
        controller.pause().stop().destroy()
    }

    @Test fun `設定画面はMaterial3のテーマとスイッチを使う`() {
        val controller = activity().setup()
        val page = controller.get()
        val fragment = page.supportFragmentManager
            .findFragmentById(R.id.settings_content) as BasicSettingsFragment
        val row = fragment.findPreference<SwitchPreferenceCompat>(
            BasicSetting.HIDE_TOUCH_WITH_HARDWARE.preferenceKey,
        )!!
        val material3 = TypedValue()

        assertTrue(page.theme.resolveAttribute(com.google.android.material.R.attr.isMaterial3Theme, material3, true))
        assertEquals(TypedValue.TYPE_INT_BOOLEAN, material3.type)
        assertTrue(material3.data != 0)
        val toolbar = page.findViewById<MaterialToolbar>(R.id.settings_top_bar)
        assertNotNull(toolbar.navigationIcon)
        assertEquals("戻る", toolbar.navigationContentDescription)
        assertEquals(R.layout.preference_widget_material_switch, row.widgetLayoutResource)

        val switch = LayoutInflater.from(page).inflate(row.widgetLayoutResource, null) as MaterialSwitch
        assertEquals(androidx.preference.R.id.switchWidget, switch.id)
        val colors = checkNotNull(switch.trackTintList)
        val checked = colors.getColorForState(
            intArrayOf(android.R.attr.state_enabled, android.R.attr.state_checked),
            colors.defaultColor,
        )
        val unchecked = colors.getColorForState(
            intArrayOf(android.R.attr.state_enabled, -android.R.attr.state_checked),
            colors.defaultColor,
        )
        assertNotEquals(unchecked, checked)
        controller.pause().stop().destroy()
    }

    @Test @Config(sdk = [35]) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `設定画面のMaterialアイコンは実際に描画される`() {
        val controller = activity().setup()
        val page = controller.get()
        val toolbarIcon = page.findViewById<MaterialToolbar>(R.id.settings_top_bar)
            .navigationIcon as IconicsDrawable
        assertIconDraws(toolbarIcon, GoogleMaterial.Icon.gmd_arrow_back)
        assertNotNull(toolbarIcon.colorList)
        assertTrue(toolbarIcon.autoMirroredCompat)

        listOf(GoogleMaterial.Icon.gmd_add, GoogleMaterial.Icon.gmd_delete_outline,
            GoogleMaterial.Icon.gmd_drag_indicator, GoogleMaterial.Icon.gmd_refresh).forEach { icon ->
            val drawable = if (icon == GoogleMaterial.Icon.gmd_drag_indicator) {
                settingsMaterialIcon(page, icon, settingsThemeColor(page, androidx.appcompat.R.attr.colorControlNormal))
            } else {
                settingsMaterialIcon(page, icon)
            }
            if (icon == GoogleMaterial.Icon.gmd_drag_indicator) assertNotNull(drawable.colorList)
            assertIconDraws(drawable, icon)
        }
        controller.pause().stop().destroy()
    }

    private fun assertIconDraws(drawable: IconicsDrawable, expected: GoogleMaterial.Icon) {
        assertEquals(expected, drawable.icon)
        val bitmap = drawable.toBitmap()
        assertTrue("$expected が空の画像として描画されました", (0 until bitmap.width).any { x ->
            (0 until bitmap.height).any { y -> bitmap.getPixel(x, y) ushr 24 != 0 }
        })
    }

    private fun activity(page: String = "display") = Robolectric.buildActivity(BasicSettingsActivity::class.java,
        Intent(RuntimeEnvironment.getApplication(), BasicSettingsActivity::class.java)
            .putExtra(BasicSettingsActivity.EXTRA_PAGE, page))

    private fun learningSwitch(activity: BasicSettingsActivity): SwitchPreferenceCompat =
        (activity.supportFragmentManager.findFragmentById(R.id.settings_content) as BasicSettingsFragment)
            .findPreference<SwitchPreferenceCompat>(BasicSetting.SAVE_PERSONAL_DATA.preferenceKey)!!

    private fun statisticsSwitch(activity: BasicSettingsActivity): SwitchPreferenceCompat =
        (activity.supportFragmentManager.findFragmentById(R.id.settings_content) as BasicSettingsFragment)
            .findPreference<SwitchPreferenceCompat>(BasicSetting.RECORD_PREDICTION_STATS.preferenceKey)!!

    private fun change(activity: BasicSettingsActivity, value: Boolean) {
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_content) as BasicSettingsFragment
        val row = fragment.findPreference<SwitchPreferenceCompat>(BasicSetting.HIDE_TOUCH_WITH_HARDWARE.preferenceKey)!!
        assertTrue(row.callChangeListener(value))
        row.isChecked = value
    }
}
