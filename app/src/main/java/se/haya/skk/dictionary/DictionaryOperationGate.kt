package se.haya.skk.dictionary

import se.haya.skk.sync.NetworkWait
import se.haya.skk.sync.NetworkWaitException
import java.util.concurrent.Executor
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 同期と一括更新の公開までを排他します。入力用の直列キューには待機処理を積みません。 */
internal class DictionaryOperationGate(private val serial: Executor) {
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    private var busy = false
    private val pending = ArrayDeque<() -> Unit>()

    fun <T> withSync(block: () -> T): T {
        lock.withLock {
            while (busy) idle.await()
            busy = true
        }
        return try {
            block()
        } finally {
            release()
        }
    }

    data class Preflight(val allowed: Boolean, val networkWait: NetworkWait? = null)

    fun execute(preflight: (() -> Boolean)? = null, write: (Preflight) -> Unit) {
        val start = {
            if (preflight == null) submit(Preflight(true), write)
            else kotlin.concurrent.thread(name = "dictionary-preflight") {
                val result = runCatching(preflight)
                submit(Preflight(result.getOrDefault(false), (result.exceptionOrNull() as? NetworkWaitException)?.reason), write)
            }
            Unit
        }
        lock.withLock {
            if (busy) {
                pending.addLast(start)
                return
            }
            busy = true
        }
        start()
    }

    private fun submit(result: Preflight, write: (Preflight) -> Unit) {
        var started = false
        try {
            serial.execute {
                started = true
                try {
                    write(result)
                } finally {
                    release()
                }
            }
        } catch (error: RuntimeException) {
            if (!started) release()
            throw error
        }
    }

    private fun release() {
        val next = lock.withLock {
            pending.removeFirstOrNull() ?: run {
                busy = false
                idle.signal()
                return
            }
        }
        next()
    }
}
