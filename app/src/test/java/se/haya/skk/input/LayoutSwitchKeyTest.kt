package se.haya.skk.input

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import se.haya.skk.R
import se.haya.skk.settings.ScreenKeyboardLayout
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class LayoutSwitchKeyTest {
    private class Fixture(adjust: Boolean = true, keyWidth: Int = 100, keyHeight: Int = 100) {
        val calls = mutableListOf<String>()
        var current = true
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val key = LayoutSwitchKey(activity, ScreenKeyboardLayout.QWERTY,
            { calls += "layout" }, { calls += "ime" },
            if (adjust) ({ calls += "adjust" }) else null, { current }, { calls += "settings" })
        val root = FrameLayout(activity)
        init {
            root.addView(key, FrameLayout.LayoutParams(keyWidth, keyHeight))
            activity.setContentView(root)
            root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 400, 400)
            assertTrue(key.isAttachedToWindow)
        }
        fun settingsBoundary(): Float {
            val bounds = key.guideBounds!!
            val location = IntArray(2).also { key.getLocationOnScreen(it) }
            return (bounds.left - location[0] + bounds.width() / 3 * 2).toFloat()
        }
        fun touch(action: Int, x: Float = 50f, y: Float = 50f) {
            val now = SystemClock.uptimeMillis()
            MotionEvent.obtain(now, now, action, x, y, 0).also { key.dispatchTouchEvent(it); it.recycle() }
        }
    }

    @Test fun `タップと各方向は離した時だけ一度確定する`() {
        for ((point, expected) in listOf(
            (50f to 50f) to listOf("layout"),
            (130f to 50f) to listOf("ime"),
            (220f to 50f) to listOf("settings"),
            (50f to -30f) to listOf("adjust"),
            (-30f to 50f) to emptyList(),
            (50f to 130f) to emptyList(),
        )) {
            val f = Fixture()
            f.touch(MotionEvent.ACTION_DOWN)
            assertTrue(f.key.isGuideShowing)
            f.touch(MotionEvent.ACTION_MOVE, point.first, point.second)
            assertTrue(f.calls.isEmpty())
            f.touch(MotionEvent.ACTION_UP, point.first, point.second)
            f.touch(MotionEvent.ACTION_UP, point.first, point.second)
            assertEquals(expected, f.calls)
            assertFalse(f.key.isGuideShowing)
        }
    }

    @Test fun `設定から地球へ戻せて境界の小さな揺れでは選択が変わらない`() {
        for (adjust in listOf(true, false)) {
            val f = Fixture(adjust)
            val hysteresis = 2 * f.key.resources.displayMetrics.density
            f.touch(MotionEvent.ACTION_DOWN)
            val boundary = f.settingsBoundary()
            f.touch(MotionEvent.ACTION_MOVE, boundary + hysteresis, 50f)
            assertTrue(f.calls.isEmpty())
            f.touch(MotionEvent.ACTION_UP, boundary - hysteresis, 50f)
            assertEquals(listOf("settings"), f.calls)
            f.calls.clear()
            f.touch(MotionEvent.ACTION_DOWN)
            f.touch(MotionEvent.ACTION_MOVE, boundary + hysteresis, 50f)
            f.touch(MotionEvent.ACTION_MOVE, boundary - hysteresis - 1f, 50f)
            f.touch(MotionEvent.ACTION_UP, boundary - hysteresis - 1f, 50f)
            assertEquals(listOf("ime"), f.calls)
            f.calls.clear()
            f.touch(MotionEvent.ACTION_DOWN)
            f.touch(MotionEvent.ACTION_MOVE, boundary + hysteresis - 1f, 50f)
            f.touch(MotionEvent.ACTION_UP, boundary + hysteresis - 1f, 50f)
            assertEquals(listOf("ime"), f.calls)
        }
    }

    @Test fun `設定への履歴移動もキャンセルと無効化で実行せずアクセシビリティも無効にする`() {
        for (cancel in listOf<(Fixture) -> Unit>(
            { it.touch(MotionEvent.ACTION_CANCEL) }, { it.touch(MotionEvent.ACTION_POINTER_DOWN) },
            { it.key.isEnabled = false }, { it.current = false }, { it.key.dispose() },
        )) {
            val f = Fixture()
            f.touch(MotionEvent.ACTION_DOWN)
            f.touch(MotionEvent.ACTION_MOVE, 220f, 50f)
            cancel(f)
            f.touch(MotionEvent.ACTION_UP, 220f, 50f)
            assertTrue(f.calls.isEmpty())
            assertFalse(f.key.isGuideShowing)
        }
        val f = Fixture()
        f.key.isEnabled = false
        assertFalse(f.key.performAccessibilityAction(R.id.layout_switch_settings, null))
        assertTrue(f.calls.isEmpty())
        f.key.isEnabled = true
        f.touch(MotionEvent.ACTION_DOWN)
        val now = SystemClock.uptimeMillis()
        val withinHysteresis = f.settingsBoundary() - f.key.resources.displayMetrics.density
        MotionEvent.obtain(now, now, MotionEvent.ACTION_MOVE, 220f, 50f, 0).also {
            it.addBatch(now + 1, withinHysteresis, 50f, 1f, 1f, 0)
            f.key.dispatchTouchEvent(it)
            it.recycle()
        }
        f.touch(MotionEvent.ACTION_UP, withinHysteresis, 50f)
        assertEquals(listOf("settings"), f.calls)
    }

    @Test fun `未接続でもキー幅で設定の距離を決める`() {
        val f = Fixture()
        f.root.removeView(f.key)
        f.key.layout(0, 0, 40, 100)
        f.touch(MotionEvent.ACTION_DOWN, 20f, 50f)
        f.touch(MotionEvent.ACTION_MOVE, 120f, 50f)
        f.touch(MotionEvent.ACTION_UP, 120f, 50f)
        assertEquals(listOf("settings"), f.calls)
    }

    @Test fun `調整なしのキーでは上フリックが何も実行しない`() {
        val f = Fixture(adjust = false)
        f.touch(MotionEvent.ACTION_DOWN)
        f.touch(MotionEvent.ACTION_UP, 50f, -30f)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun `ガイドの中央セルは下端の元キーに重なり調整セルは上に出る`() {
        for (adjust in listOf(true, false)) {
            val f = Fixture(adjust)
            f.key.layout(0, 250, 100, 350)
            val location = IntArray(2).also { f.key.getLocationOnScreen(it) }
            f.touch(MotionEvent.ACTION_DOWN)
            val bounds = f.key.guideBounds!!
            val cell = bounds.width() / 3
            assertEquals(cell * if (adjust) 2 else 1, bounds.height())
            assertEquals(location[0] + f.key.width / 2, bounds.left + cell / 2)
            assertEquals(location[1] + f.key.height / 2, bounds.bottom - cell / 2)
            assertTrue(bounds.top < location[1] + f.key.height / 2)
            assertEquals(400, f.root.height)
            f.touch(MotionEvent.ACTION_CANCEL)
            assertNull(f.key.guideBounds)
        }
    }

    @Test @Config(qualifiers = "w120dp-h400dp")
    fun `狭い画面では三列に収まるセルの実寸で設定を選ぶ`() {
        val f = Fixture()
        f.touch(MotionEvent.ACTION_DOWN)
        val bounds = f.key.guideBounds!!
        val frame = android.graphics.Rect().also { f.key.getWindowVisibleDisplayFrame(it) }
        assertTrue(bounds.width() <= frame.width())
        assertTrue(bounds.width() / 3 < f.key.width)
        val target = f.settingsBoundary() + 2 * f.key.resources.displayMetrics.density
        // 狭い画面では押下位置も表示された中央セル内に置きます。
        f.touch(MotionEvent.ACTION_CANCEL)
        f.touch(MotionEvent.ACTION_DOWN, 10f, 50f)
        f.touch(MotionEvent.ACTION_MOVE, target, 50f)
        f.touch(MotionEvent.ACTION_UP, target, 50f)
        assertEquals(listOf("settings"), f.calls)
    }

    @Test @Config(qualifiers = "w1000dp-h1000dp")
    fun `縦長と横長のキーではガイドの横幅と高さを個別に使い押下位置に依存しない`() {
        for ((width, height) in listOf(60 to 120, 120 to 60)) {
            val f = Fixture(keyWidth = width, keyHeight = height)
            f.key.layout(0, 200, width, 200 + height)
            for (origin in listOf(5f, width - 5f)) {
                f.calls.clear()
                f.touch(MotionEvent.ACTION_DOWN, origin, height / 2f)
                val bounds = f.key.guideBounds!!
                assertEquals(width * 3, bounds.width())
                assertEquals(height * 2, bounds.height())
                assertEquals(2f * width, f.settingsBoundary())
                val hysteresis = 2 * f.key.resources.displayMetrics.density
                val imePoint = f.settingsBoundary() + hysteresis - 1f
                f.touch(MotionEvent.ACTION_MOVE, imePoint, height / 2f)
                f.touch(MotionEvent.ACTION_UP, imePoint, height / 2f)
                assertEquals(listOf("ime"), f.calls)
                f.calls.clear()
                f.touch(MotionEvent.ACTION_DOWN, origin, height / 2f)
                val settingsPoint = f.settingsBoundary() + hysteresis
                f.touch(MotionEvent.ACTION_MOVE, settingsPoint, height / 2f)
                f.touch(MotionEvent.ACTION_UP, settingsPoint, height / 2f)
                assertEquals(listOf("settings"), f.calls)
            }
        }
    }

    @Test @Config(qualifiers = "w1000dp-h1000dp-mdpi")
    fun `広いキーでも右二つ先に届き他方向と右の上限では取り消す`() {
        val f = Fixture(keyWidth = 180, keyHeight = 60)
        val origin = 90f
        val y = 30f
        val target = 450f
        val cancel = FlickMetrics.fromContext(f.key.context).cancelPx
        assertTrue(target - origin > cancel)
        f.touch(MotionEvent.ACTION_DOWN, origin, y)
        f.touch(MotionEvent.ACTION_MOVE, target, y)
        f.touch(MotionEvent.ACTION_UP, target, y)
        assertEquals(listOf("settings"), f.calls)
        f.calls.clear()
        for ((x, endY) in listOf(origin to y - cancel, origin - cancel to y, 600f to y)) {
            f.touch(MotionEvent.ACTION_DOWN, origin, y)
            f.touch(MotionEvent.ACTION_MOVE, x, endY)
            f.touch(MotionEvent.ACTION_MOVE, target, y)
            f.touch(MotionEvent.ACTION_UP, target, y)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test @Config(qualifiers = "w1000dp-h1000dp-mdpi")
    fun `歯車の右端だけが通常の取消距離を超える場合でも選べる`() {
        val f = Fixture(keyWidth = 120, keyHeight = 60)
        f.touch(MotionEvent.ACTION_DOWN, 60f, 30f)
        f.touch(MotionEvent.ACTION_MOVE, 355f, 55f)
        f.touch(MotionEvent.ACTION_UP, 355f, 55f)
        assertEquals(listOf("settings"), f.calls)
    }

    @Test fun `外へ動いて戻った操作と履歴だけの移動はタップにならない`() {
        val f = Fixture()
        f.touch(MotionEvent.ACTION_DOWN)
        f.touch(MotionEvent.ACTION_MOVE, 130f, 50f)
        f.touch(MotionEvent.ACTION_MOVE)
        f.touch(MotionEvent.ACTION_UP)
        assertTrue(f.calls.isEmpty())
        f.touch(MotionEvent.ACTION_DOWN)
        val now = SystemClock.uptimeMillis()
        MotionEvent.obtain(now, now, MotionEvent.ACTION_MOVE, 130f, 50f, 0).also {
            it.addBatch(now + 1, 50f, 50f, 1f, 1f, 0)
            f.key.dispatchTouchEvent(it)
            it.recycle()
        }
        f.touch(MotionEvent.ACTION_UP)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun `長押し中は実行せず中央で離した時だけタップとして確定する`() {
        val f = Fixture()
        f.touch(MotionEvent.ACTION_DOWN)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(
            ViewConfiguration.getLongPressTimeout().toLong() * 2, TimeUnit.MILLISECONDS)
        assertTrue(f.calls.isEmpty())
        f.touch(MotionEvent.ACTION_UP)
        assertFalse(f.key.performLongClick())
        assertEquals(listOf("layout"), f.calls)
        assertFalse(f.key.showAlternativeHint)
        assertEquals("", f.key.text.toString())
    }

    @Test fun `キャンセルと複数指は確定せずガイドを閉じる`() {
        for (action in listOf(MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN)) {
            val f = Fixture()
            f.touch(MotionEvent.ACTION_DOWN)
            f.touch(MotionEvent.ACTION_MOVE, 130f, 50f)
            f.touch(action)
            assertFalse(f.key.isGuideShowing)
            f.touch(MotionEvent.ACTION_UP, 130f, 50f)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun `無効化と破棄と世代変更と切り離しは進行中の操作を取り消す`() {
        for (cancel in listOf<(Fixture) -> Unit>(
            { it.key.isEnabled = false }, { it.key.dispose() },
            { it.current = false }, { it.root.removeView(it.key) }, { it.key.cancelInteraction() },
        )) {
            val f = Fixture()
            f.touch(MotionEvent.ACTION_DOWN)
            f.touch(MotionEvent.ACTION_MOVE, 130f, 50f)
            cancel(f)
            f.touch(MotionEvent.ACTION_UP, 130f, 50f)
            assertTrue(f.calls.isEmpty())
            assertFalse(f.key.isGuideShowing)
        }
        val f = Fixture()
        f.current = false
        assertFalse(f.key.performClick())
        f.current = true
        f.key.dispose()
        assertFalse(f.key.performClick())
    }

    @Test fun `アクセシビリティはタップと入力方法と任意の調整を提供する`() {
        for (adjust in listOf(true, false)) {
            val f = Fixture(adjust)
            val info = AccessibilityNodeInfo.obtain()
            f.key.onInitializeAccessibilityNodeInfo(info)
            assertEquals("QWERTYへ切替", info.contentDescription)
            assertFalse(info.isLongClickable)
            assertTrue(info.actionList.any { it.id == R.id.layout_switch_ime })
            assertEquals("HerissonSKKの設定を開く", info.actionList.single { it.id == R.id.layout_switch_settings }.label)
            assertEquals(adjust, info.actionList.any { it.id == R.id.layout_switch_geometry })
            assertTrue(f.key.performClick())
            assertTrue(f.key.performAccessibilityAction(R.id.layout_switch_ime, null))
            assertEquals(adjust, f.key.performAccessibilityAction(R.id.layout_switch_geometry, null))
            assertTrue(f.key.performAccessibilityAction(R.id.layout_switch_settings, null))
            assertEquals(if (adjust) listOf("layout", "ime", "adjust", "settings") else listOf("layout", "ime", "settings"), f.calls)
            info.recycle()
        }
    }

    @Test fun `配列ごとに異なる中央アイコンを使い文字は描かない`() {
        val f = Fixture()
        val ten = LayoutSwitchKey(f.activity, ScreenKeyboardLayout.TEN_KEY, {}, {})
        ten.layout(0, 0, 100, 100)
        assertEquals(R.drawable.ic_keyboard_qwerty, f.key.targetIconResource)
        assertEquals(R.drawable.ic_keyboard_ten_key, ten.targetIconResource)
        assertNotNull(ten.centeredIcon)
        assertEquals(50f, ten.centeredIconBounds().centerX())
        assertEquals(50f, ten.centeredIconBounds().centerY())
        assertEquals("", ten.text.toString())
        assertFalse(ten.showAlternativeHint)
    }
    @Test fun `離す座標だけでは機能を開始せず選択済み機能も変更しない`() {
        val f = Fixture()
        f.touch(MotionEvent.ACTION_DOWN)
        f.touch(MotionEvent.ACTION_UP, 130f, 50f)
        assertTrue(f.calls.isEmpty())
        f.touch(MotionEvent.ACTION_DOWN)
        f.touch(MotionEvent.ACTION_MOVE, 130f, 50f)
        f.touch(MotionEvent.ACTION_UP, 220f, 50f)
        assertEquals(listOf("ime"), f.calls)
    }
    @Test fun `上限で取消後は接触中に戻っても実行しない`() {
        val f = Fixture()
        f.touch(MotionEvent.ACTION_DOWN)
        f.touch(MotionEvent.ACTION_MOVE, 50f + FlickMetrics.fromContext(f.key.context).cancelPx, 50f)
        assertTrue(f.key.isGuideShowing)
        f.touch(MotionEvent.ACTION_MOVE)
        f.touch(MotionEvent.ACTION_UP)
        assertTrue(f.calls.isEmpty())
    }

}
