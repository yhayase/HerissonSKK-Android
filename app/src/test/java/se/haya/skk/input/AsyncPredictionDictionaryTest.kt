package se.haya.skk.input

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Executors
import java.util.concurrent.Executor
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.DictionaryCandidate
import se.haya.skk.core.DictionaryQuery
import se.haya.skk.core.HistoryIndex
import se.haya.skk.core.PredictionCandidate
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionHistoryTarget
import se.haya.skk.core.PredictionCancellation
import se.haya.skk.core.PredictionCancelledException
import se.haya.skk.core.PredictionOptions
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchFailure
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.ScreenPredictionContext
import se.haya.skk.core.ScreenPredictionQuery
import se.haya.skk.core.ScreenPredictionRanker
import se.haya.skk.core.ScreenPredictionResult
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.core.dictionary.CandidateSelection
import se.haya.skk.core.dictionary.SelectedCandidateOrigin
import se.haya.skk.core.predictionCandidateRetainedChars
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Test

class AsyncPredictionDictionaryTest {
    private class QueueExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        val size: Int get() = tasks.size
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun runNext() { tasks.removeFirst().run() }
        fun runAll() { while (tasks.isNotEmpty()) runNext() }
    }

    @Test fun `同じ読みでも専用辞書の検索範囲ごとに候補ありと確定空を保持する`() {
        for (firstScope in listOf(false, true)) {
            val background = QueueExecutor()
            val callbacks = QueueExecutor()
            val searched = mutableListOf<Boolean>()
            val delegate = object : BasicSkkDictionary {
                override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                override fun predict(query: PredictionQuery): PredictionSearchResult {
                    searched += query.includePredictionOnlySources
                    return if (query.includePredictionOnlySources) ready(query.prefix) else PredictionSearchResult.ConfirmedEmpty
                }
            }
            AsyncPredictionDictionary(delegate, background, callbacks, { AsyncPredictionRevision(1, 1, 1) }) { _, _ -> }.use { dictionary ->
                val queries = listOf(firstScope, !firstScope).map { PredictionQuery("かな", includePredictionOnlySources = it) }
                for (query in queries) {
                    assertPending(dictionary.predict(query))
                    background.runAll()
                }
                assertEquals(ready("かな"), dictionary.predict(queries.single { it.includePredictionOnlySources }))
                assertEquals(PredictionSearchResult.ConfirmedEmpty, dictionary.predict(queries.single { !it.includePredictionOnlySources }))
                assertEquals(listOf(firstScope, !firstScope), searched)
            }
        }
    }

    @Test fun `連続する問い合わせを一つの作業へまとめ通常検索は委譲する`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        var revision = AsyncPredictionRevision(7, 1, 3)
        val searched = mutableListOf<PredictionQuery>()
        val notified = mutableListOf<Pair<AsyncPredictionRevision, PredictionQuery>>()
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = listOf(DictionaryCandidate("通常"))
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query
                return ready(query.prefix)
            }
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { version, query ->
            notified += version to query
        }

        assertPending(dictionary.predict(PredictionQuery("か")))
        revision = revision.copy(input = 2)
        assertPending(dictionary.predict(PredictionQuery("かな")))
        revision = revision.copy(input = 3)
        assertPending(dictionary.predict(PredictionQuery("かなう")))
        assertEquals(1, background.size)
        assertEquals("通常", dictionary.lookup(DictionaryQuery("通常")).single().text)

        background.runNext()
        assertEquals(listOf(PredictionQuery("かなう")), searched)
        assertEquals(1, callbacks.size)
        callbacks.runNext()
        assertEquals(listOf(revision to PredictionQuery("かなう")), notified)
        assertTrue(dictionary.predict(PredictionQuery("かなう")) is PredictionSearchResult.Ready)
    }

    @Test fun `候補ありと確定空のキャッシュは入力版が変わっても読み直さない`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        var revision = AsyncPredictionRevision(1, 1, 1)
        val searched = mutableListOf<PredictionQuery>()
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query
                return if (query.prefix == "なし") PredictionSearchResult.ConfirmedEmpty else ready(query.prefix)
            }
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ -> }
        try {
            for (query in listOf(PredictionQuery("あり"), PredictionQuery("なし"))) {
                assertPending(dictionary.predict(query))
                background.runAll()
                callbacks.runAll()
                val result = dictionary.predict(query)
                val reads = searched.size
                revision = revision.copy(input = revision.input + 1)
                assertEquals(result, dictionary.predict(query))
                assertEquals(0, background.size)
                assertEquals(0, callbacks.size)
                assertEquals(reads, searched.size)
            }
        } finally {
            dictionary.close()
        }
    }

    @Test fun `完了空は遅延読込の完了後だけ公開する`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val revision = AsyncPredictionRevision(1, 1, 1)
        var loaded = false
        var notifications = 0
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                if (!loaded) throw DeferredDictionaryReadException { loaded = true }
                return PredictionSearchResult.ConfirmedEmpty
            }
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ ->
            notifications++
        }

        assertPending(dictionary.predict(PredictionQuery("なし")))
        assertEquals(0, notifications)
        background.runNext()
        assertEquals(PredictionSearchResult.ConfirmedEmpty, dictionary.predict(PredictionQuery("なし")))
        assertEquals(0, notifications)
        callbacks.runNext()
        assertEquals(1, notifications)
    }

    @Test fun `画面予測は辞書の未判定を返し成功済みの接尾辞や語彙で埋めない`() {
        for (direct in listOf(false, true)) {
            for (failure in listOf(PredictionSearchFailure.WORK_LIMIT, PredictionSearchFailure.RESULT_LIMIT,
                PredictionSearchFailure.UNAVAILABLE, PredictionSearchFailure.PENDING)) {
                val background = QueueExecutor()
                val callbacks = QueueExecutor()
                val searched = mutableListOf<PredictionQuery>()
                var historyReads = 0
                val delegate = object : BasicSkkDictionary {
                    override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                    override fun predict(query: PredictionQuery): PredictionSearchResult {
                        searched += query
                        return if (direct && query.prefix == "あぷ") ready("アプリ")
                            else PredictionSearchResult.Indeterminate(failure)
                    }

                    override fun predictionHistory(prefix: String, previousWord: String?, exact: Boolean):
                        List<se.haya.skk.core.PredictionHistoryEntry> {
                        historyReads++
                        return emptyList()
                    }
                }
                val dictionary = AsyncPredictionDictionary(delegate, background, callbacks,
                    { AsyncPredictionRevision(1, 1, 1) }) { _, _ -> }
                val context = ScreenPredictionContext()
                val screen = if (direct) ScreenPredictionQuery(context.afterDirectKana("あ"), "ぷ", direct = true)
                    else ScreenPredictionQuery(context, "あぷ")
                val query = PredictionQuery("あぷ", workLimit = 20, totalResultCharsLimit = 200, screen = screen)

                assertPending(dictionary.predict(query))
                background.runNext()

                val expectedFailure = if (failure == PredictionSearchFailure.PENDING) PredictionSearchFailure.UNAVAILABLE
                    else failure
                assertEquals(PredictionSearchResult.Indeterminate(expectedFailure), dictionary.predict(query))
                assertEquals(0, historyReads)
                val limits = if (failure == PredictionSearchFailure.WORK_LIMIT ||
                    failure == PredictionSearchFailure.RESULT_LIMIT) listOf(64, 16) else listOf(64)
                val prefixes = if (direct) listOf("あぷ", "ぷ") else listOf("あぷ")
                assertEquals(limits.flatMap { limit -> prefixes.map { it to limit } },
                    searched.map { it.prefix to it.limit })
                assertEquals(List(searched.size) { 20 / prefixes.size to 200 / prefixes.size },
                    searched.map { it.workLimit to it.totalResultCharsLimit })
                dictionary.close()
            }
        }
    }

    @Test fun `未消化ローマ字の展開先を非同期で読み込み確定済みの接尾辞だけを置換する`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val reads = linkedMapOf<String, PredictionQuery>()
        val calls = mutableListOf<String>()
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                calls += query.prefix
                if (query.prefix !in reads) throw DeferredDictionaryReadException { reads[query.prefix] = query }
                return if (query.prefix == "あく") ready("あくまで") else PredictionSearchResult.ConfirmedEmpty
            }
        }
        var notifications = 0
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks,
            { AsyncPredictionRevision(1, 1, 1) }) { _, _ -> notifications++ }
        val screen = ScreenPredictionQuery(
            ScreenPredictionContext().afterDirectKana("かきくけあ"),
            "k",
            direct = true,
            alternativePrefixes = listOf("か", "き", "く", "け", "こ", "っか", "っき", "っく", "っけ", "っこ"),
            options = PredictionOptions.TRADITIONAL,
        )
        val query = PredictionQuery(screen.prefixes.first(), alternativePrefixes = screen.prefixes.drop(1),
            limit = 16, screen = screen, commonReading = true)

        assertPending(dictionary.predict(query))
        background.runAll()
        callbacks.runAll()

        val candidate = (dictionary.predict(query) as PredictionSearchResult.Ready).items.single()
        assertEquals("あくまで", candidate.committedText)
        assertEquals(1, candidate.replaceLength)
        assertEquals(50, reads.size)
        assertEquals(screen.prefixes.flatMap { listOf(it, it) }, calls)
        assertEquals(screen.prefixes, reads.keys.toList())
        assertTrue(reads.values.all { it.workLimit > 0 && it.totalResultCharsLimit > 0 })
        assertTrue(reads.values.sumOf { it.workLimit } <= query.workLimit)
        assertTrue(reads.values.sumOf { it.totalResultCharsLimit } <= query.totalResultCharsLimit)
        assertEquals(1, notifications)
    }

    @Test fun `未消化ローマ字は先頭取得分で再試行して上限に収まった分岐を残す`() {
        val searched = mutableListOf<PredictionQuery>()
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query
                return when (query.prefix) {
                    "あか" -> ready("赤色")
                    "あき" -> PredictionSearchResult.Indeterminate(PredictionSearchFailure.RESULT_LIMIT)
                    "あく" -> if (query.limit == 16) ready("悪役")
                        else PredictionSearchResult.Indeterminate(PredictionSearchFailure.RESULT_LIMIT)
                    else -> error("想定外の読み")
                }
            }
        }
        val direct = Executor { it.run() }
        val dictionary = AsyncPredictionDictionary(delegate, direct, direct,
            { AsyncPredictionRevision(1, 1, 1) }) { _, _ -> }
        val screen = ScreenPredictionQuery(ScreenPredictionContext().afterDirectKana("あ"), "k", direct = true,
            alternativePrefixes = listOf("か", "き", "く"), options = PredictionOptions.TRADITIONAL)
        val query = PredictionQuery("あか", limit = 16, workLimit = 30, totalResultCharsLimit = 300, screen = screen)

        val result = dictionary.predict(query) as PredictionSearchResult.Ready

        assertEquals(setOf("赤色", "悪役"), result.items.map { it.committedText }.toSet())
        assertTrue(result.items.all { it.replaceLength == 1 })
        assertEquals(false, result.hasMore)
        assertEquals(listOf("あか" to 64, "あき" to 64, "あか" to 16, "あき" to 16, "あく" to 16),
            searched.map { it.prefix to it.limit })
        assertTrue(searched.all { it.workLimit == 10 && it.totalResultCharsLimit == 100 })
        assertEquals(result, dictionary.predict(query.copy(limit = 64)))
        assertEquals(5, searched.size)
    }

    @Test fun `未消化ローマ字は辞書が作業上限でも語彙と履歴から置換長ゼロの候補を出す`() {
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery) =
                PredictionSearchResult.Indeterminate(PredictionSearchFailure.WORK_LIMIT)

            override fun allPredictionHistory() = listOf(PredictionHistoryEntry("なつ", "那津", count = 1000))
        }
        val direct = Executor { it.run() }
        val dictionary = AsyncPredictionDictionary(delegate, direct, direct,
            { AsyncPredictionRevision(1, 1, 1) }) { _, _ -> }
        val screen = ScreenPredictionQuery(ScreenPredictionContext(), "n", direct = true,
            alternativePrefixes = listOf("な", "ん"), options = PredictionOptions(vocabulary = true, learning = true))

        val result = dictionary.predict(PredictionQuery("な", limit = 16, screen = screen)) as PredictionSearchResult.Ready
        val surfaces = result.items.map { it.committedText }

        assertTrue("なってきました" in surfaces)
        assertTrue("那津" in surfaces)
        assertTrue(result.items.all { it.replaceLength == 0 })
        assertEquals(false, result.hasMore)
    }

    @Test fun `未消化ローマ字の検索で候補がなければ上限超過を返し他の失敗も優先する`() {
        val limitFailure = PredictionSearchResult.Indeterminate(PredictionSearchFailure.WORK_LIMIT)
        val unavailable = PredictionSearchResult.Indeterminate(PredictionSearchFailure.UNAVAILABLE)
        for ((otherResult, expected) in listOf(
            PredictionSearchResult.ConfirmedEmpty to limitFailure,
            unavailable to unavailable,
        )) {
            val delegate = object : BasicSkkDictionary {
                override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                override fun predict(query: PredictionQuery) = if (query.prefix == "か") limitFailure else otherResult
            }
            val direct = Executor { it.run() }
            val dictionary = AsyncPredictionDictionary(delegate, direct, direct,
                { AsyncPredictionRevision(1, 1, 1) }) { _, _ -> }
            val screen = ScreenPredictionQuery(ScreenPredictionContext(), "k", direct = true,
                alternativePrefixes = listOf("か", "き"), options = PredictionOptions.TRADITIONAL)

            assertEquals(expected, dictionary.predict(PredictionQuery("か", screen = screen)))
        }
    }

    @Test fun `画面予測は許可された履歴だけをバックグラウンドで読み込む`() {
        data class Case(val options: PredictionOptions, val allowed: Boolean, val bulk: Boolean,
            val reads: List<String>, val surfaces: Set<String>)
        for ((options, allowed, bulk, expectedReads, expectedSurfaces) in listOf(
            Case(PredictionOptions(katakana = true, learning = true), true, true, listOf("全体"), setOf("朝", "アト")),
            Case(PredictionOptions(katakana = true), true, false, listOf("全体", "あ"), setOf("朝", "アト")),
            Case(PredictionOptions(direct = true), true, true, listOf("全体"), setOf("朝")),
            Case(PredictionOptions.EXTENDED.copy(vocabulary = false), false, true, emptyList(), emptySet()),
            Case(PredictionOptions.TRADITIONAL, true, true, emptyList(), emptySet()),
        )) {
            val background = QueueExecutor()
            val reads = mutableListOf<String>()
            val history = listOf(PredictionHistoryEntry("あさ", "朝"),
                PredictionHistoryEntry("あと", "アト", katakana = true))
            val delegate = object : BasicSkkDictionary {
                override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                override fun predict(query: PredictionQuery) = PredictionSearchResult.ConfirmedEmpty

                override fun allPredictionHistory(): List<PredictionHistoryEntry>? {
                    reads += "全体"
                    checkNotNull(PredictionCancellation.current)
                    return history.takeIf { bulk }
                }

                override fun predictionHistory(prefix: String, previousWord: String?, exact: Boolean):
                    List<PredictionHistoryEntry> {
                    reads += prefix
                    checkNotNull(PredictionCancellation.current)
                    return history.filter { it.reading.startsWith(prefix) }
                }
            }
            val dictionary = AsyncPredictionDictionary(delegate, background, QueueExecutor(),
                { AsyncPredictionRevision(1, 1, 1) }, predictionHistoryAllowed = allowed) { _, _ -> }
            val query = PredictionQuery("あ", screen = ScreenPredictionQuery(ScreenPredictionContext(), "あ", options = options))

            assertPending(dictionary.predict(query))
            assertTrue(reads.isEmpty())
            background.runNext()
            assertEquals(expectedReads, reads)
            val result = dictionary.predict(query)
            if (expectedSurfaces.isEmpty()) assertEquals(PredictionSearchResult.ConfirmedEmpty, result)
            else assertEquals(expectedSurfaces, (result as PredictionSearchResult.Ready).items.map { it.committedText }.toSet())
        }
    }

    @Test fun `索引による画面予測は各入力形態で従来の履歴検索と同じ候補を返す`() {
        val unknownWord = "𠮷𠮷𠮷"
        val history = listOf(
            PredictionHistoryEntry("かき", "柿", count = 40),
            PredictionHistoryEntry("を", "を", previousWord = "花", count = 20),
        )
        val continuationHistory = listOf(
            PredictionHistoryEntry("の", "の", previousWord = unknownWord, lastUsedSequence = 2),
        )
        val ranker = lazy { ScreenPredictionRanker.load() }
        val opening = ScreenPredictionContext(sentenceOpening = true)
        val context = ScreenPredictionContext().afterCommit("花")
        for (screen in listOf(
            ScreenPredictionQuery(context, "か"),
            ScreenPredictionQuery(context, "か", direct = true),
            ScreenPredictionQuery(context, "k", direct = true, alternativePrefixes = listOf("か", "き")),
            ScreenPredictionQuery(context),
            ScreenPredictionQuery(opening),
            ScreenPredictionQuery(
                ScreenPredictionContext().afterCommit(unknownWord),
                options = PredictionOptions.EXTENDED.copy(learning = false),
            ),
        )) {
            val query = PredictionQuery(screen.prefixes.firstOrNull().orEmpty(), screen = screen)
            fun search(indexed: Boolean, rows: List<PredictionHistoryEntry>): PredictionSearchResult {
                val index = HistoryIndex(rows)
                val background = QueueExecutor()
                val readPrefixes = mutableListOf<String>()
                var rankAttempts = 0
                var loaded = false
                val delegate = object : BasicSkkDictionary {
                    override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                    override fun predict(query: PredictionQuery): PredictionSearchResult {
                        readPrefixes += query.prefix
                        val target = PredictionHistoryTarget(query.prefix + "な", "仮名", null, "仮名")
                        return PredictionSearchResult.Ready(
                            listOf(PredictionCandidate(DictionaryCandidate("仮名"), "仮名", target, lastUsedSequence = 1)),
                            false,
                        )
                    }

                    override fun rankWithPredictionHistory(
                        ranker: ScreenPredictionRanker, query: ScreenPredictionQuery,
                        skk: Map<String, List<PredictionCandidate>>,
                    ): ScreenPredictionResult? {
                        rankAttempts++
                        checkNotNull(PredictionCancellation.current)
                        assertEquals(screen, query)
                        assertEquals(screen.prefixes.toSet(), skk.keys)
                        if (!indexed) return null
                        if (!loaded) throw DeferredDictionaryReadException { loaded = true }
                        return ranker.rankIndexed(query, skk, index.view)
                    }

                    override fun allPredictionHistory(): List<PredictionHistoryEntry> {
                        check(!indexed) { "索引が使える場合は履歴全件を取得しません" }
                        return rows
                    }
                }
                val dictionary = AsyncPredictionDictionary(delegate, background, QueueExecutor(),
                    { AsyncPredictionRevision(1, 1, 1) }, screenRanker = ranker) { _, _ -> }
                assertPending(dictionary.predict(query))
                assertTrue(readPrefixes.isEmpty())
                assertEquals(0, rankAttempts)
                background.runAll()
                assertEquals(screen.prefixes, readPrefixes)
                assertEquals(if (indexed) 2 else 1, rankAttempts)
                return dictionary.predict(query)
            }

            val rows = if (screen.options.learning) history else continuationHistory
            val expected = search(indexed = false, rows = rows)
            val actual = search(indexed = true, rows = rows)
            assertEquals(expected, actual)
            assertTrue(actual is PredictionSearchResult.Ready)
            if (query.prefix.isNotEmpty()) {
                assertTrue(screen.toString(), (actual as PredictionSearchResult.Ready).items.any {
                    it.committedText == "仮名" && it.lastUsedSequence == 1L
                })
            }
            if (!screen.options.learning) {
                val baseline = search(indexed = true, rows = emptyList()) as PredictionSearchResult.Ready
                assertTrue(baseline.items.indexOfFirst { it.committedText == "の" } > 0)
                assertEquals("の", (actual as PredictionSearchResult.Ready).items.first().committedText)
            }
        }
    }

    @Test fun `保護欄から委譲された履歴操作も辞書に届かない`() {
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery) = PredictionSearchResult.ConfirmedEmpty
            override fun predictionUsage(target: PredictionHistoryTarget): Long = error("使用順")
            override fun predictionHistory(prefix: String, previousWord: String?, exact: Boolean):
                List<PredictionHistoryEntry> = error("履歴")
            override fun katakanaPredictionHistory(prefix: String, exact: Boolean):
                List<PredictionHistoryEntry> = error("カタカナ履歴")
            override fun allPredictionHistory(): List<PredictionHistoryEntry> = error("全履歴")
            override fun rankWithPredictionHistory(
                ranker: ScreenPredictionRanker, query: ScreenPredictionQuery,
                skk: Map<String, List<PredictionCandidate>>,
            ): ScreenPredictionResult = error("履歴索引")
        }
        val executor = QueueExecutor()
        val ranker = lazy { ScreenPredictionRanker.load() }
        val dictionary = AsyncPredictionDictionary(delegate, executor, executor, { AsyncPredictionRevision(1, 1, 1) },
            predictionHistoryAllowed = false, screenRanker = ranker) { _, _ -> }
        val screen = ScreenPredictionQuery(ScreenPredictionContext(), "か", options = PredictionOptions(katakana = true))
        assertEquals(null, dictionary.predictionUsage(PredictionHistoryTarget("か", "か", null, "か")))
        assertEquals(emptyList<PredictionHistoryEntry>(), dictionary.predictionHistory("か"))
        assertEquals(emptyList<PredictionHistoryEntry>(), dictionary.katakanaPredictionHistory("か"))
        assertEquals(emptyList<PredictionHistoryEntry>(), dictionary.allPredictionHistory())
        assertEquals(null, dictionary.rankWithPredictionHistory(ranker.value, screen, emptyMap()))
        val query = PredictionQuery("か", screen = screen)
        assertPending(dictionary.predict(query))
        executor.runAll()
        assertEquals(PredictionSearchResult.ConfirmedEmpty, dictionary.predict(query))
    }

    @Test fun `一つの入力に属する複数の読みを全て検索してから順位と重複を解決する`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val revision = AsyncPredictionRevision(1, 1, 1)
        val searched = mutableListOf<String>()
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.prefix
                return ready(if (query.prefix == "ん") "共通" else query.prefix)
            }
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ -> }
        val query = PredictionQuery("な", alternativePrefixes = listOf("に", "ん"))

        assertPending(dictionary.predict(query))
        background.runNext()
        val result = dictionary.predict(query) as PredictionSearchResult.Ready
        assertEquals(listOf("な", "に", "ん"), searched)
        assertEquals(listOf("な", "に", "共通"), result.items.map { it.committedText })
    }

    @Test fun `短い接頭辞で検索できる分岐は重ねて予算を分割しない`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val revision = AsyncPredictionRevision(1, 1, 1)
        val searched = mutableListOf<String>()
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.prefix
                if (query.prefix == "てに" && query.workLimit < 2) {
                    return PredictionSearchResult.Indeterminate(PredictionSearchFailure.WORK_LIMIT)
                }
                return PredictionSearchResult.ConfirmedEmpty
            }
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ -> }
        val query = PredictionQuery(
            "てに", alternativePrefixes = listOf("てにゃ", "てにゅ", "てん", "てn"), workLimit = 6,
        )

        assertPending(dictionary.predict(query))
        background.runNext()

        assertEquals(listOf("てに", "てん", "てn"), searched)
        assertEquals(PredictionSearchResult.ConfirmedEmpty, dictionary.predict(query))
    }

    @Test fun `分岐を統合してから最新履歴の代表と全体順位を選び作業予算を分配する`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val revision = AsyncPredictionRevision(1, 1, 1)
        val budgets = mutableListOf<Pair<Int, Int>>()
        fun item(reading: String, text: String, sequence: Long) = PredictionCandidate(
            DictionaryCandidate(text), text,
            PredictionHistoryTarget(reading, text, null, text),
            lastUsedSequence = sequence,
        )
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                budgets += query.workLimit to query.totalResultCharsLimit
                return PredictionSearchResult.Ready(if (query.prefix == "か") listOf(
                    item("か", "共通", 1), item("か", "別", 3),
                ) else listOf(item("き", "共通", 2)), false)
            }
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ -> }
        val query = PredictionQuery(
            "か", alternativePrefixes = listOf("き"), workLimit = 10, totalResultCharsLimit = 100,
        )

        assertPending(dictionary.predict(query))
        background.runNext()
        val result = dictionary.predict(query) as PredictionSearchResult.Ready
        assertEquals(listOf(5 to 50, 5 to 50), budgets)
        assertEquals(listOf("別", "共通"), result.items.map { it.committedText })
        assertEquals("き", result.items.last().historyTarget.readingKey)
    }

    @Test fun `接頭辞数より小さい作業予算は下位検索へ過剰配分しない`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val revision = AsyncPredictionRevision(1, 1, 1)
        var delegated = 0
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                delegated += query.workLimit
                return PredictionSearchResult.ConfirmedEmpty
            }
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ -> }
        val query = PredictionQuery("か", alternativePrefixes = listOf("き"), workLimit = 1)

        assertPending(dictionary.predict(query))
        background.runNext()
        assertEquals(0, delegated)
        assertEquals(
            PredictionSearchResult.Indeterminate(PredictionSearchFailure.WORK_LIMIT),
            dictionary.predict(query),
        )
    }

    @Test fun `古い入力版の通知と古い辞書版の結果を採用しない`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        var revision = AsyncPredictionRevision(1, 1, 1)
        var reads = 0
        var notifications = 0
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                reads++
                return ready(query.prefix)
            }
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ ->
            notifications++
        }

        val first = PredictionQuery("ふるい")
        assertPending(dictionary.predict(first))
        background.runNext()
        revision = revision.copy(input = 2)
        callbacks.runAll()
        assertEquals(0, notifications)
        assertTrue(dictionary.predict(first) is PredictionSearchResult.Ready)

        val changed = PredictionQuery("じしょ")
        revision = revision.copy(input = 3)
        assertPending(dictionary.predict(changed))
        revision = revision.copy(dictionary = 2)
        background.runNext()
        assertEquals(0, callbacks.size)
        assertPending(dictionary.predict(changed))
        background.runNext()
        callbacks.runNext()
        assertEquals(1, notifications)
        assertEquals(2, reads)
    }

    @Test fun `通知を受け取る前の辞書公開でも古いキャッシュと配送は無効になる`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        data class Token(val state: String)
        var publication = Token("公開済み")
        var surface = "初版"
        val delegate = object : BasicSkkDictionary {
            override val predictionPublication: Any get() = publication
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery) = ready(surface)
        }
        val revision = AsyncPredictionRevision(1, 1, 1)
        var notifications = 0
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ ->
            notifications++
        }
        val query = PredictionQuery("かな")
        assertPending(dictionary.predict(query))
        background.runAll()
        assertEquals(ready("初版"), dictionary.predict(query))

        publication = publication.copy()
        surface = "更新版"
        callbacks.runAll()
        assertEquals(0, notifications)
        assertPending(dictionary.predict(query))
        background.runAll()
        callbacks.runAll()
        assertEquals(1, notifications)
        assertEquals(ready("更新版"), dictionary.predict(query))
    }

    @Test fun `辞書公開が変わった読込から履歴索引や遅延読込へ進まない`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        var publication = Any()
        var searches = 0
        var deferredReads = 0
        var ranks = 0
        val delegate = object : BasicSkkDictionary {
            override val predictionPublication: Any get() = publication
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                if (++searches == 1) {
                    publication = Any()
                    throw DeferredDictionaryReadException { deferredReads++ }
                }
                return ready("かな")
            }

            override fun rankWithPredictionHistory(
                ranker: ScreenPredictionRanker, query: ScreenPredictionQuery,
                skk: Map<String, List<PredictionCandidate>>,
            ): ScreenPredictionResult {
                ranks++
                return ranker.rank(query, skk)
            }
        }
        val revision = AsyncPredictionRevision(1, 1, 1)
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ -> }
        val query = PredictionQuery("か", screen = ScreenPredictionQuery(ScreenPredictionContext(), "か"))
        assertPending(dictionary.predict(query))
        background.runAll()
        assertEquals(0, deferredReads)
        assertEquals(0, ranks)
        assertEquals(0, dictionary.cacheStats.entries)
        assertEquals(0, callbacks.size)

        assertPending(dictionary.predict(query))
        background.runAll()
        assertEquals(2, searches)
        assertEquals(1, ranks)
        assertEquals(1, callbacks.size)
        assertTrue(dictionary.predict(query) is PredictionSearchResult.Ready)
    }

    @Test fun `同じ問い合わせを待つ最新入力版へ完了を通知する`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        var revision = AsyncPredictionRevision(1, 1, 1)
        val notified = mutableListOf<AsyncPredictionRevision>()
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery) = ready(query.prefix)
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { version, _ ->
            notified += version
        }
        val query = PredictionQuery("おなじ")

        assertPending(dictionary.predict(query))
        revision = revision.copy(input = 2)
        assertPending(dictionary.predict(query))
        background.runNext()
        callbacks.runNext()

        assertEquals(listOf(revision), notified)
        assertTrue(dictionary.predict(query) is PredictionSearchResult.Ready)
    }

    @Test fun `予測キャッシュの文字数は候補由来のメタデータも含める`() {
        val result = ready("候補") as PredictionSearchResult.Ready
        val item = result.items.single().let { value ->
            value.copy(candidate = value.candidate.copy(selection = CandidateSelection(1, listOf(
                SelectedCandidateOrigin("辞書".repeat(100), 1, false, "読み".repeat(100), "元候補".repeat(100), null),
            ))))
        }
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery) = PredictionSearchResult.Ready(listOf(item), false)
        }
        val direct = Executor { it.run() }
        val dictionary = AsyncPredictionDictionary(delegate, direct, direct, { AsyncPredictionRevision(1, 1, 1) }) { _, _ -> }
        assertTrue(dictionary.predict(PredictionQuery("あ")) is PredictionSearchResult.Ready)
        assertEquals(1L + predictionCandidateRetainedChars(item), dictionary.cacheStats.retainedChars)
        dictionary.close()
    }

    @Test fun `終了後の作業と通知は無効になりキャッシュは有限に保つ`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        var revision = AsyncPredictionRevision(1, 0, 1)
        var reads = 0
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                reads++
                return ready(query.prefix + "長".repeat(1_000))
            }
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ -> }

        repeat(20) { index ->
            revision = revision.copy(input = index.toLong())
            assertPending(dictionary.predict(PredictionQuery("よみ$index")))
            background.runNext()
            callbacks.runAll()
        }
        assertTrue(dictionary.cacheStats.entries <= 8)
        assertTrue(dictionary.cacheStats.retainedChars <= 512L * 1024)
        assertEquals(20, reads)

        revision = revision.copy(input = 21)
        assertPending(dictionary.predict(PredictionQuery("終了")))
        dictionary.close()
        background.runAll()
        callbacks.runAll()
        assertEquals(20, reads)
        assertEquals(AsyncPredictionCacheStats(0, 0), dictionary.cacheStats)
        assertEquals(
            PredictionSearchResult.Indeterminate(PredictionSearchFailure.UNAVAILABLE),
            dictionary.predict(PredictionQuery("終了")),
        )
    }

    @Test fun `巨大結果と下位辞書の保留結果は一回で終端して再読込を繰り返さない`() {
        for ((returned, expected) in listOf(
            ready("巨".repeat(600_000)) to PredictionSearchFailure.RESULT_LIMIT,
            PredictionSearchResult.Indeterminate(PredictionSearchFailure.PENDING) to
                PredictionSearchFailure.UNAVAILABLE,
        )) {
            val background = QueueExecutor()
            val callbacks = QueueExecutor()
            val revision = AsyncPredictionRevision(1, 1, 1)
            var reads = 0
            val delegate = object : BasicSkkDictionary {
                override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                override fun predict(query: PredictionQuery): PredictionSearchResult {
                    reads++
                    return returned
                }
            }
            val dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ -> }

            assertPending(dictionary.predict(PredictionQuery("きょ")))
            background.runNext()
            assertEquals(0, background.size)
            assertEquals(1, reads)
            assertEquals(
                PredictionSearchResult.Indeterminate(expected),
                dictionary.predict(PredictionQuery("きょ")),
            )
            callbacks.runAll()
            assertEquals(1, reads)
        }
    }

    @Test fun `実行中の古い検索を中止して同じワーカーで最新検索を完了する`() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val allowLatestResult = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val revision = AtomicReference(AsyncPredictionRevision(1, 1, 1))
        val searched = java.util.Collections.synchronizedList(mutableListOf<String>())
        val notified = java.util.Collections.synchronizedList(mutableListOf<String>())
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.prefix
                if (query.prefix == "古い") {
                    val cancellation = checkNotNull(PredictionCancellation.current)
                    cancellation.onCancel { cancelled.countDown() }.use {
                        entered.countDown()
                        check(cancelled.await(5, TimeUnit.SECONDS)) { "古い検索が中止されませんでした: $searched" }
                        cancellation.throwIfCancelled()
                    }
                }
                // 新しい検索が即座に完了すると、呼び出し元へ Ready が返っても正しいため、ここで PENDING の観測と同期します。
                check(allowLatestResult.await(5, TimeUnit.SECONDS)) { "新しい検索結果の公開が許可されませんでした: $searched" }
                assertTrue(!Thread.currentThread().isInterrupted)
                return ready(query.prefix)
            }
        }
        val dictionary = AsyncPredictionDictionary(delegate, executor, Executor { it.run() }, revision::get) { _, query ->
            notified += query.prefix
            completed.countDown()
        }
        try {
            assertPending(dictionary.predict(PredictionQuery("古い")))
            check(entered.await(5, TimeUnit.SECONDS)) { "古い検索にワーカーが到達しませんでした: $searched" }
            revision.updateAndGet { it.copy(input = 2) }
            assertPending(dictionary.predict(PredictionQuery("新しい")))
            allowLatestResult.countDown()
            check(completed.await(5, TimeUnit.SECONDS)) { "新しい検索結果が通知されませんでした: 検索=$searched 通知=$notified" }
            assertEquals(listOf("古い", "新しい"), searched)
            assertEquals(listOf("新しい"), notified)
            assertEquals(1, dictionary.cacheStats.entries)
        } finally {
            allowLatestResult.countDown()
            dictionary.close()
            executor.shutdownNow()
        }
    }

    @Test fun `遅延読込中の入力変更は次の再試行と結果キャッシュを止める`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        var revision = AsyncPredictionRevision(1, 1, 1)
        var reads = 0
        var scopedLoad = false
        lateinit var dictionary: AsyncPredictionDictionary
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                reads++
                throw DeferredDictionaryReadException {
                    scopedLoad = PredictionCancellation.current != null
                    revision = revision.copy(input = revision.input + 1)
                    dictionary.invalidateRevision()
                }
            }
        }
        dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ ->
            error("中止した検索は通知しません")
        }
        assertPending(dictionary.predict(PredictionQuery("かな")))
        background.runAll()
        assertTrue(scopedLoad)
        assertEquals(1, reads)
        assertEquals(0, dictionary.cacheStats.entries)
        assertEquals(0, callbacks.size)
        assertEquals(null, PredictionCancellation.current)
        // 中止を失敗として保存しないため、同じ問い合わせを再度開始できます。
        assertPending(dictionary.predict(PredictionQuery("かな")))
        background.runAll()
        assertEquals(2, reads)
    }

    @Test fun `実行中の検索は終了と辞書更新だけでも中止できる`() {
        for (close in listOf(false, true)) {
            val background = QueueExecutor()
            val callbacks = QueueExecutor()
            var revision = AsyncPredictionRevision(1, 1, 1)
            var cancelled = false
            lateinit var dictionary: AsyncPredictionDictionary
            val delegate = object : BasicSkkDictionary {
                override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
                override fun predict(query: PredictionQuery): PredictionSearchResult {
                    checkNotNull(PredictionCancellation.current).onCancel { cancelled = true }.use {
                        if (close) dictionary.close() else {
                            revision = revision.copy(dictionary = 2)
                            dictionary.invalidateRevision()
                        }
                        PredictionCancellation.check()
                    }
                    error("中止後の検索を続けません")
                }
            }
            dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }) { _, _ ->
                error("中止した検索は通知しません")
            }
            assertPending(dictionary.predict(PredictionQuery("かな")))
            background.runAll()
            assertTrue(cancelled)
            assertEquals(0, dictionary.cacheStats.entries)
            assertEquals(0, callbacks.size)
        }
    }

    @Test fun `語彙の初回読込中に連続入力しても最新の読みだけを通知する`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        var revision = AsyncPredictionRevision(1, 1, 1)
        val notified = mutableListOf<PredictionQuery>()
        val searched = mutableListOf<String>()
        var loads = 0
        var historyReads = 0
        lateinit var demandCancellation: PredictionCancellation
        lateinit var dictionary: AsyncPredictionDictionary
        fun query(reading: String) = PredictionQuery(reading,
            screen = ScreenPredictionQuery(ScreenPredictionContext(), reading))
        val ranker = lazy {
            loads++
            assertNotSame(demandCancellation, PredictionCancellation.current)
            for (reading in listOf("かな", "かなう")) {
                revision = revision.copy(input = revision.input + 1)
                assertPending(dictionary.predict(query(reading)))
                assertThrows(PredictionCancelledException::class.java) { demandCancellation.throwIfCancelled() }
                PredictionCancellation.check()
            }
            ScreenPredictionRanker.load()
        }
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery): PredictionSearchResult {
                searched += query.prefix
                demandCancellation = checkNotNull(PredictionCancellation.current)
                return ready(query.prefix)
            }
            override fun allPredictionHistory(): List<PredictionHistoryEntry> {
                historyReads++
                assertSame(demandCancellation, PredictionCancellation.current)
                PredictionCancellation.check()
                return emptyList()
            }
        }
        dictionary = AsyncPredictionDictionary(delegate, background, callbacks, { revision }, screenRanker = ranker) { _, query ->
            notified += query
        }

        assertPending(dictionary.predict(query("か")))
        assertEquals(0, loads)
        background.runAll()
        callbacks.runAll()
        assertEquals(1, loads)
        assertEquals(listOf("か", "かなう"), searched)
        assertEquals(1, historyReads)
        assertEquals(listOf(query("かなう").copy(limit = PredictionQuery.MAX_RESULTS)), notified)
        assertEquals(1, dictionary.cacheStats.entries)
        assertTrue(dictionary.predict(query("かなう")) is PredictionSearchResult.Ready)
        assertEquals(null, PredictionCancellation.current)
    }

    @Test fun `語彙の初回読込中に入力欄が終了しても次の入力欄で同じ語彙を使用する`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        val revision = AsyncPredictionRevision(1, 1, 1)
        var loads = 0
        lateinit var old: AsyncPredictionDictionary
        lateinit var next: AsyncPredictionDictionary
        fun query(reading: String) = PredictionQuery(reading,
            screen = ScreenPredictionQuery(ScreenPredictionContext(), reading))
        val ranker = lazy {
            loads++
            old.close()
            assertPending(next.predict(query("あ")))
            PredictionCancellation.check()
            ScreenPredictionRanker.load()
        }
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
            override fun predict(query: PredictionQuery) = ready(query.prefix)
        }
        old = AsyncPredictionDictionary(delegate, background, callbacks, { revision }, screenRanker = ranker) { _, _ ->
            error("終了した入力欄へ通知しません")
        }
        var notified = 0
        next = AsyncPredictionDictionary(delegate, background, callbacks, { revision.copy(session = 2) }, screenRanker = ranker) { _, _ ->
            notified++
        }
        assertPending(old.predict(query("か")))
        background.runAll()
        callbacks.runAll()
        assertEquals(1, loads)
        assertEquals(0, old.cacheStats.entries)
        assertEquals(1, notified)
        assertTrue(next.predict(query("あ")) is PredictionSearchResult.Ready)
    }

    @Test fun `語彙読込の失敗後も通常検索が使え次の読みで再試行できる`() {
        val background = QueueExecutor()
        val callbacks = QueueExecutor()
        var loads = 0
        val ranker = lazy {
            if (++loads == 1) throw java.io.IOException("読込失敗")
            ScreenPredictionRanker.load()
        }
        val delegate = object : BasicSkkDictionary {
            override fun lookup(query: DictionaryQuery) = listOf(DictionaryCandidate("通常"))
            override fun predict(query: PredictionQuery) = ready(query.prefix)
        }
        val dictionary = AsyncPredictionDictionary(delegate, background, callbacks,
            { AsyncPredictionRevision(1, 1, 1) }, screenRanker = ranker) { _, _ -> }
        fun query(reading: String) = PredictionQuery(reading,
            screen = ScreenPredictionQuery(ScreenPredictionContext(), reading))
        assertPending(dictionary.predict(query("か")))
        background.runAll()
        assertEquals(PredictionSearchResult.Indeterminate(PredictionSearchFailure.UNAVAILABLE), dictionary.predict(query("か")))
        assertEquals(null, PredictionCancellation.current)
        assertEquals("通常", dictionary.lookup(DictionaryQuery("通常")).single().text)
        assertPending(dictionary.predict(query("あ")))
        background.runAll()
        assertTrue(dictionary.predict(query("あ")) is PredictionSearchResult.Ready)
        assertEquals(2, loads)
        assertEquals(null, PredictionCancellation.current)
    }

    private fun ready(text: String): PredictionSearchResult.Ready {
        val target = PredictionHistoryTarget(text, text, null, text)
        return PredictionSearchResult.Ready(listOf(
            PredictionCandidate(DictionaryCandidate(text), text, target),
        ), false)
    }

    private fun assertPending(result: PredictionSearchResult) {
        assertEquals(
            PredictionSearchResult.Indeterminate(PredictionSearchFailure.PENDING),
            result,
        )
    }
}
