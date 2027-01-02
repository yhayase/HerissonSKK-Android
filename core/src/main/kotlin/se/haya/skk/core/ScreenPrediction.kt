package se.haya.skk.core

import java.text.Normalizer
import java.util.Collections

private const val DIRECT_SUFFIXES = 4
private const val CONTEXT_SUFFIXES = 3
private const val SENTENCE_ENDS = "。！？!?．｡."
private const val PREDICTION_PUNCTUATION = SENTENCE_ENDS + "、，,､"
private const val CLOSERS = "」』）】〉》〕”’"
private const val VOICING_MARKS = "ﾞﾟ\u3099\u309A"
private val halfwidthKana = Regex("[ｦ-ﾟ]+")

fun isPredictionPunctuation(text: String): Boolean =
    text.length == 1 && text[0] in PREDICTION_PUNCTUATION

/** 入力欄内の直近の確定と直接入力です。入力欄や選択位置が変わったときは初期化します。 */
@ConsistentCopyVisibility
data class ScreenPredictionContext private constructor(
    private val suffixBeforeDirect: String,
    private val directTail: String,
    internal val anchor: String?,
    internal val sentenceOpening: Boolean,
    private val openingBoundary: String,
    // 履歴の保存対象外の確定から後にある、保存できる本文の UTF-16 長です。
    private val historyLength: Int?,
) {
    constructor(sentenceOpening: Boolean = false) : this("", "", null, sentenceOpening, "", null)

    /** 組の履歴に使える、直前の明示確定です。 */
    val previousWord: String? get() = anchor

    /** 明示確定後の順位付けで使う、本文の末尾です。 */
    val continuationSuffix: String get() = suffixBeforeDirect.tailCodePoints(CONTEXT_SUFFIXES)

    /** 置換後も直接入力が二語の間に残る場合は、組の履歴を作りません。 */
    fun previousWord(replacedDirectLength: Int): String? = anchor.takeIf { replacedDirectLength == directTail.length }

    fun historyPreviousWord(replacedDirectLength: Int): String? = previousWord(replacedDirectLength)?.takeIf {
        remainingHistoryLength(replacedDirectLength)?.let { length -> length >= it.length } != false
    }

    fun atOpening(replacedDirectLength: Int): Boolean =
        sentenceOpening && replacedDirectLength == directTail.length && historyLength == null

    /** 置換後も入力欄に残る本文の末尾を、入力先との照合に使います。 */
    private fun remainingTail(replacedDirectLength: Int): String =
        (suffixBeforeDirect + directTail.dropLast(replacedDirectLength)).tailCodePoints(PredictionHistoryEntry.MAX_WORD_CHARS)

    fun verificationTail(replacedDirectLength: Int): String =
        (openingBoundary + remainingTail(replacedDirectLength)).tailCodePoints(PredictionHistoryEntry.MAX_WORD_CHARS)

    fun historySuffix(replacedDirectLength: Int): String? {
        val tail = remainingTail(replacedDirectLength)
        return tail.takeLast(remainingHistoryLength(replacedDirectLength) ?: tail.length).normalizedSuffix()
    }

    private fun remainingHistoryLength(erasedLength: Int): Int? =
        historyLength?.let { (it - erasedLength).coerceAtLeast(0) }

    private fun afterHistory(eligible: Boolean, length: Int, erased: Int = 0): Int? =
        if (eligible) remainingHistoryLength(erased)?.let {
            // 照合する末尾と置換可能な直接入力はどちらもこの長さに収まります。
            it + length.coerceAtMost(PredictionHistoryEntry.MAX_WORD_CHARS * 4)
        }?.coerceAtMost(PredictionHistoryEntry.MAX_WORD_CHARS * 4) else 0

    /** 明示確定を反映します。候補で直接入力を置換する場合は、その範囲を先に取り除きます。 */
    fun afterCommit(surface: String, replacedDirectLength: Int = 0, historyEligible: Boolean = true): ScreenPredictionContext {
        require(replacedDirectLength in 0..directTail.length)
        require(replacedDirectLength == directTail.length || replacedDirectLength == 0 ||
            !Character.isLowSurrogate(directTail[directTail.length - replacedDirectLength]))
        if (surface.isEmpty()) return this
        val end = surface.indexOfLast { it in SENTENCE_ENDS }
        val currentSentence = if (end >= 0) surface.substring(end + 1) else surface
        val remaining = directTail.dropLast(replacedDirectLength)
        val learnedLength = if (historyEligible && end >= 0) null
            else afterHistory(historyEligible, surface.length, replacedDirectLength)
        if ((end >= 0 || (suffixBeforeDirect.isEmpty() && remaining.isEmpty())) &&
            currentSentence.all { it in CLOSERS }
        ) {
            val boundary = if (end >= 0) surface.substring(end) else openingBoundary + surface
            return ScreenPredictionContext("", "", null, end >= 0 || sentenceOpening,
                boundary.tailCodePoints(CONTEXT_SUFFIXES), learnedLength)
        }
        val suffix = (if (end >= 0) currentSentence else suffixBeforeDirect + remaining + currentSentence)
            .tailCodePoints(PredictionHistoryEntry.MAX_WORD_CHARS)
        return ScreenPredictionContext(suffix, "", currentSentence.takeIf(PredictionHistoryEntry::validWord),
            false, "", learnedLength)
    }

    /** 画面から直接入力したかなだけを文脈に加えます。 */
    fun afterDirectKana(text: String, historyEligible: Boolean = true): ScreenPredictionContext {
        if (text.isEmpty()) return this
        val joined = directTail + text.tailCodePoints(PredictionHistoryEntry.MAX_WORD_CHARS + CONTEXT_SUFFIXES)
        val kept = joined.tailCodePoints(PredictionHistoryEntry.MAX_WORD_CHARS)
        val dropped = joined.dropLast(kept.length)
        return ScreenPredictionContext(
            (suffixBeforeDirect + dropped).tailCodePoints(PredictionHistoryEntry.MAX_WORD_CHARS),
            kept,
            anchor.takeIf { dropped.isEmpty() },
            sentenceOpening && dropped.isEmpty(),
            openingBoundary,
            afterHistory(historyEligible, text.length),
        )
    }

    internal fun directPrefix(typed: String) =
        (directTail + typed).tailCodePoints(PredictionHistoryEntry.MAX_WORD_CHARS)

    internal fun contextKeys(erasedLength: Int = 0): List<String> {
        val tail = directTail.dropLast(erasedLength)
        val text = remainingTail(erasedLength).normalizedSuffix().orEmpty()
        if (text.isEmpty()) return emptyList()
        return buildList {
            if (tail.isEmpty() && anchor != null) add("a:" + anchor)
            for (length in 1..minOf(CONTEXT_SUFFIXES, text.codePointCount(0, text.length))) {
                add("s:" + text.tailCodePoints(length))
            }
        }
    }
}

private fun String.normalizedSuffix(): String? =
    Normalizer.normalize(this, Normalizer.Form.NFC)
        .tailCodePoints(CONTEXT_SUFFIXES).takeIf(PredictionHistoryEntry::validSuffix)

/**
 * 文脈は typed を反映する直前の状態です。変換中は表示済みの読み全体を typed に渡します。
 * 直接入力の alternativePrefixes は、文脈にまだ含まれない未消化ローマ字をかなへ展開した結果です。
 */
data class ScreenPredictionQuery(
    val context: ScreenPredictionContext,
    val typed: String = "",
    val direct: Boolean = false,
    val alternativePrefixes: List<String> = emptyList(),
    val options: PredictionOptions = PredictionOptions.EXTENDED,
    val qwerty: Boolean = false,
) {
    internal data class View(
        val prefix: String,
        val replaceLength: Int,
        val keys: List<String>,
        val directText: String? = null,
    )

    internal fun views(): List<View> {
        if (typed.length > PredictionHistoryEntry.MAX_WORD_CHARS ||
            typed.isNotEmpty() && !PredictionHistoryEntry.validWord(typed)
        ) return emptyList()
        if (typed.isEmpty()) return listOf(View(typed, 0, context.contextKeys()))
        if (!direct) return (alternativePrefixes + typed).distinct().map {
            View(it, typed.length, context.contextKeys())
        }
        val pending = alternativePrefixes.isNotEmpty()
        val tail = context.directPrefix(if (pending) "" else typed)
        // 半角の濁点・半濁点は直前のかなと同じ接尾辞に含めます。
        val suffixes = (1..minOf(DIRECT_SUFFIXES * 2, tail.codePointCount(0, tail.length)))
            .map(tail::tailCodePoints)
            .filterNot { it.first() in VOICING_MARKS }
            .take(DIRECT_SUFFIXES)
        if (pending) {
            // 仮のかなは検索だけに使い、入力先では確定済みのかなだけを置換します。
            val outputs = alternativePrefixes.filter(PredictionHistoryEntry::validWord)
            return (listOf(tail) + suffixes.asReversed()).distinct()
                .filterNot { it.isNotEmpty() && it.first() in VOICING_MARKS }
                .asSequence()
                .flatMap { suffix ->
                    val keys = context.contextKeys(suffix.length)
                    outputs.asSequence().map {
                        View((suffix + it).screenReading(), suffix.length, keys, suffix)
                    }
                }
                .distinctBy(View::prefix)
                .take(PredictionQuery.MAX_PREFIXES)
                .toList()
        }
        return (listOf(tail, typed) + suffixes)
            .filter { it.length >= typed.length && it.first() !in VOICING_MARKS }
            .distinct()
            .sortedByDescending { it.length }
            .map { View(it.screenReading(), it.length, context.contextKeys(it.length - typed.length), it) }
    }

    /** 辞書と履歴に問い合わせる読みです。0 文字の辞書検索は行いません。 */
    val prefixes: List<String> get() = views().map { it.prefix }.filter { it.isNotEmpty() }.distinct()

    /** 入力済みのかなを残す接続候補では、確定後の接尾辞だけを参照します。 */
    internal fun directContinuationView(): View? {
        if (!direct || !options.supportsDirectContinuation || alternativePrefixes.isNotEmpty() || typed.isEmpty() ||
            !typed.screenReading().all { it in 'ぁ'..'ゖ' || it in "ー\u3099\u309A" }) return null
        val keys = context.afterDirectKana(typed).contextKeys().filter { it.startsWith("s:") }
        return View("", 0, keys)
    }
}

val PredictionOptions.supportsDirectContinuation: Boolean get() = direct && vocabulary && context && continuation

/** replaceLength は入力先の UTF-16 単位数です。変換中は読み全体が対象です。 */
data class ScreenPredictionCandidate(
    val reading: String,
    val surface: String,
    val replaceLength: Int,
    val skk: PredictionCandidate? = null,
)

enum class ScreenPredictionZeroKind { OPENING, SENTENCE_OPENING, CONTEXT }

class ScreenPredictionResult internal constructor(
    items: List<ScreenPredictionCandidate>,
    val hasMore: Boolean,
    val zeroKind: ScreenPredictionZeroKind?,
) {
    val items: List<ScreenPredictionCandidate> = Collections.unmodifiableList(ArrayList(items))

    fun page(start: Int, size: Int): List<ScreenPredictionCandidate> {
        require(start in 0..items.size && size >= 0)
        return items.subList(start, start + minOf(size, items.size - start))
    }
}

private fun String.tailCodePoints(limit: Int): String {
    var start = length
    repeat(limit) {
        if (start == 0) return this
        start -= Character.charCount(codePointBefore(start))
    }
    return substring(start)
}

private fun String.screenReading(): String {
    val kana = halfwidthKana.replace(this) { Normalizer.normalize(it.value, Normalizer.Form.NFKC) }
    val normalized = Normalizer.normalize(kana, Normalizer.Form.NFC)
    return buildString(normalized.length) {
        normalized.forEach { c ->
            append(if (c in 'ァ'..'ヶ' || c in 'ヽ'..'ヿ') (c.code - 0x60).toChar() else c)
        }
    }
}
