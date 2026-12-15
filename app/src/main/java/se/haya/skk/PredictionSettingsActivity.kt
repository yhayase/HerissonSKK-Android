package se.haya.skk

import android.os.Bundle
import androidx.preference.ListPreference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import se.haya.skk.core.PredictionOptions
import se.haya.skk.settings.BasicSetting
import se.haya.skk.settings.KeyboardPredictionSettings
import se.haya.skk.settings.PredictionFeature
import se.haya.skk.settings.PredictionKeyboard
import se.haya.skk.settings.PredictionProfile
import se.haya.skk.settings.PredictionSettingsStore

class PredictionSettingsActivity : SettingsPageActivity() {
    private lateinit var original: Map<PredictionKeyboard, KeyboardPredictionSettings>
    internal lateinit var draft: Map<PredictionKeyboard, KeyboardPredictionSettings>
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        original = savedInstanceState?.profiles("original") ?: PredictionSettingsStore.readProfiles(this)
        draft = savedInstanceState?.profiles("draft") ?: original
        super.onCreate(savedInstanceState)
        installSettingsPage("予測入力", PredictionSettingsFragment())
        setPageActions(::saveAndClose, ::resetDraftToDefaults)
        render()
    }

    internal fun change(keyboard: PredictionKeyboard, settings: KeyboardPredictionSettings) {
        draft = draft + (keyboard to settings)
        render()
    }

    override fun saveAndClose() {
        if (PredictionSettingsStore.save(this, original, draft)) finish()
        else renderPageState(draft != original, false, "保存できませんでした。変更内容は残しています。")
    }

    override fun resetDraftToDefaults() {
        draft = PredictionKeyboard.entries.associateWith { KeyboardPredictionSettings() }
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putProfiles("original", original)
        outState.putProfiles("draft", draft)
        super.onSaveInstanceState(outState)
    }

    private fun render() {
        (supportFragmentManager.findFragmentById(R.id.settings_content) as? PredictionSettingsFragment)?.refresh()
        val dirty = draft != original
        renderPageState(dirty, false, if (dirty) "変更は未保存です。" else null)
    }

    private fun Bundle.profiles(prefix: String) = PredictionKeyboard.entries.associateWith { keyboard ->
        val key = "$prefix.${keyboard.prefix}"
        val profile = PredictionProfile.valueOf(getString(key, PredictionProfile.TRADITIONAL.name))
        val custom = if (getBoolean("$key.custom")) {
            PredictionFeature.entries.fold(PredictionOptions.TRADITIONAL) { options, feature ->
                feature.write(options, getBoolean("$key.${feature.name}"))
            }
        } else null
        KeyboardPredictionSettings(profile, custom)
    }

    private fun Bundle.putProfiles(prefix: String, profiles: Map<PredictionKeyboard, KeyboardPredictionSettings>) {
        profiles.forEach { (keyboard, settings) ->
            val key = "$prefix.${keyboard.prefix}"
            putString(key, settings.profile.name)
            settings.custom?.let { custom ->
                putBoolean("$key.custom", true)
                PredictionFeature.entries.forEach { feature ->
                    putBoolean("$key.${feature.name}", feature.read(custom))
                }
            }
        }
    }
}

class PredictionSettingsFragment : PreferenceFragmentCompat() {
    private val profileRows = mutableMapOf<PredictionKeyboard, ListPreference>()
    private val featureRows = mutableMapOf<PredictionKeyboard, Map<PredictionFeature, SwitchPreferenceCompat>>()
    private val activitySettings get() = requireActivity() as PredictionSettingsActivity

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val context = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(context)
        PredictionKeyboard.entries.forEach { keyboard ->
            val category = PreferenceCategory(context).apply {
                title = keyboard.label
                isIconSpaceReserved = false
                preferenceScreen.addPreference(this)
            }
            profileRows[keyboard] = ListPreference(context).apply {
                key = PredictionSettingsStore.profileKey(keyboard)
                title = "${keyboard.label}の予測方式"
                dialogTitle = title
                entries = PredictionProfile.entries.map { it.label }.toTypedArray()
                entryValues = PredictionProfile.entries.map { it.name }.toTypedArray()
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                isPersistent = false
                isIconSpaceReserved = false
                setOnPreferenceChangeListener { _, value ->
                    val settings = activitySettings.draft.getValue(keyboard)
                    activitySettings.change(keyboard, settings.withProfile(PredictionProfile.valueOf(value as String)))
                    true
                }
                category.addPreference(this)
            }
            featureRows[keyboard] = PredictionFeature.entries.associateWith { feature ->
                SwitchPreferenceCompat(context).apply {
                    key = PredictionSettingsStore.featureKey(keyboard, feature)
                    title = feature.label
                    isSingleLineTitle = false
                    widgetLayoutResource = R.layout.preference_widget_material_switch
                    isPersistent = false
                    isIconSpaceReserved = false
                    setOnPreferenceChangeListener { _, value ->
                        val settings = activitySettings.draft.getValue(keyboard)
                        activitySettings.change(keyboard, settings.copy(custom = feature.write(settings.options, value as Boolean)))
                        true
                    }
                    category.addPreference(this)
                }
            }
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    internal fun refresh() {
        val globalLearning = requireContext().getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
            .getBoolean(BasicSetting.SAVE_PERSONAL_DATA.preferenceKey, BasicSetting.SAVE_PERSONAL_DATA.defaultValue)
        profileRows.forEach { (keyboard, row) ->
            val settings = activitySettings.draft.getValue(keyboard)
            val options = settings.options
            row.value = settings.profile.name
            featureRows.getValue(keyboard).forEach { (feature, preference) ->
                preference.isVisible = settings.profile == PredictionProfile.CUSTOM
                preference.isChecked = feature.read(options)
                val unavailable = when {
                    feature == PredictionFeature.CONTINUATION && !options.vocabulary &&
                        !(options.learning && globalLearning) -> "内蔵語彙または予測の履歴を有効にしてください。"
                    (feature == PredictionFeature.LEARNING || feature == PredictionFeature.KATAKANA) && !globalLearning ->
                        "「学習と補完」で「変換結果を学習する」を有効にしてください。"
                    else -> null
                }
                preference.isEnabled = unavailable == null
                preference.summary = unavailable ?: feature.description
            }
        }
    }
}
