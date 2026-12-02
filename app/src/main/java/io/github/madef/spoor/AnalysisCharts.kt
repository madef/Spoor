package io.github.madef.spoor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** Couleur du texte du thème, avec une opacité (0–255). */
private fun Context.fg(alpha: Int = 255): Int {
    val c = TextView(this).currentTextColor
    return Color.argb(alpha, Color.red(c), Color.green(c), Color.blue(c))
}

/** Dégradé d'orange pour les zones, du plus sombre (zone 1) au plus clair. */
val ZONE_SHADES = intArrayOf(
    Color.rgb(0x4A, 0x2A, 0x10), Color.rgb(0x7A, 0x43, 0x16), Color.rgb(0xA8, 0x5A, 0x14), Color.rgb(0xD0, 0x70, 0x1A),
    Color.rgb(0xFF, 0x8A, 0x1F), Color.rgb(0xFF, 0xA9, 0x4D), Color.rgb(0xFF, 0xC9, 0x8A),
)

/**
 * Graphique le long de la sortie (axe des x = distance) : une série en aire orange, l'altitude
 * en fond, la moyenne en pointillés, éventuellement une seconde série en ligne ([overlay]) et
 * une aire rouge ([under]). Le doigt déplace un curseur partagé ([onSelect]).
 */
class SeriesChart(context: Context) : View(context) {
    var track: RideTrack? = null
    var values: DoubleArray? = null
    var maxValue = Double.NaN
    /** Valeur du bas du graphique (négative pour la pente : l'aire part alors de zéro). */
    var minValue = 0.0
    /** Couleur de l'aire point par point (sinon orange). */
    var colors: IntArray? = null
    var showAltitude = true
    var avg = Double.NaN
    var overlay: DoubleArray? = null
    var overlayMin = 0.0
    var overlayMax = 1.0
    var under: DoubleArray? = null
    var underMax = 1.0
    private val underPaint = Paint().apply { color = Color.argb(0x60, 0xE8, 0x23, 0x1A) }
    var format: (Int) -> String = { "" }
    var selected = -1
        set(v) { field = v; invalidate() }
    var onSelect: (Int) -> Unit = {}

    private val d = resources.displayMetrics.density
    private val alt = Paint().apply { color = context.fg(0x30) }
    private val area = Paint().apply { color = Color.argb(0x8C, 0xFF, 0x8A, 0x1F) }
    private val colorArea = Paint()
    private val zero = Paint().apply { color = context.fg(0x80); strokeWidth = resources.displayMetrics.density }
    private val top = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SPOOR_ORANGE; style = Paint.Style.STROKE; strokeWidth = 1.5f * d }
    private val over = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SPOOR_ORANGE; style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.fg(0xC0); style = Paint.Style.STROKE; strokeWidth = d; pathEffect = DashPathEffect(floatArrayOf(4 * d, 4 * d), 0f) }
    private val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.fg(0x99); textSize = 10 * d }
    private val cursor = Paint().apply { color = context.fg(); strokeWidth = 1.5f * d }
    private val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SPOOR_ORANGE }
    private val bubbleText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 12 * d; isFakeBoldText = true }

    private val topPad get() = 24 * d
    private val bottomPad get() = 14 * d

    override fun onDraw(c: Canvas) {
        val t = track ?: return
        if (t.size < 2 || t.lengthM <= 0) return
        val w = width; val h = height - bottomPad; val h0 = topPad
        val v = values
        val vmax = if (!maxValue.isNaN()) maxValue else (v?.maxOrNull() ?: 1.0) * 1.1
        val vmin = min(minValue, vmax - 1)
        val yv = { x: Double -> (h - (x.coerceIn(vmin, vmax) - vmin) / (vmax - vmin) * (h - h0)).toFloat() }
        val y0 = yv(0.0)
        val cols = colors
        val prof = t.profile
        val okAlt = prof.filter { !it.isNaN() }
        val aLo = okAlt.minOrNull() ?: 0.0
        val aHi = max(okAlt.maxOrNull() ?: 1.0, aLo + 30)
        val ov = overlay; val un = under
        var j = 0
        var lastX = 0f; var lastY = Float.NaN; var lastO = Float.NaN
        for (px in 0 until w) {
            val m = t.lengthM * px / max(1, w - 1)
            while (j < t.size - 1 && t.cum[j] < m) j++
            val x = px.toFloat()
            if (showAltitude && !prof[j].isNaN()) {
                val y = (h - (prof[j] - aLo) / (aHi - aLo) * (h - h0) * 0.85).toFloat()
                c.drawLine(x, y, x, h, alt)
            }
            if (un != null) {
                val y = (h - min(1.0, max(0.0, un[j]) / underMax) * (h - h0)).toFloat()
                c.drawLine(x, y, x, h, underPaint)
            }
            if (v != null) {
                val y = yv(v[j])
                if (cols != null) colorArea.color = Color.argb(0xB0, Color.red(cols[j]), Color.green(cols[j]), Color.blue(cols[j]))
                c.drawLine(x, y, x, if (vmin < 0) y0 else h, if (cols != null) colorArea else area)
                if (!lastY.isNaN()) c.drawLine(lastX, lastY, x, y, top)
                lastY = y
            }
            if (ov != null && !ov[j].isNaN()) {
                val y = (h - (ov[j] - overlayMin) / (overlayMax - overlayMin) * (h - h0)).toFloat()
                if (!lastO.isNaN()) c.drawLine(lastX, lastO, x, y, over)
                lastO = y
            }
            lastX = x
        }
        if (!avg.isNaN() && v != null) {
            val y = yv(avg)
            c.drawLine(0f, y, w.toFloat(), y, dash)
        }
        if (vmin < 0 && v != null) c.drawLine(0f, y0, w.toFloat(), y0, zero)
        // Graduations en km.
        val km = t.lengthM / 1000
        val step = listOf(1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0).firstOrNull { km / it <= 5 } ?: 200.0
        var k = 0.0
        while (k <= km) {
            val x = (k / km * w).toFloat()
            val label = if (k == 0.0) "0" else "${k.toInt()} km"
            val tw = axis.measureText(label)
            c.drawText(label, min(max(0f, x - tw / 2), w - tw), height - 2 * d, axis)
            k += step
        }
        // Curseur et valeur au doigt.
        if (selected in 0 until t.size) {
            val x = (t.cum[selected] / t.lengthM * w).toFloat()
            c.drawLine(x, h0, x, h, cursor)
            val label = format(selected)
            if (label.isNotEmpty()) {
                val tw = bubbleText.measureText(label)
                val bx = min(max(0f, x - tw / 2 - 8 * d), w - tw - 16 * d)
                c.drawRoundRect(RectF(bx, 0f, bx + tw + 16 * d, 20 * d), 6 * d, 6 * d, bubble)
                c.drawText(label, bx + 8 * d, 14.5f * d, bubbleText)
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val t = track ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val m = (e.x / width).coerceIn(0f, 1f) * t.lengthM
                var i = t.cum.indexOfFirst { it >= m }
                if (i < 0) i = t.size - 1
                selected = i
                onSelect(i)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
}

/** Courbe de puissance (meilleurs efforts), axe des durées en logarithme : sortie en orange, année en brun. */
class CurveChart(context: Context) : View(context) {
    var ride: IntArray = IntArray(0)
    var year: IntArray = IntArray(0)
    private val d = resources.displayMetrics.density
    private val pRide = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SPOOR_ORANGE; style = Paint.Style.STROKE; strokeWidth = 2.5f * d; strokeJoin = Paint.Join.ROUND }
    private val pYear = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x8A, 0x5A, 0x2A); style = Paint.Style.STROKE; strokeWidth = 2f * d; strokeJoin = Paint.Join.ROUND }
    private val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.fg(0x99); textSize = 10 * d }
    private val grid = Paint().apply { color = context.fg(0x22) }

    override fun onDraw(c: Canvas) {
        val durs = RideAnalysis.DURATIONS
        val maxW = (ride + year).maxOrNull()?.takeIf { it > 0 } ?: return
        val h = height - 14 * d; val w = width.toFloat()
        val lx = { s: Int -> (ln(s / 5.0) / ln(durs.last() / 5.0) * w).toFloat() }
        val ly = { v: Int -> (h - v / (maxW * 1.1) * (h - 4 * d)).toFloat() }
        for (frac in listOf(0.25, 0.5, 0.75)) c.drawLine(0f, (h * frac).toFloat(), w, (h * frac).toFloat(), grid)
        fun draw(a: IntArray, p: Paint) {
            val path = Path(); var started = false
            for (k in durs.indices) {
                if (a.getOrElse(k) { -1 } <= 0) continue
                if (!started) { path.moveTo(lx(durs[k]), ly(a[k])); started = true } else path.lineTo(lx(durs[k]), ly(a[k]))
            }
            c.drawPath(path, p)
        }
        draw(year, pYear)
        draw(ride, pRide)
        for (s in intArrayOf(5, 60, 300, 1200, 3600, 14400)) {
            val label = RideAnalysis.durationLabel(s)
            val tw = axis.measureText(label)
            c.drawText(label, min(max(0f, lx(s) - tw / 2), w - tw), height - 2 * d, axis)
        }
        c.drawText("${maxW} W", 0f, 10 * d, axis)
    }
}

/**
 * Évolution d'une valeur dans le temps : points (valeur de chaque sortie), estimation (ligne
 * orange en paliers) et valeurs définies (pointillés, avec un rond à chaque changement).
 */
class EvolutionChart(context: Context) : View(context) {
    var fromMs = 0L
    var toMs = 1L
    var points: List<Pair<Long, Int>> = emptyList()
    var estimate: List<Pair<Long, Int>> = emptyList()
    var defined: List<SportProfile.Def> = emptyList()
    var unit = ""
    /** Date choisie au doigt (−1 = aucune). */
    private var selMs = -1L
    private var lastXOf: ((Long) -> Float)? = null
    private val d = resources.displayMetrics.density
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x8A, 0x5A, 0x2A) }
    private val selDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SPOOR_ORANGE; style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
    private val cursor = Paint().apply { color = context.fg(0xB0); strokeWidth = 1.5f * d }
    private val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SPOOR_ORANGE }
    private val bubbleText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 12 * d; isFakeBoldText = true }
    private val est = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SPOOR_ORANGE; style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
    private val def = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.fg(); style = Paint.Style.STROKE; strokeWidth = 2f * d; pathEffect = DashPathEffect(floatArrayOf(5 * d, 4 * d), 0f) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.fg(); style = Paint.Style.STROKE; strokeWidth = 2f * d }
    private val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.fg(0x99); textSize = 10 * d }
    private val grid = Paint().apply { color = context.fg(0x22) }

    override fun onDraw(c: Canvas) {
        val vis = points.filter { it.first in fromMs..toMs }
        val all = vis.map { it.second } + estimate.map { it.second } + defined.filter { it.value > 0 }.map { it.value }
        if (all.isEmpty()) { c.drawText("Pas encore de données", 0f, height / 2f, axis); return }
        var lo = all.min().toDouble(); var hi = all.max().toDouble()
        val pad = max(5.0, (hi - lo) * 0.15); lo -= pad; hi += pad
        val h = height - 14 * d; val w = width.toFloat(); val left = 30 * d
        val xOf = { ms: Long -> (left + (ms - fromMs).toDouble() / max(1L, toMs - fromMs) * (w - left)).toFloat() }
        val yOf = { v: Double -> (h - (v - lo) / (hi - lo) * (h - 28 * d)).toFloat() }
        lastXOf = xOf
        for (k in 0..2) {
            val v = lo + (hi - lo) * (k + 0.5) / 3
            val y = yOf(v)
            c.drawLine(left, y, w, y, grid)
            c.drawText("${v.toInt()}", 0f, y + 4 * d, axis)
        }
        for ((ms, v) in vis) c.drawCircle(xOf(ms), yOf(v.toDouble()), 1.8f * d, dot)
        // Estimation en paliers.
        val e = estimate.filter { it.first <= toMs }
        if (e.isNotEmpty()) {
            val p = Path()
            var started = false; var lastV = 0
            for ((ms, v) in e) {
                val x = xOf(max(ms, fromMs)); val y = yOf(v.toDouble())
                if (!started) { p.moveTo(x, y); started = true } else { p.lineTo(x, yOf(lastV.toDouble())); p.lineTo(x, y) }
                lastV = v
            }
            p.lineTo(w, yOf(lastV.toDouble()))
            c.drawPath(p, est)
        }
        // Valeurs définies.
        var prev: SportProfile.Def? = defined.lastOrNull { it.ms < fromMs }
        val segs = defined.filter { it.ms in fromMs..toMs }
        var x0 = left
        for (dd in segs + listOf(SportProfile.Def(toMs, -1))) {
            val x1 = xOf(dd.ms)
            prev?.takeIf { it.value > 0 }?.let { c.drawLine(x0, yOf(it.value.toDouble()), x1, yOf(it.value.toDouble()), def) }
            if (dd.value > 0) c.drawCircle(x1, yOf(dd.value.toDouble()), 4 * d, ring)
            prev = dd; x0 = x1
        }
        val f = java.text.SimpleDateFormat("MMM yy", Locale.FRANCE)
        for (k in 0..3) {
            val ms = fromMs + (toMs - fromMs) * k / 3
            val label = f.format(java.util.Date(ms))
            val tw = axis.measureText(label)
            c.drawText(label, min(max(left, xOf(ms) - tw / 2), w - tw), height - 2 * d, axis)
        }
        // Valeurs à la date choisie au doigt.
        if (selMs >= 0) {
            val x = xOf(selMs)
            c.drawLine(x, 24 * d, x, h, cursor)
            val pt = vis.filter { it.first == selMs }.maxByOrNull { it.second }
            pt?.let { c.drawCircle(x, yOf(it.second.toDouble()), 5 * d, selDot) }
            val e = estimate.lastOrNull { it.first <= selMs }?.second
            val df = defined.lastOrNull { it.ms <= selMs }?.value?.takeIf { it > 0 }
            val label = listOfNotNull(
                java.text.SimpleDateFormat("d MMM yy", Locale.FRANCE).format(java.util.Date(selMs)),
                pt?.let { "sortie ${it.second}" }, e?.let { "est. $it" }, df?.let { "définie $it" },
            ).joinToString(" · ") + if (unit.isNotEmpty()) " $unit" else ""
            val tw = bubbleText.measureText(label)
            val bx = min(max(0f, x - tw / 2 - 8 * d), w - tw - 16 * d)
            c.drawRoundRect(RectF(bx, 0f, bx + tw + 16 * d, 20 * d), 6 * d, 6 * d, bubble)
            c.drawText(label, bx + 8 * d, 14.5f * d, bubbleText)
        }
    }

    companion object {
        /** Dernier toucher, pour ne pas redessiner l'écran sous le doigt. */
        @Volatile var lastTouchMs = 0L
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val xOf = lastXOf ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastTouchMs = System.currentTimeMillis()
                val vis = points.filter { it.first in fromMs..toMs }
                // La sortie la plus proche du doigt ; sans sortie, la date sous le doigt.
                selMs = vis.minByOrNull { kotlin.math.abs(xOf(it.first) - e.x) }?.first
                    ?: (fromMs + ((e.x - 30 * d) / (width - 30 * d)).coerceIn(0f, 1f) * (toMs - fromMs)).toLong()
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
}

/** Barres de zones : nom, barre proportionnelle, pourcentage, bornes. */
fun Context.zoneBars(shares: DoubleArray, ranges: List<String>, names: List<String>): LinearLayout {
    val box = column().apply { setPadding(0, 0, 0, 0) }
    val top = shares.maxOrNull()?.takeIf { it > 0 } ?: 1.0
    for (z in shares.indices.reversed()) {
        val r = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(0, dp(3), 0, dp(3)) }
        r.addView(text("Z${z + 1}", 14f, true), LinearLayout.LayoutParams(dp(32), LinearLayout.LayoutParams.WRAP_CONTENT))
        val barArea = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        val bar = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setColor(ZONE_SHADES[(z * (ZONE_SHADES.size - 1)) / max(1, shares.size - 1)]) }
        }
        barArea.addView(bar, LinearLayout.LayoutParams(0, dp(16), max(0.02, shares[z] / top).toFloat() * 0.75f))
        barArea.addView(text(" ${Math.round(shares[z] * 100)} %", 14f, true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f - max(0.02, shares[z] / top).toFloat() * 0.75f))
        r.addView(barArea, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(text(ranges.getOrElse(z) { "" }, 12f).apply { alpha = 0.6f; gravity = android.view.Gravity.END },
            LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT))
        box.addView(r)
    }
    box.addView(text(names.mapIndexed { i, n -> "Z${i + 1} $n" }.joinToString(" · "), 12f).apply { alpha = 0.6f })
    return box
}

/** Grosse icône d'onglet : contour orange, plein orange si choisie. */
fun Context.bigTab(icon: Int, label: String, selected: Boolean, onClick: () -> Unit): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    gravity = android.view.Gravity.CENTER
    setPadding(0, dp(8), 0, dp(6))
    background = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        if (selected) setColor(SPOOR_ORANGE) else setStroke(dp(2), Color.rgb(0x5A, 0x3A, 0x1A))
    }
    isClickable = true
    setOnClickListener { onClick() }
    addView(android.widget.ImageView(context).apply {
        setImageResource(icon)
        imageTintList = android.content.res.ColorStateList.valueOf(if (selected) Color.BLACK else SPOOR_ORANGE)
    }, LinearLayout.LayoutParams(dp(28), dp(28)))
    addView(TextView(context).apply {
        text = label
        textSize = 12f
        gravity = android.view.Gravity.CENTER
        maxLines = 1
        if (selected) setTextColor(Color.BLACK)
    })
}
