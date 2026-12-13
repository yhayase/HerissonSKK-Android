package se.haya.skk.testeditor

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.EditText
import java.util.concurrent.atomic.AtomicInteger

/** 構成変更時も同じ入力欄を保持し、IME のビュー再生成だけを検証する入力先です。 */
class StableEditorActivity : Activity() {
    lateinit var editor: EditText
        private set
    var inputConnectionStarts = 0
        private set
    internal enum class EditorRequest { SNAPSHOT, FINISH_COMPOSITION }
    internal var onEditorRequest: ((EditorRequest) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        editor = newEditor().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            hint = "構成変更をまたぐ入力欄"
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        }
        setContentView(editor)
        applySystemInsets()
        editor.requestFocus()
    }

    internal fun newEditor(): EditText = object : EditText(this), InputTestActivity.EditorConnectionEvents,
        InputTestActivity.ImeConnectionProbe {
        private val currentSerial = AtomicInteger()
        private val monitoredSerial = AtomicInteger()
        override val inputConnectionSerial: Int get() = currentSerial.get()
        override val imeConnectionReady: Boolean
            get() = currentSerial.get().let { it > 0 && monitoredSerial.get() == it }
        override var onEditorConnectionChanged: (() -> Unit)? = null

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val base = super.onCreateInputConnection(outAttrs) ?: return null
            val serial = currentSerial.incrementAndGet()
            inputConnectionStarts++
            onEditorConnectionChanged?.invoke()
            return object : InputConnectionWrapper(base, false) {
                private fun recordCursorMonitor(mode: Int) {
                    if (mode != 0 && currentSerial.get() == serial) {
                        monitoredSerial.set(serial)
                        onEditorConnectionChanged?.invoke()
                    }
                }

                override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean =
                    super.requestCursorUpdates(cursorUpdateMode).also { recordCursorMonitor(cursorUpdateMode) }

                @android.annotation.TargetApi(33)
                override fun requestCursorUpdates(cursorUpdateMode: Int, cursorUpdateFilter: Int): Boolean =
                    super.requestCursorUpdates(cursorUpdateMode, cursorUpdateFilter).also {
                        recordCursorMonitor(cursorUpdateMode)
                    }

                override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? =
                    super.getExtractedText(request, flags).also { onEditorRequest?.invoke(EditorRequest.SNAPSHOT) }

                override fun finishComposingText(): Boolean =
                    super.finishComposingText().also { onEditorRequest?.invoke(EditorRequest.FINISH_COMPOSITION) }
            }
        }

        override fun onFocusChanged(focused: Boolean, direction: Int, previous: Rect?) {
            super.onFocusChanged(focused, direction, previous)
            onEditorConnectionChanged?.invoke()
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            onEditorConnectionChanged?.invoke()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        (editor as InputTestActivity.EditorConnectionEvents).onEditorConnectionChanged?.invoke()
    }
}
