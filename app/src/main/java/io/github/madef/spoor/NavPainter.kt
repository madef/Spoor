package io.github.madef.spoor

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Dessin de la navigation sur l'écran de sortie : bandeau du prochain virage, ligne de
 * progression et carte minimaliste (le tracé seul, orienté dans le sens de marche).
 */
class NavPainter(
    private val density: Float,
    private val amber: Int, private val amberDim: Int, private val amberFaint: Int, private val alert: Int,
    condensed: Typeface, labelFace: Typeface,
) {
    private fun dp(v: Float) = v * density

    private val value = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = condensed; color = amber }
    private val unit = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = condensed; color = amberDim }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = labelFace; color = amberDim; letterSpacing = 0.1f }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val clock = SimpleDateFormat("HH:mm", Locale.FRANCE)

    /** Bandeau agrandi : virage proche, hors tracé ou arrivée. */
    fun big(): Boolean {
        val d = Navigator.distToNext() ?: return false
        return Navigator.offRoute || Navigator.arrived || (Navigator.hasFix && d <= Navigator.APPROACH_M)
    }

    fun drawBanner(c: Canvas, r: RectF, big: Boolean) {
        val route = Navigator.route ?: return
        val off = Navigator.offRoute
        frame.color = when { off -> alert; big -> amber; else -> amberFaint }
        frame.strokeWidth = dp(if (big) 2f else 1f)
        c.drawRoundRect(r, dp(10f), dp(10f), frame)

        val pad = dp(10f)
        val thenH = if (big) dp(22f) else dp(20f)
        val mainBottom = r.bottom - thenH
        val iconSize = (mainBottom - r.top - pad * 1.2f)
        val iconR = RectF(r.left + pad, r.top + pad * 0.8f, r.left + pad + iconSize * 0.8f, r.top + pad * 0.8f + iconSize)
        val textX = iconR.right + dp(12f)
        val color = if (off) alert else amber

        val distText: String
        val unitText: String
        val what: String
        var thenLeft: String? = null
        var thenRight: String? = null
        when {
            !Navigator.hasFix -> {
                drawStraight(c, iconR, 0.0, amberDim)
                distText = "GPS…"; unitText = ""
                what = route.name.uppercase()
                thenLeft = "${km(route.lengthM)} · ${route.turns.size - 1} VIRAGES"
            }
            Navigator.arrived -> {
                drawStraight(c, iconR, 0.0, color)
                distText = "ARRIVÉE"; unitText = ""
                what = "${km(route.lengthM)} · TRACÉ TERMINÉ"
            }
            off -> {
                val rel = Navigator.rejoinRelDeg()
                drawStraight(c, iconR, rel ?: 0.0, color)
                val (d, u) = dist(Navigator.offDistM)
                distText = d; unitText = u
                what = "HORS TRACÉ · REJOINDRE " + when {
                    rel == null -> "LE TRACÉ"
                    abs(rel) < 30 -> "DEVANT"
                    abs(rel) > 150 -> "DERRIÈRE"
                    rel > 0 -> "À DROITE"
                    else -> "À GAUCHE"
                }
                thenLeft = "PAS DE RECALCUL : REVIENS SUR LE TRACÉ"
            }
            else -> {
                val t = Navigator.nextTurn() ?: return
                if (t.kind == TurnKind.ARRIVE) drawStraight(c, iconR, 0.0, color) else drawTurn(c, iconR, t.delta, color)
                val (d, u) = dist(Navigator.distToNext() ?: 0.0)
                distText = d; unitText = u
                what = t.kind.short
                Navigator.turnAfter()?.let { n ->
                    val gap = n.atM - t.atM
                    val (gd, gu) = dist(gap)
                    thenLeft = if (n.kind == TurnKind.ARRIVE) "PUIS ARRIVÉE À $gd ${gu.uppercase()}" else "PUIS ${n.kind.short} À $gd ${gu.uppercase()}"
                }
                thenRight = "VIRAGE ${Navigator.nextTurnIndex + 1} / ${route.turns.size - 1}".takeIf { t.kind != TurnKind.ARRIVE }
            }
        }

        // Distance, grande.
        val labelSize = dp(if (big) 13f else 11f)
        val maxW = r.right - pad - textX
        value.color = color
        value.textSize = (mainBottom - r.top - labelSize - pad * 1.4f) * 1.05f
        unit.textSize = value.textSize * 0.36f
        val unitW = if (unitText.isEmpty()) 0f else unit.measureText(" $unitText")
        val vw = value.measureText(distText)
        if (vw + unitW > maxW) { value.textSize *= maxW / (vw + unitW); unit.textSize = value.textSize * 0.36f }
        val base = r.top + pad * 0.6f + value.textSize * 0.82f
        c.drawText(distText, textX, base, value)
        if (unitText.isNotEmpty()) c.drawText(" $unitText", textX + value.measureText(distText), base, unit)
        label.textSize = labelSize
        label.color = if (off) alert else if (big) amber else amberDim
        fitText(c, what, textX, base + labelSize * 1.5f, maxW)

        // Ligne « puis… ».
        frame.color = if (off) alert else amberFaint
        frame.strokeWidth = dp(1f)
        c.drawLine(r.left + pad, mainBottom, r.right - pad, mainBottom, frame)
        label.textSize = dp(10f)
        label.color = amberDim
        val y = mainBottom + thenH * 0.68f
        var rightW = 0f
        thenRight?.let {
            label.textAlign = Paint.Align.RIGHT
            c.drawText(it, r.right - pad, y, label)
            label.textAlign = Paint.Align.LEFT
            rightW = label.measureText(it) + dp(10f)
        }
        thenLeft?.let { fitText(c, it, r.left + pad, y, r.width() - pad * 2 - rightW) }
    }

    /** Ligne sous le bandeau : distance et D+ restants, heure d'arrivée estimée, barre de progression. */
    fun drawProgress(c: Canvas, left: Float, right: Float, top: Float): Float {
        val route = Navigator.route ?: return 0f
        label.textSize = dp(10f)
        label.color = amberDim
        val y = top + dp(11f)
        val remaining = Navigator.remainingM()
        val kmh = Hub.averageSpeed()?.takeIf { it > 8 } ?: 20.0
        val eta = clock.format(Date(System.currentTimeMillis() + (remaining / (kmh / 3.6) * 1000).toLong()))
        c.drawText("RESTE ${km(remaining)}", left, y, label)
        label.textAlign = Paint.Align.CENTER
        if (route.gainM > 0) c.drawText("D+ RESTANT ${Navigator.remainingGainM().toInt()} M", (left + right) / 2, y, label)
        label.textAlign = Paint.Align.RIGHT
        c.drawText("ARRIVÉE ≈ $eta", right, y, label)
        label.textAlign = Paint.Align.LEFT
        val barY = y + dp(7f)
        stroke.strokeWidth = dp(3f)
        stroke.color = amberFaint
        c.drawLine(left, barY, right, barY, stroke)
        stroke.color = amber
        val frac = if (route.lengthM > 0) (Navigator.alongM / route.lengthM).toFloat().coerceIn(0f, 1f) else 0f
        if (frac > 0) c.drawLine(left, barY, left + (right - left) * frac, barY, stroke)
        return dp(24f)
    }

    /** Carte : le tracé autour de soi, sens de marche en haut, 600 m de haut. */
    fun drawMap(c: Canvas, r: RectF) {
        frame.color = amberFaint
        frame.strokeWidth = dp(1f)
        c.drawRoundRect(r, dp(10f), dp(10f), frame)
        val route = Navigator.route ?: return
        c.save()
        c.clipRect(r.left + dp(1f), r.top + dp(1f), r.right - dp(1f), r.bottom - dp(1f))
        val metersPerPx = 600.0 / r.height()
        val cx = r.centerX()
        val cy = r.top + r.height() * 0.72f
        val (lat0, lon0) = if (Navigator.hasFix) Navigator.posLat to Navigator.posLon else route.lat[0] to route.lon[0]
        val h = Math.toRadians(Navigator.heading ?: 0.0)
        val ch = cos(h); val sh = sin(h)
        fun sx(lat: Double, lon: Double): Pair<Float, Float> {
            val (x, y) = Geo.toXY(lat0, lon0, lat, lon)
            val right = x * ch - y * sh
            val fwd = x * sh + y * ch
            return (cx + right / metersPerPx).toFloat() to (cy - fwd / metersPerPx).toFloat()
        }
        // Fond de carte, sous le tracé.
        Navigator.map?.let { drawBase(c, it, lat0, lon0, ch, sh, cx, cy, metersPerPx, r) }

        val along = Navigator.alongM
        val from = indexAt(route, along - 600)
        val to = indexAt(route, along + 1500)
        stroke.strokeWidth = dp(5f)
        val ridden = Path(); val ahead = Path()
        var started = false
        var aheadStarted = false
        for (i in from..to) {
            val (x, y) = sx(route.lat[i], route.lon[i])
            if (route.cum[i] <= along) {
                if (!started) { ridden.moveTo(x, y); started = true } else ridden.lineTo(x, y)
            } else {
                if (!aheadStarted) {
                    // Raccord au point projeté pour que les deux parties se touchent.
                    val (sx0, sy0) = if (Navigator.hasFix) sx(Navigator.snapLat, Navigator.snapLon) else x to y
                    if (started) ridden.lineTo(sx0, sy0)
                    ahead.moveTo(sx0, sy0); aheadStarted = true
                }
                ahead.lineTo(x, y)
            }
        }
        // Liseré noir pour détacher le tracé du fond de carte.
        stroke.color = android.graphics.Color.BLACK
        stroke.strokeWidth = dp(9f)
        c.drawPath(ridden, stroke)
        c.drawPath(ahead, stroke)
        stroke.strokeWidth = dp(5f)
        stroke.color = if (Navigator.map != null) MAP_RIDDEN else amberFaint
        c.drawPath(ridden, stroke)
        stroke.color = amber
        c.drawPath(ahead, stroke)

        // Prochain virage cerclé.
        Navigator.nextTurn()?.let { t ->
            val (tx, ty) = sx(t.lat, t.lon)
            stroke.strokeWidth = dp(2f)
            c.drawCircle(tx, ty, dp(11f), stroke)
        }
        // Hors tracé : pointillés vers le tracé.
        if (Navigator.offRoute && Navigator.hasFix) {
            val (tx, ty) = sx(Navigator.snapLat, Navigator.snapLon)
            val dash = Paint(stroke).apply { color = alert; strokeWidth = dp(2f); pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(5f)), 0f) }
            c.drawLine(cx, cy, tx, ty, dash)
        }
        // Position : flèche pleine.
        fill.color = if (Navigator.offRoute) alert else amber
        val s = dp(10f)
        val p = Path().apply {
            moveTo(cx, cy - s * 1.3f); lineTo(cx + s, cy + s); lineTo(cx, cy + s * 0.45f); lineTo(cx - s, cy + s); close()
        }
        if (Navigator.hasFix) c.drawPath(p, fill)
        // Échelle.
        val barPx = (100 / metersPerPx).toFloat()
        stroke.color = amberDim; stroke.strokeWidth = dp(1.5f)
        val by = r.bottom - dp(10f)
        c.drawLine(r.left + dp(10f), by, r.left + dp(10f) + barPx, by, stroke)
        label.textSize = dp(9f); label.color = amberDim
        c.drawText("100 M", r.left + dp(14f) + barPx, by + dp(3f), label)
        label.textAlign = Paint.Align.RIGHT
        c.drawText((if (Navigator.heading != null) "SENS DE MARCHE EN HAUT" else "NORD EN HAUT") +
            (if (Navigator.map != null) " · © OSM" else " · PAS DE FOND DE CARTE"), r.right - dp(10f), by + dp(3f), label)
        label.textAlign = Paint.Align.LEFT
        c.restore()
    }

    private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val dashTrack = DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f)
    private val dashPath = DashPathEffect(floatArrayOf(dp(2f), dp(3f)), 0f)
    private val dashRail = DashPathEffect(floatArrayOf(dp(8f), dp(5f)), 0f)

    /**
     * Fond de carte en camaïeu d'orange sur noir : forêts et eau en aplats très sombres,
     * routes de plus en plus claires et épaisses selon leur importance, chemins en tirets.
     */
    private fun drawBase(c: Canvas, ways: List<MapWay>, lat0: Double, lon0: Double, ch: Double, sh: Double,
                         cx: Float, cy: Float, metersPerPx: Double, r: RectF) {
        val radiusM = Math.hypot(r.width().toDouble(), r.height().toDouble()) * metersPerPx
        val dLat = (radiusM / 111_320.0 * 1e6).toInt()
        val kx = 111_320.0 * cos(Math.toRadians(lat0)) / 1e6 // mètres par microdegré de longitude
        val ky = 111_320.0 / 1e6
        val dLon = (radiusM / (kx * 1e6) * 1e6).toInt()
        val la0 = (lat0 * 1e6).toInt(); val lo0 = (lon0 * 1e6).toInt()
        val path = Path()
        for (w in ways) {
            if (w.maxLat < la0 - dLat || w.minLat > la0 + dLat || w.maxLon < lo0 - dLon || w.minLon > lo0 + dLon) continue
            path.rewind()
            for (i in w.lat.indices) {
                val x = (w.lon[i] - lo0) * kx
                val y = (w.lat[i] - la0) * ky
                val px = (cx + (x * ch - y * sh) / metersPerPx).toFloat()
                val py = (cy - (x * sh + y * ch) / metersPerPx).toFloat()
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            base.pathEffect = null
            if (w.area) {
                path.close()
                base.style = Paint.Style.FILL
                base.color = if (w.kind == MapKind.WATER) MAP_WATER else MAP_FOREST
                c.drawPath(path, base)
                continue
            }
            base.style = Paint.Style.STROKE
            when (w.kind) {
                MapKind.MAJOR -> { base.color = amberDim; base.strokeWidth = dp(4f) }
                MapKind.MEDIUM -> { base.color = MAP_MEDIUM; base.strokeWidth = dp(3f) }
                MapKind.MINOR -> { base.color = MAP_MINOR; base.strokeWidth = dp(2f) }
                MapKind.TRACK -> { base.color = MAP_MINOR; base.strokeWidth = dp(1.6f); base.pathEffect = dashTrack }
                MapKind.PATH -> { base.color = MAP_MINOR; base.strokeWidth = dp(1.3f); base.pathEffect = dashPath }
                MapKind.STREAM -> { base.color = MAP_STREAM; base.strokeWidth = dp(1.5f) }
                MapKind.RAIL -> { base.color = MAP_MINOR; base.strokeWidth = dp(1.5f); base.pathEffect = dashRail }
                else -> continue
            }
            c.drawPath(path, base)
        }
        base.pathEffect = null
    }

    private fun indexAt(route: Route, m: Double): Int {
        var lo = 0; var hi = route.size - 1
        val d = m.coerceIn(0.0, route.lengthM)
        while (hi - lo > 1) { val mid = (lo + hi) / 2; if (route.cum[mid] <= d) lo = mid else hi = mid }
        return lo
    }

    /** Flèche de virage : tige qui monte, puis branche dans la direction du virage. */
    fun drawTurn(c: Canvas, r: RectF, delta: Double, color: Int) {
        stroke.color = color
        stroke.strokeWidth = r.width() * 0.13f
        fill.color = color
        val cx = r.centerX()
        val cy = r.top + r.height() * 0.45f
        val len = r.width() * 0.5f
        if (abs(delta) >= 160) {
            // Demi-tour : crochet.
            val dir = if (delta > 0) 1 else -1
            val w = r.width() * 0.32f
            val x1 = cx - dir * w / 2; val x2 = cx + dir * w / 2
            val path = Path().apply {
                moveTo(x1, r.bottom)
                lineTo(x1, cy)
                arcTo(RectF(minOf(x1, x2), cy - w / 2, maxOf(x1, x2), cy + w / 2), if (dir > 0) 180f else 0f, (dir * 180).toFloat())
                lineTo(x2, cy + r.height() * 0.22f)
            }
            c.drawPath(path, stroke)
            head(c, x2, cy + r.height() * 0.32f, 180.0, r.width() * 0.26f)
            return
        }
        val a = Math.toRadians(delta)
        val ex = cx + (sin(a) * len).toFloat()
        val ey = cy - (cos(a) * len).toFloat()
        c.drawPath(Path().apply { moveTo(cx, r.bottom); lineTo(cx, cy); lineTo(ex, ey) }, stroke)
        head(c, ex, ey, delta, r.width() * 0.26f)
    }

    /** Flèche droite tournée de [rel] degrés (0 = devant). */
    fun drawStraight(c: Canvas, r: RectF, rel: Double, color: Int) {
        stroke.color = color
        stroke.strokeWidth = r.width() * 0.13f
        fill.color = color
        val cx = r.centerX(); val cy = r.centerY()
        val len = r.height() * 0.42f
        val a = Math.toRadians(rel)
        val dx = (sin(a) * len).toFloat(); val dy = (-cos(a) * len).toFloat()
        c.drawLine(cx - dx, cy - dy, cx + dx * 0.6f, cy + dy * 0.6f, stroke)
        head(c, cx + dx, cy + dy, rel, r.width() * 0.3f)
    }

    /** Pointe de flèche pleine, pointant dans la direction [deg] (0 = haut), sommet en (x, y). */
    private fun head(c: Canvas, x: Float, y: Float, deg: Double, size: Float) {
        c.save()
        c.rotate(deg.toFloat(), x, y)
        c.drawPath(Path().apply {
            moveTo(x, y - size * 0.25f); lineTo(x + size * 0.6f, y + size * 0.6f); lineTo(x - size * 0.6f, y + size * 0.6f); close()
        }, fill)
        c.restore()
    }

    private fun fitText(c: Canvas, text: String, x: Float, y: Float, maxW: Float) {
        val old = label.textSize
        val w = label.measureText(text)
        if (w > maxW && w > 0) label.textSize = old * maxW / w
        c.drawText(text, x, y, label)
        label.textSize = old
    }

    private fun dist(m: Double): Pair<String, String> = when {
        m < 100 -> "${(m / 5).toInt() * 5}" to "m"
        m < 1000 -> "${(m / 10).toInt() * 10}" to "m"
        m < 10_000 -> String.format(Locale.FRANCE, "%.1f", m / 1000) to "km"
        else -> "${(m / 1000).toInt()}" to "km"
    }

    private fun km(m: Double) = String.format(Locale.FRANCE, "%.1f KM", m / 1000)

    companion object {
        // Camaïeu du fond de carte (du plus sombre au plus clair), toujours sous le tracé orange vif.
        val MAP_FOREST = android.graphics.Color.rgb(0x16, 0x0B, 0x03)
        val MAP_WATER = android.graphics.Color.rgb(0x2A, 0x16, 0x05)
        val MAP_STREAM = android.graphics.Color.rgb(0x4A, 0x27, 0x08)
        val MAP_MINOR = android.graphics.Color.rgb(0x6B, 0x3A, 0x0B)
        val MAP_MEDIUM = android.graphics.Color.rgb(0x85, 0x47, 0x0D)
        val MAP_RIDDEN = android.graphics.Color.rgb(0x3A, 0x1F, 0x06)
    }
}
