package se.haya.skk

import androidx.test.espresso.idling.CountingIdlingResource
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** 次の実行先へ処理を渡してから現在の処理を完了し、途中の待機解除を防ぎます。 */
internal fun CountingIdlingResource.track(delegate: Executor) = Executor { task ->
    increment()
    try {
        delegate.execute {
            try {
                task.run()
            } finally {
                decrement()
            }
        }
    } catch (error: RejectedExecutionException) {
        decrement()
        throw error
    }
}
