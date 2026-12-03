package se.haya.skk.core

import org.junit.Assert.*
import org.junit.Test

class PredictionPagingTest {
    private class Dictionary : BasicSkkDictionary {
        val queries = mutableListOf<PredictionQuery>()
        var pending = false
        var failure: PredictionSearchFailure? = null
        var total = 100
        override fun lookup(query: DictionaryQuery) = emptyList<DictionaryCandidate>()
        override fun predict(query: PredictionQuery): PredictionSearchResult {
            queries += query
            failure?.let { return PredictionSearchResult.Indeterminate(it) }
            if (pending) return PredictionSearchResult.Indeterminate(PredictionSearchFailure.PENDING)
            return PredictionSearchResult.Ready((0 until minOf(query.limit, total)).map { index ->
                val text = "${query.prefix}候補$index"
                PredictionCandidate(DictionaryCandidate(text), text,
                    PredictionHistoryTarget(query.prefix, text, null, text))
            }, hasMore = query.limit < total)
        }
    }

    private fun pageMeasurement(capacity: Int, remaining: Int) =
        TouchCandidatePageMeasurement(minOf(capacity, remaining), capacity > remaining)

    private fun engine(
        dictionary: Dictionary,
        capacity: Int = 4,
        measure: (start: Int, pageControls: Boolean) -> Int = { _, _ -> capacity },
    ) = BasicSkkEngine(
        dictionary, RegistrationPolicy(enabled = true),
        touchCandidatePageCapacityProvider = { items, start, _, pageControls ->
            pageMeasurement(measure(start, pageControls), items.size - start)
        },
    ).also {
        it.dispatch(BasicSkkAction.SetTouchPrediction(true))
        it.dispatch(BasicSkkAction.StartReading)
        it.dispatch(BasicSkkAction.Text("ka", interpretCommands = false))
    }

    @Test fun `最初は16件だけ取得し保存済みのページ間では検索しない`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary)
        assertEquals(listOf(16), dictionary.queries.map { it.limit })
        repeat(3) { engine.dispatch(BasicSkkAction.NextCandidatePage) }
        assertEquals(12, engine.currentView.prediction!!.pageStart)
        assertEquals(1, dictionary.queries.size)
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        assertEquals(listOf(16, 32), dictionary.queries.map { it.limit })
        assertEquals(16, engine.currentView.prediction!!.pageStart)
        engine.dispatch(BasicSkkAction.PreviousCandidatePage)
        assertEquals(12, engine.currentView.prediction!!.pageStart)
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        assertEquals(2, dictionary.queries.size)
    }

    @Test fun `六件のページは保存済みの六件なら検索せず四件なら不足分を取得する`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary, 6)
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        assertEquals(6, engine.currentView.prediction!!.pageStart)
        assertEquals(6, engine.currentView.prediction!!.pageSize)
        assertEquals(listOf(16), dictionary.queries.map { it.limit })

        engine.dispatch(BasicSkkAction.NextCandidatePage)
        val next = engine.currentView.prediction!!
        assertEquals(listOf(16, 32), dictionary.queries.map { it.limit })
        assertEquals(12, next.pageStart)
        assertEquals((12..17).map { "か候補$it" },
            next.items.subList(next.pageStart, next.pageStart + next.pageSize).map { it.committedText })
    }

    @Test fun `広い先頭ページは取得済みの候補を先に表示して空きがある間だけ取得する`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary, 40)
        assertEquals(16, engine.currentView.prediction!!.pageSize)
        assertEquals(listOf(16), dictionary.queries.map { it.limit })

        assertTrue(engine.canExtendPredictionFirstPage())
        assertEquals(32, engine.extendPredictionFirstPage().prediction!!.pageSize)
        assertTrue(engine.canExtendPredictionFirstPage())
        assertEquals(40, engine.extendPredictionFirstPage().prediction!!.pageSize)
        assertFalse(engine.canExtendPredictionFirstPage())
        assertEquals(listOf(16, 32, 48), dictionary.queries.map { it.limit })
    }

    @Test fun `全候補を先頭ページに表示できる場合だけページ送りの幅を使う`() {
        val dictionary = Dictionary().apply { total = 10 }
        val engine = engine(dictionary) { _, controls -> if (controls) 8 else 10 }
        assertEquals(10, engine.currentView.prediction!!.pageSize)
        assertFalse(engine.currentView.prediction!!.canNextPage)
        assertFalse(engine.canExtendPredictionFirstPage())

        dictionary.total = 11
        engine.resetPredictionDemand()
        val first = engine.dispatch(BasicSkkAction.RefreshPrediction).view.prediction!!
        assertEquals(8, first.pageSize)
        assertTrue(first.canNextPage)
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        assertEquals(8, engine.currentView.prediction!!.pageStart)
        assertEquals(3, engine.currentView.prediction!!.pageSize)
        assertEquals(listOf(16, 16), dictionary.queries.map { it.limit })
    }

    @Test fun `一度の次ページ操作で必要な範囲を取得して辞書末尾で止まる`() {
        val dictionary = Dictionary().apply { total = 36 }
        val engine = engine(dictionary) { start, _ -> if (start == 0) 10 else 40 }
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        val next = engine.currentView.prediction!!
        assertEquals(listOf(16, 32, 48), dictionary.queries.map { it.limit })
        assertEquals(10, next.pageStart)
        assertEquals(26, next.pageSize)
        assertFalse(next.canNextPage)
        assertFalse(next.hasMore)
    }

    @Test fun `追加取得中は元のページを残し完了後に次のページへ進む`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary)
        repeat(3) { engine.dispatch(BasicSkkAction.NextCandidatePage) }
        val before = engine.currentView.prediction!!
        dictionary.pending = true
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        val pending = engine.currentView.prediction!!
        assertEquals(before.items, pending.items)
        assertEquals(12, pending.pageStart)
        assertTrue(pending.loadingMore)
        assertFalse(pending.canNextPage)
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        assertEquals(listOf(16, 32, 32), dictionary.queries.map { it.limit })
        dictionary.pending = false
        engine.dispatch(BasicSkkAction.RefreshPrediction)
        assertEquals(16, engine.currentView.prediction!!.pageStart)
        assertFalse(engine.currentView.prediction!!.loadingMore)
    }

    @Test fun `表示幅が変わっても予測の追加取得で途中の候補を飛ばさない`() {
        val dictionary = Dictionary()
        var capacity = 4
        val engine = BasicSkkEngine(dictionary, RegistrationPolicy(),
            touchCandidatePageCapacityProvider = { items, start, _, _ ->
                pageMeasurement(capacity, items.size - start)
            })
        engine.dispatch(BasicSkkAction.SetTouchPrediction(true))
        engine.dispatch(BasicSkkAction.StartReading)
        engine.dispatch(BasicSkkAction.Text("ka", interpretCommands = false))
        repeat(3) { engine.dispatch(BasicSkkAction.NextCandidatePage) }
        val initial = engine.currentView.prediction!!
        assertSame(initial, engine.repaginateTouchMenu().prediction)

        dictionary.pending = true
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        capacity = 2
        val resized = engine.repaginateTouchMenu().prediction!!
        assertEquals(12, resized.pageStart)
        assertEquals(2, resized.pageSize)
        assertTrue(resized.loadingMore)

        dictionary.pending = false
        engine.dispatch(BasicSkkAction.RefreshPrediction)
        assertEquals(14, engine.currentView.prediction!!.pageStart)
        engine.dispatch(BasicSkkAction.PreviousCandidatePage)
        assertEquals(12, engine.currentView.prediction!!.pageStart)
        assertEquals(2, engine.currentView.prediction!!.pageSize)
    }

    @Test fun `入力が変わると追加要求と古い候補を捨て16件から始める`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary)
        repeat(3) { engine.dispatch(BasicSkkAction.NextCandidatePage) }
        val stale = engine.currentView.prediction!!
        dictionary.pending = true
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        engine.dispatch(BasicSkkAction.Text("na", interpretCommands = false))
        assertTrue(engine.currentView.prediction!!.items.isEmpty())
        assertEquals(16, dictionary.queries.last().limit)
        dictionary.pending = false
        engine.dispatch(BasicSkkAction.RefreshPrediction)
        assertEquals(0, engine.currentView.prediction!!.pageStart)
        assertTrue(engine.currentView.prediction!!.items.all { it.committedText.startsWith("かな") })
        assertNull(engine.dispatch(BasicSkkAction.CommitPrediction(0, expectedView = stale)).commit)
        assertEquals("かな候補0", engine.dispatch(BasicSkkAction.CommitPrediction(0)).commit)
    }

    @Test fun `64件まで取得し最後のページで追加要求を止める`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary, 5)
        repeat(100) { engine.dispatch(BasicSkkAction.NextCandidatePage) }
        assertEquals(listOf(16, 32, 48, 64), dictionary.queries.map { it.limit })
        val view = engine.currentView.prediction!!
        assertEquals(64, view.items.size)
        assertEquals(60, view.pageStart)
        assertEquals(4, view.pageSize)
        assertFalse(view.canNextPage)
        assertFalse(view.hasMore)
    }

    @Test fun `追加取得の失敗では既知の候補を残し追加要求を停止する`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary)
        repeat(3) { engine.dispatch(BasicSkkAction.NextCandidatePage) }
        dictionary.failure = PredictionSearchFailure.UNAVAILABLE
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        assertEquals(16, engine.currentView.prediction!!.items.size)
        assertEquals(12, engine.currentView.prediction!!.pageStart)
        assertFalse(engine.currentView.prediction!!.canNextPage)
        repeat(3) { engine.dispatch(BasicSkkAction.NextCandidatePage) }
        assertEquals(2, dictionary.queries.size)
        engine.resetPredictionDemand()
        dictionary.failure = null
        engine.dispatch(BasicSkkAction.RefreshPrediction)
        assertEquals(16, dictionary.queries.last().limit)
        assertEquals(0, engine.currentView.prediction!!.pageStart)
    }
    @Test fun `追加取得の失敗後も先頭範囲の残りを次ページで選べる`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary, 6)
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        dictionary.failure = PredictionSearchFailure.RESULT_LIMIT
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        val failed = engine.currentView.prediction!!
        assertEquals(6, failed.pageStart)
        assertTrue(failed.canNextPage)
        assertEquals(PredictionSearchFailure.RESULT_LIMIT, failed.failure)

        engine.dispatch(BasicSkkAction.NextCandidatePage)
        val tail = engine.currentView.prediction!!
        assertEquals(12, tail.pageStart)
        assertEquals(4, tail.pageSize)
        assertFalse(tail.canNextPage)
        assertEquals(listOf(16, 32), dictionary.queries.map { it.limit })
        assertEquals("か候補15", engine.dispatch(BasicSkkAction.CommitPrediction(15)).commit)
    }

    @Test fun `途中から取得結果が短くなっても確定済みの候補を失わない`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary, 6)
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        dictionary.total = 5
        val current = engine.dispatch(BasicSkkAction.NextCandidatePage).view.prediction!!
        assertEquals(6, current.pageStart)
        assertEquals(16, current.items.size)
        assertTrue(current.canNextPage)
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        assertEquals(12, engine.currentView.prediction!!.pageStart)
        assertEquals(4, engine.currentView.prediction!!.pageSize)
    }

    @Test fun `登録の内部予測は独立して取得し空の登録から戻ると外側のページを復元する`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary)
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        assertEquals(4, engine.currentView.prediction!!.pageStart)
        engine.dispatch(BasicSkkAction.RegisterCandidate)
        assertNotNull(engine.currentView.registration)
        engine.dispatch(BasicSkkAction.StartReading)
        engine.dispatch(BasicSkkAction.Text("na", interpretCommands = false))
        assertEquals(0, engine.currentView.prediction!!.pageStart)
        engine.dispatch(BasicSkkAction.NextCandidatePage)
        assertEquals(4, engine.currentView.prediction!!.pageStart)
        val internal = engine.currentView.prediction!!
        engine.dispatch(BasicSkkAction.Cancel)
        engine.dispatch(BasicSkkAction.Enter)
        assertNull(engine.currentView.registration)
        assertEquals(4, engine.currentView.prediction!!.pageStart)
        assertTrue(engine.currentView.prediction!!.items.all { it.committedText.startsWith("か") })
        assertNull(engine.dispatch(BasicSkkAction.CommitPrediction(4, expectedView = internal)).commit)
        assertEquals("か候補4", engine.dispatch(BasicSkkAction.CommitPrediction(4)).commit)
    }

    @Test fun `未完了の同じ読みは通常操作後も要求を更新する`() {
        val dictionary = Dictionary().also { it.pending = true }
        val engine = engine(dictionary)
        assertEquals(1, dictionary.queries.size)
        engine.dispatch(BasicSkkAction.Left)
        assertEquals(2, dictionary.queries.size)
        assertEquals(dictionary.queries.first(), dictionary.queries.last())
        dictionary.pending = false
        engine.dispatch(BasicSkkAction.RefreshPrediction)
        assertEquals(16, engine.currentView.prediction!!.items.size)
    }

    @Test fun `辞書更新後に登録から戻ると古い取得範囲を復元せず再検索する`() {
        val dictionary = Dictionary()
        val engine = engine(dictionary)
        repeat(4) { engine.dispatch(BasicSkkAction.NextCandidatePage) }
        assertEquals(32, engine.currentView.prediction!!.items.size)
        engine.dispatch(BasicSkkAction.RegisterCandidate)
        engine.resetPredictionDemand()
        engine.dispatch(BasicSkkAction.Enter)
        assertEquals(16, engine.currentView.prediction!!.items.size)
        assertEquals(0, engine.currentView.prediction!!.pageStart)
        assertEquals(listOf(16, 32, 16), dictionary.queries.map { it.limit })
    }

}
