package se.haya.skk.dictionary

import android.content.Context
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.math.ceil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.ScreenPredictionContext
import se.haya.skk.core.ScreenPredictionQuery
import se.haya.skk.core.ScreenPredictionRanker
import se.haya.skk.core.ScreenPredictionResult
import se.haya.skk.core.dictionary.DeferredDictionaryReadException

/**
 * SKK_MEASURE_HISTORY_MANAGER=1 を指定し、:app:testDebugUnitTest --rerun -Probolectric.enabledSdks=30
 * --tests 'se.haya.skk.dictionary.PredictionHistoryManagerMeasurementTest' を実行します。
 * 結果 XML の SKK61_MANAGER 行に、各条件の時間と計測スレッドの割当量を出力します。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PredictionHistoryManagerMeasurementTest {
    @Test fun measureProductionRankingAndLearning() {
        if (System.getenv("SKK_MEASURE_HISTORY_MANAGER") != "1") return
        val ranker = ScreenPredictionRanker.load()
        val allocation = threadAllocationReader()
        println("SKK61_MANAGER metadata samples=$SAMPLES warmups=$WARMUPS allocation_supported=${allocation != null}")
        val prefixes = listOf("か", "かな", "かなが", "かながく", "かながくし", "かながくしゅ")
        for (size in listOf(2_000, 16_000, PredictionHistoryEntry.MAX_ENTRIES)) {
            for (shape in Shape.entries) {
                Fixture(size, shape).use { baseline ->
                    Fixture(size, shape).use { indexed ->
                        val benchmark = Comparison(size, shape, ranker, allocation, baseline, indexed)
                        benchmark.run("cold", query = { query("かな") }) {
                            baseline.reload()
                            indexed.reload()
                        }
                        benchmark.run("continuous", { query(prefixes[it % prefixes.size]) })
                        benchmark.run("one_char", { query("か") })
                        benchmark.run("continuation", { query("") })
                        benchmark.run("sentence_opening", { ScreenPredictionQuery(ScreenPredictionContext(true)) })
                        benchmark.run("save_existing", { query("かながくしゅう") },
                            learn = { learnedTerm(shape, 0) })
                        benchmark.run("save_existing_continuation", { afterLearning(learnedTerm(shape, 0)) },
                            learn = { learnedTerm(shape, 0) })
                        benchmark.assertStored(size, learnedTerm(shape, 0), 2 * (WARMUPS + SAMPLES) + 1)

                        // 新規学習では両経路へ同じ語を一度ずつ保存し、上限時の押し出しも通します。
                        benchmark.run("save_new", { afterLearning(learnedTerm(shape, it + 1)) },
                            learn = { learnedTerm(shape, it + 1) })
                        val appended = size + (SAMPLES + WARMUPS) * LEARNED_ROWS
                        benchmark.assertStored(minOf(appended, PredictionHistoryEntry.MAX_ENTRIES),
                            learnedTerm(shape, WARMUPS + SAMPLES), 1,
                            evicted = (appended - PredictionHistoryEntry.MAX_ENTRIES).coerceAtLeast(0))
                    }
                }
            }
        }
    }

    @Test fun `カタカナを学習した直後に全履歴を読み込まずに照会できます`() {
        Fixture(20, Shape.KATAKANA_MIXED).use { fixture ->
            val manager = fixture.manager
            val ranker = ScreenPredictionRanker.load()
            val term = learnedTerm(Shape.KATAKANA_MIXED, 1)
            val request = query(term.reading)
            fun rank() = checkNotNull(manager.rankWithPredictionHistory(ranker, request, emptyMap()))

            assertTrue(manager.readBlocking { rank() }.items.none { it.surface == term.surface })
            repeat(2) {
                var saved: PersonalWriteResult? = null
                manager.recordPredictionHistory(term.reading, term.surface, PREVIOUS, term.katakana,
                    true, manager.captureInputWriteContext(), suffix = PREVIOUS) { saved = it }
                assertEquals(PersonalWriteResult.Applied, saved)
                val result = rank()
                val expected = ranker.rank(request, history = fixture.history())
                assertEquals(expected.items, result.items)
                assertEquals(expected.hasMore, result.hasMore)
                assertEquals(expected.zeroKind, result.zeroKind)
                assertTrue(result.items.any { it.surface == term.surface })
                assertThrows(DeferredDictionaryReadException::class.java) { manager.allPredictionHistory() }
            }
        }
    }

    private class Comparison(
        private val size: Int,
        private val shape: Shape,
        private val ranker: ScreenPredictionRanker,
        private val allocation: (() -> Long)?,
        private val baseline: Fixture,
        private val indexed: Fixture,
    ) {
        fun run(
            scenario: String,
            query: (Int) -> ScreenPredictionQuery,
            learn: ((Int) -> LearnedTerm)? = null,
            prepare: () -> Unit = {},
        ) {
            val baseSamples = ArrayList<Sample>(SAMPLES)
            val indexSamples = ArrayList<Sample>(SAMPLES)
            val label = "size=$size shape=${shape.name} scenario=$scenario"
            repeat(WARMUPS + SAMPLES) { iteration ->
                prepare()
                val request = query(iteration)
                val term = learn?.invoke(iteration)
                val base: Trial
                val index: Trial
                if (iteration % 2 == 0) {
                    base = measure(baseline, request, term, useIndex = false)
                    index = measure(indexed, request, term, useIndex = true)
                } else {
                    index = measure(indexed, request, term, useIndex = true)
                    base = measure(baseline, request, term, useIndex = false)
                }
                assertEquals(label, base.result.items, index.result.items)
                assertEquals(label, base.result.hasMore, index.result.hasMore)
                assertEquals(label, base.result.zeroKind, index.result.zeroKind)
                if (term != null) {
                    val learned = if (request.typed == term.reading) index.result else checkNotNull(
                        indexed.manager.rankWithPredictionHistory(ranker, query(term.reading), emptyMap()),
                    )
                    assertTrue(label, learned.items.any { it.surface == term.surface })
                    // 現世代の全履歴は未読込のままです。照会を読み込みの再試行なしで完了できることも計測中に検証します。
                    assertThrows(DeferredDictionaryReadException::class.java) { indexed.manager.allPredictionHistory() }
                }
                if (iteration >= WARMUPS) {
                    baseSamples += base.sample
                    indexSamples += index.sample
                }
            }
            report(label, "baseline", baseSamples)
            report(label, "indexed", indexSamples)
            println("SKK61_MANAGER parity $label result=pass no_deferred_read_after_save=${learn != null}")
        }

        fun assertStored(expectedSize: Int, term: LearnedTerm, count: Int, evicted: Int = 0) {
            val rows = baseline.history()
            assertEquals(rows, indexed.history())
            assertEquals(expectedSize, rows.size)
            val learned = rows.filter { it.reading == term.reading && it.surface == term.surface }
            assertEquals(LEARNED_ROWS, learned.size)
            assertTrue(learned.all { it.count == count })
            assertEquals(term.katakana, learned.single { it.previousWord == null && it.suffix == null }.katakana)
            if (evicted > 0) assertEquals(evicted + 1L, rows.minOf { it.lastUsedSequence })
            println("SKK61_MANAGER storage size=$size shape=${shape.name} rows=$expectedSize evicted_rows=$evicted")
        }

        private fun measure(
            fixture: Fixture,
            request: ScreenPredictionQuery,
            term: LearnedTerm?,
            useIndex: Boolean,
        ): Trial {
            val manager = fixture.manager
            val input = term?.let { manager.captureInputWriteContext() }
            val before = allocation?.invoke()
            val started = System.nanoTime()
            var saved: PersonalWriteResult? = null
            if (term != null) {
                // 両経路で本番の保存と公開を通し、次の予測で索引の有無だけを比較します。
                manager.recordPredictionHistory(term.reading, term.surface, PREVIOUS, term.katakana,
                    true, checkNotNull(input), suffix = PREVIOUS) { saved = it }
            }
            val result = if (useIndex) {
                if (term == null) manager.readBlocking { manager.rankWithPredictionHistory(ranker, request, emptyMap()) }
                else manager.rankWithPredictionHistory(ranker, request, emptyMap())
            } else {
                // 比較用に、現在の辞書管理器から全履歴を同期取得し、SKK 候補を渡さずリストで順位付けします。
                manager.readBlocking { ranker.rank(request, history = manager.allPredictionHistory()) }
            }
            val elapsed = System.nanoTime() - started
            val after = allocation?.invoke()
            if (term != null) assertEquals(PersonalWriteResult.Applied, saved)
            return Trial(checkNotNull(result), Sample(elapsed,
                if (before != null && after != null && before >= 0 && after >= before) after - before else null))
        }
    }

    private class Fixture(size: Int, shape: Shape) : Closeable {
        private val context: Context = RuntimeEnvironment.getApplication()
        private val name = "history-manager-measurement-${UUID.randomUUID()}.db"
        private val repository = SQLiteDictionaryRepository(context, name)
        private val direct = Executor { it.run() }
        val manager = DictionaryManager(repository, direct, direct)

        init {
            try {
                repository.dictionaryRevision()
                context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                    db.beginTransaction()
                    try {
                        val synthetic = size - LEARNED_ROWS
                        repeat(synthetic) { db.insertHistory(shape.row(it)) }
                        val term = learnedTerm(shape, 0)
                        val entry = PredictionHistoryEntry(term.reading, term.surface, lastUsedSequence = size.toLong())
                        db.insertHistory(entry.copy(katakana = term.katakana))
                        db.insertHistory(entry.copy(previousWord = PREVIOUS))
                        for (length in 1..PREVIOUS.length) db.insertHistory(entry.copy(suffix = PREVIOUS.takeLast(length)))
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
                assertEquals(size, history().size)
                reload()
            } catch (failure: Throwable) {
                close()
                throw failure
            }
        }

        fun reload() {
            manager.loadAsync()
            assertTrue(manager.status is DictionaryManagerStatus.Ready)
        }

        fun history() = repository.allPredictionHistory(repository.dictionaryRevision())

        override fun close() {
            try {
                manager.close()
            } finally {
                context.deleteDatabase(name)
            }
        }
    }

    private enum class Shape {
        FLAT, CONTEXT_MIXED, KATAKANA_MIXED;

        fun row(index: Int): PredictionHistoryEntry {
            val term = if (this == FLAT) index else index / 8
            val prefix = if (term % 8 == 0) "かな" else "べつ"
            val reading = prefix + term
            val base = PredictionHistoryEntry(reading, "合成履歴$term", count = 1 + term % 7,
                lastUsedSequence = index + 1L)
            if (this == FLAT) return base
            return when (index % 8) {
                0 -> base
                1 -> base.copy(previousWord = PREVIOUS)
                2 -> base.copy(suffix = "語")
                3 -> base.copy(suffix = "前語")
                4 -> base.copy(suffix = PREVIOUS)
                5 -> base.copy(opening = true)
                6 -> base.copy(previousWord = "別の語")
                else -> if (this == KATAKANA_MIXED) base.copy(
                    surface = (if (prefix == "かな") "カナ" else "ベツ") + term, katakana = true,
                ) else base.copy(suffix = "別")
            }
        }
    }

    private data class LearnedTerm(val reading: String, val surface: String, val katakana: Boolean)
    private data class Sample(val elapsedNs: Long, val allocatedBytes: Long?)
    private data class Trial(val result: ScreenPredictionResult, val sample: Sample)

    private companion object {
        const val SAMPLES = 24
        const val WARMUPS = 6
        const val PREVIOUS = "直前語"
        const val LEARNED_ROWS = 5
        val continuation = ScreenPredictionContext().afterCommit(PREVIOUS)

        fun query(typed: String) = ScreenPredictionQuery(continuation, typed)

        fun afterLearning(term: LearnedTerm) = ScreenPredictionQuery(continuation.afterCommit(term.surface))

        fun learnedTerm(shape: Shape, number: Int): LearnedTerm {
            val id = if (number == 0) "" else number.toString()
            val katakana = shape == Shape.KATAKANA_MIXED
            return LearnedTerm("かながくしゅう$id", (if (katakana) "カナガクシュウ" else "仮名学習") + id, katakana)
        }

        fun report(label: String, path: String, samples: List<Sample>) {
            for ((metric, values) in listOf(
                "total_ns" to samples.map(Sample::elapsedNs),
                "allocated_bytes" to samples.mapNotNull(Sample::allocatedBytes),
            )) {
                val ordered = values.sorted()
                if (ordered.isEmpty()) continue
                fun percentile(fraction: Double) = ordered[ceil(ordered.size * fraction).toInt() - 1]
                println("SKK61_MANAGER metric $label path=$path metric=$metric n=${ordered.size}" +
                    " median=${percentile(0.50)} p95=${percentile(0.95)} max=${ordered.last()}")
            }
        }

        fun threadAllocationReader(): (() -> Long)? = runCatching {
            // Android SDK のコンパイル時クラスパスに型を追加せず、ホスト JVM の割当カウンタを使います。
            val factory = Class.forName("java.lang.management.ManagementFactory")
            val bean = factory.getMethod("getThreadMXBean").invoke(null)
            val allocationBean = Class.forName("com.sun.management.ThreadMXBean")
            if (allocationBean.getMethod("isThreadAllocatedMemorySupported").invoke(bean) != true) return null
            if (allocationBean.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) != true) {
                allocationBean.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType)
                    .invoke(bean, true)
            }
            val threadId = Thread.currentThread().id
            val getter = allocationBean.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
            val read: () -> Long = { (getter.invoke(bean, threadId) as Number).toLong() }
            read.takeIf { it() >= 0 }
        }.getOrNull()
    }
}
