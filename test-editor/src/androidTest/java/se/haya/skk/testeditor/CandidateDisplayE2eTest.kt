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
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.waitForStable
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 狭い画面と大きい文字で、候補領域の寸法と全文表示のキー配送を確認します。 */
@RunWith(AndroidJUnit4::class)
class CandidateDisplayE2eTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation: UiAutomation = instrumentation.awaitUiAutomation().apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }
    private val device = UiDevice.getInstance(instrumentation)
    private val fixtureWords = (1..10).map { "候補$it" }.toSet()

    @Test fun physicalPopupReservesNoBottomSpaceAndTapCommitsOnce() {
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
            awaitPhysicalEditorReady(editor, UI_TIMEOUT_MS) { scenario.onActivity { editor.requestFocus() } }
            instrumentation.runOnMainSync {
                initialHeight = viewport.height
                initialBottomInset = bottomInset()
            }
            openCandidateMenu(editor)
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
                // 本文更新直後は x の選択通知が IME に届く前に戻るキーを送ってしまうことがあります。
                awaitStablePhysicalEditor(editor, UI_TIMEOUT_MS)
                instrumentation.runOnMainSync {
                    assertEquals("候補確定後の本文", selected + "x", editor.text.toString())
                    assertEquals("候補窓を閉じたときに後続の未確定文字が確定されました",
                        selected.length, BaseInputConnection.getComposingSpanStart(editor.text))
                    assertEquals("後続の未確定文字の終端", selected.length + 1,
                        BaseInputConnection.getComposingSpanEnd(editor.text))
                }
                expectEditorState(editor, UI_TIMEOUT_MS, "物理候補がない状態で戻る", "入力先からフォーカスが外れる",
                    action = { key(KeyEvent.KEYCODE_BACK) }) {
                    !editor.hasFocus() || !editor.hasWindowFocus()
                }
            } else {
                commitAndContinue()
            }
        }
    }

    @TargetApi(30)
    private fun awaitHiddenImeInset(editor: EditText, action: () -> Unit) {
        var visible: Boolean? = null
        val started = SystemClock.elapsedRealtime()
        if (!awaitEditorState(editor, UI_TIMEOUT_MS, action = action) {
                visible = editor.rootWindowInsets?.isVisible(WindowInsets.Type.ime())
                visible == false
            }) {
            throw AssertionError(stepTimeout("物理候補を閉じた後の Insets", "IME 非表示",
                "IME 可視=$visible", started, UI_TIMEOUT_MS))
        }
    }

    @Test fun physicalCandidateLongPressShowsAnnotationWithoutCommittingOrStealingFocus() {
        ActivityScenario.launch<InputTestActivity>(
            android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true),
        ).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            val password = scenario.editorStartingWith("パスワード")
            awaitPhysicalEditorReady(editor, UI_TIMEOUT_MS) { scenario.onActivity { editor.requestFocus() } }
            openCandidateMenu(editor)
            val tile = awaitCandidate("a: 候補")
            val selected = Regex("a: (候補[0-9]+)")
                .find(tile.contentDescription.toString())!!.groupValues[1]
            assertTrue(tile.contentDescription.toString().contains("注釈:"))
            val box = Rect().also(tile::getBoundsInScreen)
            assertTrue("物理候補へ長押しを配送できません: $box", device.swipe(box.centerX(), box.centerY(),
                box.centerX(), box.centerY(), 140))
            awaitViewId("candidate_detail_close")
            assertEquals(selected, editorText(editor))
            instrumentation.runOnMainSync {
                assertTrue("長押しで未確定状態が失われました",
                    android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.text) >= 0)
            }
            assertTrue(editorHasFocus(editor))
            assertTrue("注釈を閉じる操作を配送できません", clickNodeOrParent(awaitViewId("candidate_detail_close")))
            awaitCondition("注釈を閉じた後に注釈の操作が消える") { !hasViewId("candidate_detail_close") }
            awaitCommittedCandidate(editor, selected) { key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON) }
            openCandidateMenu(editor, prefix = selected)
            awaitCandidate("a: 候補")
            awaitEditorReady(password, UI_TIMEOUT_MS) { scenario.onActivity { password.requestFocus() } }
            awaitCondition("保護欄への切替後に以前の候補窓が消える") { !hasViewId("candidate_status_container") }
            assertEquals("", editorText(password))
        }
    }

    private fun awaitCandidate(prefix: String): AccessibilityNodeInfo = awaitNode("候補がありません: $prefix") { root ->
        // ページ更新で候補行が入れ替わるため、現在のラベルと可視性をウィンドウに直接問い合わせます。
        root.findAccessibilityNodeInfosByText(prefix).firstOrNull {
            it.refresh() && it.isVisibleToUser && it.isEnabled && !Rect().also(it::getBoundsInScreen).isEmpty &&
                it.contentDescription?.toString()?.startsWith(prefix) == true
        }
    }

    @Test fun menuPageShowsFirstAndLastLabelsWithoutScrolling() {
        ActivityScenario.launch<InputTestActivity>(
            android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true),
        ).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitPhysicalEditorReady(editor, UI_TIMEOUT_MS) { scenario.onActivity { editor.requestFocus() } }
            val (firstInline, secondInline) = openCandidateMenu(editor)
            val firstPage = awaitMenuPage("候補一覧の全行がスクロールなしで可視になりません")
            val initialHead = firstPage.rows.first().word
            assertCandidateBounds(firstPage.bounds)
            assertFalse("一覧に単独候補の表示が重複しています",
                hasViewId("inline_candidate_annotation"))
            awaitEditorText(editor, initialHead, UI_TIMEOUT_MS)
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

    @Test fun savedCandidateLabelsSelectCandidatesAndResetRestoresDefaultSelection() {
        java.io.Closeable {
            openCandidateSettings()
            clickSettingsControl("標準に戻す") { root -> settingsView(root, "settings_defaults") }
            clickSettingsDialogItem("標準に戻しますか？", "標準に戻す", "android.widget.Button")
            saveCustomization()
        }.use {
            openCandidateSettings()
            clickSettingsRow("候補の選択キー") { root -> preferenceRow(root, "候補の選択キー") }
            clickSettingsDialogItem("候補の選択キー", "1234567", "android.widget.CheckedTextView")
            saveCustomization()
            assertPhysicalSelection("1234567")
        }
        assertPhysicalSelection("asdfjkl")
    }

    private fun assertPhysicalSelection(labels: String) {
        val intent = android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
            .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
        ActivityScenario.launch<InputTestActivity>(intent).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitPhysicalEditorReady(editor, UI_TIMEOUT_MS) { scenario.onActivity { editor.requestFocus() } }
            openCandidateMenu(editor)
            val rows = awaitMenuPage("物理候補の一覧が表示されません").rows
            assertTrue("物理候補が7件を超えました", rows.size <= 7)
            assertEquals(labels.take(rows.size), rows.joinToString("") { it.label })
            // 2件以上あれば末尾を選び、先頭の確定や入力そのものと区別します。
            val selected = rows.last()
            awaitCommittedCandidate(editor, selected.word) { type(selected.label) }
        }
    }

    private fun awaitCommittedCandidate(editor: EditText, expected: String, action: () -> Unit) {
        expectEditorState(editor, UI_TIMEOUT_MS, "候補の確定", "本文=「$expected」、未確定範囲なし", action = action) {
            editor.text.toString() == expected && BaseInputConnection.getComposingSpanStart(editor.text) < 0 &&
                BaseInputConnection.getComposingSpanEnd(editor.text) < 0
        }
        awaitCondition("確定後に候補窓が消える") { !hasViewId("candidate_status_container") }
    }

    private fun saveCustomization() {
        clickSettingsControl("保存") { root -> settingsView(root, "settings_save") }
        awaitSettingsPage("設定")
    }

    private fun clickSettingsDialogItem(title: String, label: String, className: String) {
        val item = awaitSettingsNode("確認画面の操作がありません: $title / $label") { root ->
            root.takeIf { visibleText(it, title) != null }?.let { visibleText(it, label) }
                ?.takeIf { it.isEnabled && it.className?.toString() == className }
        }
        assertTrue("確認画面の操作を選べません: $title / $label", clickNodeOrParent(item))
    }

    private fun openCandidateSettings() {
        shell("am start -W -a android.intent.action.VIEW -f 0x14000000 -n $SKK_PACKAGE/.SettingsActivity")
        awaitSettingsPage("設定")
        val title = "候補の表示と選び方"
        clickSettingsRow(title) { root -> preferenceRow(root, title) }
        awaitSettingsPage(title, editable = true)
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

    private fun clickSettingsRow(title: String, target: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?) {
        val label = UiSelector().packageName(SKK_PACKAGE).text(title)
        if (activeSettingsRoot()?.let(target)?.isVisibleToUser != true) {
            val list = UiScrollable(UiSelector().packageName(SKK_PACKAGE).scrollable(true))
            assertTrue("設定一覧に項目がありません: $title", list.scrollIntoView(label))
        }
        clickSettingsControl(title, target)
    }

    private fun clickSettingsControl(description: String, target: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?) {
        val control = awaitSettingsNode("操作できる項目がありません: $description") { root ->
            target(root)?.takeIf { it.isVisibleToUser && it.isEnabled }
        }
        assertTrue("設定項目を押せません: $description", clickNodeOrParent(control))
    }

    private fun openCandidateMenu(editor: EditText, prefix: String = ""): Pair<String, String> {
        // 2回目の変換では長押しの後に確定した本文を残し、その末尾から新しい読みを作ります。
        if (prefix.isEmpty()) key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
        val readings = listOf("t", "て", "てs", "てす", "てすt", "てすと")
        for ((index, key) in "Tesuto".withIndex()) {
            awaitConversion(editor, prefix, "物理候補の読み入力 ${index + 1} 打鍵目「$key」", setOf(readings[index])) {
                type(key.toString())
            }
        }
        val first = awaitConversion(editor, prefix, "最初のインライン候補", fixtureWords) {
            key(KeyEvent.KEYCODE_SPACE)
        }
        assertFalse("インライン候補を物理候補一覧へ表示しました", hasViewId("candidate_status_container"))
        val second = awaitConversion(editor, prefix, "次のインライン候補", fixtureWords - first) {
            key(KeyEvent.KEYCODE_SPACE)
        }
        assertFalse("2番目のインライン候補を物理候補一覧へ表示しました", hasViewId("candidate_status_container"))
        awaitConversion(editor, prefix, "物理候補一覧の先頭", fixtureWords - first - second) {
            key(KeyEvent.KEYCODE_SPACE)
        }
        return first to second
    }

    private fun awaitConversion(
        editor: EditText,
        prefix: String,
        step: String,
        expected: Set<String>,
        action: () -> Unit,
    ): String {
        var observed = ""
        val activity = editor.context as InputTestActivity
        var keyStart = 0
        instrumentation.runOnMainSync { keyStart = activity.receivedKeys.size }
        try {
            expectEditorState(editor, UI_TIMEOUT_MS, step, "確定済みの「$prefix」に続く未確定文字列が $expected のいずれか",
                action = action) {
                val text = editor.text
                observed = text.toString().removePrefix(prefix)
                text.startsWith(prefix) && observed in expected &&
                    BaseInputConnection.getComposingSpanStart(text) == prefix.length &&
                    BaseInputConnection.getComposingSpanEnd(text) == text.length
            }
        } catch (failure: AssertionError) {
            var keys = emptyList<KeyEvent>()
            instrumentation.runOnMainSync { keys = activity.receivedKeys.drop(keyStart) }
            throw AssertionError("${failure.message}、入力先に届いたキー=$keys、窓=${automation.windowObservation()}", failure)
        }
        return observed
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
        instrumentation.sendStringSync(value)
    }

    private fun key(code: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
    }

    private fun awaitViewId(name: String): AccessibilityNodeInfo = awaitNode("表示がありません: $name") { root ->
        root.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/$name").firstOrNull()
    }

    private fun hasViewId(name: String): Boolean = automation.windows.asSequence().mapNotNull { it.root }
        .any { root -> root.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/$name").any { it.isVisibleToUser } }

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
        val started = SystemClock.elapsedRealtime()
        if (!device.waitForUiState(UI_TIMEOUT_MS, condition)) {
            throw AssertionError(stepTimeout("候補表示", message(), "条件未成立、窓=${automation.windowObservation()}",
                started, UI_TIMEOUT_MS))
        }
    }

    private fun awaitNode(message: String, find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        awaitCondition(message) {
            found = automation.windows.asSequence().mapNotNull { it.root }.mapNotNull(find).firstOrNull()
            found != null
        }
        return checkNotNull(found)
    }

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
