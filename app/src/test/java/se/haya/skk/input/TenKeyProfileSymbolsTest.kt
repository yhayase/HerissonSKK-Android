package se.haya.skk.input

import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Test

class TenKeyProfileSymbolsTest {
    @Test fun `入力欄に応じた記号と通常欄への復帰`() {
        val controller = TenKeyController()
        fun checkRow(index: Int, expected: List<String>) {
            val row = controller.rows()[index]
            assertEquals(expected, TenKeyController.Direction.entries.map { controller.output(row, it, null) })
        }
        controller.startEditorSession(InputType.TYPE_CLASS_PHONE)
        checkRow(9, listOf("-", "+", "*", "#", "/"))
        controller.startEditorSession(InputType.TYPE_CLASS_DATETIME)
        checkRow(9, listOf("-", "/", ":", "+", "*"))
        controller.startEditorSession(InputType.TYPE_CLASS_NUMBER)
        checkRow(9, listOf("-", "+", "/", "*", "="))
        controller.startEditorSession(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        checkRow(0, listOf("@", ".", "_", "-", "+"))
        checkRow(11, listOf("/", ",", ":", "?", "!"))
        assertEquals("1", controller.output(controller.rows()[0], TenKeyController.Direction.CENTER, TenKeyController.Direction.UP))
        controller.startEditorSession(InputType.TYPE_CLASS_TEXT)
        controller.cycleFace()
        checkRow(0, listOf("@", "#", "/", "&", "_"))
    }
}
