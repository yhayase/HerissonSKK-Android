package se.haya.skk

import android.view.View
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Swipe
import androidx.test.espresso.action.Swiper
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import org.junit.Assert.assertEquals

/** ジェスチャーを一度だけ送信して、入力の失敗を報告します。 */
internal fun swipeOnce(
    description: String,
    start: (View) -> FloatArray,
    end: (View) -> FloatArray,
): ViewAction = object : ViewAction {
    override fun getConstraints() = isDisplayed()
    override fun getDescription() = description
    override fun perform(uiController: UiController, view: View) {
        assertEquals(description, Swiper.Status.SUCCESS, Swipe.SLOW.sendSwipe(
            uiController, start(view), end(view), Press.FINGER.describePrecision(),
        ))
    }
}
