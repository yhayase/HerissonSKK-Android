package se.haya.skk.dictionary

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import se.haya.skk.core.PredictionHistoryEntry
import se.haya.skk.core.ScreenPredictionContext
import se.haya.skk.core.ScreenPredictionQuery
import se.haya.skk.core.ScreenPredictionRanker
import se.haya.skk.core.dictionary.DeferredDictionaryReadException

/**
 * adb shell am instrument -w -e class se.haya.skk.dictionary.PredictionHistoryMemoryAndroidTest
 * -e measurePredictionHistoryMemory true se.haya.skk.test/androidx.test.runner.AndroidJUnitRunner
 * を一行で実行します。計測結果は計装の終了結果と logcat に出力します。
 */
@RunWith(AndroidJUnit4::class)
class PredictionHistoryMemoryAndroidTest {
    @Test fun measureRetainedHistory() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("measurePredictionHistoryMemory") != "true") return
        val context = instrumentation.targetContext
        val name = "history-memory-measurement-${UUID.randomUUID()}.db"
        val repository = SQLiteDictionaryRepository(context, name)
        val direct = Executor { it.run() }
        val size = PredictionHistoryEntry.MAX_ENTRIES
        try {
            DictionaryManager(repository, direct, direct).use { manager ->
                repository.dictionaryRevision()
                seed(context, name, size)
                val ranker = ScreenPredictionRanker.load()
                val query = ScreenPredictionQuery(ScreenPredictionContext(), typed = "かな")
                manager.loadAsync()
                assertTrue(manager.status is DictionaryManagerStatus.Ready)
                fun rank() = checkNotNull(manager.rankWithPredictionHistory(ranker, query, emptyMap()))

                assertThrows(DeferredDictionaryReadException::class.java) { rank() }
                val before = retainedMemory()
                assertTrue(manager.readBlocking { rank() }.items.any { it.surface.startsWith("合成履歴") })
                val built = retainedMemory()

                var cleared: DictionaryManagerWriteResult<Unit>? = null
                manager.clearPredictionHistory { cleared = it }
                assertEquals(DictionaryManagerWriteResult.Applied(Unit), cleared)
                val afterClear = retainedMemory()
                assertTrue(repository.allPredictionHistory(repository.dictionaryRevision()).isEmpty())
                assertThrows(DeferredDictionaryReadException::class.java) { rank() }

                val line = "SKK61_MEMORY size=$size shape=FLAT sdk=${Build.VERSION.SDK_INT}" +
                    " pss_before_kb=${before.pssKb} pss_built_kb=${built.pssKb} pss_clear_kb=${afterClear.pssKb}" +
                    " heap_before_bytes=${before.heapBytes} heap_built_bytes=${built.heapBytes}" +
                    " heap_clear_bytes=${afterClear.heapBytes}"
                Log.i("PredictionHistoryMemory", line)
                instrumentation.addResults(Bundle().apply { putString("prediction_history_memory", line) })
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun seed(context: Context, name: String, size: Int) {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.beginTransaction()
            try {
                repeat(size) { index ->
                    val prefix = if (index % 8 == 0) "かな" else "べつ"
                    db.insertHistory(PredictionHistoryEntry(prefix + index, "合成履歴$index",
                        count = 1 + index % 7, lastUsedSequence = index + 1L))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private data class Memory(val pssKb: Long, val heapBytes: Long)

    private fun retainedMemory(): Memory {
        val runtime = Runtime.getRuntime()
        // 各時点で同じ回収手順を使い、プロセス全体の観測値を記録します。
        repeat(3) {
            runtime.gc()
            System.runFinalization()
        }
        return Memory(Debug.getPss(), runtime.totalMemory() - runtime.freeMemory())
    }
}
