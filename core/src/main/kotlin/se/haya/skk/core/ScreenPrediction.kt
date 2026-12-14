package se.haya.skk.core

import java.text.Normalizer
import java.util.Collections

private const val DIRECT_SUFFIXES = 4
private const val CONTEXT_SUFFIXES = 3
private const val SENTENCE_ENDS = "。！？!?．｡."
private const val CLOSERS = "」』）】〉》〕”’"
private const val VOICING_MARKS = "ﾞﾟ\u3099\u309A"
private val halfwidthKana = Regex("[ｦ-ﾟ]+")

/** 入力欄内の直近の確定と直接入力です。入力欄や選択位置が変わったときは初期化します。 */
@ConsistentCopyVisibility
data class ScreenPredictionContext private constructor(
    private val suffixBeforeDirect: String,
    private val directTail: String,
    internal val anchor: String?,
    internal val sentenceOpening: Boolean,
) {
    constructor() : this("", "", null, false)

    /** 組の履歴に使える、直前の明示確定です。 */
    val previousWord: String? get() = anchor

    /** 明示確定後の順位付けで使う、本文の末尾です。 */
    val continuationSuffix: String get() = suffixBeforeDirect

    /** 置換後も直接入力が二語の間に残る場合は、組の履歴を作りません。 */
    fun previousWord(replacedDirectLength: Int): String? = anchor.takeIf { replacedDirectLength == directTail.length }

    /** 明示確定を反映します。候補で直接入力を置換する場合は、その範囲を先に取り除きます。 */
    fun afterCommit(surface: String, replacedDirectLength: Int = 0): ScreenPredictionContext {
        require(replacedDirectLength in 0..directTail.length)
        require(replacedDirectLength == directTail.length || replacedDirectLength == 0 ||
            !Character.isLowSurrogate(directTail[directTail.length - replacedDirectLength]))
        if (surface.isEmpty()) return this
        val end = surface.indexOfLast { it in SENTENCE_ENDS }
        val currentSentence = if (end >= 0) surface.substring(end + 1) else surface
        val remaining = directTail.dropLast(replacedDirectLength)
        if ((end >= 0 || (suffixBeforeDirect.isEmpty() && remaining.isEmpty())) &&
            currentSentence.all { it in CLOSERS }
        ) {
            return ScreenPredictionContext("", "", null, end >= 0 || sentenceOpening)
        }
        val tail = currentSentence.tailCodePoints(CONTEXT_SUFFIXES)
        val suffix = if (end >= 0 || tail.codePointCount(0, tail.length) == CONTEXT_SUFFIXES) tail
            else (suffixBeforeDirect + remaining + tail).tailCodePoints(CONTEXT_SUFFIXES)
        return ScreenPredictionContext(suffix, "", currentSentence.takeIf(PredictionHistoryEntry::validWord), false)
    }

    /** 画面から直接入力したかなだけを文脈に加えます。 */
    fun afterDirectKana(text: String): ScreenPredictionContext {
        if (text.isEmpty()) return this
        val joined = directTail + text.tailCodePoints(PredictionHistoryEntry.MAX_WORD_CHARS + CONTEXT_SUFFIXES)
        val kept = joined.tailCodePoints(PredictionHistoryEntry.MAX_WORD_CHARS)
        val dropped = joined.dropLast(kept.length)
        return ScreenPredictionContext(
            (suffixBeforeDirect + dropped).tailCodePoints(CONTEXT_SUFFIXES),
            kept,
            anchor.takeIf { dropped.isEmpty() },
            sentenceOpening,
        )
    }

    internal fun directPrefix(typed: String) =
        (directTail + typed).tailCodePoints(PredictionHistoryEntry.MAX_WORD_CHARS)

    internal fun contextKeys(erasedLength: Int = 0): List<String> {
        val tail = directTail.dropLast(erasedLength)
        val text = suffixBeforeDirect + tail.tailCodePoints(CONTEXT_SUFFIXES)
        if (text.isEmpty()) return emptyList()
        return buildList {
            if (tail.isEmpty() && anchor != null) add("a:" + anchor)
            for (length in 1..minOf(CONTEXT_SUFFIXES, text.codePointCount(0, text.length))) {
                add("s:" + text.tailCodePoints(length))
            }
        }
    }
}

/** 文脈は typed を反映する直前の状態です。変換中は表示済みの読み全体を typed に渡します。 */
data class ScreenPredictionQuery(
    val context: ScreenPredictionContext,
    val typed: String = "",
    val direct: Boolean = false,
    val alternativePrefixes: List<String> = emptyList(),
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
        val tail = context.directPrefix(typed)
        // 半角の濁点・半濁点は直前のかなと同じ接尾辞に含めます。
        val suffixes = (1..minOf(DIRECT_SUFFIXES * 2, tail.codePointCount(0, tail.length)))
            .map(tail::tailCodePoints)
            .filterNot { it.first() in VOICING_MARKS }
            .take(DIRECT_SUFFIXES)
        return (listOf(tail, typed) + suffixes)
            .filter { it.length >= typed.length && it.first() !in VOICING_MARKS }
            .distinct()
            .sortedByDescending { it.length }
            .map { View(it.screenReading(), it.length, context.contextKeys(it.length - typed.length), it) }
    }

    /** 辞書と履歴に問い合わせる読みです。0 文字の辞書検索は行いません。 */
    val prefixes: List<String> get() = views().map { it.prefix }.filter { it.isNotEmpty() }.distinct()
}

/** replaceLength は入力先の UTF-16 単位数です。変換中は読み全体が対象です。 */
data class ScreenPredictionCandidate(
    val reading: String,
    val surface: String,
    val replaceLength: Int,
    val skk: PredictionCandidate? = null,
)

enum class ScreenPredictionZeroKind { OPENING, SENTENCE_OPENING, CONTEXT }

/** 先頭ページにある最大の文頭頻度または文脈一致の強さです。 */
data class ScreenPredictionZeroEvidence(val kind: ScreenPredictionZeroKind, val strength: Double)

class ScreenPredictionResult internal constructor(
    items: List<ScreenPredictionCandidate>,
    val hasMore: Boolean,
    val zeroEvidence: ScreenPredictionZeroEvidence?,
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
