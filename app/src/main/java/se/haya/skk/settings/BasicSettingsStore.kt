package se.haya.skk.settings

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.Executors
import se.haya.skk.dictionary.DictionaryRuntime

internal enum class BasicSetting(val preferenceKey: String, val defaultValue: Boolean) {
    SAVE_PERSONAL_DATA("save_personal_data", true),
    RECORD_PREDICTION_STATS("record_prediction_stats", true),
    SHOW_STATUS("show_status", true),
    DYNAMIC_COMPLETION("dynamic_completion", false),
    HIDE_TOUCH_WITH_HARDWARE("hide_touch_keyboard_with_hardware", true),
    CONFIRM_ONLY_ENTER("confirm_only_enter", false);

    fun read(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (this == RECORD_PREDICTION_STATS && !prefs.contains(preferenceKey)) {
            return PredictionSettingsStore.legacyRecordingDefault(context)
        }
        return prefs.getBoolean(preferenceKey, defaultValue)
    }
}

internal enum class BasicSaveStatus { IDLE, PENDING, SAVED, FAILED }

internal data class BasicSettingState(
    val savedValue: Boolean,
    val visibleValue: Boolean,
    val status: BasicSaveStatus = BasicSaveStatus.IDLE,
    val failedValue: Boolean? = null,
)

/** 一般設定の保存結果を Activity の再作成後にも保持します。 */
internal class BasicSettingsStore(
    private val preferences: SharedPreferences,
    private val worker: Executor,
    private val callback: Executor,
    private val setPersonalAllowed: (Boolean) -> Unit,
    private val commitEditor: (SharedPreferences.Editor) -> Boolean = { it.commit() },
    private val predictionStatsDefault: Boolean = BasicSetting.RECORD_PREDICTION_STATS.defaultValue,
    private val setStatsAllowed: (Boolean) -> Unit = {},
    private val onSaved: () -> Unit = {},
) {
    private fun storedValue(key: BasicSetting) = preferences.getBoolean(key.preferenceKey,
        if (key == BasicSetting.RECORD_PREDICTION_STATS) predictionStatsDefault else key.defaultValue)

    private fun valueAfterFailure(key: BasicSetting, previous: Boolean) = when (key) {
        BasicSetting.SAVE_PERSONAL_DATA, BasicSetting.RECORD_PREDICTION_STATS -> false
        else -> previous
    }

    private val states = BasicSetting.entries.associateWith { key ->
        val value = storedValue(key)
        BasicSettingState(value, value)
    }.toMutableMap()
    private val observers = mutableSetOf<(Map<BasicSetting, BasicSettingState>) -> Unit>()
    private val requestVersions = BasicSetting.entries.associateWith { 0L }.toMutableMap()
    private val completedVersions = BasicSetting.entries.associateWith { 0L }.toMutableMap()

    @Synchronized fun snapshot(): Map<BasicSetting, BasicSettingState> = states.toMap()

    fun observe(observer: (Map<BasicSetting, BasicSettingState>) -> Unit): Closeable {
        val initial = synchronized(this) {
            observers += observer
            states.toMap()
        }
        observer(initial)
        return Closeable { synchronized(this) { observers -= observer } }
    }

    fun request(key: BasicSetting, value: Boolean) {
        val version: Long? = synchronized(this) {
            val old = states.getValue(key)
            if (old.status == BasicSaveStatus.PENDING &&
                !(key == BasicSetting.SAVE_PERSONAL_DATA && !value && old.visibleValue)) null
            else if (old.visibleValue == value && old.status != BasicSaveStatus.FAILED) null
            else {
                // 初期化を commit 前に済ませ、許可中の待機要求を直ちに失効させます。
                // enable の commit はメモリー値を先に変えるため、成功まで禁止を維持します。
                if (key == BasicSetting.SAVE_PERSONAL_DATA) setPersonalAllowed(false)
                if (key == BasicSetting.RECORD_PREDICTION_STATS) setStatsAllowed(false)
                val nextVersion = requestVersions.getValue(key) + 1
                requestVersions[key] = nextVersion
                states[key] = old.copy(visibleValue = value, status = BasicSaveStatus.PENDING, failedValue = null)
                nextVersion
            }
        }
        if (version == null) return
        notifyObservers()
        worker.execute {
            val hadValue = preferences.contains(key.preferenceKey)
            val previous = storedValue(key)
            val saved = SyncSettings.userMutation(SyncSettings.includesBasic(key)) {
                val result = runCatching { commitEditor(preferences.edit().putBoolean(key.preferenceKey, value)) }
                    .getOrDefault(false)
                if (!result) {
                    // commit() が false でも SharedPreferences のメモリー値は変更され得ます。
                    runCatching {
                        val undo = preferences.edit()
                        if (hadValue) undo.putBoolean(key.preferenceKey, previous)
                        else undo.remove(key.preferenceKey)
                        commitEditor(undo)
                    }
                }
                result
            }
            if (saved && SyncSettings.includesBasic(key)) runCatching(onSaved)
            callback.execute {
                synchronized(this) {
                    if (version > completedVersions.getValue(key)) {
                        completedVersions[key] = version
                        val old = states.getValue(key)
                        val durableValue = if (saved) value else previous
                        states[key] = if (version != requestVersions.getValue(key)) {
                            old.copy(savedValue = durableValue)
                        } else if (saved) {
                            if (key == BasicSetting.SAVE_PERSONAL_DATA && value) setPersonalAllowed(true)
                            if (key == BasicSetting.RECORD_PREDICTION_STATS && value) setStatsAllowed(true)
                            old.copy(savedValue = value, visibleValue = value, status = BasicSaveStatus.SAVED)
                        } else {
                            // 保存失敗によって学習を自動再許可しません。
                            old.copy(savedValue = durableValue,
                                visibleValue = valueAfterFailure(key, durableValue),
                                status = BasicSaveStatus.FAILED, failedValue = value)
                        }
                    }
                }
                notifyObservers()
            }
        }
    }

    /** 画面の変更を一度に保存し、失敗時は下書きを再試行できるようにします。 */
    fun saveBatch(values: Map<BasicSetting, Boolean>, complete: (Boolean) -> Unit) {
        val batch = synchronized(this) {
            if (states.values.any { it.status == BasicSaveStatus.PENDING }) null else {
                val changed = values.filter { (key, value) ->
                    val current = states.getValue(key)
                    current.savedValue != value || current.status == BasicSaveStatus.FAILED
                }
                if (changed.isEmpty()) BatchSave(emptyMap(), emptyMap()) else {
                    if (BasicSetting.SAVE_PERSONAL_DATA in changed) setPersonalAllowed(false)
                    if (BasicSetting.RECORD_PREDICTION_STATS in changed) setStatsAllowed(false)
                    val versions = changed.mapValues { (key, value) ->
                    val version = requestVersions.getValue(key) + 1
                    requestVersions[key] = version
                    states[key] = states.getValue(key).copy(visibleValue = value,
                        status = BasicSaveStatus.PENDING, failedValue = null)
                    version
                }
                    BatchSave(changed, versions)
                }
            }
        }
        if (batch == null) { complete(false); return }
        if (batch.values.isEmpty()) { complete(true); return }
        notifyObservers()
        worker.execute {
            val previous = batch.values.keys.associateWith { key ->
                preferences.contains(key.preferenceKey) to storedValue(key)
            }
            val edit = preferences.edit()
            batch.values.forEach { (key, value) -> edit.putBoolean(key.preferenceKey, value) }
            val saved = SyncSettings.userMutation(batch.values.keys.any(SyncSettings::includesBasic)) {
                val result = runCatching { commitEditor(edit) }.getOrDefault(false)
                if (!result) runCatching {
                    val undo = preferences.edit()
                    previous.forEach { (key, old) ->
                        if (old.first) undo.putBoolean(key.preferenceKey, old.second) else undo.remove(key.preferenceKey)
                    }
                    commitEditor(undo)
                }
                result
            }
            if (saved && batch.values.keys.any(SyncSettings::includesBasic)) runCatching(onSaved)
            callback.execute {
                synchronized(this) {
                    batch.values.forEach { (key, value) ->
                        val version = batch.versions.getValue(key)
                        if (version > completedVersions.getValue(key)) {
                            completedVersions[key] = version
                            val durable = if (saved) value else previous.getValue(key).second
                            val old = states.getValue(key)
                            states[key] = if (version != requestVersions.getValue(key)) old.copy(savedValue = durable)
                            else if (saved) {
                                if (key == BasicSetting.SAVE_PERSONAL_DATA && value) setPersonalAllowed(true)
                                if (key == BasicSetting.RECORD_PREDICTION_STATS && value) setStatsAllowed(true)
                                BasicSettingState(value, value, BasicSaveStatus.SAVED)
                            } else BasicSettingState(durable,
                                valueAfterFailure(key, durable),
                                BasicSaveStatus.FAILED, value)
                        }
                    }
                }
                notifyObservers()
                complete(saved)
            }
        }
    }

    internal fun readSynced(keys: List<BasicSetting>): Map<String, String> {
        val task = FutureTask {
            keys.associate { "basic.${it.preferenceKey}" to storedValue(it).toString() }
        }
        worker.execute(task)
        return awaitSyncStoreTask(task)
    }

    internal fun applySynced(original: Map<String, String>, values: Map<BasicSetting, Boolean>) {
        if (values.isEmpty()) return
        val task = FutureTask {
            synchronized(this) {
                val changes = values.filter { (key, _) ->
                    states.getValue(key).status != BasicSaveStatus.PENDING &&
                        storedValue(key).toString() == original["basic.${key.preferenceKey}"]
                }
                if (changes.isNotEmpty()) {
                    val previous = changes.keys.associateWith { preferences.contains(it.preferenceKey) to storedValue(it) }
                    val edit = preferences.edit()
                    changes.forEach { (key, value) -> edit.putBoolean(key.preferenceKey, value) }
                    if (!runCatching { commitEditor(edit) }.getOrDefault(false)) {
                        val undo = preferences.edit()
                        previous.forEach { (key, old) ->
                            if (old.first) undo.putBoolean(key.preferenceKey, old.second) else undo.remove(key.preferenceKey)
                        }
                        runCatching { commitEditor(undo) }
                        error("同期設定を保存できません")
                    }
                    changes.forEach { (key, value) ->
                        states[key] = BasicSettingState(value, value, BasicSaveStatus.SAVED)
                    }
                }
            }
            callback.execute { notifyObservers() }
        }
        worker.execute(task)
        awaitSyncStoreTask(task)
    }

    private data class BatchSave(
        val values: Map<BasicSetting, Boolean>,
        val versions: Map<BasicSetting, Long>,
    )

    private fun notifyObservers() {
        val (current, listeners) = synchronized(this) { states.toMap() to observers.toList() }
        listeners.forEach { it(current) }
    }
}

/** アプリプロセス中は保留・失敗状態を保持し、Activity を所有しません。 */
internal object BasicSettingsRuntime {
    @Volatile private var instance: BasicSettingsStore? = null

    @Synchronized fun get(context: Context): BasicSettingsStore = instance ?: run {
        val application = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        BasicSettingsStore(
            application.getSharedPreferences("settings", Context.MODE_PRIVATE),
            Executors.newSingleThreadExecutor(),
            Executor { check(main.post(it)) },
            { allowed -> DictionaryRuntime.get(application).personalDataPolicy.setAllowed(allowed) },
            predictionStatsDefault = PredictionSettingsStore.legacyRecordingDefault(application),
            setStatsAllowed = { DictionaryRuntime.get(application).predictionStatsPolicy.setAllowed(it) },
            onSaved = { se.haya.skk.sync.SyncScheduler.changed(application) },
        ).also { instance = it }
    }
}
