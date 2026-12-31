package se.haya.skk

import android.text.Selection
import android.view.View
import android.view.inputmethod.BaseInputConnection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.InputMode
import se.haya.skk.input.EditorSession
import se.haya.skk.core.PredictionSearchFailure
import se.haya.skk.core.dictionary.CompositeSkkDictionary
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.dictionary.SkkDictionarySource
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class TouchReadingCapabilityTest {
    private fun session(protected: Boolean = false): EditorSession {
        val connection = BaseInputConnection(View(RuntimeEnvironment.getApplication()), true)
        Selection.setSelection(connection.editable, 0)
        return EditorSession(1, connection, protected, !protected, 0, 0,
            BasicSkkDictionary { query -> if (query.readingKey == "かな") listOf(DictionaryCandidate("仮名")) else emptyList() },
            registrationSaver = { _, _ -> })
    }

    @Test fun `読みと候補だけで読み確定を利用でき通常入力と保護入力では利用できない`() {
        assertFalse(touchReadingConversionAvailable(null))
        assertNull(touchReadingConversionTarget(null))
        val current = session()
        assertFalse(touchReadingConversionAvailable(current))
        assertNull(touchReadingConversionTarget(current))
        current.handleTouch(BasicSkkAction.StartTouchReading())
        assertTrue(touchReadingConversionAvailable(current))
        assertNull(touchReadingConversionTarget(current))
        current.handleTouch(BasicSkkAction.TouchText("かな"))
        assertEquals(InputMode.KATAKANA, touchReadingConversionTarget(current))
        current.handleTouchSpaceOrConvert()
        assertNotNull(current.view.candidate)
        assertTrue(touchReadingConversionAvailable(current))
        assertEquals(InputMode.KATAKANA, touchReadingConversionTarget(current))
        current.handleTouchPrimary()
        assertFalse(touchReadingConversionAvailable(current))
        assertNull(touchReadingConversionTarget(current))
        val protected = session(protected = true)
        protected.engine.dispatch(BasicSkkAction.StartTouchReading())
        protected.engine.dispatch(BasicSkkAction.TouchText("かな"))
        assertEquals(InputMode.KATAKANA, protected.engine.state.touchReadingConversionTarget)
        assertFalse(touchReadingConversionAvailable(protected))
        assertNull(touchReadingConversionTarget(protected))
        current.close()
        assertFalse(touchReadingConversionAvailable(current))
        assertNull(touchReadingConversionTarget(current))
    }

    @Test fun `登録中は内側の読みがある時だけ読み確定を利用できる`() {
        val current = session()
        current.handleTouch(BasicSkkAction.StartTouchReading())
        current.handleTouch(BasicSkkAction.TouchText("みち"))
        current.handleTouchSpaceOrConvert()
        assertNotNull(current.view.registration)
        assertFalse(touchReadingConversionAvailable(current))
        assertNull(touchReadingConversionTarget(current))
        current.handleTouch(BasicSkkAction.StartTouchReading(InputMode.KATAKANA))
        current.handleTouch(BasicSkkAction.TouchText("かな"))
        assertTrue(touchReadingConversionAvailable(current))
        assertEquals(InputMode.HIRAGANA, touchReadingConversionTarget(current))
        current.handleTouchSpaceOrConvert()
        assertNotNull(current.view.registration!!.innerCandidate)
        assertTrue(touchReadingConversionAvailable(current))
        assertEquals(InputMode.HIRAGANA, touchReadingConversionTarget(current))
        current.handleTouchPrimary()
        assertFalse(touchReadingConversionAvailable(current))
        assertTrue(current.saveRegistration(current.view.registration!!))
        assertTrue(current.view.registration!!.saving)
        assertFalse(touchReadingConversionAvailable(current))
        assertNull(touchReadingConversionTarget(current))
        assertFalse(touchPrimaryActionAvailable(current))
    }

    @Test fun `候補削除の確認中と保存中は文字種変換を表示しない`() {
        val connection = BaseInputConnection(View(RuntimeEnvironment.getApplication()), true)
        Selection.setSelection(connection.editable, 0)
        val dictionary = CompositeSkkDictionary(
            SkkDictionarySource("personal", 0, emptyList()),
            listOf(SkkDictionarySource("system", 1, SkkDictionaryCodec.parseText("かな /仮名/").entries)),
        )
        val current = EditorSession(1, connection, false, true, 0, 0, dictionary,
            candidateDeleter = { _, _ -> })
        current.handleTouch(BasicSkkAction.TouchText("かな", boundary = true))
        current.handleTouchSpaceOrConvert()
        assertEquals(InputMode.KATAKANA, touchReadingConversionTarget(current))
        current.handleTouch(BasicSkkAction.DeleteCandidate)
        assertEquals(false, current.view.deletion?.saving)
        assertNull(touchReadingConversionTarget(current))
        current.handle(BasicSkkAction.Text("y"))
        assertEquals(true, current.view.deletion?.saving)
        assertNull(touchReadingConversionTarget(current))
    }

    @Test fun `予測の待機中と未対応でも画面確定は有効で読みを変えず確定できる`() {
        for (pending in listOf(false, true)) {
            val connection = BaseInputConnection(View(RuntimeEnvironment.getApplication()), true)
            Selection.setSelection(connection.editable, 0)
            val direct = Executor { it.run() }
            val current = EditorSession(1, connection, false, true, 0, 0,
                BasicSkkDictionary { emptyList() }, callbackExecutor = direct,
                dictionaryExecutor = if (pending) Executor { } else direct)
            current.setTouchCandidatePresentation(true)
            current.handleTouch(BasicSkkAction.TouchText("か", boundary = true))
            assertEquals(if (pending) PredictionSearchFailure.PENDING else PredictionSearchFailure.UNSUPPORTED,
                current.view.prediction?.failure)
            assertTrue(touchPrimaryActionAvailable(current))
            assertTrue(current.handleTouchPrimary())
            assertEquals("か", connection.editable.toString())
            assertEquals(se.haya.skk.core.InputPhase.IDLE, current.engine.state.phase)
        }
    }

    @Test fun `画面確定は保護入力でも使え終了または失敗したセッションでは使えない`() {
        assertFalse(touchPrimaryActionAvailable(null))
        val current = session(protected = true)
        assertTrue(touchPrimaryActionAvailable(current))
        current.close()
        assertFalse(touchPrimaryActionAvailable(current))
        val rejected = object : BaseInputConnection(View(RuntimeEnvironment.getApplication()), true) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int) = false
        }
        val failed = EditorSession(1, rejected, false, true, 0, 0, BasicSkkDictionary { emptyList() })
        failed.handleTouch(BasicSkkAction.TouchText("か"))
        assertTrue(failed.failed)
        assertNull(touchReadingConversionTarget(failed))
        assertFalse(touchPrimaryActionAvailable(failed))
    }
}
