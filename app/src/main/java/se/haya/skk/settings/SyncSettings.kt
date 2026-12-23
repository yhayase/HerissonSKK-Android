package se.haya.skk.settings

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import se.haya.skk.core.PredictionOptions

/** 端末間で共有する設定を明示的に限定します。 */
internal object SyncSettings {
    private val basic = listOf(BasicSetting.CONFIRM_ONLY_ENTER, BasicSetting.DYNAMIC_COMPLETION,
        BasicSetting.SHOW_STATUS)
    private val mutationLock = Any()
    private var generation = 0L

    fun generation(): Long = synchronized(mutationLock) { generation }

    fun withGeneration(expected: Long, action: () -> Boolean): Boolean = synchronized(mutationLock) {
        if (generation != expected) false else action()
    }

    // 利用者の保存と同期の置換確定を直列化します。読み取り全体はこのロックで囲みません。
    fun <T> userMutation(included: Boolean = true, action: () -> T): T {
        if (!included) return action()
        return synchronized(mutationLock) {
            try { action() } finally { generation++ }
        }
    }

    fun includesBasic(key: BasicSetting) = key in basic

    private val customFields = mapOf(
        "punctuation" to listOf("period", "comma", "fullwidthParentheses", "fullwidthBrackets", "fullwidthSymbols"),
        "candidateDisplay" to listOf("pageMode", "fixedPageSize", "inlineCandidateCount", "showCompositionMarkers"),
    )

    fun read(context: Context): Map<String, String> {
        val customization = CustomizationRuntime.get(context).syncTask {
            check(it is CustomizationStoreStatus.Ready)
            it.settings
        }
        return BasicSettingsRuntime.get(context).readSynced(basic) +
            customizationValues(customization) + predictionValues(PredictionSettingsStore.readProfiles(context))
    }

    private fun customizationValues(settings: CustomizationSettings): Map<String, String> {
        val root = JSONObject(String(CustomizationJson.encode(settings), Charsets.UTF_8))
        return buildMap {

            val bindings = root.getJSONArray("keyBindings")
            val ordered = (0 until bindings.length()).map { bindings.getJSONObject(it) }
                .sortedBy { it.getString("command") }
            // 入力規則・操作キー・候補選択キーは組み合わせで検証されるため、同じ単位で同期します。
            put("custom.inputRules", JSONObject().apply {
                for (name in listOf("profile", "customRules", "emacsEnabled", "internalEmacsEnabled")) {
                    put(name, root.get(name))
                }
                put("keyBindings", JSONArray(ordered))
                put("labels", root.getJSONObject("candidateDisplay").get("labels"))
            }.toString())
            for ((group, fields) in customFields) {
                for (name in fields) {
                    put("custom.$group.$name", JSONArray().put(root.getJSONObject(group).get(name)).toString())
                }
            }
        }
    }

    private fun predictionValues(profiles: Map<PredictionKeyboard, KeyboardPredictionSettings>): Map<String, String> =
        buildMap {
            for ((keyboard, settings) in profiles) {
                put("prediction.${keyboard.prefix}.profile", settings.profile.name)
                for (feature in PredictionFeature.entries) {
                    put("prediction.${keyboard.prefix}.${feature.name}",
                        settings.custom?.let { feature.read(it).toString() } ?: "")
                }
            }
        }

    private fun changes(current: Map<String, String>, original: Map<String, String>, merged: Map<String, String>) =
        merged.filter { (key, value) -> key in current && current[key] == original[key] && value != current[key] }

    private fun updatedCustomization(current: CustomizationSettings, original: Map<String, String>,
                                     merged: Map<String, String>): CustomizationSettings = try {
        val changes = changes(customizationValues(current), original, merged)
        if (changes.isEmpty()) current else {
            val root = JSONObject(String(CustomizationJson.encode(current), Charsets.UTF_8))
            changes["custom.inputRules"]?.let {
                val input = JSONObject(it)
                require(input.keys().asSequence().toSet() ==
                    setOf("profile", "customRules", "emacsEnabled", "internalEmacsEnabled", "keyBindings", "labels"))
                for (name in listOf("profile", "customRules", "emacsEnabled", "internalEmacsEnabled", "keyBindings")) {
                    root.put(name, input.get(name))
                }
                root.getJSONObject("candidateDisplay").put("labels", input.get("labels"))
            }
            fun value(encoded: String): Any = JSONArray(encoded).let { require(it.length() == 1); it.get(0) }
            for ((group, fields) in customFields) {
                for (name in fields) {
                    changes["custom.$group.$name"]?.let { root.getJSONObject(group).put(name, value(it)) }
                }
            }
            val bytes = root.toString().toByteArray(Charsets.UTF_8)
            require(bytes.size <= CustomizationStore.MAX_FILE_BYTES)
            CustomizationJson.decode(bytes)
        }
    } catch (error: JSONException) {
        throw IllegalArgumentException("同期設定の形式が不正です", error)
    }

    private fun updatedPrediction(current: Map<PredictionKeyboard, KeyboardPredictionSettings>,
                                  original: Map<String, String>, merged: Map<String, String>):
            Map<PredictionKeyboard, KeyboardPredictionSettings> {
        val values = predictionValues(current)
        val next = values + changes(values, original, merged)
        return current.mapValues { (keyboard, settings) ->
            val prefix = "prediction.${keyboard.prefix}."
            val flags = PredictionFeature.entries.associateWith { next.getValue(prefix + it.name) }
            val custom = if (flags.values.all { it.isEmpty() }) null else {
                flags.entries.fold(PredictionOptions.TRADITIONAL) { options, (feature, flag) ->
                    feature.write(options, if (flag.isEmpty()) settings.custom?.let(feature::read) ?: false
                        else flag.toBooleanStrict())
                }
            }
            KeyboardPredictionSettings(PredictionProfile.valueOf(next.getValue(prefix + "profile")), custom)
        }
    }

    fun validate(context: Context, original: Map<String, String>, merged: Map<String, String>) {
        CustomizationRuntime.get(context).syncTask {
            check(it is CustomizationStoreStatus.Ready)
            updatedCustomization(it.settings, original, merged)
        }
        updatedPrediction(PredictionSettingsStore.readProfiles(context), original, merged)
        basic.forEach { key ->
            val name = "basic.${key.preferenceKey}"
            merged[name]?.let { it.toBooleanStrict() }
        }
    }

    fun apply(context: Context, original: Map<String, String>, merged: Map<String, String>) {
        val store = CustomizationRuntime.get(context)
        // 組み合わせの検証を保存前に済ませます。保存時にも現在の世代を再確認します。
        store.syncTask {
            check(it is CustomizationStoreStatus.Ready)
            updatedCustomization(it.settings, original, merged)
        }
        val prediction = PredictionSettingsStore.readProfiles(context)
        updatedPrediction(prediction, original, merged)
        val basicCurrent = BasicSettingsRuntime.get(context).readSynced(basic)
        val basicValues = basic.mapNotNull { key ->
            val name = "basic.${key.preferenceKey}"
            merged[name]?.takeIf { it != original[name] && original[name] == basicCurrent[name] }
                ?.let { key to it.toBooleanStrict() }
        }.toMap()
        store.syncUpdate { updatedCustomization(it, original, merged) }
        PredictionSettingsStore.applySync(context) { updatedPrediction(it, original, merged) }
        BasicSettingsRuntime.get(context).applySynced(original, basicValues)
    }
}

/** 保存済みの設定が同期停止後に遅れて公開されないよう、直列保存の終了まで待ちます。 */
internal fun <T> awaitSyncStoreTask(task: FutureTask<T>): T {
    var interrupted = false
    try {
        while (true) {
            try {
                return task.get()
            } catch (_: InterruptedException) {
                interrupted = true
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
