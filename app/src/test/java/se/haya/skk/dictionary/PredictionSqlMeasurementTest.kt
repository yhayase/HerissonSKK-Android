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
import se.haya.skk.core.PredictionQuery
import se.haya.skk.core.PredictionSearchResult
import se.haya.skk.core.dictionary.SkkDictionaryCandidate
import se.haya.skk.core.dictionary.SkkDictionaryDocument
import se.haya.skk.core.dictionary.SkkDictionaryEncoding
import se.haya.skk.core.dictionary.SkkDictionaryEntry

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
        if (sql.trimStart().startsWith("SELECT ", ignoreCase = true)) selectCount.get()?.let { it[0]++ }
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
                                    arrayOf(entry.key, candidate.text, candidate.text, sequence--),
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
