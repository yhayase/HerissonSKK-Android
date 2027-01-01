package se.haya.skk.settings

import android.content.Context
import android.content.SharedPreferences
import se.haya.skk.core.PredictionOptions

internal enum class PredictionProfile(val label: String) {
    TRADITIONAL("従来のSKK"),
    EXTENDED("拡張予測"),
    CUSTOM("カスタム"),
}

internal enum class PredictionFeature(val label: String, val description: String) {
    VOCABULARY("予測語彙を使う", "端末に同梱した予測用の語彙と、拡張予測専用に設定した辞書から候補を表示します。"),
    CONTEXT("文脈で候補を並べ替える", "この入力欄で直前に入力した文字を使って候補を並べ替えます。"),
    DIRECT("直接入力から予測", "候補を選ぶと、入力したかなの末尾を置き換えるか、末尾に短い続きを追加します。"),
    CONTINUATION("確定後に続きを予測", "確定した文字の後に続く候補を表示します。"),
    KATAKANA("q で確定したカタカナを候補に出す", "保存済みのカタカナを予測に使います。新しい語の保存は設定の「学習と補完」にある「予測用の個人統計を記録する」で制御します。"),
    ;

    fun read(options: PredictionOptions): Boolean = with(options) {
        when (this@PredictionFeature) {
            VOCABULARY -> vocabulary
            CONTEXT -> context
            DIRECT -> direct
            CONTINUATION -> continuation
            KATAKANA -> katakana
        }
    }

    fun write(options: PredictionOptions, enabled: Boolean): PredictionOptions = with(options) {
        when (this@PredictionFeature) {
            VOCABULARY -> copy(vocabulary = enabled)
            CONTEXT -> copy(context = enabled)
            DIRECT -> copy(direct = enabled)
            CONTINUATION -> copy(continuation = enabled)
            KATAKANA -> copy(katakana = enabled)
        }
    }
}

internal data class KeyboardPredictionSettings(
    val profile: PredictionProfile = PredictionProfile.TRADITIONAL,
    val custom: PredictionOptions? = null,
) {
    val options: PredictionOptions get() = when (profile) {
        PredictionProfile.TRADITIONAL -> PredictionOptions.TRADITIONAL
        PredictionProfile.EXTENDED -> PredictionOptions.EXTENDED.copy(learning = false)
        PredictionProfile.CUSTOM -> custom ?: PredictionOptions.TRADITIONAL
    }

    fun withProfile(profile: PredictionProfile): KeyboardPredictionSettings = copy(
        profile = profile,
        custom = custom ?: options.takeIf { profile == PredictionProfile.CUSTOM },
    )
}

internal enum class PredictionKeyboard(val prefix: String, val label: String) {
    TOUCH("touch", "画面キーボード"),
    PHYSICAL("physical", "物理キーボード"),
}

internal object PredictionSettingsStore {
    private const val PREFS = "prediction_settings"

    fun read(context: Context, physical: Boolean): PredictionOptions {
        val options = readProfiles(context)
            .getValue(if (physical) PredictionKeyboard.PHYSICAL else PredictionKeyboard.TOUCH).options
        return options.copy(learning = options.enabled && BasicSetting.SAVE_PERSONAL_DATA.read(context) &&
            BasicSetting.RECORD_PREDICTION_STATS.read(context))
    }

    internal fun legacyRecordingDefault(context: Context): Boolean {
        val stored = preferences(context).all
        return PredictionKeyboard.entries.none { stored["${it.prefix}_learning"] == false }
    }

    @Synchronized
    fun readProfiles(context: Context): Map<PredictionKeyboard, KeyboardPredictionSettings> {
        val stored = preferences(context).all
        return PredictionKeyboard.entries.associateWith { readProfile(stored, it) }
    }

    @Synchronized
    fun save(
        context: Context,
        original: Map<PredictionKeyboard, KeyboardPredictionSettings>,
        draft: Map<PredictionKeyboard, KeyboardPredictionSettings>,
    ): Boolean {
        val changes = draft.filter { (keyboard, value) -> value != original.getValue(keyboard) }
        val prefs = preferences(context)
        val stored = prefs.all
        if (changes.keys.any { readProfile(stored, it) != original.getValue(it) }) return false
        return SyncSettings.userMutation(changes.isNotEmpty()) { saveProfiles(prefs, stored, changes) }.also {
            if (it && changes.isNotEmpty()) runCatching { se.haya.skk.sync.SyncScheduler.changed(context) }
        }
    }

    @Synchronized
    fun applySync(context: Context, transform: (Map<PredictionKeyboard, KeyboardPredictionSettings>) ->
        Map<PredictionKeyboard, KeyboardPredictionSettings>) {
        val prefs = preferences(context)
        val stored = prefs.all
        val current = PredictionKeyboard.entries.associateWith { readProfile(stored, it) }
        val draft = transform(current)
        check(saveProfiles(prefs, stored, draft.filter { (keyboard, value) -> value != current[keyboard] }))
    }

    @Synchronized
    fun initialize(context: Context, profiles: Map<PredictionKeyboard, PredictionProfile>): Boolean {
        val prefs = preferences(context)
        val stored = prefs.all
        val changes = profiles.filterKeys { profileKey(it) !in stored }
            .mapValues { KeyboardPredictionSettings(it.value) }
        return SyncSettings.userMutation(changes.isNotEmpty()) { saveProfiles(prefs, stored, changes) }.also {
            if (it && changes.isNotEmpty()) runCatching { se.haya.skk.sync.SyncScheduler.changed(context) }
        }
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun profileKey(keyboard: PredictionKeyboard) = "${keyboard.prefix}_profile"

    internal fun featureKey(keyboard: PredictionKeyboard, feature: PredictionFeature) =
        "${keyboard.prefix}_${feature.name.lowercase()}"

    private fun readProfile(stored: Map<String, *>, keyboard: PredictionKeyboard): KeyboardPredictionSettings {
        val profile = PredictionProfile.entries.firstOrNull { it.name == stored[profileKey(keyboard)] }
            ?: PredictionProfile.TRADITIONAL
        val flags = PredictionFeature.entries.associateWith { stored[featureKey(keyboard, it)] as? Boolean }
        val custom = if (flags.values.any { it != null }) {
            flags.entries.fold(PredictionOptions.TRADITIONAL) { options, (feature, value) ->
                feature.write(options, value == true)
            }
        } else null
        return KeyboardPredictionSettings(profile, custom)
    }

    private fun saveProfiles(
        prefs: SharedPreferences,
        stored: Map<String, *>,
        changes: Map<PredictionKeyboard, KeyboardPredictionSettings>,
    ): Boolean {
        if (changes.isEmpty()) return true
        val editor = prefs.edit()
        val keys = mutableSetOf<String>()
        changes.forEach { (keyboard, settings) ->
            val key = profileKey(keyboard)
            editor.putString(key, settings.profile.name)
            keys += key
            PredictionFeature.entries.forEach { feature ->
                val flag = featureKey(keyboard, feature)
                val custom = settings.custom
                if (custom == null) editor.remove(flag) else editor.putBoolean(flag, feature.read(custom))
                keys += flag
            }
        }
        if (runCatching { editor.commit() }.getOrDefault(false)) return true
        // 保存に失敗した変更がメモリー上に残らないようにします。
        runCatching {
            val undo = prefs.edit()
            keys.forEach { key ->
                when (val value = stored[key]) {
                    is String -> undo.putString(key, value)
                    is Boolean -> undo.putBoolean(key, value)
                    else -> undo.remove(key)
                }
            }
            undo.commit()
        }
        return false
    }
}
