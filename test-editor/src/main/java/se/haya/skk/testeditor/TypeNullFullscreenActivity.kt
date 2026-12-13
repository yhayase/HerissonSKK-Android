package se.haya.skk.testeditor

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/** TYPE_NULL の入力接続を返す、全画面の非テキスト入力先です。 */
class TypeNullFullscreenActivity : Activity() {
    lateinit var input: View
        private set
    var inputConnectionStarts = 0
        private set
    val inputConnectionCreated: Boolean get() = inputConnectionStarts > 0
    var createdInputType = Int.MIN_VALUE
        private set
    internal var onInputConnectionChanged: (() -> Unit)? = null
    private var editableInput = false

    fun switchToEditableInput() {
        editableInput = true
        input.context.getSystemService(android.view.inputmethod.InputMethodManager::class.java).restartInput(input)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        input = object : View(this) {
            init {
                isFocusable = true
                isFocusableInTouchMode = true
            }

            override fun onCheckIsTextEditor(): Boolean = true

            override fun onFocusChanged(focused: Boolean, direction: Int, previous: android.graphics.Rect?) {
                super.onFocusChanged(focused, direction, previous)
                onInputConnectionChanged?.invoke()
            }

            override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
                inputConnectionStarts++
                outAttrs.inputType = if (editableInput) InputType.TYPE_CLASS_TEXT else InputType.TYPE_NULL
                createdInputType = outAttrs.inputType
                outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE
                return BaseInputConnection(this, editableInput).also { onInputConnectionChanged?.invoke() }
            }
        }
        setContentView(input)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 横向きのウィンドウにフォーカスが移った時点で、入力接続の対象を選びます。
        if (hasFocus) input.requestFocus()
        onInputConnectionChanged?.invoke()
    }
}
