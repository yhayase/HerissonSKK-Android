package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 同じ実 EditText の回転で、登録スタックと入力本文を失わないことを確認します。 */
@RunWith(AndroidJUnit4::class)
class PhysicalPopupLifecycleTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val automation = instrumentation.uiAutomation.apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }

    @Test fun backHidesPhysicalPopupUntilNextKeyWithoutLeavingEditor() {
        withPhysicalRegistration { scenario, editor ->
            device.pressBack()
            awaitPhysicalPopupHidden()
            scenario.onActivity {
                assertTrue("戻る操作で入力先を離れました", editor.hasWindowFocus())
                editor.setSelection(editor.selectionStart.coerceAtLeast(0))
                editor.context.getSystemService(InputMethodManager::class.java).restartInput(editor)
            }
            awaitPhysicalPopupHidden()
            type("Mitorokupamyu ")
            waitUntil { imeContains("単語登録") }
            if (Build.VERSION.SDK_INT in 30..32) {
                var connectionStarts = 0
                scenario.onActivity {
                    connectionStarts = it.inputConnectionStarts
                    checkNotNull(editor.windowInsetsController).hide(WindowInsets.Type.ime())
                }
                awaitPhysicalPopupHidden()
                scenario.onActivity { assertTrue("入力先から窓を閉じるとフォーカスを失いました", editor.hasWindowFocus()) }
                type("Goropazu ")
                waitUntil { imeContains("単語登録：ごろぱず") }
                scenario.onActivity { assertEquals("物理入力の再開で入力接続が作り直されました", connectionStarts, it.inputConnectionStarts) }
            }
            device.pressBack()
            awaitPhysicalPopupHidden()
            device.pressBack()
            awaitPhysicalPopupHidden()
        }
    }

    @Test fun physicalPopupDoesNotRemainOnHomeOrFullscreenNonEditor() {
        withPhysicalRegistration { _, _ ->
            device.pressHome()
            awaitPhysicalPopupHidden()
        }
        withPhysicalRegistration { _, _ ->
            ActivityScenario.launch(TypeNullFullscreenActivity::class.java).use { fullscreen ->
                fullscreen.awaitInputType(android.text.InputType.TYPE_NULL, 10_000)
                awaitPhysicalPopupHidden()
                type("a")
                awaitPhysicalPopupHidden()
                fullscreen.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            }
        }
    }

    @Test fun delayedSelectionKeepsPhysicalReadingAndActualCursorMoveEndsIt() {
        ActivityScenario.launch(StableEditorActivity::class.java).use { scenario ->
            lateinit var editor: EditText
            val initialSnapshot = CompletableFuture<Unit>()
            scenario.onActivity { activity ->
                editor = activity.editor
                activity.onEditorRequest = { request ->
                    if (request == StableEditorActivity.EditorRequest.SNAPSHOT && editor.text.toString() == "みと") {
                        initialSnapshot.complete(Unit)
                    }
                }
            }
            awaitEditorConnection(editor)
            awaitEditorText(editor, "みと", 10_000) { type("Mito") }
            initialSnapshot.get(10, TimeUnit.SECONDS)

            // 実際の選択と本文は変えず、以前の範囲を Android の選択通知として送ります。
            val receipt = CompletableFuture<StableEditorActivity.EditorRequest>()
            scenario.onActivity { activity ->
                activity.onEditorRequest = { receipt.complete(it) }
                editor.context.getSystemService(InputMethodManager::class.java).updateSelection(editor, 0, 0, 0, 1)
            }
            assertEquals("次の物理キーより先に遅延通知を処理しました",
                StableEditorActivity.EditorRequest.SNAPSHOT, receipt.get(10, TimeUnit.SECONDS))
            awaitEditorText(editor, "みとろ", 10_000) { type("ro") }
            scenario.onActivity {
                assertEquals(0, BaseInputConnection.getComposingSpanStart(editor.text))
                assertEquals(3, BaseInputConnection.getComposingSpanEnd(editor.text))
            }

            val finished = CompletableFuture<Unit>()
            scenario.onActivity { activity ->
                activity.onEditorRequest = { request ->
                    if (request == StableEditorActivity.EditorRequest.FINISH_COMPOSITION) finished.complete(Unit)
                }
                editor.setSelection(0)
            }
            finished.get(10, TimeUnit.SECONDS)
            awaitEditorText(editor, "あみとろ", 10_000) { type("a") }
        }
    }

    @Test fun nestedRegistrationKeepsInlineCandidateInPhysicalPopupAndConfirmsIntoBody() {
        withPhysicalRegistration { _, _ ->
            type("Goropazu ")
            waitUntil { imeContains("単語登録：ごろぱず") }

            type("Nihon ")
            waitUntil { registrationText() == "▼日本" }
            assertFalse("内部状態の説明を登録欄に混在させました",
                imeContains("操作対象:") || imeContains("登録階層:") || imeContains("変換候補:"))
            captureRegistration("registration-inline")
            assertFalse("インライン候補を物理候補メニューへ昇格させました",
                imeContains("a: 日本") || imeContains("a: 二本"))

            confirmCandidate()
            waitUntil {
                imeContains("単語登録：ごろぱず") && registrationText() == "日本" &&
                    !imeContains("a: 日本")
            }
        }
    }

    private fun withPhysicalRegistration(block: (ActivityScenario<StableEditorActivity>, EditText) -> Unit) {
        ActivityScenario.launch(StableEditorActivity::class.java).use { scenario ->
            lateinit var editor: EditText
            scenario.onActivity { editor = it.editor }
            openPhysicalRegistration(editor)
            block(scenario, editor)
        }
    }

    @Test fun registrationEditsAndConvertsAtOneInlineCursor() {
        withPhysicalRegistration { _, _ ->
            type("maeato")
            waitUntil { registrationText() == "まえあと" }
            physicalKey(KeyEvent.KEYCODE_DPAD_LEFT)
            physicalKey(KeyEvent.KEYCODE_DPAD_LEFT)
            type("Nihon")
            waitUntil(message = { "登録欄の読みが一致しません: ${registrationText()}" }) {
                registrationText() == "まえ▽にほnあと"
            }
            type(" ")
            waitUntil { registrationText() == "まえ▼日本あと" }
            captureRegistration("registration-middle-candidate")
            physicalKey(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON)
            waitUntil { registrationText() == "まえ▽にほnあと" }
            confirmCandidate()
            waitUntil { registrationText() == "まえにほんあと" }
            type("l")
            confirmCandidate()
            type("a")
            waitUntil { registrationText() == "まえにほんああと" }
            repeat(12) { batch ->
                type("a".repeat(12))
                val expected = "まえにほんあ" + "あ".repeat((batch + 1) * 12) + "あと"
                waitUntil(message = { "登録欄の長文が一致しません: ${registrationText()}" }) {
                    registrationText() == expected
                }
            }
            captureRegistration("registration-long-body")
        }
    }

    private fun awaitPhysicalPopupHidden() {
        waitUntil { !physicalPopupVisible() }
        automation.assertUiStateDuring(1_000, "物理候補が再表示されました") { !physicalPopupVisible() }
        // 非操作の透明ホストはアクセシビリティ窓に現れないため、窓管理側も検査します。
        val windows = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("dumpsys window windows"),
        ).bufferedReader().use { it.readText() }
        assertFalse("物理候補の透明ホストが残りました",
            Regex("Window #\\d+ Window\\{[^\\n]*SKK 物理候補ホスト").containsMatchIn(windows))
    }

    private fun physicalPopupVisible(): Boolean = automation.windows.mapNotNull { it.root }
        .any { it.packageName?.toString() == "se.haya.skk" && it.isVisibleToUser }

    @Test fun recursiveRegistrationSurvivesSameEditorRotation() {
        ActivityScenario.launch(StableEditorActivity::class.java).use { scenario ->
            lateinit var editor: EditText
            scenario.onActivity { editor = it.editor }
            openPhysicalRegistration(editor)
            type("Goropazu ")
            waitUntil { imeContains("単語登録：ごろぱず") }
            var before = ""
            instrumentation.runOnMainSync { before = editor.text.toString() }
            assertTrue("入力先が横向きになりません", awaitEditorState(editor, 10_000, action = {
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            }) { editor.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE })
            waitUntil { imeContains("単語登録：ごろぱず") }
            scenario.onActivity {
                assertSame("入力先を作り直していません", editor, it.editor)
                assertEquals("回転で入力先本文が変わりました", before, editor.text.toString())
            }
            assertTrue("入力先が縦向きに戻りません", awaitEditorState(editor, 10_000, action = {
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            }) { editor.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT })
            waitUntil { imeContains("単語登録：ごろぱず") }
        }
    }

    @Test fun configurationDoesNotMoveRegistrationToAnotherEditor() {
        ActivityScenario.launch(StableEditorActivity::class.java).use { scenario ->
            lateinit var first: EditText
            scenario.onActivity { first = it.editor }
            openPhysicalRegistration(first)
            lateinit var second: EditText
            scenario.onActivity {
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                second = it.newEditor().apply {
                    // 同じ属性でも、別の View への通常開始には状態を移しません。
                    inputType = first.inputType
                    imeOptions = first.imeOptions
                    hint = first.hint
                    importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
                }
                it.setContentView(second)
                second.requestFocus()
            }
            awaitEditorConnection(second)
            waitUntil { !imeContains("単語登録：みとろくぱみゅ") }
            awaitEditorText(second, "あ", 10_000) { type("a") }
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        }
    }

    private fun openPhysicalRegistration(editor: EditText) {
        awaitEditorConnection(editor)
        awaitEditorText(editor, "みとろくぱみゅ", 10_000) { type("Mitorokupamyu") }
        type(" ")
        waitUntil(message = { "読みを送ったあと単語登録が開きませんでした。登録欄=[${registrationText()}]" }) {
            imeContains("単語登録：みとろくぱみゅ")
        }
    }

    private fun awaitEditorConnection(editor: EditText) {
        assertTrue("入力先へ接続しません", awaitEditorState(editor, 10_000) {
            val manager = editor.context.getSystemService(InputMethodManager::class.java)
            editor.isAttachedToWindow && editor.hasFocus() && editor.hasWindowFocus() &&
                manager.isActive(editor) && manager.isAcceptingText
        })
        // 入力先がテキストを受け取れるようになってから、OS のウィンドウ遷移を同期します。
        device.waitForIdle()
    }

    private fun registrationText(): String? = automation.windows.mapNotNull { it.root }
        .filter { it.packageName?.toString() == "se.haya.skk" }
        .flatMap { it.findAccessibilityNodeInfosByViewId("se.haya.skk:id/registration_editor") }
        .firstOrNull()?.text?.toString()

    private fun captureRegistration(name: String) {
        val bitmap = automation.takeScreenshot() ?: return
        val file = java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "$name.png")
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun type(value: String) {
        // getEvents の共通時刻で後続イベントが古くならないよう、送信直前に再時刻付けします。
        instrumentation.sendStringSync(value)
    }

    /** Ctrl-J は候補を登録本文へ確定し、入力先の Enter 操作にはしません。 */
    private fun confirmCandidate() {
        physicalKey(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
    }

    private fun physicalKey(code: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0,
            meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0,
            meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
    }

    private fun imeContains(value: String): Boolean = automation.windows.mapNotNull { it.root }
        .filter { it.packageName?.toString() == "se.haya.skk" }
        .any { it.findAccessibilityNodeInfosByText(value).isNotEmpty() }

    private fun waitUntil(message: () -> String = { "同じ入力欄の状態またはポップアップが維持されません" },
                          condition: () -> Boolean) {
        if (!device.waitForUiState(10_000, condition)) {
            captureRegistration("registration-failure")
            fail(message())
        }
    }
}
