package se.haya.skk.testeditor

import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** adb で本 IME を有効化した専用エミュレーターで実行します。外部送信はしません。 */
@RunWith(AndroidJUnit4::class)
class PhysicalInputTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation.apply {
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
    }
    private val device = UiDevice.getInstance(instrumentation)

    /** 辞書検索の完了を待たずに送った確定・送り変換・候補ラベルを順序どおり適用します。 */
    @Test fun consecutiveConversionAndCommitKeysStayOrdered() {
        withSendEditor { editor, counter ->
            // 既存の学習順位は保持し、検索を待たず送ったキー列の順序と一回確定を検証します。
            val expected = Regex("日本書く候補(?:10|[1-9])")
            val expectedCounter = "入力先への Enter／アクション: 2 回"
            data class EditorSnapshot(
                val text: String,
                val composingSpanStart: Int,
                val composingSpanEnd: Int,
                val counterText: String,
            )

            // 候補のプレビューと確定後の本文は同じなので、未確定範囲と配送回数も同じ時点で確認します。
            lateinit var snapshot: EditorSnapshot
            val ordered = awaitEditorState(editor, UI_TIMEOUT_MS, counter, action = {
                type("Nihon ")
                key(KeyEvent.KEYCODE_ENTER)
                type("KakU")
                key(KeyEvent.KEYCODE_ENTER)
                type("Tesuto   a")
            }) {
                val editable = editor.text
                snapshot = EditorSnapshot(
                    editable.toString(),
                    BaseInputConnection.getComposingSpanStart(editable),
                    BaseInputConnection.getComposingSpanEnd(editable),
                    counter.text.toString(),
                )
                expected.matches(snapshot.text) && snapshot.composingSpanStart == -1 &&
                    snapshot.composingSpanEnd == -1 && snapshot.counterText == expectedCounter
            }
            assertTrue("本文が $expected に一致し、未確定範囲の両端が -1 で、配送回数が 2 回になるまでに時間切れになりました。" +
                "最後の観測は本文「${snapshot.text}」、未確定範囲の開始位置 ${snapshot.composingSpanStart}、" +
                "終了位置 ${snapshot.composingSpanEnd}、配送回数表示「${snapshot.counterText}」です。", ordered)
        }
    }

    /** K14: TABは読みだけを補完し、取消で元へ戻り、受諾後のSpaceで変換します。 */
    @Test fun manualCompletionStaysInCompositionAndCancelRestoresPrefix() {
        withSendEditor { editor, counter ->
            awaitText(editor, "に") { type("Ni") }
            awaitComposition(editor, "にほん", 0, 3) { key(KeyEvent.KEYCODE_TAB) }
            awaitText(editor, "にほん") { key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON) }
            awaitText(editor, "に") { key(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON) }
            awaitText(editor, "日本") {
                key(KeyEvent.KEYCODE_TAB)
                key(KeyEvent.KEYCODE_SPACE)
            }
            awaitComposition(editor, "日本", -1, -1) { key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON) }
            assertEquals("入力先への Enter／アクション: 0 回", text(counter))
        }
    }

    /** I10: パスワード欄では SKK の未確定表示も候補表示も作らず、入力先の文字をそのまま通します。 */
    @Test fun passwordEditorBypassesSkkAndKeepsLiteralText() {
        launchWithoutLearning().use { scenario ->
            val password = scenario.editorStartingWith("パスワード")
            awaitProtectedEditor(password) { scenario.onActivity { password.requestFocus() } }
            awaitComposition(password, "Nihon ", -1, -1) { type("Nihon ") }
            assertFalse(statusViewIsVisible())
        }
    }

    /** I10: 候補を表示した通常欄からパスワード欄へ移っても、通常欄を保ち未確定文字を持ち込みません。 */
    @Test fun switchingCandidateToPasswordPreservesNormalTextWithoutLeakingComposition() {
        launchWithoutLearning().use { scenario ->
            val normal = scenario.editorStartingWith("送信")
            val password = scenario.editorStartingWith("パスワード")
            awaitIme(normal) { scenario.onActivity { normal.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitText(normal, "日本") { type("Nihon ") }

            awaitProtectedEditor(password) { scenario.onActivity { password.requestFocus() } }
            awaitComposition(password, "Nihon ", -1, -1) { type("Nihon ") }
            assertEquals("日本", text(normal))
            assertFalse(statusViewIsVisible())
        }
    }

    /** K01・K02・I02: Enterは残余確定後に入力先へ渡し、文字種切替は入力先へ渡しません。 */
    @Test fun terminalRomajiEnterReachesEditorAndPreservesKanaModes() {
        withSendEditor { editor, counter ->
            awaitText(editor, "ん") {
                type("n")
                key(KeyEvent.KEYCODE_ENTER)
            }
            awaitText(editor, "んン") {
                type("q")
                type("n")
                key(KeyEvent.KEYCODE_ENTER)
            }
            awaitText(editor, "んンカナ") { type("kana") }
            awaitText(editor, "んンカナきって") {
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("kitte")
            }
            awaitText(counter, "入力先への Enter／アクション: 2 回")
        }
    }

    /** K04・K07・K08: 送りや注釈が確定文字へ二重に付かないことを実配送で確認します。 */
    @Test fun okuriAbbrevAndPrefixSuffixCommitExactlyOnce() {
        withSendEditor { editor, counter ->
            awaitText(editor, "書く") { type("KaKu") }
            awaitText(editor, "書くエーピーアイ") {
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("/API ")
            }
            awaitText(editor, "書くエーピーアイ第") {
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                type("Dai>")
            }
            awaitText(editor, "書くエーピーアイ第回") { type(">kai ") }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            assertEquals("入力先への Enter／アクション: 0 回", text(counter))
        }
    }

    /** 子音の大文字を忘れても、母音の大文字で送りを開始します。 */
    @Test fun uppercaseVowelStartsPendingConsonantOkuri() {
        withSendEditor { editor, counter ->
            awaitText(editor, "書く") { type("KakU") }
            awaitComposition(editor, "書く", -1, -1) { key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON) }
            assertEquals("入力先への Enter／アクション: 0 回", text(counter))
        }
    }

    /** F05・K02: 内部カーソルの編集は入力先の確定済み文字に触れません。 */
    @Test fun internalReadingEditPreservesCommittedPrefix() {
        withSendEditor { editor, _ ->
            awaitText(editor, "あ日本") { type("aNihon ") }
            awaitText(editor, "あニアン") {
                key(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON)
                key(KeyEvent.KEYCODE_DPAD_LEFT)
                key(KeyEvent.KEYCODE_DPAD_LEFT)
                type("a")
                key(KeyEvent.KEYCODE_FORWARD_DEL)
                type("q")
            }
        }
    }

    @Test fun cancelEmptyLookupRegistrationRestoresEditableReading() {
        withSendEditor { editor, counter ->
            type("Mitorokupamyu ")
            awaitRegistration(editor, "みとろくぱみゅ")
            val reading = "みとろくぱみゅ"
            awaitComposition(editor, reading, 0, reading.length) { key(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON) }
            awaitText(editor, "みとろくぱみ") { key(KeyEvent.KEYCODE_DEL) }
            assertEquals("入力先への Enter／アクション: 0 回", text(counter))
        }
    }

    @Test fun cancelRegistrationRestoresLastSingleCandidate() {
        withSendEditor { editor, counter ->
            type("Nihon   ")
            awaitRegistration(editor, "にほん")
            awaitText(editor, "二本") { key(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON) }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            assertEquals("入力先への Enter／アクション: 0 回", text(counter))
        }
    }

    @Test fun cancelRegistrationRestoresLastMenuAndItsLabel() {
        withSendEditor { editor, counter ->
            val candidatePattern = Regex("候補(?:10|[1-9])")
            val reading = "てすと"
            var lastCandidate = ""
            assertTrue("候補メニューが表示されません", awaitEditorState(
                editor, UI_TIMEOUT_MS, action = { type("Tesuto   ") },
            ) {
                lastCandidate = editor.text.toString()
                candidatePattern.matches(lastCandidate)
            })
            var registrationShown = false
            for (step in 1..12) {
                // ページ送りと登録開始は、IME が入力欄に反映した本文で判別します。
                var current = lastCandidate
                val advanced = awaitEditorState(editor, UI_TIMEOUT_MS, action = { key(KeyEvent.KEYCODE_SPACE) }) {
                    current = editor.text.toString()
                    current == reading || (candidatePattern.matches(current) && current != lastCandidate)
                }
                if (!advanced) {
                    fail("Space の $step 回目で次の候補または「$reading」が入力欄に反映されません。" +
                        "直前の候補「$lastCandidate」、待機中に観測した本文「$current」\n" +
                        "入力欄 ${editorFailureState(editor)}\nSKK のアクセシビリティ窓 ${registrationWindowState()}")
                }
                if (current == reading) {
                    // 登録窓の描画は入力欄への読みの反映と独立しているので、表示も確かめます。
                    awaitRegistration(editor, reading)
                    registrationShown = true
                    break
                }
                lastCandidate = current
            }
            assertTrue("候補を使い切っても登録に移りません", registrationShown)
            awaitText(editor, lastCandidate) { key(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON) }
            awaitComposition(editor, lastCandidate, -1, -1) { type("a") }
            assertEquals("入力先への Enter／アクション: 0 回", text(counter))
            awaitText(counter, "入力先への Enter／アクション: 1 回") { key(KeyEvent.KEYCODE_ENTER) }
        }
    }

    /** K06: 十分な高さでは4番目まで表示し、fで選んでもラベル文字を本文へ混ぜません。 */
    @Test fun fourthMenuLabelCommitsCandidateWithoutAnnotationOrLiteralKey() {
        withSendEditor { editor, counter ->
            type("Tesuto   ")
            val candidateRows = By.pkg(SKK_PACKAGE).desc(Regex("[asdfjkl]: 候補(?:10|[1-9]).*").toPattern())
            val selected = device.wait(Condition<UiDevice, String?> { ui ->
                val rows = ui.findObjects(candidateRows)
                if (rows.size < 4) return@Condition null
                val description = rows.mapNotNull { it.contentDescription }
                    .firstOrNull { it.startsWith("f: 候補") } ?: return@Condition null
                val candidate = Regex("^f: (候補(?:10|[1-9]))、").find(description)?.groupValues?.get(1)
                    ?: return@Condition null
                candidate.takeIf { description.contains("、注釈: 注釈${candidate.removePrefix("候補")}") }
            }, UI_TIMEOUT_MS)
            assertNotNull("十分な高さで4番目の候補・ラベル・注釈を表示できません", selected)
            awaitComposition(editor, checkNotNull(selected), -1, -1) { type("f") }
            assertFalse("候補確定後にラベル文字 f を入力しました", text(editor).endsWith("f"))
            assertEquals("入力先への Enter／アクション: 0 回", text(counter))
            awaitText(counter, "入力先への Enter／アクション: 1 回") { key(KeyEvent.KEYCODE_ENTER) }
        }
    }

    /** 固定候補の操作試験は学習を抑止し、保存の受入試験と分離します。 */
    private fun launchWithoutLearning(): ActivityScenario<InputTestActivity> = ActivityScenario.launch(
        android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
            .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true),
    )

    private fun withSendEditor(block: (EditText, TextView) -> Unit) {
        launchWithoutLearning().use { scenario ->
            lateinit var editor: EditText
            lateinit var counter: TextView
            scenario.onActivity { activity ->
                val views = descendants(activity.window.decorView)
                editor = views.filterIsInstance<EditText>().first { it.hint.toString().startsWith("送信") }
                counter = views.filterIsInstance<TextView>().first { it.text.toString().startsWith("入力先への") }
            }
            awaitIme(editor) { scenario.onActivity { editor.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            block(editor, counter)
        }
    }

    @Test fun candidateEnterConfirmsAndReachesEditorExactlyOnce() {
        withSendEditor { editor, counter ->
            awaitText(editor, "日本") { type("Nihon ") }
            awaitComposition(editor, "日本", -1, -1) { key(KeyEvent.KEYCODE_ENTER) }
            awaitText(counter, "入力先への Enter／アクション: 1 回")
            awaitText(counter, "入力先への Enter／アクション: 2 回") { key(KeyEvent.KEYCODE_ENTER) }
            assertEquals("日本", text(editor))
        }
    }

    @Test fun candidateEnterAddsOneNewlineToMultilineEditor() {
        launchWithoutLearning().use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitIme(editor) { scenario.onActivity { editor.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitText(editor, "日本") { type("Nihon ") }
            awaitComposition(editor, "日本\n", -1, -1) { key(KeyEvent.KEYCODE_ENTER) }
        }
    }

    @Test fun changingEditorPreservesOldTextAndStartsFreshInput() {
        launchWithoutLearning().use { scenario ->
            lateinit var first: EditText
            lateinit var second: EditText
            scenario.onActivity { activity ->
                val editors = descendants(activity.window.decorView).filterIsInstance<EditText>()
                first = editors[0]
                second = editors[1]
            }
            awaitIme(first) { scenario.onActivity { first.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitText(first, "に") { type("Ni") }
            awaitIme(second) { scenario.onActivity { second.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitText(second, "あ") { type("a") }
            assertEquals("に", text(first))
        }
    }

    @Test fun externalCursorMovementDoesNotReplaceOldCandidate() {
        launchWithoutLearning().use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitIme(editor) { scenario.onActivity { editor.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitText(editor, "日本") { type("Nihon ") }
            // 別プロセスのIMEが外部移動を処理し、未確定範囲を解除するまで待ちます。
            assertTrue("外部カーソル移動の処理が完了しません", awaitEditorState(
                editor, UI_TIMEOUT_MS, action = { scenario.onActivity { editor.setSelection(0) } },
            ) {
                editor.selectionStart == 0 && editor.selectionEnd == 0 &&
                    BaseInputConnection.getComposingSpanStart(editor.text) == -1
            })
            awaitText(editor, "あ日本") { type("a") }
        }
    }

    private fun type(value: String) {
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(value.toCharArray())!!
        events.forEach { instrumentation.sendKeySync(it) }
        instrumentation.waitForIdleSync()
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

    private fun awaitProtectedEditor(editor: EditText, focus: () -> Unit) {
        val selected = selectedIme()
        val served = awaitEditorState(editor, UI_TIMEOUT_MS, action = focus) { isServedEditor(editor) }
        // 保護欄では座標監視を開始しないため、入力先の接続と状態表示の消失を確認します。
        val statusGone = served && device.wait(Until.gone(By.res(SKK_PACKAGE, "input_status")), UI_TIMEOUT_MS)
        assertTrue("パスワード欄が SKK に保護入力として提供されません。selected=$selected, " +
            "served=$served, status=${statusViewIsVisible()}", selected == SKK_IME && statusGone)
    }

    private fun awaitIme(editor: EditText, focus: () -> Unit) {
        val selected = selectedIme()
        // 座標通知の受付は入力先の切替時に失敗し得るため、Android の入力接続を確認します。
        val ready = awaitEditorState(editor, UI_TIMEOUT_MS, action = focus) {
            isServedEditor(editor)
        }
        if (selected == SKK_IME && ready) {
            device.waitForIdle()
            return
        }
        val diagnostic = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("dumpsys input_method")
        ).bufferedReader().use { reader ->
            reader.lineSequence().filter { line ->
                listOf("mCurMethodId=", "mInputStarted=", "mDecorViewVisible=", "mShowInputRequested=",
                    "hintText=", "mCandidatesVisibility=", "mIsInputViewShown=").any { it in line }
            }.joinToString("\n")
        }
        fail("SKK と入力欄の接続が準備できません。selected=$selected, ready=$ready\n$diagnostic")
    }

    private fun awaitRegistration(editor: EditText, reading: String) {
        val title = "単語登録：$reading"
        val appeared = CompletableFuture<Unit>()
        val lastEvent = AtomicReference<String?>(null)
        fun titleIsVisible(): Boolean = automation.windows.any { window ->
            val root = window.root
            root?.packageName?.toString() == SKK_PACKAGE &&
                root.findAccessibilityNodeInfosByViewId(REGISTRATION_TITLE_ID).any { node ->
                    node.isVisibleToUser && node.text?.toString() == title
                }
        }
        automation.setOnAccessibilityEventListener { event ->
            if (!appeared.isDone && (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                    event.packageName?.toString() == SKK_PACKAGE)) {
                lastEvent.set("${AccessibilityEvent.eventTypeToString(event.eventType)}, " +
                    "package=${event.packageName}, windowId=${event.windowId}, uptimeMs=${event.eventTime}")
                runCatching { if (titleIsVisible()) appeared.complete(Unit) }
                    .onFailure { appeared.completeExceptionally(it) }
            }
        }
        val visible = try {
            if (titleIsVisible()) appeared.complete(Unit)
            appeared.get(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            titleIsVisible()
        } finally {
            automation.setOnAccessibilityEventListener(null)
            appeared.cancel(false)
        }
        if (!visible) {
            fail("「$title」が表示されません。最後のアクセシビリティ通知 ${lastEvent.get() ?: "なし"}\n" +
                "入力欄 ${editorFailureState(editor)}\nSKK のアクセシビリティ窓 ${registrationWindowState()}\n" +
                "WindowManager の SKK 物理表示窓 (API ${Build.VERSION.SDK_INT}) ${physicalWindowsState()}")
        }
    }

    private fun editorFailureState(editor: EditText): String = diagnostic {
        val state = CompletableFuture<String>()
        val main = Handler(Looper.getMainLooper())
        val capture = Runnable {
            state.complete(diagnostic {
                val editable = editor.text
                "本文「$editable」、未確定範囲 ${BaseInputConnection.getComposingSpanStart(editable)}.." +
                    "${BaseInputConnection.getComposingSpanEnd(editable)}、attached=${editor.isAttachedToWindow}、" +
                    "editorFocused=${editor.hasFocus()}、windowFocused=${editor.hasWindowFocus()}、" +
                    "served=${isServedEditor(editor)}"
            })
        }
        check(main.post(capture))
        try {
            state.get(2, TimeUnit.SECONDS)
        } finally {
            main.removeCallbacks(capture)
        }
    }

    private fun registrationWindowState(): String = diagnostic {
        automation.windows.mapNotNull { window ->
            val root = window.root
            if (root?.packageName?.toString() != SKK_PACKAGE && window.title?.toString()?.startsWith("SKK") != true) {
                return@mapNotNull null
            }
            val titles = root?.findAccessibilityNodeInfosByViewId(REGISTRATION_TITLE_ID)
                ?.map { "${it.text} (visible=${it.isVisibleToUser})" }
            "id=${window.id}, title=${window.title}, registration=$titles"
        }.toString()
    }

    private fun physicalWindowsState(): String = diagnostic {
        val windows = ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("dumpsys -t 2 window windows"),
        ).bufferedReader().use { it.readText() }
        if ("WINDOW MANAGER WINDOWS" !in windows || "DUMP TIMEOUT" in windows) {
            return@diagnostic "窓一覧を取得できません"
        }
        // Android 12L 以前は独立したホストがないため、従来の IME 窓と物理入力ポップアップも記録します。
        windows.split(Regex("(?m)^  Window #\\d+ ")).mapNotNull { block ->
            val header = block.substringBefore('\n')
            if ("package=$SKK_PACKAGE " !in block ||
                listOf("SKK 物理候補ホスト", "SKK 入力ポップアップ", " InputMethod}:").none { it in header }) {
                return@mapNotNull null
            }
            val visibility = block.lineSequence().map(String::trim).filter { line ->
                listOf("mViewVisibility=", "mHasSurface=", "isOnScreen=", "isVisible=").any { line.startsWith(it) }
            }.joinToString(", ")
            "$header $visibility"
        }.toString()
    }

    private fun diagnostic(read: () -> String): String =
        runCatching(read).getOrElse { "取得失敗 (${it.javaClass.simpleName})" }

    private fun selectedIme(): String =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("settings get secure default_input_method")
        ).bufferedReader().use { it.readText().trim() }

    private fun isServedEditor(editor: EditText): Boolean {
        if (!editor.hasFocus() || !editor.hasWindowFocus() || !editor.isAttachedToWindow) return false
        val manager = editor.context.getSystemService(InputMethodManager::class.java)
        return manager.isActive(editor) && manager.isAcceptingText
    }

    private fun statusViewIsVisible(): Boolean =
        automation.windows.any { window ->
            val root = window.root
            root?.packageName?.toString() == SKK_PACKAGE &&
                root.findAccessibilityNodeInfosByViewId("$SKK_PACKAGE:id/input_status").isNotEmpty()
        }

    private fun key(code: Int, meta: Int = 0) {
        val now = SystemClock.uptimeMillis()
        instrumentation.sendKeySync(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.sendKeySync(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        instrumentation.waitForIdleSync()
    }

    private fun text(view: TextView): String {
        var value = ""
        instrumentation.runOnMainSync { value = view.text.toString() }
        return value
    }

    private fun awaitText(view: TextView, expected: String, action: () -> Unit = {}) =
        awaitEditorText(view, expected, UI_TIMEOUT_MS, action)

    private fun awaitComposition(
        editor: EditText,
        expected: String,
        start: Int,
        end: Int,
        action: () -> Unit = {},
    ) {
        var actual = ""
        var composingStart = 0
        var composingEnd = 0
        val reached = awaitEditorState(editor, UI_TIMEOUT_MS, action = action) {
            actual = editor.text.toString()
            composingStart = BaseInputConnection.getComposingSpanStart(editor.text)
            composingEnd = BaseInputConnection.getComposingSpanEnd(editor.text)
            actual == expected && composingStart == start && composingEnd == end
        }
        assertTrue("本文「$expected」の未確定範囲が $start..$end になりません。" +
            "最後の観測は本文「$actual」、未確定範囲 $composingStart..$composingEnd です。", reached)
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private companion object {
        const val SKK_PACKAGE = "se.haya.skk"
        const val SKK_IME = "$SKK_PACKAGE/.SkkInputMethodService"
        const val REGISTRATION_TITLE_ID = "$SKK_PACKAGE:id/registration_title"
        const val UI_TIMEOUT_MS = 5000L
    }
}
