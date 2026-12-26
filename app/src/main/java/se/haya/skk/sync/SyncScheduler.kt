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
import se.haya.skk.dictionary.SyncDeadline
import se.haya.skk.dictionary.SyncSchedule
import se.haya.skk.settings.SyncSettings
import se.haya.skk.sync.drive.DriveAccess
import se.haya.skk.sync.drive.DriveAuthException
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

    @Synchronized fun checkCurrent(attempt: Attempt) {
        if (current !== attempt) throw DriveAuthException()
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
        val account = DriveAccess(context).v2.current()?.takeIf { it.generation == generation }?.account ?: return null
        ManualScope(generation, account, SyncSettings.generation(), prefs(context).getString("networkPolicy", null))
    }

    private val workerLock = Any()
    private val scheduleLock = Any()
    private var reserved: Pair<String, Long>? = null
    private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    @Volatile private var running: String? = null

    // 旧版の予約と参加記録は移行せず、新しい同意が成立するまで無効にします。
    private fun prefs(context: Context) = context.getSharedPreferences("sync_scheduler_v2", Context.MODE_PRIVATE)

    internal fun generation(context: Context): String? = prefs(context).getString(GENERATION, null)

    internal fun isEnabled(context: Context): Boolean = generation(context) != null

    internal fun hasPendingMerge(context: Context): Boolean {
        val prefs = prefs(context)
        return prefs.contains("confirmedRevision") && !prefs.getBoolean("takeShared", false)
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

    internal fun beginSetup(context: Context, binding: String) =
        lock.begin(binding) { isEnabled(context) }

    internal fun preview(context: Context, account: String): SyncPreview {
        val attempt = beginSetup(context, account) ?: throw DriveAuthException()
        val manager = DictionaryRuntime.get(context)
        return manager.withSync {
            DeltaOnboarding(context, manager, prefs(context), lock, attempt).preview()
        }
    }

    internal fun connect(context: Context, preview: SyncPreview, takeShared: Boolean) {
        val manager = DictionaryRuntime.get(context)
        manager.withSync {
            DeltaOnboarding(context, manager, prefs(context), lock, preview.attempt).verify(preview, takeShared)
            val enabled = commitSetup(context, manager, preview, takeShared)
            synchronized(lock) {
                if (generation(context) == enabled) {
                    periodic(context, enabled, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE)
                    manual(context)
                }
            }
        }
    }

    /** 一括操作のゲート内で通信を終え、入力キューには版の照合と同意の確定だけを積みます。 */
    internal fun commitSetup(
        context: Context, manager: DictionaryManager, preview: SyncPreview, takeShared: Boolean,
    ): String {
        val prefs = prefs(context)
        val binding = bindingFor(preview.account, preview.datasetId)
        val settingsGeneration = SyncSettings.generation()
        val local = preview.setup.local
        if (SyncSettings.read(context) != local.settings) throw SyncConflictException()
        var enabled: String? = null
        manager.commitSyncSetup { revision, _ ->
            lock.finish(preview.attempt, preview.account, { isEnabled(context) }) {
                if (revision != local.revision || settingsGeneration != SyncSettings.generation()) throw SyncConflictException()
                val same = prefs.getString("binding", null) == binding
                val resumeMerge = same && !takeShared && !preview.linked && hasPendingMerge(context)
                val edit = prefs.edit().putString("binding", binding).putString("actor", preview.actor)
                    .putString("dataset", preview.datasetId).putBoolean("creating", preview.setup.shared == null)
                    .putBoolean("takeShared", takeShared).putBoolean("publishing", true)
                    .putString("confirmedSettings", settingsDigest(local.settings))
                    .putString("confirmedRemote", preview.setup.remoteDigest).remove("error")
                    .remove("settingsDeadline").remove("acknowledgedSettings").remove("lastStart")
                // 停止の記録直後に終了しても、別の参加者を確定する前に辞書の停止を完了します。
                val previous = prefs.getString("binding", null)
                val actor = prefs.getString("actor", null)
                if (previous != null && actor != null) manager.deltaStore(previous, actor).disable()
                val key = bootstrapKey(preview.account)
                if (preview.setup.shared == null) edit.putString(key, "${preview.datasetId}:${preview.actor}")
                else edit.remove(key)
                if (!same) edit.remove("lastSuccess")
                if (preview.linked) edit.remove("confirmedRevision").remove("evidence")
                else if (!resumeMerge) edit.putLong("confirmedRevision", revision)
                    .putString("evidence", preview.setup.shared?.evidence)
                val consent = DriveAccess(context).v2
                val generation = consent.enable(preview.account, preview.datasetId).generation
                try {
                    save(edit.putString(GENERATION, generation))
                } catch (failure: Exception) {
                    prefs.edit().remove(GENERATION).commit()
                    consent.disable()
                    throw failure
                }
                enabled = generation
            }
        }
        return checkNotNull(enabled)
    }

    internal fun members(context: Context): SyncMembers {
        val generation = generation(context) ?: throw DriveAuthException()
        val manager = DictionaryRuntime.get(context)
        return manager.withSync {
            val session = DeltaSession(context, manager, prefs(context), lock, SyncNetwork(context), generation)
            if (session.participation() == Participation.PENDING) {
                return@withSync SyncMembers(session.actor, emptyList(), generation, Participation.PENDING)
            }
            val members = session.coordinator.members(session.dataset)
            session.checkCurrent()
            SyncMembers(session.actor, members, generation, session.participation())
        }
    }

    internal fun remove(context: Context, list: SyncMembers, actor: String) {
        if (list.participation != Participation.ACTIVE || actor == list.actor || list.members.none { it.actor == actor && !it.removed }) throw SyncConflictException()
        val manager = DictionaryRuntime.get(context)
        manager.withSync {
            val session = DeltaSession(context, manager, prefs(context), lock, SyncNetwork(context), list.generation)
            if (session.actor != list.actor) throw DriveAuthException()
            if (session.participation() != Participation.ACTIVE) throw SyncConflictException()
            session.coordinator.remove(session.dataset, actor)
        }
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
        attempt { DriveAccess(context).v2.disable() }
        val prefs = prefs(context)
        val actor = prefs.getString("actor", null)
        val binding = prefs.getString("binding", null)
        if (actor != null && binding != null) attempt {
            DictionaryRuntime.get(context).deltaStore(binding, actor).disable()
        }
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
            schedule(context, schedule.reservation())
        }
        // 設定の保存と通知の間に終了した場合も拾います。保存側が通知できるよう排他の外で読みます。
        val acknowledged = prefs.getString("acknowledgedSettings", null) ?: return
        val current = settingsDigest(SyncSettings.read(context))
        synchronized(scheduleLock) {
            if (generation == generation(context) && acknowledged == prefs.getString("acknowledgedSettings", null) &&
                acknowledged != current && !prefs.contains("settingsDeadline")) changed(context)
        }
    }

    internal fun schedule(context: Context, schedule: SyncDeadline): Unit = synchronized(scheduleLock) {
        val generation = generation(context) ?: return
        val deadline = deadline(prefs(context), schedule) ?: return
        reserve(context, generation, deadline)
    }

    private fun deadline(prefs: SharedPreferences, schedule: SyncDeadline): Long? {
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
        val generation = generation(context) ?: return
        val session = DeltaSession(context, DictionaryRuntime.get(context), prefs(context), lock,
            SyncNetwork(context), generation)
        session.coordinator.validate(session.dataset)
        session.checkCurrent()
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
            if (DriveAccess(context).v2.current()?.generation != generation) throw DriveAuthException()
            val manager = DictionaryRuntime.get(context)
            val settingsRevision = synchronized(scheduleLock) {
                if (changed) {
                    reserved = null
                    val due = deadline(prefs, manager.syncSchedule().reservation()) ?: return WorkResult.success()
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
            val session = DeltaSession(context, manager, prefs, lock, network, generation)
            val publishedSettings = manager.withSync { settingsDigest(session.sync()) }
            synchronized(lock) {
                if (generation == prefs.getString(GENERATION, null)) {
                    synchronized(scheduleLock) {
                        val edit = prefs.edit().remove("error").remove("publishing").remove("creating")
                            .remove("confirmedRevision").remove("evidence").remove("takeShared")
                            .remove("confirmedSettings").remove("confirmedRemote")
                            .putString("acknowledgedSettings", publishedSettings)
                            .putLong("cycle", prefs.getLong("cycle", 0) + 1)
                            .putLong("lastSuccess", System.currentTimeMillis())
                        session.recordSuccess(edit)
                        // ルートを確認した時点で、切り替え前の参加者も再開対象から外します。
                        prefs.all.keys.filter { it.startsWith(BOOTSTRAP) }.forEach { edit.remove(it) }
                        if (prefs.getLong("settingsRevision", 0) == settingsRevision) edit.remove("settingsDeadline")
                        save(edit)
                        manager.finishPublication()
                        reserved = null
                        schedule(context, manager.syncSchedule().reservation())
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
