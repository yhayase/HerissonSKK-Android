package se.haya.skk.input

import android.text.Selection
import android.text.SpannableString
import android.view.View
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.CandidateCommitRequest
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.InputMode
import se.haya.skk.core.PredictionCandidate
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchFailure
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.RegistrationSaveOutcome
import se.haya.skk.core.editing.EditCommand
import se.haya.skk.dictionary.BuiltinDictionary
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class ScreenPredictionIntegrationTest {
    private class Queue : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }

    private class Connection : BaseInputConnection(View(RuntimeEnvironment.getApplication()), true) {
        var refuseRegion = false
        var refuseCommit = false
        var extract = true
        var throwExtract = false
        var exposeSpans = true
        var deletions = 0

        override fun getEditable(): android.text.Editable = checkNotNull(super.getEditable())

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
            check(!throwExtract)
            return if (!extract) null else ExtractedText().apply {
                text = if (exposeSpans) SpannableString(editable) else editable.toString()
                partialStartOffset = -1
                partialEndOffset = -1
                selectionStart = Selection.getSelectionStart(editable)
                selectionEnd = Selection.getSelectionEnd(editable)
            }
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val delta = when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> -1
                    KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                    else -> return super.sendKeyEvent(event)
                }
                Selection.setSelection(editable, (Selection.getSelectionStart(editable) + delta).coerceIn(0, editable.length))
            }
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean =
            !refuseRegion && super.setComposingRegion(start, end)

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
            !refuseCommit && super.commitText(text, newCursorPosition)

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            deletions++
            return super.deleteSurroundingText(beforeLength, afterLength)
        }
    }

    private class Fixture(protected: Boolean = false, learningAllowed: Boolean = true, initial: String = "",
        pageSize: Int = 64, builtIn: Boolean = false, extraTerms: Map<String, String> = emptyMap()) {
        val connection = Connection().also {
            it.editable.append(initial)
            Selection.setSelection(it.editable, initial.length)
        }
        val history = arrayListOf<Pair<PredictionHistoryEntry, String?>>()
        val learned = arrayListOf<CandidateCommitRequest>()
        val searched = arrayListOf<String>()
        var predictionFailure: PredictionSearchFailure? = null
        val historyReads = arrayListOf<Triple<String, String?, Boolean>>()
        private val background = Queue()
        private val callbacks = Queue()
        private val terms = mapOf("かれ" to "試験候補", "れぷら" to "試験正規", "かき" to "試験別候補") + extraTerms
        private val dictionary = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = if (builtIn) BuiltinDictionary.dictionary.lookup(query)
                else listOfNotNull(terms[query.readingKey]?.let(::DictionaryCandidate))
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.prefix
                predictionFailure?.let { return PredictionSearchResult.Indeterminate(it) }
                if (builtIn) return BuiltinDictionary.dictionary.predict(query)
                val items = terms.entries.filter { it.key.startsWith(query.prefix) }.map { (reading, surface) ->
                    PredictionCandidate(DictionaryCandidate(surface), surface,
                        PredictionHistoryTarget(reading, surface, null, surface), lastUsedSequence = 1)
                }
                return if (items.isEmpty()) PredictionSearchResult.ConfirmedEmpty
                    else PredictionSearchResult.Ready(items.take(query.limit), hasMore = items.size > query.limit)
            }
            override fun predictionHistory(prefix: String, previousWord: String?, exact: Boolean): List<PredictionHistoryEntry> {
                historyReads += Triple(prefix, previousWord, exact)
                return history.map(Pair<PredictionHistoryEntry, String?>::first).filter {
                    if (exact) it.reading == prefix else it.reading.startsWith(prefix)
                }
            }
        }
        val session = EditorSession(1, connection, protected, learningAllowed, initial.length, initial.length, dictionary,
            candidateLearner = { request, complete -> learned += request; complete(RegistrationSaveOutcome.Applied) },
            screenPredictionEnabled = true, predictionLearner = { entry, previous -> history += entry to previous },
            candidatePageSizeProvider = { pageSize }, dictionaryExecutor = background, callbackExecutor = callbacks,
        ).also { it.setTouchCandidatePresentation(true) }

        val text: String get() = connection.editable.toString()

        fun drain() {
            repeat(5) { background.drain(); callbacks.drain() }
        }

        fun touch(text: String, boundary: Boolean = false) = session.handleTouch(BasicSkkAction.TouchText(text, boundary))

        fun tap(surface: String): BasicSkkAction.CommitPrediction {
            val menu = checkNotNull(session.view.prediction)
            val index = menu.items.indexOfFirst { it.committedText == surface }
            assertTrue(surface, index in menu.pageStart until menu.pageStart + menu.pageSize)
            return BasicSkkAction.CommitPrediction(index, menu.items[index], menu)
        }
    }

    @Test fun `画面のローマ字と10キーの直入力を連結して自前のかなだけを置換する`() {
        val f = Fixture(initial = "前文")
        f.session.handleTouchText("k")
        f.session.handleTouchText("a")
        assertEquals("前文か", f.text)
        f.touch("れ")
        assertEquals("前文かれ", f.text)
        assertTrue(f.searched.isEmpty())
        f.drain()
        assertTrue(f.session.view.prediction!!.replacesDirectInput)
        f.session.handleTouch(f.tap("試験候補"))
        assertEquals("前文試験候補", f.text)
        assertEquals(0, f.connection.deletions)
        assertEquals("かれ", f.learned.single().query.readingKey)
        assertEquals("試験候補", f.history.single().first.surface)
    }

    @Test fun `古い予測と入力先の位置や文字が変わった予測を受け付けない`() {
        val f = Fixture(initial = "元")
        f.touch("か")
        f.drain()
        val old = f.tap("試験候補")
        f.touch("れ")
        f.session.handleTouch(old)
        assertEquals("元かれ", f.text)
        f.drain()
        Selection.setSelection(f.connection.editable, 1)
        f.session.handleTouch(f.tap("試験候補"))
        assertEquals("元かれ", f.text)
        assertTrue(f.learned.isEmpty())

        val edited = Fixture()
        edited.touch("か")
        edited.drain()
        edited.connection.editable.replace(0, 1, "き")
        edited.session.handleTouch(edited.tap("試験候補"))
        assertEquals("き", edited.text)
        assertTrue(edited.history.isEmpty())
    }

    @Test fun `入力先が置換範囲を取得または設定できないときは入力を維持する`() {
        for (refuseRegion in listOf(true, false)) {
            val f = Fixture()
            f.touch("か")
            f.drain()
            f.connection.refuseRegion = refuseRegion
            f.connection.extract = refuseRegion
            f.session.handleTouch(f.tap("試験候補"))
            assertEquals("か", f.text)
            assertEquals(0, f.connection.deletions)
            assertTrue(f.history.isEmpty())
        }
        val foreign = Fixture()
        foreign.touch("か")
        foreign.drain()
        foreign.connection.setComposingRegion(0, 1)
        foreign.session.handleTouch(foreign.tap("試験候補"))
        assertEquals("か", foreign.text)
        assertTrue(foreign.history.isEmpty())
    }

    @Test fun `候補の確定が拒否された場合は直接入力の本文を保ち一時合成を終了する`() {
        val f = Fixture(initial = "前")
        f.touch("かれ")
        f.drain()
        f.connection.refuseCommit = true
        f.session.handleTouch(f.tap("試験候補"))
        assertEquals("前かれ", f.text)
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(f.connection.editable))
        assertEquals(-1, BaseInputConnection.getComposingSpanEnd(f.connection.editable))
        assertEquals(0, f.connection.deletions)
        assertTrue(f.history.isEmpty())
        assertTrue(f.learned.isEmpty())
    }

    @Test fun `辞書検索が未判定なら読みと直接入力のどちらにも確定できる候補を出さない`() {
        for (reading in listOf(false, true)) {
            val f = Fixture()
            f.predictionFailure = PredictionSearchFailure.WORK_LIMIT
            f.touch("あぷ", boundary = reading)
            f.drain()
            val prediction = checkNotNull(f.session.view.prediction)
            assertEquals(PredictionSearchFailure.WORK_LIMIT, prediction.failure)
            assertEquals(!reading, prediction.replacesDirectInput)
            assertTrue(prediction.items.isEmpty())
            assertNull(prediction.fallbackText)
            assertEquals("あぷ", f.text)
            assertTrue(f.historyReads.isEmpty())
        }
    }

    @Test fun `直接入力の候補を無視した空白とモード変更は通常どおり動作する`() {
        val f = Fixture()
        f.touch("か")
        f.drain()
        f.session.handleTouchSpaceOrConvert()
        assertEquals("か ", f.text)
        f.touch("か")
        f.drain()
        f.session.handleTouchSetInputMode(InputMode.DIRECT)
        f.session.handleTouchText("x")
        assertEquals("か かx", f.text)
        assertTrue(f.history.isEmpty())
    }

    @Test fun `物理読みは画面表示中も予測されず q 確定を画面の前方一致と完全一致から再現する`() {
        val f = Fixture()
        f.session.handle(BasicSkkAction.StartReading)
        f.session.handle(BasicSkkAction.Text("repura", interpretCommands = false))
        f.drain()
        assertNull(f.session.view.prediction)
        f.session.handle(BasicSkkAction.Text("q"))
        assertEquals("レプラ", f.text)
        assertTrue(f.history.single().first.katakana)
        assertTrue(f.learned.isEmpty())

        f.touch("れ", boundary = true)
        f.drain()
        f.session.handleTouch(f.tap("レプラ"))
        assertEquals("レプラレプラ", f.text)
        assertEquals("レプラ", f.history.last().second)
        assertTrue(f.learned.isEmpty())

        f.touch("れぷら", boundary = true)
        f.session.handleTouchSpaceOrConvert()
        val candidate = checkNotNull(f.session.view.candidate).pageItems.single { it.committedText == "レプラ" }
        f.session.handleTouch(BasicSkkAction.SelectCandidate(candidate.index, candidate.candidate))
        assertEquals("レプラレプラレプラ", f.text)
        assertTrue(f.learned.isEmpty())

        f.session.handle(BasicSkkAction.StartReading)
        f.session.handle(BasicSkkAction.Text("repura", interpretCommands = false))
        f.session.handle(BasicSkkAction.ConvertNext)
        assertFalse(f.session.view.candidate!!.pageItems.any { it.committedText == "レプラ" })
        f.session.handle(BasicSkkAction.Enter)
        assertEquals("試験正規", f.history.last().first.surface)
        assertEquals("試験正規", f.learned.single().committedText)
    }

    @Test fun `画面の q 確定は成功したときだけ履歴になり学習禁止欄では履歴を読み書きしない`() {
        val enabled = Fixture()
        enabled.touch("れぷら", boundary = true)
        enabled.session.handleTouch(BasicSkkAction.ConvertTouchReading(halfwidth = false))
        assertTrue(enabled.history.single().first.katakana)

        val failed = Fixture()
        failed.touch("れぷら", boundary = true)
        failed.connection.refuseCommit = true
        failed.session.handleTouch(BasicSkkAction.ConvertTouchReading(halfwidth = false))
        assertTrue(failed.history.isEmpty())
        assertTrue(failed.learned.isEmpty())

        val disabled = Fixture(learningAllowed = false)
        disabled.touch("れぷら", boundary = true)
        disabled.drain()
        disabled.session.handleTouch(BasicSkkAction.ConvertTouchReading(halfwidth = false))
        assertEquals("レプラ", disabled.text)
        assertTrue(disabled.history.isEmpty())
        assertTrue(disabled.historyReads.isEmpty())
        val password = Fixture(protected = true, learningAllowed = false)
        password.touch("か")
        password.drain()
        assertTrue(password.searched.isEmpty())
        assertTrue(password.historyReads.isEmpty())
    }

    @Test fun `読みを変えたら配送待ちの予測結果を公開しない`() {
        val f = Fixture()
        f.touch("か", boundary = true)
        f.touch("き")
        f.drain()
        assertEquals(listOf("かき"), f.searched)
        assertFalse(f.session.view.prediction!!.items.any { it.committedText == "試験候補" })
        f.session.handleTouch(f.tap("試験別候補"))
        assertEquals("試験別候補", f.text)
        assertEquals("かき", f.learned.single().query.readingKey)
        assertEquals("かき", f.history.single().first.reading)
    }

    @Test fun `手動開始とシフト固定の読みから選んだ辞書候補は個人辞書へ一度ずつ学習する`() {
        val f = Fixture()
        f.session.handleTouch(BasicSkkAction.StartTouchReading())
        f.drain()
        assertTrue(f.searched.isEmpty())
        f.touch("かれ")
        f.drain()
        f.session.handleTouch(f.tap("試験候補"))
        f.session.handleTouch(BasicSkkAction.TouchText("かき", autoStartReading = true))
        f.drain()
        val next = f.tap("試験別候補")
        f.session.handleTouch(next)
        f.session.handleTouch(next)
        assertEquals("試験候補試験別候補", f.text)
        assertEquals(listOf("かれ", "かき"), f.learned.map { it.query.readingKey })
        assertEquals(listOf(null, "試験候補"), f.history.map { it.second })
    }

    @Test fun `濁点と半濁点で直入力の候補を更新し自前の読みだけを置き換える`() {
        val f = Fixture(initial = "前", extraTerms = mapOf("あふ" to "修飾前"))
        f.touch("あ")
        f.touch("ふ")
        f.drain()
        val beforeCycle = f.tap("修飾前")
        f.session.handleTouch(BasicSkkAction.CycleTouchKana)
        f.session.handleTouch(BasicSkkAction.CycleTouchKana)
        f.session.handleTouch(beforeCycle)
        assertEquals("前あぷ", f.text)
        f.drain()
        f.session.handleTouch(f.tap("アプリ"))
        assertEquals("前アプリ", f.text)
        assertTrue(f.learned.isEmpty())
    }

    @Test fun `読みの照合ができない候補タップでは本文も学習記録も更新しない`() {
        for (throws in listOf(false, true)) {
            val f = Fixture()
            f.touch("かれ", boundary = true)
            f.drain()
            f.connection.finishComposingText()
            f.connection.extract = false
            f.connection.throwExtract = throws
            f.session.handleTouch(f.tap("試験候補"))
            assertEquals("かれ", f.text)
            assertTrue(f.history.isEmpty())
            assertTrue(f.learned.isEmpty())
        }
    }

    @Test fun `同じ読みの合成範囲が消えた場合は照合した範囲を復元して確定する`() {
        for (refuseRegion in listOf(false, true)) {
            val f = Fixture(initial = "前")
            f.touch("かれ", boundary = true)
            f.drain()
            f.connection.finishComposingText()
            f.connection.exposeSpans = false
            f.connection.refuseRegion = refuseRegion
            f.session.handleTouch(f.tap("試験候補"))
            assertEquals(if (refuseRegion) "前かれ" else "前試験候補", f.text)
            assertEquals(if (refuseRegion) 0 else 1, f.history.size)
            assertEquals(if (refuseRegion) 0 else 1, f.learned.size)
        }
    }

    @Test fun `画面の標準矢印で元の位置に戻っても移動前の候補は失効する`() {
        val f = Fixture(initial = "前")
        f.touch("か")
        f.session.onSelection(2, 2, -1, -1)
        f.drain()
        val old = f.tap("試験候補")
        f.session.handleTouchMoveCursor(EditCommand.LEFT)
        f.session.onSelection(1, 1, -1, -1)
        f.session.handleTouchMoveCursor(EditCommand.RIGHT)
        f.session.onSelection(2, 2, -1, -1)
        f.session.handleTouch(old)
        assertEquals("前か", f.text)
        assertNull(f.session.view.prediction)
        assertTrue(f.learned.isEmpty())
    }

    @Test fun `未確定のnから到達できる語彙とq履歴を表示し入力済みのローマ字も置き換える`() {
        val f = Fixture()
        f.session.handle(BasicSkkAction.StartReading)
        f.session.handle(BasicSkkAction.Text("renshuu", interpretCommands = false))
        f.session.handle(BasicSkkAction.Text("q"))
        f.session.handleTouch(BasicSkkAction.StartReading)
        listOf("r", "e", "n").forEach(f.session::handleTouchText)
        f.drain()
        assertEquals("レンシュウれn", f.text)
        assertTrue(f.historyReads.any { it.first == "れん" })
        f.tap("レンシュウ")
        f.session.handleTouch(f.tap("連絡"))
        assertEquals("レンシュウ連絡", f.text)
    }

    @Test fun `初回16件に未学習の辞書候補が残り送りあり変換でも辞書の候補を確定できる`() {
        val f = Fixture(pageSize = 16, builtIn = true)
        f.touch("か", boundary = true)
        f.drain()
        val prediction = f.tap("書く")
        assertTrue(prediction.index < 16)
        assertFalse(prediction.expectedCandidate!!.candidate.predictionOnly)
        f.touch("く", boundary = true)
        val selected = checkNotNull(f.session.view.candidate).pageItems.first { it.committedText == "書く" }
        f.session.handleTouch(BasicSkkAction.SelectCandidate(selected.index, selected.candidate))
        assertEquals("書く", f.text)
        assertEquals("書く", f.learned.single().committedText)
    }

    @Test fun `画面予測の17件目以降へ移動し後続ページの辞書候補を確定する`() {
        val terms = (1..40).associate { "ぬめ" + it.toString().padStart(2, '0') to "追加候補" + it }
        val f = Fixture(pageSize = 8, extraTerms = terms)
        f.touch("ぬめ", boundary = true)
        f.drain()
        repeat(2) {
            f.session.handleTouch(BasicSkkAction.NextCandidatePage)
            f.drain()
        }
        val page = checkNotNull(f.session.view.prediction)
        assertEquals(16, page.pageStart)
        val item = page.items[16]
        assertTrue(item.committedText in terms.values)
        f.session.handleTouch(f.tap(item.committedText))
        assertEquals(item.committedText, f.text)
        assertEquals(item.historyTarget.readingKey, f.learned.single().query.readingKey)
    }
}
