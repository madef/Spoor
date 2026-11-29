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

/** En-tête de section, en couleur d'accent. */
fun Context.section(value: String): TextView = TextView(this).apply {
    text = value
    textSize = 14f
    setTypeface(typeface, Typeface.BOLD)
    setTextColor(android.graphics.Color.rgb(0xE0, 0x6A, 0x00))
    setPadding(0, dp(24), 0, dp(6))
}

/** Ligne de liste cliquable : titre + résumé, comme dans les réglages Android. */
fun Context.listItem(title: String, summary: String? = null, onClick: () -> Unit): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(12), 0, dp(12))
        val attrs = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        background = attrs.getDrawable(0)
        attrs.recycle()
        isClickable = true
        setOnClickListener { onClick() }
        addView(TextView(context).apply { text = title; textSize = 17f })
        if (summary != null) {
            addView(TextView(context).apply {
                text = summary
                textSize = 14f
                alpha = 0.7f
            })
        }
    }

/** Bouton principal plein, orange. */
fun Context.primaryButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
    text = label
    isAllCaps = false
    textSize = 20f
    setTextColor(android.graphics.Color.BLACK)
    background = android.graphics.drawable.GradientDrawable().apply {
        setColor(android.graphics.Color.rgb(0xFF, 0x8A, 0x1F))
        cornerRadius = dp(28).toFloat()
    }
    minHeight = dp(64)
    setOnClickListener { onClick() }
}
