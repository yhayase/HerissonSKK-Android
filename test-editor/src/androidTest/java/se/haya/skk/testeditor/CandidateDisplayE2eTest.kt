package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Rect
import android.annotation.TargetApi
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.By
import androidx.test.uiautomator.waitForStable
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

private typealias SettingsAction = (String, Int?, (AccessibilityNodeInfo) -> AccessibilityNodeInfo?) -> Unit

/** 狭い画面と大きい文字で、候補領域の寸法と全文表示のキー配送を確認します。 */
@RunWith(AndroidJUnit4::class)
class CandidateDisplayE2eTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val automation: UiAutomation = instrumentation.uiAutomation.apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }

    @Test fun physicalPopupReservesNoBottomSpaceAndTapCommitsOnce() {
        configurePhysicalCandidateDefaults()
        ActivityScenario.launch<InputTestActivity>(
            android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true),
        ).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            var initialHeight = 0
            var initialBottomInset = 0
            lateinit var viewport: ScrollView
            fun bottomInset(): Int = if (Build.VERSION.SDK_INT >= 30) {
                checkNotNull(editor.rootWindowInsets) { "入力先の表示領域を取得できません" }
                    .getInsets(WindowInsets.Type.ime() or WindowInsets.Type.navigationBars()).bottom
            } else 0
            scenario.onActivity { viewport = descendants(it.window.decorView).filterIsInstance<ScrollView>().first() }
            awaitImeReady(editor) { scenario.onActivity { editor.requestFocus() } }
            instrumentation.runOnMainSync {
                initialHeight = viewport.height
                initialBottomInset = bottomInset()
            }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            type("Tesuto   ")
            val tile = awaitCandidate("a: 候補")
            val selected = Regex("a: (候補[0-9]+)").find(tile.contentDescription.toString())!!.groupValues[1]
            awaitEditorText(editor, selected, UI_TIMEOUT_MS)
            assertCandidateBounds()
            instrumentation.runOnMainSync {
                assertEquals("ポップアップで入力先が縮みました", initialHeight, viewport.height)
                assertEquals("ポップアップで下部の予約領域が増えました", initialBottomInset, bottomInset())
            }
            assertFalse("物理候補と一緒に画面の文字キーが表示されました", automation.windows.asSequence()
                .mapNotNull { it.root }.filter { it.packageName?.toString() == SKK_PACKAGE }
                .flatMap { descendants(it) }.any { it.isVisibleToUser &&
                    it.contentDescription?.toString() in listOf("10キーへ切替", "QWERTYへ切替") })
            assertTrue(editorHasFocus(editor))
            assertFalse(hasViewId("candidate_full_detail"))
            val bounds = Rect().also(awaitCandidate("a: $selected")::getBoundsInScreen)
            val commitAndContinue = {
                awaitCommittedCandidate(editor, selected) { check(device.click(bounds.centerX(), bounds.centerY())) }
                awaitEditorText(editor, selected + "x", UI_TIMEOUT_MS) { type("x") }
                assertTrue(editorHasFocus(editor))
            }
            if (Build.VERSION.SDK_INT in 30..32) {
                awaitHiddenImeInset(editor, commitAndContinue)
                instrumentation.runOnMainSync {
                    assertEquals("候補窓を閉じたときに後続の未確定文字が確定されました",
                        selected.length, BaseInputConnection.getComposingSpanStart(editor.text))
                }
                assertTrue("物理候補がないときに戻る操作が入力先へ届きません",
                    awaitEditorState(editor, UI_TIMEOUT_MS, action = { key(KeyEvent.KEYCODE_BACK) }) {
                        !editor.hasFocus() || !editor.hasWindowFocus()
                    })
            } else {
                commitAndContinue()
            }
        }
    }

    @TargetApi(30)
    private fun awaitHiddenImeInset(editor: EditText, action: () -> Unit) {
        val hidden = CountDownLatch(1)
        var actionFinished = false
        fun observe() {
            if (actionFinished && editor.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false) hidden.countDown()
        }
        try {
            instrumentation.runOnMainSync {
                editor.setOnApplyWindowInsetsListener { view, insets ->
                    view.post(::observe)
                    view.onApplyWindowInsets(insets)
                }
            }
            action()
            instrumentation.runOnMainSync {
                actionFinished = true
                observe()
            }
            assertTrue("候補とモードが消えた後も IME の表示状態が残っています", hidden.await(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS))
        } finally {
            instrumentation.runOnMainSync { editor.setOnApplyWindowInsetsListener(null) }
        }
    }

    @Test fun physicalCandidateLongPressShowsAnnotationWithoutCommittingOrStealingFocus() {
        configurePhysicalCandidateDefaults()
        ActivityScenario.launch<InputTestActivity>(
            android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true),
        ).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            val password = scenario.editorStartingWith("パスワード")
            awaitImeReady(editor) { scenario.onActivity { editor.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            type("Tesuto   ")
            val tile = awaitCandidate("a: 候補")
            val selected = Regex("a: (候補[0-9]+)")
                .find(tile.contentDescription.toString())!!.groupValues[1]
            assertTrue(tile.contentDescription.toString().contains("注釈:"))
            val box = Rect().also(tile::getBoundsInScreen)
            device.swipe(box.centerX(), box.centerY(),
                box.centerX(), box.centerY(), 140)
            awaitViewId("candidate_detail_close")
            assertEquals(selected, editorText(editor))
            instrumentation.runOnMainSync {
                assertTrue("長押しで未確定状態が失われました",
                    android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.text) >= 0)
            }
            assertTrue(editorHasFocus(editor))
            assertTrue(clickNodeOrParent(awaitViewId("candidate_detail_close")))
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitCondition("確定後も候補窓が残っています") { !hasViewId("candidate_status_container") }
            assertEquals(selected, editorText(editor))
            type("Tesuto   ")
            awaitCandidate("a: 候補")
            scenario.onActivity { password.requestFocus() }
            awaitCondition("保護欄へ候補を持ち越しました") { !hasViewId("candidate_status_container") }
            assertEquals("", editorText(password))
        }
    }

    private fun awaitCandidate(prefix: String): AccessibilityNodeInfo = awaitNode("候補がありません: $prefix") { root ->
        // ページ更新で候補行が入れ替わるため、現在のラベルと可視性をウィンドウに直接問い合わせます。
        root.findAccessibilityNodeInfosByText(prefix).firstOrNull {
            it.isVisibleToUser && it.contentDescription?.toString()?.startsWith(prefix) == true
        }
    }

    @Test fun menuPageShowsFirstAndLastLabelsWithoutScrolling() {
        configurePhysicalCandidateDefaults()
        val fixtureWords = (1..10).map { "候補$it" }.toSet()
        ActivityScenario.launch<InputTestActivity>(
            android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true),
        ).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitImeReady(editor) { scenario.onActivity { editor.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            check(awaitEditorState(editor, UI_TIMEOUT_MS, action = { type("Tesuto ") }) {
                editor.text.toString() in fixtureWords
            }) { "最初のインライン候補が入力先へ表示されません" }
            val firstInline = editorText(editor)
            assertFalse("インライン候補を物理候補一覧へ表示しました",
                hasViewId("candidate_status_container"))
            check(awaitEditorState(editor, UI_TIMEOUT_MS, action = { key(KeyEvent.KEYCODE_SPACE) }) {
                val displayed = editor.text.toString()
                displayed in fixtureWords && displayed != firstInline
            }) { "次のインライン候補へ進みません" }
            val secondInline = editorText(editor)
            assertFalse("2番目のインライン候補を物理候補一覧へ表示しました",
                hasViewId("candidate_status_container"))
            key(KeyEvent.KEYCODE_SPACE)
            val firstPage = awaitMenuPage("候補一覧の全行がスクロールなしで可視になりません")
            val initialHead = firstPage.rows.first().word
            assertCandidateBounds(firstPage.bounds)
            assertFalse("一覧に単独候補の表示が重複しています",
                hasViewId("inline_candidate_annotation"))
            assertEquals(initialHead, editorText(editor))
            val firstPageWords = firstPage.rows.map { it.word }
            assertTrue("インライン候補が候補メニューへ再表示されました",
                firstPageWords.none { it == firstInline || it == secondInline })
            key(KeyEvent.KEYCODE_SPACE)
            val nextPage = awaitMenuPage("次ページへ進みません") { it.rows.first().word != initialHead }
            assertTrue("隣接する候補ページが重複しています",
                firstPageWords.toSet().intersect(nextPage.rows.map { it.word }.toSet()).isEmpty())
            type("x")
            val restoredPage = awaitMenuPage("前ページで元の候補ページへ戻りません") {
                it.rows.first().word == initialHead
            }
            assertEquals("前ページで同じ候補境界を復元しません", firstPageWords,
                restoredPage.rows.map { it.word })
            val seen = mutableSetOf<String>()
            var page = restoredPage
            var lastHead = initialHead
            var registered = false
            for (attempt in 0 until 10) {
                val rows = page.rows
                assertTrue("候補ラベルの上限を超えています", rows.size <= 7)
                assertEquals("候補ラベルがページ内の順序と一致しません", "asdfjkl".take(rows.size),
                    rows.joinToString("") { it.label })
                assertTrue("物理候補が縦に並んでいません",
                    rows.zipWithNext().all { (first, second) -> second.screenBounds.top >= first.screenBounds.bottom })
                rows.forEach {
                    assertTrue("候補タイルの読み上げに注釈がありません", it.description.contains("注釈:"))
                    assertTrue("ページ送りで同じ候補を再表示しました: ${it.word}", seen.add(it.word))
                }
                lastHead = rows.first().word
                key(KeyEvent.KEYCODE_SPACE)
                var observedPage: MenuPage? = null
                awaitCondition({ "次ページまたは登録へ進みません（候補一覧 $observedPage）" }) {
                    val roots = automation.windows.mapNotNull { it.root }
                    registered = roots.any { it.findAccessibilityNodeInfosByText("単語登録").isNotEmpty() }
                    if (registered) return@awaitCondition true
                    val current = readMenuPage(roots)
                    observedPage = current
                    if (current == null || current.rows.isEmpty() || current.rows.first().word == lastHead) {
                        return@awaitCondition false
                    }
                    page = current
                    true
                }
                if (registered) break
                page = stableMenuPage()
            }
            assertTrue("末尾ページの次が登録になりません", registered)
            assertEquals("インラインで表示した2候補を除く8候補が一覧にそろいません",
                fixtureWords - setOf(firstInline, secondInline), seen)
            key(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON)
            awaitMenuPage("登録を中止しても元の候補ページへ戻りません") { it.rows.first().word == lastHead }
            awaitCommittedCandidate(editor, lastHead) { type("a") }
        }
    }

    private data class MenuRow(
        val label: String,
        val word: String,
        val description: String,
        val visible: Boolean,
        val screenBounds: Rect,
        val parentBounds: Rect,
    )

    private data class MenuPage(val bounds: Rect, val windowBounds: Rect?, val rows: List<MenuRow>) {
        fun hasFullyVisibleRows(): Boolean {
            if (windowBounds != null && (bounds.left != windowBounds.left || bounds.top != windowBounds.top)) {
                return false
            }
            return rows.isNotEmpty() && rows.all {
                it.visible && !it.screenBounds.isEmpty && bounds.contains(it.screenBounds) &&
                    it.screenBounds.width() == it.parentBounds.width() &&
                    it.screenBounds.height() == it.parentBounds.height() &&
                    (windowBounds == null || windowBounds.contains(it.screenBounds))
            }
        }
    }

    private fun readMenuPage(roots: List<AccessibilityNodeInfo>): MenuPage? {
        val container = roots.asSequence().filter { it.packageName?.toString() == SKK_PACKAGE }
            .flatMap { it.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/candidate_status_container").asSequence() }
            .firstOrNull() ?: return null
        // ページ更新で行が入れ替わるため、現在の一覧を読み上げ用ラベルで問い合わせます。
        // 可視性で絞り込まず、表示領域に収まらない行も検証します。
        val rows = container.findAccessibilityNodeInfosByText("候補").mapNotNull { node ->
            val description = node.contentDescription?.toString() ?: return@mapNotNull null
            val match = CANDIDATE_MENU_LABEL.matchEntire(description) ?: return@mapNotNull null
            MenuRow(match.groupValues[1], match.groupValues[2], description, node.isVisibleToUser,
                Rect().also(node::getBoundsInScreen), Rect().also(node::getBoundsInParent))
        }
        // Android 11 では窓とノードの座標がずれることがあるので、ウィンドウの領域も確認します。
        val windowBounds = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
            val window = container.window ?: return null
            Rect().also(window::getBoundsInScreen)
        } else null
        return MenuPage(Rect().also(container::getBoundsInScreen), windowBounds, rows)
    }

    private fun awaitMenuPage(message: String, matches: (MenuPage) -> Boolean = { true }): MenuPage {
        var observedPage: MenuPage? = null
        awaitCondition({ "$message（候補一覧 $observedPage）" }) {
            observedPage = readMenuPage(automation.windows.mapNotNull { it.root })
            observedPage?.let { it.rows.isNotEmpty() && matches(it) } == true
        }
        return stableMenuPage().also { assertTrue(message, matches(it)) }
    }

    private fun stableMenuPage(): MenuPage {
        val container = device.wait(Until.findObject(By.res(SKK_PACKAGE, "candidate_status_container")), UI_TIMEOUT_MS)
            ?: error("候補一覧がありません")
        val layout = container.waitForStable(UI_TIMEOUT_MS, requireStableScreenshot = false)
        check(!layout.isTimeout) { "候補一覧の配置が安定しません" }
        val page = checkNotNull(readMenuPage(automation.windows.mapNotNull { it.root })) { "候補一覧が閉じました" }
        val scale = instrumentation.targetContext.resources.configuration.fontScale
        assertTrue("全候補が表示領域内に収まりません: ${device.displayWidth}×${device.displayHeight}, 文字倍率=$scale, $page",
            page.hasFullyVisibleRows())
        return page
    }

    @Test fun keyboardOnlyCustomizationNavigationSaveDiscardAndReset() {
        enableStatusDisplay()
        openCandidateSettings(::focusAndPressEnter)

        // 既存の有効なカスタム割当てが候補ラベルと競合しないよう、退避済み設定から
        // 試験用の標準値へ物理キーだけで移してから変更・保存を確認します。
        resetCustomization(::focusAndPressEnter)
        openCandidateSettings(::focusAndPressEnter)

        val original = selectedCandidateLabels()
        assertEquals("標準候補ラベルを読み取れません", "asdfjkl", original)
        val replacement = if (original == "asdfjkl") "1234567" else "asdfjkl"
        setCandidateLabelsWithKeyboard(replacement)
        saveCustomization(::focusAndPressEnter)

        // 保存した値を別画面で読み直し、次の未保存変更が破棄されることを確認します。
        openCandidateSettings(::focusAndPressEnter)
        assertEquals("保存した候補ラベルを再読込できません", replacement, selectedCandidateLabels())
        setCandidateLabelsWithKeyboard(original)
        settingsKey(KeyEvent.KEYCODE_BACK)
        pressSettingsDialogButton(::focusAndPressEnter, "変更を保存しますか？", "破棄")
        awaitSettingsPage("設定")

        openCandidateSettings(::focusAndPressEnter)
        assertEquals("破棄した値が保存されてしまいました", replacement, selectedCandidateLabels())
        assertPhysicalSelection(replacement)
        openCandidateSettings(::focusAndPressEnter)
        resetCustomization(::focusAndPressEnter)
        openCandidateSettings(::focusAndPressEnter)
        assertEquals("標準候補ラベルへ戻りません", "asdfjkl", selectedCandidateLabels())
        assertPhysicalSelection("asdfjkl")
    }

    private fun assertPhysicalSelection(labels: String) {
        val intent = android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
            .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
        ActivityScenario.launch<InputTestActivity>(intent).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitImeReady(editor) { scenario.onActivity { editor.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            type("Tesuto   ")
            val rows = awaitMenuPage("物理候補の一覧が表示されません").rows
            assertTrue("物理候補が7件を超えました", rows.size <= 7)
            assertEquals(labels.take(rows.size), rows.joinToString("") { it.label })
            // 2件以上あれば末尾を選び、先頭の確定や入力そのものと区別します。
            val selected = rows.last()
            awaitCommittedCandidate(editor, selected.word) { type(selected.label) }
        }
    }

    private fun awaitCommittedCandidate(editor: EditText, expected: String, action: () -> Unit) {
        check(awaitEditorState(editor, UI_TIMEOUT_MS, action = action) {
            editor.text.toString() == expected && BaseInputConnection.getComposingSpanStart(editor.text) < 0 &&
                BaseInputConnection.getComposingSpanEnd(editor.text) < 0
        }) { "候補を確定できません: $expected" }
        assertTrue("確定後も候補窓が残っています",
            device.wait(Until.gone(By.res(SKK_PACKAGE, "candidate_status_container")), UI_TIMEOUT_MS))
    }

    private fun configurePhysicalCandidateDefaults() {
        openCandidateSettings(::clickSettingsRow)
        resetCustomization(::clickSettingsControl)
        enableStatusDisplay()
    }

    private fun resetCustomization(activate: SettingsAction) {
        activate("標準に戻す", null) { root -> settingsView(root, "settings_defaults") }
        pressSettingsDialogButton(
            activate, "標準に戻しますか？", "標準に戻す",
            "この画面の設定を標準値に戻します。保存するまでは反映されません。",
        )
        awaitSettingsNode("標準値が下書きに反映されません") { root ->
            settingsView(root, "settings_status")?.takeIf {
                it.isVisibleToUser && it.text?.toString() == "標準値を表示しています。保存すると反映します。"
            }
        }
        saveCustomization(activate)
    }

    private fun saveCustomization(activate: SettingsAction) {
        activate("保存", null) { root -> settingsView(root, "settings_save") }
        awaitSettingsPage("設定")
    }

    private fun pressSettingsDialogButton(activate: SettingsAction, title: String, label: String, message: String? = null) {
        val target = { root: AccessibilityNodeInfo ->
            root.takeIf { visibleText(it, title) != null && (message == null || visibleText(it, message) != null) }
                ?.let { visibleText(it, label) }
                ?.takeIf { it.className?.toString() == "android.widget.Button" }
        }
        val button = device.wait(Condition<UiDevice, AccessibilityNodeInfo?> {
            settingsApplicationRoots().firstNotNullOfOrNull(target)
        }, UI_TIMEOUT_MS) ?: throw AssertionError("確認画面の操作がありません: $title / $label\n${settingsWindowState()}")
        activate("$title / $label", button.windowId, target)
    }

    private fun openCandidateSettings(activate: SettingsAction) {
        // 保存・破棄後の戻り先は別途確認し、次の操作は設定の起動完了後に始めます。
        openSettings()
        val title = "候補の表示と選び方"
        activate(title, null) { root -> preferenceRow(root, title) }
        awaitSettingsPage(title, editable = true)
    }

    private fun openSettings() {
        shell("am start -W -a android.intent.action.VIEW -f 0x14000000 -n $SKK_PACKAGE/.SettingsActivity")
        awaitSettingsPage("設定")
    }

    private fun setCandidateLabelsWithKeyboard(expected: String) {
        val title = "候補の選択キー"
        focusAndPressEnter(title) { root -> preferenceRow(root, title) }
        val choices = { root: AccessibilityNodeInfo ->
            root.takeIf { visibleText(it, title) != null }?.let { dialog ->
                descendants(dialog).firstOrNull { list ->
                    list.className?.toString() == "android.widget.ListView" && visibleText(list, expected) != null
                }
            }
        }
        awaitSettingsNode("候補ラベルの選択肢がありません: $expected", choices)
        focusWithTab("候補ラベルの一覧", target = choices)
        // Tab は一覧全体にフォーカスを移し、ラジオ項目間の移動には方向キーを使います。
        fun selected(): String? {
            val root = activeSettingsRoot() ?: return null
            val list = choices(root) ?: return null
            return descendants(list).firstOrNull {
                it.isVisibleToUser && it.isEnabled && it.isSelected
            }?.text?.toString()
        }
        val direction = if (expected == "1234567") KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        val visited = mutableSetOf<String?>()
        var current = selected()
        while (current != expected) {
            check(visited.add(current)) { "候補ラベルの選択が一巡しました: $current" }
            val previous = current
            settingsKey(direction)
            awaitCondition("方向キーで候補ラベルが移動しません: $previous → $expected") {
                current = selected()
                current != null && current != previous
            }
        }
        settingsKey(KeyEvent.KEYCODE_ENTER)
        awaitSettingsNode("候補ラベルの変更が下書きに反映されません: $expected") { root ->
            val dirty = settingsView(root, "settings_status")?.let {
                it.isVisibleToUser && it.text?.toString() == "変更はまだ保存されていません"
            } == true
            candidateLabels(root)?.takeIf { dirty && it.text?.toString() == expected }
        }
    }

    private fun selectedCandidateLabels(): String =
        awaitSettingsNode("候補ラベルの現在値が読めません", ::candidateLabels).text.toString()

    private fun candidateLabels(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        descendants(preferenceRow(root, "候補の選択キー")).firstOrNull {
            it.isVisibleToUser && (it.text?.toString() == "asdfjkl" || it.text?.toString() == "1234567")
        }

    private fun preferenceRow(root: AccessibilityNodeInfo, title: String): AccessibilityNodeInfo? {
        val label = descendants(root).firstOrNull { it.text?.toString() == title } ?: return null
        var current: AccessibilityNodeInfo? = label
        repeat(5) {
            current?.takeIf { it.isClickable }?.let { return it }
            current = current?.parent
        }
        return null
    }

    private fun focusAndPressEnter(
        description: String,
        windowId: Int? = null,
        target: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ) {
        focusWithTab(description, windowId, target)
        settingsKey(KeyEvent.KEYCODE_ENTER)
    }

    private fun focusWithTab(
        description: String,
        windowId: Int? = null,
        target: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ) {
        val visited = mutableSetOf<AccessibilityNodeInfo?>()
        fun inputRoot() = if (windowId == null) activeSettingsRoot()
            else settingsApplicationRoots().firstOrNull { it.windowId == windowId }
        var root = device.wait(Condition<UiDevice, AccessibilityNodeInfo?> {
            inputRoot()?.takeIf {
                windowId == null || settingsInputFocus(it) != null ||
                    automation.windows.any { window -> window.id == windowId && window.isFocused }
            }
        }, UI_TIMEOUT_MS) ?: throw AssertionError("設定画面のフォーカスがありません: $description\n${settingsWindowState()}")
        var focused = settingsInputFocus(root)
        while (target(root)?.let { hasSettingsFocus(it, focused) } != true) {
            check(visited.size < 96 && visited.add(focused)) { "Tab の移動範囲に対象がありません: $description" }
            val previous = focused
            settingsKey(KeyEvent.KEYCODE_TAB)
            awaitCondition("Tab で次の設定項目へ移動できません: $description") {
                inputRoot()?.let {
                    root = it
                    focused = settingsInputFocus(it)
                }
                focused != null && focused != previous
            }
        }
    }

    private fun settingsInputFocus(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf {
            it.windowId == root.windowId && it.refresh() && it.isFocused && it.isEnabled && it.isVisibleToUser
        }

    private fun hasSettingsFocus(control: AccessibilityNodeInfo, focused: AccessibilityNodeInfo?): Boolean =
        control.refresh() && control.isEnabled && control.isVisibleToUser &&
            generateSequence(focused) { it.parent }.any { it == control }

    private fun settingsApplicationRoots(): Sequence<AccessibilityNodeInfo> = sequence {
        automation.rootInActiveWindow?.let { yield(it) }
        yieldAll(automation.windows.asSequence().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .mapNotNull { it.root })
    }.filter { it.packageName?.toString() == SKK_PACKAGE }.distinctBy { it.windowId }

    private fun settingsWindowState(): String = automation.windows.joinToString("\n") { window ->
        val root = window.root
        val labels = descendants(root).filter { it.isVisibleToUser }.mapNotNull { it.text ?: it.contentDescription }.take(16)
        "窓=${window.id}, package=${root?.packageName}, active=${window.isActive}, focused=${window.isFocused}, " +
            "入力フォーカス=${root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.text}, 表示=$labels"
    }

    private fun activeSettingsRoot(): AccessibilityNodeInfo? = automation.windows.asSequence()
        .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive && it.isFocused }
        .mapNotNull { it.root }
        .firstOrNull { it.packageName?.toString() == SKK_PACKAGE }

    private fun settingsView(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/$id").firstOrNull()

    private fun visibleText(root: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByText(text).firstOrNull { it.isVisibleToUser && it.text?.toString() == text }

    private fun awaitSettingsNode(
        message: String,
        find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo {
        var result: AccessibilityNodeInfo? = null
        awaitCondition({ "$message\n${settingsWindowState()}" }) {
            result = activeSettingsRoot()?.let(find)
            result != null
        }
        return checkNotNull(result)
    }

    private fun awaitSettingsPage(title: String, editable: Boolean = false) {
        awaitSettingsNode("設定画面の準備ができません: $title") { root ->
            settingsView(root, "settings_top_bar")?.let { visibleText(it, title) }?.takeIf {
                !editable || listOf("settings_defaults", "settings_save").all { id ->
                    settingsView(root, id)?.let { it.isVisibleToUser && it.isEnabled } == true
                }
            }
        }
    }

    private fun clickSettingsRow(title: String, windowId: Int? = null, target: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?) {
        val label = UiSelector().packageName(SKK_PACKAGE).text(title)
        if (activeSettingsRoot()?.let(target)?.isVisibleToUser != true) {
            val list = UiScrollable(UiSelector().packageName(SKK_PACKAGE).scrollable(true))
            assertTrue("設定一覧に項目がありません: $title", list.scrollIntoView(label))
        }
        clickSettingsControl(title, windowId, target)
    }

    private fun clickSettingsControl(description: String, windowId: Int? = null, target: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?) {
        val control = device.wait(Condition<UiDevice, AccessibilityNodeInfo?> {
            val root = if (windowId == null) activeSettingsRoot()
                else settingsApplicationRoots().firstOrNull { it.windowId == windowId }
            root?.let(target)?.takeIf { it.isVisibleToUser && it.isEnabled }
        }, UI_TIMEOUT_MS) ?: throw AssertionError("操作できる項目がありません: $description\n${settingsWindowState()}")
        assertTrue("設定項目を押せません: $description", clickNodeOrParent(control))
    }

    private fun enableStatusDisplay() {
        openSettings()
        val title = "画面キーボードとモード表示"
        clickSettingsRow(title) { root -> preferenceRow(root, title) }
        awaitSettingsPage(title, editable = true)
        val control = awaitSettingsNode("状態表示の設定がありません") { root ->
            findPreferenceSwitch(root, "入力モードを表示する")?.takeIf { it.isVisibleToUser && it.isEnabled }
        }
        if (!control.isChecked) assertTrue("状態表示を有効にできません", clickNodeOrParent(control))
        awaitSettingsNode("状態表示が有効になりません") { root ->
            findPreferenceSwitch(root, "入力モードを表示する")?.takeIf { it.isChecked }
        }
        saveCustomization(::clickSettingsControl)
    }

    private fun findPreferenceSwitch(root: AccessibilityNodeInfo, title: String): AccessibilityNodeInfo? {
        val label = descendants(root).firstOrNull { it.text?.toString() == title } ?: return null
        var row: AccessibilityNodeInfo? = label
        repeat(4) {
            descendants(row).firstOrNull { it.isCheckable }?.let { return it }
            row = row?.parent
        }
        return null
    }

    private fun awaitImeReady(editor: EditText, focus: () -> Unit) {
        check(awaitEditorState(editor, UI_TIMEOUT_MS, action = focus) {
            val manager = editor.context.getSystemService(InputMethodManager::class.java)
            editor.hasFocus() && editor.hasWindowFocus() && editor.isAttachedToWindow &&
                manager.isActive(editor) && manager.isAcceptingText
        }) { "入力欄の接続が準備できません" }
        device.waitForIdle()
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

    private fun type(value: String) {
        KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(value.toCharArray())!!
            .forEach(instrumentation::sendKeySync)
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

    /** 別アプリの公開設定画面へは UiAutomation の権限で物理キーを配送します。 */
    private fun settingsKey(code: Int) {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        assertTrue("設定画面へキー押下を配送できません: $code", automation.injectInputEvent(down, true))
        assertTrue("設定画面へキー解放を配送できません: $code", automation.injectInputEvent(up, true))
    }

    private fun awaitViewId(name: String): AccessibilityNodeInfo = awaitNode("表示がありません: $name") { root ->
        root.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/$name").firstOrNull()
    }

    private fun hasViewId(name: String): Boolean = automation.windows.asSequence().mapNotNull { it.root }
        .any { it.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/$name").isNotEmpty() }

    private fun assertCandidateBounds(
        bounds: Rect = Rect().also(awaitViewId("candidate_status_container")::getBoundsInScreen),
    ) {
        val display = device
        assertTrue("候補領域が画面幅を超えています: $bounds", bounds.width() <= display.displayWidth)
        assertTrue("候補領域が画面高の40%を超えています: $bounds / ${display.displayHeight}",
            bounds.height() <= (display.displayHeight * .4f).toInt() + 2)
    }

    private fun editorText(editor: EditText): String {
        var result = ""
        instrumentation.runOnMainSync { result = editor.text.toString() }
        return result
    }

    private fun editorHasFocus(editor: EditText): Boolean {
        var result = false
        instrumentation.runOnMainSync { result = editor.hasFocus() && editor.hasWindowFocus() }
        return result
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) =
        awaitCondition({ message }, condition)

    private fun awaitCondition(message: () -> String, condition: () -> Boolean) {
        check(device.waitForUiState(UI_TIMEOUT_MS, condition)) { message() }
    }

    private fun awaitNode(message: String, find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo =
        device.wait(Condition<UiDevice, AccessibilityNodeInfo?> {
            automation.windows.asSequence().mapNotNull { it.root }.mapNotNull(find).firstOrNull()
        }, UI_TIMEOUT_MS) ?: throw AssertionError(message)

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        val target = generateSequence(node) { it.parent }.firstOrNull { it.isEnabled && it.isClickable }
        return target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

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
        android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
    }

    private companion object {
        const val SKK_PACKAGE = "se.haya.skk"
        val CANDIDATE_MENU_LABEL = Regex("(.): (候補[0-9]+).*")
        const val UI_TIMEOUT_MS = 10_000L
    }
}
