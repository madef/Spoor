package io.github.madef.spoor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Couleur de la trace ; SURFACE n'est proposé que par les itinéraires qui ont ses valeurs. */
enum class TrackMode(val label: String) {
    SLOPE("Pente"), SPEED("Vitesse"), POWER("Puissance"), POWER_EST("Puissance estimée"), HEART("Cardio"),
    SURFACE("Revêtement");

    companion object {
        /** Mode surface utilisable dès qu'AU MOINS une valeur alignée est réellement chargée. */
        @JvmOverloads
        fun surfaceIfAvailable(
            pointCount: Int,
            surfaces: List<SurfaceKind>,
            known: List<Boolean> = List(surfaces.size) { true },
        ): TrackMode? = if (Surfaces.hasKnown(pointCount, surfaces, known)) SURFACE else null
    }
}

/**
 * Trace complète d'une sortie enregistrée (GPX Spoor) : positions, altitude, temps et
 * capteurs point par point, avec la pente et la vitesse lissées pour la carte et le profil.
 */
class RideTrack(
    val lat: DoubleArray, val lon: DoubleArray, val ele: DoubleArray, val time: LongArray,
    val power: IntArray, val hr: IntArray,
    /** Cadence (tr/min) ; −1 = pas de mesure à ce point. */
    val cad: IntArray = IntArray(lat.size) { -1 },
) {
    val size get() = lat.size
    val cum = DoubleArray(size)
    val lat0: Double
    val lon0: Double
    /** Position en mètres (est, nord) par rapport au centre de la trace. */
    val x = DoubleArray(size)
    val y = DoubleArray(size)
    val halfW: Double
    val halfH: Double

    init {
        for (i in 1 until size) cum[i] = cum[i - 1] + Geo.distance(lat[i - 1], lon[i - 1], lat[i], lon[i])
        lat0 = if (size > 0) (lat.min() + lat.max()) / 2 else 0.0
        lon0 = if (size > 0) (lon.min() + lon.max()) / 2 else 0.0
        var w = 1.0; var h = 1.0
        for (i in 0 until size) {
            val (a, b) = Geo.toXY(lat0, lon0, lat[i], lon[i])
            x[i] = a; y[i] = b
            w = max(w, abs(a)); h = max(h, abs(b))
        }
        halfW = w; halfH = h
    }

    val lengthM get() = if (size > 0) cum[size - 1] else 0.0

    /** Altitude pour le profil : celle du GPX, sinon le relief téléchargé, sinon rien (NaN). */
    val profile: DoubleArray by lazy {
        DoubleArray(size) { i -> if (!ele[i].isNaN()) ele[i] else Dem.elevation(lat[i], lon[i]) ?: Double.NaN }
    }

    /** Pente (%) sur ±50 m : le relief (plus régulier que l'altitude GPS) s'il est là, sinon le GPX. */
    val grade: DoubleArray by lazy {
        val dem = DoubleArray(size) { i -> Dem.elevation(lat[i], lon[i]) ?: Double.NaN }
        val useDem = dem.count { !it.isNaN() } > size / 2
        val e = if (useDem) dem else profile
        val g = DoubleArray(size)
        var a = 0; var b = 0
        for (i in 0 until size) {
            while (cum[i] - cum[a] > 50) a++
            while (b < size - 1 && cum[b] - cum[i] < 50) b++
            val d = cum[b] - cum[a]
            g[i] = if (d > 30 && !e[a].isNaN() && !e[b].isNaN()) (e[b] - e[a]) / d * 100 else 0.0
        }
        g
    }

    /** Vitesse (km/h) sur ±5 s. */
    val speed: DoubleArray by lazy {
        val v = DoubleArray(size)
        var a = 0; var b = 0
        for (i in 0 until size) {
            if (time[i] == 0L) continue
            while (a < i && time[i] - time[a] > 5000) a++
            while (b < size - 1 && time[b + 1] != 0L && time[b + 1] - time[i] <= 5000) b++
            val dt = (time[b] - time[a]) / 1000.0
            v[i] = if (dt > 0) (cum[b] - cum[a]) / dt * 3.6 else 0.0
        }
        v
    }

    /** Masse totale (cycliste + vélo) et type de vélo, pour la puissance estimée. */
    var massKg = 85.0
    var bikeType = BikeType.GRAVEL
    /** Faux pour une sortie qui n'est pas à vélo : le bilan des forces d'un vélo n'y a pas de sens. */
    var estimatePower = true

    /** Revêtements d'un itinéraire : surfaces[i] colore l'intervalle i−1→i pour i > 0. */
    var surfaces: List<SurfaceKind> = emptyList()
    var surfaceProvider: String? = null
    /** Masque de présence : false = pas encore chargé, à ne pas confondre avec UNKNOWN OSM connu. */
    var surfaceKnown: BooleanArray = BooleanArray(0)
    var surfaceComplete: Boolean = false

    /** Attache les revêtements sans reconstruire la trace ni changer ses autres données. */
    @JvmOverloads
    fun withSurfaces(
        values: List<SurfaceKind>,
        provider: String?,
        known: BooleanArray? = null,
        complete: Boolean? = null,
    ): RideTrack = apply {
        if (known != null && known.size != size) {
            throw IllegalArgumentException("Il faut un masque de revêtement par point")
        }
        surfaces = if (values.size == size) values else emptyList()
        val mask = known ?: BooleanArray(surfaces.size) { true }
        surfaceKnown = if (surfaces.isEmpty()) BooleanArray(0) else mask
        surfaceComplete = if (surfaces.isEmpty()) false else {
            val expected = surfaceKnown.isNotEmpty() && surfaceKnown.all { it }
            val state = complete ?: expected
            require(state == expected) { "État de revêtement incomplet incohérent" }
            state
        }
        surfaceProvider = if (surfaceKnown.any { it }) SurfaceProviders.normalize(provider, true) else null
    }

    fun hasKnownSurfaces(): Boolean = Surfaces.hasKnown(size, surfaces, surfaceKnown.toList())

    fun hasCompleteSurfaces(): Boolean =
        Surfaces.isComplete(size, surfaces, surfaceKnown.toList(), surfaceComplete)

    /**
     * Puissance estimée (W), quand la sortie n'a pas de capteur : même bilan des forces que
     * pendant la sortie (pente, roulement, air à 15 °C sans vent, accélération).
     */
    val powerEst: DoubleArray by lazy {
        val p = DoubleArray(size)
        for (i in 0 until size) {
            val v = speed[i] / 3.6
            if (v < 1.0) continue
            var a = 0.0
            if (i > 0 && i < size - 1 && time[i + 1] > time[i - 1] && time[i - 1] != 0L) {
                a = ((speed[i + 1] - speed[i - 1]) / 3.6 / ((time[i + 1] - time[i - 1]) / 1000.0)).coerceIn(-3.0, 3.0)
            }
            val g = (grade[i] / 100).coerceIn(-0.25, 0.25)
            val alt = profile[i].takeIf { !it.isNaN() } ?: 0.0
            val rho = 1.225 * Math.exp(-alt / 8434.0)
            val norm = Math.sqrt(1 + g * g)
            val f = massKg * 9.81 * (bikeType.crr / norm + g / norm) + 0.5 * rho * bikeType.cda * v * v + massKg * 1.05 * a
            p[i] = max(0.0, f * v / 0.97)
        }
        // Lissage sur ±3 points, comme la puissance 3 s.
        DoubleArray(size) { i -> (max(0, i - 3)..min(size - 1, i + 3)).map { p[it] }.average() }
    }

    /** Puissance estimée moyenne en mouvement. */
    fun averagePowerEst(): Int? = powerEst.filter { it > 0 }.takeIf { it.isNotEmpty() }?.average()?.toInt()

    fun has(mode: TrackMode): Boolean = when (mode) {
        TrackMode.SLOPE -> true
        TrackMode.SPEED -> time.count { it != 0L } > size / 2
        // Au moins 30 s de mesures : un capteur allumé en cours de route compte aussi.
        TrackMode.POWER -> power.count { it >= 0 } >= min(30, max(1, size / 10))
        TrackMode.POWER_EST -> estimatePower && !has(TrackMode.POWER) && has(TrackMode.SPEED)
        TrackMode.HEART -> hr.count { it > 0 } > size / 10
        TrackMode.SURFACE -> TrackMode.surfaceIfAvailable(size, surfaces, surfaceKnown.toList()) != null
    }

    class Coloring(val colors: IntArray, val legend: List<Pair<Int, String>>)

    fun coloring(mode: TrackMode): Coloring {
        if (mode == TrackMode.SLOPE) {
            val c = IntArray(size) { Dem.slopeColor(grade[it]).takeIf { _ -> grade[it] > 0 } ?: Dem.FLAT }
            return Coloring(c, listOf(Dem.FLAT to "< 4 %", Dem.SLOPE_4 to "4–8 %", Dem.SLOPE_8 to "8–12 %", Dem.SLOPE_12 to "> 12 %"))
        }
        if (mode == TrackMode.SURFACE) return surfaceColoring()
        val raw = DoubleArray(size) {
            when (mode) {
                TrackMode.SPEED -> speed[it]
                TrackMode.POWER -> power[it].toDouble()
                TrackMode.POWER_EST -> powerEst[it]
                TrackMode.HEART -> hr[it].toDouble()
                TrackMode.SLOPE, TrackMode.SURFACE -> 0.0 // déjà traités au-dessus
            }
        }
        // Quatre classes selon les quartiles de la sortie, du jaune au rouge.
        val valid = raw.filter { it > 0 }.sorted()
        val unit = when (mode) {
            TrackMode.SPEED -> "km/h"
            TrackMode.POWER, TrackMode.POWER_EST -> "W"
            TrackMode.HEART -> "bpm"
            TrackMode.SLOPE, TrackMode.SURFACE -> ""
        }
        if (valid.isEmpty()) return Coloring(IntArray(size) { DIM }, emptyList())
        val q = listOf(0.25, 0.5, 0.75).map { valid[(it * (valid.size - 1)).toInt()] }
        val c = IntArray(size) { i ->
            val v = raw[i]
            when {
                v <= 0 -> DIM
                v < q[0] -> SCALE[0]
                v < q[1] -> SCALE[1]
                v < q[2] -> SCALE[2]
                else -> SCALE[3]
            }
        }
        val f = { v: Double -> "%.0f".format(v) }
        return Coloring(c, listOf(
            SCALE[0] to "< ${f(q[0])} $unit", SCALE[1] to "${f(q[0])}–${f(q[1])}",
            SCALE[2] to "${f(q[1])}–${f(q[2])}", SCALE[3] to "> ${f(q[2])}",
        ))
    }

    /** Couleurs et légende du revêtement, alignées sur les intervalles du tracé. */
    fun surfaceColoring(): Coloring {
        val known = surfaceKnown.toList()
        val colors = Surfaces.alignedColors(size, surfaces, known)
        if (colors.isEmpty()) return Coloring(IntArray(size) { DIM }, emptyList())
        val labels = Surfaces.legendLabels(cum, surfaces, known)
            .map { (kind, label) -> kind.color to label }.toMutableList()
        Surfaces.pendingLegendLabel(cum, known)?.let { labels += it }
        return Coloring(colors, labels)
    }

    /** Résumé historique du point [i], sans revêtement : les autres écrans restent inchangés. */
    fun describe(i: Int): String = describe(i, TrackMode.SLOPE)

    /** Résumé du point [i], avec le revêtement seulement lorsque le mode SURFACE est actif. */
    fun describe(i: Int, mode: TrackMode): String {
        val parts = mutableListOf("km ${"%.1f".format(Locale.FRANCE, cum[i] / 1000)}")
        if (!profile[i].isNaN()) parts += "${profile[i].toInt()} m"
        parts += "pente ${grade[i].toInt()} %"
        if (time[i] != 0L) parts += "${"%.1f".format(Locale.FRANCE, speed[i])} km/h"
        if (power[i] >= 0) parts += "${power[i]} W"
        else if (has(TrackMode.POWER_EST) && powerEst[i] > 0) parts += "≈ ${powerEst[i].toInt()} W est."
        if (hr[i] > 0) parts += "${hr[i]} bpm"
        if (mode == TrackMode.SURFACE && has(TrackMode.SURFACE)) {
            parts += if (surfaceKnown.getOrElse(i) { false }) {
                "revêtement ${surfaces[i].label.lowercase(Locale.FRANCE)}"
            } else {
                "revêtement : chargement…"
            }
        }
        return parts.joinToString(" · ")
    }

    companion object {
        val DIM = Color.rgb(0x5A, 0x50, 0x48)
        val SCALE = intArrayOf(Color.rgb(0xFF, 0xD0, 0x4A), Color.rgb(0xFF, 0x8A, 0x1F), Color.rgb(0xE8, 0x23, 0x1A), Color.rgb(0xFF, 0x1A, 0x6A))

        /** Trace sans temps ni capteurs, pour un itinéraire (carte et profil). */
        fun fromPoints(lat: DoubleArray, lon: DoubleArray, ele: DoubleArray?): RideTrack {
            val n = lat.size
            return RideTrack(lat, lon, ele ?: DoubleArray(n) { Double.NaN }, LongArray(n), IntArray(n) { -1 }, IntArray(n))
        }

        fun load(f: File): RideTrack? = runCatching {
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val la = ArrayList<Double>(); val lo = ArrayList<Double>(); val el = ArrayList<Double>()
            val ti = ArrayList<Long>(); val pw = ArrayList<Int>(); val hr = ArrayList<Int>(); val cd = ArrayList<Int>()
            var e = Double.NaN; var t = 0L; var p = -1; var h = 0; var ca = -1
            var inPt = false; var tag = ""
            val parser = Xml.newPullParser()
            f.inputStream().buffered().use { input ->
                parser.setInput(input, "UTF-8")
                while (true) {
                    when (parser.next()) {
                        XmlPullParser.END_DOCUMENT -> break
                        XmlPullParser.START_TAG -> {
                            tag = parser.name.substringAfter(':')
                            if (tag == "trkpt") {
                                inPt = true
                                la += parser.getAttributeValue(null, "lat")?.toDoubleOrNull() ?: 0.0
                                lo += parser.getAttributeValue(null, "lon")?.toDoubleOrNull() ?: 0.0
                                e = Double.NaN; t = 0L; p = -1; h = 0; ca = -1
                            }
                        }
                        XmlPullParser.TEXT -> if (inPt) {
                            val v = parser.text.trim()
                            if (v.isNotEmpty()) when (tag) {
                                "ele" -> e = v.toDoubleOrNull() ?: Double.NaN
                                "time" -> t = runCatching { iso.parse(v)?.time }.getOrNull() ?: 0L
                                "power" -> p = v.toIntOrNull() ?: -1
                                "hr" -> h = v.toIntOrNull() ?: 0
                                "cad", "cadence" -> ca = v.toIntOrNull() ?: -1
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (parser.name.substringAfter(':') == "trkpt") {
                                inPt = false
                                el += e; ti += t; pw += p; hr += h; cd += ca
                            }
                            tag = ""
                        }
                    }
                }
            }
            RideTrack(la.toDoubleArray(), lo.toDoubleArray(), el.toDoubleArray(), ti.toLongArray(), pw.toIntArray(), hr.toIntArray(), cd.toIntArray())
        }.getOrNull()?.takeIf { it.size >= 2 }

        /**
         * Vignette de la trace (pente en couleur, fond noir), gardée en cache : la lire demande
         * de parcourir tout le GPX. Hors du fil principal.
         */
        fun thumbnail(context: Context, name: String, wPx: Int, hPx: Int): Bitmap? =
            cachedThumbnail(context, name, wPx, hPx) { Rides.file(context, name)?.let { load(it) } }

        /** Vignette gardée en cache sous [key] ; [loader] ne sert que si elle n'est pas encore dessinée. */
        fun cachedThumbnail(context: Context, key: String, wPx: Int, hPx: Int, loader: () -> RideTrack?): Bitmap? {
            Dem.init(context)
            OfflineMaps.Tiles.init(context)
            val hasMap = OfflineMaps.Tiles.awaitReady()
            val dir = File(context.cacheDir, "vignettes").apply { mkdirs() }
            // Le nom dépend des cartes installées : une nouvelle carte redessine les vignettes.
            val f = File(dir, "$key-${OfflineMaps.Tiles.signature ?: "sans-carte"}.png")
            if (f.isFile) android.graphics.BitmapFactory.decodeFile(f.path)?.let { return it }
            dir.listFiles()?.filter { it.name.startsWith("$key-") || it.name == "$key.png" }?.forEach { it.delete() }
            val t = loader() ?: return null
            val bmp = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawColor(Color.BLACK)
            val pad = min(wPx, hPx) * 0.12f
            val k = min((wPx - 2 * pad) / (2 * t.halfW), (hPx - 2 * pad) / (2 * t.halfH))
            // Fond de carte (dessiné une fois, puis gardé), un peu assombri pour que la trace ressorte.
            if (hasMap) {
                OfflineMaps.Tiles.draw(c, t.lat0, t.lon0, 0.0, 1.0 / k, wPx / 2f, hPx / 2f,
                    Math.hypot(wPx.toDouble(), hPx.toDouble()).toFloat(), blocking = true)
                c.drawColor(Color.argb(0x50, 0, 0, 0))
            }
            val colors = t.coloring(TrackMode.SLOPE).colors
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
            val step = max(1, t.size / 300)
            val path = Path()
            path.moveTo((wPx / 2 + t.x[0] * k).toFloat(), (hPx / 2 - t.y[0] * k).toFloat())
            var j = step
            while (j < t.size) { path.lineTo((wPx / 2 + t.x[j] * k).toFloat(), (hPx / 2 - t.y[j] * k).toFloat()); j += step }
            paint.color = Color.BLACK; paint.strokeWidth = max(4f, wPx / 28f)
            c.drawPath(path, paint)
            paint.strokeWidth = max(2.5f, wPx / 50f)
            var i = 0
            while (i + step < t.size) {
                paint.color = colors[i + step]
                c.drawLine((wPx / 2 + t.x[i] * k).toFloat(), (hPx / 2 - t.y[i] * k).toFloat(),
                    (wPx / 2 + t.x[i + step] * k).toFloat(), (hPx / 2 - t.y[i + step] * k).toFloat(), paint)
                i += step
            }
            runCatching { f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            return bmp
        }

        fun dropThumbnail(context: Context, name: String) {
            File(context.cacheDir, "vignettes").listFiles()?.filter { it.name.startsWith("$name-") || it.name == "$name.png" }?.forEach { it.delete() }
        }
    }
}

/** Carte d'une sortie : fond hors ligne (nord en haut) et trace colorée. Déplaçable et zoomable si [interactive]. */
class TrackMapView(context: Context, private val interactive: Boolean) : android.view.View(context) {

    var track: RideTrack? = null
        set(v) { field = v; fitted = false; invalidate() }
    var coloring: RideTrack.Coloring? = null
        set(v) { field = v; invalidate() }
    var selected = -1
        set(v) { field = v; invalidate() }
    var onSelect: (Int) -> Unit = {}
    /** Points à surligner sous la trace (pluie de la météo du parcours), et leur couleur. */
    var highlight: BooleanArray? = null
        set(v) { field = v; invalidate() }
    var highlightColor = Color.argb(0x60, 0xB3, 0x8C, 0xFF)
    /** Étiquettes posées sur la trace : (indice du point, texte). */
    var labels: List<Pair<Int, String>> = emptyList()
        set(v) { field = v; invalidate() }
    /** Autres tracés, d'une couleur chacun, dessinés dans le cadre de [track] (atelier GPX). */
    class Overlay(val track: RideTrack, val color: Int, val widthDp: Float = 4f)
    var overlays: List<Overlay> = emptyList()
        set(v) { field = v; overlayXY = null; invalidate() }
    /** Faux : [track] ne sert que de cadre (étendue de tous les tracés) et n'est pas dessiné. */
    var showMain = true
    private var overlayXY: List<Pair<DoubleArray, DoubleArray>>? = null

    /** Direction d'où vient le vent (degrés) et texte affiché à côté de la flèche ; NaN = rien. */
    var windFromDeg = Double.NaN
    var windText = ""

    private var cx = 0.0 // centre de la vue, en mètres par rapport au centre de la trace
    private var cy = 0.0
    private var mpp = 10.0 // mètres par pixel
    private var fitted = false
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 12 * d }
    private val refresh: () -> Unit = { postInvalidate() }

    init {
        setBackgroundColor(Color.BLACK)
        OfflineMaps.Tiles.init(context)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); Hub.addDataListener(refresh) }
    override fun onDetachedFromWindow() { Hub.removeDataListener(refresh); super.onDetachedFromWindow() }

    /** Centre la carte sur le point [i] à l'échelle [metersPerPixel] et le surligne. */
    fun focus(i: Int, metersPerPixel: Double) {
        val t = track ?: return
        if (i !in 0 until t.size) return
        cx = t.x[i]; cy = t.y[i]; mpp = metersPerPixel; fitted = true
        selected = i
    }

    private fun fit() {
        val t = track ?: return
        if (width == 0 || height == 0) return
        cx = 0.0; cy = 0.0
        mpp = max(t.halfW * 2 / (width * 0.86), t.halfH * 2 / (height * 0.86)).coerceAtLeast(1.0)
        fitted = true
    }

    private fun sx(i: Int, t: RideTrack) = (width / 2 + (t.x[i] - cx) / mpp).toFloat()
    private fun sy(i: Int, t: RideTrack) = (height / 2 - (t.y[i] - cy) / mpp).toFloat()

    override fun onDraw(c: Canvas) {
        val t = track ?: return
        if (!fitted) fit()
        val cLat = t.lat0 + cy / 111_320.0
        val cLon = t.lon0 + cx / (111_320.0 * Math.cos(Math.toRadians(t.lat0)))
        OfflineMaps.Tiles.draw(c, cLat, cLon, 0.0, mpp, width / 2f, height / 2f, Math.hypot(width.toDouble(), height.toDouble()).toFloat())
        val cols = coloring?.colors
        // Liseré noir puis trace colorée, en sautant les points trop proches à l'écran.
        val step = max(1, (t.size / 4000))
        highlight?.let { h ->
            line.color = highlightColor; line.strokeWidth = 18 * d
            var j = step; var p = 0
            while (j < t.size) {
                if (h.getOrElse(j) { false }) c.drawLine(sx(p, t), sy(p, t), sx(j, t), sy(j, t), line)
                p = j; j += step
            }
        }
        if (!showMain) { drawOverlays(c, t); drawLabels(c, t); drawScale(c); return }
        val path = Path()
        path.moveTo(sx(0, t), sy(0, t))
        var i = step
        while (i < t.size) { path.lineTo(sx(i, t), sy(i, t)); i += step }
        line.color = Color.BLACK; line.strokeWidth = 7 * d
        c.drawPath(path, line)
        line.strokeWidth = 4 * d
        i = step
        var prev = 0
        while (i < t.size) {
            line.color = cols?.getOrNull(i) ?: Dem.FLAT
            c.drawLine(sx(prev, t), sy(prev, t), sx(i, t), sy(i, t), line)
            prev = i; i += step
        }
        // Départ et arrivée.
        dot.color = Color.WHITE
        c.drawCircle(sx(0, t), sy(0, t), 6 * d, dot)
        dot.color = Color.BLACK
        c.drawCircle(sx(0, t), sy(0, t), 3 * d, dot)
        val end = t.size - 1
        dot.color = Color.WHITE
        c.drawRect(sx(end, t) - 5 * d, sy(end, t) - 5 * d, sx(end, t) + 5 * d, sy(end, t) + 5 * d, dot)
        drawOverlays(c, t)
        if (selected in 0 until t.size) {
            line.color = Color.WHITE; line.strokeWidth = 3 * d
            c.drawCircle(sx(selected, t), sy(selected, t), 9 * d, line)
        }
        drawLabels(c, t)
        drawWind(c)
        if (!OfflineMaps.Tiles.available) {
            label.color = Color.argb(0xA0, 0xFF, 0xFF, 0xFF)
            c.drawText("Pas de carte hors ligne pour cette région", 10 * d, 18 * d, label)
        }
        drawScale(c)
    }

    private fun drawOverlays(c: Canvas, t: RideTrack) {
        if (overlays.isEmpty()) return
        val xy = overlayXY ?: overlays.map { o ->
            val ox = DoubleArray(o.track.size); val oy = DoubleArray(o.track.size)
            for (k in 0 until o.track.size) { val (a, b) = Geo.toXY(t.lat0, t.lon0, o.track.lat[k], o.track.lon[k]); ox[k] = a; oy[k] = b }
            ox to oy
        }.also { overlayXY = it }
        fun px(x: Double) = (width / 2 + (x - cx) / mpp).toFloat()
        fun py(y: Double) = (height / 2 - (y - cy) / mpp).toFloat()
        for ((n, o) in overlays.withIndex()) {
            val (ox, oy) = xy[n]
            if (ox.isEmpty()) continue
            val st = max(1, ox.size / 4000)
            val path = Path()
            path.moveTo(px(ox[0]), py(oy[0]))
            var k = st
            while (k < ox.size) { path.lineTo(px(ox[k]), py(oy[k])); k += st }
            path.lineTo(px(ox[ox.size - 1]), py(oy[oy.size - 1]))
            line.color = Color.BLACK; line.strokeWidth = (o.widthDp + 3) * d
            c.drawPath(path, line)
            line.color = o.color; line.strokeWidth = o.widthDp * d
            c.drawPath(path, line)
            dot.color = o.color
            c.drawCircle(px(ox[0]), py(oy[0]), 5 * d, dot)
            val e = ox.size - 1
            c.drawRect(px(ox[e]) - 4 * d, py(oy[e]) - 4 * d, px(ox[e]) + 4 * d, py(oy[e]) + 4 * d, dot)
        }
        if (selected in 0 until t.size && !showMain) {
            line.color = Color.WHITE; line.strokeWidth = 3 * d
            c.drawCircle(sx(selected, t), sy(selected, t), 9 * d, line)
        }
    }

    private val pill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12 * d; color = Color.rgb(0xFF, 0x8A, 0x1F) }

    private fun drawLabels(c: Canvas, t: RideTrack) {
        for ((i, s) in labels) {
            if (i !in 0 until t.size) continue
            val w = pillText.measureText(s) + 12 * d; val h = 18 * d
            var x = sx(i, t) + 8 * d; var y = sy(i, t) - h - 4 * d
            if (x + w > width) x = sx(i, t) - 8 * d - w
            if (y < 0) y = sy(i, t) + 6 * d
            x = x.coerceIn(2 * d, max(2 * d, width - w - 2 * d))
            pill.style = Paint.Style.FILL; pill.color = Color.BLACK
            c.drawRoundRect(x, y, x + w, y + h, h / 2, h / 2, pill)
            pill.style = Paint.Style.STROKE; pill.strokeWidth = 1 * d; pill.color = Color.rgb(0x9A, 0x52, 0x0F)
            c.drawRoundRect(x, y, x + w, y + h, h / 2, h / 2, pill)
            c.drawText(s, x + 6 * d, y + h - 5 * d, pillText)
        }
    }

    /** Flèche du vent en bas à gauche : elle pointe là où va le vent. */
    private fun drawWind(c: Canvas) {
        if (windFromDeg.isNaN()) return
        val r = 16 * d; val x = 12 * d + r; val y = height - 12 * d - r
        pill.style = Paint.Style.FILL; pill.color = Color.BLACK
        c.drawCircle(x, y, r, pill)
        pill.style = Paint.Style.STROKE; pill.strokeWidth = 1 * d; pill.color = Color.rgb(0x9A, 0x52, 0x0F)
        c.drawCircle(x, y, r, pill)
        c.save()
        c.rotate((windFromDeg + 180).toFloat(), x, y)
        line.color = Color.rgb(0xFF, 0x8A, 0x1F); line.strokeWidth = 2.5f * d
        c.drawLine(x, y + r * 0.6f, x, y - r * 0.6f, line)
        c.drawLine(x - r * 0.35f, y - r * 0.25f, x, y - r * 0.6f, line)
        c.drawLine(x + r * 0.35f, y - r * 0.25f, x, y - r * 0.6f, line)
        c.restore()
        if (windText.isNotEmpty()) {
            pillText.color = Color.WHITE
            c.drawText(windText, x + r + 6 * d, y + 4 * d, pillText)
            pillText.color = Color.rgb(0xFF, 0x8A, 0x1F)
        }
    }

    private fun drawScale(c: Canvas) {
        val target = mpp * 80 * d
        val steps = doubleArrayOf(50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0, 20000.0, 50000.0)
        val m = steps.lastOrNull { it <= target } ?: steps[0]
        val px = (m / mpp).toFloat()
        val x1 = width - 12 * d; val y = height - 14 * d
        line.color = Color.WHITE; line.strokeWidth = 2 * d
        c.drawLine(x1 - px, y, x1, y, line)
        label.color = Color.WHITE
        val s = if (m >= 1000) "${(m / 1000).toInt()} km" else "${m.toInt()} m"
        c.drawText(s, x1 - px / 2 - label.measureText(s) / 2, y - 5 * d, label)
    }

    private fun nearest(px: Float, py: Float): Int {
        val t = track ?: return -1
        var best = -1; var bd = (28 * d) * (28 * d)
        for (i in 0 until t.size) {
            val dx = sx(i, t) - px; val dy = sy(i, t) - py
            val dd = dx * dx + dy * dy
            if (dd < bd) { bd = dd; best = i }
        }
        return best
    }

    private val scaler = android.view.ScaleGestureDetector(context, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: android.view.ScaleGestureDetector): Boolean {
            // Zoom autour du point entre les doigts.
            val fx = det.focusX - width / 2; val fy = det.focusY - height / 2
            val ax = cx + fx * mpp; val ay = cy - fy * mpp
            mpp = (mpp / det.scaleFactor).coerceIn(0.5, 500.0)
            cx = ax - fx * mpp; cy = ay + fy * mpp
            invalidate(); return true
        }
    })

    private val gestures = android.view.GestureDetector(context, object : android.view.GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: android.view.MotionEvent) = true
        override fun onScroll(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, dx: Float, dy: Float): Boolean {
            cx += dx * mpp; cy -= dy * mpp; invalidate(); return true
        }
        override fun onSingleTapUp(e: android.view.MotionEvent): Boolean {
            val i = nearest(e.x, e.y)
            selected = i
            onSelect(i)
            return true
        }
        override fun onDoubleTap(e: android.view.MotionEvent): Boolean { fit(); invalidate(); return true }
    })

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (!interactive) return super.onTouchEvent(e)
        // Dans une page qui défile, la carte garde le doigt : glisser déplace la carte, pincer zoome.
        if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        scaler.onTouchEvent(e)
        if (!scaler.isInProgress) gestures.onTouchEvent(e)
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); fitted = false }
}

/** Profil d'altitude coloré comme la trace ; un appui choisit un point. */
class TrackProfileView(context: Context) : android.view.View(context) {
    var track: RideTrack? = null
        set(v) { field = v; invalidate() }
    var coloring: RideTrack.Coloring? = null
        set(v) { field = v; invalidate() }
    var selected = -1
        set(v) { field = v; invalidate() }
    var onSelect: (Int) -> Unit = {}

    private val d = resources.displayMetrics.density
    private val bar = Paint()
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11 * d; color = Color.GRAY }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = 2 * d }

    override fun onDraw(c: Canvas) {
        val t = track ?: return
        val p = t.profile
        val ok = p.filter { !it.isNaN() }
        if (ok.isEmpty()) { c.drawText("Pas d'altitude pour cette sortie", 0f, height / 2f, text); return }
        val lo = ok.min(); val hi = max(ok.max(), lo + 30)
        val top = 14 * d
        val cols = coloring?.colors
        var j = 0
        for (px in 0 until width) {
            val m = t.lengthM * px / max(1, width - 1)
            while (j < t.size - 1 && t.cum[j] < m) j++
            val e = p[j]
            if (e.isNaN()) continue
            bar.color = cols?.getOrNull(j) ?: Dem.FLAT
            val y = (height - (e - lo) / (hi - lo) * (height - top)).toFloat()
            c.drawLine(px.toFloat(), y, px.toFloat(), height.toFloat(), bar)
        }
        c.drawText("altitude ${lo.toInt()} – ${ok.max().toInt()} m", 0f, 11 * d, text)
        if (selected in 0 until t.size && t.lengthM > 0) {
            val x = (t.cum[selected] / t.lengthM * width).toFloat()
            c.drawLine(x, top, x, height.toFloat(), mark)
        }
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        val t = track ?: return false
        if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN || e.actionMasked == android.view.MotionEvent.ACTION_MOVE) {
            parent?.requestDisallowInterceptTouchEvent(true)
            val m = (e.x / width).coerceIn(0f, 1f) * t.lengthM
            var i = t.cum.indexOfFirst { it >= m }
            if (i < 0) i = t.size - 1
            selected = i
            onSelect(i)
        }
        return true
    }
}
