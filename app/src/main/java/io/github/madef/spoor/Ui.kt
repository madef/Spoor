package io.github.madef.spoor

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Petites aides pour construire des écrans simples sans fichiers de mise en page. */
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

fun Context.column(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(16), dp(16), dp(16), dp(16))
}

fun Context.row(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
}

fun Context.text(value: String = "", size: Float = 16f, bold: Boolean = false): TextView = TextView(this).apply {
    text = value
    textSize = size
    if (bold) setTypeface(typeface, Typeface.BOLD)
    setPadding(0, dp(4), 0, dp(4))
}

fun Context.title(value: String): TextView = text(value, 20f, true).apply {
    setPadding(0, dp(16), 0, dp(4))
}

fun Context.button(label: String, onClick: () -> Unit): Button = Button(this).apply {
    text = label
    isAllCaps = false
    setOnClickListener { onClick() }
}

fun ViewGroup.add(v: View, weight: Float? = null): View {
    if (weight != null && this is LinearLayout) {
        addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight))
    } else {
        addView(v)
    }
    return v
}

fun formatMetric(m: Metric, unit: String, decimals: Int = 0): String {
    val now = if (m.fresh) m.value else null
    val avg = m.average()
    val fmt = "%.${decimals}f"
    val nowText = now?.let { String.format(fmt, it) } ?: "—"
    val avgText = avg?.let { String.format(fmt, it) } ?: "—"
    return "$nowText $unit   (moy. $avgText)"
}
