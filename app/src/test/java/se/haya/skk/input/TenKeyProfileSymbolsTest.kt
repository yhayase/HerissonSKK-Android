package se.haya.skk.input

import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Test

class TenKeyProfileSymbolsTest {
    private val controller = TenKeyController()

    private fun checkRow(index: Int, expected: List<String?>, extraUp: List<String> = emptyList()) {
        val row = controller.rows()[index]
        assertEquals(expected, TenKeyController.Direction.entries.map { controller.output(row, it, null) })
        assertEquals(extraUp, controller.extraUp(row))
        if (expected.all { it == null }) assertEquals(emptyList<String>(), row)
    }

    private fun checkNumericRows() {
        assertEquals(12, controller.rows().size)
        (1..9).forEach { checkRow(it - 1, listOf(it.toString(), null, null, null, null)) }
        checkRow(10, listOf("0", null, null, null, null))
    }

    @Test fun `数値欄は符号と小数点のフラグに従い暗証番号欄は数字のみにする`() {
        val absent = List<String?>(5) { null }
        val signed = listOf("-", null, "+", null, null)
        val decimal = listOf(".", null, null, null, null)
        val flags = listOf(
            Triple(0, absent, absent),
            Triple(InputType.TYPE_NUMBER_FLAG_SIGNED, signed, absent),
            Triple(InputType.TYPE_NUMBER_FLAG_DECIMAL, absent, decimal),
            Triple(InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL, signed, decimal),
            Triple(InputType.TYPE_NUMBER_VARIATION_PASSWORD, absent, absent),
            Triple(InputType.TYPE_NUMBER_VARIATION_PASSWORD or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL, absent, absent),
        )
        flags.forEach { (flag, left, right) ->
            controller.startEditorSession(InputType.TYPE_CLASS_NUMBER or flag)
            checkNumericRows()
            checkRow(9, left)
            checkRow(11, right)
        }
    }

    @Test fun `電話と日付と時刻の欄は用途に応じた記号を使う`() {
        controller.startEditorSession(InputType.TYPE_CLASS_PHONE)
        checkNumericRows()
        checkRow(9, listOf("-", null, "*", null, null))
        checkRow(11, listOf("+", null, "#", null, null))
        controller.startEditorSession(InputType.TYPE_CLASS_DATETIME)
        checkNumericRows()
        checkRow(9, listOf("/", null, "-", null, null))
        checkRow(11, listOf(":", null, null, null, null))
        controller.startEditorSession(InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE)
        checkNumericRows()
        checkRow(9, listOf("/", null, null, null, null))
        checkRow(11, listOf("-", null, null, null, null))
        controller.startEditorSession(InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME)
        checkNumericRows()
        checkRow(9, listOf(":", null, null, null, null))
        checkRow(11, listOf(".", null, null, null, null))
    }

    @Test fun `手動数字面では両側のキーから各方向と上方向の追加記号を選べる`() {
        controller.cycleFace()
        controller.cycleFace()
        checkNumericRows()
        checkRow(9, listOf("-", "(", "+", ")", null), listOf("/", "="))
        checkRow(11, listOf(".", "*", ",", "#", null), listOf(":", "%"))
        controller.startEditorSession(InputType.TYPE_CLASS_PHONE)
        controller.startEditorSession(InputType.TYPE_CLASS_TEXT)
        checkRow(9, listOf("-", "(", "+", ")", null), listOf("/", "="))
        checkRow(11, listOf(".", "*", ",", "#", null), listOf(":", "%"))
        controller.startEditorSession(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        controller.cycleFace()
        checkRow(9, listOf("-", "(", "+", ")", null), listOf("/", "="))
        checkRow(11, listOf(".", "*", ",", "#", null), listOf(":", "%"))
    }

    @Test fun `ASCII入力欄の記号と通常欄への復帰`() {
        controller.startEditorSession(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        checkRow(0, listOf("@", ".", "_", "-", "+"))
        checkRow(11, listOf("/", ",", ":", "?", "!"))
        assertEquals("1", controller.output(controller.rows()[0], TenKeyController.Direction.CENTER, TenKeyController.Direction.UP))
        controller.startEditorSession(InputType.TYPE_CLASS_TEXT)
        controller.cycleFace()
        checkRow(0, listOf("@", "#", "/", "&", "_"))
    }
}
