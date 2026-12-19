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
import java.util.concurrent.TimeoutException
import android.widget.EditText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/** 同じ実 EditText の回転で、登録スタックと入力本文を失わないことを確認します。 */
@RunWith(AndroidJUnit4::class)
class PhysicalPopupLifecycleTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.awaitUiAutomation().apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }
    private val device = UiDevice.getInstance(instrumentation)

    @Test fun hardwarePredictionAppearsWithoutTouchKeysAndContinuesAfterSelection() {
        withExtendedPredictionThroughSettings(instrumentation, physical = true) {
            ActivityScenario.launch(StableEditorActivity::class.java).use { scenario ->
                lateinit var editor: EditText
                scenario.onActivity { editor = it.editor }
                awaitStablePhysicalEditor(editor, UI_TIMEOUT_MS)
                awaitEditorText(editor, "に", UI_TIMEOUT_MS) { type("Ni") }
                waitUntil("物理入力の予測に「日本」が表示される") { imeContains("日本") }

                val selection = By.pkg("se.haya.skk").selected(true).desc(Pattern.compile(".+", Pattern.DOTALL))
                physicalKey(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
                waitUntil("Shift+Tab で予測候補が選ばれる") { device.hasObject(selection) }
                physicalKey(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON)
                waitUntil("Ctrl+g で予測候補の選択が解除される") { !device.hasObject(selection) }
                scenario.onActivity {
                    assertEquals("に", editor.text.toString())
                    assertEquals(0, BaseInputConnection.getComposingSpanStart(editor.text))
                }

                awaitEditorText(editor, "にほn", UI_TIMEOUT_MS) { type("hon") }
                waitUntil("読みの続きを入力すると物理予測が再表示される") { imeContains("日本") }
                physicalKey(KeyEvent.KEYCODE_TAB)
                val selectedDescription = device.awaitUiStep(UI_TIMEOUT_MS, "Tab", "選んだ候補の本文",
                    observe = { device.findObject(selection)?.contentDescription }) { !it.isNullOrBlank() }
                val selected = checkNotNull(selectedDescription).substringBefore("、注釈: ")
                awaitEditorText(editor, selected + "あ", UI_TIMEOUT_MS) {
                    physicalKey(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON)
                }
                scenario.onActivity {
                    assertEquals(selected.length, BaseInputConnection.getComposingSpanStart(editor.text))
                }
            }
        }
    }

    @Test fun hardwareTabAndEnterCommitPredictionForPendingDirectRomaji() {
        withExtendedPredictionThroughSettings(instrumentation, physical = true) {
            ActivityScenario.launch(StableEditorActivity::class.java).use { scenario ->
                lateinit var editor: EditText
                scenario.onActivity { editor = it.editor }
                awaitStablePhysicalEditor(editor, UI_TIMEOUT_MS)
                awaitEditorText(editor, "ky", UI_TIMEOUT_MS) { type("ky") }
                waitUntil("未消化の「ky」から予測候補「今日」が表示される") { imeContains("今日") }

                val selection = By.pkg("se.haya.skk").selected(true).desc(Pattern.compile(".+", Pattern.DOTALL))
                physicalKey(KeyEvent.KEYCODE_TAB)
                val description = device.awaitUiStep(UI_TIMEOUT_MS, "Tab", "選んだ予測候補の本文",
                    observe = { device.findObject(selection)?.contentDescription }) { !it.isNullOrBlank() }
                val selected = checkNotNull(description).substringBefore("、注釈: ")
                expectEditorState(editor, UI_TIMEOUT_MS, "Enter", "候補「$selected」を確定し、未確定範囲が消える",
                    action = { physicalKey(KeyEvent.KEYCODE_ENTER) }) {
                    editor.text.toString() == selected && BaseInputConnection.getComposingSpanStart(editor.text) == -1
                }
                awaitEditorText(editor, selected + "あ", UI_TIMEOUT_MS) { type("a") }
            }
        }
    }

    @Test fun backHidesPhysicalPopupUntilNextKeyWithoutLeavingEditor() {
        withPhysicalRegistration { scenario, editor ->
            assertTrue("戻る操作を配送できません", device.pressBack())
            awaitPhysicalPopupHidden()
            scenario.onActivity {
                assertTrue("戻る操作で入力先を離れました", editor.hasWindowFocus())
                editor.setSelection(editor.selectionStart.coerceAtLeast(0))
            }
            restartEditorConnection(editor, UI_TIMEOUT_MS)
            awaitPhysicalPopupHidden()
            var prefix = ""
            scenario.onActivity { prefix = editor.text.toString() }
            enterRegistrationReading(editor, prefix)
            type(" ")
            awaitRegistrationTitle("みとろくぱみゅ")
            if (Build.VERSION.SDK_INT in 30..32) {
                var connectionStarts = 0
                scenario.onActivity {
                    connectionStarts = it.inputConnectionStarts
                    checkNotNull(editor.windowInsetsController).hide(WindowInsets.Type.ime())
                }
                awaitPhysicalPopupHidden()
                scenario.onActivity { assertTrue("入力先から窓を閉じるとフォーカスを失いました", editor.hasWindowFocus()) }
                type("Goropazu ")
                awaitRegistrationTitle("ごろぱず")
                scenario.onActivity { assertEquals("物理入力の再開で入力接続が作り直されました", connectionStarts, it.inputConnectionStarts) }
            }
            assertTrue("戻る操作を配送できません", device.pressBack())
            awaitPhysicalPopupHidden()
            assertTrue("戻る操作を配送できません", device.pressBack())
            awaitPhysicalPopupHidden()
        }
    }

    @Test fun physicalPopupDoesNotRemainOnHomeOrFullscreenNonEditor() {
        withPhysicalRegistration { scenario, editor ->
            assertTrue("Home を配送できません", device.pressHome())
            expectEditorState(editor, UI_TIMEOUT_MS, "Home", "入力先の窓フォーカスが外れる") {
                !editor.hasWindowFocus()
            }
            // 窓フォーカスが外れた後、入力先が停止してからポップアップを観測します。
            device.awaitUiStep(UI_TIMEOUT_MS, "Home への切替", "入力先が停止または破棄される",
                observe = { scenario.state }) {
                it == Lifecycle.State.CREATED || it == Lifecycle.State.DESTROYED
            }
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
            awaitStablePhysicalEditor(editor, UI_TIMEOUT_MS)
            awaitEditorText(editor, "みと", 10_000) { type("Mito") }
            initialSnapshot.awaitRequest("読み入力後", "本文「みと」のスナップショット要求")

            // 実際の選択と本文は変えず、以前の範囲を Android の選択通知として送ります。
            val receipt = CompletableFuture<StableEditorActivity.EditorRequest>()
            scenario.onActivity { activity ->
                activity.onEditorRequest = { receipt.complete(it) }
                editor.context.getSystemService(InputMethodManager::class.java).updateSelection(editor, 0, 0, 0, 1)
            }
            assertEquals("次の物理キーより先に遅延通知を処理しました",
                StableEditorActivity.EditorRequest.SNAPSHOT, receipt.awaitRequest("遅延した選択通知", "スナップショット要求"))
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
            finished.awaitRequest("実際のカーソル移動", "未確定範囲の終了要求")
            expectEditorState(editor, UI_TIMEOUT_MS, "カーソル移動に伴う確定", "本文=「みとろ」、未確定範囲なし、選択=0:0") {
                editor.text.toString() == "みとろ" && editor.selectionStart == 0 && editor.selectionEnd == 0 &&
                    BaseInputConnection.getComposingSpanStart(editor.text) == -1
            }
            awaitEditorText(editor, "あみとろ", 10_000) { type("a") }
        }
    }

    @Test fun nestedRegistrationKeepsInlineCandidateInPhysicalPopupAndConfirmsIntoBody() {
        withPhysicalRegistration { _, _ ->
            type("Goropazu ")
            awaitRegistrationTitle("ごろぱず")

            type("Nihon ")
            awaitRegistrationBody("▼日本")
            assertFalse("内部状態の説明を登録欄に混在させました",
                imeContains("操作対象:") || imeContains("登録階層:") || imeContains("変換候補:"))
            captureRegistration("registration-inline")
            assertFalse("インライン候補を物理候補メニューへ昇格させました",
                imeContains("a: 日本") || imeContains("a: 二本"))

            confirmCandidate()
            waitUntil("内側の確定後に登録「ごろぱず」の本文が「日本」になり、候補一覧が消える") {
                imeContains("単語登録：ごろぱず") && registrationText() == "日本" && !imeContains("a: 日本")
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
            awaitRegistrationBody("まえあと")
            physicalKey(KeyEvent.KEYCODE_DPAD_LEFT)
            physicalKey(KeyEvent.KEYCODE_DPAD_LEFT)
            type("Nihon")
            awaitRegistrationBody("まえ▽にほnあと")
            type(" ")
            awaitRegistrationBody("まえ▼日本あと")
            captureRegistration("registration-middle-candidate")
            physicalKey(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON)
            awaitRegistrationBody("まえ▽にほnあと")
            confirmCandidate()
            awaitRegistrationBody("まえにほんあと")
            type("l")
            confirmCandidate()
            type("a")
            awaitRegistrationBody("まえにほんああと")
            repeat(12) { batch ->
                type("a".repeat(12))
                val expected = "まえにほんあ" + "あ".repeat((batch + 1) * 12) + "あと"
                awaitRegistrationBody(expected)
            }
            captureRegistration("registration-long-body")
        }
    }

    private fun awaitPhysicalPopupHidden() {
        waitUntil("物理候補が閉じる") { !physicalPopupVisible() }
        automation.assertUiStateDuring(1_000, "物理候補が再表示されました") { !physicalPopupVisible() }
        // 非操作の透明ホストはアクセシビリティ窓に現れないため、窓管理側も検査します。
        val windows = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("dumpsys window windows"),
        ).bufferedReader().use { it.readText() }
        val hosts = Regex("Window #\\d+ Window\\{[^\\n]*SKK 物理候補ホスト").findAll(windows).map { it.value }.toList()
        assertTrue("物理候補の透明ホストが残りました: $hosts", hosts.isEmpty())
    }

    private fun physicalPopupVisible(): Boolean = automation.windows.mapNotNull { it.root }
        .any { it.packageName?.toString() == "se.haya.skk" && it.isVisibleToUser }

    @Test fun recursiveRegistrationSurvivesSameEditorRotation() {
        ActivityScenario.launch(StableEditorActivity::class.java).use { scenario ->
            lateinit var editor: EditText
            scenario.onActivity { editor = it.editor }
            openPhysicalRegistration(editor)
            type("Goropazu ")
            awaitRegistrationTitle("ごろぱず")
            var before = ""
            instrumentation.runOnMainSync { before = editor.text.toString() }
            awaitOrientation(editor, Configuration.ORIENTATION_LANDSCAPE) {
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            }
            awaitRegistrationTitle("ごろぱず")
            scenario.onActivity {
                assertSame("入力先を作り直していません", editor, it.editor)
                assertEquals("回転で入力先本文が変わりました", before, editor.text.toString())
            }
            awaitOrientation(editor, Configuration.ORIENTATION_PORTRAIT) {
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            }
            awaitRegistrationTitle("ごろぱず")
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
            awaitEditorReady(second, UI_TIMEOUT_MS)
            waitUntil("別の入力欄への切替後に以前の登録見出しが消える") {
                !imeContains("単語登録：みとろくぱみゅ")
            }
            awaitEditorText(second, "あ", 10_000) { type("a") }
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        }
    }

    private fun openPhysicalRegistration(editor: EditText) {
        awaitStablePhysicalEditor(editor, UI_TIMEOUT_MS)
        enterRegistrationReading(editor)
        type(" ")
        awaitRegistrationTitle("みとろくぱみゅ")
    }

    private fun enterRegistrationReading(editor: EditText, committedPrefix: String = "") {
        val activity = editor.context as StableEditorActivity
        val keys = "Mitorokupamyu"
        val readings = listOf("m", "み", "みt", "みと", "みとr", "みとろ", "みとろk", "みとろく",
            "みとろくp", "みとろくぱ", "みとろくぱm", "みとろくぱmy", "みとろくぱみゅ")
        var expected = ""
        var checkpoint = false
        val requests = ArrayDeque<String>()
        fun matches(): Boolean {
            val editable = editor.text
            return editable.toString() == expected &&
                BaseInputConnection.getComposingSpanStart(editable) == committedPrefix.length &&
                BaseInputConnection.getComposingSpanEnd(editable) == expected.length
        }
        fun record(event: Any) {
            if (requests.size == 16) requests.removeFirst()
            val insets = if (Build.VERSION.SDK_INT >= 30)
                editor.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) else null
            val text = editor.text
            requests.addLast("${SystemClock.elapsedRealtime()}ms $event、本文=「$text」、" +
                "選択=${editor.selectionStart}:${editor.selectionEnd}、" +
                "未確定=${BaseInputConnection.getComposingSpanStart(text)}:${BaseInputConnection.getComposingSpanEnd(text)}、" +
                "IME 可視=$insets")
        }
        instrumentation.runOnMainSync {
            activity.onEditorRequest = { request ->
                record(request)
                if (request == StableEditorActivity.EditorRequest.SNAPSHOT && matches()) checkpoint = true
            }
        }
        try {
            // 本文が更新された後も IME のスナップショット取得が残るため、その要求を受けてから次のキーを送ります。
            for ((index, key) in keys.withIndex()) {
                val next = committedPrefix + readings[index]
                expectEditorState(editor, UI_TIMEOUT_MS, "物理登録の読み ${index + 1} 打鍵目「$key」",
                    "本文=「$next」、未確定範囲=${committedPrefix.length}:${next.length}、" +
                        "同じ本文のスナップショット要求あり", action = {
                        instrumentation.runOnMainSync {
                            expected = next
                            checkpoint = false
                            record("「$key」の送信開始")
                        }
                        type(key.toString())
                    }) { matches() && checkpoint }
            }
        } catch (failure: AssertionError) {
            var last = ""
            instrumentation.runOnMainSync { last = requests.joinToString("\n") }
            throw AssertionError("${failure.message}\n入力接続と送信の履歴=[$last]、" +
                "窓=${automation.windowObservation()}", failure)
        } finally {
            instrumentation.runOnMainSync { activity.onEditorRequest = null }
        }
    }

    private fun awaitOrientation(editor: EditText, expected: Int, action: () -> Unit) {
        var actual = Configuration.ORIENTATION_UNDEFINED
        val started = SystemClock.elapsedRealtime()
        if (!awaitEditorState(editor, UI_TIMEOUT_MS, action = action) {
                actual = editor.resources.configuration.orientation
                actual == expected && editor.hasWindowFocus() && editor.isLaidOut
            }) {
            fail(stepTimeout("入力先の回転", "画面方向=$expected、欄にレイアウトと窓フォーカスがある",
                "画面方向=$actual", started, UI_TIMEOUT_MS))
        }
    }

    private fun <T> CompletableFuture<T>.awaitRequest(step: String, expected: String): T {
        val started = SystemClock.elapsedRealtime()
        return try {
            get(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            throw AssertionError(stepTimeout(step, expected, "要求なし", started, UI_TIMEOUT_MS), timeout)
        }
    }

    private fun awaitRegistrationTitle(reading: String) = waitUntil("登録見出し「単語登録：$reading」が表示される") {
        imeContains("単語登録：$reading")
    }

    private fun awaitRegistrationBody(body: String) = waitUntil("登録欄の本文が「$body」になる") {
        registrationText() == body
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

    private fun waitUntil(expected: String, condition: () -> Boolean) {
        val started = SystemClock.elapsedRealtime()
        if (!device.waitForUiState(UI_TIMEOUT_MS, condition)) {
            val last = "登録本文=「${registrationText()}」、窓=${automation.windowObservation()}"
            captureRegistration("registration-failure")
            fail(stepTimeout("物理入力のポップアップ", expected, last, started, UI_TIMEOUT_MS))
        }
    }

    private companion object {
        const val UI_TIMEOUT_MS = 10_000L
    }
}
