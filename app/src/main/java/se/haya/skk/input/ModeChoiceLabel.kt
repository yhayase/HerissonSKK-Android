package se.haya.skk.input

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.widget.Button
import android.view.View
import se.haya.skk.R
import androidx.core.view.ViewCompat

internal fun Button.clearModeChoices() {
    (getTag(R.id.mode_choice_layout_listener) as? View.OnLayoutChangeListener)?.let { removeOnLayoutChangeListener(it) }
    setTag(R.id.mode_choice_layout_listener, null)
}

internal fun Button.setModeChoices(choices: List<String>, selected: Int, description: String, state: String, separator: String = " ", inactiveScale: Float = .75f) {
    if (getTag(R.id.mode_choice_layout_listener) != null && contentDescription == description && ViewCompat.getStateDescription(this) == state) return
    val colors = KeyboardColors.resolve(context)
    val inactive = colors.geometryControl
    val value = SpannableString(choices.joinToString(separator))
    var start = 0
    choices.forEachIndexed { index, choice ->
        val end = start + choice.length
        value.setSpan(ForegroundColorSpan(if (index == selected) colors.text else inactive), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        value.setSpan(RelativeSizeSpan(if (index == selected) 1f else inactiveScale), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (index == selected) value.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        start = end + separator.length
    }
    clearModeChoices()
    fun updateLabel(width: Int) {
        val minimumSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 8f, resources.displayMetrics)
        val available = width - paddingLeft - paddingRight
        val required = android.graphics.Paint(paint).apply { textSize = minimumSize }.measureText(value.toString())
        val shown: CharSequence = if (width > 0 && available < required) {
            val choiceStart = choices.take(selected).sumOf { it.length + separator.length }
            value.subSequence(choiceStart, choiceStart + choices[selected].length)
        } else value
        if (text.toString() != shown.toString() || text !is Spanned) text = shown
    }
    val listener = View.OnLayoutChangeListener { _, left, _, right, _, _, _, _, _ -> updateLabel(right - left) }
    setTag(R.id.mode_choice_layout_listener, listener)
    addOnLayoutChangeListener(listener)
    text = value
    updateLabel(width)
    contentDescription = description
    ViewCompat.setStateDescription(this, state)
    maxLines = 1
    setAutoSizeTextTypeUniformWithConfiguration(1, 16, 1, TypedValue.COMPLEX_UNIT_SP)
}
