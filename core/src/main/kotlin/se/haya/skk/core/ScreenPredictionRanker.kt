package se.haya.skk.core

import java.io.IOException
import java.io.InputStream
import java.text.Normalizer
import java.util.zip.GZIPInputStream
import kotlin.math.ln1p

/** 端末内の語彙・遷移と辞書候補を、予測ラボの suffix 順位で評価します。 */
class ScreenPredictionRanker private constructor(
    private val words: List<Word>,
    private val ids: Map<HistoryTerm, Int>,
    private val transitions: Map<String, IntArray>,
) {
    private data class Word(val term: HistoryTerm, val frequency: Int, val openings: Int, val chunk: Boolean)
    private class UserCounts : HistoryCounts {
        val entries = HashMap<HistoryTerm, PredictionHistoryEntry>()
        override var total = 0L
            private set

        fun add(term: HistoryTerm, entry: PredictionHistoryEntry) {
            val previous = entries[term]
            if (previous != null && previous.lastUsedSequence >= entry.lastUsedSequence) return
            entries[term] = entry
            total += entry.count.toLong() - (previous?.count ?: 0)
        }

        override fun get(term: HistoryTerm) = entries[term]
    }

    private class ContextSignal(val length: Int, val base: Map<Int, Int>, val user: HistoryCounts?) {
        private val total = base.values.sumOf(Int::toLong)

        fun score(term: HistoryTerm, id: Int?): Double {
            val count = base[id] ?: 0
            return user?.score(term, count, total) ?: logCount(count)
        }

        fun chunkEvidence(id: Int): ChunkEvidence {
            val count = base[id] ?: 0
            val qualifies = when {
                length >= 3 -> count >= 2 && count.toDouble() / total >= 0.05
                length == 2 -> count >= 4
                else -> false
            }
            return if (qualifies) ChunkEvidence(length, count) else ChunkEvidence.NONE
        }
    }

    private data class ChunkEvidence(val length: Int, val count: Int) : Comparable<ChunkEvidence> {
        override fun compareTo(other: ChunkEvidence): Int =
            length.compareTo(other.length).takeIf { it != 0 } ?: count.compareTo(other.count)

        companion object {
            val NONE = ChunkEvidence(0, 0)
        }
    }

    private data class Score(
        val candidate: ScreenPredictionCandidate,
        val value: Double,
        val protectedPosition: Int?,
        val readingSkk: Boolean,
        val chunk: ChunkEvidence,
    )

    private val frequencyOrder = words.indices.sortedByDescending { words[it].frequency }
    private val frequencyTotal = words.sumOf { it.frequency.toLong() }
    private val openingTotal = words.sumOf { it.openings.toLong() }

    /** I/O と共に、入力スレッド外の PredictionCancellation スコープ内で実行します。 */
    fun rank(
        query: ScreenPredictionQuery,
        skk: Map<String, List<PredictionCandidate>> = emptyMap(),
        history: List<PredictionHistoryEntry> = emptyList(),
    ): ScreenPredictionResult = rank(query, skk, history, null)

    /** 集計済みの履歴と読み索引を使い、辞書候補とともに順位付けします。 */
    fun rankIndexed(
        query: ScreenPredictionQuery,
        skk: Map<String, List<PredictionCandidate>>,
        index: HistoryIndex.View,
    ): ScreenPredictionResult = rank(query, skk, emptyList(), index.takeIf { query.options.enabled })

    private fun rank(
        query: ScreenPredictionQuery,
        skk: Map<String, List<PredictionCandidate>>,
        history: List<PredictionHistoryEntry>,
        index: HistoryIndex.View?,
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

        val append = query.directContinuationView()
        val pending = query.alternativePrefixes.isNotEmpty()
        val directTail = if (query.direct) query.context.directPrefix(if (pending) "" else query.typed) else ""
        val rankedViews = if (append == null) views else views + append
        val keysForView = rankedViews.associateWith { view ->
            if (query.options.context) view.keys.map { key ->
                if (key.startsWith(SUFFIX_PREFIX)) Normalizer.normalize(key, Normalizer.Form.NFC) else key
            }.distinct() else emptyList()
        }
        val contextKeys = views.flatMap { keysForView.getValue(it) }.toSet()
        val appendKeys = append?.let { keysForView.getValue(it) }.orEmpty()
        val allContextKeys = if (appendKeys.isEmpty()) contextKeys else contextKeys + appendKeys
        val scoreOpening = query.options.context && views.any { it.keys.isEmpty() }
        val frequency: HistoryCounts
        val openings: HistoryCounts
        val contextCounts: (String) -> HistoryCounts?
        val clock: Long
        val appendClock: Long
        val matching: (String) -> Iterable<PredictionHistoryEntry>
        if (index != null) {
            frequency = index.frequency(query.options.katakana)
            openings = index.opening()
            contextCounts = index::context
            clock = index.clock(query.options.katakana, scoreOpening, contextKeys)
            appendClock = if (allContextKeys == contextKeys) clock
                else index.clock(query.options.katakana, scoreOpening, allContextKeys)
            matching = { prefix -> index.matching(prefix, query.options.katakana && query.typed.isNotEmpty()) }
        } else {
            val unigrams = UserCounts()
            val sentenceOpenings = UserCounts()
            val localCounts = HashMap<String, UserCounts>()
            val replays = UserCounts()
            var latest = 0L
            var latestAppend = 0L
            val personalHistory = if (query.options.enabled) history.take(PredictionHistoryEntry.MAX_ENTRIES) else emptyList()
            for (entry in personalHistory) {
                PredictionCancellation.check()
                if (!entry.isEligibleForScreenPrediction() || entry.katakana && !query.options.katakana) continue
                val term = HistoryTerm(entry.reading, entry.surface)
                if (entry.katakana && query.typed.isNotEmpty()) replays.add(term, entry)
                val contextKey = when {
                    entry.previousWord != null -> ANCHOR_PREFIX + entry.previousWord
                    entry.suffix != null -> SUFFIX_PREFIX + entry.suffix
                    else -> null
                }
                val counts = when {
                    contextKey != null -> localCounts.forKey(contextKey, allContextKeys)
                    entry.opening -> sentenceOpenings.takeIf { scoreOpening }
                    else -> unigrams
                }
                counts?.add(term, entry)
                if (counts != null) {
                    if (contextKey == null || contextKey in contextKeys) latest = maxOf(latest, entry.lastUsedSequence)
                    else latestAppend = maxOf(latestAppend, entry.lastUsedSequence)
                }
            }
            val personal = (unigrams.entries.values.filter(PredictionHistoryEntry::isPersonalCandidate) + replays.entries.values)
                .sortedWith(PERSONAL_HISTORY_ORDER)
            frequency = unigrams
            openings = sentenceOpenings
            contextCounts = localCounts::get
            clock = latest
            appendClock = maxOf(latest, latestAppend)
            matching = { prefix ->
                personal.asSequence().filter {
                    PredictionCancellation.check()
                    it.reading.startsWith(prefix)
                }.asIterable()
            }
        }

        val signals = allContextKeys.associateWith { key ->
            val row = transitions[key]
            val base = buildMap {
                if (row != null) for (i in row.indices step 2) put(row[i], row[i + 1])
            }
            val length = if (key.startsWith(ANCHOR_PREFIX)) 0 else key.codePointCount(2, key.length)
            ContextSignal(length, base, contextCounts(key))
        }
        val contextSignals = keysForView.mapValues { (_, keys) -> keys.map(signals::getValue) }
        val pool = LinkedHashMap<String, Score>()
        val appended = append?.let { LinkedHashMap<String, Score>() }
        var readingSkkCount = 0
        fun add(
            term: HistoryTerm,
            view: ScreenPredictionQuery.View,
            source: PredictionCandidate? = null,
            firstInView: Int = 0,
        ) {
            PredictionCancellation.check()
            if (term.surface == view.directText) return
            val candidates = if (view === append) checkNotNull(appended) else pool
            val previous = candidates[term.surface]
            if (previous != null) {
                if (previous.candidate.skk?.candidate?.predictionOnlySource == true &&
                    source?.candidate?.predictionOnlySource != true && previous.candidate.reading == term.reading &&
                    previous.candidate.replaceLength == view.replaceLength
                ) {
                    candidates[term.surface] = previous.copy(candidate = previous.candidate.copy(skk = source))
                }
                return
            }
            val id = ids[term]
            val word = id?.let(words::get)
            var anchor = 0.0
            var suffix = 0.0
            var chunk = ChunkEvidence.NONE
            val single = frequency[term]
            var latest = single?.lastUsedSequence ?: -1
            for (signal in contextSignals.getValue(view)) {
                val score = signal.score(term, id)
                if (signal.length == 0) anchor = score
                else suffix = maxOf(suffix, score * signal.length / PredictionHistoryEntry.MAX_SUFFIX_CODE_POINTS)
                if (append != null && id != null && word?.chunk == true) chunk = maxOf(chunk, signal.chunkEvidence(id))
                latest = maxOf(latest, signal.user?.get(term)?.lastUsedSequence ?: -1)
            }
            val opening = if (scoreOpening && view.keys.isEmpty()) {
                latest = maxOf(latest, openings[term]?.lastUsedSequence ?: -1)
                openings.score(term, word?.openings ?: 0, openingTotal)
            } else 0.0
            // 追記候補だけが参照する履歴の使用時点で、元の補完の順位が変わらないようにします。
            val candidateClock = if (view === append) appendClock else clock
            val recent = if (latest < 0) 0.0 else 1 / (1 + ln1p((candidateClock - latest).toDouble()))
            val frequencyScore = frequency.score(term, word?.frequency ?: 0, frequencyTotal)
            val priorSkk = source != null && (source.lastUsedSequence != null || single != null ||
                    source.candidate.selection?.origins?.any { it.personal } == true) &&
                term.surface.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }
            val firstSkk = source != null && pool.size - firstInView < FIRST_PAGE_SIZE
            val protected = if (firstSkk && priorSkk) pool.size else null
            val readingSkk = source != null && !query.direct && readingSkkCount < FIRST_PAGE_SIZE
            if (readingSkk) readingSkkCount++
            val replaced = if (query.direct) directTail.takeLast(view.replaceLength) else query.typed
            val keys = (estimatedKeys(term.reading, query.qwerty) - estimatedKeys(replaced, query.qwerty) -
                if (pending) 1 else 0).coerceAtLeast(0).toDouble()
            val chunkScore = if (word?.chunk == true) {
                -0.5 + 0.15000000000000002 * (term.surface.length - view.replaceLength)
            } else 0.0
            // 探索で選んだ係数と計算順序を使います。
            val score = 0.5 * anchor + 1.5 * suffix + (frequencyScore + opening + recent) / 4 +
                (0.2 - 0.25) * frequencyScore + (0.30000000000000004 - 0.25) * opening +
                (0.75 - 0.25) * recent + chunkScore + (-0.04999999999999999) * keys
            candidates[term.surface] = Score(
                ScreenPredictionCandidate(term.reading, term.surface, view.replaceLength, source),
                score,
                protected,
                readingSkk,
                chunk,
            )
        }

        // 長い読みから候補を確保し、同じ読みの範囲では辞書の由来を優先します。
        for (view in views) {
            if (view.prefix.isNotEmpty()) {
                val firstInView = pool.size
                for (source in skk[view.prefix].orEmpty().take(PredictionQuery.MAX_RESULTS)) {
                    if (source.candidate.dateExpression || source.historyTarget.dateExpression) continue
                    if (source.candidate.predictionOnlySource && (!query.options.vocabulary || query.direct && !query.options.direct)) continue
                    add(HistoryTerm(source.historyTarget.readingKey, source.committedText), view, source, firstInView)
                }
            }
            for (entry in matching(view.prefix)) add(HistoryTerm(entry.reading, entry.surface), view)
            if (query.options.vocabulary) for (id in matchingWords(view.prefix)) add(words[id].term, view)
        }

        if (append != null) {
            // 確定済みのかなを残す候補は、直後の接尾辞行だけから取得します。
            for (signal in contextSignals.getValue(append)) for (id in signal.base.keys) {
                PredictionCancellation.check()
                val word = words[id]
                if (word.chunk && signal.chunkEvidence(id) != ChunkEvidence.NONE) add(word.term, append)
            }
        }

        // 短い接尾辞の候補が、より長く入力した読みの候補を押し出さないようにします。
        val candidates = if (appended.isNullOrEmpty()) pool.values else pool.values + appended.values
        val ranked = candidates.sortedWith(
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
        if (append != null && ranked.any { it.chunk != ChunkEvidence.NONE }) {
            mergeDirectResults(ranked, query.context.directPrefix(query.typed))
            promoteDirectChunks(ranked)
        }
        PredictionCancellation.check()
        val kept = ranked.take(PredictionQuery.MAX_RESULTS)
        return ScreenPredictionResult(kept.map { it.candidate }, ranked.size > kept.size, zeroKind)
    }

    private fun mergeDirectResults(ranked: MutableList<Score>, tail: String) {
        val results = HashMap<String, Int>()
        val duplicate = BooleanArray(ranked.size)
        for ((index, item) in ranked.withIndex()) {
            PredictionCancellation.check()
            val result = tail.dropLast(item.candidate.replaceLength) + item.candidate.surface
            val previous = results.putIfAbsent(result, index) ?: continue
            val prior = ranked[previous]
            val keep = if (item.protectedPosition != null && prior.protectedPosition == null) {
                results[result] = index
                duplicate[previous] = true
                index
            } else {
                duplicate[index] = true
                previous
            }
            val evidence = maxOf(prior.chunk, item.chunk)
            if (ranked[keep].chunk < evidence) ranked[keep] = ranked[keep].copy(chunk = evidence)
        }
        val labels = HashSet<String>()
        var index = 0
        ranked.removeIf { item ->
            PredictionCancellation.check()
            duplicate[index++] || !labels.add(item.candidate.surface)
        }
    }

    private fun promoteDirectChunks(ranked: MutableList<Score>) {
        val selected = ranked.take(8).filter { it.chunk.length >= 3 }
            .sortedByDescending(Score::chunk).take(3)
        val available = (minOf(FIRST_PAGE_SIZE, ranked.size) - 1 downTo 0).filter {
            ranked[it].protectedPosition == null && ranked[it] !in selected
        }
        val outside = selected.map(ranked::indexOf).filter { it >= FIRST_PAGE_SIZE }
        for ((from, to) in outside.zip(available.take(outside.size).asReversed())) {
            java.util.Collections.swap(ranked, from, to)
        }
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

    private fun estimatedKeys(reading: String, qwerty: Boolean): Int {
        if (!qwerty) return reading.codePointCount(0, reading.length)
        return reading.indices.sumOf { index ->
            val char = reading[index]
            val contracted = char in "ゃゅょぁぃぅぇぉ" && index > 0 && reading[index - 1] !in "あいうえおんっ"
            if (contracted || char in "あいうえおんっー") 1 else 2
        }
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
        private val kinds = setOf("kanji", "hira", "kata", "particle", "aux", "conjunction", "punct", "chunk")
        private val termOrder = compareBy<HistoryTerm, String>(CODE_POINT_ORDER) { it.reading }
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
            val ids = HashMap<HistoryTerm, Int>()
            val contexts = HashMap<String, IntArray>()
            var key = ""
            val row = ArrayList<Int>()
            fun finishContext() {
                if (row.isEmpty()) return
                checkAsset(contexts.put(key, row.toIntArray()) == null)
                row.clear()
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
                            checkAsset(fields.size == 6 && key.isEmpty())
                            val term = HistoryTerm(fields[1], fields[2])
                            checkAsset(fields[3] in kinds &&
                                (words.isEmpty() || termOrder.compare(words.last().term, term) < 0))
                            val chunk = fields[3] == "chunk"
                            if (chunk) checkAsset(term.reading == term.surface && term.reading.isNotEmpty() &&
                                term.reading.all { it in 'ぁ'..'ゖ' })
                            ids[term] = words.size
                            words += Word(term, count(fields[4]), count(fields[5]), chunk)
                        }
                        "T" -> {
                            checkAsset(fields.size == 5)
                            if (fields[1] != key) {
                                finishContext()
                                key = fields[1]
                            }
                            checkAsset(key.startsWith("a:") || key.startsWith("s:"))
                            val target = ids[HistoryTerm(fields[2], fields[3])]
                                ?: throw IOException("画面予測の遷移先が語彙にありません")
                            row.add(target)
                            row.add(count(fields[4]))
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
