package se.haya.skk.testeditor

import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpanWatcher
import android.text.Spannable
import android.text.Spanned
import android.text.TextWatcher
import android.view.View
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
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
    val check = Runnable {
        if (!actionFinished || reached.isDone) return@Runnable
        try {
            if (condition()) reached.complete(Unit)
        } catch (failure: Throwable) {
            reached.completeExceptionally(failure)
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

internal fun awaitEditorText(view: TextView, expected: String, timeoutMs: Long, action: () -> Unit = {}) {
    var actual = ""
    awaitEditorState(view, timeoutMs, action = action) {
        actual = view.text.toString()
        actual == expected
    }
    assertEquals(expected, actual)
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
