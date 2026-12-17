package se.haya.skk

import android.content.Context.MODE_PRIVATE
import android.os.Bundle
import android.widget.Button
import androidx.preference.ListPreference
import androidx.preference.SwitchPreferenceCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.PredictionOptions
import se.haya.skk.settings.PredictionProfile
import se.haya.skk.settings.PredictionSettingsStore

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class PredictionSettingsActivityTest {
    @Test fun `初期設定の完了状態にかかわらず既存利用者は両方とも従来のSKKになる`() {
        val context = RuntimeEnvironment.getApplication()
        for (completed in listOf(false, true)) {
            context.getSharedPreferences("setup", MODE_PRIVATE).edit().putBoolean("completed", completed).commit()
            assertEquals(PredictionOptions.TRADITIONAL, PredictionSettingsStore.read(context, physical = true))
            assertEquals(PredictionOptions.TRADITIONAL, PredictionSettingsStore.read(context, physical = false))
        }
    }

    @Test fun `カタカナ候補だけのカスタム設定と物理側の拡張設定を再作成後に一緒に保存できる`() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putBoolean("save_personal_data", false).commit()
        val stored = context.getSharedPreferences("prediction_settings", MODE_PRIVATE)
        stored.edit()
            .putBoolean("touch_learning", false).commit()
        val controller = Robolectric.buildActivity(PredictionSettingsActivity::class.java).setup()
        val fragment = controller.get().page()
        assertTrue(requireNotNull(fragment.findPreference<ListPreference>("touch_profile"))
            .callChangeListener(PredictionProfile.CUSTOM.name))
        val katakana = requireNotNull(fragment.findPreference<SwitchPreferenceCompat>("touch_katakana"))
        val direct = requireNotNull(fragment.findPreference<SwitchPreferenceCompat>("touch_direct"))
        val continuation = requireNotNull(fragment.findPreference<SwitchPreferenceCompat>("touch_continuation"))
        val learning = requireNotNull(fragment.findPreference<SwitchPreferenceCompat>("touch_learning"))
        assertTrue(katakana.isVisible && katakana.isEnabled)
        assertTrue(direct.isEnabled)
        assertTrue(continuation.isEnabled)
        assertTrue(learning.isEnabled)
        assertFalse(learning.isChecked)
        assertEquals("予測用の個人統計を記録する", learning.title)
        assertTrue(katakana.callChangeListener(true))
        assertTrue(requireNotNull(fragment.findPreference<ListPreference>("physical_profile"))
            .callChangeListener(PredictionProfile.EXTENDED.name))
        val state = Bundle()
        controller.pause().saveInstanceState(state).stop().destroy()

        val restored = Robolectric.buildActivity(PredictionSettingsActivity::class.java).setup(state)
        val activity = restored.get()
        assertEquals(PredictionOptions.TRADITIONAL, PredictionSettingsStore.read(activity, physical = false))
        assertEquals(PredictionOptions.TRADITIONAL, PredictionSettingsStore.read(activity, physical = true))
        activity.findViewById<Button>(R.id.settings_save).performClick()
        assertTrue(activity.isFinishing)
        assertFalse(stored.getBoolean("touch_learning", true))
        assertEquals(PredictionOptions(katakana = true), PredictionSettingsStore.read(activity, physical = false))
        assertEquals(PredictionOptions.EXTENDED, PredictionSettingsStore.read(activity, physical = true))
        restored.pause().stop().destroy()
    }

    private fun PredictionSettingsActivity.page() =
        supportFragmentManager.findFragmentById(R.id.settings_content) as PredictionSettingsFragment
}
