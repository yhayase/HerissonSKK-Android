package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.InputDevice
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 実IMEの公開タッチUIだけで、変換・登録・保護入力・IME選択を確認します。 */
@RunWith(AndroidJUnit4::class)
class TouchInputTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.awaitUiAutomation().apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }
    private val device = UiDevice.getInstance(instrumentation)

    @Test fun predictionTapOffersContinuationAndAcceptsFurtherTyping() = withExtendedPredictionThroughSettings(instrumentation) {
            val intent = android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
            withCandidateEditor(intent, false) { _, editor ->
                touchRomaji("Hana")
                awaitText(editor, "はな")
                tap("花")
                awaitText(editor, "花")
                awaitNoComposition(editor)
                tap("の")
                awaitText(editor, "花の")
                awaitNoComposition(editor)
                tap("a")
                awaitText(editor, "花のあ")
            }
    }

    @Test fun everydayKatakanaPredictionsCanBeCommittedFromTheFirstPage() = withExtendedPredictionThroughSettings(instrumentation) {
        val intent = android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
            .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
        // QWERTY の標準ローマ字規則では zn で長音を入力します。
        for ((keys, reading, surface) in listOf(
            Triple("Kiznbo", "きーぼ", "キーボード"),
            Triple("Messe", "めっせ", "メッセージ"),
        )) {
            withCandidateEditor(intent, false) { _, editor ->
                awaitText(editor, "")
                touchRomaji(keys)
                awaitText(editor, reading)
                var candidate: AccessibilityNodeInfo? = null
                awaitCondition("最初の予測候補ページで「$surface」を選べる") {
                    val rows = findVisibleImeId("candidate_status_container") ?: return@awaitCondition false
                    candidate = accessibilityDescendants(rows).firstOrNull { node ->
                        node.refresh() && node.isVisibleToUser && node.isEnabled && node.isClickable &&
                            (node.text?.toString() == surface || node.contentDescription?.toString() == surface) &&
                            !Rect().also(node::getBoundsInScreen).isEmpty
                    }
                    candidate != null
                }
                val bounds = Rect().also(checkNotNull(candidate)::getBoundsInScreen)
                assertTrue("「$surface」のタップを配送できません: $bounds", device.click(bounds.centerX(), bounds.centerY()))
                awaitText(editor, surface)
                awaitNoComposition(editor)
            }
        }
    }

    @Test fun directAndContinuationPredictionsResizeTheEditor() = withExtendedPredictionThroughSettings(instrumentation) {
        val intent = android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
            .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
        for (tenKey in listOf(false, true)) {
            withCandidateEditor(intent, tenKey) { scenario, editor ->
                val initial = awaitEmptyCandidateGeometry(scenario, tenKey)
                if (tenKey) {
                    tapKeyboard("は")
                    tapKeyboard("な")
                } else touchRomaji("hana")
                awaitText(editor, "はな")
                // 読み入力を開始せず、確定済みのかなを置き換える直入力予測を確認します。
                awaitNoComposition(editor)
                awaitNode("花", exact = true, actionable = true)
                awaitVisibleCandidateGeometry(scenario, tenKey, initial)
                tap("花")
                awaitText(editor, "花")
                awaitNoComposition(editor)
                // 続きの予測では、確定済みの「花」に「の」を追記します。
                val previous = awaitNode("の", exact = true, actionable = true)
                awaitVisibleCandidateGeometry(scenario, tenKey, initial)
                tap("の")
                awaitText(editor, "花の")
                awaitNoComposition(editor)
                // 確定前の候補が消え、注釈の長押しに対応する新しい候補項目が操作可能になるまで待ちます。
                awaitCondition("「の」の確定後に候補一覧が更新され、「花の」に続く候補が操作可能になる") {
                    if (previous.refresh()) return@awaitCondition false
                    val rows = findVisibleImeId("candidate_status_container") ?: return@awaitCondition false
                    accessibilityDescendants(rows).any { node ->
                        node != previous && node.isLongClickable && node.refresh() && node.isVisibleToUser &&
                            node.isEnabled && node.isClickable && !node.contentDescription.isNullOrEmpty() &&
                            !Rect().also(node::getBoundsInScreen).isEmpty
                    }
                }
                awaitVisibleCandidateGeometry(scenario, tenKey, initial)
                // カーソルを動かして候補を閉じ、入力欄の表示領域が元に戻ることを確認します。
                scenario.onActivity { editor.setSelection(0) }
                awaitEmptyCandidateGeometry(scenario, tenKey, initial)
                scenario.onActivity { editor.setSelection(editor.length()) }
                tapKeyboard(if (tenKey) "あ" else "a")
                awaitText(editor, "花のあ")
            }
        }
    }

    @Test fun pendingDirectRomajiPredictionsReplaceOnlyTheirInput() = withExtendedPredictionThroughSettings(instrumentation) {
        val intent = android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
            .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
        withCandidateEditor(intent, false) { _, editor ->
            touchRomaji("ak")
            awaitText(editor, "あk")
            tapKeyboard("⌫")
            awaitText(editor, "あ")
            awaitNoComposition(editor)
            val beforeK = firstTouchableCandidate()
            tapKeyboard("k")
            awaitText(editor, "あk")
            tapAcrossPredictionPages("あくまで", beforeK)
            awaitText(editor, "あくまで")
            awaitNoComposition(editor)

            val beforeHana = firstTouchableCandidate()
            touchRomaji("Hana")
            awaitText(editor, "あくまではな")
            tapAcrossPredictionPages("花", beforeHana)
            awaitText(editor, "あくまで花")
            awaitNoComposition(editor)
            val beforeN = firstTouchableCandidate()
            tapKeyboard("n")
            awaitText(editor, "あくまで花n")
            tapAcrossPredictionPages("の", beforeN)
            awaitText(editor, "あくまで花の")
            awaitNoComposition(editor)
        }
    }

    private fun firstTouchableCandidate(): AccessibilityNodeInfo? = findVisibleImeId("candidate_status_container")
        ?.let { rows -> accessibilityDescendants(rows).firstOrNull { it.isVisibleToUser && it.isLongClickable && it.isClickable } }

    private fun tapAcrossPredictionPages(label: String, previous: AccessibilityNodeInfo?) {
        var old = previous
        val seenPages = linkedSetOf<String>()
        while (true) {
            var first: AccessibilityNodeInfo? = null
            awaitCondition("候補「$label」を探すため候補ページが更新される") {
                first = firstTouchableCandidate()
                first != null && old?.refresh() != true
            }
            val candidate = checkNotNull(first)
            if (findNode(label, exact = true, visibleOnly = true, actionable = true) != null) {
                tap(label)
                return
            }
            val firstLabel = candidate.contentDescription.toString()
            assertTrue("候補「$label」が見つからず、候補ページが重複しました: $seenPages", seenPages.add(firstLabel))
            assertTrue("候補「$label」が見つかりません: $seenPages",
                findNode("次の候補ページ", exact = true, visibleOnly = true, actionable = true) != null)
            old = candidate
            tap("次の候補ページ")
        }
    }

    /** 実際の別アプリの座標配送と表示領域を、両配列・座標通知不可の入力先で確認します。 */
    @Test fun candidateTransitionsPreserveHostTouchAndKeyboardGeometry() = withExtendedPredictionThroughSettings(instrumentation, physical = true, block = ::checkCandidateTransitions)

    private fun checkCandidateTransitions() {
        var diagnostics = "開始前"
        try {
            for (noAnchor in listOf(false, true)) {
                for (tenKey in listOf(false, true)) {
                    val intent = android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                        .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
                        .putExtra(InputTestActivity.EXTRA_CONNECTION_MODE, if (noAnchor) "no_anchor" else "")
                    withCandidateEditor(intent, tenKey) { scenario, editor ->
                        val firstKey = if (tenKey) "入力面切替" else "q"
                        val boundary = awaitEmptyCandidateGeometry(scenario, tenKey)
                        val boundaryKey = checkNotNull(boundary.key)
                        val boundaryRegion = checkNotNull(boundary.keyRow)
                        val hostFrame = Rect()
                        scenario.onActivity { it.window.decorView.getGlobalVisibleRect(hostFrame) }
                        // 空の候補用ウィンドウが透明でもタッチを奪う退行を、ホストへの配送で検出します。
                        val x = boundaryKey.centerX()
                        val y = boundaryRegion.top - 1
                        diagnostics = "noAnchor=$noAnchor tenKey=$tenKey display=${device.displayWidth}x${device.displayHeight} " +
                            "boundary=$boundary host=$hostFrame tap=($x,$y)"
                        assertTrue("境界直上の座標が入力先ウィンドウ外です: $diagnostics", hostFrame.contains(x, y))
                        val touchDelivered = CountDownLatch(1)
                        scenario.onActivity { activity ->
                            activity.onTouchDown = { touchX, touchY ->
                                if (kotlin.math.abs(touchX - x) <= 1f && kotlin.math.abs(touchY - y) <= 1f) {
                                    touchDelivered.countDown()
                                }
                            }
                        }
                        val started = SystemClock.elapsedRealtime()
                        try {
                            assertTrue("境界直上へ座標タップを配送できません: $diagnostics", device.click(x, y))
                            if (!touchDelivered.await(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                                var last = "未観測"
                                scenario.onActivity { last = it.receivedTouchDowns.toString() }
                                throw AssertionError(stepTimeout("空候補領域へのタップ", "入力先に ($x,$y) が届く",
                                    last, started, UI_TIMEOUT_MS))
                            }
                        } finally {
                            scenario.onActivity {
                                it.onTouchDown = null
                                diagnostics += " received=${it.receivedTouchDowns}"
                            }
                        }
                        // ホストでのタップ位置に依存せず、同じ入力接続へ戻します。
                        requestKeyboard(editor, firstKey)
                        // 境界タップで別の入力欄が選ばれた場合の再配置と、候補による変化を区別します。
                        val initial = awaitEmptyCandidateGeometry(scenario, tenKey)
                        diagnostics += " refocused=$initial"
                        fun candidatesAdjacent() {
                            val frame = checkNotNull(awaitVisibleCandidateGeometry(scenario, tenKey, initial).candidateRows)
                            var caretOverlapsRows = false
                            if (!noAnchor) {
                                scenario.onActivity {
                                    val location = IntArray(2).also(editor::getLocationOnScreen)
                                    val line = editor.layout.getLineForOffset(editor.selectionStart)
                                    val caretX = location[0] + editor.totalPaddingLeft +
                                        editor.layout.getPrimaryHorizontal(editor.selectionStart).toInt() - editor.scrollX
                                    val caretY = location[1] + editor.totalPaddingTop +
                                        editor.layout.getLineBaseline(line) - editor.scrollY
                                    caretOverlapsRows = frame.contains(caretX, caretY)
                                    diagnostics = diagnostics.substringBefore(" caret=") +
                                        " caret=($caretX,$caretY) rows=$frame overlap=$caretOverlapsRows"
                                }
                            }
                            if (noAnchor || caretOverlapsRows) assertCompositionPreviewVisible(frame)
                        }
                        // 入力方式と独立した同じ読みを送り、候補UIの配列差だけを比較します。
                        instrumentation.sendStringSync("Ni")
                        awaitText(editor, "に")
                        awaitNode("日本", exact = false)
                        candidatesAdjacent()
                        instrumentation.sendStringSync("honn")
                        awaitText(editor, "にほん")
                        candidatesAdjacent()
                        tapConversionSpace()
                        awaitNode("次の候補ページ", exact = true)
                        candidatesAdjacent()
                        val conversion = awaitNode("日本", exact = false, actionable = true)
                        val now = SystemClock.uptimeMillis()
                        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_G,
                            0, KeyEvent.META_CTRL_ON))
                        instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                            KeyEvent.KEYCODE_G, 0, KeyEvent.META_CTRL_ON))
                        awaitText(editor, "にほん")
                        awaitCondition("変換を取り消した後に通常変換の候補が読みの予測候補へ置き換わる") {
                            val next = findNode("日本", exact = false, visibleOnly = true, actionable = true)
                            next != null && next != conversion && !conversion.refresh()
                        }
                        candidatesAdjacent()
                        tapTextPrefix("日本")
                        awaitText(editor, "日本")
                        awaitNoComposition(editor)
                        scenario.onActivity { editor.setSelection(0) }
                        awaitEmptyCandidateGeometry(scenario, tenKey, initial)
                        scenario.onActivity { editor.setSelection(editor.length()) }
                        tapKeyboard(if (tenKey) "あ" else "a")
                        awaitText(editor, "日本あ")
                        scenario.onActivity {
                            assertEquals("候補確定で入力先アクションが配送されました", 0, it.editorActionCount)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            val windows = automation.windows.joinToString("\n") { window ->
                val bounds = Rect().also(window::getBoundsInScreen)
                "type=${window.type} bounds=$bounds root=${window.root?.packageName}"
            }
            saveScreenshot("candidate-transition-failure.png")
            val file = java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "candidate-transition-failure.xml")
            device.dumpWindowHierarchy(file)
            throw AssertionError("${error.message}\n$diagnostics\n$windows", error)
        }
    }

    private data class CandidateGeometry(
        val key: Rect?,
        val keyRow: Rect?,
        val candidateRows: Rect?,
        val viewport: Rect,
        val imeTop: Int?,
    )

    private fun candidateGeometry(scenario: ActivityScenario<InputTestActivity>, tenKey: Boolean): CandidateGeometry {
        val key = findNode(if (tenKey) "入力面切替" else "q", exact = true, visibleOnly = true, actionable = true,
            windowType = AccessibilityWindowInfo.TYPE_INPUT_METHOD)
        val peer = if (tenKey) "か" else "w"
        // ボタンの上余白ではなく、複数の文字キーを持つ最初の行の境界を測ります。
        val row = generateSequence(key?.parent) { it.parent }.firstOrNull { ancestor ->
            accessibilityDescendants(ancestor).any { node ->
                node.isVisibleToUser && (node.text?.toString() == peer || node.contentDescription?.toString() == peer)
            }
        }
        val rows = findVisibleImeId("candidate_status_container")
        val viewport = Rect()
        var imeTop: Int? = null
        scenario.onActivity { activity ->
            val decor = activity.window.decorView
            descendants(decor).filterIsInstance<ScrollView>().first().getGlobalVisibleRect(viewport)
            if (Build.VERSION.SDK_INT >= 30) {
                val insets = decor.rootWindowInsets
                if (insets?.isVisible(WindowInsets.Type.ime()) == true) {
                    imeTop = activity.windowManager.currentWindowMetrics.bounds.bottom -
                        insets.getInsets(WindowInsets.Type.ime()).bottom
                }
            }
        }
        return CandidateGeometry(key?.let { Rect().also(it::getBoundsInScreen) },
            row?.let { Rect().also(it::getBoundsInScreen) }, rows?.let { Rect().also(it::getBoundsInScreen) },
            viewport, imeTop)
    }

    private fun awaitEmptyCandidateGeometry(
        scenario: ActivityScenario<InputTestActivity>,
        tenKey: Boolean,
        initial: CandidateGeometry? = null,
    ): CandidateGeometry = device.awaitUiStep(UI_TIMEOUT_MS, "候補非表示時の配置",
        initial?.toString() ?: "候補がなく、入力欄と文字キーが表示される",
        observe = { candidateGeometry(scenario, tenKey) }) { geometry ->
        geometry.key != null && geometry.keyRow != null && geometry.candidateRows == null &&
            !geometry.viewport.isEmpty && (Build.VERSION.SDK_INT < 30 || geometry.imeTop == geometry.keyRow.top) &&
            (initial == null || geometry == initial)
    }

    private fun awaitVisibleCandidateGeometry(
        scenario: ActivityScenario<InputTestActivity>,
        tenKey: Boolean,
        initial: CandidateGeometry,
    ): CandidateGeometry = device.awaitUiStep(UI_TIMEOUT_MS, "候補表示時の配置",
        "キーと文字行は $initial と同じ座標で、候補行は文字行の直上、入力欄は候補行より上",
        observe = { candidateGeometry(scenario, tenKey) }) { geometry ->
        val rows = geometry.candidateRows
        rows != null && !rows.isEmpty && rows.top >= 0 && rows.right <= device.displayWidth &&
            geometry.key == initial.key && geometry.keyRow == initial.keyRow &&
            kotlin.math.abs(rows.bottom - checkNotNull(initial.keyRow).top) <= 1 &&
            !geometry.viewport.isEmpty && geometry.viewport.bottom <= rows.top &&
            geometry.viewport.bottom < initial.viewport.bottom &&
            (Build.VERSION.SDK_INT < 30 || geometry.imeTop == rows.top)
    }

    private fun withCandidateEditor(
        intent: android.content.Intent,
        tenKey: Boolean,
        block: (ActivityScenario<InputTestActivity>, EditText) -> Unit,
    ) {
        ActivityScenario.launch<InputTestActivity>(intent).use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            requestKeyboard(editor)
            awaitKey("q")
            // 途中で検査に失敗しても、入力先を閉じる前に公開操作で配列を戻します。
            Closeable {
                if (tenKey) {
                    tap("QWERTYへ切替")
                    awaitKey("q")
                }
            }.use {
                if (tenKey) tap("10キーへ切替")
                block(scenario, editor)
            }
        }
    }

    private fun tapConversionSpace() {
        var control: AccessibilityNodeInfo? = null
        awaitCondition("画面キーボードの変換キーがありません") {
            control = automation.windows.sortedBy {
                if (it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) 0 else 1
            }.mapNotNull { it.root }.filter { it.packageName?.toString() == SKK_PACKAGE }
                .flatMap { accessibilityDescendants(it).toList() }.firstOrNull { node ->
                    node.isVisibleToUser && node.isEnabled && node.isClickable &&
                        listOf(node.text, node.contentDescription).any {
                            it?.toString() in listOf("変換", "空白", "␣")
                        }
                }
            control != null
        }
        val bounds = Rect().also(checkNotNull(control)::getBoundsInScreen)
        assertTrue("変換キーの座標が空です", !bounds.isEmpty)
        assertTrue("変換キーへタップを配送できません: $bounds", device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun assertCompositionPreviewVisible(rows: Rect) {
        var windows = ""
        var frames = emptyList<Rect>()
        try {
            // Android は操作不可の窓を読み上げツリーから除くため、実ウィンドウの表示と保護属性を検査します。
            awaitCondition("候補行の直上に可視で FLAG_SECURE の読みプレビュー窓がありません: $rows") {
                val currentRows = findVisibleImeId("candidate_status_container")?.let { node ->
                    Rect().also(node::getBoundsInScreen)
                } ?: return@awaitCondition false
                val preview = findVisibleImeId("candidate_composition_preview")
                val previewBounds = preview?.let { node -> Rect().also(node::getBoundsInScreen) }
                // 読みプレビューは別の窓で描画されるため、候補行に続いて表示されるまで待ちます。
                windows = shell("dumpsys window windows")
                val boxes = windows.split(Regex("(?m)^  Window #\\d+ ")).filter {
                    it.substringBefore("\n").contains("SKK 候補") && it.contains("package=$SKK_PACKAGE ") &&
                        (preview != null || it.contains("NOT_TOUCHABLE")) && it.contains("mHasSurface=true") &&
                        it.contains("isOnScreen=true") && it.contains("isVisible=true")
                }.mapNotNull { block ->
                    Regex("mFrame=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]")
                        .find(block)?.groupValues?.drop(1)?.map(String::toInt)?.let {
                            Rect(it[0], it[1], it[2], it[3]) to block
                        }
                }
                frames = boxes.map { it.first }
                if (currentRows.left != rows.left || currentRows.right != rows.right || currentRows.bottom != rows.bottom ||
                    (previewBounds != null && (previewBounds.isEmpty || preview?.text.isNullOrEmpty()))) {
                    return@awaitCondition false
                }
                boxes.any { (bounds, attributes) ->
                    bounds.bottom == currentRows.top && bounds.left == currentRows.left &&
                        bounds.right == currentRows.right && !bounds.isEmpty && bounds.top >= 0 &&
                        (previewBounds == null || bounds.contains(previewBounds)) && hasSecureWindowFlag(attributes)
                }
            }
        } catch (error: Throwable) {
            val folder = java.io.File(instrumentation.targetContext.filesDir, "candidate-transitions").apply { mkdirs() }
            automation.takeScreenshot()?.let { bitmap ->
                java.io.File(folder, "preview.png").outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            }
            device.dumpWindowHierarchy(java.io.File(folder, "preview.xml"))
            java.io.File(folder, "windows.txt").writeText(windows.ifEmpty { shell("dumpsys window windows") })
            throw AssertionError("${error.message} 検出した候補窓: $frames", error)
        }
    }

    private fun hasSecureWindowFlag(attributes: String): Boolean =
        // dumpsys の記号表記と旧版の16進数表記の両方で FLAG_SECURE を確認します。
        Regex("\\bSECURE\\b").containsMatchIn(attributes) ||
            Regex("\\b(?:fl|flags)=(?:0x)?([0-9a-fA-F]+)\\b").findAll(attributes).any {
                val flags = it.groupValues[1].toLongOrNull(16) ?: 0L
                flags and android.view.WindowManager.LayoutParams.FLAG_SECURE.toLong() != 0L
            }

    private fun findVisibleImeId(name: String): AccessibilityNodeInfo? = automation.windows.mapNotNull { it.root }
        .flatMap { it.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/$name") }
        .firstOrNull { it.isVisibleToUser }

    @Test fun touchOnlyConversionCandidateAndRecursiveRegistration() {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            val counter = scenario.actionCounter()
            requestKeyboard(editor)
            awaitKey("q")
            automation.takeScreenshot()?.let { bitmap ->
                java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "touch-key-flick-hints.png")
                    .outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }

            touchRomaji("Nihon")
            awaitText(editor, "にほn")
            tap("␣")
            awaitText(editor, "にほん")
            // 読みと予測候補は変換前にも存在するため、通常変換の表示完了後に座標を取ります。
            awaitNode("▶", exact = true)
            val candidateBounds = Rect().also(awaitNode("日本", exact = false, actionable = true)::getBoundsInScreen)
            val annotation = "国名・限定試験辞書"
            fun annotationVisible(): Boolean = automation.windows.mapNotNull { it.root }
                .filter { it.packageName?.toString() == SKK_PACKAGE }
                .any { root -> accessibilityDescendants(root).any {
                    it.isVisibleToUser && it.text?.toString() == annotation
                } }
            val down = SystemClock.uptimeMillis()
            fun injectCandidateTouch(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    candidateBounds.centerX().toFloat(), candidateBounds.centerY().toFloat(), 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            // 注釈の子ウィンドウが開くまで押し続け、指離し前後の読みを確認します。
            injectCandidateTouch(MotionEvent.ACTION_DOWN)
            var fingerDown = true
            try {
                device.awaitUiStep(UI_TIMEOUT_MS, "候補の長押し", "指離し前に注釈「$annotation」を表示",
                    observe = ::annotationVisible) { it }
                assertEquals("長押し中に候補を確定しません", "にほん", text(editor))
                injectCandidateTouch(MotionEvent.ACTION_UP)
                fingerDown = false
                // IME から入力先への変更通知も監視し、指離し直後の古い本文だけで通過しないようにします。
                assertFalse("長押しの指離しで候補を確定しました", awaitEditorState(editor, 500) {
                    editor.text.toString() != "にほん" ||
                        BaseInputConnection.getComposingSpanStart(editor.text) < 0
                })
                assertTrue("指離しで注釈が閉じています", annotationVisible())
            } finally {
                if (fingerDown) runCatching { injectCandidateTouch(MotionEvent.ACTION_CANCEL) }
            }
            automation.injectAnnotationBack()
            device.awaitUiStep(UI_TIMEOUT_MS, "注釈が開いている状態で戻る", "注釈「$annotation」が消える",
                observe = ::annotationVisible) { !it }
            expectEditorState(editor, UI_TIMEOUT_MS, "注釈を閉じた後の読み入力", "本文=「にほん」、未確定範囲あり") {
                editor.text.toString() == "にほん" && BaseInputConnection.getComposingSpanStart(editor.text) >= 0
            }
            tap("確定")
            awaitText(editor, "日本")
            awaitNoComposition(editor)
            awaitText(counter, "入力先への Enter／アクション: 0 回")

            awaitKey("q")
            touchRomaji("Tesuto")
            awaitText(editor, "日本てすと")
            tap("␣")
            awaitNode("次の候補ページ", exact = true)
            val shownCandidate = awaitNode("候補", exact = false).let {
                (it.contentDescription ?: it.text).toString().substringBefore("、注釈: ")
            }
            tapTextPrefix(shownCandidate)
            awaitText(editor, "日本$shownCandidate")
            awaitNoComposition(editor)

            awaitKey("q")
            touchRomaji("Nihon")
            tap("␣")
            awaitNode("次の候補ページ", exact = true)
            tap("a")
            awaitText(editor, "日本${shownCandidate}日本あ")
            awaitNoComposition(editor)
            awaitText(counter, "入力先への Enter／アクション: 0 回")

            awaitKey("q")
            touchRomaji("Mitorokupamyu")
            tap("␣")
            awaitImeText("単語登録：みとろくぱみゅ")
            touchRomaji("Goropazu")
            tap("␣")
            awaitImeText("単語登録：ごろぱず")
            touchRomaji("Nihon")
            tap("␣")
            awaitImeText("▼にほん")
            awaitNode("日本", exact = false)
            automation.takeScreenshot()?.let { bitmap ->
                java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "registration-touch.png")
                    .outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            tap("確定")
            awaitImeText("日本")
            tap("取消")
            awaitImeText("単語登録：みとろくぱみゅ")
            tap("取消")
            awaitCondition("最後の登録を取り消した後に登録見出しが消える") {
                !imeTextContains("単語登録：みとろくぱみゅ")
            }
        }
    }

    @Test fun protectedTouchInputCanTypeCorrectAndSubmitWithoutSkk() {
        launch().use { scenario ->
            val password = scenario.editorStartingWith("パスワード")
            val counter = scenario.actionCounter()
            requestKeyboard(password)
            awaitKey("q")

            touchRomaji("Nihon")
            awaitText(password, "Nihon")
            tap("␣")
            awaitText(password, "Nihon ")
            tap("⌫")
            awaitText(password, "Nihon")
            tap("123")
            tap("1")
            awaitText(password, "Nihon1")
            tap("+")
            awaitText(password, "Nihon1+")
            tap("記号2")
            var expected = "Nihon1+"
            for (symbol in listOf("\\", "{", "=")) {
                tap(symbol)
                expected += symbol
                awaitText(password, expected)
            }
            tap("ABC")
            tap("q")
            awaitText(password, "Nihon1+\\{=q")
            tap("⏎")

            awaitText(password, "Nihon1+\\{=q")
            awaitText(counter, "入力先への Enter／アクション: 1 回")
            assertFalse("保護入力で候補状態が表示されています", automation.windows.any { window ->
                val root = window.root ?: return@any false
                root.packageName?.toString() == SKK_PACKAGE && accessibilityDescendants(root).any {
                    it.isVisibleToUser && it.className?.toString() == TextView::class.java.name &&
                        it.text?.contains("候補") == true
                }
            })
        }
    }

    @Test fun lastTouchReadingBackspaceRestoresDirectInput() {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            requestKeyboard(editor)
            touchRomaji("aKa")
            awaitText(editor, "あか")
            tapKeyboard("⌫")
            awaitText(editor, "あ")
            awaitNoComposition(editor)
            tapKeyboard("a")
            awaitText(editor, "ああ")
            awaitNoComposition(editor)
        }
    }

    @Test fun idleTouchEditingFallsBackOnlyAfterSkkDeclinesIt() {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            requestKeyboard(editor)
            awaitKey("q")

            tap("a")
            awaitText(editor, "あ")
            tap("⌫")
            awaitText(editor, "")
            tap("␣")
            awaitText(editor, " ")
            tap("⏎")
            awaitText(editor, " \n")
            tap("⌫")
            awaitText(editor, " ")
            tap("⌫")
            awaitText(editor, "")
        }
    }

    @Test fun prefixPredictionAndConfirmedEmptyReadingCanBeCommittedWithoutConversion() = withExtendedPredictionThroughSettings(instrumentation) {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            val counter = scenario.actionCounter()
            requestKeyboard(editor)
            awaitKey("q")
            touchRomaji("Ni")
            awaitText(editor, "に")
            awaitNode("日本", exact = false)
            saveScreenshot("touch-prediction.png")
            tapTextPrefix("日本")
            awaitText(editor, "日本")
            awaitNoComposition(editor)
            awaitText(counter, "入力先への Enter／アクション: 0 回")

            awaitKey("q")
            touchRomaji("Mitoro")
            awaitText(editor, "日本みとろ")
            awaitNode("みとろ", exact = true)
            tap("確定")
            awaitNoComposition(editor)
            assertEquals("日本みとろ", text(editor))
            awaitText(counter, "入力先への Enter／アクション: 0 回")

            awaitKey("q")
            touchRomaji("Ni")
            awaitText(editor, "日本みとろに")
            tap("入力モード切替")
            awaitCondition("直接英数モードに切り替わる") {
                findNode("入力モード切替", exact = true, visibleOnly = true, actionable = true)?.stateDescription == "直接英数"
            }
            awaitNoComposition(editor)
            tap("q")
            awaitText(editor, "日本みとろにq")
            awaitText(counter, "入力先への Enter／アクション: 0 回")
        }
    }

    @Test fun pendingNCommitsBeforeSendAction() {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            val counter = scenario.actionCounter()
            requestKeyboard(editor)
            touchRomaji("ka")
            awaitText(editor, "か")
            touchRomaji("n")
            awaitText(editor, "かn")
            tap("送信")
            awaitText(editor, "かん")
            awaitNoComposition(editor)
            awaitText(counter, "入力先への Enter／アクション: 1 回")
        }
    }

    @Test fun pendingRomajiTouchBoundariesInMultilineEditor() {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            requestKeyboard(editor)
            tap("k")
            tap("123")
            tap("1")
            awaitText(editor, "1")
            awaitNoComposition(editor)
            tap("ABC")
            touchRomaji("k")
            tap("⏎")
            awaitText(editor, "1\n")
            awaitNoComposition(editor)
            touchRomaji("ky")
            tap("⏎")
            awaitText(editor, "1\n\n")
            awaitNoComposition(editor)
            touchRomaji("n")
            tap("⏎")
            awaitText(editor, "1\n\nん\n")
            awaitNoComposition(editor)
        }
    }

    @Test fun pendingConsonantTouchSendsEditorActionOnce() {
        for (label in listOf("送信", "検索")) {
            launch().use { scenario ->
                val editor = scenario.editorStartingWith(label)
                val counter = scenario.actionCounter()
                requestKeyboard(editor)
                tap("k")
                tap(label)
                awaitText(editor, "")
                awaitNoComposition(editor)
                awaitText(counter, "入力先への Enter／アクション: 1 回")
                touchRomaji("n")
                tap(label)
                awaitText(editor, "ん")
                awaitNoComposition(editor)
                awaitText(counter, "入力先への Enter／アクション: 2 回")
            }
        }
    }

    @Test fun quickFlickTypesUppercaseAndFirstPageSymbolsWithoutGuideDelay() {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            requestKeyboard(editor)
            awaitKey("q")
            tap("入力モード切替")
            awaitCondition("直接英数モードに切り替わる") {
                findNode("入力モード切替", exact = true, visibleOnly = true, actionable = true)?.stateDescription == "直接英数"
            }
            flick("q", up = true)
            flick(",", up = true)
            flick(".", up = true)
            flick("m", up = false)
            tap("-")
            awaitText(editor, "Q!?/-")
            heldShiftLetter("n")
            awaitText(editor, "Q!?/-N")
            tap("i")
            awaitText(editor, "Q!?/-Ni")
            awaitNoComposition(editor)
        }
    }

    @Test fun heldFlickGuideTracksCenterUpAndDownWithoutChangingFocus() {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            requestKeyboard(editor)
            awaitKey("q")
            tap("入力モード切替")
            awaitCondition("直接英数モードに切り替わる") {
                findNode("入力モード切替", exact = true, visibleOnly = true, actionable = true)?.stateDescription == "直接英数"
            }
            val box = Rect().also(awaitKey("q")::getBoundsInScreen)
            val idlePixels = checkNotNull(flickGuidePixels(box))
            val down = SystemClock.uptimeMillis()
            fun inject(action: Int, dy: Float = 0f) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    box.centerX().toFloat(), box.centerY() + dy, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            inject(MotionEvent.ACTION_DOWN)
            var fingerDown = true
            val colors: FlickGuideColors
            try {
                colors = awaitFlickGuide(box, selectedRow = 1, idlePixels = idlePixels)
                assertEditorFocus(editor)
                saveScreenshot("flick-guide-center.png")
                inject(MotionEvent.ACTION_MOVE, -box.height().toFloat())
                awaitFlickGuide(box, selectedRow = 0, colors = colors)
                assertEditorFocus(editor)
                saveScreenshot("flick-guide-up.png")
                inject(MotionEvent.ACTION_MOVE, box.height().toFloat())
                awaitFlickGuide(box, selectedRow = 2, colors = colors)
                assertEditorFocus(editor)
                saveScreenshot("flick-guide-down.png")
                assertEquals("指離し前に入力されました", "", text(editor))
                inject(MotionEvent.ACTION_UP, box.height().toFloat())
                fingerDown = false
                awaitText(editor, "1")
                awaitNoComposition(editor)
                assertEditorFocus(editor)
            } finally {
                if (fingerDown) runCatching { inject(MotionEvent.ACTION_CANCEL) }
            }
            for (label in listOf("m", "p")) {
                val edge = Rect().also(awaitKey(label)::getBoundsInScreen)
                val edgeDown = SystemClock.uptimeMillis()
                fun edgeEvent(action: Int) {
                    val event = MotionEvent.obtain(edgeDown, SystemClock.uptimeMillis(), action,
                        edge.centerX().toFloat(), edge.centerY().toFloat(), 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
                }
                edgeEvent(MotionEvent.ACTION_DOWN)
                try {
                    awaitFlickGuide(edge, selectedRow = 1, colors = colors)
                    assertEditorFocus(editor)
                    saveScreenshot("flick-guide-edge-$label.png")
                } finally {
                    edgeEvent(MotionEvent.ACTION_CANCEL)
                }
                assertEquals("取消で文字が入力されました", "1", text(editor))
            }
        }
    }

    @Test fun imePickerRemainsTouchableAndDoesNotChangeImeUntilSelection() {
        val selectedBefore = shell("settings get secure default_input_method").trim()
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            requestKeyboard(editor)
            val layoutSwitch = Rect().also(awaitKey("10キーへ切替")::getBoundsInScreen)
            val distance = layoutSwitch.width()
            assertTrue("配列切替キーから地球儀へフリックできません", device.swipe(
                layoutSwitch.centerX(), layoutSwitch.centerY(),
                layoutSwitch.centerX() + distance, layoutSwitch.centerY(), 10,
            ))
            // OS の ListView／RecyclerView や選択マークの実装には依存しません。
            fun pickerNodes(): List<AccessibilityNodeInfo> = automation.windows.asSequence().mapNotNull { it.root }
                .filter { it.packageName?.toString() == "android" }
                .map { root -> accessibilityDescendants(root).filter { it.isVisibleToUser }.toList() }
                .firstOrNull { nodes -> nodes.any { it.text?.toString() == "HerissonSKK (for Android)" } }.orEmpty()
            var selected: Rect? = null
            awaitCondition("入力方法選択画面の選択中の行が操作可能") {
                val row = pickerNodes().firstOrNull { node ->
                    node.isClickable && node.isEnabled && accessibilityDescendants(node).any { it.isChecked || it.isSelected } &&
                        accessibilityDescendants(node).any {
                            it.text?.toString() in listOf("HerissonSKK (for Android)", "日本語・SKK")
                        }
                }
                selected = row?.let { Rect().also(it::getBoundsInScreen) }?.takeUnless { it.isEmpty }
                selected != null
            }
            assertEquals("選択前に既定IMEが変わりました", selectedBefore,
                shell("settings get secure default_input_method").trim())
            val bounds = checkNotNull(selected)
            assertTrue("選択中の IME にタップを配送できません: $bounds", device.click(bounds.centerX(), bounds.centerY()))
            awaitCondition("選択後に入力方法選択画面が閉じる") { pickerNodes().isEmpty() }
            awaitEditorReady(editor, UI_TIMEOUT_MS)
            device.awaitInitialImeKey(automation, "10キーへ切替")
            assertEquals("同じIMEの再選択で既定IMEが変わりました", selectedBefore,
                shell("settings get secure default_input_method").trim())
        }
    }

    private fun touchRomaji(value: String) {
        value.forEach { character ->
            if (character.isUpperCase()) {
                tap("Shift")
                tap(character.lowercaseChar().toString().uppercase())
            } else tap(character.toString())
        }
    }

    private fun tapKeyboard(label: String) = tap(label, AccessibilityWindowInfo.TYPE_INPUT_METHOD)

    private fun tap(label: String, windowType: Int? = null) {
        val node = awaitNode(label, exact = true, actionable = true, windowType = windowType)
        val bounds = Rect().also(node::getBoundsInScreen)
        assertTrue("「$label」のタップを配送できません: $bounds", device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun saveScreenshot(name: String) {
        automation.takeScreenshot()?.let { bitmap ->
            java.io.File(instrumentation.targetContext.getExternalFilesDir(null), name).outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
    }

    private data class FlickGuideColors(val selected: Int, val inactive: Int)

    private fun awaitFlickGuide(
        anchor: Rect,
        selectedRow: Int,
        colors: FlickGuideColors? = null,
        idlePixels: List<Pair<Int, Int>>? = null,
    ): FlickGuideColors {
        var observed: FlickGuideColors? = null
        device.awaitUiStep(UI_TIMEOUT_MS, "フリックガイドの描画", "座標=$anchor、強調行=$selectedRow、配色=$colors",
            observe = { flickGuidePixels(anchor) }) { pixels ->
            if (pixels == null || pixels == idlePixels) return@awaitUiStep false
            val palette = colors ?: FlickGuideColors(pixels[selectedRow].first, pixels[(selectedRow + 1) % 3].first)
            if (palette.selected == palette.inactive) return@awaitUiStep false
            val matches = pixels.withIndex().all { (row, pair) ->
                val expected = if (row == selectedRow) palette.selected else palette.inactive
                pair.first == expected && pair.second == expected
            }
            if (matches) observed = palette
            matches
        }
        return checkNotNull(observed)
    }

    private fun flickGuidePixels(anchor: Rect): List<Pair<Int, Int>>? {
        // 操作を受け付けない窓はアクセシビリティ一覧に含まれないため、実際の描画を検査します。
        val density = instrumentation.targetContext.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val width = dp(104)
        val height = dp(132)
        val top = anchor.top - height - dp(4)
        val bitmap = automation.takeScreenshot() ?: return null
        try {
            if (top < 0 || top + height > bitmap.height || width > bitmap.width) return null
            val left = (anchor.centerX() - width / 2).coerceIn(0, bitmap.width - width)
            // 各行の描画位置を両端で確かめ、その場で得た色で強調が移動したかを比べます。
            return (0..2).map { row ->
                val sampleY = top + dp(4) + ((height - dp(8)) * (row + .5f) / 3).toInt()
                bitmap.getPixel(left + dp(10), sampleY) to bitmap.getPixel(left + width - dp(10), sampleY)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertEditorFocus(editor: EditText) = instrumentation.runOnMainSync {
        assertTrue("フリックガイドが入力欄からフォーカスを奪いました", editor.hasFocus() && editor.hasWindowFocus())
    }

    private fun heldShiftLetter(letter: String) {
        val shift = Rect().also(awaitKey("Shift")::getBoundsInScreen)
        val key = Rect().also(awaitKey(letter)::getBoundsInScreen)
        val down = SystemClock.uptimeMillis()
        fun inject(action: Int, ids: IntArray, bounds: List<Rect>) {
            val properties = ids.map { id -> MotionEvent.PointerProperties().apply {
                this.id = id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            } }.toTypedArray()
            val coordinates = bounds.map { box -> MotionEvent.PointerCoords().apply {
                x = box.centerX().toFloat()
                y = box.centerY().toFloat()
                pressure = 1f
                size = 1f
            } }.toTypedArray()
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, ids.size,
                properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        inject(MotionEvent.ACTION_DOWN, intArrayOf(0), listOf(shift))
        inject(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            intArrayOf(0, 1), listOf(shift, key))
        inject(MotionEvent.ACTION_POINTER_UP, intArrayOf(0, 1), listOf(shift, key))
        inject(MotionEvent.ACTION_UP, intArrayOf(1), listOf(key))
    }

    private fun flick(label: String, up: Boolean) {
        val node = awaitKey(label)
        val bounds = Rect().also(node::getBoundsInScreen)
        val distance = (bounds.height() * 0.7f).toInt().coerceAtLeast(12)
        assertTrue(device.swipe(bounds.centerX(), bounds.centerY(), bounds.centerX(),
            bounds.centerY() + if (up) -distance else distance, 5))
    }

    private fun tapTextPrefix(prefix: String) {
        val bounds = Rect().also(awaitNode(prefix, exact = false, actionable = true)::getBoundsInScreen)
        assertTrue("候補「$prefix」のタップを配送できません: $bounds", device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun awaitKey(label: String): AccessibilityNodeInfo = awaitNode(label, exact = true, actionable = true)

    private fun awaitNode(
        value: String,
        exact: Boolean,
        visibleOnly: Boolean = true,
        actionable: Boolean = false,
        windowType: Int? = null,
    ): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        awaitCondition("タッチUIに「$value」があります（完全一致=$exact、操作可能=$actionable）") {
            found = findNode(value, exact, visibleOnly, actionable, windowType)
            found != null
        }
        return checkNotNull(found)
    }

    private fun findNode(value: String, exact: Boolean, visibleOnly: Boolean, actionable: Boolean = false,
        windowType: Int? = null) =
        automation.windows.asSequence().filter { windowType == null || it.type == windowType }.mapNotNull { it.root }
            .filter { it.packageName?.toString() == SKK_PACKAGE }
            .flatMap { it.findAccessibilityNodeInfosByText(value).asSequence() }
            .firstOrNull { node ->
                fun matches(): Boolean {
                    val text = node.text?.toString().orEmpty()
                    val description = node.contentDescription?.toString().orEmpty()
                    return (!visibleOnly || node.isVisibleToUser) && (if (exact) text == value || description == value
                        else text.startsWith(value) || description.startsWith(value))
                }
                matches() && (!actionable || (node.refresh() && matches() && node.isEnabled &&
                    !Rect().also(node::getBoundsInScreen).isEmpty))
            }

    private fun awaitImeText(value: String) = awaitCondition("IMEに「$value」が表示されません") {
        imeTextContains(value)
    }

    private fun imeTextContains(value: String): Boolean = automation.windows.any { window ->
        val root = window.root
        root?.packageName?.toString() == SKK_PACKAGE &&
            root.findAccessibilityNodeInfosByText(value).isNotEmpty()
    }

    private fun awaitNoComposition(editor: EditText) = expectEditorState(
        editor, UI_TIMEOUT_MS, "確定", "未確定範囲なし",
    ) {
        android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.text) == -1
    }

    // フォーカス取得だけでは表示を要求しないため、入力先アプリとして明示的に要求します。
    private fun requestKeyboard(editor: EditText, label: String = "q") {
        awaitEditorReady(editor, UI_TIMEOUT_MS) { instrumentation.runOnMainSync { editor.requestFocus() } }
        var requested = false
        instrumentation.runOnMainSync {
            requested = editor.context.getSystemService(InputMethodManager::class.java)
                .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
        }
        device.awaitInitialImeKey(automation, label, showRequested = requested)
    }

    private fun launch(): ActivityScenario<InputTestActivity> = ActivityScenario.launch(
        android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
            .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true),
    )

    private fun ActivityScenario<InputTestActivity>.editorStartingWith(hint: String): EditText {
        lateinit var result: EditText
        onActivity { activity ->
            result = descendants(activity.window.decorView).filterIsInstance<EditText>().first {
                it.hint.toString().startsWith(hint)
            }
        }
        return result
    }

    private fun ActivityScenario<InputTestActivity>.actionCounter(): TextView {
        lateinit var result: TextView
        onActivity { activity ->
            result = descendants(activity.window.decorView).filterIsInstance<TextView>().first {
                it.text.toString().startsWith("入力先への")
            }
        }
        return result
    }

    private fun text(view: TextView): String {
        var result = ""
        instrumentation.runOnMainSync { result = view.text.toString() }
        return result
    }

    private fun awaitText(view: TextView, expected: String) = awaitEditorText(view, expected, UI_TIMEOUT_MS)

    private fun awaitCondition(expected: String, block: () -> Boolean) {
        val started = SystemClock.elapsedRealtime()
        if (!device.waitForUiState(UI_TIMEOUT_MS, block)) {
            throw AssertionError(stepTimeout("タッチUIの待機", expected,
                "条件未成立。窓=${automation.windowObservation()}", started, UI_TIMEOUT_MS))
        }
    }

    private fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command),
    ).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun accessibilityDescendants(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(node)
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { yieldAll(accessibilityDescendants(it)) }
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    companion object {
        private const val SKK_PACKAGE = "se.haya.skk"
        private const val UI_TIMEOUT_MS = 7_000L

        @JvmStatic
        @BeforeClass
        fun showTouchKeysWithHardwareKeyboard() {
            enableTouchKeysThroughSettings(InstrumentationRegistry.getInstrumentation())
        }
    }
}
