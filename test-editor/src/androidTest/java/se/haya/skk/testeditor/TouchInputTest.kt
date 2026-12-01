package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.widget.ScrollView
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.InputDevice
import android.view.inputmethod.InputMethodManager
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable

/** 実IMEの公開タッチUIだけで、変換・登録・保護入力・IME選択を確認します。 */
@RunWith(AndroidJUnit4::class)
class TouchInputTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val automation = instrumentation.uiAutomation.apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }

    @Before fun showTouchKeysWithHardwareKeyboard() {
        enableTouchKeysThroughSettings(instrumentation)
    }

    /** 実際の別アプリの座標配送と表示領域を、両配列・座標通知不可の入力先で確認します。 */
    @Test fun candidateTransitionsPreserveHostTouchAndKeyboardGeometry() {
        var diagnostics = "開始前"
        try {
            for (noAnchor in listOf(false, true)) {
                for (tenKey in listOf(false, true)) {
                    val intent = android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
                        .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
                        .putExtra(InputTestActivity.EXTRA_CONNECTION_MODE, if (noAnchor) "no_anchor" else "")
                    withCandidateEditor(intent, tenKey) { scenario, editor ->
                        val firstKey = if (tenKey) "ABC" else "q"
                        awaitKey(firstKey)
                        device.waitForIdle()
                        // ボタンの上余白ではなく、複数の文字キーを持つ最初の行の境界を測ります。
                        fun firstRow(): AccessibilityNodeInfo {
                            var row: AccessibilityNodeInfo? = awaitKey(firstKey).parent
                            val peer = if (tenKey) "か" else "w"
                            while (row != null && accessibilityDescendants(checkNotNull(row)).none {
                                it.text?.toString() == peer || it.contentDescription?.toString() == peer
                            }) row = row?.parent
                            return checkNotNull(row) { "文字キー行を特定できません: $firstKey" }
                        }
                        val boundaryKey = Rect().also(awaitKey(firstKey)::getBoundsInScreen)
                        val boundaryRegion = Rect().also(firstRow()::getBoundsInScreen)
                        fun viewport(): Rect {
                            val frame = Rect()
                            scenario.onActivity { activity ->
                                descendants(activity.window.decorView).filterIsInstance<ScrollView>().first()
                                    .getGlobalVisibleRect(frame)
                            }
                            return frame
                        }
                        fun imeInsets(): String {
                            var value = "API<30"
                            if (android.os.Build.VERSION.SDK_INT >= 30) scenario.onActivity { activity ->
                                val insets = activity.window.decorView.rootWindowInsets
                                value = "${insets?.getInsets(android.view.WindowInsets.Type.ime())}/" +
                                    "${insets?.isVisible(android.view.WindowInsets.Type.ime())}"
                            }
                            return value
                        }
                        val boundaryViewport = viewport()
                        val hostFrame = Rect()
                        scenario.onActivity { activity ->
                            activity.window.decorView.getGlobalVisibleRect(hostFrame)
                            if (android.os.Build.VERSION.SDK_INT >= 30) {
                                val insets = activity.window.decorView.rootWindowInsets
                                val imeTop = activity.windowManager.currentWindowMetrics.bounds.bottom -
                                    checkNotNull(insets).getInsets(android.view.WindowInsets.Type.ime()).bottom
                                assertEquals("IMEのInsetsと文字キー領域の境界が一致しません", boundaryRegion.top, imeTop)
                            }
                        }
                        val boundaryInsets = imeInsets()
                        // 空の候補用ウィンドウが透明でもタッチを奪う退行を、ホストへの配送で検出します。
                        val x = boundaryKey.centerX()
                        val y = boundaryRegion.top - 1
                        diagnostics = "noAnchor=$noAnchor tenKey=$tenKey display=${device.displayWidth}x${device.displayHeight} " +
                            "key=$boundaryKey row=$boundaryRegion viewport=$boundaryViewport " +
                            "host=$hostFrame imeInsets=$boundaryInsets tap=($x,$y)"
                        assertTrue("境界直上の座標が入力先ウィンドウ外です: $diagnostics", hostFrame.contains(x, y))
                        var before = 0
                        scenario.onActivity { before = it.receivedTouchDowns.size }
                        assertTrue(device.click(x, y))
                        awaitCondition("空候補領域の座標タップが入力先へ届きません: $diagnostics") {
                            var delivered = false
                            scenario.onActivity { activity ->
                                delivered = activity.receivedTouchDowns.drop(before).any {
                                    kotlin.math.abs(it.first - x) <= 1f && kotlin.math.abs(it.second - y) <= 1f
                                }
                            }
                            if (!delivered) scenario.onActivity {
                                diagnostics = diagnostics.substringBefore(" received=") + " received=${it.receivedTouchDowns}"
                            }
                            delivered
                        }
                        // ホストでのタップ位置に依存せず、同じ入力接続へ戻します。
                        requestKeyboard(editor)
                        instrumentation.waitForIdleSync()
                        device.waitForIdle()
                        awaitCondition("入力先のIME接続が準備できません: $diagnostics") {
                            var ready = false
                            instrumentation.runOnMainSync {
                                ready = editor.hasFocus() && editor.isAttachedToWindow &&
                                    editor.context.getSystemService(InputMethodManager::class.java).isActive(editor)
                            }
                            ready
                        }
                        // 境界タップで別の入力欄が選ばれた場合の再配置と、候補による変化を区別します。
                        val initialKey = Rect().also(awaitKey(firstKey)::getBoundsInScreen)
                        val region = Rect().also(firstRow()::getBoundsInScreen)
                        val initialViewport = viewport()
                        val initialInsets = imeInsets()
                        diagnostics += " refocusedKey=$initialKey refocusedRegion=$region " +
                            "refocusedViewport=$initialViewport refocusedInsets=$initialInsets"
                        fun stableGeometry() {
                            device.waitForIdle()
                            assertEquals("候補の遷移でキー座標が移動しました", initialKey,
                                Rect().also(awaitKey(firstKey)::getBoundsInScreen))
                            assertEquals("候補の遷移で文字キー領域が移動しました", region,
                                Rect().also(firstRow()::getBoundsInScreen))
                            assertEquals("候補の遷移で入力先の表示領域が変わりました", initialViewport, viewport())
                            assertEquals("候補の遷移でIMEのInsetsが変わりました", initialInsets, imeInsets())
                        }
                        fun candidatesAdjacent() {
                            val container = awaitImeId("candidate_status_container")
                            val frame = Rect().also(container::getBoundsInScreen)
                            assertTrue("候補行がキーの直上にありません: $frame / $initialKey",
                                kotlin.math.abs(frame.bottom - region.top) <= 1)
                            assertTrue("候補が画面外です", frame.top >= 0 && frame.right <= device.displayWidth)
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
                        fun reading() {
                            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents("Ni".toCharArray())!!
                                .forEach(instrumentation::sendKeySync)
                            awaitText(editor, "に")
                            awaitNode("日本", exact = false)
                            stableGeometry()
                            candidatesAdjacent()
                        }
                        reading()
                        KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents("honn".toCharArray())!!
                            .forEach(instrumentation::sendKeySync)
                        awaitText(editor, "にほん")
                        stableGeometry()
                        candidatesAdjacent()
                        tapConversionSpace()
                        awaitNode("次の候補ページ", exact = true)
                        stableGeometry()
                        candidatesAdjacent()
                        val now = SystemClock.uptimeMillis()
                        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                            instrumentation.sendKeySync(KeyEvent(now, now, action, KeyEvent.KEYCODE_G, 0,
                                KeyEvent.META_CTRL_ON))
                        }
                        awaitText(editor, "にほん")
                        stableGeometry()
                        candidatesAdjacent()
                        tapTextPrefix("日本")
                        awaitText(editor, "日本")
                        awaitNoComposition(editor)
                        awaitCondition("確定後も候補一覧が表示されています") {
                            automation.windows.mapNotNull { it.root }.none { root ->
                                root.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/candidate_status_container")
                                    .any { it.isVisibleToUser }
                            }
                        }
                        stableGeometry()
                        tap(if (tenKey) "あ" else "a")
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
        device.waitForIdle()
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
        assertTrue("変換キーへタップを配送できません", device.click(bounds.centerX(), bounds.centerY()))
        instrumentation.waitForIdleSync()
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

    private fun awaitImeId(name: String): AccessibilityNodeInfo {
        var node: AccessibilityNodeInfo? = null
        awaitCondition("IMEに表示がありません: $name") {
            node = findVisibleImeId(name)
            node != null
        }
        return checkNotNull(node)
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
            device.waitForIdle()
            automation.takeScreenshot()?.let { bitmap ->
                java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "touch-key-flick-hints.png")
                    .outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }

            touchRomaji("Nihon")
            tap("␣")
            awaitText(editor, "にほん")
            // 読みと予測候補は変換前にも存在するため、通常変換の表示完了後に座標を取ります。
            awaitNode("▶", exact = true)
            device.waitForIdle()
            val candidateBounds = Rect().also(awaitNode("日本", exact = false)::getBoundsInScreen)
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
                awaitCondition("候補の注釈が表示されません") { annotationVisible() }
                assertEquals("長押し中に候補を確定しません", "にほん", text(editor))
                injectCandidateTouch(MotionEvent.ACTION_UP)
                fingerDown = false
                assertEquals("長押しの指離しで候補を確定しません", "にほん", text(editor))
                assertTrue("指離しで注釈が閉じています", annotationVisible())
            } finally {
                if (fingerDown) runCatching { injectCandidateTouch(MotionEvent.ACTION_CANCEL) }
            }
            assertTrue(device.pressBack())
            awaitCondition("戻る操作で注釈が閉じません") { !annotationVisible() }
            tap("確定")
            awaitText(editor, "日本")
            awaitNoComposition(editor)
            awaitText(counter, "入力先への Enter／アクション: 0 回")

            awaitKey("q")
            touchRomaji("Tesuto")
            tap("␣")
            awaitText(editor, "日本てすと")
            val shownCandidate = awaitNode("候補", exact = false).let {
                (it.contentDescription ?: it.text).toString().substringBefore("、注釈: ")
            }
            tapTextPrefix(shownCandidate)
            awaitText(editor, "日本$shownCandidate")
            awaitNoComposition(editor)

            awaitKey("q")
            touchRomaji("Nihon")
            tap("␣")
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
            device.waitForIdle()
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
        }
    }

    @Test fun protectedTouchInputCanTypeCorrectAndSubmitWithoutSkk() {
        launch().use { scenario ->
            val password = scenario.editorStartingWith("パスワード")
            val counter = scenario.actionCounter()
            requestKeyboard(password)
            awaitKey("q")

            touchRomaji("Nihon")
            tap("␣")
            tap("⌫")
            tap("123")
            tap("1")
            tap("+")
            tap("記号2")
            listOf("\\", "{", "=").forEach(::tap)
            tap("ABC")
            tap("q")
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
            tap("⏎")
            awaitText(editor, " \n")
            tap("⌫")
            awaitText(editor, " ")
            tap("⌫")
            awaitText(editor, "")
        }
    }

    @Test fun prefixPredictionAndConfirmedEmptyReadingCanBeCommittedWithoutConversion() {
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
            tap("あ")
            awaitNoComposition(editor)
            tap("q")
            awaitText(editor, "日本みとろにq")
            awaitText(counter, "入力先への Enter／アクション: 0 回")
        }
    }

    @Test fun incompleteRomajiAndDictionaryOkuriConditionsRemainPredictable() {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            val counter = scenario.actionCounter()
            requestKeyboard(editor)
            awaitKey("q")
            touchRomaji("N")
            awaitNode("日本", exact = false)
            touchRomaji("ih")
            awaitText(editor, "にh")
            awaitNode("日本", exact = false)
            tapTextPrefix("日本")
            awaitText(editor, "日本")
            awaitNoComposition(editor)

            // 送り入力の開始前に、辞書の「かk /書/[く/書/]/」から「書く」を予測します。
            touchRomaji("Ka")
            awaitNode("書く", exact = false)
            tapTextPrefix("書く")
            awaitText(editor, "日本書く")
            awaitNoComposition(editor)
            awaitText(counter, "入力先への Enter／アクション: 0 回")
        }
    }

    @Test fun katakanaOkuriAndPunctuationCommitWithTheirConversion() {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("送信")
            val counter = scenario.actionCounter()
            requestKeyboard(editor)
            awaitKey("q")
            tap("q")
            touchRomaji("KaKu")
            awaitNode("書ク", exact = false)
            tap("確定")
            awaitText(editor, "書ク")
            awaitNoComposition(editor)

            tap("q")
            touchRomaji("Nihon")
            awaitText(editor, "書クにほn")
            tap(".")
            awaitNode("▶", exact = true)
            tapTextPrefix("日本。")
            awaitText(editor, "書ク日本。")
            awaitNoComposition(editor)
            awaitText(counter, "入力先への Enter／アクション: 0 回")
        }
    }

    @Test fun quickFlickTypesUppercaseAndFirstPageSymbolsWithoutGuideDelay() {
        launch().use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            requestKeyboard(editor)
            awaitKey("q")
            tap("あ")
            flick("q", up = true)
            flick(",", up = true)
            flick(".", up = true)
            flick("m", up = false)
            tap("-")
            awaitText(editor, "Q!?/-")
            heldShiftLetter("n")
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
            tap("あ")
            device.waitForIdle()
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
            device.waitForIdle()
            val layoutSwitch = Rect().also(awaitKey("10キーへ切替")::getBoundsInScreen)
            val distance = minOf(layoutSwitch.width(), layoutSwitch.height())
            assertTrue("配列切替キーから地球儀へフリックできません", device.swipe(
                layoutSwitch.centerX(), layoutSwitch.centerY(),
                layoutSwitch.centerX() + distance, layoutSwitch.centerY(), 10,
            ))
            // OS の ListView／RecyclerView や選択マークの実装には依存しません。
            fun selectedImeRow(): AccessibilityNodeInfo? = automation.windows.firstNotNullOfOrNull { window ->
                val root = window.root ?: return@firstNotNullOfOrNull null
                if (root.packageName?.toString() != "android") return@firstNotNullOfOrNull null
                val nodes = accessibilityDescendants(root).filter { it.isVisibleToUser }.toList()
                if (nodes.none { it.text?.toString() == "HerissonSKK (for Android)" })
                    return@firstNotNullOfOrNull null
                nodes.firstOrNull { row ->
                    row.isClickable && row.isEnabled && accessibilityDescendants(row).any { it.isChecked || it.isSelected } &&
                        accessibilityDescendants(row).any {
                            it.text?.toString() in listOf("HerissonSKK (for Android)", "日本語・SKK")
                        }
                }
            }
            awaitCondition("入力方法選択画面の選択中の行が見つかりません") { selectedImeRow() != null }
            assertEquals("選択前に既定IMEが変わりました", selectedBefore,
                shell("settings get secure default_input_method").trim())
            val selected = Rect().also(requireNotNull(selectedImeRow())::getBoundsInScreen)
            assertTrue(device.click(selected.centerX(), selected.centerY()))
            awaitCondition("選択後に入力方法選択画面が閉じません") { selectedImeRow() == null }
            awaitKey("10キーへ切替")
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

    private fun tap(label: String) {
        // ノードは表示アニメーション中にも現れるため、画面が落ち着いてから座標を取得します。
        device.waitForIdle()
        val node = awaitNode(label, exact = true)
        val bounds = Rect().also(node::getBoundsInScreen)
        assertTrue("キーをタップできません: $label $bounds", !bounds.isEmpty && node.isVisibleToUser)
        device.click(bounds.centerX(), bounds.centerY())
        instrumentation.waitForIdleSync()
    }

    private fun saveScreenshot(name: String) {
        device.waitForIdle()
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
        awaitCondition("フリックガイドの位置または強調行が一致しません: $selectedRow, $anchor") {
            val pixels = flickGuidePixels(anchor) ?: return@awaitCondition false
            if (pixels == idlePixels) return@awaitCondition false
            val palette = colors ?: FlickGuideColors(pixels[selectedRow].first, pixels[(selectedRow + 1) % 3].first)
            if (palette.selected == palette.inactive) return@awaitCondition false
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
        device.waitForIdle()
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
        instrumentation.waitForIdleSync()
    }

    private fun flick(label: String, up: Boolean) {
        device.waitForIdle()
        val node = awaitKey(label)
        val bounds = Rect().also(node::getBoundsInScreen)
        val distance = (bounds.height() * 0.7f).toInt().coerceAtLeast(12)
        assertTrue(device.swipe(bounds.centerX(), bounds.centerY(), bounds.centerX(),
            bounds.centerY() + if (up) -distance else distance, 5))
        instrumentation.waitForIdleSync()
    }

    private fun tapTextPrefix(prefix: String) {
        device.waitForIdle()
        val node = awaitNode(prefix, exact = false)
        val bounds = Rect().also(node::getBoundsInScreen)
        assertTrue("候補をタップできません: $prefix $bounds", !bounds.isEmpty && node.isVisibleToUser)
        device.click(bounds.centerX(), bounds.centerY())
        instrumentation.waitForIdleSync()
    }

    private fun awaitKey(label: String): AccessibilityNodeInfo = awaitNode(label, exact = true)

    private fun awaitNode(value: String, exact: Boolean, visibleOnly: Boolean = true): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        awaitCondition("タッチUIに「$value」がありません") {
            found = automation.windows.asSequence().mapNotNull { it.root }
                .filter { it.packageName?.toString() == SKK_PACKAGE }
                .flatMap { it.findAccessibilityNodeInfosByText(value).asSequence() }
                .firstOrNull { node ->
                    val text = node.text?.toString().orEmpty()
                    val description = node.contentDescription?.toString().orEmpty()
                    (!visibleOnly || node.isVisibleToUser) && (if (exact) text == value || description == value
                    else text.startsWith(value) || description.startsWith(value))
                }
            found != null
        }
        return checkNotNull(found)
    }

    private fun awaitImeText(value: String) = awaitCondition("IMEに「$value」が表示されません") {
        imeTextContains(value)
    }

    private fun imeTextContains(value: String): Boolean = automation.windows.any { window ->
        val root = window.root
        root?.packageName?.toString() == SKK_PACKAGE &&
            root.findAccessibilityNodeInfosByText(value).isNotEmpty()
    }

    private fun awaitNoComposition(editor: EditText) = awaitCondition("候補タップで確定されません") {
        var start = Int.MIN_VALUE
        instrumentation.runOnMainSync {
            start = android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.text)
        }
        start == -1
    }

    // フォーカス取得だけでは表示を要求しないため、入力先アプリとして明示的に要求します。
    private fun requestKeyboard(editor: EditText) = instrumentation.runOnMainSync {
        editor.requestFocus()
        editor.context.getSystemService(InputMethodManager::class.java)
            .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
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

    private fun awaitText(view: TextView, expected: String) = awaitCondition(
        "本文が一致しません。expected=$expected actual=${text(view)}",
    ) { text(view) == expected }

    private fun awaitCondition(message: String, block: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 7_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (block()) return
            SystemClock.sleep(25)
        }
        fail(message)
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

    private companion object {
        const val SKK_PACKAGE = "se.haya.skk"
    }
}
