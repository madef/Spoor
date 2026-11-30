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

    /** Seuil de pente (%) à partir duquel une montée est annoncée sur la carte. */
    var climbPct = 3f

    /**
     * Carte : fond hors ligne en couleur, sens de marche en haut, [spanM] mètres de haut.
     * Avec un itinéraire : le tracé coloré selon la pente. Sans itinéraire (ou hors tracé) :
     * les routes proches colorées selon leur pente.
     */
    fun drawMap(c: Canvas, r: RectF, spanM: Double) {
        frame.color = amberFaint
        frame.strokeWidth = dp(1f)
        c.drawRoundRect(r, dp(10f), dp(10f), frame)
        val route = Navigator.route
        val (lat0, lon0) = when {
            Navigator.hasFix -> Navigator.posLat to Navigator.posLon
            route != null && route.size > 0 -> route.lat[0] to route.lon[0]
            else -> {
                label.textSize = dp(12f); label.color = amberDim; label.textAlign = Paint.Align.CENTER
                c.drawText("EN ATTENTE DU GPS", r.centerX(), r.centerY(), label)
                label.textAlign = Paint.Align.LEFT
                return
            }
        }
        c.save()
        c.clipRect(r.left + dp(1f), r.top + dp(1f), r.right - dp(1f), r.bottom - dp(1f))
        val metersPerPx = spanM / r.height()
        val cx = r.centerX()
        val cy = r.top + r.height() * 0.72f
        val headingDeg = Navigator.heading ?: 0.0
        val h = Math.toRadians(headingDeg)
        val ch = cos(h); val sh = sin(h)
        fun sx(lat: Double, lon: Double): Pair<Float, Float> {
            val (x, y) = Geo.toXY(lat0, lon0, lat, lon)
            val right = x * ch - y * sh
            val fwd = x * sh + y * ch
            return (cx + right / metersPerPx).toFloat() to (cy - fwd / metersPerPx).toFloat()
        }
        val hasMap = OfflineMaps.Tiles.available
        OfflineMaps.Tiles.draw(c, lat0, lon0, headingDeg, metersPerPx, cx, cy,
            Math.hypot(r.width().toDouble(), r.height().toDouble()).toFloat())

        // Sans tracé suivi : pentes des routes autour de soi.
        if (route == null || Navigator.offRoute) {
            OfflineMaps.Tiles.requestRoadSlopes(lat0, lon0)
            stroke.strokeWidth = dp(4f)
            for (seg in OfflineMaps.Tiles.roadSlopes) {
                val (x1, y1) = sx(seg.lat1, seg.lon1); val (x2, y2) = sx(seg.lat2, seg.lon2)
                stroke.color = seg.color
                c.drawLine(x1, y1, x2, y2, stroke)
            }
        }

        if (route != null) drawRoute(c, route, ::sx, hasMap)

        // Position : flèche pleine.
        fill.color = if (Navigator.offRoute) alert else android.graphics.Color.WHITE
        val s = dp(10f)
        val p = Path().apply {
            moveTo(cx, cy - s * 1.3f); lineTo(cx + s, cy + s); lineTo(cx, cy + s * 0.45f); lineTo(cx - s, cy + s); close()
        }
        if (Navigator.hasFix) {
            stroke.color = android.graphics.Color.BLACK; stroke.strokeWidth = dp(3f)
            c.drawPath(p, stroke)
            c.drawPath(p, fill)
        }

        // Montée annoncée (itinéraire suivi).
        if (route != null && !Navigator.offRoute) {
            route.climbAhead(Navigator.alongM, spanM * 0.7, climbPct)?.let { (start, len, avg) ->
                val d = start - Navigator.alongM
                val text = (if (d > 20) "MONTÉE DANS ${dist(d).let { "${it.first} ${it.second.uppercase()}" }} · " else "MONTÉE · ") +
                    String.format(Locale.FRANCE, "%.1f KM · %.0f %%", len / 1000, avg)
                label.textSize = dp(11f)
                val w = label.measureText(text) + dp(16f)
                val box = RectF(r.left + dp(8f), r.top + dp(8f), r.left + dp(8f) + w, r.top + dp(30f))
                fill.color = android.graphics.Color.BLACK
                c.drawRoundRect(box, dp(6f), dp(6f), fill)
                frame.color = Dem.slopeColor(avg) ?: amber
                frame.strokeWidth = dp(1.5f)
                c.drawRoundRect(box, dp(6f), dp(6f), frame)
                label.color = frame.color
                c.drawText(text, box.left + dp(8f), box.bottom - dp(7f), label)
            }
        }

        // Échelle.
        val barM = when { spanM <= 400 -> 50; spanM <= 900 -> 100; spanM <= 2000 -> 200; else -> 500 }
        val barPx = (barM / metersPerPx).toFloat()
        stroke.color = amberDim; stroke.strokeWidth = dp(1.5f)
        val by = r.bottom - dp(10f)
        c.drawLine(r.left + dp(10f), by, r.left + dp(10f) + barPx, by, stroke)
        label.textSize = dp(9f); label.color = amberDim
        c.drawText("$barM M", r.left + dp(14f) + barPx, by + dp(3f), label)
        label.textAlign = Paint.Align.RIGHT
        c.drawText((if (Navigator.heading != null) "SENS DE MARCHE EN HAUT" else "NORD EN HAUT") +
            (if (hasMap) " · © OSM" else " · AUCUNE CARTE HORS LIGNE"), r.right - dp(10f), by + dp(3f), label)
        label.textAlign = Paint.Align.LEFT
        c.restore()
    }

    /** Tracé : partie roulée sombre, partie à venir colorée selon la pente, prochain virage cerclé. */
    private fun drawRoute(c: Canvas, route: Route, sx: (Double, Double) -> Pair<Float, Float>, hasMap: Boolean) {
        val along = Navigator.alongM
        val from = indexAt(route, along - 600)
        val to = indexAt(route, along + 3000)
        val ridden = Path()
        var started = false
        // Morceaux à venir regroupés par couleur de pente.
        val pieces = ArrayList<Pair<Int, Path>>()
        var lastColor = 0
        var lastPt: Pair<Float, Float>? = null
        for (i in from..to) {
            val pt = sx(route.lat[i], route.lon[i])
            if (route.cum[i] <= along) {
                if (!started) { ridden.moveTo(pt.first, pt.second); started = true } else ridden.lineTo(pt.first, pt.second)
                lastPt = pt
                continue
            }
            val color = Dem.slopeColor(route.gradeAt(route.cum[i]).toDouble()) ?: Dem.FLAT
            if (pieces.isEmpty() || color != lastColor) {
                val start = lastPt ?: (if (Navigator.hasFix) sx(Navigator.snapLat, Navigator.snapLon) else pt)
                if (pieces.isEmpty() && started) ridden.lineTo(start.first, start.second)
                pieces += color to Path().apply { moveTo(start.first, start.second) }
                lastColor = color
            }
            pieces.last().second.lineTo(pt.first, pt.second)
            lastPt = pt
        }
        // Liseré noir pour détacher le tracé du fond de carte.
        stroke.color = android.graphics.Color.BLACK
        stroke.strokeWidth = dp(9f)
        c.drawPath(ridden, stroke)
        pieces.forEach { c.drawPath(it.second, stroke) }
        stroke.strokeWidth = dp(5f)
        stroke.color = if (hasMap) MAP_RIDDEN else amberFaint
        c.drawPath(ridden, stroke)
        pieces.forEach { (color, path) -> stroke.color = color; c.drawPath(path, stroke) }

        Navigator.nextTurn()?.let { t ->
            val (tx, ty) = sx(t.lat, t.lon)
            stroke.strokeWidth = dp(2.5f); stroke.color = android.graphics.Color.WHITE
            c.drawCircle(tx, ty, dp(11f), stroke)
        }
        if (Navigator.offRoute && Navigator.hasFix) {
            val (px, py) = sx(Navigator.posLat, Navigator.posLon)
            val (tx, ty) = sx(Navigator.snapLat, Navigator.snapLon)
            val dash = Paint(stroke).apply { color = alert; strokeWidth = dp(2f); pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(5f)), 0f) }
            c.drawLine(px, py, tx, ty, dash)
        }
    }

    /**
     * Aperçu d'un tracé entier, nord en haut, ajusté au cadre : fond de carte et tracé coloré
     * selon la pente (liste des itinéraires du menu rapide).
     */
    fun drawRoutePreview(c: Canvas, r: RectF, route: Route) {
        if (route.size < 2) return
        c.save()
        c.clipRect(r)
        val lat0 = (route.lat.min() + route.lat.max()) / 2
        val lon0 = (route.lon.min() + route.lon.max()) / 2
        var maxX = 1.0; var maxY = 1.0
        for (i in 0 until route.size) {
            val (x, y) = Geo.toXY(lat0, lon0, route.lat[i], route.lon[i])
            maxX = maxOf(maxX, abs(x)); maxY = maxOf(maxY, abs(y))
        }
        val metersPerPx = maxOf(maxX * 2 / (r.width() * 0.88), maxY * 2 / (r.height() * 0.88))
        val cx = r.centerX(); val cy = r.centerY()
        OfflineMaps.Tiles.draw(c, lat0, lon0, 0.0, metersPerPx, cx, cy, Math.hypot(r.width().toDouble(), r.height().toDouble()).toFloat())
        fun sx(lat: Double, lon: Double): Pair<Float, Float> {
            val (x, y) = Geo.toXY(lat0, lon0, lat, lon)
            return (cx + x / metersPerPx).toFloat() to (cy - y / metersPerPx).toFloat()
        }
        val step = maxOf(1, route.size / 600)
        stroke.strokeWidth = dp(6f); stroke.color = android.graphics.Color.BLACK
        val all = Path()
        for (i in 0 until route.size step step) { val (x, y) = sx(route.lat[i], route.lon[i]); if (i == 0) all.moveTo(x, y) else all.lineTo(x, y) }
        c.drawPath(all, stroke)
        stroke.strokeWidth = dp(3.5f)
        var prev = sx(route.lat[0], route.lon[0])
        for (i in step until route.size step step) {
            val pt = sx(route.lat[i], route.lon[i])
            stroke.color = Dem.slopeColor(route.gradeAt(route.cum[i]).toDouble()) ?: Dem.FLAT
            c.drawLine(prev.first, prev.second, pt.first, pt.second, stroke)
            prev = pt
        }
        val (sx0, sy0) = sx(route.lat[0], route.lon[0])
        fill.color = amber
        c.drawCircle(sx0, sy0, dp(6f), fill)
        if (Navigator.hasFix) {
            val (px, py) = sx(Navigator.posLat, Navigator.posLon)
            fill.color = android.graphics.Color.WHITE
            c.drawCircle(px, py, dp(5f), fill)
        }
        c.restore()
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

    fun dist(m: Double): Pair<String, String> = when {
        m < 100 -> "${(m / 5).toInt() * 5}" to "m"
        m < 1000 -> "${(m / 10).toInt() * 10}" to "m"
        m < 10_000 -> String.format(Locale.FRANCE, "%.1f", m / 1000) to "km"
        else -> "${(m / 1000).toInt()}" to "km"
    }

    private fun km(m: Double) = String.format(Locale.FRANCE, "%.1f KM", m / 1000)

    companion object {
        /** Partie déjà roulée du tracé, quand un fond de carte est affiché. */
        val MAP_RIDDEN = android.graphics.Color.rgb(0x3A, 0x1F, 0x06)
    }
}
