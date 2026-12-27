package se.haya.skk.dictionary

import android.content.Context
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.haya.skk.core.PredictionCancellation
import se.haya.skk.core.PredictionCancelledException
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.ScreenPredictionContext
import se.haya.skk.core.ScreenPredictionQuery
import se.haya.skk.core.ScreenPredictionRanker
import se.haya.skk.core.dictionary.DeferredDictionaryReadException
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryCodec
import se.haya.skk.core.sync.SyncData

private val model by lazy { ScreenPredictionRanker.load() }
private val query = ScreenPredictionQuery(ScreenPredictionContext(), typed = "なつ")
private val row = PredictionHistoryEntry("なつ", "那津", count = 1000, lastUsedSequence = 1)

class PredictionHistoryCacheTest {
    private val cache = PredictionHistoryCache()

    @Test fun `構築途中の中止後は同じ公開版でも全行を読み直し完成した索引だけを再利用する`() {
        val token = Any()
        cache.publish(token, 0, 1)
        val rows = listOf(row, row.copy(surface = "奈津"), row.copy(surface = "那都"))
        val cancellation = PredictionCancellation()
        val visited = mutableListOf<Int>()
        val interrupted = object : AbstractList<PredictionHistoryEntry>() {
            override val size = rows.size
            override fun get(index: Int): PredictionHistoryEntry {
                visited.add(index)
                if (index == 1) cancellation.cancel()
                if (index >= 2) error("中止後も履歴を読み続けています")
                return rows[index]
            }
        }
        var loads = 0
        fun rank() = cache.rank(token, model, query, emptyMap()) {
            if (++loads == 1) interrupted else rows
        }
        assertThrows(PredictionCancelledException::class.java) { cancellation.run { rank() } }
        assertEquals(listOf(0, 1), visited)
        val expected = model.rank(query, history = rows)
        assertTrue(expected.items.any { it.surface == rows.last().surface })
        repeat(2) {
            val actual = PredictionCancellation().run { rank() }
            assertEquals(expected.items, actual.items)
            assertEquals(expected.hasMore, actual.hasMore)
            assertEquals(expected.zeroKind, actual.zeroKind)
            assertEquals(2, loads)
        }
    }

    @Test fun `古い構築の完了を待たずに更新し古い結果も索引も採用しない`() {
        val old = Any()
        val current = Any()
        cache.publish(old, 0, 1)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val stale = worker.submit {
                cache.rank(old, model, query, emptyMap()) {
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    listOf(row)
                }
            }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            cache.publish(current, 1, 2)
            release.countDown()
            assertTrue(assertThrows(ExecutionException::class.java) { stale.get() }.cause is PredictionCancelledException)
            var loads = 0
            cache.rank(current, model, query, emptyMap()) { loads++; emptyList() }
            assertEquals(1, loads)
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun `未適用の差分が上限を超えたら全件を読み直す`() {
        var token = Any()
        cache.publish(token, 0, 1)
        cache.rank(token, model, query, emptyMap()) { emptyList() }
        for (base in 1L..65L) {
            token = Any()
            cache.publish(token, base, base + 1, HistoryDelta(base, base + 1, listOf(row), emptyList(), false, null))
        }
        var loads = 0
        cache.rank(token, model, query, emptyMap()) { loads++; listOf(row) }
        assertEquals(1, loads)
    }

    @Test fun `複数の差分を順に適用し版の欠落や逆順では読み直す`() {
        var token = Any()
        cache.publish(token, 0, 1)
        cache.rank(token, model, query, emptyMap()) { emptyList() }
        val other = row.copy(surface = "奈津")
        fun change(base: Long, target: Long, upserts: List<PredictionHistoryEntry>, removed: List<PredictionHistoryEntry>) {
            token = Any()
            cache.publish(token, base, target, HistoryDelta(base, target, upserts, removed, false, null))
        }
        change(1, 2, listOf(row), emptyList())
        change(2, 3, listOf(other), listOf(row))
        val result = cache.rank(token, model, query, emptyMap()) { error("差分だけで更新できます") }
        assertEquals(model.rank(query, history = listOf(other)).items, result.items)
        assertTrue(result.items.any { it.surface == other.surface })
        var loads = 0
        for ((base, target) in listOf(3L to 5L, 5L to 4L, 6L to 7L)) {
            change(base, target, emptyList(), emptyList())
            cache.rank(token, model, query, emptyMap()) { loads++; emptyList() }
        }
        assertEquals(3, loads)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PredictionHistoryCacheManagerTest {
    @Test fun `抑止を伴う削除と同期反映で索引を破棄し公開版の履歴に切り替える`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "cache-${UUID.randomUUID()}.db"
        val repository = SQLiteDictionaryRepository(context, name)
        val direct = Executor { it.run() }
        val manager = DictionaryManager(repository, direct, direct)
        fun rank() = checkNotNull(manager.rankWithPredictionHistory(model, query, emptyMap())).items
        fun learn(surface: String) {
            manager.recordPredictionHistory(row.reading, surface, null, false, true, manager.captureInputWriteContext()) {
                assertEquals(PersonalWriteResult.Applied, it)
            }
        }
        try {
            repository.importSystem("system", "保存辞書", SkkDictionaryCodec.parseText("なつ /那津/"))
            manager.loadAsync()
            learn(row.surface)
            assertTrue(manager.readBlocking { rank() }.any { it.surface == row.surface })
            val origin = StoredCandidateOriginRef("system", 1, CandidateOriginKind.STORED_SYSTEM, row.reading, row.surface, null)
            manager.deleteCandidate(DeleteCandidateRequest(0, listOf(origin)), true) {
                assertEquals(PersonalWriteResult.Applied, it)
            }
            assertEquals(1, repository.listCandidateSuppressions().suppressions.size)
            assertThrows(DeferredDictionaryReadException::class.java) { rank() }
            assertEquals(model.rank(query).items, manager.readBlocking { rank() })
            learn("奈津")
            assertTrue(rank().any { it.surface == "奈津" })
            manager.withSync {
                assertTrue(manager.applySyncSnapshot(manager.syncSnapshot(), SyncData(), "a", byteArrayOf(1)))
            }
            assertThrows(DeferredDictionaryReadException::class.java) { rank() }
            assertEquals(model.rank(query).items, manager.readBlocking { rank() })
        } finally {
            manager.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun `昇格と履歴記録で再読込せず消去と公開失敗と終了では過去の結果を返さない`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "cache-${UUID.randomUUID()}.db"
        val repository = SQLiteDictionaryRepository(context, name)
        val direct = Executor { it.run() }
        var fail = false
        val manager = DictionaryManager(repository, direct, direct, loadMetadata = {
            check(!fail)
            repository.loadMetadata()
        })
        fun rank() = manager.rankWithPredictionHistory(model, query, emptyMap())
        try {
            manager.loadAsync()
            manager.readBlocking { rank() }
            val input = manager.captureInputWriteContext()
            manager.savePersonalCandidate(row.reading, SkkDictionaryCandidate(row.surface), true, input) {
                assertEquals(PersonalWriteResult.Applied, it)
            }
            manager.recordPredictionHistory(row.reading, row.surface, null, false, true, input) {
                assertEquals(PersonalWriteResult.Applied, it)
            }
            // 新しい SQLite 辞書は空のため、索引を引き継がない場合は遅延読込が発生します。
            val expected = repository.allPredictionHistory(repository.dictionaryRevision())
            assertEquals(model.rank(query, history = expected).items, checkNotNull(rank()).items)
            manager.clearPredictionHistory {}
            assertThrows(DeferredDictionaryReadException::class.java) { rank() }
            assertEquals(model.rank(query).items, manager.readBlocking { rank() }?.items)
            fail = true
            manager.recordPredictionHistory(row.reading, row.surface, null, false, true, manager.captureInputWriteContext()) {
                assertEquals(PersonalWriteResult.SavedButNotApplied, it)
            }
            assertNull(rank())
            fail = false
            manager.loadAsync()
            assertThrows(DeferredDictionaryReadException::class.java) { rank() }
            manager.readBlocking { rank() }
        } finally {
            manager.close()
            context.deleteDatabase(name)
        }
        assertNull(rank())
    }
}
