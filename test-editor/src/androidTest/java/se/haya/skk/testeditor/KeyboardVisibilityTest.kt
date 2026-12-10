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
    private val device = UiDevice.getInstance(instrumentation)
    private val automation = instrumentation.uiAutomation.apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }

    @Before fun enableTouchKeysForHardwareKeyboard() {
        enableTouchKeysThroughSettings(instrumentation)
    }

    @After fun cleanUpNotificationShade() = collapseNotificationShade()

    @Test fun backHideSurvivesRestartNotificationDrawerAndHome() {
        ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            requestKeyboard(editor)
            awaitImeVisible()

            device.pressBack()
            awaitImeHiddenFor()
            scenario.onActivity {
                editor.setSelection(editor.selectionStart.coerceAtLeast(0))
                editor.context.getSystemService(InputMethodManager::class.java).restartInput(editor)
            }
            awaitImeHiddenFor()

            awaitEditorFocus(editor)
            assertTrue("通知ドロワーを開けません", device.openNotification())
            awaitCondition("通知ドロワーが開きません") { notificationShadeHasFocus() == true }
            collapseNotificationShade()
            awaitEditorFocus(editor)
            awaitImeHiddenFor()

            val bounds = Rect()
            scenario.onActivity { editor.getGlobalVisibleRect(bounds) }
            assertTrue("Home 前に入力欄をタップできません", !bounds.isEmpty &&
                device.click(bounds.centerX(), bounds.centerY()))
            awaitImeVisible()
            device.pressHome()
            awaitImeHiddenFor()
        }
    }

    @Test fun tappingEditableEditorReopensKeyboardAndPasswordEditorRemainsUsable() {
        ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            val password = scenario.editorStartingWith("パスワード")
            requestKeyboard(editor)
            awaitImeVisible()
            device.pressBack()
            awaitImeHiddenFor()

            val bounds = Rect()
            scenario.onActivity { editor.getGlobalVisibleRect(bounds) }
            assertTrue("通常の入力欄をタップできません", !bounds.isEmpty &&
                device.click(bounds.centerX(), bounds.centerY()))
            awaitImeVisible()

            device.pressBack()
            awaitImeHiddenFor()
            requestKeyboard(password)
            awaitImeVisible()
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

            scenario.awaitInputType(android.text.InputType.TYPE_CLASS_TEXT, UI_TIMEOUT_MS, requireActive = false) {
                it.switchToEditableInput()
            }
            awaitImeVisible()

            device.pressBack()
            awaitImeHiddenFor()
            scenario.onActivity { activity ->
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

    private fun requestKeyboard(editor: EditText) = instrumentation.runOnMainSync {
        editor.requestFocus()
        editor.context.getSystemService(InputMethodManager::class.java)
            .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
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
            root.findAccessibilityNodeInfosByText("q").any { it.isVisibleToUser }
    }

    private fun awaitImeVisible() = awaitCondition("タッチキーが表示されません") { touchKeysVisible() }

    private fun awaitImeHidden() = awaitCondition("タッチキーが表示されたままです") { !touchKeysVisible() }

    private fun awaitImeHiddenFor(durationMillis: Long = 750) {
        awaitImeHidden()
        automation.assertUiStateDuring(durationMillis, "タッチキーが遅れて表示されました") { !touchKeysVisible() }
    }

    private fun collapseNotificationShade() {
        // Back は入力先へ届く場合があるため、SystemUI 自身にドロワーを閉じさせます。
        shell("cmd statusbar collapse")
        awaitCondition("通知ドロワーを閉じられません") { notificationShadeHasFocus() == false }
    }

    private fun awaitEditorFocus(editor: EditText) {
        assertTrue("入力先のフォーカスが戻りません", awaitEditorState(editor, UI_TIMEOUT_MS) {
            editor.hasWindowFocus() && editor.hasFocus()
        })
    }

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

    private fun awaitCondition(message: String, block: () -> Boolean) {
        assertTrue(message, device.waitForUiState(UI_TIMEOUT_MS, block))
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
