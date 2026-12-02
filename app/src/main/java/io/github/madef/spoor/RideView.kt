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
    /** Carte épinglée par un passage de main (ou le bouton Carte). */
    var mapShown = false
        set(v) { field = v; invalidate() }
    /** Carte automatique refusée par un passage de main, jusqu'à la fin de la montée ou du virage. */
    var autoDismissed = false
    /** Échelle de la carte : largeur couverte, réglée par les boutons volume. */
    var mapSpanM = settings.mapSpanM.toDouble()
        set(v) { field = v; invalidate() }

    /** Vrai si une montée ou un virage proche demande la carte en ce moment. */
    fun autoMapWanted(): Boolean {
        if (settings.autoMapTurns && Navigator.active && !Navigator.offRoute) {
            val d = Navigator.distToNext()
            val t = Navigator.nextTurn()
            if (d != null && t != null && t.kind != TurnKind.ARRIVE && d <= settings.autoMapTurnM) return true
        }
        if (settings.autoMapClimbs && Navigator.hasFix) {
            val pct = settings.autoMapClimbPct.toFloat()
            val r = Navigator.route
            if (r != null && !Navigator.offRoute) {
                if (r.climbAhead(Navigator.alongM, 150.0, pct) != null) return true
            } else {
                // Sans itinéraire : relief devant soi, dans le sens de marche.
                val h = Navigator.heading
                if (h != null) {
                    val lat = Navigator.posLat; val lon = Navigator.posLon
                    val e0 = Dem.elevation(lat, lon)
                    val ahead = 120.0
                    val dLat = ahead * Math.cos(Math.toRadians(h)) / 111_320.0
                    val dLon = ahead * Math.sin(Math.toRadians(h)) / (111_320.0 * Math.cos(Math.toRadians(lat)))
                    val e1 = Dem.elevation(lat + dLat, lon + dLon)
                    if (e0 != null && e1 != null && (e1 - e0) / ahead * 100 >= pct) return true
                }
            }
        }
        return false
    }

    /** Carte visible : épinglée, ou demandée automatiquement et pas refusée. */
    fun mapVisible(): Boolean {
        val auto = autoMapWanted()
        if (!auto) autoDismissed = false
        return mapShown || (auto && !autoDismissed)
    }
    var touchLocked = false
        set(v) { field = v; invalidate() }

    /** Hauteur réservée en bas pour la barre de boutons (tactile déverrouillé). */
    var bottomInset = 0f
        set(v) { field = v; invalidate() }

    private val amber = Color.rgb(0xFF, 0x8A, 0x1F)
    private val amberDim = Color.rgb(0x9A, 0x52, 0x0F)
    private val amberFaint = Color.rgb(0x4A, 0x28, 0x08)
    private val amberMuted = Color.rgb(0x8A, 0x4C, 0x12)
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

    private val nav = NavPainter(resources.displayMetrics.density, amber, amberDim, amberFaint, alert, condensed, labelFace)
    private val clock = SimpleDateFormat("HH:mm", Locale.FRANCE)
    private val battery = context.getSystemService(BatteryManager::class.java)

    private class Tile(
        val label: String, val value: String, val unit: String, val sub: String? = null,
        val alert: Boolean = false, val arrowDeg: Double? = null,
    )

    private fun dp(v: Float) = v * resources.displayMetrics.density

    init {
        setBackgroundColor(Color.BLACK)
        OfflineMaps.Tiles.init(context)
    }

    override fun onDraw(canvas: Canvas) {
        if (eco) return // écran entièrement noir

        val pad = dp(14f)
        val kinds = settings.sensors.map { it.kind }.toSet()
        val hasRadar = Hub.radarConnected || Kinds.RADAR in kinds
        val radarW = if (hasRadar) dp(30f) else 0f
        val left = pad
        val right = width - pad - radarW - (if (hasRadar) dp(8f) else 0f)
        var top = pad
        // Bas : légende des gestes, ou place pour la barre de boutons.
        val hintH = dp(26f)
        val bottom = height - pad - hintH - bottomInset
        drawHint(canvas, left, width - pad, height - pad - bottomInset)

        // Barre d'état.
        val statusH = dp(22f)
        drawStatus(canvas, left, right, top, statusH, kinds)
        top += statusH + dp(10f)

        // Navigation : bandeau du prochain virage et progression, toujours visibles.
        if (Navigator.active) {
            val big = nav.big()
            val h = dp(if (big) 124f else 84f)
            nav.drawBanner(canvas, RectF(left, top, right, top + h), big)
            top += h + dp(8f)
            top += nav.drawProgress(canvas, left, right, top) + dp(6f)
        }

        // Zone carte (à la demande).
        var contentBottom = bottom
        if (mapVisible()) {
            val mapTop = top + (bottom - top) * (if (Navigator.active) 0.40f else 0.45f)
            val r = RectF(left, mapTop, right, bottom)
            nav.climbPct = settings.autoMapClimbPct.toFloat()
            nav.drawMap(canvas, r, mapSpanM)
            contentBottom = mapTop - dp(12f)
        }

        val tiles = visibleFields(settings).map { tileFor(it) }
        if (tiles.isEmpty()) return

        // Tous les champs ont la même taille, sur deux colonnes. Taille de référence réduite
        // seulement si tout ne tient pas ; le reste de l'écran reste noir.
        val rows = (tiles.size + 1) / 2
        val gap = dp(12f)
        val wantRow = dp(108f)
        val scale = ((contentBottom - top) / (rows * wantRow + gap * (rows - 1))).coerceIn(0.3f, 1f)
        val rowH = wantRow * scale
        val colW = (right - left - dp(12f)) / 2
        tiles.forEachIndexed { i, t ->
            val x = left + (i % 2) * (colW + dp(12f))
            val y = top + (i / 2) * (rowH + gap)
            drawTile(canvas, t, x, y, colW, rowH, hero = false)
            if (i % 2 == 0 && i / 2 > 0) canvas.drawLine(left, y - gap / 2, right, y - gap / 2, linePaint)
        }

        if (hasRadar) drawRadar(canvas, width - pad - radarW, pad + statusH + dp(10f), radarW, bottom)
    }

    private fun tileFor(f: Field): Tile = when (f) {
        Field.POWER -> if (Hub.power.activeWithin(60_000) || settings.activeProfile.power != PowerMode.ALWAYS_ESTIMATED || !Hub.powerEst.activeWithin(60_000)) {
            Tile("PUISSANCE 3 S", fmt(if (Hub.power.fresh) Hub.power.rolling(3000) else null, 0), "W",
                Hub.power.average()?.let { "moy ${fmt(it, 0)}" })
        } else {
            Tile("PUISSANCE EST.", fmt(if (Hub.powerEst.fresh) Hub.powerEst.rolling(3000) else null, 0), "W",
                Hub.powerEst.average()?.let { "moy ${fmt(it, 0)}" })
        }
        Field.SPEED -> Tile("VITESSE", fmt(Hub.currentSpeed(), 1), "km/h", Hub.averageSpeed()?.let { "moy ${fmt(it, 1)}" })
        Field.CADENCE -> Tile("CADENCE", fmt(if (Hub.cadence.fresh) Hub.cadence.value else null, 0), "tr/min",
            Hub.cadence.average()?.let { "moy ${fmt(it, 0)}" })
        Field.HEART -> Tile("CARDIO", fmt(if (Hub.heartRate.fresh) Hub.heartRate.value else null, 0), "bpm",
            Hub.heartRate.average()?.let { "moy ${fmt(it, 0)}" })
        Field.ELEVATION -> Tile("DÉNIVELÉ +", fmt(Hub.elevationGainM, 0), "m")
        Field.DURATION -> Tile(if (Hub.paused) "DURÉE · PAUSE" else "DURÉE", hms(Hub.movingMs), "", "total ${hms(Hub.elapsedMs())}")
        Field.DISTANCE -> Tile("DISTANCE", fmt(Hub.distanceM / 1000.0, if (Hub.distanceM < 100_000) 2 else 1), "km")
        Field.CLOCK -> Tile("HEURE", clock.format(Date()), "")
        Field.TEMPERATURE -> {
            val sensor = Wind.sensorTemperatureC
            Tile("TEMPÉRATURE", fmt(sensor ?: Wind.temperatureC, 0), "°C", if (sensor != null) "capteur" else "météo")
        }
        Field.WIND -> {
            val side = Wind.sideLabel()
            val head = Wind.headwind()
            val apparent = Hub.currentSpeed()?.let { Wind.apparent(it) }
            val parts = mutableListOf<String>()
            if (side != null && head != null) parts += "$side ${fmt(kotlin.math.abs(head), 0)}"
            if (apparent != null) parts += "ressenti ${fmt(apparent, 0)}"
            Tile("VENT", fmt(Wind.speedKmh, 0), "km/h", parts.joinToString(" · ").ifEmpty { null }, arrowDeg = Wind.relativeDeg())
        }
    }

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
        val arrowW = if (t.arrowDeg != null) h * 0.65f else 0f
        val maxW = w - unitW - subW - arrowW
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

        t.arrowDeg?.let { drawWindArrow(c, x + w - h * 0.32f, y + h * 0.42f, h * 0.28f, it) }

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

    /**
     * Flèche du vent vue du cycliste (haut = devant) : elle pointe là où va le vent,
     * donc vers le bas quand il est de face.
     */
    private fun drawWindArrow(c: Canvas, cx: Float, cy: Float, r: Float, relDeg: Double) {
        c.save()
        c.rotate((relDeg + 180).toFloat(), cx, cy)
        val p = android.graphics.Path().apply {
            moveTo(cx, cy - r)
            lineTo(cx + r * 0.55f, cy + r * 0.2f)
            lineTo(cx + r * 0.18f, cy + r * 0.1f)
            lineTo(cx + r * 0.18f, cy + r)
            lineTo(cx - r * 0.18f, cy + r)
            lineTo(cx - r * 0.18f, cy + r * 0.1f)
            lineTo(cx - r * 0.55f, cy + r * 0.2f)
            close()
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = amber; style = Paint.Style.STROKE; strokeWidth = dp(2f) }
        c.drawPath(p, stroke)
        c.restore()
    }

    private fun drawStatus(c: Canvas, left: Float, right: Float, top: Float, h: Float, kinds: Set<String>) {
        labelPaint.textSize = dp(12f)
        val y = top + h * 0.75f
        val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val rightText = clock.format(Date()) + if (level >= 0) "  $level %" else ""
        labelPaint.textAlign = Paint.Align.RIGHT
        c.drawText(rightText, right, y, labelPaint)
        labelPaint.textAlign = Paint.Align.LEFT
        val limit = right - labelPaint.measureText(rightText) - dp(12f)
        var x = left
        fun item(text: String, ok: Boolean) {
            if (x + dp(10f) + labelPaint.measureText(text) > limit) return
            // Point plein = actif ; cercle vide et texte pâle = inactif.
            dotPaint.color = if (ok) amber else amberFaint
            dotPaint.style = if (ok) Paint.Style.FILL else Paint.Style.STROKE
            dotPaint.strokeWidth = dp(1.2f)
            c.drawCircle(x + dp(3f), y - dp(4f), dp(3f), dotPaint)
            dotPaint.style = Paint.Style.FILL
            val oldColor = labelPaint.color
            if (!ok) labelPaint.color = amberMuted
            x += dp(10f)
            c.drawText(text, x, y, labelPaint)
            labelPaint.color = oldColor
            x += labelPaint.measureText(text) + dp(12f)
        }
        val gps = when {
            !Hub.gpsEnabled -> "GPS OFF"
            Hub.gpsFresh -> "GPS ±${Hub.gpsAccuracyM.toInt()} M"
            else -> "GPS ${Hub.satsUsed}/${Hub.satsVisible}…"
        }
        item(gps, Hub.gpsFresh)
        if (Hub.paused) item("PAUSE", true)
        // Capteurs : « OK » s'il envoie des mesures, « … » s'il est connecté sans rien envoyer
        // (pédalier à l'arrêt), « OFF » s'il n'est pas connecté (éteint, endormi, hors de portée).
        fun sensor(label: String, kind: String, receiving: Boolean) {
            val connected = settings.sensors.any { it.kind == kind && it.address in Hub.sensorConnected }
            val state = when { receiving -> "OK"; connected -> "…"; else -> "OFF" }
            item("$label $state", receiving)
        }
        if (Kinds.POWER in kinds) sensor("PWR", Kinds.POWER, Hub.power.fresh)
        if (Kinds.HEART in kinds) sensor("FC", Kinds.HEART, Hub.heartRate.fresh)
        if (Kinds.CSC in kinds) sensor("CAD", Kinds.CSC, Hub.speed.fresh || Hub.cadence.fresh)
        if (Kinds.RADAR in kinds) item("RADAR " + if (Hub.radarConnected) "OK" else "OFF", Hub.radarConnected)
        Hub.activeBikeName?.let { item(it.uppercase(), true) }
        if (Fields.needsWeather(settings) && Wind.speedKmh == null && Wind.lastError != null) item("MÉTÉO", false)
    }

    /** Légende permanente des gestes, en bas de l'écran. */
    private fun drawHint(c: Canvas, left: Float, right: Float, baseline: Float) {
        labelPaint.textSize = dp(12f)
        labelPaint.letterSpacing = 0.04f
        val text = if (touchLocked) {
            "MODE PLUIE : TACTILE BLOQUÉ  ·  MAIN POSÉE OU 2× VOLUME : MENU"
        } else {
            "MAIN : 1× CARTE  2× ÉCO  POSÉE MENU  ·  2 TAPES OU 2× VOLUME : MENU"
        }
        labelPaint.textAlign = Paint.Align.CENTER
        val maxW = right - left
        val w = labelPaint.measureText(text)
        if (w > maxW) labelPaint.textSize *= maxW / w
        c.drawText(text, (left + right) / 2, baseline, labelPaint)
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.letterSpacing = 0.12f
    }

    private val green = Color.rgb(0x3D, 0xDC, 0x6A)
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bandFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val carPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /**
     * Bandeau radar vertical, façon compteurs classiques : le vélo en bas, 150 m en haut,
     * une petite voiture par véhicule. Vert un instant quand la route redevient libre,
     * orange quand un véhicule approche, rouge quand il arrive vite.
     */
    private fun drawRadar(c: Canvas, x: Float, top: Float, w: Float, bottom: Float) {
        val state = Varia.state()
        val col = when (state) {
            RadarState.CLEAR -> green
            RadarState.APPROACH -> amber
            RadarState.FAST -> alert
            RadarState.NONE -> amberFaint
        }
        val r = RectF(x + dp(1f), top, x + w - dp(1f), bottom)
        val radius = w / 2
        if (state != RadarState.NONE) {
            // Teinte légère qui descend depuis le cycliste (en haut), pas de surface pleine.
            bandFill.shader = android.graphics.LinearGradient(0f, top, 0f, bottom - (bottom - top) * 0.3f,
                Color.argb(70, Color.red(col), Color.green(col), Color.blue(col)), Color.TRANSPARENT,
                android.graphics.Shader.TileMode.CLAMP)
            c.drawRoundRect(r, radius, radius, bandFill)
        }
        bandPaint.color = col
        bandPaint.strokeWidth = dp(if (state == RadarState.NONE) 1.5f else 2.5f)
        bandPaint.pathEffect = if (Varia.connected) null else android.graphics.DashPathEffect(floatArrayOf(dp(6f), dp(6f)), 0f)
        c.drawRoundRect(r, radius, radius, bandPaint)
        bandPaint.pathEffect = null

        val cx = x + w / 2
        if (!Varia.connected) {
            labelPaint.textSize = dp(10f)
            labelPaint.textAlign = Paint.Align.CENTER
            labelPaint.color = amberDim
            c.drawText("—", cx, bottom - dp(10f), labelPaint)
            labelPaint.textAlign = Paint.Align.LEFT
            return
        }
        // Le cycliste est en haut du bandeau ; les véhicules arrivent du bas (150 m) et montent vers lui.
        val cw = w * 0.56f
        val ch = cw * 1.75f
        val zoneTop = top + dp(8f) + ch / 2
        val zoneBottom = bottom - dp(8f) - ch / 2
        for (v in Varia.vehicles()) {
            val frac = v.distanceM.coerceIn(0, 150) / 150f
            val y = zoneTop + frac * (zoneBottom - zoneTop)
            drawCar(c, cx, y, cw, ch, if (v.fast) alert else amber)
        }
    }

    private val carPath = android.graphics.Path()

    /** Petite voiture vue de dessus, l'avant vers le haut (vers le cycliste). */
    private fun drawCar(c: Canvas, cx: Float, cy: Float, w: Float, h: Float, color: Int) {
        val l = cx - w / 2; val t = cy - h / 2; val r = cx + w / 2; val b = cy + h / 2
        carPaint.color = color
        carPaint.strokeWidth = dp(1.8f)
        carPaint.strokeJoin = Paint.Join.ROUND
        // Carrosserie : avant arrondi, arrière plus droit.
        carPath.reset()
        carPath.moveTo(l + w * 0.12f, b)
        carPath.lineTo(l, b - h * 0.12f)
        carPath.lineTo(l, t + h * 0.28f)
        carPath.quadTo(l, t, cx, t)
        carPath.quadTo(r, t, r, t + h * 0.28f)
        carPath.lineTo(r, b - h * 0.12f)
        carPath.lineTo(r - w * 0.12f, b)
        carPath.close()
        c.drawPath(carPath, carPaint)
        // Pare-brise et lunette arrière.
        carPaint.strokeWidth = dp(1.4f)
        carPath.reset()
        carPath.moveTo(l + w * 0.16f, t + h * 0.40f)
        carPath.quadTo(cx, t + h * 0.26f, r - w * 0.16f, t + h * 0.40f)
        carPath.lineTo(r - w * 0.2f, t + h * 0.52f)
        carPath.lineTo(l + w * 0.2f, t + h * 0.52f)
        carPath.close()
        c.drawPath(carPath, carPaint)
        c.drawLine(l + w * 0.2f, b - h * 0.2f, r - w * 0.2f, b - h * 0.2f, carPaint)
        // Rétroviseurs.
        c.drawLine(l, t + h * 0.42f, l - w * 0.14f, t + h * 0.38f, carPaint)
        c.drawLine(r, t + h * 0.42f, r + w * 0.14f, t + h * 0.38f, carPaint)
    }

    private fun fmt(v: Double?, decimals: Int): String =
        if (v == null) "—" else String.format(Locale.FRANCE, "%.${decimals}f", v)

    private fun hms(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.FRANCE, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
    }
}
