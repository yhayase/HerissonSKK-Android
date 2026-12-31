package se.haya.skk.dictionary

import se.haya.skk.core.DictionaryCandidate
import android.content.Context
import android.database.sqlite.SQLiteFullException
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.IOException
import se.haya.skk.core.dictionary.CompleteDictionaryBackupCodec
import se.haya.skk.core.dictionary.CompleteDictionaryBackupError
import se.haya.skk.core.dictionary.CompleteDictionaryBackupException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import se.haya.skk.core.sync.SyncData
import se.haya.skk.core.sync.SyncLearningReset
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.dictionary.DictionaryUnavailableException
import se.haya.skk.core.dictionary.DictionaryUnavailableReason
import se.haya.skk.core.dictionary.SkkDictionaryDocument
import se.haya.skk.core.dictionary.SkkDictionarySource
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionarySection
import se.haya.skk.core.dictionary.CandidateSelection
import se.haya.skk.core.numeric.NumericSkkDictionary
import se.haya.skk.core.date.DateSkkDictionary
import java.time.Clock
import java.time.ZoneId
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionCandidate
import se.haya.skk.core.ScreenPredictionQuery
import se.haya.skk.core.ScreenPredictionRanker
import se.haya.skk.core.ScreenPredictionResult
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchResult

/** 公開済み辞書と再読込の状態です。 */
sealed interface DictionaryManagerStatus {
    data object Loading : DictionaryManagerStatus
    data class Ready(val freshness: DictionaryFreshness = DictionaryFreshness.CURRENT) : DictionaryManagerStatus
    data class Unavailable(val reason: DictionaryUnavailableReason) : DictionaryManagerStatus
}

enum class DictionaryFreshness { CURRENT, REFRESHING, STALE }

/** 保存操作の結果です。保存済みでも新世代をメモリーへ公開できない場合を区別します。 */
sealed interface DictionaryManagerWriteResult<out T> {
    data class Applied<T>(val value: T) : DictionaryManagerWriteResult<T>
    data class SavedButNotApplied<T>(val value: T) : DictionaryManagerWriteResult<T>
    data object Failed : DictionaryManagerWriteResult<Nothing>
}

/** 状態通知の解除用ハンドルです。 */
fun interface DictionaryManagerSubscription : Closeable {
    override fun close()
}

/**
 * SQLite を正本とし、公開世代のメタデータと直近の検索結果だけを保持します。
 * [lookup] のキャッシュミスは非同期読込要求です。呼出側はバックグラウンドで読み込み後に再実行します。
 */
class DictionaryManager(
    private val repository: SQLiteDictionaryRepository,
    private val serialExecutor: Executor,
    private val callbackExecutor: Executor,
    fallbackSystems: List<SkkDictionarySource> = emptyList(),
    private val loadSnapshot: (() -> DictionaryLookupSnapshot)? = null,
    private val loadMetadata: () -> DictionaryMetadata = repository::loadMetadata,
    internal val deferReads: Boolean = true,
    private val ownedExecutor: ExecutorService? = null,
    val personalDataPolicy: PersonalDataPolicy = PersonalDataPolicy(),
    private val dateClock: Clock = Clock.systemUTC(),
    private val dateZoneProvider: () -> ZoneId = { ZoneId.systemDefault() },
    private val includeBuiltinDates: Boolean = false,
) : Closeable, BasicSkkDictionary {
    private val operations = DictionaryOperationGate(serialExecutor)
    internal var beforeReplace: (() -> Boolean)? = null
    internal var onLocalChange: (SyncDeadline?) -> Unit = {}

    private fun notifyLocalChange(schedule: SyncDeadline? = null) {
        // 同期予約の失敗で確定済みの保存結果を変更しません。
        runCatching { onLocalChange(schedule) }
    }

    /** ワーカー専用です。通信中も入力由来の保存を受け付けます。 */
    internal fun <T> withSync(block: () -> T): T = operations.withSync {
        check(!closed)
        block()
    }

    internal fun deltaStore(
        binding: String, actor: String,
        guard: (Long?, () -> Boolean) -> Boolean = { _, block -> block() },
        validateSettings: (Map<String, String>, Map<String, String>) -> Unit = { _, _ -> },
    ): SQLiteDeltaStore = SQLiteDeltaStore(repository, binding, actor, guard, validateSettings) { commit ->
        val task = FutureTask {
            check(!closed)
            val reset = commit() ?: return@FutureTask
            invalidateQueuedLearning(reset)
            val loaded = runCatching { buildPublished() }
            if (loaded.isFailure) publishRefreshFailure()
            val next = loaded.getOrThrow()
            activationRevision = next.revision
            publish(next)
        }
        serialExecutor.execute(task)
        awaitSyncCommit(task)
    }

    internal fun syncSchedule() = repository.syncSchedule()

    internal fun finishPublication() = repository.finishPublication()

    internal fun recoverSyncSchedule(block: (SyncSchedule) -> Unit) {
        serialExecutor.execute { runCatching { block(syncSchedule()) } }
    }

    internal fun syncSnapshot(): LocalSyncSnapshot = repository.syncSnapshot()

    internal fun acknowledgeSyncSnapshot(revision: Long, accountBinding: String, baseline: ByteArray): Boolean =
        repository.acknowledgeSyncSnapshot(revision, accountBinding, baseline)

    /** 入力由来の削除が版の確認と同期の有効化の間に入らないよう、同じキューで確定します。 */
    internal fun commitSyncSetup(commit: (Long, String?) -> Unit) {
        val task = FutureTask {
            check(!closed)
            val (revision, binding) = repository.syncSetupState()
            commit(revision, binding)
        }
        serialExecutor.execute(task)
        awaitSyncCommit(task)
    }

    internal fun applySyncSnapshot(
        original: LocalSyncSnapshot, data: SyncData, accountBinding: String, baseline: ByteArray,
        learningReset: SyncLearningReset = SyncLearningReset(),
        guard: (() -> Boolean) -> Boolean = { it() },
    ): Boolean {
        // 差分はワーカーで計算し、先に受け付けた履歴保存の後で版の確認から公開までを実行します。
        return repository.applySyncSnapshot(original.revision, data, accountBinding, baseline, original.data) { commit ->
            val task = FutureTask {
                if (!guard(commit)) return@FutureTask false
                invalidateQueuedLearning(learningReset)
                val loaded = runCatching { buildPublished() }
                if (loaded.isFailure) publishRefreshFailure()
                publish(loaded.getOrThrow())
                true
            }
            serialExecutor.execute(task)
            awaitSyncCommit(task)
        }
    }

    // 割り込まれても処理終了まで同期の排他を保ちます。
    private fun <T> awaitSyncCommit(task: FutureTask<T>): T {
        var interrupted = false
        try {
            while (true) {
                try {
                    return task.get()
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private data class Published(
        val dictionary: BasicSkkDictionary?,
        val status: DictionaryManagerStatus,
        val immutableApprovals: Map<String, Long> = emptyMap(),
        val inputEpoch: Any = Any(),
        val inputWritesBlocked: Boolean = false,
        val sqlite: SQLiteSkkDictionary? = null,
        val revision: Long = 0L,
        val publication: Any = Any(),
        val conversionSources: List<ConversionSource> = emptyList(),
        val conversionScopePublication: Any = Any(),
    )

    private data class ConversionSource(val id: String, val generation: Long)

    private data class PendingPromotion(
        val key: String,
        val candidate: SkkDictionaryCandidate,
        val context: DictionaryInputWriteContext,
        val permit: PersonalDataPolicy.Permit,
        val explicitlyRegistered: Boolean,
    )
    private val pendingPromotions = linkedMapOf<Any, PendingPromotion>()
    private var promotionEpoch = Any()
    private var usageEpoch = Any()
    private var activationRevision = 0L

    // 保存待ちの入力が、受信前に見ていた語の世代を越えていないか直列キューで確認します。
    private fun resetAfter(revision: Long, reading: String, text: String, okuri: String? = null, date: Boolean = false): Boolean {
        if (revision >= activationRevision) return false
        val word = se.haya.skk.core.dictionary.BackupRecord.Candidate("personal", reading, 0, text, null, okuri, dateExpression = date)
        val origin = se.haya.skk.core.sync.rows.RowMerge.key(se.haya.skk.core.sync.checkpoint.CheckpointRow.Word(word))
        return repository.deltaTransaction {
            scalar("""SELECT EXISTS(SELECT 1 FROM delta_rows WHERE bucket='live' AND origin=?
                AND kind=$RESET AND reset_revision>?)""", origin, revision.toString()) != 0L
        }
    }

    // 入力欄は維持し、確定待ちの間に受け付けた学習だけを種類ごとに取り消します。
    @Synchronized
    private fun invalidateQueuedLearning(reset: SyncLearningReset) {
        if (reset.dictionary) {
            promotionEpoch = Any()
            pendingPromotions.values.removeAll { !it.explicitlyRegistered }
        }
        if (reset.usage) usageEpoch = Any()
        if (reset.history) predictionStatsPolicy.invalidatePermits()
    }

    private val observers = linkedMapOf<Long, (DictionaryManagerStatus) -> Unit>()
    private val fallbackSystems = fallbackSystems.toList() +
        if (includeBuiltinDates) listOf(DateSkkDictionary.builtinSource()) else emptyList()
    private val contextOwner = Any()
    private val backupHandles = mutableSetOf<Closeable>()
    private val settingsDrafts = linkedMapOf<String, DictionarySettingsDraft>()
    private val applyingSettingsDrafts = mutableSetOf<String>()
    private val settingsDraftCallbacks = mutableMapOf<String, MutableList<(DictionaryManagerWriteResult<Unit>) -> Unit>>()
    private val completedSettingsDrafts = linkedMapOf<String, DictionaryManagerWriteResult<Unit>>()
    private var nextObserverId = 0L
    @Volatile
    private var closed = false

    @Volatile
    private var published = Published(null, DictionaryManagerStatus.Loading)

    /** 現在の状態です。検索可能な古い世代がある再読込失敗は [DictionaryFreshness.STALE] で表します。 */
    val status: DictionaryManagerStatus get() = published.status

    /** 公開世代の検索結果へ保存待ちの順位を重ねます。 */
    override fun lookup(query: DictionaryQuery): List<DictionaryCandidate> = readForCaller {
        val candidates = currentDictionary().lookup(query).toMutableList()
        synchronized(this) {
            pendingPromotions.entries.removeAll { (_, pending) ->
                !acceptsInputWrite(pending.context) || !personalDataPolicy.accepts(pending.permit)
            }
            // 保存待ちの学習は既存候補の順位だけに反映し、保存由来や削除用の世代を作りません。
            // 数値変換では表示文字列でなく学習先のテンプレートを照合します。
            for (pending in pendingPromotions.values) {
                val (promoted, remaining) = candidates.partition { candidate ->
                    val target = candidate.learningTarget
                    val key = target?.query?.readingKey ?: query.readingKey
                    val text = target?.templateText ?: candidate.text
                    val condition = target?.query?.okuri ?: query.okuri ?: candidate.okuriCondition
                    key == pending.key && text == pending.candidate.text &&
                        condition == pending.candidate.okuriCondition &&
                        (target?.dateExpression ?: candidate.dateExpression) == pending.candidate.dateExpression
                }
                if (promoted.isNotEmpty()) {
                    candidates.clear()
                    candidates.addAll(promoted)
                    candidates.addAll(remaining)
                }
            }
        }
        candidates
    }

    override fun complete(query: se.haya.skk.core.CompletionQuery): List<String> =
        readForCaller { currentDictionary().complete(query) }

    override fun predict(query: PredictionQuery): PredictionSearchResult =
        readForCaller { currentDictionary().predict(query) }

    override fun confirmedEmptyPredictions(queries: List<PredictionQuery>): Set<PredictionQuery> =
        readForCaller { currentDictionary().confirmedEmptyPredictions(queries) }

    override fun predictionUsage(target: PredictionHistoryTarget): Long? =
        readForCaller { currentDictionary().predictionUsage(target) }

    override fun registrationQuery(original: DictionaryQuery): DictionaryQuery =
        currentDictionary().registrationQuery(original)

    override fun prepareRegistration(original: DictionaryQuery, templateText: String) =
        readForCaller { currentDictionary().prepareRegistration(original, templateText) }

    private fun currentDictionary(): BasicSkkDictionary {
        val current = published
        return current.dictionary ?: throw DictionaryUnavailableException(
            (current.status as? DictionaryManagerStatus.Unavailable)?.reason
                ?: DictionaryUnavailableReason.INITIALIZING,
        )
    }

    /** 起動時または明示的な再読込時にメタデータだけを読み込みます。 */
    @Synchronized
    fun loadAsync(callback: ((DictionaryManagerStatus) -> Unit)? = null) {
        check(!closed) { "辞書管理器は閉じています" }
        val current = published
        publish(
            if (current.dictionary == null) current.copy(status = DictionaryManagerStatus.Loading)
            else current.copy(status = DictionaryManagerStatus.Ready(DictionaryFreshness.REFRESHING)),
        )
        serialExecutor.execute {
            val loaded = runCatching { buildPublished() }
            if (loaded.isSuccess) {
                publish(loaded.getOrThrow())
            } else {
                publishRefreshFailure()
            }
            callback?.let { deliver(it, published.status) }
        }
    }

    /** 状態を通知し、返したハンドルを閉じると以後の通知を止めます。 */
    @Synchronized
    fun observe(observer: (DictionaryManagerStatus) -> Unit): DictionaryManagerSubscription {
        check(!closed) { "辞書管理器は閉じています" }
        val id = nextObserverId++
        observers[id] = observer
        deliverObserver(id, published.status)
        return DictionaryManagerSubscription { synchronized(this) { observers.remove(id) } }
    }

    fun importSystem(
        id: String,
        name: String,
        document: SkkDictionaryDocument,
        expectedGeneration: Long? = null,
        callback: (DictionaryManagerWriteResult<DictionarySourceInfo>) -> Unit,
    ) = writeThenReload(callback) { repository.importSystem(id, name, document, expectedGeneration) }

    fun removeSystem(
        id: String,
        expectedGeneration: Long,
        callback: (DictionaryManagerWriteResult<DictionarySourceInfo>) -> Unit,
    ) = writeThenReload(callback) { repository.removeSystem(id, expectedGeneration) }

    fun replacePersonal(
        document: SkkDictionaryDocument,
        expectedGeneration: Long? = null,
        callback: (DictionaryManagerWriteResult<DictionarySourceInfo>) -> Unit,
    ) = replacePersonal(document, expectedGeneration, { true }, callback)

    internal fun replacePersonal(
        document: SkkDictionaryDocument,
        expectedGeneration: Long? = null,
        consentCurrent: () -> Boolean,
        callback: (DictionaryManagerWriteResult<DictionarySourceInfo>) -> Unit,
    ) = writeThenReload(callback, personal = true, replace = true, consentCurrent = consentCurrent) {
        repository.replacePersonal(document, expectedGeneration)
    }

    fun mergePersonal(
        document: SkkDictionaryDocument,
        expectedGeneration: Long? = null,
        callback: (DictionaryManagerWriteResult<DictionarySourceInfo>) -> Unit,
    ) = writeThenReload(callback, personal = true) { repository.mergePersonal(document, expectedGeneration) }

    fun savePersonalCandidate(
        key: String,
        candidate: SkkDictionaryCandidate,
        originAllowsSaving: Boolean,
        callback: (PersonalWriteResult) -> Unit,
    ) = savePersonalCandidate(key, candidate, originAllowsSaving, captureInputWriteContext(), null, callback = callback)

    /** 読みが空の場合は直前の一語に続いた語だけを返します。 */
    override fun predictionHistory(
        prefix: String, previousWord: String?, exact: Boolean,
    ): List<PredictionHistoryEntry> = readForCaller {
        val current = published
        if (current.inputWritesBlocked) emptyList()
        else current.sqlite?.predictionHistory(prefix, previousWord, exact).orEmpty()
    }

    private val historyCache = PredictionHistoryCache()
    override val predictionPublication: Any get() = published.publication
    override val conversionScopePublication: Any get() = published.conversionScopePublication

    override fun rankWithPredictionHistory(
        ranker: ScreenPredictionRanker,
        query: ScreenPredictionQuery,
        skk: Map<String, List<PredictionCandidate>>,
    ): ScreenPredictionResult? = readForCaller {
        val current = published
        if (current.inputWritesBlocked || current.sqlite == null || !query.options.enabled) null
        else historyCache.rank(current.publication, ranker, query, skk, current.sqlite::allPredictionHistory)
    }

    override fun allPredictionHistory(): List<PredictionHistoryEntry> = readForCaller {
        val current = published
        if (current.inputWritesBlocked) emptyList()
        else current.sqlite?.allPredictionHistory().orEmpty()
    }

    override fun katakanaPredictionHistory(prefix: String, exact: Boolean): List<PredictionHistoryEntry> = readForCaller {
        val current = published
        if (current.inputWritesBlocked) emptyList()
        else current.sqlite?.katakanaPredictionHistory(prefix, exact).orEmpty()
    }

    // 個人辞書の書き込み許可を保ったまま、待機中の予測履歴だけを取り消せるようにします。
    internal val predictionStatsPolicy = PersonalDataPolicy()

    @Synchronized
    fun recordPredictionHistory(
        reading: String,
        surface: String,
        previousWord: String?,
        katakana: Boolean,
        originAllowsSaving: Boolean,
        inputContext: DictionaryInputWriteContext,
        suffix: String? = null,
        opening: Boolean = false,
        callback: (PersonalWriteResult) -> Unit,
    ) {
        check(!closed) { "辞書管理器は閉じています" }
        val permit = personalDataPolicy.request(originAllowsSaving)
        val statsPermit = predictionStatsPolicy.request(originAllowsSaving)
        if (permit == null || statsPermit == null || !acceptsInputWrite(inputContext)) {
            val reason = if (permit == null || statsPermit == null) PersonalWriteFailure.POLICY_REJECTED else PersonalWriteFailure.CONFLICT
            deliver(callback, PersonalWriteResult.Failed(reason))
            return
        }
        val acceptedRevision = published.revision
        val acceptedScope = conversionScopePublication
        serialExecutor.execute {
            val saved = runCatching {
                if (resetAfter(acceptedRevision, reading, surface)) throw PersonalDataPolicyRejectedException()
                repository.recordPredictionHistoryDelta(reading, surface, previousWord, katakana, suffix, opening) {
                    requireInputWrite(inputContext)
                    if (!katakana && acceptedScope !== conversionScopePublication) {
                        throw StaleDictionaryInputContextException()
                    }
                    personalDataPolicy.accepts(permit) && predictionStatsPolicy.accepts(statsPermit)
                }
            }
            saved.exceptionOrNull()?.let {
                deliver(callback, PersonalWriteResult.Failed(personalWriteFailure(it)))
                return@execute
            }
            val delta = saved.getOrThrow()
            notifyLocalChange(delta.syncDeadline)
            val loaded = runCatching { buildPublished() }
            if (loaded.isSuccess) publish(loaded.getOrThrow(), delta) else publishRefreshFailure()
            deliver(callback, if (loaded.isSuccess) PersonalWriteResult.Applied else PersonalWriteResult.SavedButNotApplied)
        }
    }

    fun clearPredictionHistory(callback: (DictionaryManagerWriteResult<Unit>) -> Unit) =
        clearPredictionHistory({ true }, callback)

    internal fun clearPredictionHistory(
        consentCurrent: () -> Boolean,
        callback: (DictionaryManagerWriteResult<Unit>) -> Unit,
    ) = writeThenReload(callback, personal = true, consentCurrent = consentCurrent) {
        repository.clearPredictionHistory()
        invalidateInputContexts()
    }

    fun saveConfirmedCandidate(
        key: String,
        candidate: SkkDictionaryCandidate,
        historyTarget: PredictionHistoryTarget,
        originAllowsSaving: Boolean,
        inputContext: DictionaryInputWriteContext,
        callback: (PersonalWriteResult) -> Unit,
    ) = savePersonalCandidate(key, candidate, originAllowsSaving, inputContext, historyTarget, callback = callback)

    /** 入力由来の登録・学習だけを対象に、受理時と実際の書込直前に方針を確認します。 */
    @Synchronized
    fun savePersonalCandidate(
        key: String,
        candidate: SkkDictionaryCandidate,
        originAllowsSaving: Boolean,
        inputContext: DictionaryInputWriteContext,
        historyTarget: PredictionHistoryTarget? = null,
        section: SkkDictionarySection? = null,
        explicitlyRegistered: Boolean = false,
        selection: CandidateSelection? = null,
        callback: (PersonalWriteResult) -> Unit,
    ) {
        check(!closed) { "辞書管理器は閉じています" }
        val permit = personalDataPolicy.request(originAllowsSaving)
        if (permit == null) {
            deliver(callback, PersonalWriteResult.Failed(PersonalWriteFailure.POLICY_REJECTED))
            return
        }
        if (!acceptsInputWrite(inputContext)) {
            deliver(callback, PersonalWriteResult.Failed(PersonalWriteFailure.CONFLICT))
            return
        }
        val promotionId = Any()
        val acceptedPromotion = promotionEpoch
        val acceptedUsage = usageEpoch
        val acceptedRevision = published.revision
        val acceptedScope = conversionScopePublication
        pendingPromotions[promotionId] = PendingPromotion(key, candidate, inputContext, permit, explicitlyRegistered)
        if (pendingPromotions.size > 128) pendingPromotions.remove(pendingPromotions.keys.first())
        serialExecutor.execute {
            val saved = runCatching {
                requireInputWrite(inputContext)
                val mayWrite = {
                    requireInputWrite(inputContext)
                    if (!explicitlyRegistered && selection?.origins?.none { it.personal } == true &&
                        acceptedScope !== conversionScopePublication) {
                        throw StaleDictionaryInputContextException()
                    }
                    personalDataPolicy.accepts(permit)
                }
                val usage = historyTarget?.takeIf {
                    acceptedUsage === usageEpoch && !resetAfter(acceptedRevision, it.readingKey, it.templateText, it.okuriCondition, it.dateExpression)
                }
                if (explicitlyRegistered || acceptedPromotion === promotionEpoch &&
                    !resetAfter(acceptedRevision, key, candidate.text, candidate.okuriCondition, candidate.dateExpression)) {
                    repository.promotePersonalCandidateWithSchedule(key, candidate, usage, section, explicitlyRegistered,
                        mayWrite, selection, published.immutableApprovals).second
                } else if (usage != null) {
                    repository.recordPredictionUsage(usage, mayWrite)
                } else {
                    throw PersonalDataPolicyRejectedException()
                }
            }
            val error = saved.exceptionOrNull()
            if (error != null) {
                val reason = when (error) {
                    is SQLiteFullException -> PersonalWriteFailure.CAPACITY
                    is StaleDictionaryGenerationException,
                    is CandidateOriginMismatchException,
                    is StaleDictionaryInputContextException -> PersonalWriteFailure.CONFLICT
                    is PersonalDataPolicyRejectedException -> PersonalWriteFailure.POLICY_REJECTED
                    else -> PersonalWriteFailure.GENERAL
                }
                synchronized(this) { pendingPromotions.remove(promotionId) }
                deliver(callback, PersonalWriteResult.Failed(reason))
                return@execute
            }
            notifyLocalChange(saved.getOrThrow())
            val loaded = runCatching { buildPublished() }
            synchronized(this) {
                pendingPromotions.remove(promotionId)
                if (loaded.isSuccess) publish(loaded.getOrThrow(), unchangedHistory = !explicitlyRegistered)
                else publishRefreshFailure()
            }
            deliver(callback, if (loaded.isSuccess) PersonalWriteResult.Applied else PersonalWriteResult.SavedButNotApplied)
        }
    }

    fun deleteCandidate(
        request: DeleteCandidateRequest,
        originAllowsSaving: Boolean,
        callback: (PersonalWriteResult) -> Unit,
    ) = deleteCandidate(request, originAllowsSaving, captureInputWriteContext(), callback)

    /** 入力中の候補削除を、登録と同じ個人データ方針と直列キューで実行します。 */
    @Synchronized
    fun deleteCandidate(
        request: DeleteCandidateRequest,
        originAllowsSaving: Boolean,
        inputContext: DictionaryInputWriteContext,
        callback: (PersonalWriteResult) -> Unit,
    ) {
        check(!closed) { "辞書管理器は閉じています" }
        val permit = personalDataPolicy.request(originAllowsSaving)
        if (permit == null) {
            deliver(callback, PersonalWriteResult.Failed(PersonalWriteFailure.POLICY_REJECTED))
            return
        }
        if (!acceptsInputWrite(inputContext)) {
            deliver(callback, PersonalWriteResult.Failed(PersonalWriteFailure.CONFLICT))
            return
        }
        val approvals = published.immutableApprovals
        val acceptedScope = conversionScopePublication
        serialExecutor.execute {
            val saved = runCatching {
                requireInputWrite(inputContext)
                repository.deleteCandidate(request, approvals) {
                    requireInputWrite(inputContext)
                    if (acceptedScope !== conversionScopePublication) throw StaleDictionaryInputContextException()
                    personalDataPolicy.accepts(permit)
                }
            }
            val error = saved.exceptionOrNull()
            if (error != null) {
                deliver(callback, PersonalWriteResult.Failed(personalWriteFailure(error)))
                return@execute
            }
            notifyLocalChange()
            val loaded = runCatching { buildPublished() }
            if (loaded.isSuccess) {
                publish(loaded.getOrThrow())
                deliver(callback, PersonalWriteResult.Applied)
            } else {
                publishRefreshFailure()
                deliver(callback, PersonalWriteResult.SavedButNotApplied)
            }
        }
    }

    fun deleteSelection(
        selection: CandidateSelection,
        originAllowsSaving: Boolean,
        callback: (PersonalWriteResult) -> Unit,
    ) = deleteSelection(selection, originAllowsSaving, captureInputWriteContext(), callback)

    /** コアが固定した候補由来を、管理器が保持する組み込み辞書承認表で削除要求へ変換します。 */
    @Synchronized
    fun deleteSelection(
        selection: CandidateSelection,
        originAllowsSaving: Boolean,
        inputContext: DictionaryInputWriteContext,
        callback: (PersonalWriteResult) -> Unit,
    ) = deleteCandidate(
        DeleteCandidateRequest(
            selection.personalGeneration,
            selection.origins.map { origin ->
                StoredCandidateOriginRef(
                    sourceId = origin.dictionaryId,
                    sourceGeneration = origin.generation,
                    kind = when {
                        origin.personal -> CandidateOriginKind.PERSONAL
                        origin.dictionaryId in published.immutableApprovals -> CandidateOriginKind.IMMUTABLE_SYSTEM
                        else -> CandidateOriginKind.STORED_SYSTEM
                    },
                    entryKey = origin.entryKey,
                    templateText = origin.text,
                    okuriCondition = origin.okuriCondition,
                    dateExpression = origin.dateExpression,
                )
            },
        ),
        originAllowsSaving,
        inputContext,
        callback,
    )

    /** 抑止行と、その行を取得した個人辞書世代をバックグラウンドで返します。 */
    @Synchronized
    fun listSuppressions(callback: (DictionaryManagerWriteResult<CandidateSuppressionSnapshot>) -> Unit) {
        check(!closed) { "辞書管理器は閉じています" }
        serialExecutor.execute {
            val result = runCatching { repository.listCandidateSuppressions() }
            deliver(callback, result.fold(
                onSuccess = { DictionaryManagerWriteResult.Applied(it) },
                onFailure = { DictionaryManagerWriteResult.Failed },
            ))
        }
    }

    /** 設定画面から一件の抑止だけを復元します。入力由来の保存方針は適用しません。 */
    fun restoreCandidateSuppression(
        key: CandidateSuppressionKey,
        expectedGeneration: Long,
        callback: (DictionaryManagerWriteResult<DictionarySourceInfo>) -> Unit,
    ) = writeThenReload(callback) { repository.restoreCandidateSuppression(key, expectedGeneration) }

    fun setSourceEnabled(id: String, enabled: Boolean, callback: (DictionaryManagerWriteResult<Unit>) -> Unit) =
        writeThenReload(callback) { repository.setSourceEnabled(id, enabled) }

    fun setSystemOrder(ids: List<String>, callback: (DictionaryManagerWriteResult<Unit>) -> Unit) {
        val requested = ids.toList()
        writeThenReload(callback) { repository.setSystemOrder(requested) }
    }

    /** 編集中の文書を画面再生成中だけ保持します。DB と公開済み辞書は変更しません。 */
    @Synchronized
    fun createSettingsDraft(sources: List<DictionarySourceInfo>): DictionarySettingsDraft {
        check(!closed)
        return DictionarySettingsDraft(sources).also { settingsDrafts[it.id] = it }
    }

    @Synchronized
    fun settingsDraft(id: String): DictionarySettingsDraft? = settingsDrafts[id]

    @Synchronized
    fun isSettingsDraftApplying(id: String): Boolean = id in applyingSettingsDrafts

    @Synchronized
    fun consumeSettingsDraftCompletion(id: String): DictionaryManagerWriteResult<Unit>? = completedSettingsDrafts.remove(id)

    @Synchronized
    fun discardSettingsDraft(id: String) {
        settingsDrafts.remove(id)
    }

    /** 一回の保存と一回のメタデータ公開を直列化します。公開失敗でも保存済み編集は再実行しません。 */
    fun applySettingsDraft(id: String, callback: (DictionaryManagerWriteResult<Unit>) -> Unit) =
        applySettingsDraft(id, { true }, callback)

    @Synchronized
    internal fun applySettingsDraft(
        id: String,
        consentCurrent: () -> Boolean,
        callback: (DictionaryManagerWriteResult<Unit>) -> Unit,
    ) {
        check(!closed)
        completedSettingsDrafts[id]?.let { result ->
            deliver(callback, result)
            return
        }
        val draft = settingsDrafts[id] ?: run {
            deliver(callback, DictionaryManagerWriteResult.Failed)
            return
        }
        settingsDraftCallbacks.getOrPut(id) { mutableListOf() } += callback
        if (!applyingSettingsDrafts.add(id)) return
        val edits = draft.snapshot()
        if (edits.isEmpty()) {
            finishSettingsDraftCallbacks(id, DictionaryManagerWriteResult.Applied(Unit))
            return
        }
        val replace = edits.any { it is DictionarySettingsEdit.ReplacePersonal }
        operations.execute(if (replace) replacementCheck(consentCurrent) else null) { preflight ->
            draft.networkWait = preflight.networkWait
            if (!preflight.allowed || (replace && !runCatching(consentCurrent).getOrDefault(false)) ||
                runCatching { repository.applySettingsEdits(edits, draft.baselineSystems) }.isFailure) {
                finishSettingsDraftCallbacks(id, DictionaryManagerWriteResult.Failed)
                return@execute
            }
            if (replace || edits.any { it is DictionarySettingsEdit.MergePersonal }) notifyLocalChange()
            val loaded = runCatching { buildPublished() }
            if (loaded.isSuccess) {
                publish(loaded.getOrThrow())
                finishSettingsDraftCallbacks(id, DictionaryManagerWriteResult.Applied(Unit))
            } else {
                publishRefreshFailure()
                finishSettingsDraftCallbacks(id, DictionaryManagerWriteResult.SavedButNotApplied(Unit))
            }
        }
    }

    /** 再生成した画面の通知先だけを追加し、失敗済みの保存を再実行しません。 */
    @Synchronized
    internal fun reattachSettingsDraft(id: String, callback: (DictionaryManagerWriteResult<Unit>) -> Unit) {
        val pending = settingsDraftCallbacks[id]
        if (pending != null) pending += callback
        else deliver(callback, completedSettingsDrafts.remove(id) ?: DictionaryManagerWriteResult.Failed)
    }

    private fun finishSettingsDraftCallbacks(id: String, result: DictionaryManagerWriteResult<Unit>) {
        val callbacks = synchronized(this) {
            applyingSettingsDrafts.remove(id)
            if (result != DictionaryManagerWriteResult.Failed) {
                // 再構築中の画面再生成には下書きを返し、完了記録と同時に破棄します。
                settingsDrafts.remove(id)
                completedSettingsDrafts[id] = result
                while (completedSettingsDrafts.size > 8) completedSettingsDrafts.remove(completedSettingsDrafts.keys.first())
            }
            settingsDraftCallbacks.remove(id).orEmpty()
        }
        callbacks.forEach { deliver(it, result) }
    }

    /** 設定画面向けにソースのメタデータを直列 I/O で取得します。 */
    @Synchronized
    fun listSources(callback: (DictionaryManagerWriteResult<List<DictionarySourceInfo>>) -> Unit) {
        check(!closed) { "辞書管理器は閉じています" }
        serialExecutor.execute {
            val result = runCatching { repository.listSources().toList() }
            deliver(callback, result.fold(
                onSuccess = { DictionaryManagerWriteResult.Applied(it) },
                onFailure = { DictionaryManagerWriteResult.Failed },
            ))
        }
    }

    /** 書き出しも直列 I/O で実行し、公開済み検索世代を変更しません。 */
    @Synchronized
    fun exportPersonal(callback: (DictionaryManagerWriteResult<ByteArray>) -> Unit) {
        check(!closed) { "辞書管理器は閉じています" }
        serialExecutor.execute {
            val result = runCatching { repository.exportPersonal() }
            deliver(callback, result.fold(
                onSuccess = { DictionaryManagerWriteResult.Applied(it) },
                onFailure = { DictionaryManagerWriteResult.Failed },
            ))
        }
    }

    /** 書き出し本文と、互換 SKK テキストへ含めない抑止件数を直列 I/O で取得します。 */
    @Synchronized
    fun exportPersonalWithMetadata(callback: (DictionaryManagerWriteResult<PersonalDictionaryExport>) -> Unit) {
        check(!closed) { "辞書管理器は閉じています" }
        serialExecutor.execute {
            val result = runCatching { repository.exportPersonalWithMetadata() }
            deliver(callback, result.fold(
                onSuccess = { DictionaryManagerWriteResult.Applied(it) },
                onFailure = { DictionaryManagerWriteResult.Failed },
            ))
        }
    }

    /** 外部 URI へ渡す前に、専用領域で全体の作成と再検証を完了します。 */
    @Synchronized
    fun exportCompleteBackup(
        context: Context,
        producerVersion: String,
        callback: (CompleteBackupResult<CompleteBackupExport>) -> Unit,
    ) {
        check(!closed) { "辞書管理器は閉じています" }
        val appContext = context.applicationContext
        serialExecutor.execute {
            if (closed) return@execute
            var file: File? = null
            val result = runCatching {
                val directory = File(appContext.cacheDir, "dictionary-export")
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException()
                val staged = File.createTempFile("complete-", ".skkbackup", directory)
                file = staged
                val summary = staged.outputStream().use {
                    repository.writeCompleteBackup(it, fallbackSystems, producerVersion)
                }
                val checked = staged.inputStream().use { CompleteDictionaryBackupCodec().validate(it) { } }
                check(summary == checked) { "バックアップの再検証に失敗しました" }
                CompleteBackupExport(staged, summary, ::forgetBackupHandle).also(::trackBackupHandle)
            }
            if (result.isFailure) file?.delete()
            result.fold(
                onSuccess = { deliverBackupHandle(callback, it) },
                onFailure = { deliver(callback, CompleteBackupResult.Failed(backupFailure(it))) },
            )
        }
    }

    /** 外部入力はここで開閉し、確認後に同じ URI を読み直しません。 */
    @Synchronized
    fun prepareCompleteRestore(
        context: Context,
        openInput: () -> InputStream,
        callback: (CompleteBackupResult<PreparedDictionaryRestore>) -> Unit,
    ) {
        check(!closed) { "辞書管理器は閉じています" }
        val appContext = context.applicationContext
        serialExecutor.execute {
            if (closed) return@execute
            var validated: ValidatedDictionaryBackup? = null
            val result = runCatching {
                validated = ValidatedDictionaryBackup.prepare(appContext, openInput())
                PreparedDictionaryRestore(contextOwner, checkNotNull(validated),
                    repository.dictionaryRevision(), ::forgetBackupHandle).also(::trackBackupHandle)
            }
            if (result.isFailure) validated?.close()
            result.fold(
                onSuccess = { deliverBackupHandle(callback, it) },
                onFailure = { deliver(callback, CompleteBackupResult.Failed(backupFailure(it))) },
            )
        }
    }

    /** 確認済み候補を一度だけ消費します。保存済みの再試行は loadAsync で行います。 */
    fun restoreComplete(
        prepared: PreparedDictionaryRestore,
        callback: (CompleteBackupResult<RestoreSummary>) -> Unit,
    ) = restoreComplete(prepared, { true }, callback)

    @Synchronized
    internal fun restoreComplete(
        prepared: PreparedDictionaryRestore,
        consentCurrent: () -> Boolean,
        callback: (CompleteBackupResult<RestoreSummary>) -> Unit,
    ) {
        check(!closed) { "辞書管理器は閉じています" }
        val validated = prepared.claim(contextOwner)
        if (validated == null) {
            deliver(callback, CompleteBackupResult.Failed(CompleteBackupFailure.CONFLICT))
            return
        }
        try {
            operations.execute(replacementCheck(consentCurrent)) { preflight ->
                try {
                    if (closed) return@execute
                    if (!runCatching(consentCurrent).getOrDefault(false)) {
                        deliver(callback, CompleteBackupResult.Failed(CompleteBackupFailure.CONFLICT))
                        return@execute
                    }
                    if (!preflight.allowed) {
                        deliver(callback, CompleteBackupResult.Failed(CompleteBackupFailure.IO, preflight.networkWait))
                        return@execute
                    }
                    val saved = runCatching { repository.restoreComplete(validated, prepared.expectedRevision) }
                    if (saved.isFailure) {
                        deliver(callback, CompleteBackupResult.Failed(backupFailure(saved.exceptionOrNull()!!)))
                        return@execute
                    }
                    // コミット直後に旧入力を失効させます。再公開できなくても元へ戻しません。
                    invalidateInputContexts()
                    notifyLocalChange()
                    val summary = saved.getOrThrow()
                    val loaded = runCatching { buildPublished() }
                    if (loaded.isSuccess) {
                        publish(loaded.getOrThrow())
                        deliver(callback, CompleteBackupResult.Applied(summary))
                    } else {
                        publishRefreshFailure()
                        deliver(callback, CompleteBackupResult.SavedButNotApplied(summary))
                    }
                } finally {
                    prepared.finish()
                }
            }
        } catch (error: RuntimeException) {
            prepared.finish()
            throw error
        }
    }

    @Synchronized
    private fun invalidateInputContexts() {
        if (!closed) {
            pendingPromotions.clear()
            replacePublication(published.copy(inputEpoch = Any(), inputWritesBlocked = true))
        }
    }

    @Synchronized private fun trackBackupHandle(handle: Closeable) {
        if (closed) handle.close() else backupHandles.add(handle)
    }

    @Synchronized private fun forgetBackupHandle(handle: Closeable) {
        backupHandles.remove(handle)
    }

    private fun <T : Closeable> deliverBackupHandle(callback: (CompleteBackupResult<T>) -> Unit, handle: T) {
        try {
            callbackExecutor.execute {
                if (closed) handle.close() else callback(CompleteBackupResult.Applied(handle))
            }
        } catch (error: RuntimeException) {
            handle.close()
            throw error
        }
    }

    private fun backupFailure(error: Throwable): CompleteBackupFailure = when (error) {
        is CompleteDictionaryBackupException -> when (error.error) {
            CompleteDictionaryBackupError.UNSUPPORTED_VERSION -> CompleteBackupFailure.UNSUPPORTED_VERSION
            CompleteDictionaryBackupError.LIMIT_EXCEEDED -> CompleteBackupFailure.LIMIT_EXCEEDED
            else -> CompleteBackupFailure.INVALID_FORMAT
        }
        is SQLiteFullException -> CompleteBackupFailure.CAPACITY
        is StaleDictionaryRevisionException, is ArithmeticException -> CompleteBackupFailure.CONFLICT
        else -> CompleteBackupFailure.IO
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        pendingPromotions.clear()
        observers.clear()
        settingsDrafts.clear()
        applyingSettingsDrafts.clear()
        settingsDraftCallbacks.clear()
        completedSettingsDrafts.clear()
        replacePublication(Published(null, DictionaryManagerStatus.Unavailable(DictionaryUnavailableReason.FAILED)))
        operations.execute {
            val handles = synchronized(this) { backupHandles.toList() }
            handles.forEach { runCatching { it.close() } }
            repository.close()
            ownedExecutor?.shutdown()
        }
    }

    // 待機中に同期設定が変わったら通信を省き、通信後にも保存直前に再確認します。
    private fun replacementCheck(consentCurrent: () -> Boolean): (() -> Boolean)? =
        beforeReplace?.let { checkOnline -> { consentCurrent() && checkOnline() } }

    @Synchronized
    private fun <T> writeThenReload(
        callback: (DictionaryManagerWriteResult<T>) -> Unit,
        personal: Boolean = false,
        replace: Boolean = false,
        consentCurrent: () -> Boolean = { true },
        write: () -> T,
    ) {
        check(!closed) { "辞書管理器は閉じています" }
        operations.execute(if (replace) replacementCheck(consentCurrent) else null) { preflight ->
            if (!preflight.allowed || !runCatching(consentCurrent).getOrDefault(false)) {
                deliver(callback, DictionaryManagerWriteResult.Failed)
                return@execute
            }
            val saved = runCatching(write)
            if (saved.isFailure) {
                deliver(callback, DictionaryManagerWriteResult.Failed)
                return@execute
            }
            if (personal) notifyLocalChange()
            val value = saved.getOrThrow()
            val loaded = runCatching { buildPublished() }
            if (loaded.isSuccess) {
                publish(loaded.getOrThrow())
                deliver(callback, DictionaryManagerWriteResult.Applied(value))
            } else {
                publishRefreshFailure()
                deliver(callback, DictionaryManagerWriteResult.SavedButNotApplied(value))
            }
        }
    }

    internal val cacheStats: DictionaryCacheStats get() = published.sqlite?.stats ?: DictionaryCacheStats(0, 0, 0)

    /** テストとバックグラウンド計測で同期境界を駆動します。主スレッドからは呼びません。 */
    internal fun <T> readBlocking(block: () -> T): T {
        val scope = se.haya.skk.core.dictionary.DictionaryReadScope()
        try {
            repeat(256) {
                try { return scope.run(block) } catch (pending: se.haya.skk.core.dictionary.DeferredDictionaryReadException) {
                    pending.load()
                }
            }
            throw DictionaryUnavailableException(DictionaryUnavailableReason.FAILED)
        } finally {
            scope.close()
        }
    }

    private fun <T> readForCaller(block: () -> T): T = if (deferReads) block() else readBlocking(block)

    private fun buildPublished(): Published {
        // 全件スナップショットは旧世代の故障注入試験だけに残します。
        loadSnapshot?.let { return buildFixturePublished(it()) }
        val metadata = loadMetadata()
        val ids = metadata.sources.map { it.id }.toSet()
        val fallbacks = if (metadata.allowFallback) fallbackSystems.filterNot { it.id in ids } else emptyList()
        val approvals = fallbacks.filter { it.enabled && !it.predictionOnly }.associate { it.id to it.generation }
        val sqlite = SQLiteSkkDictionary(repository, metadata, fallbacks)
        val numeric = NumericSkkDictionary(sqlite, predictionsIncludeUsage = true)
        val conversionSources = buildList {
            for (source in metadata.sources) {
                if (source.kind == DictionarySourceKind.SYSTEM && source.enabled && !source.predictionOnly) {
                    add(ConversionSource(source.id, source.generation))
                }
            }
            approvals.forEach { (id, generation) -> add(ConversionSource(id, generation)) }
        }
        return Published(DateSkkDictionary(numeric, dateClock, dateZoneProvider), DictionaryManagerStatus.Ready(),
            approvals, published.inputEpoch, sqlite = sqlite, revision = metadata.revision,
            conversionSources = conversionSources)
    }

    private fun buildFixturePublished(snapshot: DictionaryLookupSnapshot): Published {
        val fallbacks = if (snapshot.allowFallback) {
            fallbackSystems.filterNot { it.id in snapshot.storedSourceIds }
        } else emptyList()
        val approvals = fallbacks.filter { it.enabled && !it.predictionOnly }.associate { it.id to it.generation }
        return Published(
            DateSkkDictionary(NumericSkkDictionary(snapshot.asComposite(fallbacks)), dateClock, dateZoneProvider),
            DictionaryManagerStatus.Ready(),
            approvals,
            published.inputEpoch,
            revision = snapshot.dictionaryRevision,
            conversionSources = buildList {
                for (source in snapshot.systems) {
                    if (source.enabled && !source.predictionOnly) add(ConversionSource(source.id, source.generation))
                }
                approvals.forEach { (id, generation) -> add(ConversionSource(id, generation)) }
            },
        )
    }

    /** 入力欄を作る時点の許可を固定します。古い確認から取得し直しません。 */
    fun captureInputWriteContext(): DictionaryInputWriteContext =
        DictionaryInputWriteContext(contextOwner, published.inputEpoch)

    fun isInputWriteContextCurrent(context: DictionaryInputWriteContext): Boolean =
        context.owner === contextOwner && context.epoch === published.inputEpoch

    private fun acceptsInputWrite(context: DictionaryInputWriteContext): Boolean {
        val current = published
        return !closed && context.owner === contextOwner && context.epoch === current.inputEpoch &&
            !current.inputWritesBlocked &&
            (current.status as? DictionaryManagerStatus.Ready)?.freshness != DictionaryFreshness.STALE
    }

    private fun requireInputWrite(context: DictionaryInputWriteContext) {
        if (!acceptsInputWrite(context)) throw StaleDictionaryInputContextException()
    }

    private fun personalWriteFailure(error: Throwable): PersonalWriteFailure = when (error) {
        is SQLiteFullException -> PersonalWriteFailure.CAPACITY
        is StaleDictionaryGenerationException,
        is CandidateOriginMismatchException,
        is StaleDictionaryInputContextException -> PersonalWriteFailure.CONFLICT
        is PersonalDataPolicyRejectedException -> PersonalWriteFailure.POLICY_REJECTED
        else -> PersonalWriteFailure.GENERAL
    }

    private fun publishRefreshFailure() {
        val current = published
        publish(
            if (current.dictionary == null) {
                current.copy(status = DictionaryManagerStatus.Unavailable(DictionaryUnavailableReason.FAILED),
                    inputWritesBlocked = true)
            } else {
                current.copy(status = DictionaryManagerStatus.Ready(DictionaryFreshness.STALE),
                    inputWritesBlocked = true)
            },
        )
    }

    @Synchronized
    private fun publish(next: Published, delta: HistoryDelta? = null, unchangedHistory: Boolean = false) {
        if (closed) return
        if (next.inputEpoch !== published.inputEpoch || next.inputWritesBlocked) pendingPromotions.clear()
        replacePublication(next, delta, unchangedHistory)
        observers.keys.toList().forEach { deliverObserver(it, next.status) }
    }

    private fun replacePublication(next: Published, delta: HistoryDelta? = null, unchangedHistory: Boolean = false) {
        val token = Any()
        historyCache.publish(token, published.revision, next.revision, delta, unchangedHistory)
        val conversionScope = if (published.conversionSources == next.conversionSources) {
            published.conversionScopePublication
        } else Any()
        published = next.copy(publication = token, conversionScopePublication = conversionScope)
    }

    private fun <T> deliver(callback: (T) -> Unit, value: T) {
        callbackExecutor.execute {
            if (!closed) callback(value)
        }
    }

    private fun deliverObserver(id: Long, value: DictionaryManagerStatus) {
        callbackExecutor.execute {
            val observer = synchronized(this) { if (closed) null else observers[id] }
            observer?.invoke(value)
        }
    }

    companion object {
        /** Android の主スレッドへ通知し、SQLite 用の単一スレッドを所有する既定構成です。 */
        fun create(
            context: Context,
            fallbackSystems: List<SkkDictionarySource> = emptyList(),
            callbackExecutor: Executor = HandlerExecutor(Handler(Looper.getMainLooper())),
        ): DictionaryManager {
            val serial = Executors.newSingleThreadExecutor()
            return DictionaryManager(
                SQLiteDictionaryRepository(context.applicationContext,
                    failpoint = DictionaryWriteFailpoint { }, databaseConfigurator = DictionaryDatabaseConfigurator { },
                    syncEnabled = { se.haya.skk.sync.SyncScheduler.isEnabled(context.applicationContext) },
                    pendingMerge = { se.haya.skk.sync.SyncScheduler.hasPendingMerge(context.applicationContext) }),
                serial,
                callbackExecutor,
                fallbackSystems,
                ownedExecutor = serial,
                includeBuiltinDates = true,
            )
        }
    }
}

private class HandlerExecutor(private val handler: Handler) : Executor {
    override fun execute(command: Runnable) {
        check(handler.post(command)) { "主スレッドへ通知できません" }
    }
}
