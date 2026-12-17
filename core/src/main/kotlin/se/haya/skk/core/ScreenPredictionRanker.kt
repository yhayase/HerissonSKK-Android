package se.haya.skk.core

import java.io.IOException
import java.io.InputStream
import java.text.Normalizer
import java.util.zip.GZIPInputStream
import kotlin.math.ln1p
import se.haya.skk.core.date.DateExpression
import se.haya.skk.core.dictionary.SkkDictionarySection

/** 端末内の語彙・遷移と辞書候補を、予測ラボの suffix 順位で評価します。 */
class ScreenPredictionRanker private constructor(
    private val words: List<Word>,
    private val ids: Map<Term, Int>,
    private val transitions: Map<String, IntArray>,
) {
    private data class Term(val reading: String, val surface: String)
    private data class Word(val term: Term, val frequency: Int, val openings: Int)
    private class UserCounts {
        val entries = HashMap<Term, PredictionHistoryEntry>()
        var total = 0L
            private set

        fun add(term: Term, entry: PredictionHistoryEntry) {
            val previous = entries[term]
            if (previous != null && previous.lastUsedSequence >= entry.lastUsedSequence) return
            entries[term] = entry
            total += entry.count.toLong() - (previous?.count ?: 0)
        }

        // 収録件数を事前分布とし、同じ条件の個人履歴がない場合は元の件数を使います。
        fun score(term: Term, baseCount: Int, baseTotal: Long): Double {
            val count = entries[term]?.count ?: 0
            return ln1p((baseTotal.coerceAtLeast(1).toDouble() * count + baseCount) / (total + 1.0))
        }
    }

    private class ContextSignal(val length: Int, val base: Map<Int, Int>, val user: UserCounts?) {
        private val total = base.values.sumOf(Int::toLong)

        fun score(term: Term, id: Int?): Double {
            val count = base[id] ?: 0
            return user?.score(term, count, total) ?: logCount(count)
        }
    }

    private data class Score(
        val candidate: ScreenPredictionCandidate,
        val value: Double,
        val protectedPosition: Int?,
        val readingSkk: Boolean,
    )

    private val frequencyOrder = words.indices.sortedByDescending { words[it].frequency }
    private val frequencyTotal = words.sumOf { it.frequency.toLong() }
    private val openingTotal = words.sumOf { it.openings.toLong() }

    /** I/O と共に、入力スレッド外の PredictionCancellation スコープ内で実行します。 */
    fun rank(
        query: ScreenPredictionQuery,
        skk: Map<String, List<PredictionCandidate>> = emptyMap(),
        history: List<PredictionHistoryEntry> = emptyList(),
    ): ScreenPredictionResult {
        PredictionCancellation.check()
        val views = query.views()
        if (views.isEmpty()) return ScreenPredictionResult(emptyList(), false, null)
        val zeroKind = if (query.typed.isEmpty()) {
            when {
                views.first().keys.isEmpty() && query.context.sentenceOpening -> ScreenPredictionZeroKind.SENTENCE_OPENING
                views.first().keys.isEmpty() -> ScreenPredictionZeroKind.OPENING
                else -> ScreenPredictionZeroKind.CONTEXT
            }
        } else null

        val keysForView = views.associateWith { view ->
            if (query.options.context) view.keys.map { key ->
                if (key.startsWith(SUFFIX_PREFIX)) Normalizer.normalize(key, Normalizer.Form.NFC) else key
            }.distinct() else emptyList()
        }
        val contextKeys = keysForView.values.flatten().toSet()
        val scoreOpening = query.options.context && views.any { it.keys.isEmpty() }
        val frequency = UserCounts()
        val openings = UserCounts()
        val localCounts = HashMap<String, UserCounts>()
        val replays = UserCounts()
        var clock = 0L
        val personalHistory = if (query.options.enabled) history.take(PredictionHistoryEntry.MAX_ENTRIES) else emptyList()
        for (entry in personalHistory) {
            PredictionCancellation.check()
            if (!entry.isValid() || entry.katakana && !query.options.katakana ||
                '#' in entry.reading || numericTemplate.containsMatchIn(entry.surface) ||
                entry.surface.startsWith('(') && DateExpression.parse(entry.surface) != null
            ) continue
            val term = Term(entry.reading, entry.surface)
            if (entry.katakana && query.typed.isNotEmpty()) replays.add(term, entry)
            val counts = when {
                entry.previousWord != null -> localCounts.forKey(ANCHOR_PREFIX + entry.previousWord, contextKeys)
                entry.suffix != null -> localCounts.forKey(SUFFIX_PREFIX + entry.suffix, contextKeys)
                entry.opening -> openings.takeIf { scoreOpening }
                else -> frequency
            }
            counts?.add(term, entry)
            if (counts != null) clock = maxOf(clock, entry.lastUsedSequence)
        }
        val personal = (frequency.entries.values.filter {
            !it.katakana && SkkDictionarySection.infer(it.reading) == SkkDictionarySection.OKURI_NASI
        } + replays.entries.values)
            .sortedWith(compareByDescending<PredictionHistoryEntry> { it.lastUsedSequence }
                .thenBy(CODE_POINT_ORDER) { it.reading }.thenBy(CODE_POINT_ORDER) { it.surface })

        val signals = contextKeys.associateWith { key ->
            val row = transitions[key]
            val base = buildMap {
                if (row != null) for (i in row.indices step 2) put(row[i], row[i + 1])
            }
            val length = if (key.startsWith(ANCHOR_PREFIX)) 0 else key.codePointCount(2, key.length)
            ContextSignal(length, base, localCounts[key])
        }
        val contextSignals = keysForView.mapValues { (_, keys) -> keys.map(signals::getValue) }
        val pool = LinkedHashMap<String, Score>()
        var readingSkkCount = 0
        fun add(
            term: Term,
            view: ScreenPredictionQuery.View,
            source: PredictionCandidate? = null,
            firstInView: Int = 0,
        ) {
            PredictionCancellation.check()
            if (term.surface == view.directText || term.surface in pool) return
            val id = ids[term]
            val word = id?.let(words::get)
            var anchor = 0.0
            var suffix = 0.0
            val single = frequency.entries[term]
            var latest = single?.lastUsedSequence ?: -1
            for (signal in contextSignals.getValue(view)) {
                val score = signal.score(term, id)
                if (signal.length == 0) anchor = score
                else suffix = maxOf(suffix, score * signal.length / PredictionHistoryEntry.MAX_SUFFIX_CODE_POINTS)
                latest = maxOf(latest, signal.user?.entries?.get(term)?.lastUsedSequence ?: -1)
            }
            val opening = if (scoreOpening && view.keys.isEmpty()) {
                latest = maxOf(latest, openings.entries[term]?.lastUsedSequence ?: -1)
                openings.score(term, word?.openings ?: 0, openingTotal)
            } else 0.0
            val recent = if (latest < 0) 0.0 else 1 / (1 + ln1p((clock - latest).toDouble()))
            val frequencyScore = frequency.score(term, word?.frequency ?: 0, frequencyTotal)
            val priorSkk = source != null && (source.lastUsedSequence != null || single != null ||
                    source.candidate.selection?.origins?.any { it.personal } == true) &&
                term.surface.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }
            val firstSkk = source != null && pool.size - firstInView < FIRST_PAGE_SIZE
            val protected = if (firstSkk && priorSkk) pool.size else null
            val readingSkk = source != null && !query.direct && readingSkkCount < FIRST_PAGE_SIZE
            if (readingSkk) readingSkkCount++
            pool[term.surface] = Score(
                ScreenPredictionCandidate(term.reading, term.surface, view.replaceLength, source),
                anchor + suffix + (frequencyScore + opening + recent) / 4,
                protected,
                readingSkk,
            )
        }

        // 長い読みから候補を確保し、同じ読みの範囲では辞書の由来を優先します。
        for (view in views) {
            if (view.prefix.isNotEmpty()) {
                val firstInView = pool.size
                for (source in skk[view.prefix].orEmpty().take(PredictionQuery.MAX_RESULTS)) {
                    if (source.candidate.dateExpression || source.historyTarget.dateExpression) continue
                    add(Term(source.historyTarget.readingKey, source.committedText), view, source, firstInView)
                }
            }
            for (entry in personal) {
                PredictionCancellation.check()
                if (entry.reading.startsWith(view.prefix)) add(Term(entry.reading, entry.surface), view)
            }
            if (query.options.vocabulary) for (id in matchingWords(view.prefix)) add(words[id].term, view)
        }

        // 短い接尾辞の候補が、より長く入力した読みの候補を押し出さないようにします。
        val ranked = pool.values.sortedWith(
            compareByDescending<Score> { if (query.direct) it.candidate.replaceLength else 0 }
                .thenByDescending { it.value },
        ).toMutableList()
        for (item in pool.values) {
            val original = item.protectedPosition ?: continue
            val now = ranked.indexOf(item)
            if (now > original) ranked.add(original, ranked.removeAt(now))
        }
        // 読みからは辞書の先頭候補を早い位置で選べるようにし、残りも初回の取得範囲に収めます。
        val readingSkk = pool.values.filter(Score::readingSkk)
        promoteReadingSkk(ranked, readingSkk.take(1), FIRST_PAGE_SIZE)
        promoteReadingSkk(ranked, readingSkk.drop(1), PREDICTION_BATCH_SIZE)
        PredictionCancellation.check()
        val kept = ranked.take(PredictionQuery.MAX_RESULTS)
        return ScreenPredictionResult(kept.map { it.candidate }, ranked.size > kept.size, zeroKind)
    }

    private fun MutableMap<String, UserCounts>.forKey(key: String, allowed: Set<String>): UserCounts? =
        if (key in allowed) getOrPut(key, ::UserCounts) else null

    private fun promoteReadingSkk(ranked: MutableList<Score>, candidates: List<Score>, limit: Int) {
        val outside = candidates.map(ranked::indexOf).filter { it >= limit }
        val available = (minOf(limit, ranked.size) - 1 downTo 0).filter {
            !ranked[it].readingSkk && ranked[it].protectedPosition == null
        }.take(outside.size).asReversed()
        for ((from, to) in outside.zip(available)) java.util.Collections.swap(ranked, from, to)
    }

    private fun matchingWords(prefix: String): List<Int> {
        if (prefix.isEmpty()) return frequencyOrder
        var low = 0
        var high = words.size
        while (low < high) {
            val middle = (low + high).ushr(1)
            if (CODE_POINT_ORDER.compare(words[middle].term.reading, prefix) < 0) low = middle + 1 else high = middle
        }
        val matches = ArrayList<Int>()
        while (low < words.size && words[low].term.reading.startsWith(prefix)) matches.add(low++)
        return matches.sortedByDescending { words[it].frequency }
    }

    companion object {
        private const val ASSET = "/se/haya/skk/core/prediction/screen-v1.tsv.gz"
        private const val FIRST_PAGE_SIZE = 4
        private const val MAX_WORDS = 8_000
        private const val MAX_CONTEXTS = MAX_WORDS + 12_000
        private const val MAX_TRANSITIONS = 12
        private const val ANCHOR_PREFIX = "a:"
        private const val SUFFIX_PREFIX = "s:"
        private val numericTemplate = Regex("#[0-9]")
        private val kinds = setOf("kanji", "hira", "kata", "particle", "aux", "conjunction", "punct")
        private val termOrder = compareBy<Term, String>(CODE_POINT_ORDER) { it.reading }
            .thenBy(CODE_POINT_ORDER) { it.surface }

        /** 収録データは呼出側のバックグラウンド処理で一度読み込みます。 */
        @Throws(IOException::class)
        fun load(): ScreenPredictionRanker {
            val source = ScreenPredictionRanker::class.java.getResourceAsStream(ASSET)
                ?: throw IOException("画面予測の資産を読み込めません")
            return source.use { read(it) }
        }

        internal fun read(source: InputStream): ScreenPredictionRanker {
            PredictionCancellation.check()
            val words = ArrayList<Word>()
            val ids = HashMap<Term, Int>()
            val contexts = HashMap<String, IntArray>()
            var key = ""
            val row = IntArray(MAX_TRANSITIONS * 2)
            var size = 0
            fun finishContext() {
                if (size == 0) return
                checkAsset(contexts.size < MAX_CONTEXTS && contexts.put(key, row.copyOf(size)) == null)
                size = 0
            }
            GZIPInputStream(source).bufferedReader(Charsets.UTF_8).use { reader ->
                checkAsset(reader.readLine() == "screen-prediction\t1")
                while (true) {
                    PredictionCancellation.check()
                    val line = reader.readLine() ?: break
                    if (line.startsWith("W\t")) continue
                    val fields = line.split('\t')
                    when (fields.first()) {
                        "L" -> {
                            checkAsset(fields.size == 6 && words.size < MAX_WORDS && key.isEmpty())
                            val term = Term(fields[1], fields[2])
                            checkAsset(fields[3] in kinds &&
                                (words.isEmpty() || termOrder.compare(words.last().term, term) < 0))
                            ids[term] = words.size
                            words += Word(term, count(fields[4]), count(fields[5]))
                        }
                        "T" -> {
                            checkAsset(fields.size == 5)
                            if (fields[1] != key) {
                                finishContext()
                                key = fields[1]
                            }
                            checkAsset(size < row.size && (key.startsWith("a:") || key.startsWith("s:")))
                            row[size++] = ids[Term(fields[2], fields[3])]
                                ?: throw IOException("画面予測の遷移先が語彙にありません")
                            row[size++] = count(fields[4])
                        }
                        else -> checkAsset(false)
                    }
                }
                finishContext()
            }
            checkAsset(words.isNotEmpty())
            PredictionCancellation.check()
            return ScreenPredictionRanker(words, ids, contexts)
        }

        private fun checkAsset(valid: Boolean) {
            if (!valid) throw IOException("画面予測の資産形式が不正です")
        }

        private fun count(field: String): Int {
            val count = field.toIntOrNull()
            checkAsset(count != null && count >= 0)
            return checkNotNull(count)
        }

        private fun logCount(count: Int): Double = ln1p(count.toDouble())
    }
}
