package se.haya.skk

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.IBinder
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.CursorAnchorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.ibm.icu.text.BreakIterator
import com.ibm.icu.util.ULocale
import se.haya.skk.input.EditorSession
import se.haya.skk.input.KeyboardColors

/** 文字面の上端に候補を表示し、候補行の実測高を入力ビューへ伝えます。 */
internal class TouchCandidateOverlay(
    context: Context,
    private val rows: CandidateStatusView,
    private val onRowHeightChanged: (Int) -> Unit = {},
) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private val statusDensity = context.resources.displayMetrics.density
    private val status = statusTextView(context)
    private val statusScroll = ScrollView(context).apply {
        isFocusable = false
        addView(status)
    }
    private val preview = previewTextView(context)
    private val supplementary = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isFocusable = false
        addView(statusScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0))
        addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0))
    }
    private data class Attachment(val box: Rect, val token: IBinder, val touchable: Boolean)
    private val attachments = mutableMapOf<View, Attachment>()
    private var reservedRowHeight = 0
        set(value) {
            if (field == value) return
            field = value
            onRowHeightChanged(value)
        }

    fun available(parent: View, keyAnchor: View): Rect {
        val viewport = TouchRegistrationModal.viewport(parent)
        val location = IntArray(2).also(keyAnchor::getLocationOnScreen)
        return availableAboveKeys(viewport, location[0], location[1], keyAnchor.width)
    }

    fun show(parent: View, area: Rect, presentation: CandidateStatusPresentation,
             source: EditorSession.TouchComposition?, cursor: CursorAnchorInfo?, predictionPending: Boolean = false) {
        val token = parent.windowToken
        if (token == null || area.isEmpty) return dismiss()

        val width = area.width()
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        var above = area.bottom
        var rowBox: Rect? = null
        if (presentation.menuItems.isNotEmpty()) {
            rows.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(area.height(), View.MeasureSpec.AT_MOST))
            val box = Rect(area.left, above - rows.measuredHeight, area.right, above)
            if (attach(rows, token, box, touchable = true)) {
                rows.annotationWindowParent = parent
                above = box.top
                rowBox = box
            }
        } else remove(rows)
        // 読込中は以前のボタンを外し、高さだけを検索結果が届くまで保ちます。
        reservedRowHeight = rowBox?.height() ?: if (predictionPending) {
            minOf(reservedRowHeight, area.height())
        } else 0

        val remaining = above - area.top
        status.text = presentation.text
        val colors = KeyboardColors.resolve(parent.context)
        status.setTextColor(colors.text)
        status.setBackgroundColor(colors.panelBackground)
        val statusMinimum = if (status.text.isEmpty()) 0 else statusLineHeight(status)
        val noticeHeight = if (status.text.isEmpty()) 0 else
            measuredHeight(statusScroll, widthSpec, minOf(remaining, maxOf(dp(96), statusMinimum)))
        preview.setTextColor(colors.text)
        preview.setBackgroundColor(colors.functionBackground)
        preview.text = if (source != null && rowBox != null &&
            needsPreview(cursor, Rect(rowBox.left, above - noticeHeight, rowBox.right, rowBox.bottom))) {
            previewText(source) { text ->
                preview.paint.measureText(text) <= width - preview.paddingLeft - preview.paddingRight
            }
        } else ""
        val previewHeight = if (preview.text.isEmpty()) 0 else
            singleLineHeight(preview).takeIf { it <= remaining - statusMinimum } ?: 0
        if (previewHeight == 0) preview.text = ""
        preview.layoutParams.height = previewHeight
        val statusHeight = minOf(noticeHeight, remaining - previewHeight)
        statusScroll.layoutParams.height = statusHeight
        val supplementaryHeight = previewHeight + statusHeight
        if (supplementaryHeight > 0) {
            supplementary.requestLayout()
            attach(supplementary, token, Rect(area.left, above - supplementaryHeight, area.right, above),
                touchable = statusHeight > 0)
        } else remove(supplementary)
    }

    fun dismiss() {
        preview.text = ""
        status.text = ""
        remove(supplementary)
        remove(rows)
        reservedRowHeight = 0
    }

    private fun measuredHeight(view: View, widthSpec: Int, limit: Int): Int {
        if (limit <= 0) return 0
        view.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST))
        return view.measuredHeight
    }

    private fun attach(view: View, token: IBinder, box: Rect, touchable: Boolean): Boolean {
        if (box.isEmpty) {
            remove(view)
            return false
        }
        val next = Attachment(box, token, touchable)
        val previous = attachments[view]
        if (previous == next) return true
        if (previous != null && (previous.token != token ||
                Build.VERSION.SDK_INT == 26 && (previous.box.left != box.left || previous.box.top != box.top))) {
            remove(view)
        }
        val params = layoutParams(box, token, touchable, secure = view === supplementary)
        return try {
            if (view in attachments) windows.updateViewLayout(view, params)
            else windows.addView(view, params)
            attachments[view] = next
            true
        } catch (_: WindowManager.BadTokenException) {
            remove(view)
            false
        }
    }

    private fun remove(view: View) {
        if (view === rows) rows.annotationWindowParent = null
        if (attachments.remove(view) != null) windows.removeViewImmediate(view)
    }

    private fun dp(value: Int) = (value * statusDensity).toInt()

    companion object {
        private val lineBreaks = Regex("[\\r\\n\\u0085\\u2028\\u2029]")
        private const val MAX_PREVIEW_UTF16 = 96
        private const val PREVIEW_CLUSTERS_PER_SIDE = 10

        internal fun statusTextView(context: Context): TextView = overlayTextView(context, R.id.input_status, 18f)

        internal fun statusLineHeight(status: TextView): Int {
            val metrics = status.paint.fontMetricsInt
            return maxOf(status.lineHeight, metrics.bottom - metrics.top) +
                status.compoundPaddingTop + status.compoundPaddingBottom
        }

        internal fun previewTextView(context: Context): TextView =
            overlayTextView(context, R.id.candidate_composition_preview, 16f).apply {
                maxLines = 1
                setTextIsSelectable(false)
                isFocusable = false
                isClickable = false
                isSaveEnabled = false
            }

        private fun overlayTextView(context: Context, viewId: Int, sizeSp: Float): TextView =
            TextView(context).apply {
                id = viewId
                textSize = sizeSp
                val density = resources.displayMetrics.density
                val horizontal = (16 * density).toInt()
                val vertical = (4 * density).toInt()
                setPadding(horizontal, vertical, horizontal, vertical)
            }

        internal fun singleLineHeight(preview: TextView): Int {
            val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            preview.measure(unspecified, unspecified)
            return preview.measuredHeight
        }

        private fun layoutParams(box: Rect, token: IBinder, touchable: Boolean, secure: Boolean): WindowManager.LayoutParams =
            TouchRegistrationModal.layoutParams(box, token).apply {
                flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) or
                    (if (secure) WindowManager.LayoutParams.FLAG_SECURE else 0)
                title = "SKK 候補"
            }

        internal fun availableAboveKeys(viewport: Rect, keyLeft: Int, keyTop: Int, keyWidth: Int): Rect {
            if (viewport.isEmpty || keyWidth <= 0) return Rect()
            return Rect(maxOf(viewport.left, keyLeft), viewport.top,
                minOf(viewport.right, keyLeft + keyWidth), minOf(keyTop, viewport.bottom))
        }

        internal fun needsPreview(info: CursorAnchorInfo?, covered: Rect): Boolean {
            if (info == null || info.selectionStart != info.selectionEnd || info.selectionStart < 0) return true
            fun isVisible(flags: Int): Boolean = flags and CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION != 0 &&
                flags and CursorAnchorInfo.FLAG_HAS_INVISIBLE_REGION == 0
            if (!isVisible(info.insertionMarkerFlags)) return true
            val start = info.composingTextStart
            val length = info.composingText?.length ?: return true
            if (start < 0 || length !in 1..CandidateTextBounds.NORMAL_SCAN_UTF16 ||
                start > Int.MAX_VALUE - length || info.selectionStart !in start..start + length) return true
            val matrix = info.matrix
            fun isUsable(rect: RectF): Boolean {
                matrix.mapRect(rect)
                return rect.left.isFinite() && rect.right.isFinite() && rect.top.isFinite() &&
                    rect.bottom.isFinite() && rect.bottom > rect.top
            }
            fun overlaps(rect: RectF): Boolean = rect.right >= covered.left && rect.left < covered.right &&
                rect.bottom > covered.top && rect.top < covered.bottom
            val caret = RectF(info.insertionMarkerHorizontal, info.insertionMarkerTop,
                info.insertionMarkerHorizontal, info.insertionMarkerBottom)
            if (!isUsable(caret) || overlaps(caret)) return true
            for (index in start until start + length) {
                val bounds = info.getCharacterBounds(index) ?: return true
                if (!isVisible(info.getCharacterBoundsFlags(index)) || !isUsable(bounds) || overlaps(bounds)) return true
            }
            return false
        }

        internal fun previewText(source: EditorSession.TouchComposition, fits: (String) -> Boolean): String {
            val original = source.text
            val sample = if (original.length <= CandidateTextBounds.NORMAL_SCAN_UTF16) original else {
                val prefix = CandidateTextBounds.preview(original, PREVIEW_CLUSTERS_PER_SIDE).text
                if (prefix == CandidateTextBounds.LONG_GRAPHEME_PLACEHOLDER) return ""
                prefix
            }
            val iterator = BreakIterator.getCharacterInstance(ULocale.ROOT).apply { setText(sample) }
            val cursor = source.cursor?.takeIf {
                it in 0..sample.length && (it < sample.length || sample.length == original.length) &&
                    iterator.isBoundary(it)
            }
            val center = cursor ?: 0
            var start = center
            var end = center
            fun display(left: Int, right: Int): String = buildString {
                if (left > 0) append('…')
                val caret = cursor ?: left
                append(original, left, caret)
                if (cursor != null) append('│')
                append(original, caret, right)
                if (right < original.length) append('…')
            }.replace(lineBreaks, " ")
            repeat(PREVIEW_CLUSTERS_PER_SIDE) {
                val previous = if (start > 0) iterator.preceding(start) else BreakIterator.DONE
                if (previous != BreakIterator.DONE && end - previous <= MAX_PREVIEW_UTF16 &&
                    fits(display(previous, end))) start = previous
                val next = if (end < sample.length) iterator.following(end) else BreakIterator.DONE
                if (next != BreakIterator.DONE && next - start <= MAX_PREVIEW_UTF16 &&
                    fits(display(start, next))) end = next
            }
            return if (start < end) display(start, end) else ""
        }
    }
}
