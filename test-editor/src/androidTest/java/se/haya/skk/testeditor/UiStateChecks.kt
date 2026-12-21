package se.haya.skk.testeditor

import android.app.Instrumentation
import android.app.UiAutomation
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import androidx.test.core.app.ActivityScenario
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertTrue

/** 試験前の接続通知だけを待ち、設定変更や入力操作をやり直しません。 */
internal fun Instrumentation.awaitUiAutomation(): UiAutomation = UiAutomationStartup(
    SystemClock::elapsedRealtime,
    SystemClock::sleep,
    connect = {
        val automation = checkNotNull(uiAutomation) { "計装に UiAutomation が設定されていません" }
        check(automation.serviceInfo != null) { "アクセシビリティサービスの接続情報がまだありません" }
        automation
    },
    report = { message -> Log.i("SkkUiAutomation", message) },
).await(20_000)

// API 30 の初回の IME 窓と操作可能なキーの公開には約 12 秒かかった事例があります（#23）。
internal const val INITIAL_TOUCH_IME_TIMEOUT_MS = 20_000L

internal fun UiDevice.awaitInitialImeKey(
    automation: UiAutomation,
    vararg labels: String,
    showRequested: Boolean? = null,
): AccessibilityNodeInfo {
    val started = SystemClock.elapsedRealtime()
    var key: AccessibilityNodeInfo? = null
    var lastKeys = emptyList<String>()
    val reached = waitForUiState(INITIAL_TOUCH_IME_TIMEOUT_MS) {
        val observed = mutableListOf<String>()
        key = automation.windows.asSequence().filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .mapNotNull { it.root }.filter { it.packageName?.toString() == "se.haya.skk" }
            .flatMap { root -> labels.asSequence().flatMap { root.findAccessibilityNodeInfosByText(it).asSequence() } }
            .firstOrNull { node ->
                fun matches() = node.text?.toString() in labels || node.contentDescription?.toString() in labels
                if (!matches()) return@firstOrNull false
                val refreshed = node.refresh()
                val bounds = Rect().also(node::getBoundsInScreen)
                observed += "更新=$refreshed、表示=${node.isVisibleToUser}、有効=${node.isEnabled}、座標=$bounds"
                refreshed && matches() && node.isVisibleToUser && node.isEnabled && !bounds.isEmpty
            }
        lastKeys = observed
        key != null
    }
    if (!reached) throw AssertionError(stepTimeout("タッチIMEの表示", "SKK の IME 窓で ${labels.toList()} のいずれかが操作可能",
        "表示要求=$showRequested、候補キー=$lastKeys、窓=${automation.windowObservation()}",
        started, INITIAL_TOUCH_IME_TIMEOUT_MS))
    return checkNotNull(key)
}

/** 注釈窓を閉じる Back の送信結果を確認します。閉鎖は呼び出し側で観測します。 */
internal fun UiAutomation.injectAnnotationBack() {
    // 注釈窓の閉鎖では UiDevice.pressBack() が待つ UI イベントが通知されないことがあります。
    val backDown = SystemClock.uptimeMillis()
    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
        val event = KeyEvent(backDown, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_BACK,
            0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        assertTrue(injectInputEvent(event, true))
    }
}

/** 画面要素一つでは表せない状態を UI Automator の期限付き待機で観測します。 */
internal fun UiDevice.waitForUiState(timeoutMs: Long, condition: () -> Boolean): Boolean =
    wait(Condition<UiDevice, Boolean> { condition() }, timeoutMs)

internal fun stepTimeout(step: String, expected: String, last: String, started: Long, timeoutMs: Long): String =
    "$step（期待=$expected、最終観測=$last、待機=${SystemClock.elapsedRealtime() - started}ms、" +
        "期限=${timeoutMs}ms、elapsedRealtime 開始=${started}ms）"

internal fun <T> UiDevice.awaitUiStep(
    timeoutMs: Long,
    step: String,
    expected: String,
    action: () -> Unit = {},
    observe: () -> T,
    matches: (T) -> Boolean,
): T {
    val started = SystemClock.elapsedRealtime()
    var last: T? = null
    action()
    val reached = waitForUiState((timeoutMs - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(0)) {
        val observation = observe().also { last = it }
        matches(observation) && SystemClock.elapsedRealtime() - started <= timeoutMs
    }
    if (!reached) throw AssertionError(stepTimeout(step, expected, last.toString(), started, timeoutMs))
    @Suppress("UNCHECKED_CAST")
    return last as T
}

internal fun UiAutomation.windowObservation(): String = windows.joinToString { window ->
    val root = window.root
    val bounds = Rect().also(window::getBoundsInScreen)
    "窓=${window.id}/${window.type}/${window.title}、所有=${root?.packageName}、" +
        "フォーカス=${window.isFocused}、座標=${bounds.toShortString()}"
}

/** 遷移の途中であっても、守るべき状態が崩れたアクセシビリティイベントを失敗にします。 */
internal fun UiAutomation.assertUiStateDuring(
    durationMs: Long,
    message: String,
    action: () -> Unit = {},
    unchanged: () -> Boolean,
) {
    val started = SystemClock.elapsedRealtime()
    fun failure(last: String) = stepTimeout(message, "観測期間 ${durationMs}ms の間に状態が変化しない",
        last, started, durationMs)
    assertTrue(failure("操作前に状態が異なる"), unchanged())
    try {
        executeAndWaitForEvent({ action() }, { !unchanged() }, durationMs).recycle()
        throw AssertionError(failure("アクセシビリティイベントで状態の変化を検出"))
    } catch (_: TimeoutException) {
        assertTrue(failure("観測終了時に状態が異なる"), unchanged())
    }
}

/** TYPE_NULL 試験用の入力欄が実際に接続を作り直した通知を受け取ります。 */
internal fun ActivityScenario<TypeNullFullscreenActivity>.awaitInputType(
    expected: Int,
    timeoutMs: Long,
    requireActive: Boolean = true,
    requireNewConnection: Boolean = false,
    action: (TypeNullFullscreenActivity) -> Unit = {},
) {
    val started = SystemClock.elapsedRealtime()
    val ready = CompletableFuture<Unit>()
    var checkConnection: Runnable? = null
    var last = "未観測"
    try {
        onActivity { activity ->
            val editor = activity.input
            val previousStarts = if (requireNewConnection) activity.inputConnectionStarts else 0
            val check = object : Runnable {
                override fun run() {
                    if (ready.isDone) return
                    val focused = editor.hasFocus() && editor.hasWindowFocus()
                    val active = activity.getSystemService(InputMethodManager::class.java).isActive(editor)
                    last = "入力種別=${activity.createdInputType}、接続回数=${activity.inputConnectionStarts}、" +
                        "操作前の接続回数=$previousStarts、フォーカス=$focused、有効=$active"
                    if (activity.inputConnectionStarts > previousStarts && activity.createdInputType == expected &&
                        (!requireActive || (focused && active))) {
                        ready.complete(Unit)
                    } else {
                        // 接続作成の後でシステムが有効と見なすまで、選択通知が来ない場合があります。
                        editor.postDelayed(this, 100)
                    }
                }
            }
            checkConnection = check
            activity.onInputConnectionChanged = {
                // 作成中の接続から戻ってから InputMethodManager の状態を読みます。
                editor.removeCallbacks(check)
                editor.post(check)
            }
            action(activity)
            editor.post(check)
        }
        ready.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (timeout: TimeoutException) {
        throw AssertionError(stepTimeout("全画面の入力接続", "inputType=$expected、有効を要求=$requireActive、" +
            "新規接続を要求=$requireNewConnection", last, started, timeoutMs), timeout)
    } finally {
        onActivity { activity ->
            activity.onInputConnectionChanged = null
            checkConnection?.let(activity.input::removeCallbacks)
        }
    }
}
