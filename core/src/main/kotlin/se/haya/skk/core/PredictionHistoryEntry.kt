package se.haya.skk.core

import java.text.Normalizer
import se.haya.skk.core.romaji.KanaTransforms

/** 単語、直前語との組、末尾との組、文頭を別々に集計します。 */
data class PredictionHistoryEntry(
    val reading: String,
    val surface: String,
    val previousWord: String? = null,
    val count: Int = 1,
    val lastUsedSequence: Long = 0,
    val katakana: Boolean = false,
    val suffix: String? = null,
    val opening: Boolean = false,
) {
    fun isValid(): Boolean =
        count > 0 && lastUsedSequence >= 0 && validWord(reading) && validWord(surface) &&
            (previousWord == null || validWord(previousWord)) &&
            (suffix == null || (previousWord == null && validSuffix(suffix))) &&
            (!opening || (previousWord == null && suffix == null)) &&
            (!katakana || (previousWord == null && suffix == null && !opening && reading.any { it in 'ぁ'..'ゖ' } &&
                surface == KanaTransforms.hiraganaToKatakana(reading)))

    companion object {
        const val MAX_ENTRIES = 16_384
        const val MAX_WORD_CHARS = 128
        const val MAX_SUFFIX_CODE_POINTS = 3

        fun validWord(value: String): Boolean =
            value.length in 1..MAX_WORD_CHARS && value.none { it.isWhitespace() || it.isISOControl() } &&
                value.codePoints().noneMatch { it in 0xD800..0xDFFF }

        fun validSuffix(value: String): Boolean =
            value.codePointCount(0, value.length) in 1..MAX_SUFFIX_CODE_POINTS &&
                validWord(value) && Normalizer.isNormalized(value, Normalizer.Form.NFC)
    }
}
