package se.haya.skk.testeditor

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText

/** 構成変更時も同じ入力欄を保持し、IME のビュー再生成だけを検証する入力先です。 */
class StableEditorActivity : Activity() {
    lateinit var editor: EditText
        private set
    var inputConnectionStarts = 0
        private set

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

    internal fun newEditor(): EditText = object : EditText(this), InputTestActivity.EditorConnectionEvents {
        override var onEditorConnectionChanged: (() -> Unit)? = null

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? =
            super.onCreateInputConnection(outAttrs)?.also {
                inputConnectionStarts++
                onEditorConnectionChanged?.invoke()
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
