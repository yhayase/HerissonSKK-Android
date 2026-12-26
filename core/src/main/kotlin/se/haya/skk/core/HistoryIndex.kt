package se.haya.skk.core

import java.util.TreeMap
import java.util.TreeSet
import kotlin.math.ln1p
import se.haya.skk.core.date.DateExpression
import se.haya.skk.core.dictionary.SkkDictionarySection

internal const val ANCHOR_PREFIX = "a:"
internal const val SUFFIX_PREFIX = "s:"

internal data class HistoryTerm(val reading: String, val surface: String)

internal interface HistoryCounts {
    val total: Long
    operator fun get(term: HistoryTerm): PredictionHistoryEntry?

    // 収録件数を事前分布とし、同じ条件の個人履歴がない場合は元の件数を使います。
    fun score(term: HistoryTerm, baseCount: Int, baseTotal: Long): Double {
        val count = this[term]?.count ?: 0
        return ln1p((baseTotal.coerceAtLeast(1).toDouble() * count + baseCount) / (total + 1.0))
    }
}

private val numericTemplate = Regex("#[0-9]")

internal fun PredictionHistoryEntry.isEligibleForScreenPrediction(): Boolean =
    isValid() && '#' !in reading && !numericTemplate.containsMatchIn(surface) &&
        (!surface.startsWith('(') || DateExpression.parse(surface) == null)

internal fun PredictionHistoryEntry.isPersonalCandidate(): Boolean =
    !katakana && SkkDictionarySection.infer(reading) == SkkDictionarySection.OKURI_NASI

internal val PERSONAL_HISTORY_ORDER = compareByDescending<PredictionHistoryEntry> { it.lastUsedSequence }
    .thenBy(CODE_POINT_ORDER) { it.reading }.thenBy(CODE_POINT_ORDER) { it.surface }

/** SQLite の履歴行を保持し、画面予測用の集計と読み索引を差分更新します。参照と更新は呼出側で直列化します。 */
class HistoryIndex(history: List<PredictionHistoryEntry>) {
    private val rows = HashMap<RowKey, PredictionHistoryEntry>()
    private val ordinary = Bucket()
    private val katakana = Bucket()
    private val openings = Bucket()
    private val contexts = HashMap<String, Bucket>()
    private val personal = ReadingIndex()
    private val replays = ReadingIndex()
    private val allFrequency = object : HistoryCounts {
        override val total get() = ordinary.total + katakana.total
        override fun get(term: HistoryTerm) = ordinary[term] ?: katakana[term]
    }

    val view = View(this)

    init {
        require(history.size <= PredictionHistoryEntry.MAX_ENTRIES)
        for (row in history) {
            PredictionCancellation.check()
            val key = RowKey(row)
            require(key !in rows)
            insert(key, row)
        }
        PredictionCancellation.check()
    }

    /** 参照中に差分更新が入らないよう、呼出側で更新時と同じ直列化を行います。 */
    class View internal constructor(private val index: HistoryIndex) {
        internal fun frequency(katakana: Boolean): HistoryCounts =
            if (katakana) index.allFrequency else index.ordinary

        internal fun opening(): HistoryCounts = index.openings

        internal fun context(key: String): HistoryCounts? = index.contexts[key]

        internal fun clock(katakana: Boolean, opening: Boolean, contextKeys: Set<String>): Long {
            var latest = index.ordinary.latest
            if (katakana) latest = maxOf(latest, index.katakana.latest)
            if (opening) latest = maxOf(latest, index.openings.latest)
            for (key in contextKeys) latest = maxOf(latest, index.contexts[key]?.latest ?: 0L)
            return latest
        }

        internal fun matching(prefix: String, includeReplays: Boolean): Iterable<PredictionHistoryEntry> {
            // 空読みでは文頭や文脈に対する候補を使用順で返します。
            if (prefix.isEmpty() && !includeReplays) return index.personal.byRecency
            val matches = index.personal.matching(prefix)
            val withReplays = if (includeReplays) matches + index.replays.matching(prefix) else matches
            return withReplays.sortedWith(PERSONAL_HISTORY_ORDER).toList()
        }
    }

    /** SQLite の確定結果を反映します。キーまたは件数が不整合なら更新せず false を返します。 */
    fun applyDelta(upserts: List<PredictionHistoryEntry>, removed: List<PredictionHistoryEntry>): Boolean {
        PredictionCancellation.check()
        val removals = removed.map(::RowKey).toSet()
        val updates = upserts.associateBy(::RowKey)
        if (removals.size != removed.size || updates.size != upserts.size || removals.any { it !in rows }) return false
        val newSize = rows.size - removals.size + updates.keys.count { it in removals || it !in rows }
        if (newSize > PredictionHistoryEntry.MAX_ENTRIES) return false
        PredictionCancellation.check()

        // 変更開始後は中断せず、すべての集計を確定後の行にそろえます。
        for (key in removals) remove(key)
        for ((key, row) in updates) {
            remove(key)
            insert(key, row)
        }
        return true
    }

    private data class RowKey(
        val term: HistoryTerm,
        val previousWord: String,
        val suffix: String,
        val opening: Boolean,
    ) {
        constructor(row: PredictionHistoryEntry) :
            this(HistoryTerm(row.reading, row.surface), row.previousWord.orEmpty(), row.suffix.orEmpty(), row.opening)
    }

    private fun PredictionHistoryEntry.contextKey(): String? = when {
        previousWord != null -> ANCHOR_PREFIX + previousWord
        suffix != null -> SUFFIX_PREFIX + suffix
        else -> null
    }

    private fun insert(key: RowKey, row: PredictionHistoryEntry) {
        rows[key] = row
        if (!row.isEligibleForScreenPrediction()) return
        val context = row.contextKey()
        when {
            context != null -> contexts.getOrPut(context, ::Bucket).add(key.term, row)
            row.opening -> openings.add(key.term, row)
            row.katakana -> {
                katakana.add(key.term, row)
                replays.add(row)
            }
            else -> {
                ordinary.add(key.term, row)
                if (row.isPersonalCandidate()) personal.add(row)
            }
        }
    }

    private fun remove(key: RowKey) {
        val row = rows.remove(key) ?: return
        if (!row.isEligibleForScreenPrediction()) return
        val context = row.contextKey()
        when {
            context != null -> {
                val bucket = contexts.getValue(context)
                bucket.remove(key.term, row)
                if (bucket.total == 0L) contexts.remove(context)
            }
            row.opening -> openings.remove(key.term, row)
            row.katakana -> {
                katakana.remove(key.term, row)
                replays.remove(row)
            }
            else -> {
                ordinary.remove(key.term, row)
                if (row.isPersonalCandidate()) personal.remove(row)
            }
        }
    }

    private class Bucket : HistoryCounts {
        private val entries = HashMap<HistoryTerm, PredictionHistoryEntry>()
        private val sequences = TreeMap<Long, Int>()
        override var total = 0L
            private set
        val latest get() = sequences.lastEntry()?.key ?: 0L

        override fun get(term: HistoryTerm) = entries[term]

        fun add(term: HistoryTerm, row: PredictionHistoryEntry) {
            entries[term] = row
            sequences.merge(row.lastUsedSequence, 1, Int::plus)
            total += row.count.toLong()
        }

        fun remove(term: HistoryTerm, row: PredictionHistoryEntry) {
            entries.remove(term)
            // 使用時点が同じ行をすべて削除するまで、集計の使用時点を保ちます。
            sequences.compute(row.lastUsedSequence) { _, count -> (checkNotNull(count) - 1).takeIf { it > 0 } }
            total -= row.count.toLong()
        }
    }

    private class ReadingIndex {
        val byRecency = TreeSet(PERSONAL_HISTORY_ORDER)
        private val byReading = TreeSet(compareBy(PredictionHistoryEntry::reading).then(PERSONAL_HISTORY_ORDER))

        fun add(row: PredictionHistoryEntry) {
            byRecency.add(row)
            byReading.add(row)
        }

        fun remove(row: PredictionHistoryEntry) {
            byRecency.remove(row)
            byReading.remove(row)
        }

        fun matching(prefix: String): Sequence<PredictionHistoryEntry> {
            // 接頭辞の先頭に移動し、読みが一致する範囲だけを取得します。
            val start = PredictionHistoryEntry(prefix, "", lastUsedSequence = Long.MAX_VALUE)
            return byReading.tailSet(start).asSequence().takeWhile {
                PredictionCancellation.check()
                it.reading.startsWith(prefix)
            }
        }
    }
}
