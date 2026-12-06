package se.haya.skk.testeditor

import android.app.UiAutomation
import android.view.inputmethod.InputMethodManager
import androidx.test.core.app.ActivityScenario
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertTrue

/** 画面要素一つでは表せない状態を UI Automator の期限付き待機で観測します。 */
internal fun UiDevice.waitForUiState(timeoutMs: Long, condition: () -> Boolean): Boolean =
    wait(Condition<UiDevice, Boolean> { condition() }, timeoutMs)

/** 遷移の途中であっても、守るべき状態が崩れたアクセシビリティイベントを失敗にします。 */
internal fun UiAutomation.assertUiStateDuring(
    durationMs: Long,
    message: String,
    action: () -> Unit = {},
    unchanged: () -> Boolean,
) {
    assertTrue(message, unchanged())
    try {
        executeAndWaitForEvent({ action() }, { !unchanged() }, durationMs).recycle()
        throw AssertionError(message)
    } catch (_: TimeoutException) {
        assertTrue(message, unchanged())
    }
}

/** TYPE_NULL 試験用の入力欄が実際に接続を作り直した通知を受け取ります。 */
internal fun ActivityScenario<TypeNullFullscreenActivity>.awaitInputType(
    expected: Int,
    timeoutMs: Long,
    requireActive: Boolean = true,
    action: (TypeNullFullscreenActivity) -> Unit = {},
) {
    val ready = CompletableFuture<Unit>()
    var checkConnection: Runnable? = null
    try {
        onActivity { activity ->
            val editor = activity.input
            val check = Runnable {
                val active = !requireActive || (editor.hasFocus() && editor.hasWindowFocus() &&
                    activity.getSystemService(InputMethodManager::class.java).isActive(editor))
                if (activity.inputConnectionCreated && activity.createdInputType == expected && active) {
                    ready.complete(Unit)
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
        throw AssertionError("入力接続が inputType=$expected になりませんでした", timeout)
    } finally {
        onActivity { activity ->
            activity.onInputConnectionChanged = null
            checkConnection?.let(activity.input::removeCallbacks)
        }
    }
}
