package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.waitForStable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.math.abs
import org.json.JSONObject

/** 登録面と実キーボードを座標で操作し、入力先の保護と固定配置を確認します。 */
@RunWith(AndroidJUnit4::class)
class RegistrationModalTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.awaitUiAutomation().apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }
    private val device = UiDevice.getInstance(instrumentation)

    @Test fun modalKeepsGeometryAndRoutesKeyboardTouchesUntilCancel() {
        ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
            val fields = prepare(scenario)
            val before = stableGeometry(fields.first)
            val reading = openRegistration(fields.first)
            assertGeometry(before, fields.first)
            assertFooterAboveKeyboard()
            assertTrue("登録見出しが表示されません", requiredId("registration_title").text.toString().contains("単語登録"))

            val initialSelection = selection(fields.first)
            val otherSelection = selection(fields.second)
            val appText = text(fields.first)
            val otherBounds = bounds(fields.second)
            // 登録面の背後にある別入力欄の位置へ、実際のタッチを送ります。
            automation.assertUiStateDuring(200, "背後へのタップで登録枠や入力先の状態が変化しました", action = {
                assertTrue(device.click(otherBounds.centerX(), otherBounds.centerY()))
            }) {
                var correctFocus = false
                instrumentation.runOnMainSync { correctFocus = fields.first.hasFocus() && !fields.second.hasFocus() }
                correctFocus && selection(fields.first) == initialSelection &&
                    selection(fields.second) == otherSelection && modal() != null
            }
            instrumentation.runOnMainSync {
                assertTrue("背後の入力欄へフォーカスが移りました", fields.first.hasFocus())
                assertFalse("別入力欄がフォーカスされました", fields.second.hasFocus())
            }
            assertEquals("背後の入力欄の選択が変わりました", initialSelection, selection(fields.first))
            assertEquals("別入力欄の選択が変わりました", otherSelection, selection(fields.second))
            assertEquals("背後へのタップで登録が閉じました", 1, nodes().count { it.contentDescription?.toString() == MODAL })

            instrumentation.sendStringSync("sousakugo")
            await("文字キー操作前の登録本文が「そうさくご」になる") { registrationText() == "そうさくご" }
            val body = registrationText()
            val keyTop = keyboardTop()
            val key = nodes().firstOrNull {
                it.isClickable && (it.text?.toString() in CHARACTER_KEYS ||
                    it.contentDescription?.toString() in CHARACTER_KEYS) && rect(it).top >= keyTop
            }
            assertTrue("タッチ可能な文字キーが見つかりません", key != null)
            tap(requireNotNull(key))
            await("文字キーで登録本文「$body」が変化する") { registrationText() != body }
            assertEquals("登録中の文字キーがアプリ本文を変更しました", appText, text(fields.first))
            assertGeometry(before, fields.first)
            assertFooterAboveKeyboard()
            tap(requiredId("registration_cancel"))
            awaitRestoredReading(fields.first, reading)
            assertRestoredCandidateGeometry(before, fields.first)
            assertNoAppAction(scenario)
        }
    }

    @Test fun backCancelsOneFrameAndChangingEditorRemovesModal() {
        ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
            val fields = prepare(scenario)
            val before = stableGeometry(fields.first)
            val reading = openRegistration(fields.first)
            // 本文が空の登録枠でも、Back 一回で外側の読みへ戻ります。
            assertTrue(device.pressBack())
            awaitRestoredReading(fields.first, reading)
            assertRestoredCandidateGeometry(before, fields.first)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_SPACE)
            await("Space で登録モーダルが開く") { modal() != null }
            assertGeometry(before, fields.first)
            showKeyboard(fields.second)
            await("新しい入力欄に切り替わり、以前のモーダルが閉じる") { modal() == null }
            expectEditorState(fields.second, UI_TIMEOUT_MS, "別の入力欄へ移動", "元の本文と選択を維持する") {
                fields.second.text.toString() == "入力先切替用" && fields.second.selectionStart == 2 &&
                    fields.second.selectionEnd == 2
            }
            assertTrue("入力先切替でキーボードが消えました", backspace() != null)
            scenario.onActivity { assertTrue("入力先が切り替わりません", fields.second.hasFocus()) }
            assertNoAppAction(scenario)
        }
    }

    @Test fun backCancelsExactlyOneNestedRegistrationFrame() {
        ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
            val fields = prepare(scenario)
            val before = stableGeometry(fields.first)
            val reading = openRegistration(fields.first)
            val outerTitle = requiredId("registration_title").text.toString()
            instrumentation.sendStringSync(uniqueChildRomaji())
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_SPACE)
            await("外側の「$outerTitle」と異なる登録見出しと親の読みが表示される") {
                id("registration_title")?.text?.toString()?.let { it != outerTitle } == true &&
                    id("registration_parent")?.text?.isNotEmpty() == true
            }
            assertEquals("入れ子の登録がアプリ本文を変更しました", reading, text(fields.first))
            assertGeometry(before, fields.first)
            assertFooterAboveKeyboard()

            // KeyEvent と OnBackInvoked が重なっても、一回の Back は一階層だけを閉じます。
            assertTrue(device.pressBack())
            await("Back 一回で外側の登録「$outerTitle」へ戻る") {
                modal() != null && id("registration_title")?.text?.toString() == outerTitle
            }
            automation.assertUiStateDuring(300, "Back 一回で外側の登録まで閉じました") {
                modal() != null && id("registration_title")?.text?.toString() == outerTitle
            }
            assertEquals("外側の登録へ戻りません", outerTitle, requiredId("registration_title").text.toString())
            assertEquals("入れ子の取消がアプリ本文を変更しました", reading, text(fields.first))
            assertGeometry(before, fields.first)
            assertFooterAboveKeyboard()

            assertTrue(device.pressBack())
            awaitRestoredReading(fields.first, reading)
            assertRestoredCandidateGeometry(before, fields.first)
            assertNoAppAction(scenario)
        }
    }

    @Test fun registerButtonSavesChildAndOuterCancelDiscardsOuterDraft() {
        ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
            val fields = prepare(scenario)
            val before = stableGeometry(fields.first)
            val reading = openRegistration(fields.first)
            val outerTitle = requiredId("registration_title").text.toString()
            val childRomaji = uniqueChildRomaji()
            instrumentation.sendStringSync(childRomaji)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_SPACE)
            await("外側の「$outerTitle」と異なる登録見出しと親の読みが表示される") {
                id("registration_title")?.text?.toString()?.let { it != outerTitle } == true &&
                    id("registration_parent")?.text?.isNotEmpty() == true
            }
            val childReading = requiredId("registration_title").text.toString().removePrefix("単語登録：")
            instrumentation.sendStringSync("sousakugo")
            await("子の本文が「そうさくご」になり登録操作が有効になる") {
                id("registration_register")?.isEnabled == true && registrationText() == "そうさくご"
            }
            val childBody = registrationText()
            assertFooterAboveKeyboard()
            assertGeometry(before, fields.first)
            // 子の登録は直ちに保存されるため、失敗時もこの一件だけを回復できる情報を先に残します。
            val recovery = File(instrumentation.targetContext.cacheDir, "registration-modal-entry-${UUID.randomUUID()}.json")
            recovery.writeText(JSONObject().put("romaji", childRomaji).put("reading", childReading)
                .put("candidate", childBody).toString())
            var failure: Throwable? = null
            try {
                tap(requiredId("registration_register"))
                await("外側の登録「$outerTitle」の本文に子の候補「$childBody」が反映される") {
                    modal() != null && id("registration_title")?.text?.toString() == outerTitle &&
                        registrationText().contains(childBody)
                }
                assertEquals("内側の登録がアプリ本文を変更しました", reading, text(fields.first))
                assertGeometry(before, fields.first)
                assertFooterAboveKeyboard()
                // 外側の入力案は取り消します。保存済みの子の一件は finally で個別に削除します。
                tap(requiredId("registration_cancel"))
                awaitRestoredReading(fields.first, reading)
                assertRestoredCandidateGeometry(before, fields.first)
                assertNoAppAction(scenario)
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try {
                    deleteCreatedChild(fields.first, childRomaji, childReading, childBody,
                        requireSavedCandidate = failure == null)
                    assertTrue("試験用の回復記録を削除できません", recovery.delete())
                } catch (cleanupError: Throwable) {
                    captureFailure()
                    if (failure != null) failure.addSuppressed(cleanupError) else throw cleanupError
                }
            }
        }
    }

    @Test fun landscapeLongBodyKeepsFooterReachableAndRotationRemovesModal() {
        ActivityScenario.launch(InputTestActivity::class.java).use { scenario ->
            var previousOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            scenario.onActivity {
                previousOrientation = it.requestedOrientation
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            try {
                await("入力先の構成が横向きに更新される") {
                    var landscape = false
                    scenario.onActivity { landscape = it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
                    landscape
                }
                val fields = prepare(scenario)
                val before = stableGeometry(fields.first)
                val reading = openRegistration(fields.first)
                // 単語は保存せず、本文をスクロールが必要な長さまで伸ばします。
                instrumentation.sendStringSync("sousakugo".repeat(28))
                await("登録本文が100文字以上になる") { registrationText().length >= 100 }
                assertGeometry(before, fields.first)
                assertFooterAboveKeyboard()
                assertRegistrationEditorHasVisibleLine()
                captureVerifiedLandscape()
                assertEquals("長い登録本文がアプリへ漏れました", reading, text(fields.first))
                tap(requiredId("registration_cancel"))
                awaitRestoredReading(fields.first, reading)
                assertRestoredCandidateGeometry(before, fields.first)
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_SPACE)
                await("Space で登録モーダルが開く") { modal() != null }
                instrumentation.sendStringSync("tamesigaki")
                await("登録本文が「ためしがき」になる") { registrationText() == "ためしがき" }
                assertEquals("回転前に登録本文がアプリへ漏れました", reading, text(fields.first))
                assertNoAppAction(scenario)
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                // 回転で作り直された入力欄に接続し、古い登録画面と本文が引き継がれないことを確認します。
                var recreatedEditor: EditText? = null
                await("縦向きの再作成後の入力欄が窓フォーカスを得る") {
                    if (scenario.state == Lifecycle.State.RESUMED) scenario.onActivity { activity ->
                        val editor = editors(activity.window.decorView).first()
                        if (activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
                            editor !== fields.first && editor.hasWindowFocus()) recreatedEditor = editor
                    }
                    recreatedEditor != null
                }
                val portraitEditor = requireNotNull(recreatedEditor)
                showKeyboard(portraitEditor)
                await("古い登録モーダルが閉じる") { modal() == null }
                assertEquals("新しい入力欄に以前の登録本文が入りました", "", text(portraitEditor))
                awaitEditorText(portraitEditor, "あ", UI_TIMEOUT_MS) { instrumentation.sendStringSync("a") }
                assertTrue("新しい入力欄への入力で以前の登録画面が開きました", modal() == null)
                assertNoAppAction(scenario)
            } catch (error: Throwable) {
                captureFailure()
                throw error
            } finally {
                scenario.onActivity { it.requestedOrientation = previousOrientation }
            }
        }
    }

    private fun prepare(scenario: ActivityScenario<InputTestActivity>): Pair<EditText, EditText> {
        await("入力確認画面が再開し、その窓がフォーカスを得る") {
            var ready = false
            if (scenario.state == Lifecycle.State.RESUMED) {
                scenario.onActivity { activity ->
                    val decor = activity.window.decorView
                    ready = decor.isAttachedToWindow && decor.hasWindowFocus()
                }
            }
            ready
        }
        assertEquals("入力確認画面が再開されていません", Lifecycle.State.RESUMED, scenario.state)
        lateinit var result: Pair<EditText, EditText>
        scenario.onActivity { activity ->
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val fields = editors(activity.window.decorView)
            result = fields[0] to fields[1]
            fields[0].setText("")
            fields[1].setText("入力先切替用")
            fields[1].setSelection(2)
            fields[0].requestFocus()
        }
        showKeyboard(result.first)
        return result
    }

    private fun openRegistration(editor: EditText): String {
        expectEditorState(editor, UI_TIMEOUT_MS, "登録前の読み入力", "読み=「ぽにゅぽろぱみゅ」",
            action = { instrumentation.sendStringSync("Ponyuporopamyu") }) {
            withoutSkkMarker(editor.text.toString()) == "ぽにゅぽろぱみゅ"
        }
        val reading = text(editor)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_SPACE)
        await("単語登録「ぽにゅぽろぱみゅ」の見出しと取消操作が表示される") {
            modal() != null && id("registration_title")?.text?.toString() == "単語登録：ぽにゅぽろぱみゅ" &&
                id("registration_cancel")?.isEnabled == true
        }
        assertEquals("登録開始時に外側の読みが変わりました", reading, text(editor))
        return reading
    }

    private data class Geometry(
        val keyboard: Rect,
        val backspace: Rect,
        val editor: Rect,
        val editorInScrollContent: Rect,
        val viewport: Rect,
        val imeTop: Int?,
        val candidateRows: Rect?,
    )

    private fun geometry(editor: EditText): Geometry? {
        val keyboard = keyboardBounds() ?: return null
        val currentNodes = nodes()
        val backspace = backspace(currentNodes) ?: return null
        val modalWindow = currentNodes.firstOrNull { it.contentDescription?.toString() == MODAL }?.windowId
        val candidateRows = currentNodes.firstOrNull {
            it.windowId != modalWindow && it.viewIdResourceName == "$IME:id/candidate_status_container"
        }?.let(::rect)
        val editorBounds = Rect()
        val editorInScrollContent = Rect()
        val viewport = Rect()
        var imeTop: Int? = null
        instrumentation.runOnMainSync {
            val scroll = generateSequence(editor.parent) { it.parent }.filterIsInstance<ScrollView>().first()
            scroll.getGlobalVisibleRect(viewport)
            val location = IntArray(2).also(editor::getLocationOnScreen)
            editorBounds.set(location[0], location[1], location[0] + editor.width, location[1] + editor.height)
            editor.getDrawingRect(editorInScrollContent)
            scroll.offsetDescendantRectToMyCoords(editor, editorInScrollContent)
            if (Build.VERSION.SDK_INT >= 30) {
                val insets = editor.rootWindowInsets
                if (insets?.isVisible(WindowInsets.Type.ime()) == true) {
                    val windowManager = editor.context.getSystemService(WindowManager::class.java)
                    imeTop = windowManager.currentWindowMetrics.bounds.bottom -
                        insets.getInsets(WindowInsets.Type.ime()).bottom
                }
            }
        }
        return Geometry(keyboard, rect(backspace), editorBounds, editorInScrollContent, viewport, imeTop, candidateRows)
    }

    private fun stableGeometry(editor: EditText): Geometry {
        await("文字キーが画面内に配置される") {
            geometry(editor)?.let {
                it.backspace.bottom <= device.displayHeight && it.candidateRows == null && !it.viewport.isEmpty &&
                    (Build.VERSION.SDK_INT < 30 || it.imeTop != null)
            } == true
        }
        val key = device.findObject(By.pkg(IME).desc("⌫")) ?: device.findObject(By.pkg(IME).text("⌫"))
        requireNotNull(key) { "表示が安定するのを待つ文字キーがありません" }
        val settled = key.waitForStable(stableTimeoutMs = UI_TIMEOUT_MS, stableIntervalMs = 250,
            requireStableScreenshot = false)
        assertFalse("文字キーの表示が安定しません", settled.isTimeout)
        return requireNotNull(geometry(editor))
    }

    private fun assertGeometry(before: Geometry, editor: EditText) {
        // 表示領域の変化で入力欄がスクロールした後も、欄の配置と可視性を確認します。
        val settled = device.awaitUiStep(UI_TIMEOUT_MS, "登録モーダル表示中の配置",
            "キーボード、入力欄のレイアウト、入力先の表示領域が $before と一致する",
            observe = { geometry(editor) }) { current ->
            current != null && current.copy(editor = before.editor) == before &&
                Rect.intersects(current.editor, current.viewport)
        }
        automation.assertUiStateDuring(250, "登録の表示でキーボードまたは入力欄が移動しました") {
            settled == geometry(editor)
        }
    }

    private fun assertRestoredCandidateGeometry(before: Geometry, editor: EditText) {
        // 取消で読みの候補が戻るまで待ち、候補行の実測高を入力先の可視領域と照合します。
        device.awaitUiStep(UI_TIMEOUT_MS, "取消後の候補行の配置",
            "文字キーと入力欄のレイアウトは $before と同じで、候補行の分だけ入力先の表示領域が縮む",
            observe = { geometry(editor) }) { current ->
            val rows = current?.candidateRows
            current != null && rows != null && !rows.isEmpty && current.backspace == before.backspace &&
                current.editorInScrollContent == before.editorInScrollContent &&
                Rect.intersects(current.editor, current.viewport) &&
                current.viewport.bottom <= rows.top && current.viewport.bottom < before.viewport.bottom &&
                if (Build.VERSION.SDK_INT >= 30) {
                    before.imeTop?.let { abs(it - rows.bottom) <= 1 } == true && current.imeTop == rows.top
                } else {
                    abs(before.viewport.bottom - rows.bottom) <= 1 &&
                        abs(before.viewport.bottom - current.viewport.bottom - rows.height()) <= 1
                }
        }
    }

    private fun assertFooterAboveKeyboard() {
        val top = keyboardTop()
        val density = instrumentation.targetContext.resources.displayMetrics.density
        listOf("registration_register", "registration_cancel").forEach { name ->
            val bounds = rect(requiredId(name))
            assertTrue("登録操作が表示領域外です: $name bounds=$bounds displayWidth=${device.displayWidth}", bounds.left >= 0 && bounds.right <= device.displayWidth && bounds.top >= 0)
            assertTrue("登録操作がキーボードに重なっています: $name", bounds.bottom <= top)
            assertTrue("登録操作が下端から離れています: $name", top - bounds.bottom <= 48 * density)
        }
    }

    // 通常の候補窓は候補がある間だけ開くため、文字キーを表示する窓を測ります。
    private fun keyboardBounds(): Rect? = automation.windows
        .filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        .mapNotNull { it.root }
        .firstOrNull { it.isVisibleToUser && it.packageName?.toString() == IME }
        ?.let(::rect)?.takeUnless { it.isEmpty }

    private fun keyboardTop(): Int = checkNotNull(keyboardBounds()) { "文字キーの表示領域が見つかりません" }.top

    private fun uniqueChildRomaji(): String {
        val syllables = listOf("a", "i", "u", "e", "o", "ka", "ki", "ku", "ke", "ko", "sa", "si", "su", "se", "so", "ta")
        val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
            .map { syllables[it.digitToInt(16)] }.joinToString("")
        return "Myu$suffix"
    }

    /** 生成した読みと候補の一致を確認した一件だけを、通常の削除確認から除去します。 */
    private fun deleteCreatedChild(
        editor: EditText,
        romaji: String,
        reading: String,
        candidate: String,
        requireSavedCandidate: Boolean,
    ) {
        repeat(4) { key(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON) }
        await("以前の登録が閉じ、入力先の読みが消える") { modal() == null && text(editor).isEmpty() }
        instrumentation.sendStringSync(romaji)
        await("削除対象の読み「$reading」が入力先に表示される") { withoutSkkMarker(text(editor)) == reading }
        val readingPresentation = text(editor)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_SPACE)
        await("唯一の候補「$candidate」または未登録の入力画面が表示される") {
            id("registration_title")?.text?.toString() == "単語登録：$reading" || soleTouchCandidate() == candidate
        }
        if (modal() != null) {
            assertEquals("別の読みの登録面が開きました", "単語登録：$reading", requiredId("registration_title").text.toString())
            assertFalse("子の候補が辞書に保存されていません", requireSavedCandidate)
            tap(requiredId("registration_cancel"))
            return
        }
        assertEquals("削除時の読みが試験で保存した読みと一致しません", reading, withoutSkkMarker(text(editor)))
        assertEquals("削除対象が試験で保存した唯一の候補と一致しません", candidate, soleTouchCandidate())
        key(KeyEvent.KEYCODE_X, KeyEvent.META_SHIFT_ON)
        val confirmation = "削除確認: $reading → $candidate"
        await("削除確認「$confirmation」が表示される") {
            nodes().any { it.text?.toString()?.contains(confirmation) == true }
        }
        // 確認表示の読みと表記が両方一致するまで、削除の y は送信しません。
        assertTrue("削除確認の対象が一致しません", nodes().any { it.text?.toString()?.contains(confirmation) == true })
        instrumentation.sendStringSync("y")
        await("削除確認が閉じ、以前の読み「$readingPresentation」へ戻る") {
            nodes().none { it.text?.toString()?.contains(confirmation) == true } &&
                modal() == null && text(editor) == readingPresentation
        }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_SPACE)
        await("削除後は読み「$reading」の登録モーダルが開く") {
            modal() != null && id("registration_title")?.text?.toString() == "単語登録：$reading"
        }
        tap(requiredId("registration_cancel"))
        await("取消で登録モーダルが閉じる") { modal() == null }
    }

    // タッチ表示ではアプリ本文は ▼読みのままで、選択候補の表記は IME の一覧にあります。
    private fun soleTouchCandidate(): String? {
        val candidates = nodes().filter { node ->
            if (!node.isClickable || node.className?.toString() != "android.widget.LinearLayout" ||
                node.contentDescription.isNullOrBlank()) return@filter false
            var parent = node.parent
            var insideCandidates = false
            while (parent != null) {
                if (parent.viewIdResourceName == "$IME:id/candidate_status_container") insideCandidates = true
                parent = parent.parent
            }
            insideCandidates
        }
        return candidates.singleOrNull()?.contentDescription?.toString()
    }

    private fun withoutSkkMarker(value: String): String = when (value.firstOrNull()) {
        '▽', '▼' -> value.substring(1)
        else -> value
    }

    private fun key(code: Int, modifiers: Int) {
        val now = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, modifiers))
        instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, modifiers))
    }

    private fun assertRegistrationEditorHasVisibleLine() {
        val editor = requiredId("registration_editor")
        val visible = rect(editor)
        var parent = editor.parent
        // 長い本文の全体高ではなく、スクロール枠と祖先で切り取られた可視高を確認します。
        while (parent != null) {
            if (!visible.intersect(rect(parent))) visible.setEmpty()
            parent = parent.parent
        }
        val modalBounds = rect(requireNotNull(modal()))
        if (!visible.intersect(modalBounds)) visible.setEmpty()
        val footerTop = minOf(rect(requiredId("registration_register")).top,
            rect(requiredId("registration_cancel")).top)
        visible.bottom = minOf(visible.bottom, footerTop)
        val minimumHeight = 16 * instrumentation.targetContext.resources.displayMetrics.density
        assertTrue("横画面で登録本文の一行が見えません: $visible", !visible.isEmpty && visible.height() >= minimumHeight)
    }

    /** 長い合成本文を表示した検証済み画面を、取消と回転の前に記録します。 */
    private fun captureVerifiedLandscape() {
        val bitmap = requireNotNull(automation.takeScreenshot()) { "横画面の検証画像を取得できません" }
        try {
            File(instrumentation.targetContext.cacheDir, "registration-modal-verified-landscape.png")
                .outputStream().use { output ->
                    assertTrue("横画面の検証画像を保存できません", bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                }
        } finally {
            bitmap.recycle()
        }
    }

    private fun modal() = nodes().firstOrNull { it.contentDescription?.toString() == MODAL }
    private fun id(name: String) = nodes().firstOrNull { it.viewIdResourceName == "$IME:id/$name" }
    private fun requiredId(name: String) = requireNotNull(id(name)) { "登録操作が見つかりません: $name" }
    private fun registrationText() = id("registration_editor")?.text?.toString().orEmpty()
    private fun backspace(visibleNodes: List<AccessibilityNodeInfo> = nodes()) = visibleNodes.firstOrNull {
        it.text?.toString() == "⌫" || it.contentDescription?.toString() == "⌫"
    }
    private fun rect(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    private fun nodes(): List<AccessibilityNodeInfo> {
        fun descend(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = listOf(node) +
            (0 until node.childCount).flatMap { node.getChild(it)?.let(::descend).orEmpty() }
        return automation.windows.flatMap { it.root?.let(::descend).orEmpty() }
            .filter { it.isVisibleToUser && it.packageName?.toString() == IME }
    }

    private fun tap(node: AccessibilityNodeInfo) {
        val bounds = rect(node)
        assertTrue("登録操作のタップを配送できません: ID=${node.viewIdResourceName}、座標=$bounds",
            node.isEnabled && !bounds.isEmpty && device.click(bounds.centerX(), bounds.centerY()))
    }

    private fun showKeyboard(editor: EditText) {
        awaitEditorReady(editor, UI_TIMEOUT_MS) { instrumentation.runOnMainSync { editor.requestFocus() } }
        var requested = false
        instrumentation.runOnMainSync {
            requested = editor.context.getSystemService(InputMethodManager::class.java)
                .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
        }
        device.awaitInitialImeKey(automation, "⌫", showRequested = requested)
    }

    private fun awaitRestoredReading(editor: EditText, reading: String) {
        await("取消の後に登録モーダルが閉じる") { modal() == null }
        expectEditorState(editor, UI_TIMEOUT_MS, "取消の後の読み復元",
            "本文=「$reading」、選択=${reading.length}:${reading.length}、未確定範囲あり") {
            editor.text.toString() == reading && editor.selectionStart == reading.length &&
                editor.selectionEnd == reading.length &&
                android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.text) >= 0
        }
    }

    private fun bounds(view: View): Rect {
        val result = Rect()
        instrumentation.runOnMainSync {
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            result.set(location[0], location[1], location[0] + view.width, location[1] + view.height)
        }
        return result
    }

    private fun text(editor: EditText): String {
        var result = ""
        instrumentation.runOnMainSync { result = editor.text.toString() }
        return result
    }

    private fun selection(editor: EditText): Pair<Int, Int> {
        var result = 0 to 0
        instrumentation.runOnMainSync { result = editor.selectionStart to editor.selectionEnd }
        return result
    }

    private fun assertNoAppAction(scenario: ActivityScenario<InputTestActivity>) {
        scenario.onActivity { assertEquals("登録操作がアプリのアクションを実行しました", 0, it.editorActionCount) }
    }

    private fun editors(view: View): List<EditText> = when (view) {
        is EditText -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { editors(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun await(expected: String, condition: () -> Boolean) {
        val started = SystemClock.elapsedRealtime()
        if (!device.waitForUiState(UI_TIMEOUT_MS, condition)) {
            val last = "見出し=「${id("registration_title")?.text}」、本文=「${registrationText()}」、" +
                "モーダルあり=${modal() != null}、窓=${automation.windowObservation()}"
            captureFailure()
            throw AssertionError(stepTimeout("単語登録モーダル", expected, last, started, UI_TIMEOUT_MS))
        }
    }

    /** 後始末で表示が消える前に、合成入力だけを含む試験画面をアプリ専用領域へ残します。 */
    private fun captureFailure() {
        val directory = File(instrumentation.targetContext.cacheDir, "registration-modal-failure")
        directory.mkdirs()
        runCatching { device.dumpWindowHierarchy(File(directory, "hierarchy.xml")) }
        runCatching {
            automation.takeScreenshot()?.let { bitmap ->
                try {
                    File(directory, "screen.png").outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }

    companion object {
        private const val UI_TIMEOUT_MS = 20_000L
        private const val IME = "se.haya.skk"
        private const val MODAL = "単語登録モーダル"
        // モード切替にも使う q や「あ」は避け、本文を変えるキーを選びます。
        private val CHARACTER_KEYS = setOf("a", "か", "カ")

        @JvmStatic
        @BeforeClass
        fun showTouchKeysWithHardwareKeyboard() {
            enableTouchKeysThroughSettings(InstrumentationRegistry.getInstrumentation())
        }
    }
}
