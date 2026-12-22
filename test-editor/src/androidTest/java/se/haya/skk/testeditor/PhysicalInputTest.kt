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
    private val automation = instrumentation.awaitUiAutomation().apply {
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
            // 候補のプレビューと確定後の本文は同じなので、未確定範囲と配送回数も同じ時点で確認します。
            expectEditorState(editor, UI_TIMEOUT_MS, "変換・確定の連続配送",
                "本文が $expected に一致、未確定範囲なし、$expectedCounter", counter, action = {
                    type("Nihon ")
                    key(KeyEvent.KEYCODE_ENTER)
                    type("KakU")
                    key(KeyEvent.KEYCODE_ENTER)
                    type("Tesuto   a")
                }) {
                val editable = editor.text
                expected.matches(editable) && BaseInputConnection.getComposingSpanStart(editable) == -1 &&
                    BaseInputConnection.getComposingSpanEnd(editable) == -1 &&
                    counter.text.toString() == expectedCounter
            }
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

    @Test fun pendingRomajiBoundariesInMultilineEditor() {
        launchWithoutLearning().use { scenario ->
            val editor = scenario.editorStartingWith("複数行 A")
            awaitIme(editor) { scenario.onActivity { editor.requestFocus() } }
            key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
            awaitComposition(editor, "1", -1, -1) { type("k1") }
            awaitComposition(editor, "1\n", -1, -1) { type("k"); key(KeyEvent.KEYCODE_ENTER) }
            awaitComposition(editor, "1\n\n", -1, -1) { type("ky"); key(KeyEvent.KEYCODE_ENTER) }
            awaitComposition(editor, "1\n\nか", -1, -1) { type("ka") }
            awaitComposition(editor, "1\n\nかん\n", -1, -1) { type("n"); key(KeyEvent.KEYCODE_ENTER) }
        }
    }

    @Test fun pendingConsonantEnterSendsEditorActionOnce() {
        for (hint in listOf("送信", "検索")) {
            launchWithoutLearning().use { scenario ->
                val editor = scenario.editorStartingWith(hint)
                lateinit var counter: TextView
                scenario.onActivity { activity ->
                    counter = descendants(activity.window.decorView).filterIsInstance<TextView>()
                        .first { it.text.toString().startsWith("入力先への") }
                }
                awaitIme(editor) { scenario.onActivity { editor.requestFocus() } }
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                awaitComposition(editor, "k", 0, 1) { type("k") }
                awaitComposition(editor, "", -1, -1) { key(KeyEvent.KEYCODE_ENTER) }
                awaitText(counter, "入力先への Enter／アクション: 1 回")
            }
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
            awaitComposition(editor, "書くエーピーアイ第回", -1, -1) { key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON) }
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
            awaitComposition(editor, "二本", -1, -1) { key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON) }
            assertEquals("入力先への Enter／アクション: 0 回", text(counter))
        }
    }

    @Test fun cancelRegistrationRestoresLastMenuAndItsLabel() {
        withSendEditor { editor, counter ->
            val candidatePattern = Regex("候補(?:10|[1-9])")
            val reading = "てすと"
            type("Tesuto   ")
            var lastCandidate = device.awaitUiStep(UI_TIMEOUT_MS, "候補メニューを開く",
                "先頭の a ラベルに辞書の試験候補を表示", observe = ::menuHead) { head ->
                head != null && candidatePattern.matches(head)
            } ?: error("候補メニューの先頭がありません")
            awaitText(editor, lastCandidate)
            var registrationShown = false
            for (step in 1..12) {
                // ページ送りと登録開始は、IME が入力欄に反映した本文で判別します。
                var current = lastCandidate
                val started = SystemClock.elapsedRealtime()
                val advanced = awaitEditorState(editor, UI_TIMEOUT_MS, action = { key(KeyEvent.KEYCODE_SPACE) }) {
                    current = editor.text.toString()
                    current == reading || (candidatePattern.matches(current) && current != lastCandidate)
                }
                if (!advanced) {
                    fail(stepTimeout("Space $step 回目", "直前の「$lastCandidate」と異なる候補か読み「$reading」",
                        "本文「$current」", started, UI_TIMEOUT_MS) + "\n" +
                        "入力欄 ${editorFailureState(editor)}\nSKK のアクセシビリティ窓 ${registrationWindowState()}")
                }
                if (current == reading) {
                    // 登録窓の描画は入力欄への読みの反映と独立しているので、表示も確かめます。
                    awaitRegistration(editor, reading)
                    registrationShown = true
                    break
                }
                lastCandidate = current
                device.awaitUiStep(UI_TIMEOUT_MS, "Space $step 回目の候補描画", "先頭候補「$current」",
                    observe = ::menuHead) { it == current }
            }
            assertTrue("候補を使い切っても登録に移りません", registrationShown)
            awaitText(editor, lastCandidate) { key(KeyEvent.KEYCODE_G, KeyEvent.META_CTRL_ON) }
            device.awaitUiStep(UI_TIMEOUT_MS, "登録取消後の候補メニュー", "先頭候補「$lastCandidate」",
                observe = ::menuHead) { it == lastCandidate }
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
            val started = SystemClock.elapsedRealtime()
            var lastRows = emptyList<String>()
            val selected = device.wait(Condition<UiDevice, String?> { ui ->
                lastRows = ui.findObjects(candidateRows).mapNotNull { it.contentDescription }
                if (lastRows.size < 4) return@Condition null
                val description = lastRows.firstOrNull { it.startsWith("f: 候補") } ?: return@Condition null
                val candidate = Regex("^f: (候補(?:10|[1-9]))、").find(description)?.groupValues?.get(1)
                    ?: return@Condition null
                candidate.takeIf { description.contains("、注釈: 注釈${candidate.removePrefix("候補")}") }
            }, UI_TIMEOUT_MS)
            if (selected == null) throw AssertionError(stepTimeout("候補一覧の4番目",
                "4件以上の候補と f ラベル付き候補の注釈を表示",
                "候補行=$lastRows、窓=${automation.windowObservation()}", started, UI_TIMEOUT_MS))
            awaitComposition(editor, selected, -1, -1) { type("f") }
            assertFalse("候補確定後にラベル文字 f を入力しました", text(editor).endsWith("f"))
            assertEquals("入力先への Enter／アクション: 0 回", text(counter))
            awaitText(counter, "入力先への Enter／アクション: 1 回") { key(KeyEvent.KEYCODE_ENTER) }
        }
    }

    /** 固定候補の操作試験は学習を抑止し、保存の受入試験と分離します。 */
    private fun launchWithoutLearning(
        initial: Pair<String, Int>? = null,
    ): ActivityScenario<InputTestActivity> = ActivityScenario.launch(
        android.content.Intent(instrumentation.targetContext, InputTestActivity::class.java)
            .putExtra(InputTestActivity.EXTRA_SUPPRESS_LEARNING, true)
            .apply {
                initial?.let { (body, cursor) ->
                    putExtra(InputTestActivity.EXTRA_INITIAL_TEXT, body)
                    putExtra(InputTestActivity.EXTRA_INITIAL_SELECTION, cursor)
                }
            },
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
            var before = ""
            var firstKey = 0
            scenario.onActivity { activity ->
                before = editor.editorObservation()
                firstKey = activity.receivedKeys.size
            }
            try {
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                block(editor, counter)
            } catch (failure: AssertionError) {
                var delivered = emptyList<KeyEvent>()
                scenario.onActivity { activity -> delivered = activity.receivedKeys.drop(firstKey) }
                throw AssertionError("${failure.message}\n初回操作前=$before\n入力先へ届いたキー=$delivered", failure)
            }
        }
    }

    @Test fun candidateEnterConfirmsAndReachesEditorExactlyOnce() {
        withSendEditor { editor, counter ->
            awaitComposition(editor, "日本", 0, 2) { type("Nihon ") }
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
            awaitComposition(editor, "日本", 0, 2) { type("Nihon ") }
            awaitComposition(editor, "日本\n", -1, -1) { key(KeyEvent.KEYCODE_ENTER) }
        }
    }

    @Test fun lastReadingBackspaceRestoresDirectInput() {
        withSendEditor { editor, _ ->
            awaitComposition(editor, "あか", 1, 2) { type("aKa") }
            awaitComposition(editor, "あ", -1, -1) { key(KeyEvent.KEYCODE_DEL) }
            awaitComposition(editor, "ああ", -1, -1) { type("a") }
            awaitComposition(editor, "ああk", 2, 3) { type("K") }
            awaitComposition(editor, "ああ", -1, -1) { key(KeyEvent.KEYCODE_DEL) }
            awaitComposition(editor, "あああ", -1, -1) { type("a") }
        }
    }

    @Test fun physicalBackspaceRepeatsInCommittedText() = assertPhysicalPresses(
        KeyEvent.KEYCODE_DEL, "abcdefg\n1234567" to 4,
        listOf("abcefg\n1234567" to 3, "abefg\n1234567" to 2, "aefg\n1234567" to 1),
    )

    @Test fun physicalLeftRepeatsInCommittedText() = assertPhysicalArrow(KeyEvent.KEYCODE_DPAD_LEFT, -1)

    @Test fun physicalRightRepeatsInCommittedText() = assertPhysicalArrow(KeyEvent.KEYCODE_DPAD_RIGHT, 1)

    @Test fun physicalUpRepeatsInCommittedText() = assertPhysicalArrow(KeyEvent.KEYCODE_DPAD_UP, -8)

    @Test fun physicalDownRepeatsInCommittedText() = assertPhysicalArrow(KeyEvent.KEYCODE_DPAD_DOWN, 8)

    @Test fun physicalLetterRepeatsThroughSkk() = assertPhysicalPresses(
        KeyEvent.KEYCODE_A, "" to 0, listOf("あ" to 1, "ああ" to 2, "あああ" to 3), forwarded = false,
    )

    private fun assertPhysicalArrow(code: Int, offset: Int) {
        // 各行の幅をそろえ、上下左右に3回移動できる中央から始めます。
        val body = List(7) { "1234567" }.joinToString("\n")
        val cursor = 27
        assertPhysicalPresses(code, body to cursor, (1..3).map { body to cursor + it * offset })
    }

    private fun assertPhysicalPresses(
        code: Int,
        initial: Pair<String, Int>,
        steps: List<Pair<String, Int>>,
        forwarded: Boolean = true,
    ) {
        val keyName = KeyEvent.keyCodeToString(code)
        for (downs in listOf(steps.take(1), steps)) {
            // 本文設定による入力接続の再作成と競合しないよう、接続前に初期状態を用意します。
            launchWithoutLearning(initial).use { scenario ->
                val editor = scenario.editorStartingWith("複数行 A")
                awaitIme(editor) { scenario.onActivity { editor.requestFocus() } }
                key(KeyEvent.KEYCODE_J, KeyEvent.META_CTRL_ON)
                var first = 0
                scenario.onActivity { first = it.receivedKeys.size }
                fun awaitState(step: String, state: Pair<String, Int>, action: () -> Unit = {}) {
                    val (body, cursor) = state
                    expectEditorState(editor, UI_TIMEOUT_MS, "$keyName $step",
                        "本文「$body」、選択 $cursor:$cursor、未確定範囲なし", action = action) {
                        editor.text.toString() == body && editor.selectionStart == cursor &&
                            editor.selectionEnd == cursor &&
                            BaseInputConnection.getComposingSpanStart(editor.text) == -1 &&
                            BaseInputConnection.getComposingSpanEnd(editor.text) == -1
                    }
                }
                awaitState("押下前", initial)
                val downTime = SystemClock.uptimeMillis()
                fun send(action: Int, repeat: Int) = instrumentation.sendKeySync(
                    KeyEvent(downTime, SystemClock.uptimeMillis(), action, code, repeat, 0,
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD),
                )
                try {
                    try {
                        // 同じ押下を維持し、各 DOWN による編集が反映されてから次を送ります。
                        downs.forEachIndexed { repeat, state ->
                            awaitState("DOWN repeatCount=$repeat", state) { send(KeyEvent.ACTION_DOWN, repeat) }
                        }
                    } finally {
                        send(KeyEvent.ACTION_UP, 0)
                    }
                    awaitState("UP", downs.last())
                    scenario.onActivity { activity ->
                        val delivered = activity.receivedKeys.drop(first)
                        val expected = if (forwarded) {
                            downs.indices.map { KeyEvent.ACTION_DOWN to it } + (KeyEvent.ACTION_UP to 0)
                        } else emptyList()
                        assertEquals("$keyName の配送 $delivered", expected, delivered.map { it.action to it.repeatCount })
                        assertTrue("$keyName の押下情報 $delivered", delivered.all {
                            it.keyCode == code && it.downTime == downTime && it.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD
                        })
                    }
                } catch (failure: AssertionError) {
                    var delivered = emptyList<KeyEvent>()
                    scenario.onActivity { delivered = it.receivedKeys.drop(first) }
                    throw AssertionError("${failure.message}\n入力先へ届いたキー=$delivered", failure)
                }
            }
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
            val secondHint = instrumentation.targetContext.getString(R.string.test_multiline_b)
            // Android 側の接続が先に有効になるため、欄を切り替えるときは IME 側の入力先も確認します。
            device.awaitUiStep(UI_TIMEOUT_MS, "物理入力先の切替", "SKK が入力欄「$secondHint」を開始",
                action = {
                    awaitEditorReady(second, UI_TIMEOUT_MS) { scenario.onActivity { second.requestFocus() } }
                },
                observe = ::activeImeEditorHint) { it == secondHint }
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
        // getEvents が全イベントに設定した同じイベント時刻を、各送信の直前に付け直します。
        instrumentation.sendStringSync(value)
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
        assertEquals("保護欄に接続する IME", SKK_IME, selectedIme())
        // 保護欄では座標監視を開始しないため、入力先の接続と状態表示の消失を確認します。
        awaitEditorReady(editor, UI_TIMEOUT_MS, action = focus)
        device.awaitUiStep(UI_TIMEOUT_MS, "保護欄への切替", "SKKの候補状態表示が消える",
            observe = ::statusViewIsVisible) { visible -> !visible }
    }

    private fun awaitIme(editor: EditText, focus: () -> Unit) {
        assertEquals("物理入力を受け取る IME", SKK_IME, selectedIme())
        // Android 側が接続を作った後、同じ接続へ SKK が座標監視を要求するまで待ちます。
        val probe = editor as InputTestActivity.ImeConnectionProbe
        expectEditorState(editor, UI_TIMEOUT_MS, "物理入力セッションの準備",
            "現在の欄で IME が入力を受け付け、SKK が座標監視を要求", action = focus) {
            isServedEditor(editor) && probe.imeConnectionReady
        }
        instrumentation.waitForIdleSync()
    }

    private fun menuHead(): String? = automation.windows.asSequence().mapNotNull { it.root }
        .filter { it.packageName?.toString() == SKK_PACKAGE }
        .flatMap { it.findAccessibilityNodeInfosByText("a: 候補").asSequence() }
        .filter { it.isVisibleToUser }
        .mapNotNull { Regex("^a: (候補(?:10|[1-9]))(?:、|$)")
            .find(it.contentDescription?.toString().orEmpty())?.groupValues?.get(1) }
        .firstOrNull()

    private fun awaitRegistration(editor: EditText, reading: String) {
        val started = SystemClock.elapsedRealtime()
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
            fail(stepTimeout("物理入力の単語登録", "可視の見出し「$title」",
                "見出しなし、アクセシビリティ通知 ${lastEvent.get() ?: "なし"}", started, UI_TIMEOUT_MS) + "\n" +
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

    private fun activeImeEditorHint(): String? =
        ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("dumpsys -t 1 input_method"),
        ).bufferedReader().use { reader ->
            // IME のメインスレッドがダンプした現在の入力先を読みます。
            reader.readText()
                .substringAfter("\n  mInputStarted=true ", "")
                .substringAfter("\n  mInputEditorInfo:\n", "")
                .lineSequence()
                .takeWhile { it.startsWith("    ") }
                .map(String::trimStart)
                .firstOrNull { it.startsWith("hintText=") }
                ?.substringAfter("hintText=")?.substringBefore(" label=")
        }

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
    ) = expectEditorState(editor, UI_TIMEOUT_MS, "物理入力後の本文と未確定範囲",
        "本文=「$expected」、範囲=$start:$end", action = action) {
        editor.text.toString() == expected && BaseInputConnection.getComposingSpanStart(editor.text) == start &&
            BaseInputConnection.getComposingSpanEnd(editor.text) == end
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
