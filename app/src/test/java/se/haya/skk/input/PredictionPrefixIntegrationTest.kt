package se.haya.skk.input

import android.content.Context
import android.text.Selection
import android.view.View
import android.view.inputmethod.BaseInputConnection
import java.util.UUID
import java.util.concurrent.Executor
import se.haya.skk.core.BasicSkkAction
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.BasicSkkEngine
import se.haya.skk.core.CompletionQuery
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionCandidate
import se.haya.skk.core.PredictionCancellation
import se.haya.skk.core.TouchCandidatePageMeasurement
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionOptions
import se.haya.skk.core.predictionCandidateRetainedChars
import se.haya.skk.core.PredictionSearchFailure
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryDocument
import se.haya.skk.core.dictionary.SkkDictionaryEncoding
import se.haya.skk.core.dictionary.SkkDictionaryEntry
import se.haya.skk.dictionary.SQLiteDictionaryRepository
import se.haya.skk.dictionary.DictionaryManager
import se.haya.skk.dictionary.SQLiteSkkDictionary
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PredictionPrefixIntegrationTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val databases = mutableListOf<String>()
    private val direct = Executor { it.run() }

    @After fun removeDatabases() {
        databases.forEach(context::deleteDatabase)
    }

    private class QueueExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        val size: Int get() = tasks.size
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun runNext() { tasks.removeFirst().run() }
        fun runAll() { while (tasks.isNotEmpty()) runNext() }
    }

    @Test fun `子音の展開先の一つがSQLiteの上限を超えても別の読みの候補を表示する`() {
        val name = "prediction-consonant-" + UUID.randomUUID() + ".db"
        databases += name
        SQLiteDictionaryRepository(context, name).use { repository ->
            // 同じ読みの全候補を解決するため、取得件数を16件に減らしても上限を超えます。
            val large = List(32) { SkkDictionaryCandidate("長".repeat(420) + it) }
            val entries = listOf("あか", "か", "な").map { SkkDictionaryEntry(it, large) } +
                mapOf("あき" to "秋", "き" to "木", "に" to "二").map { (reading, surface) ->
                    SkkDictionaryEntry(reading, listOf(SkkDictionaryCandidate(surface)))
                }
            repository.importSystem("system", "試験辞書", SkkDictionaryDocument(entries, SkkDictionaryEncoding.UTF8))
            val dictionary = SQLiteSkkDictionary(repository, repository.loadMetadata(), emptyList())
            for ((keys, expected) in mapOf("ak" to "秋", "k" to "木", "n" to "二")) {
                val connection = BaseInputConnection(View(context), true)
                Selection.setSelection(connection.editable, 0)
                val session = EditorSession(1, connection, false, true, 0, 0, dictionary,
                    screenPredictionEnabled = true, dictionaryExecutor = direct, callbackExecutor = direct,
                    touchPredictionOptions = PredictionOptions(direct = true))
                session.setTouchCandidatePresentation(true)
                keys.forEach { session.handleTouchText(it.toString()) }
                val page = checkNotNull(session.view.prediction)
                assertEquals(keys, null, page.failure)
                assertTrue(keys, page.items.any { it.committedText == expected && it.replaceLength == keys.length - 1 })
                session.close()
            }
        }
    }

    @Test fun `辞書管理器を通す直接予測で候補ごとの使用順再取得が遅延読込の上限を使い切らない`() {
        val name = "prediction-usage-" + UUID.randomUUID() + ".db"
        databases += name
        val repository = SQLiteDictionaryRepository(context, name)
        DictionaryManager(repository, direct, direct).use { manager ->
            // 5通りの読みで計320候補。候補ごとに再照会すると遅延読込の上限256回を超えます。
            val entries = listOf("あか", "あき", "あく", "あけ", "あこ", "か", "き", "く", "け", "こ",
                "な", "に", "ぬ", "ね", "の").map { reading ->
                SkkDictionaryEntry(reading, List(64) { SkkDictionaryCandidate("候補$reading$it") })
            }
            repository.importSystem("system", "試験辞書", SkkDictionaryDocument(entries, SkkDictionaryEncoding.UTF8))
            manager.loadAsync()
            for (keys in listOf("ak", "k", "n")) {
                val connection = BaseInputConnection(View(context), true)
                Selection.setSelection(connection.editable, 0)
                val session = EditorSession(1, connection, false, true, 0, 0, manager,
                    screenPredictionEnabled = true, dictionaryExecutor = direct, callbackExecutor = direct,
                    touchPredictionOptions = PredictionOptions(direct = true))
                session.setTouchCandidatePresentation(true)
                keys.forEach { session.handleTouchText(it.toString()) }
                val page = checkNotNull(session.view.prediction)
                assertEquals(keys, null, page.failure)
                assertTrue(keys, page.items.isNotEmpty())
                assertTrue(keys, page.items.all { it.replaceLength == keys.length - 1 })
                session.close()
            }
        }
    }

    private fun syntheticPredictions(query: PredictionQuery) = PredictionSearchResult.Ready(
        List(query.limit) { index ->
            val text = "${query.prefix}候補$index"
            PredictionCandidate(DictionaryCandidate(text), text,
                PredictionHistoryTarget(query.prefix, text, null, text), candidateOrder = index)
        },
        hasMore = true,
    )

    @Test fun `取り込んだ長い候補で全範囲が上限に達しても確定できた最初の16件を保持する`() {
        val name = "prediction-bounded-screen-" + UUID.randomUUID() + ".db"
        databases += name
        SQLiteDictionaryRepository(context, name).use { repository ->
            val short = List(17) { "短い候補" + it }
            val long = List(40) { "長".repeat(510) + it.toString().padStart(2, '0') }
            val entries = (short + long).mapIndexed { index, surface ->
                SkkDictionaryEntry("ぬめ" + index.toString().padStart(2, '0'), listOf(SkkDictionaryCandidate(surface)))
            }
            repository.importSystem("system", "試験辞書", SkkDictionaryDocument(entries, SkkDictionaryEncoding.UTF8))
            val revision = repository.dictionaryRevision()
            assertEquals(PredictionSearchResult.Indeterminate(PredictionSearchFailure.RESULT_LIMIT),
                repository.predict(PredictionQuery("ぬめ"), revision))

            for (fitsInitial in listOf(true, false)) {
                val background = QueueExecutor()
                val callbacks = QueueExecutor()
                val searched = mutableListOf<Int>()
                val dictionary = object : BasicSkkDictionary {
                    override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                    override fun predict(query: PredictionQuery): PredictionSearchResult {
                        searched += query.limit
                        val bounded = if (fitsInitial) query else query.copy(totalResultCharsLimit = 600)
                        return repository.predict(bounded, revision)
                    }
                }
                val connection = BaseInputConnection(View(context), true)
                Selection.setSelection(connection.editable, 0)
                val session = EditorSession(1, connection, false, true, 0, 0, dictionary, screenPredictionEnabled = true,
                    dictionaryExecutor = background, callbackExecutor = callbacks, candidatePageSizeProvider = { 8 })
                session.setTouchCandidatePresentation(true)
                session.handleTouch(BasicSkkAction.TouchText("ぬめ", boundary = true))
                assertEquals(PredictionSearchFailure.PENDING, session.view.prediction?.failure)
                background.runAll()
                callbacks.runAll()

                assertEquals(listOf(64, 16), searched)
                val page = checkNotNull(session.view.prediction)
                assertEquals(null, page.fallbackText)
                if (fitsInitial) {
                    assertEquals(null, page.failure)
                    assertEquals(short.take(16), page.items.map { it.committedText })
                    assertEquals(8, page.pageSize)
                    assertTrue(page.canNextPage)
                    session.handleTouch(BasicSkkAction.NextCandidatePage)
                    val next = checkNotNull(session.view.prediction)
                    assertEquals(8, next.pageStart)
                    assertEquals(page.items, next.items)
                    assertEquals(false, next.canNextPage)
                    session.handleTouch(BasicSkkAction.PreviousCandidatePage)
                    assertEquals(page.items, session.view.prediction?.items)
                    assertEquals(0, session.view.prediction?.pageStart)
                } else {
                    assertEquals(PredictionSearchFailure.RESULT_LIMIT, page.failure)
                    assertTrue(page.items.isEmpty())
                    assertEquals(false, page.canNextPage)
                }
                assertEquals(0, background.size)
                assertEquals("ぬめ", connection.editable.toString())
                assertEquals(listOf(64, 16), searched)
                session.close()
            }
        }
    }

    @Test fun `最初の16件を公開してから必要な追加検索を予約し同じ検索で次ページへ進む`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val searched = mutableListOf<Int>()
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.limit
                return syntheticPredictions(query)
            }
        }
        val connection = BaseInputConnection(View(context), true)
        Selection.setSelection(connection.editable, 0)
        val session = EditorSession(1, connection, false, true, 0, 0, delegate,
            dictionaryExecutor = background, callbackExecutor = callbacks,
            touchCandidatePageCapacityProvider = { items, start, _, _ ->
                val remaining = items.size - start
                TouchCandidatePageMeasurement(minOf(20, remaining), 20 > remaining)
            })
        session.setTouchCandidatePresentation(true)
        session.handleTouch(BasicSkkAction.TouchText("か", boundary = true))
        assertEquals("か", connection.editable.toString())
        assertTrue(searched.isEmpty())
        assertEquals(1, background.size)
        background.runNext()
        callbacks.runNext()
        assertEquals(listOf(16), searched)
        assertEquals(16, session.view.prediction!!.pageSize)
        assertEquals(0, background.size)

        callbacks.runNext()
        assertEquals(1, background.size)
        session.handleTouch(BasicSkkAction.NextCandidatePage)
        assertTrue(session.view.prediction!!.loadingMore)
        assertEquals(0, session.view.prediction!!.pageStart)
        assertEquals(16, session.view.prediction!!.pageSize)
        assertEquals(1, background.size)
        background.runNext()
        callbacks.runNext()
        assertEquals(listOf(16, 32), searched)
        assertEquals(0, session.view.prediction!!.pageStart)
        assertEquals(1, background.size)
        background.runNext()
        callbacks.runAll()
        assertEquals(listOf(16, 32, 48), searched)
        assertEquals(16, session.view.prediction!!.pageStart)
        assertEquals(20, session.view.prediction!!.pageSize)
        session.handleTouch(BasicSkkAction.PreviousCandidatePage)
        assertEquals(0, session.view.prediction!!.pageStart)
        assertEquals(16, session.view.prediction!!.pageSize)
        assertEquals(0, background.size)
        session.close()
    }

    @Test fun `追加範囲がキャッシュにあっても最初の16件を先に通知する`() {
        val searched = mutableListOf<Int>()
        val published = mutableListOf<Int>()
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.limit
                return syntheticPredictions(query)
            }
        }
        val connection = BaseInputConnection(View(context), true)
        Selection.setSelection(connection.editable, 0)
        lateinit var session: EditorSession
        session = EditorSession(1, connection, false, true, 0, 0, delegate,
            onStateChanged = { session.view.prediction?.let { published += it.pageSize } },
            dictionaryExecutor = direct, callbackExecutor = direct, candidatePageSizeProvider = { 20 })
        session.setTouchCandidatePresentation(true)
        session.handleTouch(BasicSkkAction.TouchText("か", boundary = true))
        assertEquals(listOf(16, 20), published)
        assertEquals(listOf(16, 32), searched)

        session.handleTouch(BasicSkkAction.Cancel)
        published.clear()
        session.handleTouch(BasicSkkAction.TouchText("か", boundary = true))
        assertEquals(listOf(16, 20), published)
        assertEquals(listOf(16, 32), searched)
        session.close()
    }

    @Test fun `補完を開始すると予約済みの追加取得を破棄し巡回と取消でも現在の読みを予測する`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val searched = mutableListOf<Pair<String, Int>>()
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun complete(query: CompletionQuery) = listOf("かな", "かに")
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.prefix to query.limit
                val ranked = syntheticPredictions(query)
                return if (query.prefix == "か") ranked else ranked.copy(items = ranked.items.take(1), hasMore = false)
            }
        }
        val connection = BaseInputConnection(View(context), true)
        Selection.setSelection(connection.editable, 0)
        val session = EditorSession(1, connection, false, true, 0, 0, delegate,
            dictionaryExecutor = background, callbackExecutor = callbacks, candidatePageSizeProvider = { 20 })
        session.setTouchCandidatePresentation(true)
        val startReading = BasicSkkAction.TouchText("か", boundary = true)
        session.handleTouch(startReading)
        repeat(2) {
            background.runAll()
            callbacks.runAll()
        }
        assertEquals(20, session.view.prediction!!.pageSize)
        assertEquals(listOf("か" to 16, "か" to 32), searched)
        session.handleTouch(BasicSkkAction.Cancel)
        session.handleTouch(startReading)
        assertEquals(16, session.view.prediction!!.pageSize)
        assertEquals(1, callbacks.size)
        assertEquals(0, background.size)

        session.handle(BasicSkkAction.CompleteBackward)
        assertEquals("かな", connection.editable.toString())
        assertEquals(PredictionSearchFailure.PENDING, session.view.prediction!!.failure)
        assertTrue(session.view.prediction!!.items.isEmpty())
        callbacks.runAll()
        background.runAll()
        callbacks.runAll()
        assertEquals("かな候補0", session.view.prediction!!.items.single().committedText)
        assertEquals("これより前の補完候補はありません", session.notice)

        session.handle(BasicSkkAction.CompleteForward)
        background.runAll()
        callbacks.runAll()
        assertEquals("かに候補0", session.view.prediction!!.items.single().committedText)
        assertEquals(null, session.notice)
        session.handle(BasicSkkAction.CompleteBackward)
        assertEquals("かな候補0", session.view.prediction!!.items.single().committedText)
        session.handle(BasicSkkAction.Cancel)
        assertEquals("か", connection.editable.toString())
        assertEquals(16, session.view.prediction!!.pageSize)
        assertTrue(session.view.prediction!!.items.all { it.historyTarget.readingKey == "か" })
        assertEquals(listOf("か" to 16, "か" to 32, "かな" to 16, "かに" to 16), searched)
        session.close()
    }

    @Test fun `補完の辞書待ちでは旧読みの追加検索もキャッシュ済みの追加表示も行わない`() {
        for (warm in listOf(false, true)) {
            checkDeferredCompletion(warm, failLoad = false)
        }
    }

    @Test fun `補完の辞書検索が失敗すると元の読みの追加取得を再開する`() {
        checkDeferredCompletion(warm = false, failLoad = true)
    }

    @Test fun `追加取得を予約した後に補完の読込が失敗または拒否されても既存候補から再開する`() {
        for (reject in listOf(false, true)) {
            val background = QueueExecutor()
            val callbacks = QueueExecutor()
            val searched = mutableListOf<Int>()
            val delegate = object : BasicSkkDictionary {
                override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                override fun complete(query: CompletionQuery): List<String> =
                    throw DeferredDictionaryReadException { error("辞書を読み込めません") }
                override fun predict(query: PredictionQuery): PredictionSearchResult {
                    searched += query.limit
                    return syntheticPredictions(query)
                }
            }
            var rejectNext = false
            val executor = Executor { task ->
                if (rejectNext) {
                    rejectNext = false
                    throw java.util.concurrent.RejectedExecutionException()
                }
                background.execute(task)
            }
            val connection = BaseInputConnection(View(context), true)
            Selection.setSelection(connection.editable, 0)
            val session = EditorSession(1, connection, false, true, 0, 0, delegate,
                dictionaryExecutor = executor, callbackExecutor = callbacks, candidatePageSizeProvider = { 20 })
            session.setTouchCandidatePresentation(true)
            session.handleTouch(BasicSkkAction.TouchText("か", boundary = true))
            background.runNext()
            callbacks.runAll()
            val published = session.view.prediction!!.items
            assertEquals(16, published.size)
            assertEquals(1, background.size)

            rejectNext = reject
            session.handle(BasicSkkAction.CompleteForward)
            if (!reject) {
                assertTrue(session.dictionaryReadPending)
                background.runAll()
                assertEquals(listOf(16), searched)
                callbacks.runAll()
            }
            assertEquals(published, session.view.prediction!!.items)
            background.runAll()
            callbacks.runAll()
            assertEquals(listOf(16, 32), searched)
            assertEquals(20, session.view.prediction!!.pageSize)
            assertEquals(published, session.view.prediction!!.items.take(16))
            assertEquals(if (reject) "辞書の検索を開始できませんでした" else "辞書の検索に失敗しました。入力をやり直してください",
                session.notice)
            session.close()
        }
    }

    private fun checkDeferredCompletion(warm: Boolean, failLoad: Boolean) {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val searched = mutableListOf<Pair<String, Int>>()
        var ready = false
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun complete(query: CompletionQuery): List<String> {
                if (!ready) throw DeferredDictionaryReadException {
                    check(!failLoad)
                    ready = true
                }
                return listOf("かな")
            }
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.prefix to query.limit
                return syntheticPredictions(query)
            }
        }
        val connection = BaseInputConnection(View(context), true)
        Selection.setSelection(connection.editable, 0)
        val session = EditorSession(1, connection, false, true, 0, 0, delegate,
            dictionaryExecutor = background, callbackExecutor = callbacks, candidatePageSizeProvider = { 20 })
        session.setTouchCandidatePresentation(true)
        val start = BasicSkkAction.TouchText("か", boundary = true)
        session.handleTouch(start)
        background.runNext()
        callbacks.runNext()
        if (warm) {
            callbacks.runAll()
            background.runAll()
            callbacks.runAll()
            assertEquals(20, session.view.prediction!!.pageSize)
            session.handleTouch(BasicSkkAction.Cancel)
            session.handleTouch(start)
        }
        searched.clear()
        session.handle(BasicSkkAction.CompleteForward)
        assertTrue(session.dictionaryReadPending)
        callbacks.runAll()
        assertEquals(16, session.view.prediction!!.pageSize)
        assertEquals(1, background.size)

        repeat(3) {
            background.runAll()
            callbacks.runAll()
        }
        val prefix = if (failLoad) "か" else "かな"
        val expected = if (failLoad) listOf(prefix to 32) else listOf(prefix to 16, prefix to 32)
        assertEquals(expected, searched)
        assertEquals(20, session.view.prediction!!.pageSize)
        assertEquals(prefix, session.view.prediction!!.items.first().historyTarget.readingKey)
        assertEquals(if (failLoad) "辞書の検索に失敗しました。入力をやり直してください" else null, session.notice)
        session.close()
    }

    @Test fun `先頭ページの追加を実行中に読みを変更すると検索を中止して新しい先頭を表示する`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val searched = mutableListOf<Pair<String, Int>>()
        var cancelled = false
        lateinit var session: EditorSession
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.prefix to query.limit
                if (query.prefix == "か" && query.limit == 32) {
                    checkNotNull(PredictionCancellation.current).onCancel { cancelled = true }.use {
                        session.handleTouch(BasicSkkAction.TouchText("な"))
                        PredictionCancellation.check()
                    }
                }
                return if (query.prefix == "かな") {
                    val first = syntheticPredictions(query).items.first()
                    PredictionSearchResult.Ready(listOf(first), hasMore = false)
                } else syntheticPredictions(query)
            }
        }
        val connection = BaseInputConnection(View(context), true)
        Selection.setSelection(connection.editable, 0)
        session = EditorSession(1, connection, false, true, 0, 0, delegate,
            dictionaryExecutor = background, callbackExecutor = callbacks, candidatePageSizeProvider = { 20 })
        session.setTouchCandidatePresentation(true)
        session.handleTouch(BasicSkkAction.TouchText("か", boundary = true))
        background.runAll()
        callbacks.runAll()
        assertEquals(16, session.view.prediction!!.pageSize)
        assertEquals(1, background.size)

        background.runAll()
        callbacks.runAll()
        assertTrue(cancelled)
        assertEquals(listOf("か" to 16, "か" to 32, "かな" to 16), searched)
        assertEquals("かな", connection.editable.toString())
        assertEquals("かな候補0", session.view.prediction!!.items.single().committedText)
        session.close()
    }

    @Test fun `境界付きの最初のかなだけで非同期SQLite予測を表示し空読みは検索しない`() {
        val name = "prediction-first-kana-${UUID.randomUUID()}.db".also(databases::add)
        SQLiteDictionaryRepository(context, name).use { repository ->
            repository.importSystem("system", "試験辞書", SkkDictionaryDocument(listOf(
                SkkDictionaryEntry("か", listOf(SkkDictionaryCandidate("蚊"))),
                SkkDictionaryEntry("かな", listOf(SkkDictionaryCandidate("仮名"))),
                SkkDictionaryEntry("かに", listOf(SkkDictionaryCandidate("蟹"))),
            ), SkkDictionaryEncoding.UTF8))
            val searched = mutableListOf<PredictionQuery>()
            val delegate = object : BasicSkkDictionary {
                override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                override fun predict(query: PredictionQuery): PredictionSearchResult {
                    searched += query
                    return repository.predict(query, repository.dictionaryRevision())
                }
            }
            val connection = BaseInputConnection(View(context), true)
            Selection.setSelection(connection.editable, 0)
            val background = QueueExecutor()
            val callbacks = QueueExecutor()
            val session = EditorSession(1, connection, false, true, 0, 0, delegate,
                dictionaryExecutor = background, callbackExecutor = callbacks)
            session.setTouchCandidatePresentation(true)
            session.handleTouch(BasicSkkAction.TouchText("あ"))
            session.handleTouch(BasicSkkAction.StartTouchReading())
            assertEquals(0, background.size)
            assertTrue(searched.isEmpty())
            session.handleTouch(BasicSkkAction.Cancel)

            session.handleTouch(BasicSkkAction.TouchText("か", boundary = true))
            assertEquals("か", session.engine.state.reading)
            assertEquals(PredictionSearchFailure.PENDING, session.view.prediction?.failure)
            background.runAll()
            callbacks.runAll()
            assertEquals(listOf("か"), searched.map { it.prefix })
            assertEquals(listOf("蚊", "仮名", "蟹"),
                session.view.prediction!!.items.map { it.committedText })
            assertEquals("あか", connection.editable.toString())

            session.handleTouch(BasicSkkAction.TouchText("な"))
            background.runAll()
            callbacks.runAll()
            assertEquals(listOf("か", "かな"), searched.map { it.prefix })
            assertEquals(listOf("仮名"), session.view.prediction!!.items.map { it.committedText })
            session.handleTouch(BasicSkkAction.Backspace)
            session.handleTouch(BasicSkkAction.Backspace)
            background.runAll()
            callbacks.runAll()
            assertEquals(listOf("か", "かな"), searched.map { it.prefix })
            assertEquals(null, session.view.prediction)
            session.close()
        }
    }

    private fun importBroadKanaPrefix(repository: SQLiteDictionaryRepository) {
        val entries = List(5_998) { index ->
            val suffix = index.toString().padStart(4, '0')
            SkkDictionaryEntry("か$suffix", listOf(SkkDictionaryCandidate("候補$suffix")))
        } + listOf(
            SkkDictionaryEntry("かな", listOf(SkkDictionaryCandidate("仮名"))),
            SkkDictionaryEntry("かわ", listOf(SkkDictionaryCandidate("最後の学習候補"))),
        )
        repository.importSystem("system", "一文字予測の試験辞書", SkkDictionaryDocument(
            entries, SkkDictionaryEncoding.UTF8,
        ))
        repository.promotePersonalCandidate("かわ", SkkDictionaryCandidate("最後の学習候補"),
            PredictionHistoryTarget("かわ", "最後の学習候補", null, "最後の学習候補"))
    }

    @Test fun `六千見出しに一致する一文字予測も読み順の末尾にある最新候補を先頭へ返す`() {
        val name = "prediction-broad-prefix-${UUID.randomUUID()}.db".also(databases::add)
        SQLiteDictionaryRepository(context, name).use { repository ->
            importBroadKanaPrefix(repository)
            val revision = repository.dictionaryRevision()
            val narrowed = repository.predict(PredictionQuery("かな"), revision)
                as PredictionSearchResult.Ready
            assertEquals(listOf("仮名"), narrowed.items.map { it.committedText })

            val firstKana = repository.predict(PredictionQuery("か"), revision)
            assertTrue("一文字の検索も順位を確定した候補を返します: $firstKana",
                firstKana is PredictionSearchResult.Ready)
            firstKana as PredictionSearchResult.Ready
            assertEquals("最後の学習候補", firstKana.items.first().committedText)
            assertEquals("かわ", firstKana.items.first().historyTarget.readingKey)
            assertEquals(PredictionQuery.MAX_RESULTS, firstKana.items.size)
            assertTrue(firstKana.hasMore)
        }
    }

    @Test fun `広い辞書の境界付き一文字かなは次の入力を待たず非同期予測を表示する`() {
        val name = "prediction-broad-boundary-${UUID.randomUUID()}.db".also(databases::add)
        SQLiteDictionaryRepository(context, name).use { repository ->
            importBroadKanaPrefix(repository)
            val delegate = object : BasicSkkDictionary {
                override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                override fun predict(query: PredictionQuery) =
                    repository.predict(query, repository.dictionaryRevision())
            }
            val connection = BaseInputConnection(View(context), true)
            Selection.setSelection(connection.editable, 0)
            val background = QueueExecutor()
            val callbacks = QueueExecutor()
            val session = EditorSession(1, connection, false, true, 0, 0, delegate,
                dictionaryExecutor = background, callbackExecutor = callbacks)
            session.setTouchCandidatePresentation(true)
            assertEquals(0, background.size)

            session.handleTouch(BasicSkkAction.TouchText("か", boundary = true))
            assertEquals("か", connection.editable.toString())
            assertEquals(PredictionSearchFailure.PENDING, session.view.prediction?.failure)
            background.runAll()
            callbacks.runAll()
            assertEquals("一文字入力の検索結果を次の入力前に表示します", null,
                session.view.prediction?.failure)
            assertEquals("最後の学習候補", session.view.prediction!!.items.first().committedText)
            assertEquals("か", session.engine.state.reading)

            session.handleTouch(BasicSkkAction.TouchText("な"))
            background.runAll()
            callbacks.runAll()
            assertEquals(listOf("仮名"), session.view.prediction!!.items.map { it.committedText })
            session.close()
        }
    }

    @Test fun `てnのかな展開と字面を非同期経路からSQLiteへ個別に問い合わせる`() {
        val name = "prediction-prefix-${UUID.randomUUID()}.db".also(databases::add)
        SQLiteDictionaryRepository(context, name).use { repository ->
            val entries = listOf(
                SkkDictionaryEntry("てな", listOf(SkkDictionaryCandidate("手名"))),
                SkkDictionaryEntry("てん", listOf(SkkDictionaryCandidate("点"))),
                SkkDictionaryEntry("てn", listOf(SkkDictionaryCandidate("英字", okuriCondition = "ん"))),
            ) + List(710) { index ->
                val suffix = index.toString().padStart(4, '0')
                SkkDictionaryEntry("てん$suffix", listOf(SkkDictionaryCandidate("候補$suffix")))
            }
            repository.importSystem("system", "試験辞書", SkkDictionaryDocument(
                entries, SkkDictionaryEncoding.UTF8,
            ))
            val perPrefixChars = PredictionQuery.MAX_TOTAL_RESULT_CHARS / 10
            // 走査した全件の累積文字数ではなく、一読みの作業領域と保持する上位候補を制限します。
            val bounded = repository.predict(PredictionQuery(
                "てん", totalResultCharsLimit = perPrefixChars,
            ), repository.dictionaryRevision()) as PredictionSearchResult.Ready
            assertEquals(PredictionQuery.MAX_RESULTS, bounded.items.size)
            assertEquals("点", bounded.items.first().committedText)
            assertTrue(bounded.hasMore)
            assertTrue(bounded.items.sumOf(::predictionCandidateRetainedChars) <= perPrefixChars)
            val searched = mutableListOf<String>()
            val delegate = object : BasicSkkDictionary {
                override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                override fun predict(query: PredictionQuery): PredictionSearchResult {
                    searched += query.prefix
                    return repository.predict(query, repository.dictionaryRevision())
                }
            }
            val revision = AsyncPredictionRevision(1, 1, repository.dictionaryRevision())
            val async = AsyncPredictionDictionary(delegate, direct, direct, { revision }) { _, _ -> }
            val engine = BasicSkkEngine(async)
            engine.dispatch(BasicSkkAction.SetTouchPrediction(true))
            engine.dispatch(BasicSkkAction.StartReading)
            engine.dispatch(BasicSkkAction.Text("te", interpretCommands = false))
            searched.clear()

            engine.dispatch(BasicSkkAction.Text("n", interpretCommands = false))

            assertTrue(listOf("てな", "てに", "てぬ", "てね", "ての").all(searched::contains))
            assertTrue("てん" in searched)
            assertTrue("てn" in searched)
            assertEquals(2, searched.count { it == "てん" || it == "てn" })
            val candidates = engine.currentView.prediction!!.items.map { it.committedText }
            assertTrue("手名" in candidates)
            assertTrue("点" in candidates)
            assertTrue("英字ん" in candidates)
        }
    }
}
