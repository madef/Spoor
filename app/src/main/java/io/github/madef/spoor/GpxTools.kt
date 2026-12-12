package io.github.madef.spoor

import android.content.Context
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Un tracé de l'atelier GPX : nom et points (heures et capteurs gardés s'ils y sont).
 * Itinéraire (sans heures) ou sortie (horodatée), peu importe : tout se lit et s'écrit pareil.
 */
class Trace(val name: String, val pts: List<GpxPoint>) {
    val size get() = pts.size

    /** Distance cumulée à chaque point (m). */
    val cum: DoubleArray by lazy {
        val c = DoubleArray(size)
        for (i in 1 until size) c[i] = c[i - 1] + Geo.distance(pts[i - 1].lat, pts[i - 1].lon, pts[i].lat, pts[i].lon)
        c
    }

    val lengthM get() = if (size > 0) cum[size - 1] else 0.0

    /** Tous les points ont une heure : le tracé peut devenir une sortie. */
    val timed: Boolean get() = size > 0 && pts.all { it.timeMs != null }

    val startMs: Long? get() = pts.firstOrNull()?.timeMs
    val endMs: Long? get() = pts.lastOrNull()?.timeMs

    /** Dénivelé positif, même règle que les sorties (paliers de 3 m). */
    val gainM: Double by lazy {
        var gain = 0.0; var ref: Double? = null
        for (p in pts) {
            val e = p.ele ?: continue
            val r = ref
            if (r == null) ref = e
            else if (e - r >= 3) { gain += e - r; ref = e }
            else if (r - e >= 3) ref = e
        }
        gain
    }

    /** Temps en mouvement (s) si horodaté, même règle que les sorties ; sinon null. */
    val movingS: Long? by lazy {
        if (!timed) return@lazy null
        var moving = 0L
        for (i in 1 until size) {
            val dt = (pts[i].timeMs!! - pts[i - 1].timeMs!!) / 1000
            val dm = cum[i] - cum[i - 1]
            if (dt in 1L..30L && dm / dt * 3.6 >= 3.0) moving += dt
        }
        moving
    }

    val hasSensors: Boolean get() = pts.any { it.power != null || it.hr != null || it.cad != null }

    /** Sens inverse. Les heures n'ont plus de sens à l'envers : elles sont retirées. */
    fun reversed(): Trace = Trace(name, pts.asReversed().map { GpxPoint(it.lat, it.lon, it.ele, null, it.power, it.hr, it.cad) })

    fun renamed(n: String) = Trace(n, pts)

    fun toGpx(): String = GpxPoint.write(name, pts)

    /** Pour la carte et le profil (altitude du relief si le GPX n'en a pas). */
    fun track(): RideTrack = RideTrack(
        DoubleArray(size) { pts[it].lat }, DoubleArray(size) { pts[it].lon },
        DoubleArray(size) { pts[it].ele ?: Double.NaN }, LongArray(size) { pts[it].timeMs ?: 0L },
        IntArray(size) { pts[it].power ?: -1 }, IntArray(size) { pts[it].hr ?: 0 }, IntArray(size) { pts[it].cad ?: -1 },
    )

    /** « 41,2 km · 148 m D+ · 3 h 58 » (durée en mouvement, sinon estimée à [speedKmh]). */
    fun summary(speedKmh: Int): String = listOfNotNull(
        Fmt.km(lengthM),
        if (gainM > 0) "${gainM.toInt()} m D+" else null,
        movingS?.let { Fmt.duration(it) } ?: if (lengthM > 0) "≈ " + Fmt.duration((lengthM / 1000 / speedKmh.coerceAtLeast(5) * 3600).toLong()) else null,
    ).joinToString(" · ")
}

/** Lecture, fusion, découpe et comparaison de tracés GPX. */
object GpxTools {

    /** Lit un GPX quelconque : traces (trkpt), sinon routes (rtept). Nom du fichier si le GPX n'en a pas. */
    fun read(text: String, fallbackName: String): Trace {
        val trk = ArrayList<GpxPoint>(); val rte = ArrayList<GpxPoint>()
        var name: String? = null
        var lat = 0.0; var lon = 0.0; var ele: Double? = null; var time: Long? = null
        var power: Int? = null; var hr: Int? = null; var cad: Int? = null
        var inPt: String? = null; var tag = ""; var depth = 0; var ptDepth = 0
        val parser = Xml.newPullParser()
        parser.setInput(text.reader())
        while (true) {
            when (parser.next()) {
                XmlPullParser.END_DOCUMENT -> break
                XmlPullParser.START_TAG -> {
                    depth++
                    tag = parser.name.substringAfter(':')
                    if (tag == "trkpt" || tag == "rtept") {
                        inPt = tag; ptDepth = depth
                        lat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull() ?: Double.NaN
                        lon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull() ?: Double.NaN
                        ele = null; time = null; power = null; hr = null; cad = null
                    }
                }
                XmlPullParser.TEXT -> {
                    val v = parser.text.trim()
                    if (v.isEmpty()) continue
                    if (inPt != null) when (tag) {
                        "ele" -> ele = v.toDoubleOrNull()
                        "time" -> time = parseTime(v)
                        "power", "PowerInWatts" -> power = v.toDoubleOrNull()?.toInt()
                        "hr" -> hr = v.toDoubleOrNull()?.toInt()
                        "cad", "cadence" -> cad = v.toDoubleOrNull()?.toInt()
                    } else if (tag == "name" && name == null) name = v
                }
                XmlPullParser.END_TAG -> {
                    val t = parser.name.substringAfter(':')
                    if (inPt != null && depth == ptDepth && t == inPt) {
                        if (!lat.isNaN() && !lon.isNaN()) {
                            val p = GpxPoint(lat, lon, ele, time, power, hr, cad)
                            if (inPt == "trkpt") trk += p else rte += p
                        }
                        inPt = null
                    }
                    depth--
                    tag = ""
                }
            }
        }
        val pts = if (trk.size >= 2) trk else rte
        if (pts.size < 2) throw IllegalArgumentException("aucun tracé dans ce fichier GPX")
        return Trace(name?.takeIf { it.isNotBlank() } ?: fallbackName, pts)
    }

    private fun parseTime(v: String): Long? =
        runCatching { java.time.Instant.parse(v).toEpochMilli() }.getOrNull()
            ?: runCatching { java.time.OffsetDateTime.parse(v).toInstant().toEpochMilli() }.getOrNull()

    /** Résultat d'une fusion : le tracé et les trous entre deux morceaux (m), dans l'ordre. */
    class Merge(val trace: Trace, val gapsM: List<Double>, val chronological: Boolean, val timesDropped: Boolean)

    /**
     * Fusionne dans l'ordre donné ; si tous les morceaux sont horodatés, dans l'ordre des heures
     * (une sortie coupée en deux se recolle toute seule). Un trou est relié en ligne droite.
     * Si un morceau n'a pas d'heures, le résultat n'en a pas (sinon le temps sauterait).
     */
    fun merge(parts: List<Trace>, name: String): Merge {
        val allTimed = parts.all { it.timed }
        val ordered = if (allTimed) parts.sortedBy { it.startMs } else parts
        val chronological = allTimed && ordered != parts
        val pts = ArrayList<GpxPoint>()
        val gaps = ArrayList<Double>()
        for (p in ordered) {
            val last = pts.lastOrNull()
            val first = p.pts.first()
            if (last != null) gaps += Geo.distance(last.lat, last.lon, first.lat, first.lon)
            for (q in p.pts) {
                // Heures qui se chevauchent (deux enregistrements en même temps) : on garde le premier.
                if (allTimed && last != null && q.timeMs!! <= pts.last().timeMs!!) continue
                pts += if (allTimed) q else GpxPoint(q.lat, q.lon, q.ele, null, q.power, q.hr, q.cad)
            }
        }
        return Merge(Trace(name, pts), gaps, chronological, !allTimed && parts.any { it.timed })
    }

    /** Découpe aux points [cuts] (indices) : le point de coupe appartient aux deux parties. */
    fun split(t: Trace, cuts: List<Int>): List<Trace> {
        val bounds = (listOf(0) + cuts.filter { it in 1 until t.size - 1 }.distinct().sorted() + listOf(t.size - 1))
        val n = bounds.size - 1
        return (0 until n).map { k -> Trace("${t.name} (${k + 1}/$n)", t.pts.subList(bounds[k], bounds[k + 1] + 1).toList()) }
    }

    /** Comparaison de deux tracés : part commune (à 50 m près) et portions de A hors de B. */
    class Comparison(val commonA: Double, val commonB: Double, val divergences: List<Pair<Int, Double>>)

    fun compare(a: Trace, b: Trace, toleranceM: Double = 50.0): Comparison {
        val lat0 = (a.pts + b.pts).let { all -> (all.minOf { it.lat } + all.maxOf { it.lat }) / 2 }
        val lon0 = (a.pts + b.pts).let { all -> (all.minOf { it.lon } + all.maxOf { it.lon }) / 2 }
        fun near(src: Trace, ref: Trace): BooleanArray {
            val grid = Grid(ref, lat0, lon0, toleranceM)
            return BooleanArray(src.size) { i -> grid.near(src.pts[i].lat, src.pts[i].lon) }
        }
        val na = near(a, b); val nb = near(b, a)
        fun share(t: Trace, n: BooleanArray): Double {
            if (t.lengthM <= 0) return 0.0
            var on = 0.0
            for (i in 1 until t.size) if (n[i] && n[i - 1]) on += t.cum[i] - t.cum[i - 1]
            return on / t.lengthM
        }
        // Portions de A à plus de 50 m de B, d'au moins 200 m : (milieu, longueur).
        val div = ArrayList<Pair<Int, Double>>()
        var start = -1
        for (i in 0..a.size) {
            val off = i < a.size && !na[i]
            if (off && start < 0) start = i
            if (!off && start >= 0) {
                val len = a.cum[i - 1] - a.cum[start]
                if (len >= 200) {
                    val mid = a.cum[start] + len / 2
                    div += Pair((start until i).firstOrNull { a.cum[it] >= mid } ?: start, len)
                }
                start = -1
            }
        }
        return Comparison(share(a, na), share(b, nb), div.sortedByDescending { it.second }.take(6))
    }

    /** Points de [ref] tous les 20 m environ, rangés par cases, pour « à moins de d mètres ». */
    private class Grid(ref: Trace, val lat0: Double, val lon0: Double, val d: Double) {
        private val cells = HashMap<Long, MutableList<DoubleArray>>()
        private fun key(x: Double, y: Double) = (Math.floorDiv(x.toLong(), d.toLong()) shl 32) xor (Math.floorDiv(y.toLong(), d.toLong()) and 0xffffffffL)

        init {
            for (i in 0 until ref.size) {
                val (x1, y1) = Geo.toXY(lat0, lon0, ref.pts[i].lat, ref.pts[i].lon)
                if (i == 0) { put(x1, y1); continue }
                val (x0, y0) = Geo.toXY(lat0, lon0, ref.pts[i - 1].lat, ref.pts[i - 1].lon)
                val steps = max(1, (Math.hypot(x1 - x0, y1 - y0) / 20).toInt())
                for (s in 1..steps) put(x0 + (x1 - x0) * s / steps, y0 + (y1 - y0) * s / steps)
            }
        }

        private fun put(x: Double, y: Double) { cells.getOrPut(key(x, y)) { ArrayList() } += doubleArrayOf(x, y) }

        fun near(lat: Double, lon: Double): Boolean {
            val (x, y) = Geo.toXY(lat0, lon0, lat, lon)
            for (dx in -1..1) for (dy in -1..1) {
                val c = cells[key(x + dx * d, y + dy * d)] ?: continue
                if (c.any { Math.hypot(it[0] - x, it[1] - y) <= d }) return true
            }
            return false
        }
    }
}

/**
 * Tracés chargés dans l'atelier GPX (files/atelier), gardés jusqu'à « Vider » ; ils ne sont pas
 * dans les itinéraires ni dans les sorties. Les résultats en attente (fusion, découpe) sont dans
 * files/atelier/resultats.
 */
object GpxWorkshop {
    val COLORS = intArrayOf(SPOOR_ORANGE, android.graphics.Color.rgb(0x3D, 0xA5, 0xFF), android.graphics.Color.rgb(0x5C, 0xD6, 0x5C),
        android.graphics.Color.rgb(0xE0, 0x5C, 0xE0), android.graphics.Color.rgb(0xFF, 0xE0, 0x4A), android.graphics.Color.rgb(0x4A, 0xE0, 0xD0))

    class Item(val id: String, val name: String, val source: String)

    private fun dir(context: Context, sub: String? = null) =
        (if (sub == null) File(context.filesDir, "atelier") else File(File(context.filesDir, "atelier"), sub)).apply { mkdirs() }

    @Synchronized
    fun list(context: Context, sub: String? = null): List<Item> {
        val arr = runCatching { JSONArray(File(dir(context, sub), "index.json").readText()) }.getOrDefault(JSONArray())
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map { Item(it.getString("id"), it.getString("name"), it.optString("source")) }
            .filter { File(dir(context, sub), "${it.id}.gpx").isFile }
    }

    @Synchronized
    private fun save(context: Context, items: List<Item>, sub: String? = null) {
        val arr = JSONArray()
        items.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("source", it.source)) }
        File(dir(context, sub), "index.json").writeText(arr.toString())
    }

    fun load(context: Context, item: Item, sub: String? = null): Trace? =
        runCatching { GpxTools.read(File(dir(context, sub), "${item.id}.gpx").readText(), item.name) }.getOrNull()?.renamed(item.name)

    @Synchronized
    fun add(context: Context, t: Trace, source: String, sub: String? = null): Item {
        val id = "t" + System.nanoTime()
        File(dir(context, sub), "$id.gpx").writeText(t.toGpx())
        val item = Item(id, t.name, source)
        save(context, list(context, sub) + item, sub)
        return item
    }

    @Synchronized
    fun replace(context: Context, item: Item, t: Trace) {
        File(dir(context), "${item.id}.gpx").writeText(t.toGpx())
        save(context, list(context).map { if (it.id == item.id) Item(it.id, t.name, it.source) else it })
    }

    @Synchronized
    fun rename(context: Context, item: Item, name: String) =
        save(context, list(context).map { if (it.id == item.id) Item(it.id, name, it.source) else it })

    @Synchronized
    fun move(context: Context, item: Item, delta: Int) {
        val l = list(context).toMutableList()
        val i = l.indexOfFirst { it.id == item.id }
        val j = i + delta
        if (i < 0 || j !in l.indices) return
        l[i] = l[j].also { l[j] = l[i] }
        save(context, l)
    }

    @Synchronized
    fun remove(context: Context, item: Item, sub: String? = null) {
        File(dir(context, sub), "${item.id}.gpx").delete()
        save(context, list(context, sub).filter { it.id != item.id }, sub)
    }

    @Synchronized
    fun clear(context: Context, sub: String? = null) {
        list(context, sub).forEach { File(dir(context, sub), "${it.id}.gpx").delete() }
        save(context, emptyList(), sub)
    }

    /** Résultats à proposer (remplace les précédents). */
    fun setResults(context: Context, traces: List<Trace>) {
        clear(context, RESULTS)
        traces.forEach { add(context, it, "Résultat", RESULTS) }
    }

    const val RESULTS = "resultats"

    // --- Chargement depuis l'appli ---

    /** Itinéraire du téléphone, ou tour Komoot / itinéraire Strava (téléchargé). Hors du fil principal. */
    fun fromRoute(context: Context, e: RemoteRoutes.Entry): Trace {
        val gpx = when {
            e.localId != null -> {
                val r = Routes(context).load(e.localId) ?: error("itinéraire introuvable")
                return Trace(e.name, r.lat.indices.map { GpxPoint(r.lat[it], r.lon[it], r.ele?.get(it)?.takeIf { v -> !v.isNaN() }, null, null, null, null) })
            }
            e.komootId != null -> Komoot(context).cachedGpx(e.komootId) ?: Komoot(context).tour(e.komootId).gpx
            e.stravaId != null -> Strava(context).routeGpx(e.stravaId)
            else -> error("itinéraire introuvable")
        }
        return GpxTools.read(gpx, e.name).renamed(e.name)
    }

    /** Sortie Spoor, ou activité Strava / tour réalisé Komoot (téléchargé). Hors du fil principal. */
    fun fromRide(context: Context, e: RemoteRides.Entry, title: String): Trace {
        val f = Rides.file(context, e.summary.name) ?: RemoteRides.download(context, e.summary, e.title)
        return GpxTools.read(f.readText(), title).renamed(title)
    }
}
