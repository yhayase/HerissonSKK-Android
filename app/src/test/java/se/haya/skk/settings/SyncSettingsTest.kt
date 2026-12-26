package se.haya.skk.settings

import android.content.Context
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import se.haya.skk.core.PunctuationConfig
import se.haya.skk.core.CandidateDisplayConfig
import se.haya.skk.core.keys.KeyBindings
import se.haya.skk.core.keys.KeyGesture
import se.haya.skk.core.keys.SkkCommand
import se.haya.skk.core.sync.SyncData
import se.haya.skk.core.sync.SyncMerge
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncSettingsTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before fun resetRuntime() {
        // Robolectric はテストごとに Application を替えるため、前のテストの保持値を解放します。
        ReflectionHelpers.getStaticField<CustomizationStore?>(CustomizationRuntime::class.java, "instance")?.close()
        ReflectionHelpers.setStaticField(CustomizationRuntime::class.java, "instance", null)
        ReflectionHelpers.setStaticField(BasicSettingsRuntime::class.java, "instance", null)
    }

    @After fun releaseRuntime() = resetRuntime()

    @Test fun `同期対象を限定し端末側の設定変更を優先する`() {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("save_personal_data", false)
            .putBoolean("record_prediction_stats", false)
            .putBoolean("hide_touch_keyboard_with_hardware", false).commit()
        val original = SyncSettings.read(context)
        assertFalse("basic.save_personal_data" in original)
        assertFalse("basic.record_prediction_stats" in original)
        assertFalse("basic.hide_touch_keyboard_with_hardware" in original)
        val merged = original + mapOf(
            "basic.save_personal_data" to "true",
            "basic.record_prediction_stats" to "true",
            "basic.hide_touch_keyboard_with_hardware" to "true",
            "basic.confirm_only_enter" to "true",
            "basic.dynamic_completion" to "false",
            "custom.punctuation.period" to "[\".\"]",
            "custom.punctuation.comma" to "[\",\"]",
            "prediction.touch.profile" to "EXTENDED",
        )
        prefs.edit().putBoolean("dynamic_completion", true).commit()
        CustomizationRuntime.get(context).syncUpdate { current ->
            CustomizationSettings(current.generation, punctuation = PunctuationConfig(period = "．"))
        }
        SyncSettings.validate(context, original, merged)
        SyncSettings.apply(context, original, merged)
        val actual = SyncSettings.read(context)
        assertEquals("true", actual["basic.confirm_only_enter"])
        assertEquals("true", actual["basic.dynamic_completion"])
        assertEquals("[\"．\"]", actual["custom.punctuation.period"])
        assertEquals("[\",\"]", actual["custom.punctuation.comma"])
        assertEquals("EXTENDED", actual["prediction.touch.profile"])
        assertFalse(BasicSetting.SAVE_PERSONAL_DATA.read(context))
        assertFalse(BasicSetting.RECORD_PREDICTION_STATS.read(context))
        assertFalse(BasicSetting.HIDE_TOUCH_WITH_HARDWARE.read(context))
    }

    @Test fun `候補ラベルと操作キーの別端末の変更を競合する組み合わせとして保存しない`() {
        val store = CustomizationRuntime.get(context)
        val original = SyncSettings.read(context)
        val base = SyncMerge.merge("a", null, SyncData(settings = original), emptyList())
        val peer = SyncMerge.merge("b", null, SyncData(settings = original), listOf(base))
        store.syncUpdate { current ->
            CustomizationSettings(current.generation, candidateDisplay = CandidateDisplayConfig(labels = "1234567"))
        }
        val first = SyncSettings.read(context)
        val a = SyncMerge.merge("a", base, SyncData(settings = first), listOf(peer))

        store.syncUpdate { current ->
            CustomizationSettings(current.generation, keyBindings = KeyBindings(KeyBindings.defaults +
                (SkkCommand.DELETE_CANDIDATE to KeyGesture("1"))))
        }
        val second = SyncSettings.read(context)
        assertNotNull(first["custom.inputRules"])
        assertNotEquals(first["custom.inputRules"], second["custom.inputRules"])
        val b = SyncMerge.merge("b", peer, SyncData(settings = second), listOf(base))
        val merged = SyncMerge.merge("a", a, SyncData(settings = first), listOf(b)).data.settings
        assertTrue(merged["custom.inputRules"] in listOf(first["custom.inputRules"], second["custom.inputRules"]))
        SyncSettings.validate(context, second, merged)
        SyncSettings.apply(context, second, merged)
        assertEquals(merged["custom.inputRules"], SyncSettings.read(context)["custom.inputRules"])
    }

    @Test fun `設定保存後は置換の旧世代の確定を拒否する`() {
        val preferences = context.getSharedPreferences("sync-generation-test", Context.MODE_PRIVATE)
        val store = BasicSettingsStore(preferences, Executor { it.run() }, Executor { it.run() }, {})
        val generation = SyncSettings.generation()
        store.request(BasicSetting.HIDE_TOUCH_WITH_HARDWARE, false)
        assertTrue(SyncSettings.withGeneration(generation) { true })
        store.request(BasicSetting.CONFIRM_ONLY_ENTER, true)
        var applied = false
        assertFalse(SyncSettings.withGeneration(generation) { applied = true; true })
        assertFalse(applied)
        assertTrue(SyncSettings.withGeneration(SyncSettings.generation()) { true })
    }

    @Test fun `無効な候補表示設定を保存せずに拒否する`() {
        val original = SyncSettings.read(context)
        val merged = original + mapOf("custom.candidateDisplay.fixedPageSize" to "[99]",
            "basic.confirm_only_enter" to "true")
        assertThrows(IllegalArgumentException::class.java) { SyncSettings.validate(context, original, merged) }
        assertEquals(original, SyncSettings.read(context))
    }
}
