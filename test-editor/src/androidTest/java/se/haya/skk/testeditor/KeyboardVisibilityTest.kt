package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** OS または入力先の明示要求だけでタッチキーを表示することを確認します。 */
@RunWith(AndroidJUnit4::class)
class KeyboardVisibilityTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.awaitUiAutomation().apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }
    private val device = UiDevice.getInstance(instrumentation)

    @Before fun enableTouchKeysForHardwareKeyboard() {
        enableTouchKeysThroughSettings(instrumentation)
    }

    @After fun cleanUpNotificationShade() = collapseNotificationShade()

    @Test fun backHideSurvivesRestartNotificationDrawerAndHome() {
        ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            awaitImeVisible(requestKeyboard(editor))

            assertTrue("戻る操作を配送できません", device.pressBack())
            awaitImeHiddenFor()
            scenario.onActivity { editor.setSelection(editor.selectionStart.coerceAtLeast(0)) }
            restartEditorConnection(editor, UI_TIMEOUT_MS)
            awaitImeHiddenFor()

            awaitEditorFocus(editor)
            assertTrue("通知ドロワーを開けません", device.openNotification())
            awaitNotificationShade(focused = true)
            collapseNotificationShade()
            awaitEditorFocus(editor)
            awaitImeHiddenFor()

            val bounds = Rect()
            scenario.onActivity { editor.getGlobalVisibleRect(bounds) }
            assertTrue("Home 前に入力欄をタップできません", !bounds.isEmpty &&
                device.click(bounds.centerX(), bounds.centerY()))
            awaitImeVisible()
            assertTrue("Home を配送できません", device.pressHome())
            try {
                expectEditorState(editor, UI_TIMEOUT_MS, "Home", "入力先の窓フォーカスが外れる") {
                    !editor.hasWindowFocus()
                }
                // 窓フォーカスは画面の切替が終わる前に外れます。入力先が停止してから IME を観測します。
                device.awaitUiStep(UI_TIMEOUT_MS, "Home への切替", "入力先が停止または破棄される",
                    observe = { scenario.state }) {
                    it == Lifecycle.State.CREATED || it == Lifecycle.State.DESTROYED
                }
                awaitImeHiddenFor()
            } catch (failure: AssertionError) {
                var focused = false
                instrumentation.runOnMainSync { focused = editor.hasWindowFocus() }
                throw AssertionError("Home 後のタッチキー確認に失敗しました（入力先=${scenario.state}、" +
                    "入力先の窓フォーカス=$focused、窓=${automation.windowObservation()}）", failure)
            }
        }
    }

    @Test fun tappingEditableEditorReopensKeyboardAndPasswordEditorRemainsUsable() {
        ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            val password = scenario.editorStartingWith("パスワード")
            awaitImeVisible(requestKeyboard(editor))
            assertTrue("戻る操作を配送できません", device.pressBack())
            awaitImeHiddenFor()

            val bounds = Rect()
            scenario.onActivity { editor.getGlobalVisibleRect(bounds) }
            assertTrue("通常の入力欄をタップできません", !bounds.isEmpty &&
                device.click(bounds.centerX(), bounds.centerY()))
            awaitImeVisible()

            assertTrue("戻る操作を配送できません", device.pressBack())
            awaitImeHiddenFor()
            awaitImeVisible(requestKeyboard(password))
            awaitEditorText(password, "Nihon", UI_TIMEOUT_MS) { type("Nihon") }
        }
    }

    @Test fun fullscreenTypeNullRequestAndEditableRestartPreserveKeyboardVisibility() {
        ActivityScenario.launch(TypeNullFullscreenActivity::class.java).use { scenario ->
            scenario.awaitInputType(android.text.InputType.TYPE_NULL, UI_TIMEOUT_MS)
            awaitImeHiddenFor()
            scenario.onActivity { activity ->
                assertEquals("入力接続の inputType が TYPE_NULL ではありません", android.text.InputType.TYPE_NULL,
                    activity.createdInputType)
                activity.input.context.getSystemService(InputMethodManager::class.java)
                    .showSoftInput(activity.input, InputMethodManager.SHOW_IMPLICIT)
            }
            awaitImeVisible()

            scenario.awaitInputType(android.text.InputType.TYPE_CLASS_TEXT, UI_TIMEOUT_MS, requireActive = false,
                requireNewConnection = true) {
                it.switchToEditableInput()
            }
            awaitImeVisible()

            assertTrue("戻る操作を配送できません", device.pressBack())
            awaitImeHiddenFor()
            scenario.awaitInputType(android.text.InputType.TYPE_CLASS_TEXT, UI_TIMEOUT_MS, requireNewConnection = true) { activity ->
                activity.input.context.getSystemService(InputMethodManager::class.java).restartInput(activity.input)
            }
            awaitImeHiddenFor()

            scenario.onActivity { activity ->
                activity.input.context.getSystemService(InputMethodManager::class.java)
                    .showSoftInput(activity.input, InputMethodManager.SHOW_IMPLICIT)
            }
            awaitImeVisible()
        }
    }

    private fun requestKeyboard(editor: EditText): Boolean {
        awaitEditorReady(editor, UI_TIMEOUT_MS) { instrumentation.runOnMainSync { editor.requestFocus() } }
        var requested = false
        instrumentation.runOnMainSync {
            requested = editor.context.getSystemService(InputMethodManager::class.java)
                .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
        }
        return requested
    }

    private fun type(value: String) {
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
            .getEvents(value.toCharArray()) ?: throw AssertionError("入力イベントを作成できません")
        events.forEach {
            instrumentation.sendKeySync(KeyEvent.changeTimeRepeat(it, SystemClock.uptimeMillis(), it.repeatCount))
        }
    }

    private fun ActivityScenario<InputTestActivity>.editorStartingWith(hint: String): EditText {
        lateinit var result: EditText
        onActivity { activity ->
            result = descendants(activity.window.decorView).filterIsInstance<EditText>().first {
                it.hint.toString().startsWith(hint)
            }
        }
        return result
    }

    private fun touchKeysVisible(): Boolean = automation.windows.any { window ->
        val root = window.root ?: return@any false
        window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
            root.packageName?.toString() == SKK_PACKAGE &&
            listOf("10キーへ切替", "QWERTYへ切替").any { label ->
                root.findAccessibilityNodeInfosByText(label).any { node ->
                    node.refresh() && node.isVisibleToUser && node.isEnabled &&
                        !Rect().also(node::getBoundsInScreen).isEmpty
                }
            }
    }

    private fun awaitImeVisible(showRequested: Boolean? = null) =
        device.awaitInitialImeKey(automation, "10キーへ切替", "QWERTYへ切替", showRequested = showRequested)

    private fun awaitImeHidden() = awaitImeVisibility(false)

    private fun awaitImeVisibility(visible: Boolean) = device.awaitUiStep(UI_TIMEOUT_MS, "IME の表示状態",
        "操作可能な配列切替キーの表示=$visible", observe = ::touchKeysVisible) { it == visible }

    private fun awaitImeHiddenFor(durationMillis: Long = 750) {
        awaitImeHidden()
        automation.assertUiStateDuring(durationMillis, "タッチキーが遅れて表示されました") { !touchKeysVisible() }
    }

    private fun collapseNotificationShade() {
        // Back は入力先へ届く場合があるため、SystemUI 自身にドロワーを閉じさせます。
        shell("cmd statusbar collapse")
        awaitNotificationShade(focused = false)
    }

    private fun awaitEditorFocus(editor: EditText) = awaitEditorReady(editor, UI_TIMEOUT_MS)

    private fun awaitNotificationShade(focused: Boolean) =
        device.awaitUiStep(UI_TIMEOUT_MS, "通知ドロワーのフォーカス", "通知ドロワーへのフォーカス=$focused",
            observe = ::notificationShadeHasFocus) { it == focused }

    private fun notificationShadeHasFocus(): Boolean? {
        // Android 11 の通知窓は読み上げツリーにフォーカスを公開しない場合があります。
        if (android.os.Build.VERSION.SDK_INT != android.os.Build.VERSION_CODES.R) return systemUiHasFocus()
        val displayHeader = Regex("""\s*Display: mDisplayId=(\d+)(?:\s.*)?""")
        val display = shell("dumpsys window displays").lineSequence()
            .dropWhile { displayHeader.matchEntire(it)?.groupValues?.get(1) != "0" }
            .drop(1)
            .takeWhile { displayHeader.matchEntire(it) == null }
        val focus = display.firstOrNull { it.trimStart().startsWith("mCurrentFocus=") }
            ?.trim()?.let { Regex("""mCurrentFocus=Window\{[0-9a-fA-F]+ u\d+ ([^{}]+)\}""").matchEntire(it) }
            ?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: return null
        // null や未解析の値を「閉じた」と見なさず、既知のフォーカス先だけで判定します。
        return focus == "NotificationShade"
    }

    private fun systemUiHasFocus(): Boolean = automation.windows.any { window ->
        window.isFocused && window.root?.packageName?.toString() == SYSTEM_UI_PACKAGE
    }

    private fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command),
    ).bufferedReader().use { it.readText() }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private companion object {
        const val UI_TIMEOUT_MS = 7_000L
        const val SKK_PACKAGE = "se.haya.skk"
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    }
}
