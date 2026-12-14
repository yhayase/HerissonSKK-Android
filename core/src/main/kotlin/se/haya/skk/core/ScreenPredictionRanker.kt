package se.haya.skk.core

import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import kotlin.math.ln1p

/** 端末内の語彙・遷移と辞書候補を、予測ラボの suffix 順位で評価します。 */
class ScreenPredictionRanker private constructor(
    private val words: List<Word>,
    private val ids: Map<Term, Int>,
    private val transitions: Map<String, IntArray>,
) {
    private data class Term(val reading: String, val surface: String)
    private data class Word(val term: Term, val frequency: Int, val openings: Int) {
        val frequencyScore = logCount(frequency)
        val openingScore = logCount(openings)
    }
    private data class TransitionStrength(var anchor: Double = 0.0, var suffix: Double = 0.0)
    private data class Score(
        val candidate: ScreenPredictionCandidate,
        val value: Double,
        val evidence: Double,
        val protectedPosition: Int?,
        val readingSkk: Boolean,
    )

    private val frequencyOrder = words.indices.sortedByDescending { words[it].frequency }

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

        val singles = HashMap<Term, PredictionHistoryEntry>()
        val pairs = HashMap<Term, PredictionHistoryEntry>()
        val personal = ArrayList<PredictionHistoryEntry>()
        var clock = 0L
        val previousWord = query.context.previousWord
        for (entry in history.take(PredictionHistoryEntry.MAX_ENTRIES)) {
            PredictionCancellation.check()
            if (!entry.isValid()) continue
            clock = maxOf(clock, entry.lastUsedSequence)
            val term = Term(entry.reading, entry.surface)
            if (entry.previousWord == null) {
                singles[term] = entry
                if (entry.katakana) personal += entry
            } else if (entry.previousWord == previousWord) {
                pairs[term] = entry
            }
        }
        personal.sortWith(compareByDescending<PredictionHistoryEntry> { it.lastUsedSequence }
            .thenBy(CODE_POINT_ORDER) { it.reading }.thenBy(CODE_POINT_ORDER) { it.surface })

        val contextStrengths = views.associateWith { view ->
            val strengths = HashMap<Int, TransitionStrength>()
            for (key in view.keys) {
                val row = transitions[key] ?: continue
                val anchor = key.startsWith("a:")
                val length = key.codePointCount(0, key.length) - 2
                for (i in row.indices step 2) {
                    val strength = strengths.getOrPut(row[i]) { TransitionStrength() }
                    val count = logCount(row[i + 1])
                    if (anchor) strength.anchor = count
                    else strength.suffix = maxOf(strength.suffix, count * length / 3)
                }
            }
            strengths
        }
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
            val transition = contextStrengths[view]?.get(id)
            val anchor = transition?.anchor ?: 0.0
            val suffix = transition?.suffix ?: 0.0
            val single = singles[term]
            val pair = if (view.keys.firstOrNull()?.startsWith("a:") == true) pairs[term] else null
            val pairScore = logCount(pair?.count ?: 0)
            val personalScore = logCount(single?.count ?: 0) + pairScore
            val latest = maxOf(single?.lastUsedSequence ?: -1, pair?.lastUsedSequence ?: -1)
            val recent = if (latest < 0) 0.0 else 1 / (1 + ln1p((clock - latest).toDouble()))
            val opening = word?.openingScore ?: 0.0
            val frequency = (word?.frequencyScore ?: 0.0) + if (view.keys.isEmpty()) opening else 0.0
            val priorSkk = source != null && (source.lastUsedSequence != null || single != null ||
                    source.candidate.selection?.origins?.any { it.personal } == true) &&
                term.surface.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }
            val firstSkk = source != null && pool.size - firstInView < FIRST_PAGE_SIZE
            val protected = if (firstSkk && priorSkk) pool.size else null
            val readingSkk = source != null && !query.direct && readingSkkCount < FIRST_PAGE_SIZE
            if (readingSkk) readingSkkCount++
            pool[term.surface] = Score(
                ScreenPredictionCandidate(term.reading, term.surface, view.replaceLength, source),
                anchor + suffix + (frequency + personalScore + recent) / 4 +
                    if (zeroKind == ScreenPredictionZeroKind.CONTEXT) pairScore else 0.0,
                if (zeroKind == ScreenPredictionZeroKind.SENTENCE_OPENING) opening else maxOf(anchor, suffix),
                protected,
                readingSkk,
            )
        }

        // 長い読みから候補を確保し、同じ読みの範囲では辞書の由来を優先します。
        for (view in views) {
            if (view.prefix.isNotEmpty()) {
                val firstInView = pool.size
                for (source in skk[view.prefix].orEmpty().take(PredictionQuery.MAX_RESULTS)) {
                    add(Term(source.historyTarget.readingKey, source.committedText), view, source, firstInView)
                }
                for (entry in personal) {
                    PredictionCancellation.check()
                    if (entry.reading.startsWith(view.prefix)) add(Term(entry.reading, entry.surface), view)
                }
            }
            for (id in matchingWords(view.prefix)) add(words[id].term, view)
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
        val evidence = zeroKind?.let { kind ->
            ScreenPredictionZeroEvidence(kind, kept.take(FIRST_PAGE_SIZE).maxOfOrNull { it.evidence } ?: 0.0)
        }
        return ScreenPredictionResult(kept.map { it.candidate }, ranked.size > kept.size, evidence)
    }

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
