package se.haya.skk.input

import android.content.Context
import android.text.Selection
import android.text.method.TextKeyListener
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.InputMode
import se.haya.skk.core.InputPhase
import se.haya.skk.core.editing.EditCommand
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.PredictionCandidate
import se.haya.skk.core.PredictionHistoryTarget
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class EditorSessionTest {
    private class Connection : BaseInputConnection(View(RuntimeEnvironment.getApplication()), true) {
        var commits = 0
        var selections = 0
        var lastSelectionStart = -1
        var lastSelectionEnd = -1
        var rejectComposing = false
        var rejectCommit = false
        var rejectDelete = false
        var deletions = 0
        var codePointDeletions = 0
        var afterMutation: (() -> Unit)? = null
        var composingCalls = 0
        var textQueries = 0
        var rejectNativeAfterMutation = false
        val deletionKeys = mutableListOf<Int>()
        val navigationEvents = mutableListOf<KeyEvent>()
        val editorActions = mutableListOf<Int>()
        val editorActionSnapshots = mutableListOf<Pair<String, Int>>()
        init { Selection.setSelection(editable, 0) }
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            commits++
            return (!rejectCommit && super.commitText(text, newCursorPosition)).also { afterMutation?.invoke() }
        }
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
            textQueries++
            return super.getExtractedText(request, flags)
        }
        override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence? {
            textQueries++
            return super.getTextBeforeCursor(length, flags)
        }
        override fun getTextAfterCursor(length: Int, flags: Int): CharSequence? {
            textQueries++
            return super.getTextAfterCursor(length, flags)
        }
        override fun getSelectedText(flags: Int): CharSequence? {
            textQueries++
            return super.getSelectedText(flags)
        }
        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT)) {
                navigationEvents += event
                return true
            }
            if (event.keyCode != KeyEvent.KEYCODE_DEL && event.keyCode != KeyEvent.KEYCODE_FORWARD_DEL)
                return super.sendKeyEvent(event)
            if (event.action == KeyEvent.ACTION_DOWN) {
                deletionKeys += event.keyCode
                val text = requireNotNull(editable)
                val start = Selection.getSelectionStart(text)
                val end = Selection.getSelectionEnd(text)
                if (event.keyCode == KeyEvent.KEYCODE_FORWARD_DEL && start == end &&
                    start in 0 until text.length && text[start] in '\u0000'..'\u007f') {
                    // SDK 26 の描画スタブに依存せず、この偽入力先の ASCII 前方削除を適用します。
                    text.delete(start, start + 1)
                } else {
                    TextKeyListener.getInstance().onKeyDown(View(RuntimeEnvironment.getApplication()),
                        text, event.keyCode, event)
                }
            }
            return !rejectNativeAfterMutation
        }
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            deletions++
            return (!rejectDelete && super.deleteSurroundingText(beforeLength, afterLength)).also { afterMutation?.invoke() }
        }
        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            codePointDeletions++
            return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        }
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            composingCalls++
            return !rejectComposing && super.setComposingText(text, newCursorPosition)
        }
        override fun setSelection(start: Int, end: Int): Boolean {
            selections++
            lastSelectionStart = start
            lastSelectionEnd = end
            return super.setSelection(start, end)
        }
        override fun performEditorAction(editorAction: Int): Boolean {
            editorActions += editorAction
            editorActionSnapshots += editable.toString() to BaseInputConnection.getComposingSpanStart(editable!!)
            return true
        }
    }
    @Test fun `Cmは通常Enterと同じ確定設定と入力先アクションを使う`() {
        for (confirmOnly in listOf(true, false)) {
            for (emacsEnter in listOf(true, false)) {
                val connection = Connection()
                val current = EditorSession(1, connection, false, true, 0, 0,
                    emacsEnabled = true, touchEditorAction = EditorInfo.IME_ACTION_GO,
                    confirmOnlyEnter = confirmOnly)
                current.type("A")
                assertTrue(if (emacsEnter) current.handle(BasicSkkAction.Edit(
                    se.haya.skk.core.editing.EditCommand.NEWLINE)) else current.handleHardwareEnter())
                assertEquals("あ", connection.editable.toString())
                assertEquals(if (confirmOnly) emptyList<Int>() else listOf(EditorInfo.IME_ACTION_GO),
                    connection.editorActions)
                assertEquals(InputPhase.IDLE, current.engine.state.phase)
            }
        }
    }

    @Test fun `物理Enterの確定のみ設定は読みと英数略語に適用する`() {
        for (confirmOnly in listOf(false, true)) {
            for ((typed, expected) in listOf("A" to "あ", "/API" to "API")) {
                val connection = Connection()
                val current = session(connection, editorAction = EditorInfo.IME_ACTION_SEND,
                    confirmOnlyEnter = confirmOnly)
                current.type(typed)
                assertTrue(current.handleHardwareEnter())
                assertEquals(expected, connection.editable.toString())
                assertEquals(if (confirmOnly) emptyList<Int>() else listOf(EditorInfo.IME_ACTION_SEND),
                    connection.editorActions)
                assertEquals(-1, BaseInputConnection.getComposingSpanStart(connection.editable!!))
            }
        }
    }

    @Test fun `インラインBackspaceは候補を確定してから末尾一書記素を削除する`() {
        for (suffix in listOf("👩‍👩‍👧‍👦", "😀", "a\u0301")) {
            val connection = Connection()
            val dictionary = se.haya.skk.core.BasicSkkDictionary {
                listOf(se.haya.skk.core.DictionaryCandidate("字$suffix"))
            }
            val current = EditorSession(1, connection, false, true, 0, 0, dictionary = dictionary)
            current.type("A")
            current.handle(BasicSkkAction.ConvertNext)
            assertNotNull(current.view.candidate)
            connection.afterMutation = {
                val cursor = Selection.getSelectionStart(connection.editable)
                current.onSelection(cursor, cursor, -1, -1)
            }
            current.handle(BasicSkkAction.Backspace)
            assertEquals("字", connection.editable.toString())
            assertEquals(InputPhase.IDLE, current.engine.state.phase)
            assertEquals(1, connection.commits)
            assertEquals(1, connection.deletions)
        }
    }

    @Test fun `インラインBackspaceは確定失敗時に削除せず削除失敗を再送しない`() {
        for (rejectCommit in listOf(true, false)) {
            val connection = Connection()
            val dictionary = se.haya.skk.core.BasicSkkDictionary {
                listOf(se.haya.skk.core.DictionaryCandidate("候補"))
            }
            val current = EditorSession(1, connection, false, true, 0, 0, dictionary = dictionary)
            current.type("A")
            current.handle(BasicSkkAction.ConvertNext)
            connection.rejectCommit = rejectCommit
            connection.rejectDelete = !rejectCommit
            assertTrue(current.handle(BasicSkkAction.Backspace))
            assertTrue(current.failed)
            assertEquals(if (rejectCommit) 0 else 1, connection.deletions)
            assertEquals("候補", connection.editable.toString())
        }
    }

    private class HandoffConnection : BaseInputConnection(View(RuntimeEnvironment.getApplication()), true) {
        var windowStart = 0
        var partialStart = -1
        var acceptRegion = true
        var region: Pair<Int, Int>? = null
        var extractionAvailable = true
        var extractionCalls = 0
        init { Selection.setSelection(editable, 0) }
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
            extractionCalls++
            if (!extractionAvailable) return null
            val start = windowStart.coerceIn(0, editable!!.length)
            return ExtractedText().apply {
                text = editable!!.subSequence(start, editable!!.length)
                startOffset = start
                partialStartOffset = partialStart
                partialEndOffset = if (partialStart < 0) -1 else editable!!.length
                selectionStart = Selection.getSelectionStart(editable) - start
                selectionEnd = Selection.getSelectionEnd(editable) - start
            }
        }
        override fun setComposingRegion(start: Int, end: Int): Boolean {
            region = start to end
            return acceptRegion && super.setComposingRegion(start, end)
        }
    }
    private class QueueExecutor : java.util.concurrent.Executor {
        private val tasks = ArrayDeque<Runnable>()
        val size: Int get() = tasks.size
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }
    private fun session(connection: Connection, generation: Long = 1,
        editorAction: Int = EditorInfo.IME_ACTION_NONE, confirmOnlyEnter: Boolean = false) =
        EditorSession(generation, connection, false, true, 0, 0,
            touchEditorAction = editorAction, confirmOnlyEnter = confirmOnlyEnter)
    private fun EditorSession.type(text: String) {
        text.forEach { assertTrue(handle(BasicSkkAction.Text(it.toString()))) }
    }

    @Test fun `画面の矢印は全選択中も本文を取得せず修飾なしの標準キーを一度ずつ送る`() {
        val text = "abc\ndef"
        val directions = listOf(
            EditCommand.LEFT to KeyEvent.KEYCODE_DPAD_LEFT,
            EditCommand.DOWN to KeyEvent.KEYCODE_DPAD_DOWN,
            EditCommand.UP to KeyEvent.KEYCODE_DPAD_UP,
            EditCommand.RIGHT to KeyEvent.KEYCODE_DPAD_RIGHT,
        )
        for (protected in listOf(false, true)) {
            for ((start, end) in listOf(3 to 3, 0 to text.length, text.length to 0)) {
                val connection = Connection()
                connection.editable!!.append(text)
                Selection.setSelection(connection.editable, start, end)
                val current = EditorSession(1, connection, protected, false, start, end)
                directions.forEach { (command, _) -> assertTrue(current.handleTouchMoveCursor(command)) }

                assertEquals(directions.flatMap { (_, keyCode) ->
                    listOf(keyCode to KeyEvent.ACTION_DOWN, keyCode to KeyEvent.ACTION_UP)
                }, connection.navigationEvents.map { it.keyCode to it.action })
                assertTrue(connection.navigationEvents.all { it.hasNoModifiers() })
                assertEquals(0, connection.textQueries)
                assertEquals(0, connection.selections)
                assertEquals(text, connection.editable.toString())
                assertNull(current.notice)
                assertFalse(current.hasComposition)
                current.close()
                assertFalse(current.handleTouchMoveCursor(EditCommand.UP))
                assertEquals(8, connection.navigationEvents.size)
            }
        }
    }

    @Test fun `未確定の読みでは画面の左右矢印が読みのカーソルを移動する`() {
        val connection = Connection()
        val current = session(connection)
        current.type("Nihon")

        assertTrue(current.handleTouchMoveCursor(EditCommand.LEFT))
        assertEquals(2, connection.lastSelectionStart)
        assertTrue(current.handleTouchMoveCursor(EditCommand.RIGHT))
        assertEquals(3, Selection.getSelectionStart(connection.editable))
        assertTrue(connection.navigationEvents.isEmpty())
        assertEquals("にほん", current.displayedComposition)
    }

    @Test fun `読みのプレビューは接続が受け入れた未確定文字とカーソルだけを公開する`() {
        val connection = Connection()
        val current = session(connection)
        current.setTouchCandidatePresentation(true)
        current.type("Nihongo")
        val queries = connection.textQueries
        assertEquals(EditorSession.TouchComposition("にほんご", 4), current.touchComposition)
        assertEquals(queries, connection.textQueries)

        assertTrue(current.handleTouchMoveCursor(EditCommand.LEFT))
        assertEquals(EditorSession.TouchComposition("にほんご", 3), current.touchComposition)
        current.clearTouchComposition()
        assertNull(current.touchComposition)

        current.handle(BasicSkkAction.Text("a"))
        assertNotNull(current.touchComposition)
        connection.rejectComposing = true
        current.handle(BasicSkkAction.Text("k"))
        assertTrue(current.failed)
        assertNull(current.touchComposition)
    }

    @Test fun `保護欄と絶対位置不明時の未適用カーソルをプレビューへ渡さない`() {
        val protectedConnection = Connection()
        val protected = EditorSession(1, protectedConnection, true, false, 0, 0)
        protected.setTouchCandidatePresentation(true)
        protected.handleTouchText("秘密")
        assertNull(protected.touchComposition)
        assertEquals(0, protectedConnection.textQueries)

        val absoluteUnknown = EditorSession(2, Connection(), false, false, -1, -1)
        absoluteUnknown.setTouchCandidatePresentation(true)
        absoluteUnknown.type("Nihongo")
        assertEquals(EditorSession.TouchComposition("にほんご", 4), absoluteUnknown.touchComposition)
        assertTrue(absoluteUnknown.handleTouchMoveCursor(EditCommand.LEFT))
        assertEquals(EditorSession.TouchComposition("にほんご", null), absoluteUnknown.touchComposition)
        absoluteUnknown.close()
        assertNull(absoluteUnknown.touchComposition)
    }

    @Test fun `画面の上下移動は保留ローマ字と読みと候補を入力先に漏らさない`() {
        for (text in listOf("k", "Ka", "Ka ")) {
            for (command in listOf(EditCommand.UP, EditCommand.DOWN)) {
                val connection = Connection()
                val current = session(connection)
                current.type(text)
                val before = connection.editable.toString()
                val selections = connection.selections
                val queries = connection.textQueries
                val view = current.view
                assertTrue(current.handleTouchMoveCursor(command))
                assertEquals(before, connection.editable.toString())
                assertEquals(selections, connection.selections)
                assertEquals(queries, connection.textQueries)
                assertTrue(connection.navigationEvents.isEmpty())
                assertEquals(view, current.view)
            }
        }
    }

    @Test fun conversionEnterCommitsOnceAndNextEnterPasses() {
        val connection = Connection()
        val session = session(connection)
        session.type("Nihon ")
        assertEquals("日本", connection.editable.toString())
        assertEquals(0, connection.commits)
        assertTrue(session.handle(BasicSkkAction.Enter))
        assertEquals("日本", connection.editable.toString())
        assertEquals(1, connection.commits)
        assertFalse(session.handle(BasicSkkAction.Enter))
        assertEquals(1, connection.commits)
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(connection.editable!!))
    }

    @Test fun `物理Enterは通常候補を確定して入力欄の改行またはアクションも実行する`() {
        val multiline = Connection()
        val newlineSession = session(multiline)
        newlineSession.type("Nihon ")
        assertTrue(newlineSession.handleHardwareEnter())
        assertEquals("日本\n", multiline.editable.toString())

        val action = Connection()
        val actionSession = session(action, editorAction = EditorInfo.IME_ACTION_SEND)
        actionSession.type("Nihon ")
        assertTrue(actionSession.handleHardwareEnter())
        assertEquals("日本", action.editable.toString())
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), action.editorActions)
    }

    @Test fun `画面右下キーは通常候補を確定して入力欄のアクションを続けない`() {
        val connection = Connection()
        val current = session(connection, editorAction = EditorInfo.IME_ACTION_SEND)
        current.setTouchCandidatePresentation(true)
        current.type("Nihon ")
        assertEquals("にほん", connection.editable.toString())
        assertTrue(current.handleTouchPrimary())
        assertEquals("日本", connection.editable.toString())
        assertTrue(connection.editorActions.isEmpty())
        assertTrue(current.handleTouchPrimary())
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), connection.editorActions)
    }

    @Test fun `画面右下キーは待機中のnを確定し同じ押下で入力欄アクションを実行する`() {
        val connection = Connection()
        val current = session(connection, editorAction = EditorInfo.IME_ACTION_SEND)
        current.setTouchCandidatePresentation(true)
        current.type("n")

        assertTrue(current.handleTouchPrimary())
        assertEquals("ん", connection.editable.toString())
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), connection.editorActions)
    }

    @Test fun `待機ローマ字と入力欄アクションを一度だけ処理し合成範囲を解除する`() {
        for (touch in listOf(false, true)) for (confirmOnly in listOf(false, true)) {
            for ((typed, committed) in listOf("k" to "", "ky" to "", "n" to "ん")) {
                for (action in listOf(EditorInfo.IME_ACTION_NONE, EditorInfo.IME_ACTION_SEND, EditorInfo.IME_ACTION_SEARCH)) {
                    val connection = Connection()
                    val current = session(connection, editorAction = action, confirmOnlyEnter = confirmOnly)
                    current.type(typed)
                    assertTrue(current.hasComposition)
                    assertEquals(typed, connection.editable.toString())
                    assertEquals(0, BaseInputConnection.getComposingSpanStart(connection.editable!!))
                    assertTrue(if (touch) current.handleTouchPrimary() else current.handleHardwareEnter())
                    assertEquals(committed + if (action == EditorInfo.IME_ACTION_NONE) "\n" else "",
                        connection.editable.toString())
                    assertEquals(if (action != EditorInfo.IME_ACTION_NONE) listOf(action) else emptyList<Int>(),
                        connection.editorActions)
                    assertEquals(if (action != EditorInfo.IME_ACTION_NONE) listOf(committed to -1) else emptyList<Pair<String, Int>>(),
                        connection.editorActionSnapshots)
                    assertEquals(-1, BaseInputConnection.getComposingSpanStart(connection.editable!!))
                    assertFalse(current.hasComposition)
                }
            }
        }
    }

    @Test fun `独自ローマ字規則の終端処理の後も入力欄アクションを一度だけ実行する`() {
        val rules = se.haya.skk.core.romaji.RomanRuleSet.compile(listOf(
            se.haya.skk.core.romaji.RomajiRule("n", "", terminalOutput = ""),
            se.haya.skk.core.romaji.RomajiRule("j", "", "a"),
            se.haya.skk.core.romaji.RomajiRule("ja", "じ"),
            se.haya.skk.core.romaji.RomajiRule("a", "あ"),
        ))
        for ((typed, expected) in listOf("n" to "", "j" to "あ")) {
            val connection = Connection()
            val current = EditorSession(1, connection, false, true, 0, 0,
                romanRuleSet = rules, touchEditorAction = EditorInfo.IME_ACTION_SEND)
            current.type(typed)
            assertFalse(current.touchPrimaryConfirmsComposition)
            assertTrue(current.handleTouchPrimary())
            assertEquals(expected, connection.editable.toString())
            assertEquals(listOf(EditorInfo.IME_ACTION_SEND), connection.editorActions)
            assertEquals(listOf(expected to -1), connection.editorActionSnapshots)
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(connection.editable!!))
        }
    }

    @Test fun `予測結果が未判定の読みも画面右下キーで文字を変えず確定する`() {
        val connection = Connection()
        val unsupported = se.haya.skk.core.BasicSkkDictionary {
            emptyList<se.haya.skk.core.DictionaryCandidate>()
        }
        val current = EditorSession(1, connection, false, true, 0, 0, unsupported,
            touchEditorAction = EditorInfo.IME_ACTION_SEND)
        current.setTouchCandidatePresentation(true)
        current.type("Ka")

        assertNotNull(current.view.prediction?.failure)
        assertTrue(current.handleTouchPrimary())
        assertEquals("か", connection.editable.toString())
        assertEquals(InputPhase.IDLE, current.engine.state.phase)
        assertTrue(connection.editorActions.isEmpty())
    }

    @Test fun `画面Backspaceは通常候補を読みへ戻して次の押下で一文字削除する`() {
        val connection = Connection()
        val current = session(connection)
        current.setTouchCandidatePresentation(true)
        current.type("Nihon ")

        assertTrue(current.handleTouchBackspace())
        assertEquals("にほn", connection.editable.toString())
        assertEquals(InputPhase.READING, current.engine.state.phase)
        assertTrue(current.handleTouchBackspace())
        assertEquals("にほ", connection.editable.toString())
    }

    @Test fun `画面候補中の文字はページ先頭を確定してから候補ラベルにせず一度処理する`() {
        val connection = Connection()
        val dictionary = se.haya.skk.core.BasicSkkDictionary {
            (1..5).map { index -> se.haya.skk.core.DictionaryCandidate("候補$index") }
        }
        val current = EditorSession(1, connection, false, true, 0, 0, dictionary,
            candidatePageCapacityProvider = { _, _ -> 2 })
        current.setTouchCandidatePresentation(true)
        current.type("Ka ")
        assertTrue(current.handleTouchText(" "))
        assertEquals(2, current.view.candidate?.pageStart)

        assertTrue(current.handleTouchText("a"))
        assertEquals("候補3あ", connection.editable.toString())
        assertNull(current.view.candidate)
    }

    @Test fun `旧ページ幅だけを指定したセッションは選択開始時の幅を全ページで固定する`() {
        val connection = Connection()
        val dictionary = se.haya.skk.core.BasicSkkDictionary {
            (1..9).map { index -> se.haya.skk.core.DictionaryCandidate("候補$index") }
        }
        var width = 2
        val current = EditorSession(
            1, connection, false, true, 0, 0, dictionary,
            candidateDisplayConfig = se.haya.skk.core.CandidateDisplayConfig(
                labels = "1234567", fixedPageSize = 2, inlineCandidateCount = 3,
            ),
            candidatePageSizeProvider = { width },
        )
        current.type("Ka ")
        repeat(3) { current.handle(BasicSkkAction.Text(" ")) }
        assertEquals(listOf("候補4", "候補5"), current.view.candidate?.menu?.map { it.candidate.text })

        width = 7
        current.handle(BasicSkkAction.Text(" "))
        assertEquals(listOf("候補6", "候補7"), current.view.candidate?.menu?.map { it.candidate.text })

        current.handle(BasicSkkAction.Enter)
        current.type("Ka ")
        repeat(3) { current.handle(BasicSkkAction.Text(" ")) }
        assertEquals(6, current.view.candidate?.menu?.size)
    }

    @Test fun `画面候補中の小文字xは前ページで先頭ページでは読みへ戻る`() {
        val connection = Connection()
        val dictionary = se.haya.skk.core.BasicSkkDictionary {
            (1..5).map { index -> se.haya.skk.core.DictionaryCandidate("候補$index") }
        }
        val current = EditorSession(1, connection, false, true, 0, 0, dictionary,
            candidatePageCapacityProvider = { _, _ -> 2 })
        current.setTouchCandidatePresentation(true)
        current.type("Ka ")
        current.handleTouchText(" ")
        assertEquals(2, current.view.candidate?.pageStart)
        current.handleTouchText("x")
        assertEquals(0, current.view.candidate?.pageStart)
        current.handleTouchText("x")
        assertEquals(InputPhase.READING, current.engine.state.phase)
        assertEquals("か", connection.editable.toString())
    }

    @Test fun `可変ページ最終面のSpaceは現在の登録階層で直ちに単語登録へ進む`() {
        val connection = Connection()
        val dictionary = se.haya.skk.core.BasicSkkDictionary {
            (1..3).map { index -> se.haya.skk.core.DictionaryCandidate("候補$index") }
        }
        val current = EditorSession(
            1, connection, false, true, 0, 0, dictionary,
            registrationSaver = { _, _ -> },
            candidatePageCapacityProvider = { _, start -> if (start == 0) 1 else 2 },
        )
        current.setTouchCandidatePresentation(true)
        current.type("Ka ")
        current.handleTouchText(" ")
        assertEquals(1, current.view.candidate?.pageStart)
        assertEquals(false, current.view.candidate?.canNextPage)

        // 三角は最終面で無操作のまま、Spaceだけが登録を開始します。
        current.handleTouch(BasicSkkAction.NextCandidatePage)
        assertEquals(1, current.view.candidate?.pageStart)
        assertEquals(0, current.engine.state.registrationDepth)
        current.handleTouchText(" ")
        assertEquals(1, current.engine.state.registrationDepth)
        assertEquals("か", connection.editable.toString())

        current.type("Ko ")
        current.handleTouchText(" ")
        assertEquals(1, current.view.registration?.innerCandidate?.pageStart)
        current.handleTouch(BasicSkkAction.NextCandidatePage)
        assertEquals(1, current.view.registration?.innerCandidate?.pageStart)
        assertEquals(1, current.engine.state.registrationDepth)
        current.handleTouchText(" ")
        assertEquals(2, current.engine.state.registrationDepth)

        // 子登録の取消は、開始前の最終ページをそのまま復元します。
        current.cancelTouchRegistration()
        assertEquals(1, current.engine.state.registrationDepth)
        assertEquals(1, current.view.registration?.innerCandidate?.pageStart)
    }

    @Test fun `物理表示と画面表示の切替は候補ページと読みを同じセッションに保持する`() {
        val connection = Connection()
        val dictionary = se.haya.skk.core.BasicSkkDictionary {
            (1..5).map { index -> se.haya.skk.core.DictionaryCandidate("候補$index") }
        }
        val current = EditorSession(1, connection, false, true, 0, 0, dictionary,
            candidatePageCapacityProvider = { _, _ -> 2 })
        current.setTouchCandidatePresentation(true)
        current.type("Ka ")
        current.handleTouchText(" ")
        assertEquals(2, current.view.candidate?.pageStart)
        assertEquals("か", current.displayedComposition)

        current.setTouchCandidatePresentation(false)
        assertEquals("候補3", current.displayedComposition)
        current.setTouchCandidatePresentation(true)
        assertEquals(2, current.view.candidate?.pageStart)
        assertEquals("か", current.displayedComposition)
    }

    @Test fun `物理表示と画面表示の切替は再帰登録の階層と内側の読みを保持する`() {
        val connection = Connection()
        val current = EditorSession(
            1, connection, false, true, 0, 0,
            se.haya.skk.core.BasicSkkDictionary { emptyList() },
            registrationSaver = { _, _ -> },
        )
        current.type("Michi Ko Ka")
        assertEquals(2, current.view.registration?.depth)
        assertEquals("か", current.view.registration?.innerComposing)

        current.setTouchCandidatePresentation(true)
        current.setTouchCandidatePresentation(false)
        current.setTouchCandidatePresentation(true)

        assertEquals(2, current.view.registration?.depth)
        assertEquals("か", current.view.registration?.innerComposing)
        assertEquals("みち", connection.editable.toString())
    }

    @Test fun `構成変更後の新接続は所有範囲の本文と選択が完全一致する場合だけ再接続する`() {
        val old = HandoffConnection().apply {
            editable!!.append("prefix")
            Selection.setSelection(editable, editable!!.length)
            windowStart = 3
        }
        val current = EditorSession(1, old, false, true, 6, 6)
        current.setTouchCandidatePresentation(true)
        current.type("Ka")
        old.extractionAvailable = false
        val checkpoint = current.configurationCheckpoint()!!
        assertTrue(current.matchesConfigurationSpanLoss(checkpoint, 7, 7, -1, -1))

        val replacement = HandoffConnection().apply {
            editable!!.append(old.editable!!)
            Selection.setSelection(editable, 7)
            windowStart = 3
        }
        assertTrue(current.rebindAfterConfiguration(checkpoint, replacement))
        assertNull(current.touchComposition)
        current.restoreTouchCompositionAfterConfiguration()
        assertEquals(EditorSession.TouchComposition("か", 1), current.touchComposition)
        assertEquals(6 to 7, replacement.region)
        assertEquals("prefixか", replacement.editable.toString())
        assertEquals(InputPhase.READING, current.engine.state.phase)
        assertEquals("か", current.displayedComposition)
        assertNotNull(current.configurationCheckpoint())
        assertFalse(current.matchesConfigurationSpanLoss(checkpoint, 7, 7, -1, -1))
    }

    @Test fun `構成変更用の検証済み状態は古い接続が無効になっても使え新しい取得失敗で破棄する`() {
        val connection = HandoffConnection()
        val current = EditorSession(1, connection, false, true, 0, 0)
        current.type("Ka")
        current.onSelection(1, 1, 0, 1)
        connection.extractionAvailable = false
        assertNotNull(current.configurationCheckpoint())

        current.type("n")
        assertNull(current.configurationCheckpoint())
    }

    @Test fun `保護入力では構成変更用の本文を取得しない`() {
        val connection = HandoffConnection()
        val current = EditorSession(1, connection, true, false, 0, 0)

        assertFalse(current.handle(BasicSkkAction.StartReading))
        assertTrue(current.handleTouch(BasicSkkAction.Text("か", interpretCommands = false)))
        assertNull(current.configurationCheckpoint())
        assertEquals(0, connection.extractionCalls)
    }

    @Test fun `構成変更の本文差分と部分取得と範囲設定拒否は再接続しない`() {
        fun fixture(): Triple<EditorSession, HandoffConnection, EditorSession.ConfigurationCheckpoint> {
            val old = HandoffConnection().apply {
                editable!!.append("prefix")
                Selection.setSelection(editable, editable!!.length)
            }
            val current = EditorSession(1, old, false, true, 6, 6)
            current.type("Ka")
            return Triple(current, old, current.configurationCheckpoint()!!)
        }

        fixture().let { (current, old, checkpoint) ->
            val changed = HandoffConnection().apply {
                editable!!.append(old.editable!!.toString().replace('か', 'き'))
                Selection.setSelection(editable, 7)
            }
            assertFalse(current.rebindAfterConfiguration(checkpoint, changed))
            assertNull(changed.region)
        }
        fixture().let { (current, old, checkpoint) ->
            val changedOutsideOwnedRange = HandoffConnection().apply {
                editable!!.append(old.editable!!.toString().replaceFirst('p', 'P'))
                Selection.setSelection(editable, 7)
            }
            assertFalse(current.rebindAfterConfiguration(checkpoint, changedOutsideOwnedRange))
            assertNull(changedOutsideOwnedRange.region)
        }
        fixture().let { (current, old, checkpoint) ->
            val partial = HandoffConnection().apply {
                editable!!.append(old.editable!!)
                Selection.setSelection(editable, 7)
                partialStart = 0
            }
            assertFalse(current.rebindAfterConfiguration(checkpoint, partial))
            assertNull(partial.region)
        }
        fixture().let { (current, old, checkpoint) ->
            val rejected = HandoffConnection().apply {
                editable!!.append(old.editable!!)
                Selection.setSelection(editable, 7)
                acceptRegion = false
            }
            assertFalse(current.rebindAfterConfiguration(checkpoint, rejected))
            assertEquals(6 to 7, rejected.region)
        }
    }

    @Test fun `画面モード選択はページ先頭の確定成功後だけ切り替える`() {
        fun selecting(connection: Connection): EditorSession {
            val dictionary = se.haya.skk.core.BasicSkkDictionary {
                (1..4).map { index -> se.haya.skk.core.DictionaryCandidate("候補$index") }
            }
            return EditorSession(1, connection, false, true, 0, 0, dictionary,
                candidatePageCapacityProvider = { _, _ -> 2 }).also {
                it.setTouchCandidatePresentation(true)
                it.type("Ka ")
                it.handleTouchText(" ")
            }
        }

        val accepted = Connection()
        val acceptedSession = selecting(accepted)
        assertTrue(acceptedSession.handleTouchSetInputMode(InputMode.DIRECT))
        assertEquals("候補3", accepted.editable.toString())
        assertEquals(InputMode.DIRECT, acceptedSession.engine.state.mode)

        val rejected = Connection().apply { rejectCommit = true }
        val rejectedSession = selecting(rejected)
        assertFalse(rejectedSession.handleTouchSetInputMode(InputMode.DIRECT))
        assertEquals(InputMode.HIRAGANA, rejectedSession.engine.state.mode)
        assertTrue(rejectedSession.failed)
    }

    @Test fun `候補確定を入力先が拒否した場合は後続の画面文字を処理しない`() {
        val connection = Connection().apply { rejectCommit = true }
        val dictionary = se.haya.skk.core.BasicSkkDictionary {
            listOf(se.haya.skk.core.DictionaryCandidate("候補"))
        }
        val current = EditorSession(1, connection, false, true, 0, 0, dictionary)
        current.setTouchCandidatePresentation(true)
        current.type("Ka ")

        assertFalse(current.handleTouchText("a"))
        assertTrue(current.failed)
        assertFalse(connection.editable.toString().contains("あ"))
    }

    @Test fun `画面予測の右下キーは読みを変えず確定して入力欄アクションを続けない`() {
        val connection = Connection()
        val target = se.haya.skk.core.PredictionHistoryTarget("か", "蚊", null, "蚊")
        val dictionary = object : se.haya.skk.core.BasicSkkDictionary {
            override fun lookup(query: se.haya.skk.core.DictionaryQuery) =
                emptyList<se.haya.skk.core.DictionaryCandidate>()
            override fun predict(query: se.haya.skk.core.PredictionQuery) =
                se.haya.skk.core.PredictionSearchResult.Ready(listOf(
                    se.haya.skk.core.PredictionCandidate(
                        se.haya.skk.core.DictionaryCandidate("蚊"), "蚊", target,
                    ),
                ), false)
        }
        val current = EditorSession(1, connection, false, true, 0, 0, dictionary,
            touchEditorAction = EditorInfo.IME_ACTION_SEND,
            dictionaryExecutor = java.util.concurrent.Executor { it.run() })
        current.setTouchCandidatePresentation(true)
        current.type("Ka")
        assertEquals("か", connection.editable.toString())
        assertEquals("蚊", current.view.prediction?.items?.single()?.committedText)

        assertTrue(current.handleTouchPrimary())
        assertEquals("か", connection.editable.toString())
        assertEquals(InputPhase.IDLE, current.engine.state.phase)
        assertTrue(connection.editorActions.isEmpty())
    }

    private fun touchPrimaryDictionary() = object : BasicSkkDictionary {
        override fun lookup(query: DictionaryQuery) = listOf(DictionaryCandidate("明示候補"))
        override fun predict(query: PredictionQuery) = PredictionSearchResult.Ready(listOf(
            PredictionCandidate(DictionaryCandidate("書"), "書く",
                PredictionHistoryTarget("かk", "書", "く", "書く")),
        ), false)
    }

    @Test fun `画面確定は予測があっても混在文字を保持し終端規則を適用する`() {
        val inputs = listOf(
            listOf(BasicSkkAction.StartTouchReading(), BasicSkkAction.TouchText("か")),
            listOf(BasicSkkAction.StartTouchReading(), BasicSkkAction.TouchText("APIの設定１２ｶﾅ")),
            listOf(BasicSkkAction.StartTouchReading(InputMode.KATAKANA), BasicSkkAction.TouchText("かなAPI１２")),
            listOf(BasicSkkAction.StartReading, BasicSkkAction.Text("ten", interpretCommands = false)),
            listOf(BasicSkkAction.StartAbbrev, BasicSkkAction.Text("APIがn", interpretCommands = false)),
        )
        for (actions in inputs) {
            val connection = Connection()
            val direct = java.util.concurrent.Executor { it.run() }
            val current = EditorSession(1, connection, false, true, 0, 0, touchPrimaryDictionary(),
                callbackExecutor = direct, dictionaryExecutor = direct,
                touchEditorAction = EditorInfo.IME_ACTION_SEND)
            current.setTouchCandidatePresentation(true)
            actions.forEach { assertTrue(current.handleTouch(it)) }
            val displayed = current.view.composing
            assertEquals(if (BasicSkkAction.StartTouchReading(InputMode.KATAKANA) in actions) "書ク" else "書く",
                current.view.prediction?.items?.first()?.committedText)
            assertTrue(current.handleTouchPrimary())
            val expected = if (BasicSkkAction.Text("ten", interpretCommands = false) in actions) "てん" else displayed
            assertEquals(expected, connection.editable.toString())
            assertEquals(InputPhase.IDLE, current.engine.state.phase)
            assertTrue(connection.editorActions.isEmpty())
        }
    }

    @Test fun `登録内の画面確定も予測を採用せず読みを本文へ入れて保存しない`() {
        val connection = Connection()
        val direct = java.util.concurrent.Executor { it.run() }
        var saves = 0
        val current = EditorSession(1, connection, false, true, 0, 0, touchPrimaryDictionary(),
            registrationSaver = { _, _ -> saves++ }, callbackExecutor = direct, dictionaryExecutor = direct,
            touchEditorAction = EditorInfo.IME_ACTION_SEND)
        current.setTouchCandidatePresentation(true)
        current.handleTouch(BasicSkkAction.TouchText("おや", boundary = true))
        current.handleTouch(BasicSkkAction.RegisterCandidate)
        current.handleTouch(BasicSkkAction.TouchText("親本文"))
        current.handleTouch(BasicSkkAction.StartTouchReading())
        current.handleTouch(BasicSkkAction.TouchText("かAPI１２"))
        assertEquals("書く", current.view.prediction?.items?.first()?.committedText)
        assertTrue(current.handleTouchPrimary())
        assertEquals("親本文かAPI１２", current.view.registration?.body)
        assertEquals(1, current.engine.state.registrationDepth)
        assertEquals(InputPhase.IDLE, current.engine.state.phase)
        assertEquals(0, saves)
        assertEquals("おや", connection.editable.toString())
        assertTrue(connection.editorActions.isEmpty())
    }

    @Test fun `予測候補を直接選ぶ操作はその候補を確定する`() {
        val connection = Connection()
        val direct = java.util.concurrent.Executor { it.run() }
        val current = EditorSession(1, connection, false, true, 0, 0, touchPrimaryDictionary(),
            callbackExecutor = direct, dictionaryExecutor = direct)
        current.setTouchCandidatePresentation(true)
        current.handleTouch(BasicSkkAction.TouchText("か", boundary = true))
        val prediction = current.view.prediction!!
        assertTrue(current.handleTouch(BasicSkkAction.CommitPrediction(0, prediction.items.first(), prediction)))
        assertEquals("書く", connection.editable.toString())
        assertEquals(InputPhase.IDLE, current.engine.state.phase)
    }

    @Test fun `送りありの読みの画面確定は語幹と送りだけを変えず確定する`() {
        val connection = Connection()
        val direct = java.util.concurrent.Executor { it.run() }
        val current = EditorSession(1, connection, false, true, 0, 0, touchPrimaryDictionary(),
            callbackExecutor = direct, dictionaryExecutor = direct,
            candidateDisplayConfig = se.haya.skk.core.CandidateDisplayConfig(showCompositionMarkers = true),
            touchEditorAction = EditorInfo.IME_ACTION_SEND)
        current.setTouchCandidatePresentation(true)
        current.handleTouch(BasicSkkAction.TouchText("か", boundary = true))
        current.handleTouch(BasicSkkAction.TouchText("く", boundary = true))
        current.handleTouchBackspace()
        assertEquals(InputPhase.READING, current.engine.state.phase)
        assertEquals("か", current.engine.state.reading)
        assertEquals("く", current.engine.state.okuri)
        assertTrue(current.handleTouchPrimary())
        assertEquals("かく", connection.editable.toString())
        assertEquals(InputPhase.IDLE, current.engine.state.phase)
        assertTrue(connection.editorActions.isEmpty())
    }

    @Test fun `予測の非同期読込中も読みを直ちに表示し完了時は本文を再入力しない`() {
        val connection = Connection()
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val target = se.haya.skk.core.PredictionHistoryTarget("か", "蚊", null, "蚊")
        val dictionary = object : se.haya.skk.core.BasicSkkDictionary {
            override fun lookup(query: se.haya.skk.core.DictionaryQuery) =
                emptyList<se.haya.skk.core.DictionaryCandidate>()
            override fun predict(query: se.haya.skk.core.PredictionQuery) =
                se.haya.skk.core.PredictionSearchResult.Ready(listOf(
                    se.haya.skk.core.PredictionCandidate(
                        se.haya.skk.core.DictionaryCandidate("蚊"), "蚊", target,
                    ),
                ), false)
        }
        val current = EditorSession(1, connection, false, true, 0, 0, dictionary,
            callbackExecutor = callbacks, dictionaryExecutor = background)
        current.setTouchCandidatePresentation(true)
        current.type("Ka")

        assertEquals("か", connection.editable.toString())
        assertEquals(se.haya.skk.core.PredictionSearchFailure.PENDING,
            current.view.prediction?.failure)
        assertEquals(1, background.size)
        val composingCalls = connection.composingCalls

        background.runAll()
        callbacks.runAll()
        assertEquals("か", connection.editable.toString())
        assertEquals(composingCalls, connection.composingCalls)
        assertEquals("蚊", current.view.prediction?.items?.single()?.committedText)
    }

    @Test fun `追加予測の検索中にページ操作を繰り返しても進行中の検索を中止しない`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val limits = mutableListOf<Int>()
        var repeated = false
        var cancelled = false
        lateinit var current: EditorSession
        val dictionary = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                limits += query.limit
                if (query.limit > 16 && !repeated) {
                    repeated = true
                    checkNotNull(se.haya.skk.core.PredictionCancellation.current).onCancel { cancelled = true }.use {
                        current.handle(BasicSkkAction.NextCandidatePage)
                        current.handle(BasicSkkAction.PreviousCandidatePage)
                        se.haya.skk.core.PredictionCancellation.check()
                    }
                }
                return PredictionSearchResult.Ready((0 until query.limit).map { index ->
                    val text = "候補%02d".format(index)
                    PredictionCandidate(DictionaryCandidate(text), text,
                        PredictionHistoryTarget("か", text, null, text))
                }, true)
            }
        }
        current = EditorSession(1, Connection(), false, true, 0, 0, dictionary,
            callbackExecutor = callbacks, dictionaryExecutor = background,
            candidatePageSizeProvider = { 1 })
        current.setTouchCandidatePresentation(true)
        current.type("Ka")
        background.runAll()
        callbacks.runAll()
        repeat(16) { current.handle(BasicSkkAction.NextCandidatePage) }
        assertTrue(current.view.prediction!!.loadingMore)
        background.runAll()
        callbacks.runAll()
        assertTrue(repeated)
        assertFalse(cancelled)
        assertEquals(listOf(16, 32), limits)
        assertFalse(current.view.prediction!!.loadingMore)
        assertEquals(16, current.view.prediction!!.pageStart)
        current.close()
    }

    @Test fun `画面モード選択は予測候補でなく入力中の読みを確定する`() {
        val connection = Connection()
        val target = se.haya.skk.core.PredictionHistoryTarget("か", "蚊", null, "蚊")
        val dictionary = object : se.haya.skk.core.BasicSkkDictionary {
            override fun lookup(query: se.haya.skk.core.DictionaryQuery) =
                emptyList<se.haya.skk.core.DictionaryCandidate>()
            override fun predict(query: se.haya.skk.core.PredictionQuery) =
                se.haya.skk.core.PredictionSearchResult.Ready(listOf(
                    se.haya.skk.core.PredictionCandidate(
                        se.haya.skk.core.DictionaryCandidate("蚊"), "蚊", target,
                    ),
                ), false)
        }
        val current = EditorSession(1, connection, false, true, 0, 0, dictionary,
            dictionaryExecutor = java.util.concurrent.Executor { it.run() })
        current.setTouchCandidatePresentation(true)
        current.type("Ka")

        assertTrue(current.handleTouchSetInputMode(InputMode.DIRECT))
        assertEquals("か", connection.editable.toString())
        assertEquals(InputMode.DIRECT, current.engine.state.mode)
    }

    @Test fun `確定のみ設定とCjは候補確定を入力欄へ続けない`() {
        val configured = Connection()
        val configuredSession = session(configured, confirmOnlyEnter = true)
        configuredSession.type("Nihon ")
        assertTrue(configuredSession.handleHardwareEnter())
        assertEquals("日本", configured.editable.toString())

        val ctrlJ = Connection()
        val ctrlJSession = session(ctrlJ)
        ctrlJSession.type("Nihon ")
        assertTrue(ctrlJSession.handle(BasicSkkAction.Kana))
        assertEquals("日本", ctrlJ.editable.toString())
    }

    @Test fun `物理Enterは通常読みと残余ローマ字も確定して改行する`() {
        for ((typed, expected) in listOf("Nihon" to "にほん\n", "n" to "ん\n")) {
            val connection = Connection()
            val current = session(connection)
            current.type(typed)
            assertTrue(current.handleHardwareEnter())
            assertEquals(expected, connection.editable.toString())
        }
    }

    @Test fun `改行の遅延通知で次の待機ローマ字を確定しない`() {
        for (touch in listOf(false, true)) for (first in listOf("k", "n")) {
            val connection = HandoffConnection()
            val current = EditorSession(1, connection, false, true, 0, 0)
            fun enter() = if (touch) current.handleTouchPrimary() else current.handleHardwareEnter()
            current.type("1")
            current.onSelection(1, 1, -1, -1)
            current.type(first)
            current.onSelection(2, 2, 1, 2)
            assertTrue(enter())
            val committed = if (first == "n") "1ん" else "1"
            val newlineEnd = committed.length + 1
            current.onSelection(committed.length, committed.length, -1, -1, 2, 2)
            assertEquals(committed + "\n", connection.editable.toString())
            current.type("ky")
            assertEquals(committed + "\nky", connection.editable.toString())
            assertFalse(current.onSelection(newlineEnd, newlineEnd, -1, -1, committed.length, committed.length))
            assertEquals("ky", current.engine.state.pendingRomaji)
            assertTrue(enter())
            assertEquals(committed + "\n\n", connection.editable.toString())
            assertFalse(current.hasComposition)
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(connection.editable!!))
            current.type("a")
            assertEquals(committed + "\n\nあ", connection.editable.toString())
        }
    }

    @Test fun `改行後の実際のカーソル移動は保留中の改行通知と同じ位置でも反映する`() {
        val connection = HandoffConnection()
        val current = EditorSession(1, connection, false, true, 0, 0)
        current.type("k")
        current.onSelection(1, 1, 0, 1)
        assertTrue(current.handleHardwareEnter())
        current.onSelection(0, 0, -1, -1)
        current.type("ky")
        BaseInputConnection.removeComposingSpans(connection.editable!!)
        Selection.setSelection(connection.editable, 1)
        assertTrue(current.onSelection(1, 1, -1, -1))
        assertFalse(current.hasComposition)
        current.type("a")
        assertEquals("\nあky", connection.editable.toString())
    }

    @Test fun `改行の書き込みが拒否された場合と保護欄では通常入力の選択期待値を更新しない`() {
        val rejected = Connection().apply { rejectCommit = true }
        val normal = session(rejected)
        assertFalse(normal.handleTouchPrimary())
        assertEquals(0 to 0, normal.expectedCursorSelection)
        assertEquals("", rejected.editable.toString())
        val protected = Connection()
        val current = EditorSession(1, protected, true, false, 0, 0)
        assertTrue(current.handleTouchPrimary())
        assertEquals("\n", protected.editable.toString())
        assertEquals(0 to 0, current.expectedCursorSelection)
        assertEquals(0, protected.textQueries)
    }

    @Test fun ownSelectionNotificationsDoNotCancelComposition() {
        val connection = Connection()
        val session = session(connection)
        session.type("Ni")
        session.onSelection(1, 1, 0, 1)
        assertEquals("に", session.displayedComposition)
        session.type("hon ")
        session.onSelection(2, 2, 0, 2)
        assertEquals("日本", session.displayedComposition)
    }

    private fun readingWithDelayedSelections(): Pair<EditorSession, HandoffConnection> {
        val connection = HandoffConnection()
        val current = EditorSession(1, connection, false, true, 0, 0)
        current.type("M")
        // IME より先に入力先が同じ I の既定処理を実行した状態を作ります。
        connection.editable!!.append("i")
        Selection.setSelection(connection.editable, 2)
        current.type("ito")
        assertEquals("みとi", connection.editable.toString())
        assertEquals(2, Selection.getSelectionStart(connection.editable))
        assertEquals(2, BaseInputConnection.getComposingSpanEnd(connection.editable!!))
        return current to connection
    }

    @Test fun `遅延した三つの選択通知が読みと次の子音を消さない`() {
        val (current, connection) = readingWithDelayedSelections()
        assertFalse(current.onSelection(2, 2, 0, 1, oldStart = 1, oldEnd = 1))
        assertFalse(current.onSelection(1, 1, 0, 1, oldStart = 2, oldEnd = 2))

        current.type("r")
        assertEquals("みとri", connection.editable.toString())
        assertEquals(0, BaseInputConnection.getComposingSpanStart(connection.editable!!))
        assertEquals(3, BaseInputConnection.getComposingSpanEnd(connection.editable!!))
        assertFalse(current.onSelection(2, 2, 0, 2, oldStart = 1, oldEnd = 1))

        current.type("o")
        assertEquals("みとろi", connection.editable.toString())
        assertEquals("みとろ", current.displayedComposition)
        val queriesAfterWrite = connection.extractionCalls
        assertFalse(current.onSelection(3, 3, 0, 3, oldStart = 2, oldEnd = 2))
        assertEquals(queriesAfterWrite, connection.extractionCalls)
    }

    @Test fun `選択が同じでも外部で本文が変わった場合は遅延通知として扱わない`() {
        val (current, connection) = readingWithDelayedSelections()
        connection.editable!!.replace(2, 3, "x")
        Selection.setSelection(connection.editable, 2)
        assertTrue(current.onSelection(2, 2, 0, 1, oldStart = 1, oldEnd = 1))
        assertFalse(current.hasComposition)
        current.type("ro")
        assertEquals("みとろx", connection.editable.toString())
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(connection.editable!!))
    }

    @Test fun `選択の移動と同じ位置での外部合成範囲変更を反映する`() {
        for ((position, spanStart, spanEnd) in listOf(Triple(1, 0, 2), Triple(2, 0, 1), Triple(2, -1, -1))) {
            val (current, connection) = readingWithDelayedSelections()
            Selection.setSelection(connection.editable, position)
            if (spanStart >= 0) connection.setComposingRegion(spanStart, spanEnd)
            else connection.finishComposingText()
            assertTrue(current.onSelection(position, position, spanStart, spanEnd, oldStart = 2, oldEnd = 2))
            assertFalse(current.hasComposition)
            assertEquals("みとi", connection.editable.toString())
            assertEquals(position, Selection.getSelectionStart(connection.editable))
        }
    }

    @Test fun `本文を照合できない場合は過去と同じ合成範囲でも外部通知を採用する`() {
        val (current, connection) = readingWithDelayedSelections()
        connection.extractionAvailable = false
        assertTrue(current.onSelection(2, 2, 0, 1, oldStart = 1, oldEnd = 1))
        assertFalse(current.hasComposition)
        assertEquals("みとi", connection.editable.toString())
    }

    @Test fun delayedFinishCompositionNotificationAfterStartingAnotherSyllable() {
        val connection = HandoffConnection()
        val current = EditorSession(1, connection, false, true, 0, 0)
        current.type("Ka")
        current.onSelection(1, 1, 0, 1)

        // 無効な C-b を入力先に渡すとき、読みを残して composing span を終了します。
        current.preserveText()
        assertEquals("か", connection.editable.toString())
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(connection.editable!!))

        current.type("t")
        assertEquals("かt", connection.editable.toString())
        assertEquals(1, BaseInputConnection.getComposingSpanStart(connection.editable!!))
        val moved = current.onSelection(1, 1, -1, -1)
        current.type("a")
        assertTrue(current.handle(BasicSkkAction.Kana))

        assertEquals("かた", connection.editable.toString())
        assertFalse(moved)
    }

    private fun pendingFinishWithoutCheckpoint(prefix: String): Pair<EditorSession, HandoffConnection> {
        val connection = HandoffConnection()
        connection.editable!!.append(prefix)
        Selection.setSelection(connection.editable, prefix.length)
        val current = EditorSession(1, connection, false, true, prefix.length, prefix.length)
        current.type("Ka")
        current.onSelection(prefix.length + 1, prefix.length + 1, prefix.length, prefix.length + 1)
        current.preserveText()
        connection.extractionAvailable = prefix.isNotEmpty()
        current.type("t")
        assertNull(current.configurationCheckpoint())
        connection.extractionAvailable = true
        return current to connection
    }

    @Test @Config(sdk = [26, 30, 35])
    fun `長い本文と一時的な取得失敗でも古い終了通知が次の子音を消さない`() {
        for (prefix in listOf("長".repeat(16_385), "")) {
            val (current, connection) = pendingFinishWithoutCheckpoint(prefix)
            val old = prefix.length + 1
            val queries = connection.extractionCalls
            assertFalse(current.onSelection(old, old, -1, -1))
            assertEquals(queries + 1, connection.extractionCalls)
            assertEquals(old to "t", current.expectedCursorComposition)
            current.type("a")
            assertEquals(prefix + "かた", connection.editable.toString())
        }
    }

    @Test @Config(sdk = [26, 30, 35])
    fun `本文を保持できなくても実際の移動や合成文字列の置換を反映する`() {
        for (moved in listOf(false, true)) {
            val (current, connection) = pendingFinishWithoutCheckpoint("")
            if (moved) Selection.setSelection(connection.editable, 0)
            else connection.editable!!.replace(1, 2, "外")
            val position = if (moved) 0 else 2
            assertTrue(current.onSelection(1, 1, -1, -1))
            assertFalse(current.hasComposition)
            assertEquals(position to position, current.expectedCursorSelection)
            current.type("a")
            assertEquals(if (moved) "あかt" else "か外あ", connection.editable.toString())
        }
    }

    @Test fun `本文の外部変更を検出したとき遅延した終了通知で選択を戻さない`() {
        val connection = HandoffConnection()
        val current = EditorSession(1, connection, false, true, 0, 0)
        current.type("Ka")
        current.onSelection(1, 1, 0, 1)
        current.preserveText()
        current.type("t")
        connection.editable!!.replace(0, 1, "が")
        assertEquals(2, Selection.getSelectionStart(connection.editable))

        val originalQueries = connection.extractionCalls
        assertTrue(current.onSelection(1, 1, -1, -1))
        assertEquals(originalQueries + 1, connection.extractionCalls)
        assertFalse(current.hasComposition)
        assertEquals(2 to 2, current.expectedCursorSelection)
        assertEquals(2, Selection.getSelectionStart(connection.editable))
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(connection.editable!!))

        current.type("Ro")
        assertEquals("がtろ", connection.editable.toString())
        assertEquals(2 to "ろ", current.expectedCursorComposition)
        val checkpoint = requireNotNull(current.configurationCheckpoint())
        assertEquals(3, checkpoint.selectionStart)
        assertEquals(3, checkpoint.selectionEnd)
        assertEquals(2, checkpoint.composingStart)
        assertEquals(3, checkpoint.composingEnd)
    }

    @Test fun `外部での選択移動とspan消失は直前の終了通知を待っていても反映する`() {
        for ((position, expected) in listOf(1 to "かあt", 2 to "かtあ")) {
            val connection = HandoffConnection()
            val current = EditorSession(1, connection, false, true, 0, 0)
            current.type("Ka")
            current.onSelection(1, 1, 0, 1)
            current.preserveText()
            current.type("t")

            BaseInputConnection.removeComposingSpans(connection.editable!!)
            Selection.setSelection(connection.editable, position)
            assertTrue(current.onSelection(position, position, -1, -1))
            assertFalse(current.hasComposition)
            current.type("a")

            assertEquals(expected, connection.editable.toString())
        }
    }

    @Test fun delayedOlderSelectionNotificationDoesNotRewindOptimisticCompositionPosition() {
        val connection = Connection()
        val session = session(connection)
        session.type("Nihon ")
        assertTrue(session.handle(BasicSkkAction.Enter))
        session.type("Nihon")
        assertEquals("日本にほn", connection.editable.toString())

        session.onSelection(1, 1, 0, 1)

        assertTrue(session.handle(BasicSkkAction.Left))
        assertEquals(4, connection.lastSelectionStart)
        assertEquals(4, connection.lastSelectionEnd)
    }

    @Test fun cursorMovePreservesExistingTextAndDoesNotReplaceItLater() {
        val connection = Connection()
        val session = session(connection)
        session.type("Nihon ")
        Selection.setSelection(connection.editable, 0)
        session.onSelection(0, 0, 0, 2)
        assertFalse(session.hasComposition)
        assertEquals("日本", connection.editable.toString())
        session.type("a")
        assertEquals("あ日本", connection.editable.toString())
    }

    @Test fun oldSessionCannotWriteToEitherEditorAfterSwitch() {
        val first = Connection()
        val old = session(first)
        old.type("Ni")
        old.close()
        val second = Connection()
        val current = session(second, 2)
        assertFalse(old.acceptsResult(1, "に"))
        assertFalse(current.acceptsResult(1, ""))
        assertFalse(old.handle(BasicSkkAction.Enter))
        current.type("a")
        assertEquals("に", first.editable.toString())
        assertEquals("あ", second.editable.toString())
    }

    @Test fun cancelCandidateRestoresReadingThenRemovesOnlyComposition() {
        val connection = Connection()
        val session = session(connection)
        session.type("aNihon ")
        session.handle(BasicSkkAction.Cancel)
        assertEquals("あにほn", connection.editable.toString())
        session.handle(BasicSkkAction.Cancel)
        assertEquals("あ", connection.editable.toString())
    }

    @Test fun rejectedEditDoesNotResendKeyOrContinueWithStaleState() {
        val connection = Connection().apply { rejectComposing = true }
        val session = session(connection)
        assertTrue(session.handle(BasicSkkAction.Text("N")))
        assertTrue(session.failed)
        assertFalse(session.handle(BasicSkkAction.Text("i")))
        assertEquals("", connection.editable.toString())
    }

    @Test fun `直接入力で新しいセッションを開始しても物理キーと画面キーで入力モードを変更できる`() {
        val connection = Connection()
        val session = EditorSession(1, connection, false, true, 0, 0, initialMode = InputMode.DIRECT)
        assertEquals(InputMode.DIRECT, session.engine.state.mode)
        session.type("Kana@")
        assertTrue(session.handleTouchText("q"))
        assertEquals("Kana@q", connection.editable.toString())
        assertFalse(session.hasComposition)
        assertNull(session.view.prediction)
        assertTrue(session.handle(BasicSkkAction.Kana))
        session.type("kana")
        assertEquals("Kana@qかな", connection.editable.toString())
    }

    @Test fun `手動で選択した各入力モードを再開時に復元できる`() {
        for ((mode, expected) in mapOf(InputMode.HIRAGANA to "かな", InputMode.KATAKANA to "カナ",
            InputMode.HALFWIDTH to "ｶﾅ", InputMode.DIRECT to "kana", InputMode.FULLWIDTH to "ｋａｎａ")) {
            val connection = Connection()
            val session = EditorSession(1, connection, false, true, 0, 0, initialMode = mode)
            assertEquals(mode, session.engine.state.mode)
            session.type("kana")
            assertEquals(expected, connection.editable.toString())
        }
    }

    @Test fun protectedEditorDoesNotReceiveAnyImeMutation() {
        val connection = Connection()
        val session = EditorSession(1, connection, true, false, 0, 0)
        assertFalse(session.handle(BasicSkkAction.Kana))
        assertFalse(session.handle(BasicSkkAction.Text("a")))
        assertEquals(0, connection.commits)
        assertEquals("", connection.editable.toString())
    }

    @Test fun protectedTouchUsesCapturedConnectionAndFrozenEditorActionWithoutSkk() {
        val captured = Connection()
        val session = EditorSession(1, captured, true, false, 0, 0,
            touchEditorAction = EditorInfo.IME_ACTION_SEND, touchEditorMultiline = false)

        assertTrue(session.handleTouch(BasicSkkAction.Text("secret")))
        assertTrue(session.handleTouch(BasicSkkAction.Backspace))
        assertTrue(session.handleTouch(BasicSkkAction.Enter))

        assertEquals("secre", captured.editable.toString())
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), captured.editorActions)
        assertFalse(session.hasComposition)
    }

    @Test fun `保護欄の画面削除は方向や選択の向きによらず現在の選択だけを標準削除する`() {
        val text = "A\uD83D\uDE00a\u0301Z"
        for (action in listOf(BasicSkkAction.Backspace, BasicSkkAction.Delete)) {
            for ((start, end) in listOf(0 to text.length, text.length to 0, 2 to 4, 4 to 2)) {
                val connection = Connection()
                requireNotNull(connection.editable).append(text)
                Selection.setSelection(connection.editable, start, end)
                val current = EditorSession(1, connection, true, false, start, end)

                assertTrue(current.handleTouch(action))

                assertEquals(text.removeRange(minOf(start, end), maxOf(start, end)),
                    connection.editable.toString())
                assertEquals(listOf(if (action == BasicSkkAction.Backspace) KeyEvent.KEYCODE_DEL
                    else KeyEvent.KEYCODE_FORWARD_DEL), connection.deletionKeys)
                assertEquals(0, connection.textQueries)
                assertEquals(0, connection.commits)
                assertEquals(0, connection.deletions)
                assertEquals(0, connection.codePointDeletions)
                assertFalse(current.hasComposition)
            }
        }
    }

    @Test fun `保護欄の未選択削除と遅延した選択通知後の連打は入力先の現在位置に適用する`() {
        for (action in listOf(BasicSkkAction.Backspace, BasicSkkAction.Delete)) {
            val connection = Connection()
            requireNotNull(connection.editable).append("abcd")
            val initial = if (action == BasicSkkAction.Backspace) 4 else 0
            Selection.setSelection(connection.editable, initial)
            val current = EditorSession(1, connection, true, false, initial, initial)
            assertTrue(current.handleTouch(action))
            current.onSelection(initial, initial, -1, -1)
            assertTrue(current.handleTouch(action))
            assertEquals(if (action == BasicSkkAction.Backspace) "ab" else "cd",
                connection.editable.toString())
            assertEquals(0, connection.textQueries)
            assertEquals(2, connection.deletionKeys.size)
        }
    }

    @Test fun `保護欄の標準削除は変更後に失敗しても別方式で再送せず終了後には送らない`() {
        val captured = Connection().apply { rejectNativeAfterMutation = true }
        requireNotNull(captured.editable).append("secret")
        Selection.setSelection(captured.editable, 0, 6)
        val current = EditorSession(1, captured, true, false, 0, 6)
        assertFalse(current.handleTouchBackspace())
        assertEquals("", captured.editable.toString())
        assertEquals(listOf(KeyEvent.KEYCODE_DEL), captured.deletionKeys)
        assertEquals(0, captured.commits)
        assertEquals(0, captured.deletions)
        assertEquals(0, captured.codePointDeletions)
        current.close()
        assertFalse(current.handleTouch(BasicSkkAction.Delete))
        assertEquals(1, captured.deletionKeys.size)
        assertEquals(0, captured.textQueries)
    }

    /** N03・N04: 確定拒否後は同じキーを再配送せず、接続が回復しても旧セッションを再利用しません。 */
    @Test fun rejectedCommitPreservesDisplayedTextAndStopsSession() {
        val connection = Connection()
        val session = session(connection)
        session.type("Nihon ")
        connection.rejectCommit = true
        assertTrue(session.handle(BasicSkkAction.Enter))
        assertTrue(session.failed)
        assertEquals(1, connection.commits)
        assertEquals("日本", connection.editable.toString())
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(connection.editable!!))
        assertFalse(session.acceptsResult(1, ""))
        connection.rejectCommit = false
        assertFalse(session.handle(BasicSkkAction.Enter))
        assertFalse(session.handle(BasicSkkAction.Text("a")))
        assertEquals(1, connection.commits)
        assertEquals("日本", connection.editable.toString())
    }

    @Test fun `候補確定を拒否された物理と画面のEnterは入力欄アクションを実行しない`() {
        for (touch in listOf(false, true)) {
            val connection = Connection()
            val session = session(connection, editorAction = EditorInfo.IME_ACTION_SEND)
            session.type("Nihon ")
            connection.rejectCommit = true

            assertTrue(if (touch) session.handleTouch(BasicSkkAction.Enter)
                else session.handleHardwareEnter())

            assertTrue(session.failed)
            assertTrue(connection.editorActions.isEmpty())
            assertEquals(1, connection.commits)
        }
    }

    /** I10: 通常のモード切替・変換・取消規則より、保護入力の迂回を優先します。 */
    @Test fun protectedSessionPassesAllSkkActionsWithoutChangingExistingText() {
        val connection = Connection()
        connection.editable!!.append("existing")
        Selection.setSelection(connection.editable, 8)
        val session = EditorSession(1, connection, true, false, 8, 8)
        val actions = listOf(BasicSkkAction.Kana, BasicSkkAction.Text("N"), BasicSkkAction.Text(" "),
            BasicSkkAction.Enter, BasicSkkAction.Cancel, BasicSkkAction.Backspace)
        actions.forEach { assertFalse(session.handle(it)) }
        assertEquals("existing", connection.editable.toString())
        assertEquals(0, connection.commits)
        assertFalse(session.hasComposition)
    }

    /** I10・K19 の変換側: 学習禁止だけでは通常欄の変換を禁止しません。保存抑止は辞書導入時に別途検証します。 */
    @Test fun noLearningSessionStillAllowsConversion() {
        val connection = Connection()
        val session = EditorSession(1, connection, false, false, 0, 0)
        assertFalse(session.learningAllowed)
        session.type("Nihon ")
        assertEquals("日本", connection.editable.toString())
        assertTrue(session.handle(BasicSkkAction.Enter))
        assertEquals(1, connection.commits)
        assertEquals("日本", connection.editable.toString())
    }

    @Test fun backspacePendingRomanDoesNotDeleteCommittedPrefix() {
        val connection = Connection()
        val session = session(connection)
        session.type("ak")
        assertTrue(session.handle(BasicSkkAction.Backspace))
        assertEquals("あ", connection.editable.toString())
        assertFalse(session.handle(BasicSkkAction.Backspace))
    }

    @Test fun ordinaryTypingAfterCandidateDoesNotDuplicateCandidate() {
        val connection = Connection()
        val session = session(connection)
        session.type("Nihon a")
        assertEquals("日本あ", connection.editable.toString())
        assertFalse(session.hasComposition)
    }

    @Test fun unknownInitialSelectionStillAllowsCancelBeforeNotification() {
        val connection = Connection()
        val session = EditorSession(1, connection, false, true, -1, -1)
        session.type("Ni")
        assertTrue(session.handle(BasicSkkAction.Cancel))
        assertEquals("", connection.editable.toString())
    }

    @Test fun unknownInitialSelectionCanBeEstablishedByFirstCompositionNotification() {
        val connection = Connection()
        val session = EditorSession(1, connection, false, true, -1, -1)
        session.type("Ni")
        session.onSelection(1, 1, 0, 1)
        assertEquals("に", session.displayedComposition)
        session.type("hon ")
        assertEquals("日本", connection.editable.toString())
    }

    @Test fun unknownInitialSelectionDoesNotGuessInternalCursorPosition() {
        val connection = Connection()
        val session = EditorSession(1, connection, false, true, -1, -1)
        session.type("Nihon")
        assertTrue(session.handle(BasicSkkAction.Left))
        assertEquals(0, connection.selections)
        session.onSelection(3, 3, 0, 3)
        assertTrue(session.handle(BasicSkkAction.Left))
        assertEquals(1, connection.selections)
        assertEquals("にほん", connection.editable.toString())
    }

    @Test fun modesTerminalAndHalfwidthCommitWithoutEditorAction() {
        val connection = Connection()
        val session = session(connection)
        session.type("q")
        session.type("n")
        assertTrue(session.handle(BasicSkkAction.Enter))
        assertEquals("ン", connection.editable.toString())
        assertEquals(InputMode.KATAKANA, session.engine.state.mode)
        assertTrue(session.handle(BasicSkkAction.Halfwidth))
        session.type("n")
        assertTrue(session.handle(BasicSkkAction.Kana))
        assertEquals("ンﾝ", connection.editable.toString())
        assertEquals(InputMode.HIRAGANA, session.engine.state.mode)
    }

    @Test fun okuriAbbrevAndSuffixUseOnlyLimitedInMemoryDictionary() {
        val connection = Connection()
        val session = session(connection)
        session.type("KaKu")
        assertEquals("書く", connection.editable.toString())
        assertTrue(session.handle(BasicSkkAction.Enter))
        session.type("/API ")
        assertEquals("書くエーピーアイ", connection.editable.toString())
        assertTrue(session.handle(BasicSkkAction.Enter))
        session.type("Dai>")
        assertEquals("書くエーピーアイ第", connection.editable.toString())
        session.type(">kai ")
        assertEquals("書くエーピーアイ第回", connection.editable.toString())
    }

    @Test fun candidateMenuShowsLabelsAndAnnotationsButCommitsOnlyText() {
        val connection = Connection()
        val session = session(connection)
        session.type("Tesuto   ")
        val candidate = requireNotNull(session.view.candidate)
        assertEquals("候補3", candidate.selected.text)
        assertEquals("注釈3", candidate.selected.annotation)
        assertEquals('a', candidate.menu.first().label)
        assertEquals("候補3", candidate.menu.first().candidate.text)
        assertEquals("注釈3", candidate.menu.first().candidate.annotation)
        session.type("a")
        assertEquals("候補3", connection.editable.toString())
        assertFalse(connection.editable.toString().contains("注釈"))
    }

    @Test fun internalCursorEditDoesNotTouchCommittedPrefixAndQConvertsWholeReading() {
        val connection = Connection()
        val session = session(connection)
        session.type("aNihon ")
        assertTrue(session.handle(BasicSkkAction.Cancel))
        assertTrue(session.handle(BasicSkkAction.Left))
        assertTrue(session.handle(BasicSkkAction.Left))
        session.type("a")
        assertTrue(session.handle(BasicSkkAction.Delete))
        session.type("q")
        assertEquals("あニアン", connection.editable.toString())
    }
}
