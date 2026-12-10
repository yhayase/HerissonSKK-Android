package se.haya.skk

import android.os.SystemClock
import android.text.Editable
import android.text.Selection
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.input.EditorSession
import se.haya.skk.input.TouchKeyboardCommand
import se.haya.skk.settings.CustomizationSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PhysicalKeyServiceTest {
    @Test fun `配送が遅れた押下と同じ長押しは入力先へ渡し次の押下で変換を再開する`() =
        withEditor { service, connection ->
            val m = key(KeyEvent.KEYCODE_M)
            assertTrue(service.onKeyDown(m.keyCode, m))
            assertTrue(service.onKeyUp(m.keyCode, KeyEvent.changeAction(m, KeyEvent.ACTION_UP)))

            val oldI = key(KeyEvent.KEYCODE_I)
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
            // 入力先の既定処理だけが i を挿入し、選択通知はまだ届いていません。
            val text = requireNotNull(connection.editable)
            text.insert(1, "i")
            Selection.setSelection(text, 2)
            assertFalse(service.onKeyDown(oldI.keyCode, oldI))
            assertEquals("mi", text.toString())
            assertEquals(0, BaseInputConnection.getComposingSpanStart(text))

            val repeatI = key(oldI.keyCode, downTime = oldI.downTime, repeat = 1)
            assertFalse(service.onKeyDown(repeatI.keyCode, repeatI))
            assertFalse(service.onKeyUp(oldI.keyCode, KeyEvent.changeAction(oldI, KeyEvent.ACTION_UP)))
            assertEquals("mi", text.toString())

            val newI = key(KeyEvent.KEYCODE_I)
            assertTrue(service.onKeyDown(newI.keyCode, newI))
            assertTrue(service.onKeyUp(newI.keyCode, KeyEvent.changeAction(newI, KeyEvent.ACTION_UP)))
            assertEquals("miい", text.toString())
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(text))
        }

    @Test fun `処理済みの押下は各反復の時刻を使い解放まで保持する`() = withEditor { service, connection ->
        val a = key(KeyEvent.KEYCODE_A)
        assertTrue(service.onKeyDown(a.keyCode, a))
        val expiredRepeat = key(a.keyCode, downTime = a.downTime, repeat = 1)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))

        assertFalse(service.onKeyDown(a.keyCode, expiredRepeat))
        assertEquals("あ", connection.editable.toString())
        val freshRepeat = key(a.keyCode, downTime = a.downTime, repeat = 2)
        assertTrue(service.onKeyDown(a.keyCode, freshRepeat))
        assertTrue(service.onKeyUp(a.keyCode, KeyEvent.changeAction(freshRepeat, KeyEvent.ACTION_UP)))
        assertEquals("ああ", connection.editable.toString())
    }

    @Test fun `引用待ちで遅れて届いたキーは一度だけ引用待ちを使う`() = withEditor { service, connection ->
        val prefix = key(KeyEvent.KEYCODE_Q, meta = KeyEvent.META_CTRL_ON)
        assertTrue(service.onKeyDown(prefix.keyCode, prefix))
        assertTrue(service.onKeyUp(prefix.keyCode, KeyEvent.changeAction(prefix, KeyEvent.ACTION_UP)))

        val quoted = key(KeyEvent.KEYCODE_I)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
        assertFalse(service.onKeyDown(quoted.keyCode, quoted))
        assertFalse(service.onKeyUp(quoted.keyCode, KeyEvent.changeAction(quoted, KeyEvent.ACTION_UP)))
        assertEquals("", connection.editable.toString())

        val plain = key(KeyEvent.KEYCODE_I)
        assertTrue(service.onKeyDown(plain.keyCode, plain))
        assertEquals("い", connection.editable.toString())
    }

    @Test fun `遅れた修飾キーは合成中の読みを終わらせない`() = withEditor { service, connection ->
        val m = key(KeyEvent.KEYCODE_M)
        assertTrue(service.onKeyDown(m.keyCode, m))
        val shift = key(KeyEvent.KEYCODE_SHIFT_LEFT)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
        assertFalse(service.onKeyDown(shift.keyCode, shift))
        assertFalse(service.onKeyUp(shift.keyCode, KeyEvent.changeAction(shift, KeyEvent.ACTION_UP)))

        val i = key(KeyEvent.KEYCODE_I)
        assertTrue(service.onKeyDown(i.keyCode, i))
        assertEquals("み", connection.editable.toString())
    }

    @Test fun `期限超過後の次の入力は入力先が動かしたカーソルに適用する`() =
        withEditor { service, connection ->
            val m = key(KeyEvent.KEYCODE_M)
            assertTrue(service.onKeyDown(m.keyCode, m))
            val i = key(KeyEvent.KEYCODE_I)
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
            val text = requireNotNull(connection.editable)
            text.insert(1, "i")
            Selection.setSelection(text, 0)
            assertFalse(service.onKeyDown(i.keyCode, i))

            val a = key(KeyEvent.KEYCODE_A)
            assertTrue(service.onKeyDown(a.keyCode, a))
            assertEquals("あmi", text.toString())
            assertEquals(1, Selection.getSelectionStart(text))
        }

    @Test fun `期限超過後の画面キーは入力先が挿入した文字の後に適用する`() =
        withEditor { service, connection ->
            val text = passExpiredI(service, connection)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onTouchCommand",
                ReflectionHelpers.ClassParameter.from(TouchKeyboardCommand::class.java,
                    TouchKeyboardCommand.Skk(BasicSkkAction.Text("a"))))

            assertEquals("miあ", text.toString())
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(text))
        }

    @Test fun `期限超過後に別の物理機器から入力してもカーソルの期待位置を保つ`() =
        withEditor { service, connection ->
            val text = passExpiredI(service, connection)
            val a = key(KeyEvent.KEYCODE_A)
            assertTrue(service.onKeyDown(a.keyCode, a))

            val current = ReflectionHelpers.getField<EditorSession>(service, "session")
            assertEquals("miあ", text.toString())
            assertEquals(3 to 3, current.expectedCursorSelection)
        }

    private fun passExpiredI(service: SkkInputMethodService, connection: BaseInputConnection): Editable {
        val m = key(KeyEvent.KEYCODE_M, deviceId = 1)
        assertTrue(service.onKeyDown(m.keyCode, m))
        val i = key(KeyEvent.KEYCODE_I, deviceId = 1)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
        val text = requireNotNull(connection.editable)
        text.insert(1, "i")
        Selection.setSelection(text, 2)
        assertFalse(service.onKeyDown(i.keyCode, i))
        return text
    }

    private fun withEditor(block: (SkkInputMethodService, BaseInputConnection) -> Unit) {
        val controller = Robolectric.buildService(SkkInputMethodService::class.java).create()
        val service = controller.get()
        val connection = object : BaseInputConnection(View(RuntimeEnvironment.getApplication()), true) {
            override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) = ExtractedText().apply {
                text = editable.toString()
                selectionStart = Selection.getSelectionStart(editable)
                selectionEnd = Selection.getSelectionEnd(editable)
                partialStartOffset = -1
            }
        }
        Selection.setSelection(connection.editable, 0)
        try {
            ReflectionHelpers.setField(service, "session",
                EditorSession(0, connection, false, false, 0, 0))
            ReflectionHelpers.setField(service, "sessionCustomization", CustomizationSettings(0, emacsEnabled = true))
            block(service, connection)
        } finally {
            controller.destroy()
        }
    }

    private fun key(code: Int, downTime: Long = SystemClock.uptimeMillis(), repeat: Int = 0, meta: Int = 0,
                    deviceId: Int = KeyCharacterMap.VIRTUAL_KEYBOARD) =
        KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, code, repeat, meta, deviceId, 0)
}
