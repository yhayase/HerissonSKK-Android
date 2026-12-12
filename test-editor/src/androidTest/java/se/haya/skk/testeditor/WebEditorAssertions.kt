package se.haya.skk.testeditor

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.webkit.WebView
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.test.core.app.ActivityScenario
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 設定 E2E で Emacs を有効にした後、実 WebView の入力接続を検証します。 */
object WebEditorAssertions {
    fun run(instrumentation: Instrumentation) {
        ActivityScenario.launch<WebInputTestActivity>(
            Intent(instrumentation.targetContext, WebInputTestActivity::class.java),
        ).use { scenario ->
            val web = WebEditor(instrumentation, scenario)
            web.awaitPage()
            for (field in listOf("textarea", "contenteditable")) {
                web.prepare(field, "abc", 2)
                web.await(field, "abc", 1) { web.key(KeyEvent.KEYCODE_B) }
                web.await(field, "abc", 2) { web.key(KeyEvent.KEYCODE_F) }
                web.await(field, "ac", 1) { web.key(KeyEvent.KEYCODE_H) }
                web.await(field, "a", 1) { web.key(KeyEvent.KEYCODE_D) }
                if (field == "textarea") {
                    web.await(field, "a\n", 2) { web.key(KeyEvent.KEYCODE_M) }
                    web.await(field, "a\n", 1) { web.key(KeyEvent.KEYCODE_B) }
                    web.await(field, "a\n", 2) { web.key(KeyEvent.KEYCODE_F) }
                } else {
                    web.awaitChangedHtml(field, "a") { web.key(KeyEvent.KEYCODE_M) }
                    web.awaitBackspaceAfterNewline(field) { web.key(KeyEvent.KEYCODE_H) }
                }
                assertEquals("C-m がフォームを送信しました: $field", 0, web.snapshot(field).getInt("submits"))
            }
        }
    }

    private class WebEditor(
        private val instrumentation: Instrumentation,
        private val scenario: ActivityScenario<WebInputTestActivity>,
    ) {
        private var htmlAfterNewline = ""

        fun awaitPage() = awaitHost("WebView の初期化", "ローカルページの読込完了") { activity, ready ->
            if (activity.pageLoaded) ready()
        }

        fun prepare(field: String, text: String, cursor: Int) {
            js("""(function(){const e=document.getElementById('$field');
                ${if (field == "textarea") "e.value='$text';" else "e.textContent='$text';"}
                return true})()""")
            val previousClicks = js("window.skkClicks").toInt()
            val rect = JSONObject(js("""(function(){const r=document.getElementById('$field').getBoundingClientRect();
                return JSON.stringify({x:r.left+r.width/2,y:r.top+r.height/2})})()"""))
            var x = 0f
            var y = 0f
            scenario.onActivity { activity ->
                val location = IntArray(2)
                activity.webView.getLocationOnScreen(location)
                x = location[0] + rect.getDouble("x").toFloat() * activity.webView.scale
                y = location[1] + rect.getDouble("y").toFloat() * activity.webView.scale
            }
            val time = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(time, time + 30, MotionEvent.ACTION_UP, x, y, 0)
            try {
                awaitDom(field, "WebView の入力欄へのタップが反映されません", {
                    instrumentation.sendPointerSync(down)
                    instrumentation.sendPointerSync(up)
                }) { state ->
                    state.getInt("clicks") > previousClicks && state.getString("last") == field && state.getBoolean("focused")
                }
            } finally {
                down.recycle()
                up.recycle()
            }
            awaitHost("WebView の入力接続: $field", "フォーカスされた WebView が IME に接続") { activity, ready ->
                if (activity.webView.hasFocus() &&
                    activity.getSystemService(InputMethodManager::class.java).isActive(activity.webView)) ready()
            }
            await(field, text, cursor) {
                js(if (field == "textarea") {
                    "document.getElementById('$field').setSelectionRange($cursor,$cursor);true"
                } else {
                    """(function(){const e=document.getElementById('$field'),r=document.createRange();
                        r.setStart(e.firstChild,$cursor);r.collapse(true);const s=window.getSelection();
                        s.removeAllRanges();s.addRange(r);return true})()"""
                })
            }
            // 選択を反映した描画が Chromium に届いてから、新しい入力接続を一度だけ作成します。
            val drawStarted = SystemClock.elapsedRealtime()
            val drawn = CountDownLatch(1)
            scenario.onActivity { activity ->
                activity.webView.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) { drawn.countDown() }
                })
            }
            check(drawn.await(HOST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                stepTimeout("WebView の選択描画: $field", "選択 $cursor の次の描画", "描画コールバックなし",
                    drawStarted, HOST_TIMEOUT_MS)
            }
            var previousConnection = Int.MAX_VALUE
            awaitHost("WebView の入力接続の再作成: $field", "新しい接続で IME が座標監視を開始", {
                scenario.onActivity { activity ->
                    previousConnection = activity.connectionSerial
                    activity.getSystemService(InputMethodManager::class.java).restartInput(activity.webView)
                }
            }) { activity, ready ->
                if (activity.connectionSerial > previousConnection && activity.monitoredConnectionSerial == activity.connectionSerial &&
                    activity.getSystemService(InputMethodManager::class.java).isActive(activity.webView)) ready()
            }
            scenario.onActivity { activity ->
                assertTrue("WebView の接続開始時の選択が違います: $field / ${activity.connectionSelectionStart}, ${activity.connectionSelectionEnd}",
                    (activity.connectionSelectionStart < 0 || activity.connectionSelectionStart == cursor) &&
                        (activity.connectionSelectionEnd < 0 || activity.connectionSelectionEnd == cursor))
            }
            await(field, text, cursor)
        }

        fun key(code: Int) {
            val time = SystemClock.uptimeMillis()
            val meta = KeyEvent.META_CTRL_ON
            instrumentation.sendKeySync(KeyEvent(time, time, KeyEvent.ACTION_DOWN, code, 0, meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, InputDevice.SOURCE_KEYBOARD))
            instrumentation.sendKeySync(KeyEvent(time, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, InputDevice.SOURCE_KEYBOARD))
        }

        fun await(field: String, text: String, cursor: Int, action: () -> Unit = {}) =
            awaitDom(field, "WebView 編集結果が一致しません: $text / $cursor", action) { value ->
                value.getString("text") == text && value.getInt("start") == cursor &&
                    value.getInt("end") == cursor && value.getBoolean("focused")
            }

        fun awaitChangedHtml(field: String, previous: String, action: () -> Unit) =
            awaitDom(field, "contenteditable の C-m が改行を挿入しません", action) { value ->
                val text = value.getString("text")
                val html = value.getString("html")
                val lineBreak = text.contains('\n') || value.getString("innerText").contains('\n') ||
                    Regex("<(br|div|p)(?=[\\s>])", RegexOption.IGNORE_CASE).containsMatchIn(html)
                (lineBreak && html != previous && value.getBoolean("focused") && value.getBoolean("collapsed") &&
                    value.getBoolean("within")).also {
                    if (it) htmlAfterNewline = value.getString("html")
                }
            }

        fun awaitBackspaceAfterNewline(field: String, action: () -> Unit) =
            awaitDom(field, "contenteditable の C-m 後に編集を継続できません", action) { value ->
                value.getString("html") != htmlAfterNewline && value.getString("text") == "a" &&
                    value.getString("innerText") == "a" && value.getInt("logicalCursor") == 1 &&
                    value.getBoolean("focused") && value.getBoolean("collapsed") && value.getBoolean("within")
            }

        fun snapshot(field: String): JSONObject = JSONObject(js(snapshotScript(field)))

        private fun snapshotScript(field: String) = """(function(){
            const e=document.getElementById('$field'),s=window.getSelection(),r=s.rangeCount?s.getRangeAt(0):null;
            const start='$field'==='textarea'?e.selectionStart:(r&&r.startContainer===e.firstChild?r.startOffset:-1);
            const end='$field'==='textarea'?e.selectionEnd:(r&&r.endContainer===e.firstChild?r.endOffset:-1);
            const before=r&&e.contains(r.startContainer)?r.cloneRange():null;
            if(before){before.selectNodeContents(e);before.setEnd(r.startContainer,r.startOffset)}
            return JSON.stringify({text:'$field'==='textarea'?e.value:e.textContent,
                html:e.innerHTML,innerText:e.innerText,start:start,end:end,
                logicalCursor:before?before.toString().length:-1,
                focused:document.activeElement===e,collapsed:s?s.isCollapsed:false,
                within:s?e.contains(s.anchorNode):false,
                submits:window.submits,clicks:window.skkClicks,last:window.skkLastClick})})()"""

        private fun js(script: String): String {
            val started = SystemClock.elapsedRealtime()
            val latch = CountDownLatch(1)
            var result: String? = null
            scenario.onActivity { activity ->
                activity.webView.evaluateJavascript(script) { value -> result = value; latch.countDown() }
            }
            check(latch.await(JS_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                stepTimeout("WebView の JavaScript", "実行結果", "コールバックなし", started, JS_TIMEOUT_MS)
            }
            return JSONTokener(checkNotNull(result)).nextValue().toString()
        }

        private fun awaitDom(field: String, message: String, action: () -> Unit, matches: (JSONObject) -> Boolean) {
            val last = java.util.concurrent.atomic.AtomicReference("DOM の応答なし")
            var reading = false
            awaitHost(message, "$field の本文・選択・フォーカス", action, detail = last::get) { activity, ready ->
                if (!reading) {
                    reading = true
                    activity.webView.evaluateJavascript(snapshotScript(field)) { value ->
                        reading = false
                        val decoded = JSONTokener(value).nextValue()
                        last.set(decoded.toString())
                        if (decoded is String && matches(JSONObject(decoded))) ready()
                    }
                }
            }
        }

        private fun awaitHost(
            step: String,
            expected: String,
            action: () -> Unit = {},
            detail: () -> String = { "" },
            inspect: (WebInputTestActivity, () -> Unit) -> Unit,
        ) {
            val started = SystemClock.elapsedRealtime()
            val reached = CountDownLatch(1)
            var probe: Runnable? = null
            var actionFinished = false
            try {
                scenario.onActivity { activity ->
                    val check = object : Runnable {
                        override fun run() {
                            if (actionFinished && reached.count != 0L) {
                                inspect(activity, reached::countDown)
                                // IME の有効化は、DOM や接続のイベントを伴わない場合があります。
                                activity.webView.postDelayed(this, 100)
                            }
                        }
                    }
                    probe = check
                    activity.onHostChanged = {
                        activity.webView.removeCallbacks(check)
                        activity.webView.post(check)
                    }
                }
                action()
                scenario.onActivity { activity ->
                    val check = requireNotNull(probe)
                    actionFinished = true
                    activity.webView.removeCallbacks(check)
                    check.run()
                }
                if (!reached.await(HOST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    var host = ""
                    scenario.onActivity { activity ->
                        val manager = activity.getSystemService(InputMethodManager::class.java)
                        host = "ページ読込=${activity.pageLoaded}、フォーカス=${activity.webView.hasFocus()}、" +
                            "入力有効=${manager.isActive(activity.webView)}、接続=${activity.connectionSerial}、" +
                            "座標監視=${activity.monitoredConnectionSerial}、接続時の選択=" +
                            "${activity.connectionSelectionStart}:${activity.connectionSelectionEnd}"
                    }
                    throw AssertionError(stepTimeout(step, expected, "$host ${detail()}", started, HOST_TIMEOUT_MS))
                }
            } finally {
                scenario.onActivity { activity ->
                    activity.onHostChanged = null
                    probe?.let(activity.webView::removeCallbacks)
                }
            }
        }
    }

    private const val HOST_TIMEOUT_MS = 8_000L
    private const val JS_TIMEOUT_MS = 5_000L
}
