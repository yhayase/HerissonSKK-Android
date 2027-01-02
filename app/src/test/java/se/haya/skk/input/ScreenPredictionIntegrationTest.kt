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
import se.haya.skk.core.CandidateDisplayConfig
import se.haya.skk.core.CompletionConfig
import se.haya.skk.core.CompletionQuery
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.InputMode
import se.haya.skk.core.InputPhase
import se.haya.skk.core.PredictionCandidate
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionOptions
import se.haya.skk.core.PredictionPhase
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchFailure
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.RegistrationSaveOutcome
import se.haya.skk.core.editing.EditCommand
import se.haya.skk.core.dictionary.CompositeSkkDictionary
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.dictionary.SkkDictionarySource
import se.haya.skk.core.romaji.RomajiRule
import se.haya.skk.core.romaji.RomanRuleSet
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
        var composingWrites = 0
        var commits = 0
        val editorActions = mutableListOf<Int>()

        override fun performEditorAction(editorAction: Int): Boolean {
            editorActions += editorAction
            return true
        }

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

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            commits++
            return !refuseCommit && super.commitText(text, newCursorPosition)
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            composingWrites++
            return super.setComposingText(text, newCursorPosition)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            deletions++
            return super.deleteSurroundingText(beforeLength, afterLength)
        }
    }

    private class Fixture(protected: Boolean = false, learningAllowed: Boolean = true, initial: String = "",
        pageSize: Int = 64, builtIn: Boolean = false, extraTerms: Map<String, String> = emptyMap(),
        systems: (Boolean) -> List<SkkDictionarySource> = { emptyList() },
        romanRules: RomanRuleSet = RomanRuleSet.standard, dynamicCompletion: Boolean = false,
        registration: Boolean = false, physicalOptions: PredictionOptions = PredictionOptions.TRADITIONAL,
        touchOptions: PredictionOptions = PredictionOptions.EXTENDED,
        candidateDisplayConfig: CandidateDisplayConfig = CandidateDisplayConfig(),
        editorAction: Int = android.view.inputmethod.EditorInfo.IME_ACTION_NONE, confirmOnlyEnter: Boolean = false,
        emacsEnabled: Boolean = false, qwerty: Boolean = false) {
        val connection = Connection().also {
            it.editable.append(initial)
            Selection.setSelection(it.editable, initial.length)
        }
        val history = arrayListOf<Pair<PredictionHistoryEntry, String?>>()
        val suffixes = arrayListOf<String?>()
        val openings = arrayListOf<Boolean>()
        val storedHistory = arrayListOf<PredictionHistoryEntry>()
        val learned = arrayListOf<CandidateCommitRequest>()
        val searched = arrayListOf<String>()
        val completed = arrayListOf<String>()
        var predictionFailure: PredictionSearchFailure? = null
        var publication = Any()
        var conversionScope = Any()
        private var deferLookup = false
        val historyReads = arrayListOf<Triple<String, String?, Boolean>>()
        private val background = Queue()
        private val callbacks = Queue()
        private val terms = mapOf("かれ" to "試験候補", "れぷら" to "試験正規", "かき" to "試験別候補") + extraTerms
        private var composite = CompositeSkkDictionary(systems = systems(true))
        private val dictionary = object : BasicSkkDictionary {
            override val predictionPublication: Any get() = publication
            override val conversionScopePublication: Any get() = conversionScope
            override fun lookup(query: DictionaryQuery): List<DictionaryCandidate> {
                if (deferLookup) throw DeferredDictionaryReadException { deferLookup = false }
                return if (builtIn) BuiltinDictionary.dictionary.lookup(query)
                    else listOfNotNull(terms[query.readingKey]?.let(::DictionaryCandidate)) + composite.lookup(query)
            }
            override fun complete(query: CompletionQuery): List<String> {
                completed += query.prefix
                return listOf("にほん")
            }
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.prefix
                predictionFailure?.let { return PredictionSearchResult.Indeterminate(it) }
                if (builtIn) return BuiltinDictionary.dictionary.predict(query)
                val scoped = composite.predict(query)
                if (scoped != PredictionSearchResult.ConfirmedEmpty) return scoped
                val items = terms.entries.filter { it.key.startsWith(query.prefix) }.map { (reading, surface) ->
                    PredictionCandidate(DictionaryCandidate(surface), surface,
                        PredictionHistoryTarget(reading, surface, null, surface), lastUsedSequence = 1)
                }
                return if (items.isEmpty()) PredictionSearchResult.ConfirmedEmpty
                    else PredictionSearchResult.Ready(items.take(query.limit), hasMore = items.size > query.limit)
            }
            override fun predictionHistory(prefix: String, previousWord: String?, exact: Boolean): List<PredictionHistoryEntry> {
                historyReads += Triple(prefix, previousWord, exact)
                val entries = storedHistory + history.map(Pair<PredictionHistoryEntry, String?>::first)
                return entries.filter {
                    when {
                        prefix.isEmpty() -> it.previousWord == previousWord
                        exact -> it.reading == prefix
                        else -> it.reading.startsWith(prefix)
                    }
                }
            }
        }
        val session = EditorSession(1, connection, protected, learningAllowed, initial.length, initial.length, dictionary,
            registrationSaver = if (registration) ({ _, _ -> error("登録本文を入力するだけでは保存しません") }) else null,
            candidateLearner = { request, complete -> learned += request; complete(RegistrationSaveOutcome.Applied) },
            romanRuleSet = romanRules, completionConfig = CompletionConfig(dynamicEnabled = dynamicCompletion),
            screenPredictionEnabled = true, predictionHistoryRecorder = { entry, previous, suffix, opening ->
                history += entry to previous
                suffixes += suffix
                openings += opening
            },
            candidatePageSizeProvider = { pageSize }, dictionaryExecutor = background, callbackExecutor = callbacks,
            candidateDisplayConfig = candidateDisplayConfig,
            touchPredictionOptions = touchOptions, physicalPredictionOptions = physicalOptions,
            touchEditorAction = editorAction, confirmOnlyEnter = confirmOnlyEnter,
            emacsEnabled = emacsEnabled, predictionQwerty = { qwerty },
        ).also { it.setTouchCandidatePresentation(true) }

        val text: String get() = connection.editable.toString()

        fun drain() {
            repeat(5) { background.drain(); callbacks.drain() }
        }

        fun changeScope(exclusive: Boolean, sources: (Boolean) -> List<SkkDictionarySource>,
            notify: Boolean = true, defer: Boolean = false) {
            composite = CompositeSkkDictionary(systems = sources(exclusive))
            conversionScope = Any()
            publication = Any()
            deferLookup = defer
            if (notify) session.refreshPredictionDictionary()
        }

        fun touch(text: String, boundary: Boolean = false) = session.handleTouch(BasicSkkAction.TouchText(text, boundary))

        fun tap(surface: String): BasicSkkAction.CommitPrediction {
            val menu = checkNotNull(session.view.prediction)
            val index = menu.items.indexOfFirst { it.committedText == surface }
            assertTrue(surface, index in menu.pageStart until menu.pageStart + menu.pageSize)
            return BasicSkkAction.CommitPrediction(index, menu.items[index], menu)
        }

        fun tapAcrossPages(surface: String): BasicSkkAction.CommitPrediction {
            while (true) {
                val menu = checkNotNull(session.view.prediction)
                if (menu.items.drop(menu.pageStart).take(menu.pageSize).any { it.committedText == surface }) {
                    return tap(surface)
                }
                assertTrue(surface, menu.canNextPage)
                assertTrue(session.handleTouch(BasicSkkAction.NextCandidatePage))
                drain()
                assertTrue(surface, checkNotNull(session.view.prediction).pageStart > menu.pageStart)
            }
        }

        fun selectFlower() {
            listOf("H", "a", "n", "a").forEach(session::handleTouchText)
            drain()
            session.handleTouch(tap("花"))
        }
    }

    @Test fun `追加語と既存の日常語を履歴なしの最初のページから確定できる`() {
        for ((prefix, surface) in listOf("きーぼ" to "キーボード", "めっせ" to "メッセージ",
            "あぷ" to "アプリ", "すまー" to "スマートフォン")) {
            for (katakana in listOf(false, true)) {
                val f = Fixture(pageSize = 4, builtIn = true,
                    touchOptions = PredictionOptions.EXTENDED.copy(katakana = katakana))
                f.touch(prefix, boundary = true)
                f.drain()
                f.session.handleTouch(f.tap(surface))
                assertEquals(surface, f.text)
                assertFalse(f.history.single().first.katakana)
            }
        }
    }

    @Test fun `専用辞書の漢字を選んでも学習せず通常辞書と重複する語は学習する`() {
        val f = Fixture(systems = { exclusive -> listOf(
            source("scoped", "てすと /試験専用/共通;専用/", exclusive),
            source("ordinary", "てすと /共通;通常/"),
        ) })
        f.touch("てす", boundary = true)
        f.drain()
        f.session.handleTouch(f.tap("試験専用"))
        assertEquals("試験専用", f.text)
        assertTrue(f.history.isEmpty())
        assertTrue(f.learned.isEmpty())

        f.touch("てす", boundary = true)
        f.drain()
        val mixed = f.tap("共通")
        assertEquals("通常", mixed.expectedCandidate!!.candidate.annotation)
        f.session.handleTouch(mixed)
        assertEquals("試験専用共通", f.text)
        assertEquals("共通", f.history.single().first.surface)
        assertEquals(null, f.history.single().second)
        assertEquals(null, f.suffixes.single())
        assertEquals("共通", f.learned.single().committedText)
    }

    @Test fun `専用辞書の直接予測は予測語彙が有効な入力方式だけで置き換える`() {
        val f = Fixture(systems = { exclusive -> listOf(source("scoped", "せんよう /専用語/", exclusive)) },
            physicalOptions = PredictionOptions(direct = true, learning = true))
        f.session.handle(BasicSkkAction.Text("Sen"))
        f.drain()
        assertTrue(f.session.view.prediction?.items.orEmpty().none { it.committedText == "専用語" })
        f.session.handle(BasicSkkAction.Cancel)
        f.touch("せん")
        f.drain()
        val direct = f.tap("専用語")
        assertEquals(2, direct.expectedCandidate!!.replaceLength)
        f.session.handleTouch(direct)
        assertEquals("専用語", f.text)
        assertTrue(f.learned.isEmpty())
        assertTrue(f.history.isEmpty())
    }

    @Test fun `専用辞書と重複しても独立した q 履歴は設定に従う`() {
        for (katakana in listOf(true, false)) {
            val f = Fixture(systems = { exclusive -> listOf(source("scoped", "れぷら /レプラ/", exclusive)) },
                touchOptions = PredictionOptions.EXTENDED.copy(katakana = katakana))
            f.touch("れぷら", boundary = true)
            f.session.handleTouch(BasicSkkAction.ConvertTouchReading(halfwidth = false))
            assertEquals(katakana, f.history.any { it.first.katakana && it.first.surface == "レプラ" })
            f.touch("れぷ", boundary = true)
            f.drain()
            val replay = f.tap("レプラ")
            assertEquals(!katakana, replay.expectedCandidate!!.candidate.predictionOnlySource)
            f.session.handleTouch(replay)
            assertEquals("レプラレプラ", f.text)
            assertEquals(katakana, f.history.any { !it.first.katakana && it.first.surface == "レプラ" })
        }
    }

    @Test fun `通常変換中の辞書が専用になったら読みを保ち古い候補を確定しない`() {
        val sources = { exclusive: Boolean -> listOf(source("scoped", "せんよう /専用語/", exclusive)) }
        val f = Fixture(systems = { sources(false) })
        f.touch("せんよう", boundary = true)
        f.session.handleTouchSpaceOrConvert()
        val stale = checkNotNull(f.session.view.candidate).pageItems.single()
        f.changeScope(true, sources)
        f.session.handleTouch(BasicSkkAction.SelectCandidate(stale.index, stale.candidate))
        f.drain()
        assertEquals(InputPhase.READING, f.session.engine.state.phase)
        assertEquals("せんよう", f.session.view.composing)
        assertTrue(f.learned.isEmpty())
        assertEquals("専用語", f.tap("専用語").expectedCandidate!!.committedText)
    }

    @Test fun `登録中に辞書の用途が変わっても取消や空の確定で元の読みへ戻る`() {
        val sources = { exclusive: Boolean -> listOf(source("scoped", "せんよう /専用語/", exclusive)) }
        for (action in listOf(BasicSkkAction.Cancel, BasicSkkAction.Enter)) {
            val f = Fixture(systems = { sources(false) }, registration = true)
            f.touch("せんよう", boundary = true)
            f.session.handleTouch(BasicSkkAction.ConvertNext)
            assertEquals("専用語", f.session.view.candidate!!.pageItems.single().committedText)
            f.session.handleTouch(BasicSkkAction.ConvertNext)
            assertEquals(1, f.session.view.registration?.depth)

            f.changeScope(true, sources)
            f.session.handleTouch(action)
            f.drain()
            assertEquals(InputPhase.READING, f.session.engine.state.phase)
            assertEquals("せんよう", f.text)
            assertNull(f.session.view.candidate)
            assertNull(f.session.view.registration)
            assertTrue(f.learned.isEmpty())
            assertTrue(f.history.isEmpty())
        }
    }

    @Test fun `辞書更新の通知前に物理候補から画面候補へ切り替えても予測を表示する`() {
        val sources = { exclusive: Boolean -> listOf(source("scoped", "かな /仮名/\nかなもの /金物/", exclusive)) }
        val f = Fixture(systems = { sources(false) })
        f.session.setTouchCandidatePresentation(false)
        f.session.handle(BasicSkkAction.Text("Kana"))
        f.session.handle(BasicSkkAction.ConvertNext)
        assertEquals(InputPhase.SELECTING, f.session.engine.state.phase)

        f.changeScope(true, sources, notify = false)
        f.session.setTouchCandidatePresentation(true)
        assertEquals(InputPhase.READING, f.session.engine.state.phase)
        f.touch("も")
        f.drain()
        assertEquals("かなも", f.text)
        assertFalse(f.session.view.prediction!!.physical)
        assertEquals("金物", f.tap("金物").expectedCandidate!!.committedText)
        assertTrue(f.learned.isEmpty())
    }

    @Test fun `辞書更新の通知前に入力した文字は候補を閉じた後に一度だけ読みへ入る`() {
        val sources = { exclusive: Boolean -> listOf(source("scoped", "せんよう /専用語/", exclusive)) }
        for (defer in listOf(false, true)) {
            val f = Fixture(systems = { sources(false) })
            f.touch("せんよう", boundary = true)
            f.session.handleTouch(BasicSkkAction.ConvertNext)
            assertEquals("専用語", f.session.view.candidate!!.pageItems.single().committedText)
            f.changeScope(true, sources, notify = false, defer = defer)
            f.session.handle(BasicSkkAction.Text("a"))
            assertFalse(f.session.dictionaryReadPending)
            f.drain()
            assertEquals("せんようあ", f.text)
            assertNull(f.session.view.candidate)
            assertTrue(f.learned.isEmpty())
        }
    }

    @Test fun `辞書更新の通知が旧候補の通常検索を待たずに元の読みへ戻す`() {
        val sources = { exclusive: Boolean -> listOf(source("scoped", "せんよう /専用語/", exclusive)) }
        val f = Fixture(systems = { sources(false) },
            candidateDisplayConfig = CandidateDisplayConfig(inlineCandidateCount = 0))
        f.touch("せんよう", boundary = true)
        f.session.handle(BasicSkkAction.ConvertNext)
        assertEquals('a', f.session.view.candidate!!.menu.single().label)
        f.changeScope(true, sources, defer = true)
        assertFalse(f.session.dictionaryReadPending)
        assertNull(f.session.view.candidate)
        f.session.handle(BasicSkkAction.Text("a"))
        assertEquals("せんようあ", f.text)
        assertTrue(f.learned.isEmpty())
    }

    @Test fun `消えた最終ページの未割当キーを最初のページの候補ラベルとして使わない`() {
        val sources = { exclusive: Boolean -> listOf(
            source("ordinary", "せんよう /第一/第二/"),
            source("scoped", "せんよう /第三/", exclusive),
        ) }
        val f = Fixture(pageSize = 2, systems = { sources(false) },
            candidateDisplayConfig = CandidateDisplayConfig(fixedPageSize = 2, inlineCandidateCount = 0))
        f.touch("せんよう", boundary = true)
        repeat(2) { f.session.handle(BasicSkkAction.ConvertNext) }
        val last = f.session.view.candidate!!.menu.single()
        assertEquals('a', last.label)
        assertEquals("第三", last.committedText)
        f.changeScope(true, sources, notify = false)
        f.session.handle(BasicSkkAction.Text("s"))
        assertEquals("せんようs", f.text)
        assertNull(f.session.view.candidate)
        assertTrue(f.learned.isEmpty())
    }

    @Test fun `辞書更新の通知前に押した旧候補のラベルは読みへ入れない`() {
        val sources = { exclusive: Boolean -> listOf(source("scoped", "せんよう /専用語/", exclusive)) }
        val f = Fixture(systems = { sources(false) },
            candidateDisplayConfig = CandidateDisplayConfig(labels = "u", fixedPageSize = 1, inlineCandidateCount = 0))
        f.touch("せんよう", boundary = true)
        f.session.handleTouch(BasicSkkAction.ConvertNext)
        assertEquals('u', f.session.view.candidate!!.menu.single().label)
        f.changeScope(true, sources, notify = false, defer = true)
        f.session.handle(BasicSkkAction.Text("u"))
        f.drain()
        assertEquals("せんよう", f.text)
        assertNull(f.session.view.candidate)
        assertTrue(f.learned.isEmpty())
    }

    @Test fun `辞書更新の通知前も通常の読みと待機ローマ字の確定後に Enter を入力先へ送る`() {
        val send = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
        val reading = Fixture(editorAction = send)
        reading.session.handle(BasicSkkAction.Text("Kana"))
        assertEquals(InputPhase.READING, reading.session.engine.state.phase)
        reading.changeScope(true, { emptyList() }, notify = false)
        assertTrue(reading.session.handleHardwareEnter())
        assertEquals("かな", reading.text)
        assertEquals(listOf(send), reading.connection.editorActions)

        for (touch in listOf(false, true)) {
            val pending = Fixture(editorAction = send, touchOptions = PredictionOptions.TRADITIONAL)
            if (touch) pending.session.handleTouchText("n") else pending.session.handle(BasicSkkAction.Text("n"))
            assertEquals(InputPhase.IDLE, pending.session.engine.state.phase)
            assertEquals("n", pending.session.engine.state.pendingRomaji)
            pending.changeScope(true, { emptyList() }, notify = false)
            assertTrue(if (touch) pending.session.handleTouchPrimary() else pending.session.handleHardwareEnter())
            assertEquals("ん", pending.text)
            assertEquals(listOf(send), pending.connection.editorActions)
        }
    }

    @Test fun `辞書更新の通知前に旧候補で押した Enter は入力先へ送らない`() {
        val sources = { exclusive: Boolean -> listOf(source("scoped", "せんよう /専用語/", exclusive)) }
        val f = Fixture(systems = { sources(false) }, editorAction = android.view.inputmethod.EditorInfo.IME_ACTION_SEND)
        f.touch("せんよう", boundary = true)
        f.session.handle(BasicSkkAction.ConvertNext)
        assertEquals(InputPhase.SELECTING, f.session.engine.state.phase)
        f.changeScope(true, sources, notify = false)
        assertTrue(f.session.handleHardwareEnter())
        assertEquals("せんよう", f.text)
        assertEquals(InputPhase.READING, f.session.engine.state.phase)
        assertTrue(f.connection.editorActions.isEmpty())
        assertTrue(f.learned.isEmpty())
    }

    @Test fun `辞書更新の通知前に旧候補で押した編集キーは復元した読みとカーソルを変えない`() {
        val sources = { exclusive: Boolean -> listOf(source("scoped", "せんよう /専用語/", exclusive)) }
        val actions = listOf(BasicSkkAction.Backspace, BasicSkkAction.Delete, BasicSkkAction.Left,
            BasicSkkAction.Right, BasicSkkAction.Home, BasicSkkAction.End) +
            EditCommand.entries.map { BasicSkkAction.Edit(it) }
        for (action in actions) {
            val f = Fixture(systems = { sources(false) }, emacsEnabled = true)
            f.touch("せんよう", boundary = true)
            f.session.handle(BasicSkkAction.Left)
            assertEquals(3, f.session.engine.state.cursor)
            f.session.handle(BasicSkkAction.ConvertNext)
            assertEquals(InputPhase.SELECTING, f.session.engine.state.phase)
            f.changeScope(true, sources, notify = false)
            assertTrue(action.toString(), f.session.handle(action))
            f.drain()
            assertEquals(InputPhase.READING, f.session.engine.state.phase)
            assertEquals(action.toString(), "せんよう", f.text)
            assertEquals(action.toString(), 3, f.session.engine.state.cursor)
            assertNull(f.session.notice)
            assertEquals(0, f.connection.commits)
            assertEquals(0, f.connection.deletions)
            assertTrue(f.connection.editorActions.isEmpty())
            assertTrue(f.learned.isEmpty())
            assertTrue(f.history.isEmpty())
        }
    }

    @Test fun `入れ子の登録を戻るときは各階層の古い通常候補を読みへ戻す`() {
        val sources = { exclusive: Boolean -> listOf(source("scoped", "せんよう /専用語/\nりょう /利用語/", exclusive)) }
        val f = Fixture(systems = { sources(false) }, registration = true)
        for (reading in listOf("せんよう", "りょう")) {
            f.touch(reading, boundary = true)
            repeat(2) { f.session.handleTouch(BasicSkkAction.ConvertNext) }
        }
        assertEquals(2, f.session.view.registration?.depth)
        f.changeScope(true, sources)
        f.session.handleTouch(BasicSkkAction.CancelRegistrationFrame)
        assertEquals("りょう", f.session.view.registration?.innerComposing)
        assertNull(f.session.view.registration?.innerCandidate)
        f.session.handleTouch(BasicSkkAction.CancelRegistrationFrame)
        assertEquals("せんよう", f.text)
        assertNull(f.session.view.candidate)
        assertTrue(f.learned.isEmpty())
    }

    private fun source(id: String, entries: String, exclusive: Boolean = false) =
        SkkDictionarySource(id, 1, SkkDictionaryCodec.parseText(entries).entries, predictionOnly = exclusive)

    @Test fun `直接予測を切っていても直接入力のかなを末尾に残して組には登録しない`() {
        val f = Fixture(extraTerms = mapOf("あした" to "明日", "かいしゃ" to "会社"),
            touchOptions = PredictionOptions.EXTENDED.copy(direct = false))
        for ((reading, surface) in listOf("あした" to "明日", "かいしゃ" to "会社")) {
            if (surface == "会社") f.touch("は")
            f.touch(reading, boundary = true)
            f.drain()
            f.session.handleTouch(f.tap(surface))
        }
        assertEquals("明日は会社", f.text)
        assertEquals(listOf("明日", "会社"), f.history.map { it.first.surface })
        assertEquals(listOf(null, null), f.history.map { it.second })
        assertEquals(listOf(null, "明日は"), f.suffixes)
        assertEquals(listOf(true, false), f.openings)
    }

    @Test fun `直接予測で置き換えたかなは履歴の末尾に残さず句点の後は文頭を記録する`() {
        val f = Fixture(extraTerms = mapOf("はな" to "花", "そら" to "空"))
        f.touch("はな")
        f.drain()
        f.session.handleTouch(f.tap("花"))
        f.touch("。")
        f.touch("そら", boundary = true)
        f.drain()
        f.session.handleTouch(f.tap("空"))
        assertEquals("花。空", f.text)
        assertEquals(listOf("花", "。", "空"), f.history.map { it.first.surface })
        assertEquals(listOf(null, "花", null), f.history.map { it.second })
        assertEquals(listOf(null, "花", null), f.suffixes)
        assertEquals(listOf(true, false, true), f.openings)
    }

    @Test fun `カタカナ予測だけを有効にした場合は既存の q 履歴を変換候補に使う`() {
        val f = Fixture(touchOptions = PredictionOptions(katakana = true))
        f.touch("かれ", boundary = true)
        f.session.handleTouchSpaceOrConvert()
        f.session.handleTouchPrimary()
        f.storedHistory += PredictionHistoryEntry("れぷら", "レプラ", katakana = true)
        f.touch("れぷら", boundary = true)
        f.session.handleTouchSpaceOrConvert()
        val replay = checkNotNull(f.session.view.candidate).pageItems.single { it.committedText == "レプラ" }
        f.session.handleTouch(BasicSkkAction.SelectCandidate(replay.index, replay.candidate))
        assertEquals("試験候補レプラ", f.text)
        assertEquals("試験候補", f.learned.single().committedText)
        assertTrue(f.history.isEmpty())
    }

    @Test fun `カタカナ予測を切った q 確定は後続の学習履歴に含めない`() {
        val disabled = Fixture(touchOptions = PredictionOptions.EXTENDED.copy(katakana = false))
        disabled.touch("れぷら", boundary = true)
        disabled.session.handleTouch(BasicSkkAction.ConvertTouchReading(halfwidth = false))
        disabled.drain()
        assertEquals("レプラ", disabled.text)
        assertEquals(PredictionPhase.CONTINUATION, disabled.session.view.prediction?.phase)
        assertTrue(disabled.history.isEmpty())
        disabled.touch("かれ", boundary = true)
        disabled.session.handleTouchSpaceOrConvert()
        disabled.session.handleTouchPrimary()
        assertEquals("レプラ試験候補", disabled.text)
        assertEquals("試験候補", disabled.history.single().first.surface)
        assertNull(disabled.history.single().second)
        assertNull(disabled.suffixes.single())
        assertFalse(disabled.openings.single())
    }

    @Test fun `次の文字で暗黙に確定した通常候補は SKK 辞書だけに学習する`() {
        for (touchLiteral in listOf(false, true)) {
            val f = Fixture(extraTerms = mapOf("あした" to "明日", "はな" to "花", "そら" to "空"))
            f.touch("あした", boundary = true)
            f.session.handleTouchSpaceOrConvert()
            f.session.handleTouchPrimary()
            f.touch("はな", boundary = true)
            f.session.handleTouchSpaceOrConvert()
            if (touchLiteral) f.touch("あ") else f.session.handleTouchText("a")
            f.touch("そら", boundary = true)
            f.session.handleTouchSpaceOrConvert()
            f.session.handleTouchPrimary()
            assertEquals("明日花あ空", f.text)
            assertEquals(listOf("明日", "花", "空"), f.learned.map { it.committedText })
            assertEquals(listOf("明日", "空"), f.history.map { it.first.surface })
            assertEquals(listOf(null, null), f.history.map { it.second })
            assertEquals(listOf(null, "あ"), f.suffixes)
        }
    }

    @Test fun `物理キーで割り当てたモード操作による暗黙確定は予測履歴に保存しない`() {
        val commands = listOf(BasicSkkAction.ToggleKana, BasicSkkAction.Halfwidth, BasicSkkAction.StartReading,
            BasicSkkAction.StartAbbrev, BasicSkkAction.StartSuffix, BasicSkkAction.ToDirect, BasicSkkAction.ToFullwidth)
        for (command in commands) {
            val f = Fixture(extraTerms = mapOf("あした" to "明日", "はな" to "花", "そら" to "空"),
                physicalOptions = PredictionOptions.EXTENDED.copy(direct = false))
            val session = f.session
            session.handle(BasicSkkAction.Text("Ashita"))
            session.handle(BasicSkkAction.ConvertNext)
            session.handle(BasicSkkAction.Enter)
            session.handle(BasicSkkAction.Text("Hana"))
            session.handle(BasicSkkAction.ConvertNext)
            session.handle(command)
            session.handle(BasicSkkAction.Cancel)
            session.handle(BasicSkkAction.Kana)
            session.handle(BasicSkkAction.Text("Sora"))
            session.handle(BasicSkkAction.ConvertNext)
            session.handle(BasicSkkAction.Enter)

            assertEquals(command.toString(), "明日花空", f.text)
            assertEquals(command.toString(), listOf("明日", "花", "空"), f.learned.map { it.committedText })
            assertEquals(command.toString(), listOf("明日", "空"), f.history.map { it.first.surface })
            assertEquals(command.toString(), listOf(null, null), f.history.map { it.second })
            assertEquals(command.toString(), listOf(null, null), f.suffixes)
        }
    }

    @Test fun `物理入力で通常候補の暗黙確定に続く句点は履歴に残す`() {
        for (automaticConversion in listOf(false, true)) {
            val f = Fixture(extraTerms = mapOf("あした" to "明日", "はな" to "花", "そら" to "空"),
                physicalOptions = PredictionOptions.EXTENDED.copy(direct = false))
            f.session.handle(BasicSkkAction.Text("Ashita"))
            f.session.handle(BasicSkkAction.ConvertNext)
            f.session.handle(BasicSkkAction.Enter)
            f.session.handle(BasicSkkAction.Text("Hana"))
            if (automaticConversion) {
                f.session.handle(BasicSkkAction.Text("."))
                f.session.handle(BasicSkkAction.Text("a"))
            } else {
                f.session.handle(BasicSkkAction.ConvertNext)
                f.session.handle(BasicSkkAction.Text("."))
            }
            f.session.handle(BasicSkkAction.Text("Sora"))
            f.session.handle(BasicSkkAction.ConvertNext)
            f.session.handle(BasicSkkAction.Enter)
            assertEquals(if (automaticConversion) "明日花。あ空" else "明日花。空", f.text)
            assertEquals(listOf("明日", "花", "空"), f.learned.map { it.committedText })
            assertEquals(listOf("明日", "。", "空"), f.history.map { it.first.surface })
            assertEquals(listOf(null, null, null), f.history.map { it.second })
            assertEquals(listOf(null, null, if (automaticConversion) "あ" else null), f.suffixes)
            assertEquals(listOf(true, false, !automaticConversion), f.openings)
        }
    }

    @Test fun `履歴を有効にした入力方式へ切り替えても保存対象外の本文は文脈に使わない`() {
        val f = Fixture(extraTerms = mapOf("あした" to "明日", "かいしゃ" to "会社", "そら" to "空"),
            touchOptions = PredictionOptions.EXTENDED.copy(learning = false),
            physicalOptions = PredictionOptions.EXTENDED.copy(direct = false))
        f.touch("あした", boundary = true)
        f.session.handleTouchSpaceOrConvert()
        f.session.handleTouchPrimary()
        f.touch("か")
        assertEquals("明日か", f.text)
        assertTrue(f.history.isEmpty())

        for (key in listOf("ha", "Kaisha", "Sora")) {
            f.session.handle(BasicSkkAction.Text(key))
            if (key != "ha") {
                f.session.handle(BasicSkkAction.ConvertNext)
                f.session.handle(BasicSkkAction.Enter)
            }
        }
        assertEquals("明日かは会社空", f.text)
        assertEquals(listOf("会社", "空"), f.history.map { it.first.surface })
        assertEquals(listOf(null, "会社"), f.history.map { it.second })
        assertEquals(listOf("は", "は会社"), f.suffixes)
        assertEquals(listOf(false, false), f.openings)
    }

    @Test fun `拡張候補の漢字語を送りなしとして学習し送りの可能性がある語は登録しない`() {
        val f = Fixture()
        f.storedHistory += PredictionHistoryEntry("はな", "花")
        f.storedHistory += PredictionHistoryEntry("はしる", "走る")
        f.storedHistory += PredictionHistoryEntry("はる", "はる")
        for ((reading, surface) in listOf("はな" to "花", "はしる" to "走る", "はる" to "はる")) {
            f.touch(reading, boundary = true)
            f.drain()
            f.session.handleTouch(f.tap(surface))
        }
        assertEquals("花走るはる", f.text)
        assertEquals("はな", f.learned.single().query.readingKey)
        assertEquals(se.haya.skk.core.dictionary.SkkDictionarySection.OKURI_NASI, f.learned.single().candidate.entrySection)
        assertEquals(listOf("花", "走る", "はる"), f.history.map { it.first.surface })
    }

    @Test fun `普通の変換で確定したかなは SKK 辞書に学習する`() {
        val f = Fixture(extraTerms = mapOf("かれ" to "かれ"))
        f.touch("かれ", boundary = true)
        f.session.handleTouchSpaceOrConvert()
        f.session.handleTouchPrimary()
        assertEquals("かれ", f.learned.single().committedText)
        assertEquals("かれ", f.history.single().first.surface)
    }

    @Test fun `SKK 辞書由来の予測からかなの候補を確定したときも学習する`() {
        val f = Fixture(extraTerms = mapOf("かれ" to "かれ"))
        f.touch("かれ", boundary = true)
        f.drain()
        f.session.handleTouch(f.tap("かれ"))
        assertEquals("かれ", f.text)
        assertEquals("かれ", f.learned.single().candidate.text)
        assertEquals("かれ", f.history.single().first.surface)
    }

    @Test fun `確定を照合できない語を予測履歴や後続の文脈に使わない`() {
        val f = Fixture()
        f.touch("かれ", boundary = true)
        f.session.handleTouchSpaceOrConvert()
        f.connection.extract = false
        f.session.handleTouchPrimary()
        assertEquals("試験候補", f.text)
        assertTrue(f.history.isEmpty())
        f.connection.extract = true
        f.touch("かき", boundary = true)
        f.session.handleTouchSpaceOrConvert()
        f.session.handleTouchPrimary()
        assertEquals("試験別候補", f.history.single().first.surface)
        assertNull(f.history.single().second)
        assertNull(f.suffixes.single())
        assertFalse(f.openings.single())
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

    @Test fun `直入力の接続候補は確定済みのかなを残して追記し学習に末尾を渡す`() {
        val f = Fixture(initial = "元", pageSize = 4, extraTerms = mapOf("おと" to "音"))
        f.touch("おと", boundary = true)
        f.session.handleTouchSpaceOrConvert()
        f.session.handleTouchPrimary()
        f.drain()
        f.searched.clear()
        f.historyReads.clear()
        f.touch("がいいじゃ")
        f.drain()

        val prediction = checkNotNull(f.session.view.prediction)
        assertEquals(PredictionPhase.DIRECT, prediction.phase)
        assertTrue(f.searched.isNotEmpty())
        assertTrue(f.searched.none(String::isEmpty))
        assertTrue(f.historyReads.none { it.first.isEmpty() })
        val item = f.tapAcrossPages("ないですか")
        assertEquals(0, item.expectedCandidate?.replaceLength)
        val commits = f.connection.commits
        f.connection.refuseRegion = true
        assertTrue(f.session.handleTouch(item))
        assertEquals("元音がいいじゃないですか", f.text)
        assertEquals(commits + 1, f.connection.commits)
        assertEquals(0, f.connection.deletions)
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(f.connection.editable))
        assertEquals("ないですか", f.history.last().first.surface)
        assertNull(f.history.last().second)
        assertEquals("いじゃ", f.suffixes.last())

        for (typed in listOf("ま", "まし")) {
            val partial = Fixture(initial = "用意", pageSize = 16)
            partial.touch("ができ")
            typed.forEach { partial.touch(it.toString()) }
            partial.drain()
            val completion = partial.tap("ができました")
            assertEquals(typed.length + 3, completion.expectedCandidate?.replaceLength)
            assertTrue(partial.session.handleTouch(completion))
            assertEquals("用意ができました", partial.text)
        }
    }

    @Test fun `しの補完と確認の明示確定後の接続候補は最初のページから選べる`() {
        val direct = Fixture(pageSize = 4)
        direct.touch("し")
        direct.drain()
        val completion = direct.tap("しかし")
        assertEquals(1, completion.expectedCandidate?.replaceLength)
        assertTrue(direct.session.handleTouch(completion))
        assertEquals("しかし", direct.text)

        val continuation = Fixture(pageSize = 4, extraTerms = mapOf("かくにん" to "確認"))
        continuation.touch("かくにん", boundary = true)
        continuation.session.handleTouchSpaceOrConvert()
        val item = checkNotNull(continuation.session.view.candidate).pageItems.single()
        continuation.session.handleTouchCandidateRow(BasicSkkAction.SelectCandidate(item.index, item.candidate))
        continuation.drain()
        assertEquals(PredictionPhase.CONTINUATION, continuation.session.view.prediction?.phase)
        assertTrue(continuation.session.handleTouch(continuation.tap("して")))
        assertEquals("確認して", continuation.text)
    }

    @Test fun `直入力の追記候補は設定と表示後の入力欄の状態を確かめる`() {
        for (change in listOf<(Fixture) -> Unit>(
            { it.connection.editable.replace(0, 1, "さ") },
            { Selection.setSelection(it.connection.editable, 0) },
            { BaseInputConnection.setComposingSpans(it.connection.editable) },
            { it.connection.throwExtract = true },
            { it.session.handleTouchText("k") },
            { it.changeScope(false, { emptyList() }, notify = false) },
        )) {
            val f = Fixture()
            f.touch("いいじゃ")
            f.drain()
            val item = f.tapAcrossPages("ないですか")
            assertEquals(0, item.expectedCandidate?.replaceLength)
            change(f)
            val before = f.text
            val commits = f.connection.commits
            f.session.handleTouch(item)
            assertEquals(before, f.text)
            assertEquals(commits, f.connection.commits)
            assertTrue(f.history.isEmpty())
        }
        for (options in listOf(PredictionOptions.TRADITIONAL,
            PredictionOptions.EXTENDED.copy(context = false), PredictionOptions.EXTENDED.copy(continuation = false))) {
            val f = Fixture(touchOptions = options)
            f.touch("いいじゃ")
            f.drain()
            assertTrue(f.session.view.prediction?.items.orEmpty().none { it.replaceLength == 0 })
        }
    }

    @Test fun `10キーとQWERTYでできからできますとできましたを確定できる`() {
        for (qwerty in listOf(false, true)) {
            for (surface in listOf("できます", "できました")) {
                val f = Fixture(pageSize = 4, qwerty = qwerty)
                if (qwerty) {
                    listOf("d", "e", "k", "i").forEach(f.session::handleTouchText)
                } else {
                    f.touch("で")
                    f.touch("き")
                }
                f.drain()
                assertEquals("でき", f.text)
                val item = f.tapAcrossPages(surface)
                assertEquals(2, item.expectedCandidate?.replaceLength)
                assertTrue(f.session.handleTouch(item))
                assertEquals(surface, f.text)
            }
        }
    }

    @Test fun `語頭の未確定ローマ字から同梱辞書の候補を選ぶと一度だけ確定する`() {
        val f = Fixture(builtIn = true)
        f.session.handleTouchText("ky")
        f.drain()
        assertEquals("ky", f.text)
        assertEquals(InputPhase.IDLE, f.session.engine.state.phase)
        assertEquals(PredictionPhase.DIRECT, f.session.view.prediction?.phase)
        assertTrue(f.learned.isEmpty())
        assertTrue(f.history.isEmpty())
        val item = f.tap("京都")
        assertEquals(0, item.expectedCandidate?.replaceLength)
        val commits = f.connection.commits
        val composingWrites = f.connection.composingWrites
        assertTrue(f.session.handleTouch(item))
        assertEquals("京都", f.text)
        assertEquals(commits + 1, f.connection.commits)
        assertEquals(composingWrites, f.connection.composingWrites)
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(f.connection.editable))
        assertEquals("", f.session.engine.state.pendingRomaji)
        assertEquals("きょうと", f.learned.single().query.readingKey)
        assertEquals("京都", f.history.single().first.surface)
        assertEquals(listOf(true), f.openings)
    }

    @Test fun `あkの候補は確定済みのあを置換長に数え元の本文と未確定ローマ字を区別する`() {
        for (keys in listOf(listOf("ak"), listOf("a", "k"))) {
            val f = Fixture(initial = "元", extraTerms = mapOf("あか" to "赤"))
            keys.forEach(f.session::handleTouchText)
            f.drain()
            assertEquals("元あk", f.text)
            assertEquals(2, BaseInputConnection.getComposingSpanStart(f.connection.editable))
            val item = f.tap("赤")
            assertEquals(1, item.expectedCandidate?.replaceLength)
            assertTrue(f.session.handleTouch(item))
            assertEquals("元赤", f.text)
            assertEquals(listOf(null), f.suffixes)
            assertEquals(0, f.connection.deletions)
        }
    }

    @Test fun `物理キーで子音を重ねて確定した促音も直接予測の読みにつなげる`() {
        for (select in listOf(false, true)) {
            val f = Fixture(extraTerms = mapOf("あっか" to "悪化"), physicalOptions = PredictionOptions.EXTENDED)
            listOf("a", "k", "k").forEach { f.session.handle(BasicSkkAction.Text(it)) }
            f.drain()
            assertEquals("あっk", f.text)
            val item = f.tap("悪化")
            assertEquals(2, item.expectedCandidate?.replaceLength)
            if (select) {
                assertTrue(f.session.handle(item))
                assertEquals("悪化", f.text)
                assertEquals("あっか", f.learned.single().query.readingKey)
            } else {
                assertTrue(f.session.handle(BasicSkkAction.Text("a")))
                assertEquals("あっか", f.text)
                assertTrue(f.learned.isEmpty())
                assertTrue(f.history.isEmpty())
            }
        }
    }

    @Test fun `未確定ローマ字を消すと直接予測や接続予測に戻り入力を続けても暗黙に候補を選ばない`() {
        val f = Fixture(extraTerms = mapOf("あか" to "赤", "はな" to "花"))
        assertTrue(f.session.handleTouchText("a"))
        f.drain()
        val direct = f.session.view.prediction?.items
        assertTrue(direct.orEmpty().any { it.committedText == "赤" })
        f.session.handleTouchText("ky")
        f.drain()
        f.session.handleTouchBackspace()
        assertEquals("あk", f.text)
        f.session.handleTouchBackspace()
        f.drain()
        assertEquals("あ", f.text)
        assertEquals(direct, f.session.view.prediction?.items)
        f.session.handleTouchText("k")
        f.drain()
        val stale = f.tap("赤")
        f.session.handleTouchText("a")
        f.session.handleTouch(stale)
        assertEquals("あか", f.text)
        assertTrue(f.history.isEmpty())
        assertTrue(f.learned.isEmpty())

        val zero = Fixture(extraTerms = mapOf("はな" to "花"))
        zero.selectFlower()
        zero.drain()
        val before = checkNotNull(zero.session.view.prediction)
        assertEquals(PredictionPhase.CONTINUATION, before.phase)
        zero.session.handleTouchText("k")
        zero.drain()
        assertEquals(PredictionPhase.DIRECT, zero.session.view.prediction?.phase)
        zero.session.handleTouchBackspace()
        zero.drain()
        assertEquals("花", zero.text)
        assertEquals(PredictionPhase.CONTINUATION, zero.session.view.prediction?.phase)
        assertEquals(before.items, zero.session.view.prediction?.items)
        assertEquals(1, zero.history.size)
        zero.session.handleTouchText("k")
        zero.drain()
        val afterZero = zero.tap("試験候補")
        assertEquals(0, afterZero.expectedCandidate?.replaceLength)
        assertTrue(zero.session.handleTouch(afterZero))
        assertEquals("花試験候補", zero.text)
        assertEquals("花", zero.history.last().second)
    }

    @Test fun `物理Tabで未確定ローマ字の候補を選択しEnterや次の文字で確定できる`() {
        for (confirm in listOf(BasicSkkAction.Enter, BasicSkkAction.Kana, BasicSkkAction.Text("a"))) {
            val f = Fixture(extraTerms = mapOf("あか" to "赤"), physicalOptions = PredictionOptions.EXTENDED)
            f.session.handle(BasicSkkAction.Text("ak"))
            f.drain()
            assertEquals(PredictionPhase.DIRECT, f.session.view.prediction?.phase)
            assertTrue(f.session.view.prediction?.physical == true)
            assertNull(f.session.physicalPredictionSelectedIndex)
            f.session.handle(BasicSkkAction.CompleteForward)
            assertEquals(0, f.session.physicalPredictionSelectedIndex)
            f.session.handle(BasicSkkAction.Cancel)
            assertEquals("あk", f.text)
            assertNull(f.session.view.prediction)
            f.session.handle(BasicSkkAction.Backspace)
            f.session.handle(BasicSkkAction.Text("k"))
            f.drain()
            f.session.handle(BasicSkkAction.CompleteForward)
            if (confirm == BasicSkkAction.Enter) f.session.handleHardwareEnter() else f.session.handle(confirm)
            assertEquals(if (confirm is BasicSkkAction.Text) "赤あ" else "赤", f.text)
            assertEquals("赤", f.history.single().first.surface)
        }
    }

    @Test fun `物理Enterは終端出力のない残余でも選択済み予測候補を優先する`() {
        for (confirmOnly in listOf(false, true)) {
            val f = Fixture(extraTerms = mapOf("あか" to "赤"), physicalOptions = PredictionOptions.EXTENDED,
                editorAction = android.view.inputmethod.EditorInfo.IME_ACTION_SEND, confirmOnlyEnter = confirmOnly)
            f.session.handle(BasicSkkAction.Text("ak"))
            f.drain()
            assertTrue(f.session.hasComposition)
            assertFalse(f.session.touchPrimaryConfirmsComposition)
            f.session.handle(BasicSkkAction.CompleteForward)
            assertEquals(0, f.session.physicalPredictionSelectedIndex)
            assertTrue(f.session.handleHardwareEnter())
            assertEquals("赤", f.text)
            assertTrue(f.connection.editorActions.isEmpty())
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(f.connection.editable))
            assertEquals("赤", f.history.single().first.surface)
        }
    }

    @Test fun `未確定ローマ字の候補は確定部分や合成文字や選択位置が変わると置換しない`() {
        for (change in listOf<(Connection) -> Unit>(
            { it.editable.replace(0, 1, "い") },
            { it.editable.replace(1, 2, "x") },
            { Selection.setSelection(it.editable, 0) },
            { it.refuseRegion = true },
        )) {
            val f = Fixture(extraTerms = mapOf("あか" to "赤"))
            f.session.handleTouchText("ak")
            f.drain()
            val item = f.tap("赤")
            change(f.connection)
            val before = f.text
            val cursor = Selection.getSelectionStart(f.connection.editable)
            val commits = f.connection.commits
            assertFalse(f.session.handleTouch(item))
            assertEquals(before, f.text)
            assertEquals(cursor, Selection.getSelectionStart(f.connection.editable))
            assertEquals(commits, f.connection.commits)
            assertTrue(f.learned.isEmpty())
            assertTrue(f.history.isEmpty())
        }
    }

    @Test fun `保護欄や直接予測を切った入力では未確定ローマ字の候補を検索しない`() {
        for (f in listOf(Fixture(protected = true),
            Fixture(touchOptions = PredictionOptions.TRADITIONAL),
            Fixture(touchOptions = PredictionOptions.EXTENDED.copy(direct = false)))) {
            f.session.handleTouchText("k")
            f.drain()
            assertEquals("k", f.text)
            assertNull(f.session.view.prediction)
            assertTrue(f.searched.isEmpty())
            assertTrue(f.history.isEmpty())
            assertTrue(f.learned.isEmpty())
        }
    }

    @Test fun `従来のSKKの画面直接入力は連続打鍵しても拡張予測を検索しない`() {
        for (roman in listOf(true, false)) {
            val f = Fixture(touchOptions = PredictionOptions.TRADITIONAL)
            if (roman) {
                listOf("k", "a", "r", "e", "k", "a", "k", "i").forEach { key ->
                    f.session.handleTouchText(key)
                    f.drain()
                }
            } else {
                listOf("か", "れ", "か", "き").forEach { key ->
                    f.touch(key)
                    f.drain()
                }
            }
            assertEquals("かれかき", f.text)
            assertTrue(f.searched.isEmpty())
            assertTrue(f.historyReads.isEmpty())
            assertTrue(f.history.isEmpty())
            assertNull(f.session.view.prediction)
        }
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

    @Test fun `従来の物理読みは辞書だけを予測し画面のq確定は前方一致と完全一致から再現する`() {
        val f = Fixture()
        f.session.handle(BasicSkkAction.StartReading)
        f.session.handle(BasicSkkAction.Text("repura", interpretCommands = false))
        f.drain()
        assertEquals(listOf("試験正規"), f.session.view.prediction!!.items.map { it.committedText })
        assertTrue(f.historyReads.isEmpty())
        f.session.handle(BasicSkkAction.Text("q"))
        assertEquals("レプラ", f.text)
        assertTrue(f.history.isEmpty())

        f.touch("れぷら", boundary = true)
        f.session.handleTouch(BasicSkkAction.ConvertTouchReading(halfwidth = false))
        assertTrue(f.history.single().first.katakana)
        assertTrue(f.learned.isEmpty())

        f.touch("れ", boundary = true)
        f.drain()
        f.session.handleTouch(f.tap("レプラ"))
        assertEquals("レプラレプラレプラ", f.text)
        assertEquals("レプラ", f.history.last().second)
        assertTrue(f.learned.isEmpty())

        f.touch("れぷら", boundary = true)
        f.session.handleTouchSpaceOrConvert()
        val candidate = checkNotNull(f.session.view.candidate).pageItems.single { it.committedText == "レプラ" }
        f.session.handleTouch(BasicSkkAction.SelectCandidate(candidate.index, candidate.candidate))
        assertEquals("レプラレプラレプラレプラ", f.text)
        assertTrue(f.learned.isEmpty())

        f.session.handle(BasicSkkAction.StartReading)
        f.session.handle(BasicSkkAction.Text("repura", interpretCommands = false))
        f.drain()
        assertEquals(listOf("試験正規"), f.session.view.prediction!!.items.map { it.committedText })
        f.session.handle(BasicSkkAction.ConvertNext)
        assertFalse(f.session.view.candidate!!.pageItems.any { it.committedText == "レプラ" })
        f.session.handle(BasicSkkAction.Enter)
        assertEquals("レプラ", f.history.last().first.surface)
        assertEquals("試験正規", f.learned.single().committedText)
    }

    @Test fun `画面の q 確定は入力と学習が許可された場合だけ履歴に残る`() {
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

        for (disabled in listOf(Fixture(learningAllowed = false),
            Fixture(touchOptions = PredictionOptions.EXTENDED.copy(learning = false)))) {
            disabled.storedHistory += PredictionHistoryEntry("れぷら", "レプラ", katakana = true)
            disabled.touch("れぷら", boundary = true)
            disabled.drain()
            disabled.tap("レプラ")
            disabled.session.handleTouch(BasicSkkAction.ConvertTouchReading(halfwidth = false))
            assertEquals("レプラ", disabled.text)
            assertTrue(disabled.history.isEmpty())
            assertTrue(disabled.historyReads.any { it.first == "れぷら" })
        }
        val password = Fixture(protected = true, learningAllowed = false)
        password.storedHistory += PredictionHistoryEntry("かき", "カキ", katakana = true)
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

    @Test fun `辞書変更の通知前でも表示済みの予測を確定しない`() {
        val f = Fixture()
        f.touch("か", boundary = true)
        f.drain()
        val old = f.tap("試験候補")
        val text = f.text
        f.publication = Any()

        assertNull(f.session.view.prediction)
        assertTrue(f.session.handleTouch(old))
        assertEquals(text, f.text)
        assertTrue(f.learned.isEmpty())
        assertTrue(f.history.isEmpty())

        f.drain()
        assertEquals(listOf("か", "か"), f.searched)
        assertTrue(f.session.handleTouch(f.tap("試験候補")))
        assertEquals("試験候補", f.text)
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

    @Test fun `直接入力の予測を無効にしていると濁点を付けても予測を始めない`() {
        val f = Fixture(touchOptions = PredictionOptions.EXTENDED.copy(direct = false),
            extraTerms = mapOf("が" to "試験濁点"))
        f.touch("か")
        f.drain()
        assertNull(f.session.view.prediction)
        assertTrue(f.session.handleTouch(BasicSkkAction.CycleTouchKana))
        f.drain()
        assertEquals("が", f.text)
        assertNull(f.session.view.prediction)
        assertTrue(f.searched.isEmpty())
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
        f.session.handleTouch(BasicSkkAction.StartReading)
        f.session.handleTouch(BasicSkkAction.Text("renshuu", interpretCommands = false))
        f.session.handleTouch(BasicSkkAction.ToggleKana)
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

    @Test fun `画面で確定した花の後に接続候補を追記でき無視して次のかなも入力できる`() {
        val f = Fixture(learningAllowed = false)
        f.drain()
        assertNull(f.session.view.prediction)
        f.selectFlower()
        assertEquals("花", f.text)
        f.drain()
        assertEquals(PredictionPhase.CONTINUATION, f.session.view.prediction?.phase)
        assertNull(f.session.view.prediction?.fallbackText)
        f.session.handleTouch(f.tap("の"))
        assertEquals("花の", f.text)
        assertEquals(-1, BaseInputConnection.getComposingSpanStart(f.connection.editable))
        f.session.handleTouchText("a")
        f.drain()
        assertEquals("花のあ", f.text)
        assertTrue(f.historyReads.any { it.first.isEmpty() && it.second == "花" })
        assertTrue(f.history.isEmpty())
        assertTrue(f.searched.none(String::isEmpty))
    }

    @Test fun `予測の学習を切っても既存履歴を使い辞書候補は個人辞書へ学習する`() {
        val f = Fixture(touchOptions = PredictionOptions.EXTENDED.copy(learning = false))
        f.storedHistory += PredictionHistoryEntry("を", "を", "花", count = 100)
        f.selectFlower()
        f.drain()

        assertEquals("を", f.session.view.prediction!!.items.first().committedText)
        assertEquals("花", f.learned.single().committedText)
        f.session.handleTouch(f.tap("を"))
        assertTrue(f.history.isEmpty())
    }

    @Test fun `物理キーで学習を切って確定したカタカナは後続の画面入力の履歴に含めない`() {
        val f = Fixture(physicalOptions = PredictionOptions.EXTENDED.copy(learning = false))
        f.session.handle(BasicSkkAction.StartReading)
        f.session.handle(BasicSkkAction.Text("repura", interpretCommands = false))
        f.session.handle(BasicSkkAction.Text("q"))
        assertTrue(f.history.isEmpty())

        f.selectFlower()

        assertEquals("レプラ花", f.text)
        assertEquals(listOf("花" to null), f.history.map { it.first.surface to it.second })
        assertEquals(listOf<String?>(null), f.suffixes)
        assertEquals(listOf(false), f.openings)
    }

    @Test fun `直前の語との履歴は語彙候補を上げるが辞書にない語を候補として復活させない`() {
        val f = Fixture()
        f.storedHistory += PredictionHistoryEntry("を", "を", "花", count = 20, lastUsedSequence = 2)
        f.storedHistory += PredictionHistoryEntry("しけん", "辞書から消えた語", "花", count = 100, lastUsedSequence = 3)
        f.selectFlower()
        f.drain()
        val prediction = checkNotNull(f.session.view.prediction)
        assertEquals("を", prediction.items.first().committedText)
        assertFalse(prediction.items.any { it.committedText == "辞書から消えた語" })
        assertTrue(f.historyReads.any { it.first.isEmpty() && it.second == "花" })
        f.session.handleTouch(f.tap("を"))
        assertEquals("花を", f.text)
        assertEquals("花", f.history.last().second)
        f.drain()
        assertTrue(f.historyReads.any { it.first.isEmpty() && it.second == "を" })
        assertEquals("花", f.learned.single().committedText)
    }

    @Test fun `未知の文脈でも接続候補を表示し一度の履歴を順位に反映する`() {
        val surface = "𠮷𠮷𠮷"
        fun continuation(withHistory: Boolean): List<String> {
            val f = Fixture(extraTerms = mapOf("そざい" to surface))
            if (withHistory) {
                f.storedHistory += PredictionHistoryEntry("の", "の", surface, count = 1, lastUsedSequence = 2)
            }
            f.touch("そざい", boundary = true)
            f.drain()
            f.session.handleTouch(f.tap(surface))
            f.drain()
            val prediction = checkNotNull(f.session.view.prediction)
            assertEquals(PredictionPhase.CONTINUATION, prediction.phase)
            assertNull(prediction.fallbackText)
            assertTrue(f.historyReads.any { it.first.isEmpty() && it.second == surface })
            assertTrue(f.searched.none(String::isEmpty))
            assertEquals(surface, f.text)
            return prediction.items.map { it.committedText }
        }
        val withoutHistory = continuation(withHistory = false)
        assertTrue(withoutHistory.indexOf("の") > 0)
        assertEquals("の", continuation(withHistory = true).first())
    }

    @Test fun `既存の文末に入力欄を開いただけでは接続候補を表示しない`() {
        val f = Fixture(initial = "花。")
        f.drain()
        assertEquals("花。", f.text)
        assertNull(f.session.view.prediction)
        assertTrue(f.historyReads.isEmpty())
    }

    @Test fun `句点の確定後だけ文頭候補を表示し前の文の履歴を検索しない`() {
        val f = Fixture()
        f.selectFlower()
        f.drain()
        f.storedHistory += PredictionHistoryEntry("を", "を", "花", count = 100, lastUsedSequence = 10)
        f.historyReads.clear()
        f.touch("。")
        f.drain()
        val opening = checkNotNull(f.session.view.prediction)
        assertEquals(PredictionPhase.CONTINUATION, opening.phase)
        assertEquals("花。", f.text)
        assertTrue(f.historyReads.isEmpty())
        assertTrue(opening.items.any { it.committedText == "そして" })

        val withoutPreviousSentence = Fixture()
        withoutPreviousSentence.touch("。")
        withoutPreviousSentence.drain()
        assertEquals(opening.items, withoutPreviousSentence.session.view.prediction?.items)

        f.session.handleTouch(f.tap("そして"))
        f.drain()
        assertEquals(PredictionPhase.CONTINUATION, f.session.view.prediction?.phase)
        f.session.handleTouch(f.tap("、"))
        assertEquals("花。そして、", f.text)

        val composing = Fixture()
        composing.touch("はな", boundary = true)
        composing.touch("。")
        composing.drain()
        assertFalse(composing.session.view.prediction?.phase == PredictionPhase.CONTINUATION)
    }

    @Test fun `候補を無視した空白・改行・モード変更は通常どおり入力する`() {
        for (key in listOf("space", "enter", "mode")) {
            val f = Fixture()
            f.selectFlower()
            f.drain()
            assertEquals(PredictionPhase.CONTINUATION, f.session.view.prediction?.phase)
            when (key) {
                "space" -> {
                    f.session.handleTouchSpaceOrConvert()
                    assertEquals("花 ", f.text)
                }
                "enter" -> {
                    f.session.handleTouchPrimary()
                    assertEquals("花\n", f.text)
                }
                else -> {
                    f.session.handleTouchSetInputMode(InputMode.DIRECT)
                    f.session.handleTouchText("x")
                    assertEquals("花x", f.text)
                }
            }
            assertNull(f.session.view.prediction)
        }
    }

    @Test fun `接続候補の取得中に物理入力があれば古い候補を配送しない`() {
        val f = Fixture()
        f.selectFlower()
        assertEquals(PredictionSearchFailure.PENDING, f.session.view.prediction?.failure)
        f.session.handle(BasicSkkAction.Text("a"))
        f.drain()
        assertEquals("花あ", f.text)
        assertNull(f.session.view.prediction)
        assertTrue(f.historyReads.none { it.first.isEmpty() })
    }

    @Test fun `変更された本文や他の合成範囲へ接続候補を追記せず拒否時も学習しない`() {
        for (case in listOf("text", "cursor", "span", "snapshot", "commit")) {
            val f = Fixture()
            f.selectFlower()
            f.drain()
            val tap = f.tap("の")
            when (case) {
                "text" -> f.connection.editable.replace(0, 1, "空")
                "cursor" -> Selection.setSelection(f.connection.editable, 0)
                "span" -> f.connection.setComposingRegion(0, 1)
                "snapshot" -> f.connection.extract = false
                "commit" -> f.connection.refuseCommit = true
            }
            f.session.handleTouch(tap)
            assertEquals(if (case == "text") "空" else "花", f.text)
            assertEquals(1, f.history.size)
            assertEquals(0, f.connection.deletions)
        }
    }

    @Test fun `文頭候補の17件目以降をページ移動で選び句点の後へ追記する`() {
        val f = Fixture(pageSize = 8)
        f.touch("。")
        f.drain()
        repeat(2) {
            f.session.handleTouch(BasicSkkAction.NextCandidatePage)
            f.drain()
        }
        val page = checkNotNull(f.session.view.prediction)
        assertEquals(16, page.pageStart)
        val candidate = page.items[page.pageStart].committedText
        f.session.handleTouch(f.tap(candidate))
        assertEquals("。" + candidate, f.text)
    }

    @Test fun `画面のにから未学習の日本を先頭4件以内に二本を16件以内に表示する`() {
        val f = Fixture(pageSize = 16, builtIn = true)
        f.session.handleTouchText("N")
        f.session.handleTouchText("i")
        f.drain()
        val japan = f.tap("日本")
        val two = f.tap("二本")
        assertTrue(japan.index < 4)
        assertTrue(two.index in (japan.index + 1) until 16)
        assertFalse(japan.expectedCandidate!!.candidate.predictionOnly)
        assertFalse(two.expectedCandidate!!.candidate.predictionOnly)
    }

    @Test fun `物理キーの前方一致は画面表示中だけ辞書順位を表示し動的補完と重ねない`() {
        val f = Fixture(builtIn = true, dynamicCompletion = true)
        f.session.handle(BasicSkkAction.Text("Ni"))
        f.drain()
        assertEquals(listOf("日本", "二本"), f.session.view.prediction!!.items.map { it.committedText })
        assertTrue(f.historyReads.isEmpty())
        assertTrue(f.completed.isEmpty())

        f.session.setTouchCandidatePresentation(false)
        f.session.handle(BasicSkkAction.Cancel)
        f.completed.clear()
        f.session.handle(BasicSkkAction.Text("Ni"))
        f.drain()
        assertNull(f.session.view.prediction)
        assertEquals(listOf("に"), f.completed)
    }

    @Test fun `物理候補を選ぶ前の文字とSpaceは元の読みを扱い選択後の大文字は次の読みを始める`() {
        val f = Fixture(physicalOptions = PredictionOptions.EXTENDED.copy(vocabulary = false))
        val session = f.session
        session.setTouchCandidatePresentation(false)
        session.handle(BasicSkkAction.Text("Ka"))
        f.drain()
        assertTrue(session.view.prediction!!.physical)
        assertNull(session.physicalPredictionSelectedIndex)
        session.handle(BasicSkkAction.Text("re"))
        f.drain()
        assertEquals("かれ", f.text)

        session.handle(BasicSkkAction.CompleteBackward)
        assertEquals(session.view.prediction!!.pageSize - 1, session.physicalPredictionSelectedIndex)
        session.handle(BasicSkkAction.Cancel)
        assertEquals("かれ", f.text)
        assertEquals(InputPhase.READING, session.engine.state.phase)
        assertNull(session.view.prediction)
        session.handle(BasicSkkAction.ConvertNext)
        assertEquals("試験候補", session.view.candidate?.committedText)
        session.handle(BasicSkkAction.Cancel)
        f.drain()
        session.handle(BasicSkkAction.CompleteForward)
        session.handle(BasicSkkAction.Text("A", interpretCommands = false))
        assertEquals("試験候補あ", f.text)
        assertEquals(InputPhase.READING, session.engine.state.phase)
        assertEquals("あ", session.displayedComposition)
        assertEquals(1, f.learned.size)
        assertEquals("試験候補", f.history.single().first.surface)
    }

    @Test fun `物理候補のEnterとCtrlJは確定のみ行い入力欄の変更後に直接入力を置換しない`() {
        for (enter in listOf(true, false)) {
            val f = Fixture(physicalOptions = PredictionOptions.EXTENDED.copy(vocabulary = false))
            val session = f.session
            session.setTouchCandidatePresentation(false)
            session.handle(BasicSkkAction.Text("Kare"))
            f.drain()
            session.handle(BasicSkkAction.CompleteForward)
            assertEquals(0, session.physicalPredictionSelectedIndex)
            if (enter) session.handleHardwareEnter() else session.handle(BasicSkkAction.Kana)
            assertEquals("試験候補", f.text)
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(f.connection.editable))
        }
        val f = Fixture(physicalOptions = PredictionOptions.EXTENDED.copy(vocabulary = false))
        f.session.setTouchCandidatePresentation(false)
        f.session.handle(BasicSkkAction.Text("kare"))
        f.drain()
        assertEquals(PredictionPhase.DIRECT, f.session.view.prediction?.phase)
        f.session.handle(BasicSkkAction.CompleteForward)
        f.connection.editable.replace(0, 1, "さ")
        f.session.handleHardwareEnter()
        assertEquals("され", f.text)
        assertTrue(f.learned.isEmpty())
        assertTrue(f.history.isEmpty())
    }

    @Test fun `物理設定は画面候補の表示に左右されず入力方式を切り替えると選択を破棄する`() {
        val f = Fixture(touchOptions = PredictionOptions.TRADITIONAL,
            physicalOptions = PredictionOptions.EXTENDED.copy(vocabulary = false))
        f.session.handle(BasicSkkAction.Text("Kare"))
        f.drain()
        assertTrue(f.session.view.prediction!!.physical)
        f.session.handle(BasicSkkAction.CompleteForward)
        f.session.handleTouchText("a")
        f.drain()
        assertEquals("かれあ", f.text)
        assertEquals(PredictionOptions.TRADITIONAL, f.session.activePredictionOptions)
        assertNull(f.session.physicalPredictionSelectedIndex)
        assertFalse(f.session.view.prediction!!.physical)
        assertTrue(f.history.isEmpty())
    }

    @Test fun `画面の候補矢印は物理予測の同じ一覧を送り読みと設定を保つ`() {
        val physical = PredictionOptions.EXTENDED.copy(vocabulary = false)
        val f = Fixture(touchOptions = PredictionOptions.TRADITIONAL, physicalOptions = physical, pageSize = 2,
            extraTerms = mapOf("かさ" to "試験第三候補", "かめ" to "試験第四候補"))
        val session = f.session
        session.handle(BasicSkkAction.Text("Ka"))
        f.drain()
        val first = checkNotNull(session.view.prediction)
        assertTrue(first.physical)
        assertTrue(first.canNextPage)
        session.handle(BasicSkkAction.CompleteForward)
        assertEquals(0, session.physicalPredictionSelectedIndex)
        val writes = f.connection.composingWrites

        assertTrue(session.handleTouch(BasicSkkAction.NextCandidatePage))
        f.drain()
        val second = checkNotNull(session.view.prediction)
        assertEquals(first.pageSize, second.pageStart)
        assertEquals(first.items, second.items)
        assertTrue(second.physical)
        assertNull(session.physicalPredictionSelectedIndex)
        assertTrue(session.handleTouch(BasicSkkAction.PreviousCandidatePage))
        assertEquals(0, session.view.prediction?.pageStart)
        assertEquals(physical, session.activePredictionOptions)
        assertEquals("か", f.text)
        assertEquals(writes, f.connection.composingWrites)
    }

    @Test fun `通常変換からは候補行のタップだけが接続予測を始める`() {
        for (operation in listOf("row", "primary", "implicit", "mode")) {
            val f = Fixture(extraTerms = mapOf("はな" to "花"))
            f.touch("はな", boundary = true)
            f.session.handleTouchSpaceOrConvert()
            val item = checkNotNull(f.session.view.candidate).pageItems.single()
            when (operation) {
                "row" -> f.session.handleTouchCandidateRow(BasicSkkAction.SelectCandidate(item.index, item.candidate))
                "primary" -> f.session.handleTouchPrimary()
                "implicit" -> f.session.handleTouchText("a")
                else -> f.session.handleTouchSetInputMode(InputMode.DIRECT)
            }
            f.drain()
            assertEquals(if (operation == "implicit") "花あ" else "花", f.text)
            assertEquals(operation == "row", f.session.view.prediction?.phase == PredictionPhase.CONTINUATION)
            assertEquals(operation == "row", f.historyReads.any { it.first.isEmpty() })
            assertEquals("花", f.learned.single().committedText)
            assertEquals(if (operation == "row" || operation == "primary") listOf("花") else emptyList(),
                f.history.map { it.first.surface })
        }
    }

    @Test fun `句点キーでもローマ字規則で普通の語を確定したときは接続予測を出さない`() {
        val custom = Fixture(romanRules = RomanRuleSet.compile(listOf(RomajiRule(".", "花"))))
        custom.session.handleTouchText(".")
        custom.drain()
        assertEquals("花", custom.text)
        assertNull(custom.session.view.prediction)

        val punctuation = Fixture()
        punctuation.session.handleTouchText("n")
        punctuation.session.handleTouchText(".")
        punctuation.drain()
        assertEquals("ん。", punctuation.text)
        assertEquals(PredictionPhase.CONTINUATION, punctuation.session.view.prediction?.phase)
    }

    @Test fun `直前の一語を変えず文脈の末尾だけが変わった場合も古い接続候補は確定しない`() {
        val f = Fixture()
        f.touch("。")
        f.drain()
        f.session.handleTouch(f.tap("そして"))
        f.drain()
        f.session.handleTouch(f.tap("、"))
        f.drain()
        val first = f.session.view.prediction!!.items.first()
        val tap = f.tap(first.committedText)
        val history = f.history.toList()
        val caret = Selection.getSelectionStart(f.connection.editable)
        f.connection.editable.replace(caret - 2, caret - 1, "の")
        assertEquals(caret, Selection.getSelectionStart(f.connection.editable))
        f.session.handleTouch(tap)
        assertEquals("。そしの、", f.text)
        assertNull(f.session.view.prediction)
        assertEquals(history, f.history)
    }

    @Test fun `登録内の辞書予測と読み候補は入力先を書き換えず現在の登録本文へ入る`() {
        for (fallback in listOf(false, true)) {
            val f = Fixture(initial = "前", registration = true)
            f.touch("みとうろく", boundary = true)
            f.session.handleTouchSpaceOrConvert()
            assertEquals("", f.session.view.registration?.body)
            val expectedBody = if (fallback) "ぬねぬね" else "試験別候補"
            f.touch(if (fallback) expectedBody else "かき", boundary = true)
            f.drain()
            val prediction = checkNotNull(f.session.view.prediction)
            val action = if (fallback) {
                assertEquals(expectedBody, prediction.fallbackText)
                BasicSkkAction.CommitPrediction(0, expectedView = prediction)
            } else f.tap(expectedBody)
            val editorText = f.text
            val editorSelection = Selection.getSelectionStart(f.connection.editable)
            val writes = f.connection.composingWrites
            val commits = f.connection.commits
            val checkpoint = checkNotNull(f.session.configurationCheckpoint())

            assertTrue(f.session.handleTouch(action))

            assertEquals(expectedBody, f.session.view.registration?.body)
            assertNull(f.session.view.registration?.innerComposing)
            assertEquals(editorText, f.text)
            assertEquals(editorSelection, Selection.getSelectionStart(f.connection.editable))
            assertEquals(writes, f.connection.composingWrites)
            assertEquals(commits, f.connection.commits)
            assertSame(checkpoint, f.session.configurationCheckpoint())
            assertTrue(f.learned.isEmpty())
            assertTrue(f.history.isEmpty())
            f.session.handleTouch(action)
            assertEquals(expectedBody, f.session.view.registration?.body)
        }
    }
}
