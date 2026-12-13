package se.haya.skk

import android.app.Activity
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertTrue

/** 画面を閉じる操作の前に監視を登録し、対象 Activity の破棄まで待ちます。 */
internal fun awaitSettingsFinished(activityClass: Class<out Activity>, stage: String, action: () -> Unit) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
    val destroyed = CountDownLatch(1)
    val lastStage = AtomicReference<Stage>()
    var resumedActivities = emptyList<String>()
    var callback: ActivityLifecycleCallback? = null
    instrumentation.runOnMainSync {
        val resumed = lifecycle.getActivitiesInStage(Stage.RESUMED)
        resumedActivities = resumed.map { it.javaClass.simpleName }
        val activity = resumed.singleOrNull(activityClass::isInstance)
            ?: return@runOnMainSync
        lastStage.set(lifecycle.getLifecycleStageOf(activity))
        val monitor = ActivityLifecycleCallback { changed, observed ->
            if (changed === activity) {
                lastStage.set(observed)
                if (observed == Stage.DESTROYED) destroyed.countDown()
            }
        }
        lifecycle.addLifecycleCallback(monitor)
        callback = monitor
    }
    val monitor = callback ?: throw AssertionError(
        "$stage の操作前の期待値=${activityClass.simpleName} が RESUMED、観測値=$resumedActivities",
    )
    try {
        action()
        val closed = destroyed.await(15, TimeUnit.SECONDS)
        assertTrue("$stage のライフサイクルの期待値=DESTROYED、最後の観測値=${lastStage.get()}", closed)
    } finally {
        instrumentation.runOnMainSync { lifecycle.removeLifecycleCallback(monitor) }
    }
}
