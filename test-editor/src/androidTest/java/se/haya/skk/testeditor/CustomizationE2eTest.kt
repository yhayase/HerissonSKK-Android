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
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 専用エミュレーターで、公開設定画面から保存した入力規則を実際の IME で確認します。 */
@RunWith(AndroidJUnit4::class)
class CustomizationE2eTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation: UiAutomation = instrumentation.uiAutomation.apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }

    private var settingsPage = SETTINGS_INDEX_TITLE

    @Test fun publicCustomizationSaveAppliesToNewEditorAndResetRestoresDefaults() {
        openSettings()
        // 既存の個人設定を各ページで標準値へ戻し、独自割当てが試験へ混ざらないようにします。
        resetPages("ローマ字の打ち方", "句読点と記号", "キー操作とEmacs編集", "候補の表示と選び方")

        enableStatusDisplay()
        withInitialEditor("abc", 1) { editor ->
            key(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)
            awaitEditorSelection(editor, "abc", 0, 3)
        }
        openSettings()
        openCustomizationPage("ローマ字の打ち方")

        // 標準表を UI から複製し、既存の ka 規則だけを置き換えます。
        choosePreference("ローマ字規則", "カスタム")
        tapPreference("標準規則をコピーして編集")
        tapPreference("ka → か")
        awaitNode("打つ文字が ka の規則を開けません") { root ->
            root.takeIf(::isApp)?.let(::descendants)?.firstOrNull {
                it.isVisibleToUser && it.isEditable && it.contentDescription?.toString() == "打つ文字" &&
                    it.text?.toString() == "ka"
            }
        }
        setText("入力される文字", "か゚")
        clickDialogPositive("変更")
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
        openCustomizationPage("キー操作とEmacs編集")
        choosePreference("Emacs キーバインド", "IME とアプリ")
        tapPreference("半角カナ")
        setText("半角カナ", "C-S-Q", standardPreference = true)
        clickDialogPositive(instrumentation.targetContext.getString(android.R.string.ok))
        tapPreference("かな種別切替")
        setText("かな種別切替", "U-]", standardPreference = true)
        clickDialogPositive(instrumentation.targetContext.getString(android.R.string.ok))
        saveCurrentPage()
        openCustomizationPage("ローマ字の打ち方")
        choosePreference("ローマ字規則", "AZIK")
        saveCurrentPage()

        assertAzikAndEmacsEditing()
        WebEditorAssertions.run(instrumentation)

        openSettings()
        resetPages("ローマ字の打ち方", "句読点と記号", "キー操作とEmacs編集", "候補の表示と選び方")
    }

    @Test fun emacsModeAndAppOverrideSelectTheWholeEditingScope() {
        openSettings()
        resetPages("ローマ字の打ち方", "キー操作とEmacs編集", "候補の表示と選び方")
        selectTestAppMode("全体設定に従う")
        selectGlobalEmacsMode("IME とアプリ")
        assertEmacsScope(internal = true, external = true)

        // 全体が有効でも、アプリ別の選択が IME 内を含む範囲全体を置き換えます。
        selectTestAppMode("無効")
        assertEmacsScope(internal = false, external = false)

        selectTestAppMode("全体設定に従う")
        openSettings()
        resetPages("キー操作とEmacs編集")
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
                scenario.onActivity { editor.requestFocus() }
                awaitImeReady(editor)
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                if (composing) {
                    type("Ka")
                    awaitText(editor, "か")
                }
                if (composing) {
                    key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
                    type("ta")
                    key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                    awaitText(editor, if (internal) "たか" else "かた")
                } else {
                    // 無効時の Android 標準 C-a は全選択、有効時は Emacs の行頭移動です。
                    key(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)
                    awaitEditorSelection(editor, "abc", 0, if (external) 0 else 3)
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
            scenario.onActivity { editor.requestFocus() }
            awaitImeReady(editor)
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            type("ka.")
            awaitText(editor, expected)
        }
    }

    private fun assertStandardSymbolsMarkersAndQuote() {
        withInitialEditor("", 0) { editor ->
            type("zhzjzkzlz.z/fafifefo")
            awaitText(editor, "←↓↑→…・ふぁふぃふぇふぉ")
        }
        withInitialEditor("", 0) { editor ->
            type("Nihon")
            awaitText(editor, "▽にほn")
            key(KeyEvent.KEYCODE_SPACE)
            awaitText(editor, "▼日本")
            key(KeyEvent.KEYCODE_SPACE)
            awaitText(editor, "▼二本")
            key(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON)
            awaitText(editor, "▽にほn")
            key(KeyEvent.KEYCODE_SPACE)
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitText(editor, "日本")
            type("Ka")
            awaitText(editor, "日本▽か")
            key(KeyEvent.KEYCODE_Q, KeyEvent.META_CTRL_ON)
            awaitText(editor, "日本か")
            key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON)
            awaitText(editor, "日本か")
        }
        ActivityScenario.launch<InputTestActivity>(
            android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true),
        ).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            scenario.onActivity { editor.requestFocus() }
            awaitImeReady(editor)
            scenario.onActivity { it.receivedKeys.clear() }
            repeatKey(KeyEvent.KEYCODE_Q, KeyEvent.META_CTRL_ON)
            repeatKey(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON)
            scenario.onActivity { activity ->
                assertTrue(activity.receivedKeys.none { it.keyCode == KeyEvent.KEYCODE_Q })
                val quoted = activity.receivedKeys.filter { it.keyCode == KeyEvent.KEYCODE_N }
                assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), quoted.map { it.action })
                assertTrue(quoted.all { it.isCtrlPressed })
                assertEquals(1, quoted[1].repeatCount)
            }
        }
    }

    private fun assertEnterAndKillSemantics() {
        // 外部へ送信しない専用欄で、検索・送信とも Enter と C-m の通知を比較します。
        for (hint in listOf("検索", "送信")) {
            ActivityScenario.launch<InputTestActivity>(InputTestActivity::class.java).use { scenario ->
                val editor = scenario.editorStartingWith(hint)
                scenario.onActivity { editor.requestFocus() }
                awaitImeReady(editor)
                type("l")
                type("abc")
                awaitText(editor, "abc")
                key(KeyEvent.KEYCODE_ENTER)
                val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
                var count = 0
                while (SystemClock.uptimeMillis() < deadline && count < 1) {
                    scenario.onActivity { count = it.editorActionCount }
                    SystemClock.sleep(POLL_MS)
                }
                assertEquals(1, count)
                scenario.onActivity { it.receivedKeys.clear() }
                key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON)
                val secondDeadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
                while (SystemClock.uptimeMillis() < secondDeadline && count < 2) {
                    scenario.onActivity { count = it.editorActionCount }
                    SystemClock.sleep(POLL_MS)
                }
                assertEquals(2, count)
                awaitText(editor, "abc")
                scenario.onActivity { activity ->
                    val enter = activity.receivedKeys.filter { it.keyCode == KeyEvent.KEYCODE_ENTER }
                    assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), enter.map { it.action })
                    assertTrue(enter.none { it.isCtrlPressed || it.isShiftPressed || it.isAltPressed })
                    assertTrue(activity.receivedKeys.none { it.keyCode == KeyEvent.KEYCODE_M })
                }
            }
        }
        withInitialEditor("abc\ndef", 1) { editor ->
            key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "a\ndef", 1)
            key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "adef", 1)
            key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "a", 1)
            key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "a", 1)
            key(KeyEvent.KEYCODE_Y, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\ndef", 7)
            key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\ndef", 6)
            key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\nde", 6)
            key(KeyEvent.KEYCODE_Y, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\ndef", 7)
        }
        for (backspace in listOf(KeyEvent.KEYCODE_DEL to 0, KeyEvent.KEYCODE_H to KeyEvent.META_CTRL_ON)) {
            withInitialEditor("", 0) { editor ->
                type("Nihon")
                key(KeyEvent.KEYCODE_SPACE)
                awaitText(editor, "▼日本")
                key(backspace.first, backspace.second)
                awaitText(editor, "日")
            }
        }
        withInitialEditor("", 0) { editor ->
            type("K")
            key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON)
            awaitText(editor, "▽")
            key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON)
            awaitText(editor, "")
        }
    }

    private fun assertAzikAndEmacsEditing() {
        withInitialEditor("", 0) { editor ->
            key(KeyEvent.KEYCODE_Q, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)
            type("kana")
            awaitText(editor, "ｶﾅ")
        }
        withInitialEditor("", 0) { editor ->
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            type("qklx[xxa")
            awaitText(editor, "んこん[ぁ")
            key(KeyEvent.KEYCODE_RIGHT_BRACKET)
            type("q")
            awaitText(editor, "んこん[ぁン")
        }

        val grapheme = "A👩‍💻B\r\nxy\r\nZ"
        withInitialEditor(grapheme, 6) { editor ->
            key(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, grapheme, 0)
            key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, grapheme, 1)
            key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, grapheme, 6)
            key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, grapheme, 1)
            key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, grapheme, 6)
            key(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "A👩‍💻\r\nxy\r\nZ", 6)
        }

        withInitialEditor(grapheme, 1) { editor ->
            key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "A\r\nxy\r\nZ", 1)
        }

        // 最終行も削除でき、削除した文字列をクリップボード経由で戻せます。
        withInitialEditor("head\nA👩‍💻B", 6) { editor ->
            key(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "head\nA", 6)
            key(KeyEvent.KEYCODE_Y, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "head\nA👩‍💻B", 12)
        }
        // 入力先のUndo単位に従います。削除と貼り付けが結合されない独立欄で確認します。
        withInitialEditor("head\nA", 6) { editor ->
            key(KeyEvent.KEYCODE_Y, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "head\nA👩‍💻B", 12)
            key(KeyEvent.KEYCODE_SLASH, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "head\nA", 6)
        }

        // 複数行の列保持と、別ケースで最終行への往復を確認します。
        val lines = "a👩‍💻b\r\nxy\r\nZabc\r\ntail"
        withInitialEditor(lines, 6) { editor ->
            key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, lines, 11)
            key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, lines, 15)
            key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, lines, 11)
        }

        withInitialEditor("abcd", 4) { editor ->
            key(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abcd", 4)
            key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abcd", 3)
            repeatKey(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abcd", 1)
            repeatKey(KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abcd", 3)
        }

        withInitialEditor("abc", 3) { editor ->
            key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\n", 4)
            key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\n", 0)
            key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\n", 4)
            key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc", 3)
            key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\n", 4)
            key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\n", 3)
            key(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc", 3)
        }

        withInitialEditor("abc\nxyz", 7) { editor ->
            key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\nxyz", 3)
            key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\nxyz", 7)
            key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\nxy", 6)
            key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\nxy", 5)
            key(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\nx", 5)
        }
        withInitialEditor("A👩‍💻", 6) { editor ->
            key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "A", 1)
            key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "", 0)
            key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "\n", 1)
        }

        for (mode in listOf("no_snapshot", "extracted_only", "unknown_offset")) {
            withInitialEditor("abc\nxyz", 7, mode) { editor ->
                key(KeyEvent.KEYCODE_P, KeyEvent.META_CTRL_ON)
                awaitEditorState(editor, "abc\nxyz", 3)
                key(KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON)
                awaitEditorState(editor, "abc\nxyz", 7)
                key(KeyEvent.KEYCODE_H, KeyEvent.META_CTRL_ON)
                awaitEditorState(editor, "abc\nxy", 6)
                key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
                awaitEditorState(editor, "abc\nxy", 5)
                key(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON)
                awaitEditorState(editor, "abc\nx", 5)
                key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON)
                awaitEditorState(editor, "abc\nx\n", 6)
                key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
                awaitEditorState(editor, "abc\nx\n", 5)
            }
        }
        // C-m は commitText の改行フィルターを経由せず、Enter と同じ経路を使います。
        withInitialEditor("abc", 3, "filtered_newline") { editor ->
            key(KeyEvent.KEYCODE_M, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\n", 4)
            key(KeyEvent.KEYCODE_B, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc\n", 3)
            key(KeyEvent.KEYCODE_D, KeyEvent.META_CTRL_ON)
            awaitEditorState(editor, "abc", 3)
        }

        withInitialEditor("abc\ndef", 2) { editor ->
            physicalMetaBoundary(KeyEvent.KEYCODE_COMMA, editor, "abc\ndef", 0)
            awaitEditorState(editor, "abc\ndef", 0)
            physicalMetaBoundary(KeyEvent.KEYCODE_PERIOD, editor, "abc\ndef", 7)
            awaitEditorState(editor, "abc\ndef", 7)
        }
    }

    private fun withInitialEditor(initial: String, selection: Int,
        connectionMode: String? = null, block: (EditText) -> Unit) {
        ActivityScenario.launch<InputTestActivity>(
            android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
                .putExtra(InputTestActivity.EXTRA_INITIAL_TEXT, initial)
                .putExtra(InputTestActivity.EXTRA_INITIAL_SELECTION, selection)
                .putExtra(InputTestActivity.EXTRA_CONNECTION_MODE, connectionMode),
        ).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            scenario.onActivity { editor.requestFocus() }
            awaitImeReady(editor)
            block(editor)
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
    }

    private fun saveCurrentPage() {
        clickPageButton("settings_save", "保存")
        awaitSettingsTitle(SETTINGS_INDEX_TITLE)
    }

    private fun resetPages(vararg pages: String) {
        pages.forEach { page ->
            openCustomizationPage(page)
            clickPageButton("settings_defaults", "標準に戻す")
            awaitAppText("この画面の設定を標準値に戻します。保存するまでは反映されません。")
            clickDialogPositive("標準に戻す")
            awaitAppText("標準値を表示しています。保存すると反映します。")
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

    private data class PreferencePosition(val windowId: Int, val rows: List<Pair<Int, Rect>>)

    private fun preferencePosition(list: AccessibilityNodeInfo): PreferencePosition {
        // 同じタイトルが残ったまま移動する場合も、行番号と画面上の位置で判別します。
        val rows = buildList {
            for (index in 0 until list.childCount) {
                val row = list.getChild(index) ?: continue
                if (row.refresh() && row.isVisibleToUser) {
                    add((row.collectionItemInfo?.rowIndex ?: index) to Rect().also(row::getBoundsInScreen))
                }
            }
        }
        return PreferencePosition(list.windowId, rows)
    }

    private fun tapPreference(
        title: String,
        matchesRow: (List<AccessibilityNodeInfo>) -> Boolean = { true },
        shouldTap: (List<AccessibilityNodeInfo>) -> Boolean = { true },
    ) {
        val device = UiDevice.getInstance(instrumentation)
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        var direction = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        var visibleTitles = emptyList<String>()
        var beforeScroll: PreferencePosition? = null
        var lastPosition: PreferencePosition? = null
        var stableSince = 0L
        device.waitForIdle((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L))
        while (SystemClock.uptimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            val list = root?.takeIf { findSettingsTitle(it, settingsPage) != null }
                ?.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/recycler_view")
                ?.firstOrNull { it.refresh() && it.isVisibleToUser && it.collectionInfo != null }
            val position = list?.let(::preferencePosition)
            val now = SystemClock.uptimeMillis()
            if (now >= deadline) break
            if (position != lastPosition) {
                lastPosition = position
                stableSince = now
            }
            // スクロール要求の受理直後は元の位置のままです。移動と、その後の静止を別々に待ちます。
            if (list != null && position != null && position.rows.isNotEmpty() && position != beforeScroll &&
                now - stableSince >= VIEWPORT_STABLE_MS) {
                beforeScroll = null
                val viewport = Rect().also(list::getBoundsInScreen)
                val titles = mutableListOf<String>()
                for (index in 0 until list.childCount) {
                    val row = list.getChild(index) ?: continue
                    val nodes = descendants(row)
                    val label = nodes.firstOrNull {
                        it.viewIdResourceName == "android:id/title" && it.refresh() && it.isVisibleToUser
                    } ?: continue
                    titles += label.text.toString()
                    if (label.text?.toString() != title || !label.isEnabled || !row.isClickable ||
                        !row.isEnabled || !matchesRow(nodes)) continue
                    val hit = Rect().also(label::getBoundsInScreen)
                    if (!hit.intersect(viewport) || !hit.intersect(Rect().also(row::getBoundsInScreen))) continue
                    if (SystemClock.uptimeMillis() >= deadline) break
                    if (shouldTap(nodes)) {
                        assertTrue("設定項目をタップできません: $settingsPage / $title ($hit)",
                            device.click(hit.centerX(), hit.centerY()))
                    }
                    return
                }
                visibleTitles = titles
                if (list.actionList.none { it.id == direction }) {
                    direction = if (direction == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
                if (SystemClock.uptimeMillis() >= deadline) break
                if (list.actionList.any { it.id == direction } && list.performAction(direction)) {
                    beforeScroll = position
                }
            }
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("設定項目を表示できません: $settingsPage / $title, 表示中=$visibleTitles, 移動待ち=${beforeScroll != null}, " +
            settingsWindowSummary())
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

    private fun enableStatusDisplay() {
        openCustomizationPage("画面キーボードとモード表示")
        setSwitch("入力モードを表示する", true)
        saveCurrentPage()
    }

    private fun awaitImeReady(editor: EditText) {
        instrumentation.waitForIdleSync()
        val device = UiDevice.getInstance(instrumentation)
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            if (selectedIme() == SKK_IME && isServedEditor(editor)) {
                device.waitForIdle()
                if (selectedIme() == SKK_IME && isServedEditor(editor)) return
            }
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("SKK と入力欄の接続が準備できません。selected=${selectedIme()}, " +
            "served=${isServedEditor(editor)}")
    }

    private fun selectedIme(): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand("settings get secure default_input_method"),
    ).bufferedReader().use { it.readText().trim() }

    private fun isServedEditor(editor: EditText): Boolean {
        var served = false
        instrumentation.runOnMainSync {
            // カーソル位置の通知は表示に応じて要求されるため、入力接続は IMM で確認します。
            served = editor.hasFocus() && editor.hasWindowFocus() && editor.isAttachedToWindow &&
                editor.context.getSystemService(InputMethodManager::class.java).isActive(editor)
        }
        return served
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
        instrumentation.waitForIdleSync()
    }

    private fun key(code: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.waitForIdleSync()
    }

    /** 実キーボード同様に Shift/Alt の押下も入力先へ届け、ラッチした選択を検出します。 */
    private fun physicalMetaBoundary(code: Int, editor: EditText, expected: String, cursor: Int) {
        val now = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0,
            KeyEvent.META_SHIFT_ON, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, 0,
            KeyEvent.META_SHIFT_ON or KeyEvent.META_ALT_ON, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        try {
            key(code, KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON)
            // 修飾キーを離す前に、移動完了と選択がないことを確認します。
            awaitEditorState(editor, expected, cursor)
        } finally {
            instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_ALT_LEFT, 0, KeyEvent.META_SHIFT_ON, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                InputDevice.SOURCE_KEYBOARD))
            instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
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
        instrumentation.waitForIdleSync()
    }

    private fun awaitText(view: TextView, expected: String) {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline && text(view) != expected) SystemClock.sleep(POLL_MS)
        assertEquals("設定した入力規則または句読点が反映されません", expected, text(view))
    }

    private fun awaitEditorState(editor: EditText, expected: String, selection: Int) {
        awaitEditorSelection(editor, expected, selection, selection)
    }

    private fun awaitEditorSelection(editor: EditText, expected: String, start: Int, end: Int) {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            var actualText = ""
            var actualStart = -1
            var actualEnd = -1
            instrumentation.runOnMainSync {
                actualText = editor.text.toString()
                actualStart = editor.selectionStart
                actualEnd = editor.selectionEnd
            }
            if (actualText == expected && actualStart == start && actualEnd == end) return
            SystemClock.sleep(POLL_MS)
        }
        var actual = ""
        instrumentation.runOnMainSync {
            actual = "${editor.text} [${editor.selectionStart}, ${editor.selectionEnd}]"
        }
        throw AssertionError("編集結果が一致しません: expected=$expected [$start, $end], actual=$actual")
    }

    private fun text(view: TextView): String {
        var value = ""
        instrumentation.runOnMainSync { value = view.text.toString() }
        return value
    }

    private fun awaitNode(
        message: String,
        find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + UI_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            settingsRoots().firstNotNullOfOrNull(find)?.let { return it }
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("$message\n${settingsWindowSummary()}")
    }

    private fun settingsRoots(): Sequence<AccessibilityNodeInfo> = sequence {
        // ウィンドウ一覧に設定がまだ載っていない遷移中も、現在の画面を先に調べます。
        val active = automation.rootInActiveWindow?.takeIf { isApp(it) && it.isVisibleToUser }
        if (active != null) yield(active)
        // ダイアログの背後に見える Activity を、操作後の画面として扱わないようにします。
        automation.windows.asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused) }
            .mapNotNull { it.root }
            .filter { isApp(it) && it.isVisibleToUser && it.windowId != active?.windowId }
            .firstOrNull()?.let { yield(it) }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isEnabled && current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = current.parent
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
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
        const val SKK_IME = "$SKK_PACKAGE/.SkkInputMethodService"
        const val SETTINGS_INDEX_TITLE = "設定"
        const val UI_TIMEOUT_MS = 10_000L
        const val VIEWPORT_STABLE_MS = 150L
        const val POLL_MS = 25L
    }
}
