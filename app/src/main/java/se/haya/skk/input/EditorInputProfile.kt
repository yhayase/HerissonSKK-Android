package se.haya.skk.input

import android.text.InputType
import android.view.inputmethod.EditorInfo

/** 入力欄の属性から初期文字種と保護の要否を決めます。 */
internal enum class EditorInputProfile(
    val numeric: Boolean,
    val direct: Boolean,
    val protectedInput: Boolean,
) {
    ORDINARY(false, false, false),
    NUMBER(true, true, false),
    PHONE(true, true, false),
    DATE_TIME(true, true, false),
    ASCII(false, true, false),
    PROTECTED_TEXT(false, true, true),
    PIN(true, true, true),
    TYPE_NULL(false, true, true);

    companion object {
        fun from(inputType: Int, imeOptions: Int): EditorInputProfile {
            if (inputType == InputType.TYPE_NULL) return TYPE_NULL
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            return when (inputType and InputType.TYPE_MASK_CLASS) {
                InputType.TYPE_CLASS_NUMBER -> if (variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) PIN else NUMBER
                InputType.TYPE_CLASS_PHONE -> PHONE
                InputType.TYPE_CLASS_DATETIME -> DATE_TIME
                InputType.TYPE_CLASS_TEXT -> when (variation) {
                    InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> PROTECTED_TEXT
                    InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                    InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                    InputType.TYPE_TEXT_VARIATION_URI -> ASCII
                    else -> if (imeOptions and EditorInfo.IME_FLAG_FORCE_ASCII != 0) ASCII else ORDINARY
                }
                else -> if (imeOptions and EditorInfo.IME_FLAG_FORCE_ASCII != 0) ASCII else ORDINARY
            }
        }
    }
}
