package se.haya.skk

import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.test.espresso.Espresso.onIdle
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.IdlingRegistry
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.idling.CountingIdlingResource
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matcher
import java.util.concurrent.atomic.AtomicReference

/** 初回の確認または描画コールバックで画面の完了条件を確認します。 */
internal fun awaitSettingsDraw(
    matcher: Matcher<View>,
    stage: String,
    expected: String,
    observe: (View) -> String = { "enabled=${it.isEnabled}, text=${(it as? TextView)?.text}" },
    ready: (View) -> Boolean,
) {
    val resource = CountingIdlingResource(stage)
    val lastObserved = AtomicReference("対象ビューをまだ取得していません")
    fun observedReady(view: View): Boolean {
        lastObserved.set(observe(view))
        return ready(view)
    }
    var stopWatching: (() -> Unit)? = null
    try {
        onView(matcher).perform(object : ViewAction {
            override fun getConstraints() = isDisplayed()
            override fun getDescription() = stage
            override fun perform(uiController: UiController, view: View) {
                if (observedReady(view)) return
                resource.increment()
                val observer = view.viewTreeObserver
                val listener = object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (observedReady(view)) {
                            observer.removeOnPreDrawListener(this)
                            resource.decrement()
                        }
                        return true
                    }
                }
                observer.addOnPreDrawListener(listener)
                stopWatching = { if (observer.isAlive) observer.removeOnPreDrawListener(listener) }
            }
        })
        IdlingRegistry.getInstance().register(resource)
        onIdle()
    } catch (failure: Exception) {
        throw AssertionError("$stage の期待値=$expected、最後の観測値=${lastObserved.get()}", failure)
    } finally {
        IdlingRegistry.getInstance().unregister(resource)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { stopWatching?.invoke() }
    }
}
