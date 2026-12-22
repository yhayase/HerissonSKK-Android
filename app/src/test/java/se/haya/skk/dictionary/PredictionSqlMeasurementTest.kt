package se.haya.skk.dictionary

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.annotation.SQLiteMode
import org.robolectric.util.reflector.Direct
import org.robolectric.util.reflector.ForType
import org.robolectric.util.reflector.Reflector.reflector
import se.haya.skk.core.BasicSkkDictionary
import se.haya.skk.core.PredictionOptions
import se.haya.skk.core.ScreenPredictionContext
import se.haya.skk.core.ScreenPredictionQuery
import se.haya.skk.core.PredictionQuery
import se.haya.skk.input.AsyncPredictionDictionary
import se.haya.skk.input.AsyncPredictionRevision
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryDocument
import se.haya.skk.core.dictionary.SkkDictionaryEncoding
import se.haya.skk.core.dictionary.SkkDictionaryEntry
import se.haya.skk.core.dictionary.SkkDictionarySource

/**
 * API 30 の rawQueryWithFactory に到達した SELECT の要求を数えます。
 * 実 SQLite の問い合わせをそのまま実行します。物理ディスク I/O やカーソルの再充填回数は計測しません。
 */
@Implements(SQLiteDatabase::class)
class PredictionSelectCountingShadow {
    @RealObject private lateinit var database: SQLiteDatabase

    @ForType(SQLiteDatabase::class)
    interface DatabaseReflector {
        @Direct
        fun rawQueryWithFactory(
            factory: SQLiteDatabase.CursorFactory?, sql: String, args: Array<String>?,
            editTable: String?, signal: CancellationSignal?,
        ): Cursor
    }

    @Implementation
    protected fun rawQueryWithFactory(
        factory: SQLiteDatabase.CursorFactory?, sql: String, args: Array<String>?,
        editTable: String?, signal: CancellationSignal?,
    ): Cursor {
        if (sql.trimStart().let { it.startsWith("SELECT ", ignoreCase = true) || it.startsWith("WITH ", ignoreCase = true) }) selectCount.get()?.let { it[0]++ }
        return reflector(DatabaseReflector::class.java, database)
            .rawQueryWithFactory(factory, sql, args, editTable, signal)
    }

    companion object {
        private val selectCount = ThreadLocal<IntArray>()

        fun <T> measure(block: () -> T): Pair<T, Int> {
            check(selectCount.get() == null)
            val counter = intArrayOf(0)
            selectCount.set(counter)
            try {
                return block() to counter[0]
            } finally {
                selectCount.remove()
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], shadows = [PredictionSelectCountingShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PredictionSqlMeasurementTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test fun selectCounterIncludesRawAndBuilderQueries() {
        SQLiteDatabase.create(null).use { database ->
            database.execSQL("CREATE TABLE fixture (value INTEGER)")
            val (_, selects) = PredictionSelectCountingShadow.measure {
                database.rawQuery("SELECT 42", null).use { assertTrue(it.moveToFirst()) }
                database.query("fixture", arrayOf("value"), null, null, null, null, null)
                    .use { assertEquals(0, it.count) }
            }
            assertEquals(2, selects)
        }
    }

    @Test fun directEmptyPrefixesAreProbedTogether() {
        val name = "prediction-prefixes-${UUID.randomUUID()}.db"
        try {
            SQLiteDictionaryRepository(context, name).use { repository ->
                repository.importSystem("synthetic", "合成予測辞書",
                    SkkDictionaryDocument(listOf(SkkDictionaryEntry("無関係", listOf(SkkDictionaryCandidate("候補")))),
                        SkkDictionaryEncoding.UTF8))
                val direct = Executor { it.run() }
                val manager = DictionaryManager(repository, direct, direct)
                try {
                    manager.loadAsync()
                    assertTrue(manager.status is DictionaryManagerStatus.Ready)
                    val screen = ScreenPredictionQuery(
                        ScreenPredictionContext().afterDirectKana("かきくけあ"), "k", direct = true,
                        alternativePrefixes = listOf("か", "き", "く", "け", "こ", "っか", "っき", "っく", "っけ", "っこ"),
                        options = PredictionOptions.TRADITIONAL,
                    )
                    val query = PredictionQuery(screen.prefixes.first(), alternativePrefixes = screen.prefixes.drop(1),
                        commonReading = true, screen = screen)
                    assertEquals(50, screen.prefixes.size)
                    var calls = 0
                    var probes = 0
                    val delegate = object : BasicSkkDictionary by manager {
                        override fun predict(query: PredictionQuery): PredictionSearchResult {
                            calls++
                            return manager.predict(query)
                        }
                        override fun confirmedEmptyPredictions(queries: List<PredictionQuery>): Set<PredictionQuery> {
                            probes++
                            return manager.confirmedEmptyPredictions(queries)
                        }
                    }
                    fun dictionary(source: BasicSkkDictionary) = AsyncPredictionDictionary(source, direct, direct,
                        { AsyncPredictionRevision(1, 1, 1) }, predictionHistoryAllowed = false) { _, _ -> }
                    val coldResult = dictionary(delegate).use { dictionary ->
                        val before = repository.readStats.prefixReads
                        val (result, selects) = PredictionSelectCountingShadow.measure { dictionary.predict(query) }
                        assertEquals(PredictionSearchResult.ConfirmedEmpty, result)
                        assertEquals(0, calls)
                        assertEquals(2, probes)
                        assertEquals(1L, repository.readStats.prefixReads - before)
                        assertTrue("SELECT数=$selects", selects <= 10)
                        println("PREDICTION_SQL prefixes=${screen.prefixes.size} dictionary_calls=$calls " +
                            "preflight_calls=$probes repository_reads=${repository.readStats.prefixReads - before} select_requests=$selects")
                        assertEquals(result, dictionary.predict(query))
                        assertEquals(2, probes)
                        result
                    }
                    // 別の入力セッションでも公開辞書の空キャッシュを再利用します。
                    calls = 0
                    probes = 0
                    dictionary(delegate).use { dictionary ->
                        val before = repository.readStats.prefixReads
                        val (result, selects) = PredictionSelectCountingShadow.measure { dictionary.predict(query) }
                        assertEquals(PredictionSearchResult.ConfirmedEmpty, result)
                        assertEquals(0, calls)
                        assertEquals(1, probes)
                        assertEquals(0L, repository.readStats.prefixReads - before)
                        assertEquals(0, selects)
                        println("PREDICTION_SQL prefixes=${screen.prefixes.size} cache=warm dictionary_calls=$calls " +
                            "preflight_calls=$probes repository_reads=0 select_requests=$selects")
                    }
                    // 空判定を使わず、独立した辞書キャッシュで全分岐を検索した結果とも比較します。
                    SQLiteDictionaryRepository(context, name).use { baselineRepository ->
                        DictionaryManager(baselineRepository, direct, direct).use { baselineManager ->
                            baselineManager.loadAsync()
                            assertTrue(baselineManager.status is DictionaryManagerStatus.Ready)
                            val baseline = object : BasicSkkDictionary by baselineManager {
                                override fun confirmedEmptyPredictions(queries: List<PredictionQuery>) = emptySet<PredictionQuery>()
                            }
                            dictionary(baseline).use {
                                val before = baselineRepository.readStats.prefixReads
                                assertEquals(coldResult, it.predict(query))
                                assertEquals(50L, baselineRepository.readStats.prefixReads - before)
                            }
                        }
                    }
                } finally {
                    manager.close()
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun emptyProbePreservesHitsHistoryFallbackAndInvalidBudget() {
        val name = "prediction-prefixes-mixed-${UUID.randomUUID()}.db"
        try {
            SQLiteDictionaryRepository(context, name).use { repository ->
                repository.importSystem("synthetic", "合成予測辞書",
                    SkkDictionaryDocument(listOf(
                        SkkDictionaryEntry("かな", listOf(SkkDictionaryCandidate("候補"))),
                        SkkDictionaryEntry("#", listOf(SkkDictionaryCandidate("#0個"))),
                    ), SkkDictionaryEncoding.UTF8))
                context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                    db.execSQL("INSERT INTO candidate_usage(entry_key,template_text,okuri_condition,committed_text,last_used_sequence,date_expression) VALUES ('履歴','消失','','消失',1,0)")
                }
                val fallback = SkkDictionarySource("fallback", 1, listOf(
                    SkkDictionaryEntry("予備", listOf(SkkDictionaryCandidate("予備候補"))),
                ))
                val queries = listOf(PredictionQuery("か"), PredictionQuery("履"), PredictionQuery("予"),
                    PredictionQuery("空"), PredictionQuery("無効", workLimit = 0))
                val revision = repository.dictionaryRevision()
                val (empty, selects) = PredictionSelectCountingShadow.measure {
                    repository.confirmedEmptyPredictions(queries, revision, listOf(fallback))
                }
                assertEquals(setOf(queries[3]), empty)
                assertTrue("SELECT数=$selects", selects <= 4)
                assertEquals(PredictionSearchResult.ConfirmedEmpty, repository.predict(queries[3], revision, listOf(fallback)))
                assertTrue(repository.predict(queries[0], revision, listOf(fallback)) is PredictionSearchResult.Ready)
                assertTrue(repository.predict(queries[2], revision, listOf(fallback)) is PredictionSearchResult.Ready)
                val direct = Executor { it.run() }
                val manager = DictionaryManager(repository, direct, direct)
                try {
                    manager.loadAsync()
                    val numeric = PredictionQuery("12")
                    val checks = listOf(numeric, queries[0], queries[3])
                    assertEquals(setOf(queries[3]), manager.readBlocking { manager.confirmedEmptyPredictions(checks) })
                    assertTrue(manager.readBlocking { manager.predict(numeric) } is PredictionSearchResult.Ready)
                } finally {
                    manager.close()
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun syntheticPredictionSelects() {
        for ((readings, candidates) in listOf(1 to 1, 1 to 64, 8 to 8, 64 to 1, 65 to 1, 8 to 1, 16 to 1)) {
            for (history in listOf(false, true)) {
                runFixture(readings, candidates, history)
            }
        }
    }

    private fun runFixture(readings: Int, candidates: Int, history: Boolean) {
        val name = "prediction-measurement-${UUID.randomUUID()}.db"
        val entries = List(readings) { reading ->
            SkkDictionaryEntry("かな" + reading.toString().padStart(3, '0'),
                List(candidates) { candidate -> SkkDictionaryCandidate("候補${reading}_$candidate") })
        }
        val query = PredictionQuery("かな", limit = 64)
        try {
            SQLiteDictionaryRepository(context, name).use { repository ->
                repository.importSystem("synthetic", "合成予測辞書",
                    SkkDictionaryDocument(entries, SkkDictionaryEncoding.UTF8))
                if (history) {
                    context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                        var sequence = (readings * candidates).toLong()
                        entries.forEach { entry ->
                            entry.candidates.forEach { candidate ->
                                db.execSQL(
                                    "INSERT INTO candidate_usage(entry_key,template_text,okuri_condition,committed_text,last_used_sequence,date_expression) VALUES (?,?, '',?,?,0)",
                                    arrayOf<Any>(entry.key, candidate.text, candidate.text, sequence--),
                                )
                            }
                        }
                    }
                }
                // メタデータ取得・取り込み・履歴準備は集計区間外です。OS キャッシュは制御しません。
                val direct = Executor { it.run() }
                val manager = DictionaryManager(repository, direct, direct)
                try {
                    manager.loadAsync()
                    assertTrue(manager.status is DictionaryManagerStatus.Ready)
                    var calls = 0
                    fun predict(): PredictionSearchResult {
                        calls++
                        return manager.predict(query)
                    }
                    val before = repository.readStats.prefixReads
                    val (cold, coldSelects) = PredictionSelectCountingShadow.measure {
                        manager.readBlocking { predict() }
                    }
                    val coldReads = repository.readStats.prefixReads - before
                    val coldCalls = calls
                    val ready = cold as PredictionSearchResult.Ready
                    assertEquals(minOf(64, readings * candidates), ready.items.size)
                    assertEquals(readings * candidates > 64, ready.hasMore)
                    val expected = entries.flatMap { entry -> entry.candidates.mapIndexed { index, candidate -> Triple(entry.key, index, candidate.text) } }.take(64)
                    assertEquals(expected, ready.items.map { Triple(it.historyTarget.readingKey, it.candidateOrder, it.committedText) })
                    ready.items.forEach { item ->
                        assertEquals(listOf("synthetic"), item.candidate.selection!!.origins.map { it.dictionaryId })
                    }
                    val selectLimit = when {
                        readings <= 16 && candidates == 1 -> 8
                        readings <= 8 -> 20
                        else -> 20
                    }
                    assertTrue("readings=$readings candidates=$candidates history=$history SELECT数=$coldSelects", coldSelects <= selectLimit)
                    calls = 0
                    val warmBefore = repository.readStats.prefixReads
                    val (warm, warmSelects) = PredictionSelectCountingShadow.measure { predict() }
                    val warmReads = repository.readStats.prefixReads - warmBefore
                    assertEquals(cold, warm)
                    assertEquals(0L, warmReads)
                    assertEquals(0, warmSelects)
                    println("PREDICTION_SQL readings=$readings candidates_per_reading=$candidates history=$history " +
                        "prefix=${query.prefix} limit=${query.limit} returned=${ready.items.size} has_more=${ready.hasMore} " +
                        "cache=cold dictionary_calls=$coldCalls repository_reads=$coldReads select_requests=$coldSelects")
                    println("PREDICTION_SQL readings=$readings candidates_per_reading=$candidates history=$history " +
                        "prefix=${query.prefix} limit=${query.limit} returned=${ready.items.size} has_more=${ready.hasMore} " +
                        "cache=warm dictionary_calls=$calls repository_reads=$warmReads select_requests=$warmSelects")
                } finally {
                    manager.close()
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
