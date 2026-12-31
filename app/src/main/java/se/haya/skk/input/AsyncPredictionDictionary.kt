package se.haya.skk.input

import java.io.Closeable
import java.io.IOException
import java.util.LinkedHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.PredictionCandidate
import se.haya.skk.core.PredictionCancellation
import se.haya.skk.core.PredictionCancelledException
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchFailure
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.ScreenPredictionQuery
import se.haya.skk.core.ScreenPredictionRanker
import se.haya.skk.core.ScreenPredictionResult
import se.haya.skk.core.ScreenPredictionZeroKind
import se.haya.skk.core.rankPredictionCandidates
import se.haya.skk.core.predictionCandidateRetainedChars
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.core.dictionary.DictionaryReadScope

/** 非同期予測要求が属する入力欄、入力状態、辞書公開版です。 */
internal data class AsyncPredictionRevision(
    val session: Long,
    val input: Long,
    val dictionary: Long,
)

internal data class AsyncPredictionCacheStats(
    val entries: Int,
    val retainedChars: Long,
)

/**
 * 通常の辞書操作を変更せず、前方一致予測だけを単一のバックグラウンド処理へ移します。
 *
 * 読込中は確定空と区別できる PENDING を返します。完了通知は現在も同じ入力版と問い合わせを
 * 要求している場合だけ配送し、呼出側が文字入力を再実行せず表示状態だけを更新します。
 */
internal class AsyncPredictionDictionary(
    private val delegate: BasicSkkDictionary,
    private val backgroundExecutor: Executor,
    private val callbackExecutor: Executor,
    private val currentRevision: () -> AsyncPredictionRevision,
    private val predictionHistoryAllowed: Boolean = true,
    private val screenRanker: Lazy<ScreenPredictionRanker> = sharedScreenRanker,
    private val onReady: (AsyncPredictionRevision, PredictionQuery) -> Unit,
) : BasicSkkDictionary by delegate, Closeable {
    override fun predictionHistory(prefix: String, previousWord: String?, exact: Boolean) =
        if (predictionHistoryAllowed) delegate.predictionHistory(prefix, previousWord, exact) else emptyList()

    override fun allPredictionHistory() =
        if (predictionHistoryAllowed) delegate.allPredictionHistory() else emptyList()

    override fun katakanaPredictionHistory(prefix: String, exact: Boolean) =
        if (predictionHistoryAllowed) delegate.katakanaPredictionHistory(prefix, exact) else emptyList()

    override fun predictionUsage(target: PredictionHistoryTarget) =
        if (predictionHistoryAllowed) delegate.predictionUsage(target) else null

    override fun rankWithPredictionHistory(
        ranker: ScreenPredictionRanker,
        query: ScreenPredictionQuery,
        skk: Map<String, List<PredictionCandidate>>,
    ): ScreenPredictionResult? =
        if (predictionHistoryAllowed && query.options.enabled) delegate.rankWithPredictionHistory(ranker, query, skk)
        else null

    private class Publication(val token: Any?) {
        override fun equals(other: Any?) = other is Publication && token === other.token
        override fun hashCode() = System.identityHashCode(token)
    }

    private data class CacheKey(val dictionaryRevision: Long, val publication: Publication, val query: PredictionQuery)
    private data class Demand(val revision: AsyncPredictionRevision, val publication: Publication, val query: PredictionQuery) {
        val key = CacheKey(revision.dictionary, publication, query)
    }
    private data class Cached(val result: PredictionSearchResult, val chars: Long)

    private val cache = LinkedHashMap<CacheKey, Cached>(16, 0.75f, true)
    private var retainedChars = 0L
    private var latestDemand: Demand? = null
    private data class Work(val demand: Demand, val cancellation: PredictionCancellation)
    private var running: Work? = null
    private var workerRunning = false
    private var active = true

    internal val cacheStats: AsyncPredictionCacheStats
        @Synchronized get() = AsyncPredictionCacheStats(cache.size, retainedChars)

    override fun predict(query: PredictionQuery): PredictionSearchResult {
        val requested = if (query.screen == null) query else query.copy(limit = PredictionQuery.MAX_RESULTS)
        val demand = Demand(currentRevision(), Publication(predictionPublication), requested)
        var startWorker = false
        val obsolete = synchronized(this) {
            if (!active) return unavailable()
            latestDemand = demand
            running?.takeIf { it.demand != demand }?.cancellation
        }
        obsolete?.cancel()
        synchronized(this) {
            if (!active) return unavailable()
            if (!isCurrent(demand)) return pending()
            cache[demand.key]?.let { return firstResults(it.result, query.limit) }
            if (!workerRunning) {
                workerRunning = true
                startWorker = true
            }
        }
        if (startWorker) {
            try {
                backgroundExecutor.execute(::drain)
            } catch (_: RejectedExecutionException) {
                synchronized(this) {
                    workerRunning = false
                    if (active && latestDemand == demand && isCurrent(demand)) put(demand.key, unavailable())
                }
                return unavailable()
            }
        }
        // 同期実行する試験用Executorでは、executeから戻る前に読込が完了する場合があります。
        return synchronized(this) {
            if (!active) unavailable()
            else if (!isCurrent(demand)) pending()
            else cache[demand.key]?.let { firstResults(it.result, query.limit) } ?: pending()
        }
    }

    private fun isCurrent(demand: Demand) =
        currentRevision() == demand.revision && predictionPublication === demand.publication.token

    private fun firstResults(result: PredictionSearchResult, limit: Int) =
        if (result is PredictionSearchResult.Ready && result.items.size > limit) {
            result.copy(items = result.items.subList(0, limit), hasMore = true)
        } else result

    /** 入力の進行だけで予測が不要になった場合も、進行中の I/O を中止します。 */
    fun invalidateRevision() {
        val obsolete = synchronized(this) {
            latestDemand = null
            running?.cancellation
        }
        obsolete?.cancel()
    }

    private fun drain() {
        while (true) {
            val work = synchronized(this) {
                val latest = latestDemand
                if (!active || latest == null || !isCurrent(latest) ||
                    cache.containsKey(latest.key)) {
                    workerRunning = false
                    return
                }
                Work(latest, PredictionCancellation()).also { running = it }
            }
            val result = try {
                work.cancellation.run { load(work) }
            } catch (_: PredictionCancelledException) {
                null
            }
            var notify: Demand? = null
            val continueRunning = synchronized(this) {
                running = null
                val latest = latestDemand
                if (active && result != null && latest == work.demand && isCurrent(latest)) {
                    put(latest.key, result)
                    notify = latest
                }
                val needsAnother = active && latest != null && isCurrent(latest) &&
                    !cache.containsKey(latest.key) && (result == null || latest != work.demand)
                workerRunning = needsAnother
                needsAnother
            }
            notify?.let(::postReady)
            if (!continueRunning) return
        }
    }

    private inner class RequestReads(private val work: Work) {
        private var retries = 0

        fun checkCurrent() {
            if (!isCurrent(work.demand)) work.cancellation.cancel()
            PredictionCancellation.check()
        }

        // 一つの辞書操作だけを再試行し、解決済みの別の読みを再検索しません。
        fun <T> read(block: () -> T): T {
            while (true) {
                checkCurrent()
                try {
                    return block().also { checkCurrent() }
                } catch (pending: DeferredDictionaryReadException) {
                    if (++retries >= MAX_DEFERRED_RETRIES) throw IllegalStateException("辞書読込の再試行上限")
                    checkCurrent()
                    pending.load()
                    checkCurrent()
                }
            }
        }
    }

    private fun load(work: Work): PredictionSearchResult {
        val query = work.demand.query
        val scope = DictionaryReadScope()
        val reads = RequestReads(work)
        return try {
            val result = scope.run {
                if (query.screen == null) loadAllPrefixes(query, reads) else loadBoundedScreenPrediction(query, reads)
            }
            reads.checkCurrent()
            if (result == pending()) unavailable() else result
        } catch (cancelled: PredictionCancelledException) {
            throw cancelled
        } catch (_: RuntimeException) {
            reads.checkCurrent()
            unavailable()
        } catch (_: IOException) {
            reads.checkCurrent()
            unavailable()
        } finally {
            scope.close()
        }
    }

    private fun loadBoundedScreenPrediction(query: PredictionQuery, reads: RequestReads): PredictionSearchResult {
        val widened = loadScreenPrediction(query, reads)
        if (query.limit <= INITIAL_SCREEN_LIMIT || widened !is PredictionSearchResult.Indeterminate ||
            !widened.isBudgetLimit()) return widened

        // 全ページ分が上限に収まらない場合は先頭取得分で再試行します。
        // 直接入力の未消化ローマ字では、再試行でも上限に達した分岐を除いて候補を集めます。
        val screen = checkNotNull(query.screen)
        val initial = loadScreenPrediction(
            query.copy(limit = INITIAL_SCREEN_LIMIT), reads,
            allowPartial = screen.direct && screen.alternativePrefixes.isNotEmpty(),
        )
        return if (initial is PredictionSearchResult.Ready) {
            initial.copy(items = initial.items.take(INITIAL_SCREEN_LIMIT), hasMore = false)
        } else initial
    }

    private fun PredictionSearchResult.Indeterminate.isBudgetLimit() =
        failure == PredictionSearchFailure.RESULT_LIMIT || failure == PredictionSearchFailure.WORK_LIMIT

    private fun loadScreenPrediction(query: PredictionQuery, reads: RequestReads, allowPartial: Boolean = false): PredictionSearchResult {
        val screen = checkNotNull(query.screen)
        if (screen.typed.isEmpty()) {
            if (!screen.options.continuation) return PredictionSearchResult.ConfirmedEmpty
            val ranked = rankScreen(screen, emptyMap(), listOf(""), reads)
            val kind = ranked.zeroKind
            val show = kind == ScreenPredictionZeroKind.CONTEXT || kind == ScreenPredictionZeroKind.SENTENCE_OPENING
            return if (show) ranked.asSearchResult() else PredictionSearchResult.ConfirmedEmpty
        }
        val prefixes = screen.prefixes
        val skkQuery = query.copy(
            screen = null,
            includePredictionOnlySources = !query.abbrev && screen.options.vocabulary &&
                (!screen.direct || screen.options.direct),
        )
        val searches = if (screen.direct) prefixes.associateWith { prefix ->
            skkQuery.copy(prefix = prefix, alternativePrefixes = emptyList(),
                workLimit = query.workLimit / prefixes.size,
                totalResultCharsLimit = query.totalResultCharsLimit / prefixes.size)
        } else if (prefixes.isNotEmpty()) mapOf(prefixes.first() to skkQuery) else emptyMap()
        val skk = linkedMapOf<String, List<PredictionCandidate>>()
        var budgetFailure: PredictionSearchResult.Indeterminate? = null
        val empty = if (screen.direct && searches.size > 1) {
            reads.read { delegate.confirmedEmptyPredictions(searches.values.toList()) }
        } else emptySet()
        for ((prefix, search) in searches) {
            if (search in empty) continue
            when (val result = loadAllPrefixes(search, reads)) {
                is PredictionSearchResult.Ready -> skk[prefix] = result.items
                PredictionSearchResult.ConfirmedEmpty -> Unit
                is PredictionSearchResult.Indeterminate -> {
                    if (!allowPartial || !result.isBudgetLimit()) return result
                    budgetFailure = budgetFailure ?: result
                }
            }
        }
        PredictionCancellation.check()
        val ranked = rankScreen(screen, skk, prefixes, reads).asSearchResult()
        return if (ranked == PredictionSearchResult.ConfirmedEmpty) budgetFailure ?: ranked else ranked
    }

    private fun rankScreen(
        screen: ScreenPredictionQuery,
        skk: Map<String, List<PredictionCandidate>>,
        prefixes: List<String>,
        reads: RequestReads,
    ): ScreenPredictionResult {
        val ranker = loadScreenRanker()
        if (!predictionHistoryAllowed || !screen.options.enabled || prefixes.isEmpty()) return ranker.rank(screen, skk)
        return reads.read { rankWithPredictionHistory(ranker, screen, skk) }
            ?: ranker.rank(screen, skk, loadScreenHistory(screen, prefixes, reads))
    }

    private fun loadScreenRanker(): ScreenPredictionRanker {
        PredictionCancellation.check()
        // 共通語彙は入力版に依存しないため、初回読込だけ独立した中止スコープで完了させます。
        val ranker = if (screenRanker.isInitialized()) screenRanker.value
            else PredictionCancellation().run { screenRanker.value }
        PredictionCancellation.check()
        return ranker
    }

    private fun loadScreenHistory(screen: ScreenPredictionQuery, prefixes: List<String>, reads: RequestReads): List<PredictionHistoryEntry> {
        reads.read { allPredictionHistory() }?.let { return it.take(PredictionHistoryEntry.MAX_ENTRIES) }

        val previousWord = screen.context.previousWord.takeIf { screen.options.context }
        val entries = LinkedHashSet<PredictionHistoryEntry>()
        for (prefix in prefixes) {
            PredictionCancellation.check()
            if (prefix.isEmpty() && previousWord == null) continue
            val rows = reads.read { predictionHistory(prefix, previousWord, exact = false) }
            for (entry in rows) {
                PredictionCancellation.check()
                entries.add(entry)
                if (entries.size == PredictionHistoryEntry.MAX_ENTRIES) return entries.toList()
            }
        }
        return entries.toList()
    }

    private fun ScreenPredictionResult.asSearchResult(): PredictionSearchResult {
        val items = items.map { item ->
            item.skk?.copy(replaceLength = item.replaceLength) ?: PredictionCandidate(
                DictionaryCandidate(item.surface, predictionOnly = true), item.surface,
                PredictionHistoryTarget(item.reading, item.surface, null, item.surface),
                replaceLength = item.replaceLength,
            )
        }
        return if (items.isEmpty()) PredictionSearchResult.ConfirmedEmpty
            else PredictionSearchResult.Ready(items, hasMore)
    }

    private fun loadAllPrefixes(query: PredictionQuery, reads: RequestReads): PredictionSearchResult {
        PredictionCancellation.check()
        val distinctPrefixes = query.prefixes.distinct()
        if (distinctPrefixes.size > PredictionQuery.MAX_PREFIXES) {
            return PredictionSearchResult.Indeterminate(PredictionSearchFailure.INVALID_INPUT)
        }
        val prefixes = distinctPrefixes.filter { candidate ->
            distinctPrefixes.none { prefix -> prefix != candidate && candidate.startsWith(prefix) }
        }
        val values = mutableListOf<se.haya.skk.core.PredictionCandidate>()
        var hasMore = false
        var retainedChars = 0L
        if (query.workLimit < prefixes.size) {
            return PredictionSearchResult.Indeterminate(PredictionSearchFailure.WORK_LIMIT)
        }
        val perPrefixWork = (query.workLimit / prefixes.size.coerceAtLeast(1)).coerceAtLeast(1)
        val perPrefixChars = (query.totalResultCharsLimit / prefixes.size.coerceAtLeast(1)).coerceAtLeast(1)
        for (prefix in prefixes) {
            PredictionCancellation.check()
            when (val result = reads.read { delegate.predict(query.copy(
                prefix = prefix,
                alternativePrefixes = emptyList(),
                workLimit = perPrefixWork,
                totalResultCharsLimit = perPrefixChars,
            )) }) {
                is PredictionSearchResult.Ready -> {
                    result.items.forEach { item ->
                        retainedChars += predictionCandidateRetainedChars(item)
                    }
                    if (retainedChars > query.totalResultCharsLimit) {
                        return PredictionSearchResult.Indeterminate(PredictionSearchFailure.RESULT_LIMIT)
                    }
                    values += result.items
                    hasMore = hasMore || result.hasMore
                }
                PredictionSearchResult.ConfirmedEmpty -> Unit
                is PredictionSearchResult.Indeterminate -> return result
            }
        }
        PredictionCancellation.check()
        return when (val ranked = rankPredictionCandidates(values, query.limit)) {
            is PredictionSearchResult.Ready -> ranked.copy(hasMore = ranked.hasMore || hasMore)
            else -> ranked
        }
    }

    private fun postReady(demand: Demand) {
        try {
            callbackExecutor.execute {
                val valid = synchronized(this) {
                    active && latestDemand == demand && isCurrent(demand) &&
                        cache.containsKey(demand.key)
                }
                if (valid) onReady(demand.revision, demand.query)
            }
        } catch (_: RejectedExecutionException) {
            // 終了中の配送拒否は、次の入力または辞書更新による再照会へ委ねます。
        }
    }

    @Synchronized
    private fun put(key: CacheKey, result: PredictionSearchResult) {
        val bounded = if (retainedChars(key, result) > MAX_RETAINED_CHARS) {
            PredictionSearchResult.Indeterminate(PredictionSearchFailure.RESULT_LIMIT)
        } else result
        val chars = retainedChars(key, bounded)
        cache.remove(key)?.let { retainedChars -= it.chars }
        while (cache.isNotEmpty() &&
            (cache.size >= MAX_ENTRIES || retainedChars + chars > MAX_RETAINED_CHARS)) {
            val oldest = cache.entries.iterator().next()
            retainedChars -= oldest.value.chars
            cache.remove(oldest.key)
        }
        cache[key] = Cached(bounded, chars)
        retainedChars += chars
    }

    private fun retainedChars(key: CacheKey, result: PredictionSearchResult): Long {
        var chars = key.query.prefixes.sumOf { it.length.toLong() }
        if (result is PredictionSearchResult.Ready) result.items.forEach { item ->
            chars += predictionCandidateRetainedChars(item)
        }
        return chars
    }

    override fun close() {
        val obsolete = synchronized(this) {
            active = false
            latestDemand = null
            cache.clear()
            retainedChars = 0
            running?.cancellation
        }
        obsolete?.cancel()
    }

    private fun pending() = PredictionSearchResult.Indeterminate(PredictionSearchFailure.PENDING)
    private fun unavailable() = PredictionSearchResult.Indeterminate(PredictionSearchFailure.UNAVAILABLE)

    private companion object {
        const val INITIAL_SCREEN_LIMIT = 16
        const val MAX_DEFERRED_RETRIES = 256
        const val MAX_ENTRIES = 8
        const val MAX_RETAINED_CHARS = 512L * 1024
        val sharedScreenRanker = lazy(ScreenPredictionRanker::load)
    }
}
