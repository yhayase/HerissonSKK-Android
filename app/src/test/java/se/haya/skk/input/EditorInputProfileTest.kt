package se.haya.skk.input

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class EditorInputProfileTest {
    @Test fun `通常欄の文字種と学習に関する指定では初期かなを維持する`() {
        for (variation in listOf(InputType.TYPE_TEXT_VARIATION_NORMAL,
            InputType.TYPE_TEXT_VARIATION_FILTER, InputType.TYPE_TEXT_VARIATION_PERSON_NAME,
            InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT)) {
            val type = InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            assertEquals(EditorInputProfile.ORDINARY, EditorInputProfile.from(type,
                EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
        }
    }

    @Test fun `入力欄のクラスとバリエーションから初期文字種を決める`() {
        val cases = mapOf(
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL to EditorInputProfile.NUMBER,
            InputType.TYPE_CLASS_PHONE to EditorInputProfile.PHONE,
            InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE to EditorInputProfile.DATE_TIME,
            InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME to EditorInputProfile.DATE_TIME,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI to EditorInputProfile.ASCII,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS to EditorInputProfile.ASCII,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS to EditorInputProfile.ASCII,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD to EditorInputProfile.PROTECTED_TEXT,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD to EditorInputProfile.PROTECTED_TEXT,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD to EditorInputProfile.PROTECTED_TEXT,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD to EditorInputProfile.PIN,
            InputType.TYPE_NULL to EditorInputProfile.TYPE_NULL,
        )
        for ((type, profile) in cases) {
            assertEquals(profile, EditorInputProfile.from(type, 0))
            assertEquals(profile, EditorInputProfile.from(type, EditorInfo.IME_FLAG_FORCE_ASCII))
        }
        for (variation in listOf(InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS)) {
            val type = InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            assertEquals(EditorInputProfile.ASCII, EditorInputProfile.from(type, 0))
        }
        assertEquals(EditorInputProfile.ASCII,
            EditorInputProfile.from(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_FORCE_ASCII))
    }

    @Test fun `数字面と直接入力と本文保護は別々に決める`() {
        for (profile in EditorInputProfile.entries) {
            assertEquals(profile in setOf(EditorInputProfile.NUMBER, EditorInputProfile.PHONE,
                EditorInputProfile.DATE_TIME, EditorInputProfile.PIN), profile.numeric)
            assertEquals(profile != EditorInputProfile.ORDINARY, profile.direct)
            assertEquals(profile in setOf(EditorInputProfile.PROTECTED_TEXT, EditorInputProfile.PIN,
                EditorInputProfile.TYPE_NULL), profile.protectedInput)
        }
    }
}
