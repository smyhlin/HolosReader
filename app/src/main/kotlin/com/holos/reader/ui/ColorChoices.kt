package com.holos.reader.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import com.holos.reader.R

internal data class ColorChoice<T>(val value: T, val label: String, val fill: Int)

/** Keep the platform radio group's keyboard, focus and checkable accessibility behavior. */
internal fun <T> Context.colorChoices(
    palette: UiPalette,
    choices: List<ColorChoice<T>>,
    selected: T,
    onPicked: (T) -> Unit,
): RadioGroup {
    val density = resources.displayMetrics.density
    fun d(dp: Int) = (dp * density).toInt()
    val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
    for (choice in choices) {
        fun dot() = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(d(32), d(32))
            setColor(choice.fill)
            setStroke(1, palette.divider)
        }
        val check = checkNotNull(getDrawable(R.drawable.ic_check)).mutate().apply {
            setTint(onAccentColor(choice.fill))
        }
        val checked = LayerDrawable(arrayOf(dot(), check)).apply {
            setLayerInset(1, d(5), d(5), d(5), d(5))
        }
        val button = RadioButton(this).apply {
            id = View.generateViewId()
            contentDescription = choice.label
            buttonDrawable = null
            foregroundGravity = Gravity.CENTER
            foreground = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_checked), checked)
                addState(intArrayOf(), dot())
            }
            setOnClickListener { onPicked(choice.value) }
        }
        group.addView(button, RadioGroup.LayoutParams(0, d(48), 1f))
        if (choice.value == selected) group.check(button.id)
    }
    return group
}
