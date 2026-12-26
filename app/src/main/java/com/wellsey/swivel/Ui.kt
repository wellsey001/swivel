package com.wellsey.swivel

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View as Box
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** The look: near-black so the footage is the only bright thing, and one yellow for whatever's chosen. */
object Look {
    val ink = 0xFF101216.toInt()
    val panel = 0xFF1B1F26.toInt()
    val raised = 0xFF2A303A.toInt()
    val text = 0xFFF2F4F7.toInt()
    val quiet = 0xFFA3ACBA.toInt()
    val sun = 0xFFFFCB2E.toInt()
    val red = 0xFFFF6257.toInt()
}

fun Context.dp(v: Number) = (v.toFloat() * resources.displayMetrics.density).roundToInt()

fun Context.words(s: String, size: Float = 15f, colour: Int = Look.text, bold: Boolean = false) = TextView(this).apply {
    text = s; textSize = size; setTextColor(colour)
    if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun Context.pill(colour: Int, radius: Int = 22) = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
    GradientDrawable().apply { setColor(colour); cornerRadius = dp(radius).toFloat() }, null)

/** A button. [strong] ones are yellow. */
fun Context.button(s: String, strong: Boolean = false, tap: () -> Unit) = words(s, 14f, if (strong) Look.ink else Look.text, true).apply {
    gravity = Gravity.CENTER; minHeight = dp(44); minWidth = dp(48)
    setPadding(dp(16), 0, dp(16), 0)
    background = pill(if (strong) Look.sun else Look.raised)
    isClickable = true; isFocusable = true; setOnClickListener { tap() }
    accessibilityDelegate = object : Box.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(v: Box, i: android.view.accessibility.AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(v, i); i.className = "android.widget.Button"
        }
    }
}

fun TextView.chosen(on: Boolean) {
    background = context.pill(if (on) Look.sun else Look.raised)
    setTextColor(if (on) Look.ink else Look.text)
    isSelected = on
}

fun row(ctx: Context, vararg v: Box, gap: Int = 8) = LinearLayout(ctx).apply {
    gravity = Gravity.CENTER_VERTICAL
    for ((i, b) in v.withIndex()) addView(b, LinearLayout.LayoutParams(-2, -2).apply { if (i > 0) marginStart = ctx.dp(gap) })
}

fun clock(us: Long, tenths: Boolean = false): String {
    val s = us / 1_000_000
    return "%d:%02d".format(s / 60, s % 60) + if (tenths) ".${us / 100_000 % 10}" else ""
}
