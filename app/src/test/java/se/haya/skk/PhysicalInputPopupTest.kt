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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityManager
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
    @Config(sdk = [30], shadows = [RecordingAccessibilityManager::class])
    fun `候補の移動で窓を付け直さず読み上げとモード窓の表示時刻を保つ`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val parent = View(activity)
            activity.setContentView(parent)
            val accessibility = recordingAccessibilityManager(activity).apply { setEnabled(true) }
            var hiddenCount = 0
            val popup = PhysicalInputPopup(activity, onModeHidden = { hiddenCount++ }) {}
            val mode = ReflectionHelpers.getField<TextView>(popup, "mode")
            val windows = Shadow.extract<ShadowWindowManagerImpl>(activity.getSystemService(WindowManager::class.java))
            val main = shadowOf(Looper.getMainLooper())
            val candidate = "検証用の候補"
            val annotation = "検証用の注釈"
            val menu = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem('a', candidate, annotation)))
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
                val shownText = arrayListOf<View>()
                popup.content.findViewsWithText(shownText, candidate, View.FIND_VIEWS_WITH_TEXT)
                popup.content.findViewsWithText(shownText, annotation, View.FIND_VIEWS_WITH_TEXT)
                assertEquals(setOf(candidate, annotation), shownText.filterIsInstance<TextView>()
                    .filter { it.isShown }.map { it.text.toString() }.toSet())
                // Robolectric の窓には、実機のアクセシビリティ接続で割り当てられる窓 ID を設定します。
                val windowId = 42
                val attachInfo = ReflectionHelpers.getField<Any>(popup.content, "mAttachInfo")
                ReflectionHelpers.setField(attachInfo, "mAccessibilityWindowId", windowId)
                accessibility.windowChanges.clear()

                val anchor = visibleCursor(PhysicalInputPopup.viewport(parent).top + 100)
                popup.show(parent, menu, "あ", anchor, true)
                popup.show(parent, menu, "あ", anchor, true)
                main.idleFor(hideAt - SystemClock.uptimeMillis() - 1, MILLISECONDS)
                val after = popup.content.layoutParams as LayoutParams
                assertEquals(before.height, after.height)
                assertNotEquals(before.y, after.y)
                assertSame(candidateWindow, popup.content.parent)
                assertSame(modeWindow, mode.parent)
                assertEquals(1, accessibility.windowChanges.size)
                val event = accessibility.windowChanges.single()
                assertSame(popup.content, shadowOf(event).sourceRoot)
                assertEquals(windowId, event.windowId)
                assertEquals(popup.content.accessibilityClassName, event.className)
                assertEquals(activity.packageName, event.packageName)
                assertTrue(event.isEnabled)
                assertTrue(event.text.isEmpty())
                assertNull(event.contentDescription)
                assertEquals(0, event.recordCount)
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
    @Config(sdk = [30], shadows = [RecordingAccessibilityManager::class])
    fun `候補から登録へ移ると窓の高さが変わっても移動先を読み上げ側に通知する`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val parent = View(activity)
            activity.setContentView(parent)
            val accessibility = recordingAccessibilityManager(activity).apply { setEnabled(true) }
            val popup = PhysicalInputPopup(activity) {}
            val main = shadowOf(Looper.getMainLooper())
            val menu = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem('a', "候補")))
            val registration = CandidateStatusPresentation("", expandedStatus = true,
                registration = RegistrationPresentation(
                    titleReading = "よみ", parentReading = null, text = "登録する本文", cursor = 6,
                    composingStart = null, composingEnd = null, completionStart = null, completionEnd = null,
                    canEdit = true, canRegister = true, saving = false,
                ))
            try {
                val anchor = visibleCursor(PhysicalInputPopup.viewport(parent).top + 100)
                popup.show(parent, menu, "あ", anchor, true)
                main.idle()
                val window = checkNotNull(popup.content.parent)
                val menuBounds = popup.content.layoutParams as LayoutParams
                accessibility.windowChanges.clear()

                popup.show(parent, registration, "あ", null, true)
                popup.show(parent, registration, "あ", null, true)
                main.idle()

                val fallbackBounds = popup.content.layoutParams as LayoutParams
                assertNotEquals(menuBounds.height, fallbackBounds.height)
                assertNotEquals(menuBounds.y, fallbackBounds.y)
                assertSame(window, popup.content.parent)
                assertEquals(1, accessibility.windowChanges.size)
                assertSame(popup.content, shadowOf(accessibility.windowChanges.single()).sourceRoot)

                accessibility.windowChanges.clear()
                popup.show(parent, registration, "あ", anchor, true)
                main.idle()

                val anchoredBounds = popup.content.layoutParams as LayoutParams
                assertEquals(fallbackBounds.height, anchoredBounds.height)
                assertNotEquals(fallbackBounds.y, anchoredBounds.y)
                assertSame(window, popup.content.parent)
                assertEquals(1, accessibility.windowChanges.size)
                assertSame(popup.content, shadowOf(accessibility.windowChanges.single()).sourceRoot)
                val title = popup.content.registrationEditor.titleView
                val body = popup.content.registrationEditor.editorView
                assertEquals("単語登録：よみ", title.text.toString())
                assertEquals("登録する本文", body.text.toString())
                assertTrue(title.getGlobalVisibleRect(Rect()))
                assertTrue(body.getGlobalVisibleRect(Rect()))
            } finally {
                popup.dismiss()
            }
        }
    }

    @Test
    @Config(sdk = [30], shadows = [RecordingAccessibilityManager::class])
    fun `注釈を開いた候補から登録へ移っても移動先を読み上げ側に一度通知する`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val parent = View(activity)
            activity.setContentView(parent)
            val accessibility = recordingAccessibilityManager(activity).apply { setEnabled(true) }
            val popup = PhysicalInputPopup(activity) {}
            val main = shadowOf(Looper.getMainLooper())
            val menu = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem(
                'a', "候補", "説明", CandidateTapTarget(1, 1, 0, Any(), 0),
            )))
            val registration = CandidateStatusPresentation("", expandedStatus = true,
                registration = RegistrationPresentation(
                    titleReading = "よみ", parentReading = null, text = "登録する本文", cursor = 6,
                    composingStart = null, composingEnd = null, completionStart = null, completionEnd = null,
                    canEdit = true, canRegister = true, saving = false,
                ))
            try {
                val anchor = visibleCursor(PhysicalInputPopup.viewport(parent).top + 100)
                popup.show(parent, menu, "あ", anchor, true)
                main.idle()
                val menuHeight = (popup.content.layoutParams as LayoutParams).height
                val candidates = arrayListOf<View>()
                popup.content.findViewsWithText(candidates, "a: 候補、注釈: 説明", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                assertTrue(candidates.single().performLongClick())
                main.idle()
                assertTrue(popup.content.isDetailOpen)
                val window = checkNotNull(popup.content.parent)
                val detailBounds = popup.content.layoutParams as LayoutParams
                assertTrue(detailBounds.height > menuHeight)
                accessibility.windowChanges.clear()

                popup.show(parent, registration, "あ", null, true)
                assertTrue(accessibility.windowChanges.isEmpty())
                main.idle()

                assertFalse(popup.content.isDetailOpen)
                assertNotEquals(detailBounds.y, (popup.content.layoutParams as LayoutParams).y)
                assertSame(window, popup.content.parent)
                assertEquals(1, accessibility.windowChanges.size)
                assertSame(popup.content, shadowOf(accessibility.windowChanges.single()).sourceRoot)
                val title = popup.content.registrationEditor.titleView
                val body = popup.content.registrationEditor.editorView
                assertEquals("単語登録：よみ", title.text.toString())
                assertEquals("登録する本文", body.text.toString())
                assertTrue(title.getGlobalVisibleRect(Rect()))
                assertTrue(body.getGlobalVisibleRect(Rect()))
            } finally {
                popup.dismiss()
            }
        }
    }

    @Test
    @Config(sdk = [30], shadows = [RecordingAccessibilityManager::class])
    fun `移動後の再配置と読み上げ通知は途中で表示内容が変わると取り消す`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val parent = View(activity)
            activity.setContentView(parent)
            val accessibility = recordingAccessibilityManager(activity).apply { setEnabled(true) }
            val popup = PhysicalInputPopup(activity) {}
            val main = shadowOf(Looper.getMainLooper())
            val menu = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem('a', "候補")))
            val anchor = visibleCursor(PhysicalInputPopup.viewport(parent).top + 100)
            try {
                popup.show(parent, menu, "あ", null, true)
                main.idle()
                accessibility.windowChanges.clear()

                popup.show(parent, menu, "あ", anchor, true)
                popup.content.viewTreeObserver.dispatchOnPreDraw()
                popup.show(parent, CandidateStatusPresentation("単語登録", expandedStatus = true), "あ", anchor, true)
                main.idleFor(100, MILLISECONDS)
                assertTrue(accessibility.windowChanges.isEmpty())

                popup.show(parent, menu, "あ", anchor, true)
                main.idleFor(100, MILLISECONDS)
                accessibility.windowChanges.clear()
                popup.show(parent, menu, "あ", null, true)
                popup.content.viewTreeObserver.dispatchOnPreDraw()
                // 再配置と同じキューで、その直後に詳細表示の再測定を割り込みます。
                Handler(Looper.getMainLooper()).post {
                    checkNotNull(popup.content.onContentSizeChanged).invoke()
                }
                main.idleFor(100, MILLISECONDS)
                assertTrue(accessibility.windowChanges.isEmpty())
            } finally {
                popup.dismiss()
            }
        }
    }

    @Test
    @Config(sdk = [30], shadows = [RecordingAccessibilityManager::class])
    fun `読み上げが無効か窓が非表示なら移動を通知しない`() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val parent = View(activity)
            activity.setContentView(parent)
            val accessibility = recordingAccessibilityManager(activity).apply { setEnabled(false) }
            val popup = PhysicalInputPopup(activity) {}
            val main = shadowOf(Looper.getMainLooper())
            val menu = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem('a', "候補")))
            val anchor = visibleCursor(PhysicalInputPopup.viewport(parent).top + 100)
            try {
                popup.show(parent, menu, "あ", null, true)
                main.idle()
                popup.show(parent, menu, "あ", anchor, true)
                main.idleFor(100, MILLISECONDS)
                assertTrue(accessibility.windowChanges.isEmpty())

                accessibility.setEnabled(true)
                popup.content.visibility = View.INVISIBLE
                main.idleFor(100, MILLISECONDS)
                accessibility.windowChanges.clear()
                popup.show(parent, menu, "あ", null, true)
                popup.content.viewTreeObserver.dispatchOnPreDraw()
                main.idleFor(100, MILLISECONDS)
                popup.content.viewTreeObserver.dispatchOnPreDraw()
                assertFalse(popup.content.isShown)
                assertTrue(accessibility.windowChanges.isEmpty())
            } finally {
                popup.dismiss()
            }
        }
    }

    private fun recordingAccessibilityManager(activity: Activity): RecordingAccessibilityManager =
        Shadow.extract(activity.getSystemService(AccessibilityManager::class.java))

    @Implements(AccessibilityManager::class)
    class RecordingAccessibilityManager : ShadowAccessibilityManager() {
        val windowChanges = mutableListOf<AccessibilityEvent>()

        @Implementation
        @Suppress("DEPRECATION")
        override fun sendAccessibilityEvent(event: AccessibilityEvent) {
            // フレームワークが再利用する前に、親の窓からマネージャーへ渡されたイベントを複製します。
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                windowChanges += AccessibilityEvent.obtain(event)
            }
            super.sendAccessibilityEvent(event)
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
