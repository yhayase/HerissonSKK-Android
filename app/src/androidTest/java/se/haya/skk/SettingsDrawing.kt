package se.haya.skk

import android.view.View
import android.view.ViewTreeObserver
import androidx.test.espresso.Espresso.onIdle
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.IdlingRegistry
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.idling.CountingIdlingResource
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matcher

/** 初回の確認または描画コールバックで画面の完了条件を確認します。 */
internal fun awaitSettingsDraw(
    matcher: Matcher<View>,
    description: String,
    ready: (View) -> Boolean,
) {
    val resource = CountingIdlingResource(description)
    var stopWatching: (() -> Unit)? = null
    onView(matcher).perform(object : ViewAction {
        override fun getConstraints() = isDisplayed()
        override fun getDescription() = description
        override fun perform(uiController: UiController, view: View) {
            if (ready(view)) return
            resource.increment()
            val observer = view.viewTreeObserver
            val listener = object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (ready(view)) {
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
    try {
        onIdle()
    } finally {
        IdlingRegistry.getInstance().unregister(resource)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { stopWatching?.invoke() }
    }
}
