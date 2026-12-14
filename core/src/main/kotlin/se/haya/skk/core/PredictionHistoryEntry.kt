package se.haya.skk.core

import se.haya.skk.core.romaji.KanaTransforms

/** 単語と直前の一語との組を別々に集計します。候補を生成できるのは q 確定の単語だけです。 */
data class PredictionHistoryEntry(
    val reading: String,
    val surface: String,
    val previousWord: String? = null,
    val count: Int = 1,
    val lastUsedSequence: Long = 0,
    val katakana: Boolean = false,
) {
    fun isValid(): Boolean =
        count > 0 && lastUsedSequence >= 0 && validWord(reading) && validWord(surface) &&
            (previousWord == null || validWord(previousWord)) &&
            (!katakana || (previousWord == null && reading.any { it in 'ぁ'..'ゖ' } &&
                surface == KanaTransforms.hiraganaToKatakana(reading)))

    companion object {
        const val MAX_ENTRIES = 4096
        const val MAX_WORD_CHARS = 128

        fun validWord(value: String): Boolean =
            value.length in 1..MAX_WORD_CHARS && value.none { it.isWhitespace() || it.isISOControl() } &&
                value.codePoints().noneMatch { it in 0xD800..0xDFFF }
    }
}
