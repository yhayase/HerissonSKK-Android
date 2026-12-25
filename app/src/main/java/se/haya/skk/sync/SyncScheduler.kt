package se.haya.skk.sync

import android.os.CancellationSignal
import android.content.Context
import android.content.SharedPreferences
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.ListenableWorker.Result as WorkResult
import androidx.work.WorkerParameters
import se.haya.skk.dictionary.DictionaryManager
import se.haya.skk.dictionary.DictionaryRuntime
import se.haya.skk.dictionary.EXPLICIT_DELAY
import se.haya.skk.dictionary.SyncSchedule
import se.haya.skk.settings.SyncSettings
import se.haya.skk.sync.drive.DriveAccess
import se.haya.skk.sync.drive.DriveAuthException
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class SyncError { AUTH, KEY, DATA, NETWORK, CAPACITY, LOCAL, CONFLICT }

data class SyncStatus(
    val enabled: Boolean,
    val running: Boolean,
    val lastSuccess: Long?,
    val error: SyncError?,
    val account: String?,
    val waiting: NetworkWait?,
)

@ConsistentCopyVisibility
data class SyncConfirmation internal constructor(
    val revision: Long,
    val settingsDigest: String,
    val remoteDigest: String,
    internal val attempt: SyncSetup.Attempt,
    internal val resumeConfirmed: Boolean = false,
    internal val join: JoinPreview? = null,
) {
    internal fun commitIfCurrent(
        linked: Boolean, currentRevision: Long, currentRemote: String, takeShared: Boolean = false, commit: () -> Unit,
    ) {
        val resuming = linked || (!takeShared && join?.resuming == true)
        if (revision != currentRevision || remoteDigest != currentRemote ||
            linked && (join != null || takeShared) || resuming != resumeConfirmed
        ) throw SyncConflictException()
        commit()
    }
}

/** 画面の再作成後に古い通信が完了しても、別の設定や停止を取り消せないようにします。 */
internal class SyncSetup {
    class Attempt(val binding: String)
    private var current: Attempt? = null

    @Synchronized fun begin(binding: String, enabled: () -> Boolean): Attempt? {
        if (enabled()) return null
        return Attempt(binding).also { current = it }
    }

    @Synchronized fun finish(attempt: Attempt, binding: String, enabled: () -> Boolean, commit: () -> Unit) {
        if (attempt !== current || attempt.binding != binding || enabled()) throw DriveAuthException()
        current = null
        commit()
    }

    @Synchronized fun disable(stop: () -> Unit) {
        current = null
        stop()
    }
}

internal class SyncDisableException(cause: Exception) : IOException(cause)

object SyncScheduler {
    private const val PERIODIC = "drive-sync-periodic"
    internal const val CHANGED = "drive-sync-changed"
    private const val MANUAL = "drive-sync-manual"
    private const val GENERATION = "generation"
    private val lock = SyncSetup()
    private val permission = ManualPermission()

    fun blockMobile(context: Context) = prefs(context).getBoolean("blockMobile", true)

    fun setBlockMobile(context: Context, block: Boolean) {
        prefs(context).edit().putBoolean("blockMobile", block)
            .putString("networkPolicy", UUID.randomUUID().toString()).apply()
    }

    internal fun manualScope(context: Context): ManualScope? = synchronized(lock) {
        val generation = generation(context) ?: return null
        val account = DriveAccess(context).account() ?: return null
        ManualScope(generation, account, SyncSettings.generation(), prefs(context).getString("networkPolicy", null))
    }

    private val workerLock = Any()
    private val scheduleLock = Any()
    private var reserved: Pair<String, Long>? = null
    private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    @Volatile private var running: String? = null

    // 旧版の予約と参加記録は移行せず、新しい同意が成立するまで無効にします。
    private fun prefs(context: Context) = context.getSharedPreferences("sync_scheduler_fresh", Context.MODE_PRIVATE)

    internal fun joinStore(context: Context) =
        JoinEvidenceStore(File(context.noBackupFilesDir, "sync-join-fresh"), prefs(context))

    internal fun generation(context: Context): String? = prefs(context).getString(GENERATION, null)

    internal fun isEnabled(context: Context): Boolean = generation(context) != null

    internal fun hasPendingMerge(context: Context): Boolean {
        val prefs = prefs(context)
        return JoinEvidenceStore.pendingBinding(prefs) != null && prefs.getLong("confirmedRevision", -1) >= 0
    }

    fun status(context: Context): SyncStatus {
        val prefs = prefs(context)
        return SyncStatus(
            enabled = prefs.getString(GENERATION, null) != null,
            running = running != null && running == prefs.getString(GENERATION, null),
            lastSuccess = prefs.getLong("lastSuccess", 0).takeIf { it > 0 },
            error = prefs.getString("error", null)?.let(SyncError::valueOf),
            account = DriveAccess(context).account(),
            waiting = SyncNetwork(context).waiting(),
        )
    }

    fun isLinked(context: Context, binding: String? = DriveAccess(context).binding()): Boolean =
        binding != null && DictionaryRuntime.get(context).syncSnapshot().accountBinding == binding

    internal fun beginSetup(context: Context, binding: String) =
        lock.begin(binding) { isEnabled(context) }

    internal fun connect(
        context: Context,
        account: String,
        generated: String?,
        entered: String,
        takeShared: Boolean,
        confirmation: SyncConfirmation,
    ) {
        val access = DriveAccess(context)
        val binding = access.previewBinding(account, generated, entered)
        val manager = DictionaryRuntime.get(context)
        // ワーカーと同じ順に排他し、再確認と有効化の間に一括操作を割り込ませません。
        manager.withSync {
            // 通信中にも停止や新しい設定を開始できます。
            val currentRemote = remoteDigest(access.preview(account, generated, entered))
            val enabled = commitSetup(context, manager, binding, takeShared, confirmation, currentRemote) {
                access.storeCredentials(account, generated, entered)
            }
            synchronized(lock) {
                if (generation(context) == enabled) {
                    periodic(context, enabled, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE)
                    manual(context)
                }
            }
        }
    }

    /** withSync の中で、通信と確認記録の保存を終えてから入力キューに確定処理だけを積みます。 */
    internal fun commitSetup(
        context: Context, manager: DictionaryManager, binding: String, takeShared: Boolean,
        confirmation: SyncConfirmation, currentRemote: String, storeCredentials: () -> Unit,
    ): String {
        val prefs = prefs(context)
        val generation = UUID.randomUUID().toString()
        val sameBinding = prefs.getString("binding", null) == binding
        val store = joinStore(context)
        val edit = prefs.edit().putString(GENERATION, generation)
            .putString("confirmedSettings", confirmation.settingsDigest)
            .putString("confirmedRemote", confirmation.remoteDigest)
            .remove("error")
        edit.remove("settingsDeadline").remove("acknowledgedSettings").remove("lastStart")
        if (!sameBinding) edit.remove("lastSuccess")
        if (!prefs.contains("device")) edit.putString("device", UUID.randomUUID().toString())
        store.stage(edit, generation, confirmation, takeShared)
        try {
            manager.commitSyncSetup { revision, accountBinding ->
                lock.finish(confirmation.attempt, binding, { isEnabled(context) }) {
                    confirmation.commitIfCurrent(accountBinding == binding, revision, currentRemote, takeShared) {
                        storeCredentials()
                        save(edit)
                    }
                }
            }
        } catch (error: Exception) {
            if (!takeShared && confirmation.join != null) store.discard(generation)
            throw error
        }
        store.removeUnused()
        return generation
    }

    private fun periodic(context: Context, generation: String, policy: ExistingPeriodicWorkPolicy) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, policy,
            PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
                .setInitialDelay(6, TimeUnit.HOURS)
                .setConstraints(constraints).setInputData(input(generation)).build())
    }

    fun disable(context: Context) = lock.disable {
        // 世代の削除に失敗しても、再起動後に古い予約と認証情報が揃わないよう両方を破棄します。
        var failure: SyncDisableException? = null
        fun attempt(action: () -> Unit) {
            try {
                action()
            } catch (error: Exception) {
                failure?.addSuppressed(error) ?: run { failure = SyncDisableException(error) }
            }
        }
        attempt { save(prefs(context).edit().remove(GENERATION).remove("error")) }
        synchronized(scheduleLock) {
            reserved = null
            attempt { WorkManager.getInstance(context).cancelUniqueWork(PERIODIC) }
            attempt { WorkManager.getInstance(context).cancelUniqueWork(CHANGED) }
            attempt { WorkManager.getInstance(context).cancelAllWorkByTag(CHANGED) }
            attempt { WorkManager.getInstance(context).cancelUniqueWork(MANUAL) }
        }
        attempt { DriveAccess(context).disconnect() }
        failure?.let { throw it }
    }

    /** 共有設定の保存。送信中に再度保存された場合は完了時に期限を消しません。 */
    fun changed(context: Context): Unit = synchronized(scheduleLock) {
        val generation = generation(context) ?: return
        val prefs = prefs(context)
        val deadline = minOf(prefs.getLong("settingsDeadline", Long.MAX_VALUE),
            System.currentTimeMillis() + EXPLICIT_DELAY)
        save(prefs.edit().putLong("settingsDeadline", deadline)
            .putLong("settingsRevision", prefs.getLong("settingsRevision", 0) + 1))
        reserve(context, generation, deadline)
    }

    internal fun recover(context: Context, schedule: SyncSchedule) {
        val generation = generation(context) ?: return
        val prefs = prefs(context)
        synchronized(scheduleLock) {
            if (generation != generation(context)) return
            periodic(context, generation, ExistingPeriodicWorkPolicy.UPDATE)
            schedule(context, schedule)
        }
        // 設定の保存と通知の間に終了した場合も拾います。保存側が通知できるよう排他の外で読みます。
        val acknowledged = prefs.getString("acknowledgedSettings", null) ?: return
        val current = settingsDigest(SyncSettings.read(context))
        synchronized(scheduleLock) {
            if (generation == generation(context) && acknowledged == prefs.getString("acknowledgedSettings", null) &&
                acknowledged != current && !prefs.contains("settingsDeadline")) changed(context)
        }
    }

    internal fun schedule(context: Context, schedule: SyncSchedule): Unit = synchronized(scheduleLock) {
        val generation = generation(context) ?: return
        val deadline = deadline(prefs(context), schedule) ?: return
        reserve(context, generation, deadline)
    }

    private fun deadline(prefs: SharedPreferences, schedule: SyncSchedule): Long? {
        if (prefs.getBoolean("publishing", false)) return 0L
        return minOf(schedule.deadline(prefs.getLong("lastStart", 0)) ?: Long.MAX_VALUE,
            prefs.getLong("settingsDeadline", Long.MAX_VALUE)).takeUnless { it == Long.MAX_VALUE }
    }

    // 期限ごとに名前を分け、前倒しで実行中の通信を取り消さないようにします。
    // 古い予約は実行直前に未送信の有無と期限を再確認します。
    private fun reserve(context: Context, generation: String, deadline: Long) {
        if (reserved?.let { it.first == generation && it.second <= deadline } == true) return
        val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraints)
            .setInitialDelay((deadline - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .addTag(CHANGED).setInputData(input(generation)).build()
        // 同じ即時期限でも、直前のワーカーが終了を通知する前に次の一括処理が完了し得ます。
        val cycle = prefs(context).getLong("cycle", 0)
        WorkManager.getInstance(context).enqueueUniqueWork("$CHANGED-$generation-$cycle-$deadline",
            ExistingWorkPolicy.KEEP, request)
        reserved = generation to deadline
    }

    fun manual(context: Context) {
        val generation = prefs(context).getString(GENERATION, null) ?: return
        enqueueManual(context, generation)
    }

    internal fun manualOnce(context: Context, scope: ManualScope) = synchronized(lock) {
        if (scope == manualScope(context)) enqueueManual(context, scope.generation, scope)
    }

    private fun input(generation: String): Data = Data.Builder().putString(GENERATION, generation).build()

    private fun enqueueManual(context: Context, generation: String, scope: ManualScope? = null) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(constraints)
            .setInputData(input(generation)).build()
        bindManual(context, request.id, scope)
        WorkManager.getInstance(context).enqueueUniqueWork(MANUAL, ExistingWorkPolicy.REPLACE, request)
    }

    // 辞書の一括操作と同じゲート内で、共有データが読み取り可能であることを確認します。
    internal fun validateOnline(context: Context) {
        val prefs = prefs(context)
        if (prefs.getString(GENERATION, null) == null) return
        val access = DriveAccess(context)
        if (access.binding() != prefs.getString("binding", null)) throw DriveAuthException()
        access.open().readAll()
    }

    internal fun bindManual(context: Context, id: UUID, scope: ManualScope?) {
        permission.replace(id, scope?.takeIf { it == manualScope(context) })
    }

    internal fun workerNetwork(context: Context, generation: String?, id: UUID, attempt: Int,
                               cancellation: CancellationSignal): SyncNetwork {
        val scope = permission.consume(id, attempt)
        return SyncNetwork(context, cancellation) {
            scope != null && scope.generation == generation && scope == manualScope(context)
        }
    }

    internal fun run(context: Context, generation: String?, id: UUID, attempt: Int,
                     cancellation: CancellationSignal, changed: Boolean): WorkResult {
        val network = workerNetwork(context, generation, id, attempt, cancellation)
        return runWorker(context, generation, network, cancellation, changed)
    }

    private fun runWorker(context: Context, generation: String?, network: SyncNetwork,
                          cancellation: CancellationSignal, changed: Boolean): WorkResult = synchronized(workerLock) {
        val prefs = prefs(context)
        if (generation == null || generation != prefs.getString(GENERATION, null)) return WorkResult.success()
        if (prefs.getString("error", null) == SyncError.CONFLICT.name) return WorkResult.failure()
        running = generation
        try {
            if (DriveAccess(context).account() == null) throw DriveAuthException()
            val manager = DictionaryRuntime.get(context)
            val settingsRevision = synchronized(scheduleLock) {
                if (changed) {
                    reserved = null
                    val due = deadline(prefs, manager.syncSchedule()) ?: return WorkResult.success()
                    if (due > System.currentTimeMillis()) {
                        reserve(context, generation, due)
                        return WorkResult.success()
                    }
                }
                prefs.getLong("settingsRevision", 0)
            }
            network.check()
            synchronized(lock) {
                if (generation != generation(context)) return WorkResult.success()
                save(prefs.edit().putLong("lastStart", System.currentTimeMillis()))
            }
            val access = DriveAccess(context, network)
            val binding = prefs.getString("binding", null) ?: throw DriveAuthException()
            fun checkCurrent() {
                if (generation != prefs.getString(GENERATION, null) ||
                    access.binding() != binding) throw DriveAuthException()
            }
            checkCurrent()
            val device = prefs.getString("device", null) ?: throw IllegalStateException()
            var publishedSettings: String? = null
            val completed = manager.withSync {
                val coordinator = SyncCoordinator(
                    snapshot = manager::syncSnapshot,
                    apply = { original, data, account, baseline, expectedGeneration, learningReset ->
                        synchronized(lock) {
                            checkCurrent()
                            manager.applySyncSnapshot(original, data, account, baseline, learningReset) { commit ->
                                if (expectedGeneration == null) commit()
                                else SyncSettings.withGeneration(expectedGeneration, commit)
                            }
                        }
                    },
                    settingsGeneration = SyncSettings::generation,
                    readSettings = { SyncSettings.read(context) },
                    applySettings = { original, merged ->
                        synchronized(lock) {
                            checkCurrent()
                            SyncSettings.apply(context, original, merged)
                            // 保存中の新しい端末設定は、今回送った設定として扱いません。
                            publishedSettings = settingsDigest(original + merged.filterKeys { it in original })
                        }
                    },
                    validateSettings = { original, merged -> SyncSettings.validate(context, original, merged) },
                    checkBinding = ::checkCurrent,
                )
                val confirmedRevision = prefs.getLong("confirmedRevision", -1)
                coordinator.sync(
                    device, binding, prefs.getBoolean("takeShared", false),
                    confirmedRevision,
                    prefs.getString("confirmedSettings", null),
                    prefs.getString("confirmedRemote", null),
                    access.open(),
                    joinEvidence = { joinStore(context).read(binding, confirmedRevision) },
                )
            }
            if (!completed) return WorkResult.retry()
            synchronized(lock) {
                if (generation == prefs.getString(GENERATION, null)) {
                    synchronized(scheduleLock) {
                        val hasEvidence = prefs.getString(JoinEvidenceStore.TOKEN, null) == generation
                        val edit = prefs.edit().remove("error").remove("publishing").remove(JoinEvidenceStore.TOKEN)
                            .putString("acknowledgedSettings", checkNotNull(publishedSettings))
                            .putLong("cycle", prefs.getLong("cycle", 0) + 1)
                            .putLong("lastSuccess", System.currentTimeMillis())
                        if (prefs.getLong("settingsRevision", 0) == settingsRevision) edit.remove("settingsDeadline")
                        save(edit)
                        // 次の設定が確認記録を準備している場合も、この世代のファイルだけを片付けます。
                        if (hasEvidence) joinStore(context).discard(generation)
                        manager.finishPublication()
                        reserved = null
                        schedule(context, manager.syncSchedule())
                    }
                }
            }
            WorkResult.success()
        } catch (error: Exception) {
            if (error is NetworkWaitException || cancellation.isCanceled) return WorkResult.retry()
            val kind = syncError(error)
            synchronized(lock) {
                if (generation != prefs.getString(GENERATION, null)) return WorkResult.success()
                save(prefs.edit().putString("error", kind.name))
            }
            if (kind == SyncError.NETWORK || kind == SyncError.LOCAL || kind == SyncError.CAPACITY) WorkResult.retry()
            else WorkResult.failure()
        } finally {
            running = null
        }
    }

    private fun save(edit: SharedPreferences.Editor) {
        if (!edit.commit()) throw IOException()
    }

    internal fun settingsDigest(settings: Map<String, String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for ((key, value) in settings.toSortedMap()) {
            digest.update(key.length.toString().toByteArray())
            digest.update(0)
            digest.update(key.toByteArray())
            digest.update(value.length.toString().toByteArray())
            digest.update(0)
            digest.update(value.toByteArray())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

class SyncWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    private val cancellation = CancellationSignal()

    override fun onStopped() = cancellation.cancel()

    override fun doWork(): Result = SyncScheduler.run(
        applicationContext, inputData.getString("generation"), id, runAttemptCount, cancellation, SyncScheduler.CHANGED in tags,
    )
}
