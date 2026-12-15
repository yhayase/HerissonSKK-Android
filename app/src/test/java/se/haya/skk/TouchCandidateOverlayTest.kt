package se.haya.skk

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.CursorAnchorInfo
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import se.haya.skk.input.EditorSession

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class TouchCandidateOverlayTest {
    @Test fun `候補窓は切り欠きを避け文字面上端に接し入力先へのフォーカスを維持する`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val field = EditText(activity.get())
        activity.get().setContentView(field)
        field.requestFocus()
        val rows = CandidateStatusView(activity.get()).apply { reserveTouchViewport = true }
        val overlay = TouchCandidateOverlay(activity.get(), rows)
        val area = TouchCandidateOverlay.availableAboveKeys(Rect(34, 22, 450, 600), 12, 460, 480)
        val active = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem(' ', "候補",
            annotation = "注釈", target = CandidateTapTarget(1, 1, 0, "候補", 0))))
        try {
            assertEquals(Rect(34, 22, 450, 460), area)
            overlay.show(field, area, CandidateStatusPresentation(""), null, null)
            assertNull(rows.parent)

            rows.show(active)
            overlay.show(field, area, active, EditorSession.TouchComposition("こうほ", 3), null)
            val params = rows.layoutParams as WindowManager.LayoutParams
            assertEquals(34, params.x)
            assertEquals(416, params.width)
            assertEquals(460, params.y + params.height)
            assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
            assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
            assertFalse(params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
            assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertTrue(field.hasFocus())

            assertTrue(descendants(rows).single { it.isLongClickable }.performLongClick())
            val annotation = requireNotNull(rows.annotationPopup)
            assertTrue(annotation.isShowing)
            assertEquals(field.windowToken, (annotation.content.rootView.layoutParams as WindowManager.LayoutParams).token)
            annotation.dismiss()

            overlay.show(field, area, active, EditorSession.TouchComposition("こうほ", 3), anchor(120f))
            assertTrue(rows.layoutParams === params)
            overlay.show(field, area, CandidateStatusPresentation(""), null, null)
            assertNull(rows.parent)
            assertTrue(field.hasFocus())
        } finally {
            overlay.dismiss()
            activity.destroy()
        }
    }

    @Test fun `予測の読込中は直前の候補行の高さだけを保つ`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val field = EditText(activity.get())
        activity.get().setContentView(field)
        val rows = CandidateStatusView(activity.get()).apply { reserveTouchViewport = true }
        val heights = mutableListOf<Int>()
        val overlay = TouchCandidateOverlay(activity.get(), rows) { heights.add(it) }
        val area = Rect(0, 0, 420, 460)
        val empty = CandidateStatusPresentation("")
        val active = empty.copy(menuItems = listOf(CandidateMenuItem(' ', "候補")))
        fun show(presentation: CandidateStatusPresentation, pending: Boolean = false) {
            rows.show(presentation)
            overlay.show(field, area, presentation, null, null, predictionPending = pending)
        }

        try {
            show(empty, pending = true)
            assertTrue(heights.isEmpty())

            show(active)
            val rowHeight = (rows.layoutParams as WindowManager.LayoutParams).height
            assertEquals(listOf(rowHeight), heights)
            show(empty, pending = true)
            assertNull(rows.parent)
            assertEquals(listOf(rowHeight), heights)

            show(active)
            assertEquals(listOf(rowHeight), heights)
            show(empty, pending = true)
            show(empty)
            assertEquals(listOf(rowHeight, 0), heights)

            show(active)
            overlay.dismiss()
            assertEquals(listOf(rowHeight, 0, rowHeight, 0), heights)
        } finally {
            overlay.dismiss()
            activity.destroy()
        }
    }

    @Test fun `実測の一行分だけ空く場合も読みが候補行のすぐ上に収まる`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val field = EditText(activity.get())
        activity.get().setContentView(field)
        val context = activity.get().createConfigurationContext(Configuration(activity.get().resources.configuration)
            .apply { fontScale = 2f })
        val rows = CandidateStatusView(context).apply { reserveTouchViewport = true }
        val overlay = TouchCandidateOverlay(context, rows)
        val preview = ReflectionHelpers.getField<TextView>(overlay, "preview")
        val active = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem(' ', "候補")))
        val top = 48
        val width = 420
        val previewText = "こうほ│"
        val line = TouchCandidateOverlay.previewTextView(context).apply { text = previewText }
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        line.measure(unspecified, unspecified)
        val bottom = top + rows.touchOverlayHeight(width) + line.measuredHeight
        try {
            rows.show(active)
            overlay.show(field, Rect(12, top, 12 + width, bottom), active,
                EditorSession.TouchComposition("こうほ", 3), anchor(0f, offset = bottom - 30f))
            val rowBox = rows.layoutParams as WindowManager.LayoutParams
            val previewBox = preview.rootView.layoutParams as WindowManager.LayoutParams
            assertEquals(previewText, preview.text.toString())
            assertTrue(previewBox.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertTrue(previewBox.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
            assertEquals(top, previewBox.y)
            assertEquals(line.measuredHeight, previewBox.height)
            assertEquals(rowBox.y, previewBox.y + previewBox.height)
            assertEquals(bottom, rowBox.y + rowBox.height)
        } finally {
            overlay.dismiss()
            activity.destroy()
        }
    }

    @Test fun `通知だけが読みに重なるときも読みとスクロール可能な通知を候補行の上へ表示する`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val field = EditText(activity.get())
        activity.get().setContentView(field)
        val context = activity.get().createConfigurationContext(Configuration(activity.get().resources.configuration)
            .apply { fontScale = 2f })
        val rows = CandidateStatusView(context).apply { reserveTouchViewport = true }
        val overlay = TouchCandidateOverlay(context, rows)
        val preview = ReflectionHelpers.getField<TextView>(overlay, "preview")
        val notice = ReflectionHelpers.getField<TextView>(overlay, "status")
        val scroll = ReflectionHelpers.getField<ScrollView>(overlay, "statusScroll")
        val target = CandidateTapTarget(1, 1, 0, "候補", 0)
        var tapped: CandidateTapTarget? = null
        rows.setOnCandidateTapListener { tapped = it }
        val active = CandidateStatusPresentation("", menuItems = listOf(CandidateMenuItem(' ', "候補", target = target)))
        val withNotice = active.copy(text = "削除確認\n対象の説明\ny: 削除する / n: 戻る")
        val source = EditorSession.TouchComposition("こうほ", 3)
        val top = 48
        val width = 420
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val previewLine = TouchCandidateOverlay.previewTextView(context).apply {
            text = "こうほ│"
            measure(unspecified, unspecified)
        }
        val noticeLine = TouchCandidateOverlay.statusTextView(context).apply {
            text = "削除確認"
            measure(unspecified, unspecified)
        }
        val supplementaryHeight = previewLine.measuredHeight + noticeLine.measuredHeight
        val bottom = top + rows.touchOverlayHeight(width) + supplementaryHeight
        val area = Rect(12, top, 12 + width, bottom)
        try {
            rows.show(active)
            overlay.show(field, area, active, source, null)
            val rowBox = rows.layoutParams as WindowManager.LayoutParams
            val nativeTop = rowBox.y - 21f
            val visible = anchor(nativeTop, character = RectF(20f, nativeTop, 30f, nativeTop + 20f))
            overlay.show(field, area, active, source, visible)
            assertEquals("", preview.text.toString())
            overlay.show(field, area, withNotice, null, visible)
            val noticeBox = notice.rootView.layoutParams as WindowManager.LayoutParams
            assertTrue(noticeBox.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertTrue(nativeTop >= noticeBox.y)
            overlay.show(field, area, withNotice, source, visible)
            val root = preview.rootView
            val supplementaryBox = root.layoutParams as WindowManager.LayoutParams
            assertTrue(rows.layoutParams === rowBox)
            assertEquals(top, supplementaryBox.y)
            assertEquals(supplementaryHeight, supplementaryBox.height)
            assertEquals(rowBox.y, supplementaryBox.y + supplementaryBox.height)
            assertTrue(supplementaryBox.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertFalse(supplementaryBox.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(supplementaryHeight, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, supplementaryHeight)
            assertEquals(noticeLine.measuredHeight, scroll.height)
            assertEquals(scroll.bottom, preview.top)
            assertEquals(previewLine.measuredHeight, preview.height)
            assertEquals(previewLine.text, preview.text)
            assertEquals(withNotice.text, notice.text)
            assertTrue(descendants(rows).single { it.contentDescription == "候補" }.performClick())
            assertEquals(target, tapped)
            assertTrue(scroll.canScrollVertically(1))
            scroll.scrollTo(0, notice.height)
            assertTrue(scroll.scrollY > 0)

            overlay.show(field, area, active, source, null)
            assertTrue(rows.layoutParams === rowBox)
            assertEquals(previewLine.text, preview.text)
        } finally {
            overlay.dismiss()
            activity.destroy()
        }
    }

    @Test fun `候補に隠れる文字やカーソルと座標不明時に読みを添える`() {
        val rows = Rect(0, 300, 500, 370)
        assertTrue(TouchCandidateOverlay.needsPreview(null, rows))
        assertTrue(TouchCandidateOverlay.needsPreview(anchor(120f, invisible = true), rows))
        assertTrue(TouchCandidateOverlay.needsPreview(anchor(290f, offset = 20f), rows))
        assertTrue(TouchCandidateOverlay.needsPreview(anchor(180f, character = RectF(10f, 316f, 20f, 332f)), rows))
        assertTrue(TouchCandidateOverlay.needsPreview(anchor(120f), rows))
        assertFalse(TouchCandidateOverlay.needsPreview(anchor(120f, character = RectF(10f, 120f, 20f, 140f)), rows))
    }

    @Test fun `未確定文字をカーソル付近で書記素境界と表示幅に収める`() {
        val family = "👨‍👩‍👧‍👦"
        val tiny = EditorSession.TouchComposition("左${family}右", 1 + family.length)
        assertEquals("左${family}│右", TouchCandidateOverlay.previewText(tiny) { true })
        assertEquals("左${family}右", TouchCandidateOverlay.previewText(tiny.copy(cursor = 2)) { true })
        val wide = EditorSession.TouchComposition("前".repeat(40) + family + "後".repeat(40), 40 + family.length)
        assertEquals("…${family}│後…", TouchCandidateOverlay.previewText(wide) { it.length <= family.length + 4 })
        assertEquals("", TouchCandidateOverlay.previewText(tiny) { false })
        val firstTooLong = EditorSession.TouchComposition("a" + "\u0301".repeat(4096), 4097)
        assertEquals("", TouchCandidateOverlay.previewText(firstTooLong) { true })
    }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun anchor(top: Float, invisible: Boolean = false, offset: Float = 0f,
                       character: RectF? = null): CursorAnchorInfo = CursorAnchorInfo.Builder()
        .setSelectionRange(1, 1)
        .setComposingText(0, "候")
        .setMatrix(Matrix().apply { setTranslate(0f, offset) })
        .setInsertionMarkerLocation(20f, top, top + 10f, top + 20f,
            if (invisible) CursorAnchorInfo.FLAG_HAS_INVISIBLE_REGION else CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION)
        .apply { character?.let { addCharacterBounds(0, it.left, it.top, it.right, it.bottom,
            CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION) } }
        .build()
}
