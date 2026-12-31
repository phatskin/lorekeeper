package local.oss.chronicle.features.feedback

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.widget.Button
import com.google.android.material.button.MaterialButton
import local.oss.chronicle.R
import local.oss.chronicle.features.appearance.lorekeeperColor

private val enabledState = intArrayOf(android.R.attr.state_enabled)
private val disabledState = intArrayOf(-android.R.attr.state_enabled)
private val pressedState = intArrayOf(android.R.attr.state_enabled, android.R.attr.state_pressed)
private val emptyState = intArrayOf()

fun MaterialButton.styleFeedbackPrimary(context: Context) {
    val accent = context.lorekeeperColor(R.attr.lorekeeperAccent)
    val pressed = context.lorekeeperColor(R.attr.lorekeeperAccentPressed)
    val onAccent = context.lorekeeperColor(R.attr.lorekeeperOnAccent)
    val disabledSurface = context.lorekeeperColor(R.attr.lorekeeperElevatedSurface)
    val muted = context.lorekeeperColor(R.attr.lorekeeperMutedText)
    backgroundTintList = ColorStateList(
        arrayOf(disabledState, pressedState, enabledState, emptyState),
        intArrayOf(disabledSurface, pressed, accent, accent),
    )
    setTextColor(ColorStateList(arrayOf(disabledState, enabledState, emptyState), intArrayOf(muted, onAccent, onAccent)))
    minHeight = maxOf(minHeight, context.resources.getDimensionPixelSize(R.dimen.minimum_touch_target))
}

fun MaterialButton.styleFeedbackSecondary(context: Context) {
    val primary = context.lorekeeperColor(R.attr.lorekeeperPrimaryText)
    val accent = context.lorekeeperColor(R.attr.lorekeeperAccent)
    val muted = context.lorekeeperColor(R.attr.lorekeeperMutedText)
    backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
    setTextColor(ColorStateList(arrayOf(disabledState, pressedState, enabledState, emptyState), intArrayOf(muted, accent, primary, primary)))
    minHeight = maxOf(minHeight, context.resources.getDimensionPixelSize(R.dimen.minimum_touch_target))
}

fun Button.styleFeedbackPrimary(context: Context) {
    val accent = context.lorekeeperColor(R.attr.lorekeeperAccent)
    val pressed = context.lorekeeperColor(R.attr.lorekeeperAccentPressed)
    val onAccent = context.lorekeeperColor(R.attr.lorekeeperOnAccent)
    val disabledSurface = context.lorekeeperColor(R.attr.lorekeeperElevatedSurface)
    val muted = context.lorekeeperColor(R.attr.lorekeeperMutedText)
    background = StateListDrawable().apply {
        addState(disabledState, filledBackground(disabledSurface))
        addState(pressedState, filledBackground(pressed))
        addState(enabledState, filledBackground(accent))
        addState(emptyState, filledBackground(accent))
    }
    backgroundTintList = null
    setTextColor(ColorStateList(arrayOf(disabledState, enabledState, emptyState), intArrayOf(muted, onAccent, onAccent)))
    minHeight = maxOf(minHeight, context.resources.getDimensionPixelSize(R.dimen.minimum_touch_target))
}

fun Button.styleFeedbackSecondary(context: Context) {
    val primary = context.lorekeeperColor(R.attr.lorekeeperPrimaryText)
    val accent = context.lorekeeperColor(R.attr.lorekeeperAccent)
    val muted = context.lorekeeperColor(R.attr.lorekeeperMutedText)
    background = null
    setTextColor(ColorStateList(arrayOf(disabledState, pressedState, enabledState, emptyState), intArrayOf(muted, accent, primary, primary)))
    minHeight = maxOf(minHeight, context.resources.getDimensionPixelSize(R.dimen.minimum_touch_target))
}

private fun filledBackground(color: Int): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = 24f
    setColor(color)
}
