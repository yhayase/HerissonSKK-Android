package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

/** 専用エミュレーターで、公開設定画面から保存した入力規則を実際の IME で確認します。 */
@RunWith(AndroidJUnit4::class)
class CustomizationE2eTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation: UiAutomation = instrumentation.awaitUiAutomation().apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }

    private var settingsPage = SETTINGS_INDEX_TITLE

    @Test fun publicCustomizationSaveAppliesToNewEditorAndResetRestoresDefaults() {
        withInitialEditor("abc", 1) { editor ->
            awaitEditorSelection(editor, "abc", 0, 3) { key(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON) }
        }
        openSettings()
        openCustomizationPage("ローマ字の打ち方")

        // 標準表を UI から複製し、既存の ka 規則だけを置き換えます。
        choosePreference("ローマ字規則", "カスタム")
        tapPreference("標準規則をコピーして編集")
        tapPreference("ka → か")
        setText("入力される文字", "か゚")
        clickDialogPositive("変更")
        tapPreference("ka → か゚", shouldTap = { false })
        saveCurrentPage()
        openCustomizationPage("句読点と記号")
        choosePreference("句点", "．　全角ピリオド")
        saveCurrentPage()

        assertEditorOutput("か゚．")

        openSettings()
        resetPages("ローマ字の打ち方", "句読点と記号")

        assertEditorOutput("か。")

        openSettings()
        openCustomizationPage("キー操作とEmacs編集")
        choosePreference("Emacs キーバインド", "IME とアプリ")
        saveCurrentPage()
        openCustomizationPage("候補の表示と選び方")
        setSwitch("未確定文字に ▽／▼ を表示する", true)
        saveCurrentPage()
        assertStandardSymbolsMarkersAndQuote()
        assertEnterAndKillSemantics()
        openSettings()
        openCustomizationPage("候補の表示と選び方")
        setSwitch("未確定文字に ▽／▼ を表示する", false)
        saveCurrentPage()
        assertMarkerlessControlHRestoresDirectInput()
        openSettings()
        openCustomizationPage("キー操作とEmacs編集")
        choosePreference("Emacs キーバインド", "IME とアプリ")
        tapPreference("半角カナ")
        setText("半角カナ", "C-S-Q", standardPreference = true)
        clickDialogPositive(instrumentation.targetContext.getString(android.R.string.ok))
        awaitPreferenceValue("半角カナ", "C-S-Q")
        tapPreference("かな種別切替")
        setText("かな種別切替", "U-]", standardPreference = true)
        clickDialogPositive(instrumentation.targetContext.getString(android.R.string.ok))
        awaitPreferenceValue("かな種別切替", "U-]")
        saveCurrentPage()
        openCustomizationPage("ローマ字の打ち方")
        choosePreference("ローマ字規則", "AZIK")
        saveCurrentPage()

        assertAzikAndEmacsEditing()
        WebEditorAssertions.run(instrumentation)

        openSettings()
        // 同じクラスのアプリ別編集試験が標準の入力設定で始まるように戻します。
        resetPages("ローマ字の打ち方", "キー操作とEmacs編集")
    }

    @Test fun emacsModeAndAppOverrideSelectTheWholeEditingScope() {
        var testFailure: Throwable? = null
        try {
            selectTestAppMode("全体設定に従う")
            selectGlobalEmacsMode("IME とアプリ")
            assertEmacsScope(internal = true, external = true)

            // 全体が有効でも、アプリ別の選択が IME 内を含む範囲全体を置き換えます。
            selectTestAppMode("無効")
            assertEmacsScope(internal = false, external = false)
        } catch (failure: Throwable) {
            testFailure = failure
            throw failure
        } finally {
            val appFailure = runCatching { selectTestAppMode("全体設定に従う") }.exceptionOrNull()
            val globalFailure = runCatching {
                openSettings()
                resetPages("キー操作とEmacs編集")
            }.exceptionOrNull()
            val failure = testFailure ?: appFailure ?: globalFailure
            listOfNotNull(appFailure, globalFailure).filter { it !== failure }.forEach { failure?.addSuppressed(it) }
            if (testFailure == null && failure != null) throw failure
        }
    }

    private fun selectGlobalEmacsMode(label: String) {
        openSettings()
        openCustomizationPage("キー操作とEmacs編集")
        choosePreference("Emacs キーバインド", label)
        saveCurrentPage()
    }

    private fun selectTestAppMode(label: String) {
        openSettings()
        openCustomizationPage("アプリごとの編集キー", "アプリ別 Emacs 編集")
        // 旧パッケージの同名アプリが共存しても、対象の ID で絞り込みます。
        val search = awaitNode("アプリ検索欄がありません") { root ->
            root.takeIf(::isApp)?.findAccessibilityNodeInfosByViewId("android:id/search_src_text")
                ?.firstOrNull()
        }
        assertTrue(search.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "se.haya.skk.testeditor")
        }))
        tapPreference(instrumentation.targetContext.getString(R.string.app_name), matchesRow = { nodes ->
            nodes.any {
                val lines = it.text?.toString()?.lines().orEmpty()
                it.viewIdResourceName == "android:id/summary" &&
                    lines.size == 3 && lines[2] == "se.haya.skk.testeditor"
            }
        })
        chooseDialogItem(label)
        awaitNode("アプリ別設定の保存が反映されません: $label") { root ->
            if (!isApp(root)) return@awaitNode null
            val nodes = descendants(root)
            val selected = nodes.any { node ->
                val lines = node.text?.toString()?.lines().orEmpty()
                lines.size == 3 && lines[1] == label && lines[2] == "se.haya.skk.testeditor"
            }
            val idle = nodes.any { it.text?.toString() in setOf(
                "保存しました。次の入力欄から反映します。",
                "変更は選択したときに保存され、次の入力欄から反映します。",
            ) }
            val dialog = nodes.any { it.className?.toString() == "android.widget.CheckedTextView" }
            root.takeIf { selected && idle && !dialog }
        }
    }

    private fun chooseDialogItem(label: String) {
        val option = awaitNode("選択ダイアログに項目がありません: $label") { root ->
            // 現在値の要約にも同じ文字列があるため、ダイアログ内の選択肢に限定します。
            val list = descendants(root).firstOrNull {
                it.className?.toString() == "android.widget.ListView" && it.isVisibleToUser
            } ?: return@awaitNode null
            descendants(list).firstOrNull {
                it.className?.toString() == "android.widget.CheckedTextView" &&
                    it.text?.toString() == label && it.isEnabled && it.isVisibleToUser
            }
        }
        assertTrue("選択肢を選べません: $label", clickNodeOrParent(option))
    }

    private fun assertEmacsScope(internal: Boolean, external: Boolean) {
        for (composing in listOf(false, true)) {
            ActivityScenario.launch<InputTestActivity>(
                android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                    .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
                    .putExtra(InputTestActivity.EXTRA_INITIAL_TEXT, if (composing) "" else "abc")
                    .putExtra(InputTestActivity.EXTRA_INITIAL_SELECTION, if (composing) 0 else 2),
            ).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                awaitPhysicalEditorReady(editor, UI_TIMEOUT_MS) { scenario.onActivity { editor.requestFocus() } }
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                if (composing) {
                    awaitComposition(editor, "か", start = 0) { type("Ka") }
                    // 内部カーソルの位置は、次の入力の挿入箇所で確認します。
                    val insert: () -> Unit = {
                        key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
                        type("ta")
                    }
                    if (internal) {
                        awaitComposition(editor, "たか", start = 0, action = insert)
                        awaitEditorState(editor, "たか", 2) { key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON) }
                    } else {
                        awaitEditorState(editor, "かた", 2, action = insert)
                    }
                } else {
                    // 無効時の Android 標準 C-a は全選択、有効時は Emacs の行頭移動です。
                    awaitEditorSelection(editor, "abc", 0, if (external) 0 else 3) { key(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON) }
                }
            }
        }
    }

    private fun assertEditorOutput(expected: String) {
        ActivityScenario.launch<InputTestActivity>(
            android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true),
        ).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitPhysicalEditorReady(editor, UI_TIMEOUT_MS) { scenario.onActivity { editor.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitText(editor, expected) { type("ka.") }
        }
    }

    private fun assertStandardSymbolsMarkersAndQuote() {
        withInitialEditor("", 0) { editor ->
            awaitText(editor, "←↓↑→…・ふぁふぃふぇふぉ") { type("zhzjzkzlz.z/fafifefo") }
        }
        withInitialEditor("", 0, afterLaunch = { editor, scenario ->
            awaitComposition(editor, "▽にほn", 0) { type("Nihon") }
            awaitComposition(editor, "▼日本", 0) { key(KeyEvent.KEYCODE_SPACE) }
            awaitComposition(editor, "▼二本", 0) { key(KeyEvent.KEYCODE_SPACE) }
            awaitComposition(editor, "▽にほn", 0) { key(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON) }
            awaitComposition(editor, "▼日本", 0) { key(KeyEvent.KEYCODE_SPACE) }
            awaitEditorState(editor, "日本", 2) { key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON) }
            awaitComposition(editor, "日本▽か", 2) { type("Ka") }
            awaitEditorState(editor, "日本か", 3) { key(KeyEvent.KEYCODE_Q, KeyEvent.META_CTRL_ON) }
            awaitForwardedKeyUp(scenario, KeyEvent.KEYCODE_N) { key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "日本か", 3)
        })
        ActivityScenario.launch<InputTestActivity>(
            android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true),
        ).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitPhysicalEditorReady(editor, UI_TIMEOUT_MS) { scenario.onActivity { editor.requestFocus() } }
            val forwarded = awaitForwardedKeyUp(scenario, KeyEvent.KEYCODE_N) {
                repeatKey(KeyEvent.KEYCODE_Q, KeyEvent.META_CTRL_ON)
                repeatKey(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON)
            }
            assertTrue("引用開始の C-q が入力先へ届きました: $forwarded", forwarded.none { it.keyCode == KeyEvent.KEYCODE_Q })
            val quoted = forwarded.filter { it.keyCode == KeyEvent.KEYCODE_N }
            assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), quoted.map { it.action })
            assertTrue(quoted.all { it.isCtrlPressed })
            assertEquals(1, quoted[1].repeatCount)
        }
    }

    private fun assertEnterAndKillSemantics() {
        // 外部へ送信しない専用欄で、検索・送信とも Enter と C-m の通知を比較します。
        for (hint in listOf("検索", "送信")) {
            ActivityScenario.launch<InputTestActivity>(InputTestActivity::class.java).use { scenario ->
                val editor = scenario.editorStartingWith(hint)
                awaitPhysicalEditorReady(editor, UI_TIMEOUT_MS) { scenario.onActivity { editor.requestFocus() } }
                type("l")
                awaitText(editor, "abc") { type("abc") }
                lateinit var counter: TextView
                scenario.onActivity { activity ->
                    counter = descendants(activity.window.decorView).filterIsInstance<TextView>().first {
                        it.text == activity.getString(R.string.test_action_count, 0)
                    }
                }
                val physicalEnter = awaitForwardedKeyUp(scenario, KeyEvent.KEYCODE_ENTER) {
                    awaitEditorText(counter, instrumentation.targetContext.getString(R.string.test_action_count, 1),
                        UI_TIMEOUT_MS) { key(KeyEvent.KEYCODE_ENTER) }
                }
                assertEquals("$hint 欄の物理 Enter の配送 $physicalEnter",
                    listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), physicalEnter.map { it.action })
                assertTrue("$hint 欄の物理 Enter の配送 $physicalEnter",
                    physicalEnter.all { it.keyCode == KeyEvent.KEYCODE_ENTER })
                assertEquals("$hint 欄の物理 Enter の押下時刻 $physicalEnter",
                    physicalEnter[0].downTime, physicalEnter[1].downTime)
                scenario.onActivity {
                    assertEquals("$hint 欄の物理 Enter のアクション回数", 1, it.editorActionCount)
                    assertEquals("$hint 欄の物理 Enter 後の本文", "abc", editor.text.toString())
                }

                val forwarded = awaitForwardedKeyUp(scenario, KeyEvent.KEYCODE_ENTER) {
                    awaitEditorText(counter, instrumentation.targetContext.getString(R.string.test_action_count, 2),
                        UI_TIMEOUT_MS) { key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON) }
                }
                scenario.onActivity { assertEquals(2, it.editorActionCount) }
                awaitText(editor, "abc")
                val enter = forwarded.filter { it.keyCode == KeyEvent.KEYCODE_ENTER }
                assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), enter.map { it.action })
                assertTrue(enter.none { it.isCtrlPressed || it.isShiftPressed || it.isAltPressed })
                assertTrue(forwarded.none { it.keyCode == KeyEvent.KEYCODE_M })
            }
        }
        withInitialEditor("abc\ndef", 1) { editor ->
            awaitEditorState(editor, "a\ndef", 1) { key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "adef", 1) { key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "a", 1) { key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON) }
            key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON)
            awaitImeStatus("End of buffer")
            awaitEditorState(editor, "a", 1)
            awaitEditorState(editor, "abc\ndef", 7) { key(KeyEvent.KEYCODE_Y, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\ndef", 6) { key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\nde", 6) { key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\ndef", 7) { key(KeyEvent.KEYCODE_Y, KeyEvent.META_CTRL_ON) }
        }
        for (backspace in listOf(KeyEvent.KEYCODE_DEL to 0, KeyEvent.KEYCODE_H to KeyEvent.META_CTRL_ON)) {
            withInitialEditor("", 0) { editor ->
                awaitComposition(editor, "▽にほn", 0) { type("Nihon") }
                awaitComposition(editor, "▼日本", 0) { key(KeyEvent.KEYCODE_SPACE) }
                awaitEditorState(editor, "日", 1) { key(backspace.first, backspace.second) }
            }
        }
        withInitialEditor("", 0) { editor ->
            awaitComposition(editor, "▽k", 0) { type("K") }
            awaitComposition(editor, "▽", 0) { key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "", 0) { key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON) }
        }
    }

    private fun assertMarkerlessControlHRestoresDirectInput() {
        withInitialEditor("", 0) { editor ->
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitComposition(editor, "あか", start = 1) { type("aKa") }
            awaitEditorState(editor, "あ", 1) { key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "ああ", 2) { type("a") }
            awaitComposition(editor, "ああk", start = 2) { type("K") }
            awaitEditorState(editor, "ああ", 2) { key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "あああ", 3) { type("a") }
        }
    }

    private fun assertAzikAndEmacsEditing() {
        withInitialEditor("", 0) { editor ->
            key(KeyEvent.KEYCODE_Q, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)
            awaitText(editor, "ｶﾅ") { type("kana") }
        }
        withInitialEditor("", 0) { editor ->
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitText(editor, "んこん[ぁ") { type("qklx[xxa") }
            key(KeyEvent.KEYCODE_RIGHT_BRACKET)
            awaitText(editor, "んこん[ぁン") { type("q") }
        }

        val grapheme = "A👩‍💻B\r\nxy\r\nZ"
        withInitialEditor(grapheme, 6) { editor ->
            awaitEditorState(editor, grapheme, 0) { key(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, grapheme, 1) { key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, grapheme, 6) { key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, grapheme, 1) { key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, grapheme, 6) { key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "A👩‍💻\r\nxy\r\nZ", 6) { key(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON) }
        }

        withInitialEditor(grapheme, 1) { editor ->
            awaitEditorState(editor, "A\r\nxy\r\nZ", 1) { key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON) }
        }

        // 最終行も削除でき、削除した文字列をクリップボード経由で戻せます。
        withInitialEditor("head\nA👩‍💻B", 6) { editor ->
            awaitEditorState(editor, "head\nA", 6) { key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "head\nA👩‍💻B", 12) { key(KeyEvent.KEYCODE_Y, KeyEvent.META_CTRL_ON) }
        }
        // 入力先のUndo単位に従います。削除と貼り付けが結合されない独立欄で確認します。
        withInitialEditor("head\nA", 6) { editor ->
            awaitEditorState(editor, "head\nA👩‍💻B", 12) { key(KeyEvent.KEYCODE_Y, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "head\nA", 6) { key(KeyEvent.KEYCODE_SLASH, KeyEvent.META_CTRL_ON) }
        }

        // 複数行の列保持と、別ケースで最終行への往復を確認します。
        val lines = "a👩‍💻b\r\nxy\r\nZabc\r\ntail"
        withInitialEditor(lines, 6) { editor ->
            awaitEditorState(editor, lines, 11) { key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, lines, 15) { key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, lines, 11) { key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON) }
        }

        withInitialEditor("abcd", 4) { editor ->
            // C-f が行末で止まった結果は、次の C-b の到達位置で確認します。
            awaitEditorState(editor, "abcd", 3) {
                key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON)
                key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
            }
            awaitEditorState(editor, "abcd", 1) { repeatKey(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abcd", 3) { repeatKey(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON) }
        }

        withInitialEditor("abc", 3) { editor ->
            awaitEditorState(editor, "abc\n", 4) { key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\n", 0) { key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\n", 4) { key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc", 3) { key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\n", 4) { key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\n", 3) { key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc", 3) { key(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON) }
        }

        withInitialEditor("abc\nxyz", 7) { editor ->
            awaitEditorState(editor, "abc\nxyz", 3) { key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\nxyz", 7) { key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\nxy", 6) { key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\nxy", 5) { key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\nx", 5) { key(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON) }
        }
        withInitialEditor("A👩‍💻", 6) { editor ->
            awaitEditorState(editor, "A", 1) { key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "", 0) { key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "\n", 1) { key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON) }
        }

        for (mode in listOf("no_snapshot", "extracted_only", "unknown_offset")) {
            withInitialEditor("abc\nxyz", 7, mode) { editor ->
                awaitEditorState(editor, "abc\nxyz", 3) { key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON) }
                awaitEditorState(editor, "abc\nxyz", 7) { key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON) }
                awaitEditorState(editor, "abc\nxy", 6) { key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON) }
                awaitEditorState(editor, "abc\nxy", 5) { key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON) }
                awaitEditorState(editor, "abc\nx", 5) { key(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON) }
                awaitEditorState(editor, "abc\nx\n", 6) { key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON) }
                awaitEditorState(editor, "abc\nx\n", 5) { key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON) }
            }
        }
        // C-m は commitText の改行フィルターを経由せず、Enter と同じ経路を使います。
        withInitialEditor("abc", 3, "filtered_newline") { editor ->
            awaitEditorState(editor, "abc\n", 4) { key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc\n", 3) { key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON) }
            awaitEditorState(editor, "abc", 3) { key(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON) }
        }

        withInitialEditor("abc\ndef", 2) { editor ->
            physicalMetaBoundary(KeyEvent.KEYCODE_COMMA, editor, "abc\ndef", 0)
            physicalMetaBoundary(KeyEvent.KEYCODE_PERIOD, editor, "abc\ndef", 7)
        }
    }

    private fun withInitialEditor(initial: String, selection: Int,
        connectionMode: String? = null, block: (EditText) -> Unit) =
        withInitialEditor(initial, selection, connectionMode) { editor, _ -> block(editor) }

    private fun withInitialEditor(initial: String, selection: Int,
        connectionMode: String? = null, afterLaunch: (EditText, ActivityScenario<InputTestActivity>) -> Unit) {
        ActivityScenario.launch<InputTestActivity>(
            android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
                .putExtra(InputTestActivity.EXTRA_INITIAL_TEXT, initial)
                .putExtra(InputTestActivity.EXTRA_INITIAL_SELECTION, selection)
                .putExtra(InputTestActivity.EXTRA_CONNECTION_MODE, connectionMode),
        ).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitPhysicalEditorReady(editor, UI_TIMEOUT_MS) { scenario.onActivity { editor.requestFocus() } }
            afterLaunch(editor, scenario)
        }
    }

    private fun openSettings() {
        shell("am start -W -a android.intent.action.VIEW -f 0x14000000 -n $SKK_PACKAGE/.SettingsActivity")
        awaitSettingsTitle(SETTINGS_INDEX_TITLE)
    }

    private fun openCustomizationPage(label: String, title: String = label) {
        tapPreference(label)
        awaitSettingsTitle(title)
    }

    private fun choosePreference(title: String, choice: String) {
        tapPreference(title)
        chooseDialogItem(choice)
        awaitPreferenceValue(title, choice)
    }

    private fun awaitPreferenceValue(title: String, value: String) {
        tapPreference(title, matchesRow = { nodes ->
            nodes.any { it.viewIdResourceName == "android:id/summary" && it.text?.toString() == value }
        }, shouldTap = { false })
    }

    private fun saveCurrentPage() {
        clickPageButton("settings_save", "保存")
        awaitSettingsTitle(SETTINGS_INDEX_TITLE)
    }

    private fun resetPages(vararg pages: String) {
        pages.forEach { page ->
            openCustomizationPage(page)
            clickPageButton("settings_defaults", "標準に戻す")
            clickDialogPositive("標準に戻す")
            awaitSettingsTitle(page)
            saveCurrentPage()
        }
    }

    private fun setText(description: String, value: String, standardPreference: Boolean = false) {
        if (standardPreference) awaitAppText(description)
        fun matches(node: AccessibilityNodeInfo) = if (standardPreference)
            node.viewIdResourceName == "android:id/edit"
        else node.contentDescription?.toString() == description
        val field = awaitNode("入力欄がありません: $description") { root ->
            root.takeIf(::isApp)?.let { app -> descendants(app).firstOrNull { node ->
                node.className?.toString() == EditText::class.java.name &&
                    matches(node) && node.isEditable
            } }
        }
        assertTrue("入力欄を更新できません: $description", field.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            },
        ))
        awaitNode("入力欄の値を確認できません: $description") { root ->
            root.takeIf(::isApp)?.let { app -> descendants(app).firstOrNull { node ->
                node.className?.toString() == EditText::class.java.name &&
                    matches(node) && node.text?.toString() == value
            } }
        }
    }

    private fun switchLabelMatches(node: AccessibilityNodeInfo, label: String): Boolean {
        val text = node.text?.toString()
        return node.className?.toString() == Switch::class.java.name &&
            (text == label || text == "$label ON" || text == "$label OFF")
    }

    private fun setSwitch(text: String, enabled: Boolean) {
        tapPreference(text, matchesRow = { nodes -> nodes.any { it.isCheckable } },
            shouldTap = { nodes -> nodes.first { it.isCheckable }.isChecked != enabled })
        awaitNode("切替項目の値を確認できません: $text") { root ->
            root.takeIf(::isApp)?.let { findPreferenceSwitch(it, text)?.takeIf { node ->
                node.isChecked == enabled
            } }
        }
    }

    private fun findPreferenceSwitch(root: AccessibilityNodeInfo, title: String): AccessibilityNodeInfo? {
        descendants(root).firstOrNull { it.text?.toString() == title }?.let { label ->
            var row: AccessibilityNodeInfo? = label
            repeat(4) {
                descendants(row).firstOrNull { it.isCheckable }?.let { return it }
                row = row?.parent
            }
        }
        return descendants(root).firstOrNull { it.className?.toString() == Switch::class.java.name &&
            it.isCheckable && switchLabelMatches(it, title) }
    }

    private fun tapPreference(
        title: String,
        matchesRow: (List<AccessibilityNodeInfo>) -> Boolean = { true },
        shouldTap: (List<AccessibilityNodeInfo>) -> Boolean = { true },
    ) {
        val device = UiDevice.getInstance(instrumentation)
        awaitSettingsTitle(settingsPage)
        val list = device.wait(Until.findObject(By.res(SKK_PACKAGE, "recycler_view")), UI_TIMEOUT_MS)
            ?: error("設定一覧がありません: $settingsPage")
        fun rowIn(view: UiObject2): AccessibilityNodeInfo? {
            val viewport = view.accessibilityNodeInfo ?: return null
            return (0 until viewport.childCount).mapNotNull(viewport::getChild).firstOrNull { row ->
                val nodes = descendants(row)
                row.isVisibleToUser && row.isEnabled && row.isClickable && matchesRow(nodes) && nodes.any {
                    it.viewIdResourceName == "android:id/title" && it.text?.toString() == title &&
                        it.isEnabled && it.isVisibleToUser
                }
            }
        }
        val condition = Condition<UiObject2, AccessibilityNodeInfo?> { rowIn(it) }
        val row = list.findInVerticalList(Direction.DOWN, ::rowIn) ?: list.findInVerticalList(Direction.UP, ::rowIn)
            ?: list.wait(condition, UI_TIMEOUT_MS)
            ?: throw AssertionError("設定項目を表示できません: $settingsPage / $title\n${settingsWindowSummary()}")
        if (shouldTap(descendants(row))) {
            val hit = Rect().also(row::getBoundsInScreen)
            check(hit.intersect(list.visibleBounds)) { "設定項目が表示範囲外です: $title" }
            assertTrue("設定項目をタップできません: $title", device.click(hit.centerX(), hit.centerY()))
        }
    }

    private fun clickPageButton(id: String, text: String) {
        val button = awaitNode("操作ボタンがありません: $text") { root ->
            root.takeIf(::isApp)?.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/$id")
                ?.firstOrNull { it.isVisibleToUser && it.isEnabled && it.text?.toString() == text }
        }
        assertTrue("操作ボタンを選べません: $text", clickNodeOrParent(button))
    }

    private fun clickDialogPositive(text: String) {
        val node = awaitNode("確認操作がありません: $text") { root ->
            root.takeIf(::isApp)?.findAccessibilityNodeInfosByViewId("android:id/button1")
                ?.firstOrNull { it.text?.toString() == text && it.isEnabled && it.isVisibleToUser }
        }
        assertTrue("確認操作を選べません: $text", clickNodeOrParent(node))
    }

    private fun awaitAppText(text: String) {
        awaitNode("画面表示が更新されません: $text") { root ->
            root.takeIf(::isApp)?.findAccessibilityNodeInfosByText(text)
                ?.firstOrNull { it.isVisibleToUser && it.text?.toString() == text }
        }
    }

    private fun awaitSettingsTitle(title: String) {
        awaitNode("設定画面が表示されません: $title") { root ->
            findSettingsTitle(root, title)
        }
        settingsPage = title
    }

    private fun findSettingsTitle(root: AccessibilityNodeInfo, title: String): AccessibilityNodeInfo? =
        settingsToolbar(root)?.findAccessibilityNodeInfosByText(title)
            ?.firstOrNull { it.isVisibleToUser && it.text?.toString() == title }

    private fun settingsToolbar(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        root.takeIf(::isApp)?.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/settings_top_bar")?.firstOrNull()

    private fun settingsWindowSummary(): String {
        fun summary(root: AccessibilityNodeInfo?): String {
            val views = root?.takeIf(::isApp)?.let(::descendants).orEmpty().asSequence()
                .filter { it.isVisibleToUser && (it.text != null || it.contentDescription != null) }
                .take(30).map { "${it.viewIdResourceName}:${it.text ?: it.contentDescription}" }.toList()
            return "id=${root?.windowId}, package=${root?.packageName}, views=$views"
        }
        val active = summary(automation.rootInActiveWindow)
        val listed = automation.windows.joinToString { window ->
            "id=${window.id}, type=${window.type}, active=${window.isActive}, focused=${window.isFocused}, " +
                summary(window.root)
        }
        return "serviceFlags=${automation.serviceInfo.flags}, active=[$active], listed=[$listed]"
    }

    private fun ActivityScenario<InputTestActivity>.editorStartingWith(hint: String): EditText {
        lateinit var editor: EditText
        onActivity { activity ->
            editor = descendants(activity.window.decorView).filterIsInstance<EditText>().first {
                it.hint.toString().startsWith(hint)
            }
        }
        return editor
    }

    private fun type(value: String) {
        instrumentation.sendStringSync(value)
    }

    private fun key(code: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
    }

    /** 実キーボード同様に Shift/Alt の押下も入力先へ届け、ラッチした選択を検出します。 */
    private fun physicalMetaBoundary(code: Int, editor: EditText, expected: String, cursor: Int) {
        val shiftDownTime = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(shiftDownTime, shiftDownTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0,
            KeyEvent.META_SHIFT_ON, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        val altDownTime = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(altDownTime, altDownTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, 0,
            KeyEvent.META_SHIFT_ON or KeyEvent.META_ALT_ON, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        try {
            key(code, KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON)
            // 修飾キーを離す前に、移動完了と選択がないことを確認します。
            awaitEditorState(editor, expected, cursor)
        } finally {
            instrumentation.sendKeySync(KeyEvent(altDownTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_ALT_LEFT, 0, KeyEvent.META_SHIFT_ON, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                InputDevice.SOURCE_KEYBOARD))
            instrumentation.sendKeySync(KeyEvent(shiftDownTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        }
    }

    private fun awaitForwardedKeyUp(
        scenario: ActivityScenario<InputTestActivity>,
        code: Int,
        action: () -> Unit,
    ): List<KeyEvent> {
        val started = SystemClock.elapsedRealtime()
        val delivered = CountDownLatch(1)
        var first = 0
        try {
            scenario.onActivity { activity ->
                first = activity.receivedKeys.size
                activity.onKeyReceived = { event ->
                    if (event.keyCode == code && event.action == KeyEvent.ACTION_UP) delivered.countDown()
                }
            }
            action()
            val upDelivered = delivered.await(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            var events = emptyList<KeyEvent>()
            scenario.onActivity { activity -> events = activity.receivedKeys.drop(first) }
            if (!upDelivered) {
                throw AssertionError(stepTimeout("キーの配送", "入力先に ${KeyEvent.keyCodeToString(code)} の UP",
                    events.toString(), started, UI_TIMEOUT_MS))
            }
            return events
        } finally {
            scenario.onActivity { it.onKeyReceived = null }
        }
    }

    private fun repeatKey(code: Int, meta: Int) {
        val downTime = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, code, 1, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
    }

    private fun awaitText(view: TextView, expected: String, action: () -> Unit = {}) =
        awaitEditorText(view, expected, UI_TIMEOUT_MS, action)

    private fun awaitEditorState(editor: EditText, expected: String, selection: Int, action: () -> Unit = {}) =
        awaitEditorSelection(editor, expected, selection, selection, action)

    private fun awaitEditorSelection(editor: EditText, expected: String, start: Int, end: Int, action: () -> Unit = {}) {
        val activity = editor.context as InputTestActivity
        var first = 0
        var before = "未観測"
        try {
            expectEditorState(editor, UI_TIMEOUT_MS, "確定済みの編集結果", "本文「$expected」、選択 $start:$end、未確定範囲なし",
                action = {
                    instrumentation.runOnMainSync {
                        before = editor.editorObservation()
                        first = activity.receivedKeys.size
                    }
                    action()
                }) {
                editor.text.toString() == expected && editor.selectionStart == start && editor.selectionEnd == end &&
                    BaseInputConnection.getComposingSpanStart(editor.text) == -1 &&
                    BaseInputConnection.getComposingSpanEnd(editor.text) == -1
            }
        } catch (failure: AssertionError) {
            var forwarded = emptyList<KeyEvent>()
            instrumentation.runOnMainSync { forwarded = activity.receivedKeys.drop(first) }
            throw AssertionError("${failure.message}\n操作前=$before\n入力先のキー=$forwarded\n${settingsWindowSummary()}", failure)
        }
    }

    private fun awaitComposition(editor: EditText, expected: String, start: Int, action: () -> Unit) =
        expectEditorState(editor, UI_TIMEOUT_MS, "未確定の編集結果", "本文「$expected」、未確定範囲 $start:${expected.length}",
            action = action) {
            editor.text.toString() == expected && BaseInputConnection.getComposingSpanStart(editor.text) == start &&
                BaseInputConnection.getComposingSpanEnd(editor.text) == expected.length
        }

    private fun awaitImeStatus(text: String) {
        val started = SystemClock.elapsedRealtime()
        val device = UiDevice.getInstance(instrumentation)
        if (!device.waitForUiState(UI_TIMEOUT_MS) {
                automation.windows.mapNotNull { it.root }.any { root ->
                    root.packageName?.toString() == SKK_PACKAGE &&
                        root.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/input_status").any {
                            it.isVisibleToUser && it.text?.contains(text) == true
                        }
                }
            }) {
            throw AssertionError(stepTimeout("Emacs の編集結果", "IME の通知「$text」",
                settingsWindowSummary(), started, UI_TIMEOUT_MS))
        }
    }

    private fun awaitNode(
        message: String,
        find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo {
        val started = SystemClock.elapsedRealtime()
        return UiDevice.getInstance(instrumentation).wait(Condition<UiDevice, AccessibilityNodeInfo?> {
            settingsRoots().firstNotNullOfOrNull(find)
        }, UI_TIMEOUT_MS) ?: throw AssertionError(
            stepTimeout(message, "前面に対象の設定が表示される", settingsWindowSummary(), started, UI_TIMEOUT_MS),
        )
    }

    private fun settingsRoots(): Sequence<AccessibilityNodeInfo> = sequence {
        // ダイアログが前面なら、背後の設定画面を操作完了として扱いません。
        val active = automation.rootInActiveWindow?.takeIf { isApp(it) && it.isVisibleToUser }
        if (active != null) {
            yield(active)
        } else {
            automation.windows.asSequence()
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused) }
                .mapNotNull { it.root }
                .firstOrNull { isApp(it) && it.isVisibleToUser }
                ?.let { yield(it) }
        }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        val button = generateSequence(node) { it.parent }.firstOrNull { it.isEnabled && it.isClickable }
        return button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun isApp(root: AccessibilityNodeInfo): Boolean = root.packageName?.toString() == SKK_PACKAGE

    private fun descendants(view: View?): List<View> = when (view) {
        null -> emptyList()
        is ViewGroup -> listOf(view) + (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        else -> listOf(view)
    }

    private fun descendants(node: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> = when (node) {
        null -> emptyList()
        else -> listOf(node) + (0 until node.childCount).flatMap { descendants(node.getChild(it)) }
    }

    private fun shell(command: String) {
        val output = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(command),
        ).bufferedReader().use { it.readText() }
        check(output.contains("Status: ok") || output.isNotBlank()) { "設定画面を開始できません: $output" }
    }

    private companion object {
        const val SKK_PACKAGE = "se.haya.skk"
        const val SETTINGS_INDEX_TITLE = "設定"
        const val UI_TIMEOUT_MS = 10_000L
    }
}
