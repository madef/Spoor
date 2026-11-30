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

/** Orange de l'appli (boutons, titres de section). */
val SPOOR_ORANGE = android.graphics.Color.rgb(0xFF, 0x8A, 0x1F)

/**
 * Fond commun à tous les boutons : pilule (plein orange ou contour orange), marge intérieure
 * pour que deux boutons voisins ne se touchent pas, effet d'appui Android.
 */
private fun Context.pill(filled: Boolean): android.graphics.drawable.Drawable {
    val shape = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = dp(28).toFloat()
        if (filled) setColor(SPOOR_ORANGE) else setStroke(dp(2), SPOOR_ORANGE)
    }
    val mask = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(android.graphics.Color.WHITE) }
    val inset = { d: android.graphics.drawable.Drawable -> android.graphics.drawable.InsetDrawable(d, dp(3), dp(4), dp(3), dp(4)) }
    return android.graphics.drawable.RippleDrawable(
        android.content.res.ColorStateList.valueOf(android.graphics.Color.argb(0x50, 0xFF, 0xFF, 0xFF)), inset(shape), inset(mask))
}

private fun Button.base(label: String) {
    text = label
    isAllCaps = false
    stateListAnimator = null
    setPadding(context.dp(18), 0, context.dp(18), 0)
}

/** Bouton secondaire : contour orange, texte de la couleur du thème. */
fun Context.button(label: String, onClick: () -> Unit): Button = Button(this).apply {
    base(label)
    textSize = 16f
    background = pill(filled = false)
    minHeight = dp(56)
    minimumHeight = dp(56)
    setOnClickListener { onClick() }
}

/** Choix parmi plusieurs (onglets) : plein orange si choisi, contour sinon. */
fun Context.choiceButton(label: String, selected: Boolean, onClick: () -> Unit): Button = Button(this).apply {
    base(label)
    textSize = 15f
    background = pill(filled = selected)
    if (selected) setTextColor(android.graphics.Color.BLACK)
    minHeight = dp(52)
    minimumHeight = dp(52)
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

/** Bouton principal : plein orange, plus grand. Un seul par écran. */
fun Context.primaryButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
    base(label)
    textSize = 20f
    setTextColor(android.graphics.Color.BLACK)
    background = pill(filled = true)
    minHeight = dp(72)
    minimumHeight = dp(72)
    setOnClickListener { onClick() }
}
