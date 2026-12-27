package se.haya.skk.dictionary

import se.haya.skk.core.HistoryIndex
import se.haya.skk.core.PredictionCancellation
import se.haya.skk.core.PredictionCancelledException
import se.haya.skk.core.PredictionCandidate
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.ScreenPredictionQuery
import se.haya.skk.core.ScreenPredictionRanker
import se.haya.skk.core.ScreenPredictionResult

/**
 * 索引の構築・変更・参照は予測ワーカー間で直列化します。公開側は索引に触れず、
 * 短い同期区間で差分を予約するか、保持している参照を破棄するだけです。
 */
internal class PredictionHistoryCache {
    private val readers = Any()
    private var publication: Any? = null
    private var revision = 0L
    private var index: HistoryIndex? = null
    private val pending = mutableListOf<HistoryDelta>()

    @Synchronized
    fun publish(token: Any, base: Long, target: Long, delta: HistoryDelta? = null, unchangedHistory: Boolean = false) {
        val contiguous = revision == base && target > base && target - base == 1L
        publication = token
        revision = target
        if (index == null) return
        if (contiguous && delta == null && unchangedHistory) return
        if (contiguous && delta != null && !delta.invalidate &&
            delta.baseRevision == base && delta.targetRevision == target && pending.size < MAX_PENDING
        ) {
            pending.add(delta)
        } else {
            discard()
        }
    }

    private fun discard() {
        index = null
        pending.clear()
    }

    private fun checkCurrent(token: Any) {
        PredictionCancellation.check()
        if (publication !== token) throw PredictionCancelledException()
    }

    fun rank(
        token: Any,
        ranker: ScreenPredictionRanker,
        query: ScreenPredictionQuery,
        skk: Map<String, List<PredictionCandidate>>,
        load: () -> List<PredictionHistoryEntry>,
    ): ScreenPredictionResult = synchronized(readers) {
        val (cached, changes) = synchronized(this) {
            checkCurrent(token)
            (index to pending.toList()).also { pending.clear() }
        }
        val current = cached?.takeIf {
            var applied = false
            try {
                applied = changes.all { delta -> it.applyDelta(delta.upserts, delta.removed) }
                applied
            } finally {
                // 中断や不整合で一部しか適用できない索引は次の照会に残しません。
                if (!applied) synchronized(this) { discard() }
            }
        } ?: run {
            synchronized(this) { checkCurrent(token) }
            val rows = load()
            synchronized(this) { checkCurrent(token) }
            val built = HistoryIndex(rows)
            synchronized(this) {
                checkCurrent(token)
                index = built
            }
            built
        }
        synchronized(this) { checkCurrent(token) }
        val result = ranker.rankIndexed(query, skk, current.view)
        synchronized(this) { checkCurrent(token) }
        result
    }

    private companion object {
        const val MAX_PENDING = 64
    }
}
