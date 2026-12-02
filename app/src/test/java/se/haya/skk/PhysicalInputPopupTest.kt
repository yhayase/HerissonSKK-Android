package se.haya.skk

import android.app.Activity
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import android.view.inputmethod.CursorAnchorInfo
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class PhysicalInputPopupTest {
    private val viewport = Rect(0, 24, 320, 616)

    @Test
    @Config(sdk = [30, 31, 32])
    fun `Android 11 から 12L の物理候補窓とモード窓は追加時も更新時もキャプチャから除外する`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val parent = View(activity)
            activity.setContentView(parent)
            val popup = PhysicalInputPopup(activity) {}
            val mode = ReflectionHelpers.getField<TextView>(popup, "mode")
            try {
                for (text in listOf("候補", "別の候補")) {
                    popup.show(parent, CandidateStatusPresentation(text), "あ", null, true)
                    shadowOf(Looper.getMainLooper()).idle()
                    for (view in listOf(popup.content, mode)) {
                        assertTrue(view.javaClass.simpleName, view.isAttachedToWindow)
                        val flags = (view.layoutParams as LayoutParams).flags
                        assertTrue(flags and LayoutParams.FLAG_SECURE != 0)
                        assertTrue(flags and LayoutParams.FLAG_NOT_FOCUSABLE != 0)
                        assertTrue(flags and LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
                        assertEquals(view === mode, flags and LayoutParams.FLAG_NOT_TOUCHABLE != 0)
                    }
                    assertEquals(0, activity.window.attributes.flags and LayoutParams.FLAG_SECURE)
                }
            } finally {
                popup.dismiss()
            }
        }
    }

    @Test
    @Config(sdk = [30])
    fun `候補の移動で窓を付け直さず読み上げとモード窓の表示時刻を保つ`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val parent = View(activity)
            activity.setContentView(parent)
            shadowOf(activity.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
            var hiddenCount = 0
            val popup = PhysicalInputPopup(activity, onModeHidden = { hiddenCount++ }) {}
            val mode = ReflectionHelpers.getField<TextView>(popup, "mode")
            val windows = Shadow.extract<ShadowWindowManagerImpl>(activity.getSystemService(WindowManager::class.java))
            val main = shadowOf(Looper.getMainLooper())
            val menu = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem('a', "候補")))
            fun popupOrder() = windows.views.filter { it === popup.content || it === mode }
            try {
                popup.show(parent, CandidateStatusPresentation("単語登録", expandedStatus = true), "カ", null, true)
                popup.show(parent, menu, "あ", null, true)
                val hideAt = SystemClock.uptimeMillis() + 800
                main.idle()
                assertEquals(listOf(popup.content, mode), popupOrder())
                val candidateWindow = checkNotNull(popup.content.parent)
                val modeWindow = checkNotNull(mode.parent)
                val before = popup.content.layoutParams as LayoutParams
                main.idleFor(500, MILLISECONDS)
                var windowChanges = 0
                popup.content.accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun sendAccessibilityEvent(host: View, eventType: Int) {
                        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) windowChanges++
                        super.sendAccessibilityEvent(host, eventType)
                    }
                }

                val anchor = visibleCursor(PhysicalInputPopup.viewport(parent).top + 100)
                popup.show(parent, menu, "あ", anchor, true)
                popup.show(parent, menu, "あ", anchor, true)
                main.idleFor(hideAt - SystemClock.uptimeMillis() - 1, MILLISECONDS)
                val after = popup.content.layoutParams as LayoutParams
                assertEquals(before.height, after.height)
                assertNotEquals(before.y, after.y)
                assertSame(candidateWindow, popup.content.parent)
                assertSame(modeWindow, mode.parent)
                assertEquals(1, windowChanges)
                assertEquals(after.y, (mode.layoutParams as LayoutParams).y)
                assertEquals(listOf(popup.content, mode), popupOrder())
                assertEquals(0, hiddenCount)
                main.idleFor(1, MILLISECONDS)
                assertEquals(listOf(popup.content), popupOrder())
                assertEquals(1, hiddenCount)
            } finally {
                popup.dismiss()
            }
        }
    }

    @Test
    @Config(sdk = [30])
    fun `移動後の再配置と読み上げ通知は途中で表示内容が変わると取り消す`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val parent = View(activity)
            activity.setContentView(parent)
            shadowOf(activity.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
            val popup = PhysicalInputPopup(activity) {}
            val main = shadowOf(Looper.getMainLooper())
            val menu = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem('a', "候補")))
            val anchor = visibleCursor(PhysicalInputPopup.viewport(parent).top + 100)
            try {
                popup.show(parent, menu, "あ", null, true)
                main.idle()
                var windowChanges = 0
                popup.content.accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun sendAccessibilityEvent(host: View, eventType: Int) {
                        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) windowChanges++
                        super.sendAccessibilityEvent(host, eventType)
                    }
                }

                popup.show(parent, menu, "あ", anchor, true)
                popup.content.viewTreeObserver.dispatchOnPreDraw()
                popup.show(parent, CandidateStatusPresentation("単語登録", expandedStatus = true), "あ", anchor, true)
                main.idleFor(100, MILLISECONDS)
                assertEquals(0, windowChanges)

                popup.show(parent, menu, "あ", anchor, true)
                main.idleFor(100, MILLISECONDS)
                val changesBeforeMove = windowChanges
                popup.show(parent, menu, "あ", null, true)
                popup.content.viewTreeObserver.dispatchOnPreDraw()
                // 再配置と同じキューで、その直後に詳細表示の再測定を割り込みます。
                Handler(Looper.getMainLooper()).post {
                    checkNotNull(popup.content.onContentSizeChanged).invoke()
                }
                main.idleFor(100, MILLISECONDS)
                assertEquals(changesBeforeMove, windowChanges)
            } finally {
                popup.dismiss()
            }
        }
    }

    private fun visibleCursor(top: Int): CursorAnchorInfo = CursorAnchorInfo.Builder()
        .setMatrix(Matrix())
        .setSelectionRange(0, 0)
        .setInsertionMarkerLocation(0f, top.toFloat(), top + 10f, top + 20f,
            CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION)
        .build()

    @Test fun `候補は下を優先して空きがなければ上へ置く`() {
        assertEquals(Rect(40, 120, 240, 220), PhysicalInputPopup.place(RectF(40f, 100f, 40f, 120f), viewport, 200, 100))
        assertEquals(Rect(40, 470, 240, 570), PhysicalInputPopup.place(RectF(40f, 570f, 40f, 590f), viewport, 200, 100))
    }

    @Test fun `上下に空きがなくても候補を縮めず画面内で重ねる`() {
        assertEquals(Rect(0, 116, 320, 616), PhysicalInputPopup.place(RectF(40f, 300f, 40f, 320f), viewport, 320, 500))
        assertEquals(Rect(0, 24, 200, 124), PhysicalInputPopup.place(null, viewport, 200, 100))
    }

    @Test fun `未確定本文がなくても現在の可視カーソルを使える`() {
        val info = CursorAnchorInfo.Builder().setMatrix(Matrix())
            .setSelectionRange(0, 0)
            .setInsertionMarkerLocation(40f, 100f, 110f, 120f, CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION)
            .build()
        assertEquals(RectF(40f, 100f, 40f, 120f), PhysicalInputPopup.anchor(info, viewport))
        assertNull(PhysicalInputPopup.anchor(null, viewport))
    }

    @Test fun `見えないカーソルや画面外の座標は固定位置へ戻す`() {
        val info = CursorAnchorInfo.Builder().setMatrix(Matrix()).setSelectionRange(0, 0)
            .setInsertionMarkerLocation(40f, 100f, 110f, 120f, CursorAnchorInfo.FLAG_HAS_INVISIBLE_REGION).build()
        assertNull(PhysicalInputPopup.anchor(info, viewport))
    }
}
