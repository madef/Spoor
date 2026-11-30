package io.github.madef.spoor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

/**
 * Menu complet de la sortie : toutes les actions en grandes tuiles avec icône, au toucher
 * (le tactile est déverrouillé quand il s'ouvre).
 */
class FullMenuView(context: Context) : View(context) {

    class Tile(val icon: Int, val title: String, val sub: String? = null, val danger: Boolean = false, val action: () -> Unit)

    var tiles: List<Tile> = emptyList()
        set(v) { field = v; invalidate() }
    var onClose: () -> Unit = {}

    private val amber = Color.rgb(0xFF, 0x8A, 0x1F)
    private val amberDim = Color.rgb(0x9A, 0x52, 0x0F)
    private val amberFaint = Color.rgb(0x4A, 0x28, 0x08)
    private val alert = Color.rgb(0xFF, 0x3B, 0x1F)
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.create("sans-serif-condensed", Typeface.NORMAL), 600, false)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif", Typeface.NORMAL); color = amberDim }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.5f) }
    private val hit = ArrayList<Pair<RectF, Tile>>()
    private var pressed: Tile? = null

    val isOpen get() = visibility == VISIBLE

    init {
        setBackgroundColor(Color.BLACK)
        visibility = GONE
    }

    fun open(t: List<Tile>) { tiles = t; visibility = VISIBLE }
    fun close() { if (isOpen) { visibility = GONE; onClose() } }

    override fun onDraw(c: Canvas) {
        hit.clear()
        val pad = dp(16f)
        titlePaint.textSize = dp(15f); titlePaint.letterSpacing = 0.14f; titlePaint.color = amberDim
        c.drawText("MENU COMPLET", pad, pad + dp(20f), titlePaint)
        titlePaint.letterSpacing = 0f
        val top = pad + dp(40f)
        val cols = if (width > height) 4 else 2
        val gap = dp(12f)
        val rows = (tiles.size + cols - 1) / cols
        val w = (width - 2 * pad - gap * (cols - 1)) / cols
        val h = ((height - top - pad - gap * (rows - 1)) / rows.coerceAtLeast(1)).coerceIn(dp(84f), dp(150f))
        tiles.forEachIndexed { i, t ->
            val x = pad + (i % cols) * (w + gap)
            val y = top + (i / cols) * (h + gap)
            val r = RectF(x, y, x + w, y + h)
            hit += r to t
            val col = if (t.danger) alert else amber
            frame.color = if (pressed === t) col else amberFaint
            c.drawRoundRect(r, dp(12f), dp(12f), frame)
            val iconS = (h * 0.34f).coerceAtMost(dp(40f)).toInt()
            context.getDrawable(t.icon)?.mutate()?.let { dr ->
                dr.setTint(col)
                val ix = (r.left + dp(14f)).toInt(); val iy = (r.top + dp(12f)).toInt()
                dr.setBounds(ix, iy, ix + iconS, iy + iconS)
                dr.draw(c)
            }
            titlePaint.color = col
            titlePaint.textSize = dp(20f)
            val ty = r.top + dp(12f) + iconS + dp(26f)
            c.drawText(fit(t.title, titlePaint, w - dp(24f)), r.left + dp(14f), ty.coerceAtMost(r.bottom - dp(24f)), titlePaint)
            t.sub?.let {
                subPaint.textSize = dp(12.5f)
                c.drawText(fit(it, subPaint, w - dp(24f)), r.left + dp(14f), (ty + dp(18f)).coerceAtMost(r.bottom - dp(8f)), subPaint)
            }
        }
    }

    private fun fit(s: String, p: Paint, w: Float): String {
        if (p.measureText(s) <= w) return s
        var n = s.length
        while (n > 1 && p.measureText(s.substring(0, n) + "…") > w) n--
        return s.substring(0, n) + "…"
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val t = hit.firstOrNull { it.first.contains(e.x, e.y) }?.second
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { pressed = t; invalidate() }
            MotionEvent.ACTION_UP -> {
                val p = pressed; pressed = null; invalidate()
                if (p != null && p === t) p.action()
            }
            MotionEvent.ACTION_CANCEL -> { pressed = null; invalidate() }
        }
        return true
    }
}
