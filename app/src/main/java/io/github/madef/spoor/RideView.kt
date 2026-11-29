package io.github.madef.spoor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.BatteryManager
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Écran de sortie dessiné à la main : noir pur, chiffres orange condensés, pas de surface
 * pleine. Les tuiles n'apparaissent que pour les capteurs enregistrés ou qui émettent.
 */
class RideView(context: Context, private val settings: Settings) : View(context) {

    var eco = false
        set(v) { field = v; invalidate() }
    var mapShown = false
        set(v) { field = v; invalidate() }
    var touchLocked = false
        set(v) { field = v; invalidate() }

    private val amber = Color.rgb(0xFF, 0x8A, 0x1F)
    private val amberDim = Color.rgb(0x9A, 0x52, 0x0F)
    private val amberFaint = Color.rgb(0x4A, 0x28, 0x08)
    private val alert = Color.rgb(0xFF, 0x3B, 0x1F)

    private val condensed: Typeface = Typeface.create(Typeface.create("sans-serif-condensed", Typeface.NORMAL), 500, false)
    private val labelFace: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = condensed; color = amber }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = condensed; color = amberDim }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = labelFace; color = amberDim; letterSpacing = 0.12f
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = amberFaint; style = Paint.Style.STROKE; strokeWidth = dp(1f)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val clock = SimpleDateFormat("HH:mm", Locale.FRANCE)
    private val battery = context.getSystemService(BatteryManager::class.java)

    private class Tile(val label: String, val value: String, val unit: String, val sub: String? = null, val alert: Boolean = false)

    private fun dp(v: Float) = v * resources.displayMetrics.density

    init {
        setBackgroundColor(Color.BLACK)
    }

    override fun onDraw(canvas: Canvas) {
        if (eco) return // écran entièrement noir

        val pad = dp(14f)
        val kinds = settings.sensors.map { it.kind }.toSet()
        val hasRadar = Kinds.RADAR in kinds || Hub.radarConnected
        val radarW = if (hasRadar) dp(16f) else 0f
        val left = pad
        val right = width - pad - radarW - (if (hasRadar) dp(8f) else 0f)
        var top = pad
        val bottom = height - pad

        // Barre d'état.
        val statusH = dp(22f)
        drawStatus(canvas, left, right, top, statusH, kinds)
        top += statusH + dp(10f)

        // Zone carte (à la demande).
        var contentBottom = bottom
        if (mapShown) {
            val mapTop = top + (bottom - top) * 0.52f
            val r = RectF(left, mapTop, right, bottom)
            canvas.drawRoundRect(r, dp(10f), dp(10f), linePaint)
            labelPaint.textSize = dp(13f)
            labelPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("CARTE : BIENTÔT", r.centerX(), r.centerY(), labelPaint)
            labelPaint.textAlign = Paint.Align.LEFT
            contentBottom = mapTop - dp(12f)
        }

        val tiles = buildTiles(kinds)
        val hero = tiles.first()
        val footer = listOf(durationTile(), distanceTile())
        val grid = tiles.drop(1)

        val avail = contentBottom - top
        val heroH = avail * (if (mapShown) 0.30f else 0.24f)
        drawTile(canvas, hero, left, top, right - left, heroH, hero = true)
        top += heroH + dp(8f)

        val footerH = avail * (if (mapShown) 0.20f else 0.14f)
        val rows = (grid.size + 1) / 2
        val gridH = contentBottom - footerH - dp(12f) - top
        if (rows > 0) {
            val rowH = gridH / rows
            val colW = (right - left - dp(12f)) / 2
            grid.forEachIndexed { i, t ->
                val x = left + (i % 2) * (colW + dp(12f))
                val y = top + (i / 2) * rowH
                drawTile(canvas, t, x, y, colW, rowH, hero = false)
            }
        }

        // Pied : durée et distance, sous un filet.
        val fy = contentBottom - footerH
        canvas.drawLine(left, fy - dp(6f), right, fy - dp(6f), linePaint)
        val colW = (right - left - dp(12f)) / 2
        drawTile(canvas, footer[0], left, fy, colW, footerH, hero = false)
        drawTile(canvas, footer[1], left + colW + dp(12f), fy, colW, footerH, hero = false)

        if (hasRadar) drawRadar(canvas, width - pad - radarW, pad + statusH + dp(10f), radarW, bottom)
    }

    private fun buildTiles(kinds: Set<String>): List<Tile> {
        val hasPower = Kinds.POWER in kinds || Hub.power.value != null
        val hasHeart = Kinds.HEART in kinds || Hub.heartRate.value != null
        val hasCadence = hasPower || Kinds.CSC in kinds || Hub.cadence.value != null

        val speedTile = Tile(
            "VITESSE", fmt(Hub.currentSpeed(), 1), "km/h",
            Hub.averageSpeed()?.let { "moy ${fmt(it, 1)}" },
        )
        val tiles = mutableListOf<Tile>()
        if (hasPower) {
            val p3 = if (Hub.power.fresh) Hub.power.rolling(3000) else null
            tiles += Tile("PUISSANCE 3 S", fmt(p3, 0), "W", Hub.power.average()?.let { "moy ${fmt(it, 0)}" })
            tiles += speedTile
        } else {
            tiles += speedTile
        }
        if (hasCadence) {
            tiles += Tile("CADENCE", fmt(if (Hub.cadence.fresh) Hub.cadence.value else null, 0), "tr/min",
                Hub.cadence.average()?.let { "moy ${fmt(it, 0)}" })
        }
        if (hasHeart) {
            tiles += Tile("CARDIO", fmt(if (Hub.heartRate.fresh) Hub.heartRate.value else null, 0), "bpm",
                Hub.heartRate.average()?.let { "moy ${fmt(it, 0)}" })
        }
        tiles += Tile("DÉNIVELÉ +", fmt(Hub.elevationGainM, 0), "m")
        tiles += Tile("HEURE", clock.format(Date()), "")
        return tiles
    }

    private fun durationTile(): Tile {
        val moving = Hub.movingMs
        return Tile("DURÉE", hms(Hub.elapsedMs()), "", if (moving > 0) "mvt ${hms(moving)}" else null)
    }

    private fun distanceTile() = Tile("DISTANCE", fmt(Hub.distanceM / 1000.0, if (Hub.distanceM < 100_000) 2 else 1), "km")

    private fun drawTile(c: Canvas, t: Tile, x: Float, y: Float, w: Float, h: Float, hero: Boolean) {
        val labelSize = if (hero) dp(13f) else dp(11f)
        labelPaint.textSize = labelSize
        c.drawText(t.label, x, y + labelSize, labelPaint)

        val valueTop = y + labelSize + dp(4f)
        val subH = if (t.sub != null) h * (if (hero) 0.0f else 0.22f) else 0f
        var size = (h - (valueTop - y) - subH) * 0.92f
        size = size.coerceAtMost(if (hero) dp(150f) else dp(80f))
        valuePaint.textSize = size
        unitPaint.textSize = (size * 0.32f).coerceAtLeast(dp(12f))
        // Réduit si la valeur ne tient pas en largeur.
        val unitW = if (t.unit.isEmpty()) 0f else unitPaint.measureText(" " + t.unit)
        val subW = if (hero && t.sub != null) w * 0.28f else 0f
        val maxW = w - unitW - subW
        val vw = valuePaint.measureText(t.value)
        if (vw > maxW && vw > 0) {
            valuePaint.textSize = size * maxW / vw
            unitPaint.textSize = (valuePaint.textSize * 0.32f).coerceAtLeast(dp(12f))
        }
        val baseline = valueTop + valuePaint.textSize * 0.80f
        valuePaint.color = if (t.alert) alert else amber
        c.drawText(t.value, x, baseline, valuePaint)
        val afterValue = x + valuePaint.measureText(t.value)
        if (t.unit.isNotEmpty()) c.drawText(" " + t.unit, afterValue, baseline, unitPaint)

        val sub = t.sub ?: return
        if (hero) {
            unitPaint.textSize = dp(26f)
            unitPaint.textAlign = Paint.Align.RIGHT
            c.drawText(sub, x + w, baseline, unitPaint)
            unitPaint.textAlign = Paint.Align.LEFT
        } else {
            unitPaint.textSize = (subH * 0.75f).coerceIn(dp(12f), dp(26f))
            c.drawText(sub, x, baseline + unitPaint.textSize * 1.15f, unitPaint)
        }
    }

    private fun drawStatus(c: Canvas, left: Float, right: Float, top: Float, h: Float, kinds: Set<String>) {
        labelPaint.textSize = dp(12f)
        val y = top + h * 0.75f
        var x = left
        fun item(text: String, ok: Boolean) {
            dotPaint.color = if (ok) amber else amberFaint
            c.drawCircle(x + dp(3f), y - dp(4f), dp(3f), dotPaint)
            x += dp(10f)
            c.drawText(text, x, y, labelPaint)
            x += labelPaint.measureText(text) + dp(12f)
        }
        val gps = when {
            !Hub.gpsEnabled -> "GPS OFF"
            Hub.gpsFresh -> "GPS ${Hub.satsUsed} SAT ±${Hub.gpsAccuracyM.toInt()} M"
            else -> "GPS ${Hub.satsUsed}/${Hub.satsVisible}…"
        }
        item(gps, Hub.gpsFresh)
        if (Kinds.POWER in kinds) item("PWR", Hub.power.fresh)
        if (Kinds.HEART in kinds) item("FC", Hub.heartRate.fresh)
        if (Kinds.RADAR in kinds) item("RADAR", Hub.radarConnected)
        if (touchLocked) item("VERROU", true)

        val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val rightText = clock.format(Date()) + if (level >= 0) " · $level %" else ""
        labelPaint.textAlign = Paint.Align.RIGHT
        c.drawText(rightText, right, y, labelPaint)
        labelPaint.textAlign = Paint.Align.LEFT
    }

    /** Bandeau radar vertical : le vélo en bas, 150 m en haut, un point par véhicule. */
    private fun drawRadar(c: Canvas, x: Float, top: Float, w: Float, bottom: Float) {
        val cx = x + w / 2
        val vehicles = Hub.radarDistances
        linePaint.color = if (vehicles.isNotEmpty()) amberDim else amberFaint
        c.drawLine(cx, top, cx, bottom, linePaint)
        linePaint.color = amberFaint
        for (d in vehicles) {
            val frac = (d.coerceIn(0, 150) / 150f)
            val y = bottom - frac * (bottom - top)
            dotPaint.color = if (d < 40) alert else amber
            c.drawCircle(cx, y, w / 2, dotPaint)
        }
        if (!Hub.radarConnected) {
            labelPaint.textSize = dp(10f)
            labelPaint.textAlign = Paint.Align.CENTER
            c.drawText("—", cx, bottom, labelPaint)
            labelPaint.textAlign = Paint.Align.LEFT
        }
    }

    private fun fmt(v: Double?, decimals: Int): String =
        if (v == null) "—" else String.format(Locale.FRANCE, "%.${decimals}f", v)

    private fun hms(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.FRANCE, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
    }
}
