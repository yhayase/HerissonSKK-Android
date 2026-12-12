package se.haya.skk.testeditor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.SpanWatcher
import android.text.Spannable
import android.text.Spanned
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.waitForStable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 入力先の変化を受けてメインスレッドで条件を評価します。本文が変わらない選択や確定も観測します。 */
internal fun awaitEditorState(
    view: TextView,
    timeoutMs: Long,
    vararg otherViews: TextView,
    action: () -> Unit = {},
    condition: () -> Boolean,
): Boolean {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val main = Handler(Looper.getMainLooper())
    val reached = CompletableFuture<Unit>()
    var actionFinished = false
    val check = object : Runnable {
        override fun run() {
            if (!actionFinished || reached.isDone) return
            try {
                if (condition()) reached.complete(Unit)
                // IME の有効化と Insets は本文やフォーカスを変えずに完了する場合があります。
                else main.postDelayed(this, 100)
            } catch (failure: Throwable) {
                reached.completeExceptionally(failure)
            }
        }
    }
    val scheduleCheck = {
        // 同じ編集処理内の本文とスパンが揃ってから状態を読み取ります。
        main.removeCallbacks(check)
        main.post(check)
        Unit
    }
    val observers = (listOf(view) + otherViews).map { EditorStateObserver(it, scheduleCheck) }
    try {
        instrumentation.runOnMainSync { observers.forEach { it.start() } }
        action()
        instrumentation.runOnMainSync {
            actionFinished = true
            check.run()
        }
        return try {
            reached.get(timeoutMs, TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            false
        }
    } finally {
        instrumentation.runOnMainSync {
            observers.forEach { it.stop() }
            main.removeCallbacks(check)
        }
    }
}

internal fun awaitEditorText(view: TextView, expected: String, timeoutMs: Long, action: () -> Unit = {}) =
    expectEditorState(view, timeoutMs, "入力欄の本文", "本文=「$expected」", action = action) {
        view.text.toString() == expected
    }

internal fun expectEditorState(
    view: TextView,
    timeoutMs: Long,
    step: String,
    expected: String,
    vararg otherViews: TextView,
    action: () -> Unit = {},
    condition: () -> Boolean,
) {
    val started = SystemClock.elapsedRealtime()
    var last = "未観測"
    val reached = awaitEditorState(view, timeoutMs, *otherViews, action = action) {
        val matches = condition()
        if (!matches) last = (listOf(view) + otherViews).joinToString { it.editorObservation() }
        matches
    }
    if (!reached) throw AssertionError(stepTimeout(step, expected, last, started, timeoutMs))
}

internal fun awaitEditorReady(
    editor: EditText,
    timeoutMs: Long,
    action: () -> Unit = {},
) = expectEditorState(
    editor, timeoutMs, "入力接続の準備", "欄と窓にフォーカスがあり、作成済みの接続で IME が入力を受け付ける",
    action = action,
) {
    val manager = editor.context.getSystemService(InputMethodManager::class.java)
    val connection = editor as? InputTestActivity.EditorConnectionEvents
    editor.isAttachedToWindow && editor.hasFocus() && editor.hasWindowFocus() &&
        manager.isActive(editor) && manager.isAcceptingText &&
        (connection == null || connection.inputConnectionSerial > 0)
}

internal fun awaitStablePhysicalEditor(editor: EditText, timeoutMs: Long, focus: () -> Unit = {}) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val device = UiDevice.getInstance(instrumentation)
    val started = SystemClock.elapsedRealtime()
    fun remaining() = (timeoutMs - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(1)
    awaitEditorReady(editor, remaining(), action = focus)
    // Android 11 は入力接続を作った後にも初回の窓構成を配信します。物理入力の前に表示も同期します。
    val field = device.wait(Until.findObject(By.pkg(editor.context.packageName)
        .clazz(EditText::class.java).focused(true)), remaining())
    val stable = field?.waitForStable(stableTimeoutMs = remaining(), stableIntervalMs = 250,
        requireStableScreenshot = false)
    if (stable == null || stable.isTimeout) {
        throw AssertionError(stepTimeout("物理候補の入力先表示", "フォーカス付きの入力欄が画面に現れ配置が安定する",
            "入力欄=${field != null}、窓=${instrumentation.awaitUiAutomation().windowObservation()}", started, timeoutMs))
    }
    awaitEditorReady(editor, remaining())
}

internal fun awaitPhysicalEditorReady(editor: EditText, timeoutMs: Long, focus: () -> Unit) {
    awaitStablePhysicalEditor(editor, timeoutMs, focus)
    val selectedIme = android.provider.Settings.Secure.getString(
        editor.context.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD,
    )
    org.junit.Assert.assertEquals("物理入力を受け取る IME", "se.haya.skk/.SkkInputMethodService", selectedIme)
    // 初回のフォーカス移動中は旧接続へ監視要求が届くことがあります。
    // 入力先が決まった後で試験用の接続を一度作り、打鍵前にその接続への要求を確認します。
    restartEditorConnection(editor, timeoutMs)
    val probe = editor as InputTestActivity.ImeConnectionProbe
    val manager = editor.context.getSystemService(InputMethodManager::class.java)
    expectEditorState(editor, timeoutMs, "SKK の入力セッション",
        "現在フォーカスしている欄の接続で SKK が座標監視を要求") {
        probe.imeConnectionReady && editor.hasFocus() && editor.hasWindowFocus() &&
            manager.isActive(editor) && manager.isAcceptingText
    }
}

internal fun restartEditorConnection(editor: EditText, timeoutMs: Long) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val probe = editor as InputTestActivity.EditorConnectionEvents
    val manager = editor.context.getSystemService(InputMethodManager::class.java)
    val before = probe.inputConnectionSerial
    expectEditorState(editor, timeoutMs, "入力接続の再開", "接続番号が $before を超え、新しい接続が有効",
        action = { instrumentation.runOnMainSync { manager.restartInput(editor) } }) {
        probe.inputConnectionSerial > before && manager.isActive(editor) && manager.isAcceptingText
    }
}

internal fun TextView.editorObservation(): String {
    val editable = text as? Spannable
    val composingStart = editable?.let(BaseInputConnection::getComposingSpanStart) ?: -1
    val composingEnd = editable?.let(BaseInputConnection::getComposingSpanEnd) ?: -1
    val last = "本文=「$text」、選択=$selectionStart:$selectionEnd、" +
        "未確定=$composingStart:$composingEnd、" +
        "欄フォーカス=${hasFocus()}、窓フォーカス=${hasWindowFocus()}、接続=${isAttachedToWindow}"
    if (this !is EditText) return last
    val manager = context.getSystemService(InputMethodManager::class.java)
    val connection = this as? InputTestActivity.EditorConnectionEvents
    val monitor = this as? InputTestActivity.ImeConnectionProbe
    return "欄=「$hint」、$last、入力種別=$inputType、入力有効=${manager.isActive(this)}、" +
        "入力受付=${manager.isAcceptingText}、接続番号=${connection?.inputConnectionSerial}、座標監視=${monitor?.imeConnectionReady}"
}

private class EditorStateObserver(
    private val view: TextView,
    private val onChanged: () -> Unit,
) : TextWatcher, SpanWatcher {
    private val connectionEvents = view as? InputTestActivity.EditorConnectionEvents
    private val layoutChanged = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> onChanged() }
    private var editable: Spannable? = null

    fun start() {
        connectionEvents?.onEditorConnectionChanged = onChanged
        view.addOnLayoutChangeListener(layoutChanged)
        view.addTextChangedListener(this)
        watchSpans(view.text as? Spannable)
    }

    fun stop() {
        connectionEvents?.onEditorConnectionChanged = null
        view.removeOnLayoutChangeListener(layoutChanged)
        view.removeTextChangedListener(this)
        watchSpans(null)
    }

    private fun watchSpans(text: Spannable?) {
        if (editable !== text) {
            editable?.removeSpan(this)
            editable = text
        }
        if (text != null && text.getSpanStart(this) == -1) {
            text.setSpan(this, 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        }
    }

    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        watchSpans(s as? Spannable)
        onChanged()
    }

    override fun afterTextChanged(s: Editable?) = Unit

    override fun onSpanAdded(text: Spannable, what: Any, start: Int, end: Int) = spanChanged(what)

    override fun onSpanRemoved(text: Spannable, what: Any, start: Int, end: Int) = spanChanged(what)

    override fun onSpanChanged(text: Spannable, what: Any, oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int) =
        spanChanged(what)

    private fun spanChanged(span: Any) {
        if (span !== this) onChanged()
    }
}
