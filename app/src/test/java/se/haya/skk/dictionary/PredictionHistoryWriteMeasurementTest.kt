package se.haya.skk.dictionary

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.locks.LockSupport
import kotlin.math.ceil
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.PredictionQuery

/**
 * SKK_MEASURE_HISTORY_WRITES=1 ./gradlew :app:testDebugUnitTest --rerun -Probolectric.enabledSdks=30
 * --tests 'se.haya.skk.dictionary.PredictionHistoryWriteMeasurementTest' を一行で実行します。
 * 結果 XML の HISTORY_WRITE 行に、各条件の中央値と p95 をミリ秒で出力します。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PredictionHistoryWriteMeasurementTest {
    @Test fun measureHistoryWrites() {
        if (System.getenv("SKK_MEASURE_HISTORY_WRITES") != "1") return
        val context: Context = RuntimeEnvironment.getApplication()
        val reader = Executors.newSingleThreadExecutor()
        try {
            val capacity = PredictionHistoryEntry.MAX_ENTRIES
            for ((size, tied) in listOf(2_000 to false, 16_000 to false, capacity to false, capacity to true)) {
                for (update in listOf(true, false)) {
                    for (withContext in listOf(false, true)) {
                        measure(context, reader, size, tied, update, withContext)
                    }
                }
            }
        } finally {
            reader.shutdownNow()
        }
    }

    private fun measure(context: Context, reader: ExecutorService, size: Int, tied: Boolean, update: Boolean,
                        withContext: Boolean) {
        val name = "history-write-measurement-${UUID.randomUUID()}.db"
        val previousWord = "前".takeIf { withContext }
        val suffix = "甲😀乙".takeIf { withContext }
        val targetSequence = if (tied) 1L else size.toLong()
        val target = PredictionHistoryEntry("かくてい", "確定", lastUsedSequence = targetSequence)
        val targets = if (withContext) listOf(target, target.copy(previousWord = previousWord),
            target.copy(suffix = "乙"), target.copy(suffix = "😀乙"), target.copy(suffix = suffix)) else listOf(target)
        val victims = if (update) 0 else (size + targets.size - PredictionHistoryEntry.MAX_ENTRIES).coerceAtLeast(0)
        try {
            SQLiteDictionaryRepository(context, name).use { repository ->
                repository.dictionaryRevision()
                context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                    db.writeFixture {
                        insertFixtureRows(db, size - (if (update) targets.size else 0), tied)
                        if (update) targets.forEach { db.insertHistory(it) }
                    }
                    fun save(mayWrite: () -> Boolean) {
                        repository.recordPredictionHistory(target.reading, target.surface, previousWord, false, suffix,
                            mayWrite = mayWrite)
                    }
                    fun reset() = db.writeFixture {
                        if (update) {
                            db.execSQL("UPDATE prediction_history SET uses=1, sequence=?, delta_increments=0 WHERE reading=?",
                                arrayOf<Any>(targetSequence, target.reading))
                        } else {
                            db.delete("prediction_history", "reading=?", arrayOf(target.reading))
                            if (victims > 0) insertFixtureRows(db, victims, tied)
                        }
                        check(db.scalar("SELECT COUNT(*) FROM prediction_history") == size.toLong())
                    }

                    // 保存時間は競合なしで測ります。データの準備と復元は計測区間外です。
                    val saves = samples(::reset) {
                        val start = System.nanoTime()
                        save { true }
                        System.nanoTime() - start
                    }
                    val query = PredictionQuery("けんさく")
                    val waits = samples(::reset) {
                        queuedSearchWait(reader, repository, query, ::save)
                    }
                    println("HISTORY_WRITE rows=$size tied=$tied update=$update context=$withContext victims=$victims " +
                        "samples=$SAMPLES save_median_ms=${millis(median(saves))} save_p95_ms=${millis(p95(saves))} " +
                        "wait_median_ms=${millis(median(waits))} wait_p95_ms=${millis(p95(waits))}")
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private inline fun SQLiteDatabase.writeFixture(write: () -> Unit) {
        beginTransaction()
        try {
            write()
            setTransactionSuccessful()
        } finally {
            endTransaction()
        }
    }

    private fun insertFixtureRows(db: SQLiteDatabase, count: Int, tied: Boolean) {
        db.execSQL("""
            WITH RECURSIVE rows(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM rows WHERE n<?)
            INSERT INTO prediction_history (rowid,reading,surface,previous_word,uses,sequence,katakana,suffix,opening)
            SELECT n,'よみ' || n,'語' || n,'',1,${if (tied) "1" else "n"},0,'',0 FROM rows
        """.trimIndent(), arrayOf(count))
    }

    private fun queuedSearchWait(reader: ExecutorService, repository: SQLiteDictionaryRepository, query: PredictionQuery,
                                 save: (() -> Boolean) -> Unit): Long {
        val writeEntered = CountDownLatch(1)
        val searchStarting = CountDownLatch(1)
        lateinit var searchThread: Thread
        var writeResumedAt = 0L
        val search = reader.submit(Callable {
            check(writeEntered.await(10, SECONDS))
            searchThread = Thread.currentThread()
            searchStarting.countDown()
            synchronized(repository) {
                val acquiredAt = System.nanoTime()
                repository.predict(query, repository.dictionaryRevision())
                acquiredAt - writeResumedAt
            }
        })
        save {
            writeEntered.countDown()
            check(searchStarting.await(10, SECONDS))
            val deadline = System.nanoTime() + SECONDS.toNanos(10)
            while (searchThread.state != Thread.State.BLOCKED) {
                check(System.nanoTime() < deadline) { "検索スレッドがリポジトリーのロックを待機しませんでした" }
                LockSupport.parkNanos(10_000)
            }
            // 検索が待機してから保存を再開します。待ち時間に検索処理と待機の準備は含めません。
            writeResumedAt = System.nanoTime()
            true
        }
        return search.get(10, SECONDS)
    }

    private fun samples(reset: () -> Unit, measure: () -> Long): List<Long> = List(WARMUPS + SAMPLES) {
        measure().also { reset() }
    }.drop(WARMUPS).sorted()

    private fun median(sorted: List<Long>) = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2.0
    private fun p95(sorted: List<Long>) = sorted[ceil(sorted.size * 0.95).toInt() - 1].toDouble()
    private fun millis(nanos: Double) = String.format(Locale.ROOT, "%.3f", nanos / 1_000_000)

    companion object {
        private const val WARMUPS = 15
        private const val SAMPLES = 50
    }
}
