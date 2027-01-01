package io.github.madef.spoor

import android.content.Context
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.io.StringReader
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Calculs géographiques simples (distances courtes, précision suffisante pour le vélo). */
object Geo {
    private const val R = 6_371_000.0

    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * R * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Cap de 1 vers 2, en degrés (0 = nord, 90 = est). */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360) % 360
    }

    /** Ramène un angle dans ]-180, 180]. */
    fun norm(deg: Double): Double {
        var d = deg % 360
        if (d > 180) d -= 360
        if (d <= -180) d += 360
        return d
    }

    /** Projection locale en mètres (x = est, y = nord) autour d'une latitude de référence. */
    fun toXY(lat0: Double, lon0: Double, lat: Double, lon: Double): Pair<Double, Double> {
        val x = Math.toRadians(lon - lon0) * R * cos(Math.toRadians(lat0))
        val y = Math.toRadians(lat - lat0) * R
        return x to y
    }
}

enum class TurnKind(val label: String, val short: String) {
    SLIGHT_LEFT("Légèrement à gauche", "LÉGÈREMENT À GAUCHE"),
    LEFT("À gauche", "À GAUCHE"),
    SHARP_LEFT("Serré à gauche", "SERRÉ À GAUCHE"),
    SLIGHT_RIGHT("Légèrement à droite", "LÉGÈREMENT À DROITE"),
    RIGHT("À droite", "À DROITE"),
    SHARP_RIGHT("Serré à droite", "SERRÉ À DROITE"),
    U_TURN("Demi-tour", "DEMI-TOUR"),
    ARRIVE("Arrivée", "ARRIVÉE");

    companion object {
        /** [delta] : changement de cap, positif vers la droite. */
        fun of(delta: Double): TurnKind {
            val a = abs(delta)
            val right = delta > 0
            return when {
                a >= 160 -> U_TURN
                a >= 115 -> if (right) SHARP_RIGHT else SHARP_LEFT
                a >= 60 -> if (right) RIGHT else LEFT
                else -> if (right) SLIGHT_RIGHT else SLIGHT_LEFT
            }
        }
    }
}

/** Un virage du tracé : position le long du tracé (m) et angle (positif = droite). */
class Turn(val atM: Double, val delta: Double, val kind: TurnKind, val lat: Double, val lon: Double)

/** Tracé importé : points, distances cumulées, dénivelé cumulé et virages déduits de la forme. */
class Route(
    val id: String, val name: String, val source: String,
    val lat: DoubleArray, val lon: DoubleArray, val ele: DoubleArray?,
    /**
     * Une valeur par point, alignée sur le dessin : surfaces[0] décrit le point initial et, pour
     * i > 0, surfaces[i] colore exclusivement l'intervalle i-1 → i. Vide sans données de surface.
     */
    val surfaces: List<SurfaceKind> = emptyList(),
    /** Source connue, « Inconnu » si des surfaces existent sans source, null s'il n'y en a pas. */
    val surfaceProvider: String? = null,
    /** Empreinte du texte GPX de cette génération, pour refuser les écritures d'une requête obsolète. */
    val gpxFingerprint: SurfaceFingerprint? = null,
    /** true = réponse chargée (y compris UNKNOWN OSM), false = section pas encore chargée. */
    val surfaceKnown: BooleanArray = BooleanArray(surfaces.size) { true },
    /** true seulement quand toutes les sections ont été chargées ; persisté en JSON v4. */
    val surfaceComplete: Boolean = surfaceKnown.isNotEmpty() && surfaceKnown.all { it },
) {
    val size get() = lat.size
    val coordinates = SurfaceCoordinates(lat, lon)
    /** Distance cumulée (m) jusqu'au point i. */
    val cum = DoubleArray(lat.size)
    /** D+ cumulé (m) jusqu'au point i. */
    val gainCum = DoubleArray(lat.size)
    val lengthM: Double
    val gainM: Double
    val turns: List<Turn>

    init {
        if (surfaceKnown.size != surfaces.size) {
            throw SurfaceDataException("Il faut un masque de revêtement par point")
        }
        if (surfaces.isNotEmpty() && surfaces.size != size) {
            throw SurfaceDataException("Revêtements mal alignés sur le tracé")
        }
        for (i in 1 until size) cum[i] = cum[i - 1] + Geo.distance(lat[i - 1], lon[i - 1], lat[i], lon[i])
        lengthM = if (size > 0) cum[size - 1] else 0.0
        // D+ avec une hystérésis de 3 m pour ignorer le bruit des altitudes.
        if (ele != null && ele.isNotEmpty()) {
            var ref = ele[0]
            var gain = 0.0
            for (i in 1 until size) {
                if (ele[i] > ref + 3) { gain += ele[i] - ref; ref = ele[i] } else if (ele[i] < ref - 3) ref = ele[i]
                gainCum[i] = gain
            }
        }
        gainM = if (size > 0) gainCum[size - 1] else 0.0
        turns = detectTurns()
    }

    /**
     * Pente (%) tous les 25 m le long du tracé, mesurée sur ±50 m : altitudes du GPX, sinon
     * relief hors ligne, sinon nulle (tout le tracé reste orange).
     */
    val gradeSamples: FloatArray by lazy {
        val step = GRADE_STEP
        val n = (lengthM / step).toInt() + 1
        val e = DoubleArray(n)
        var known = 0
        for (k in 0 until n) {
            val m = k * step
            val v = if (ele != null && ele.isNotEmpty()) eleAt(m) else pointAt(m).let { Dem.elevation(it.first, it.second) }
            if (v != null) { e[k] = v; known++ } else if (k > 0) e[k] = e[k - 1]
        }
        if (known < n / 2) FloatArray(n) else FloatArray(n) { k ->
            val a = (k - 2).coerceAtLeast(0); val b = (k + 2).coerceAtMost(n - 1)
            if (b == a) 0f else ((e[b] - e[a]) / ((b - a) * step) * 100).toFloat()
        }
    }

    fun gradeAt(m: Double): Float = gradeSamples.getOrElse((m / GRADE_STEP).toInt().coerceAtLeast(0)) { 0f }

    private fun eleAt(m: Double): Double {
        val el = ele ?: return 0.0
        var lo = 0; var hi = size - 1
        val d = m.coerceIn(0.0, lengthM)
        while (hi - lo > 1) { val mid = (lo + hi) / 2; if (cum[mid] <= d) lo = mid else hi = mid }
        val seg = cum[hi] - cum[lo]
        val t = if (seg > 0) (d - cum[lo]) / seg else 0.0
        return el[lo] + (el[hi] - el[lo]) * t
    }

    /** Montée qui commence dans les [withinM] mètres après [fromM] (pente ≥ [minPct]) : début, longueur, pente moyenne. */
    fun climbAhead(fromM: Double, withinM: Double, minPct: Float): Triple<Double, Double, Double>? {
        val g = gradeSamples
        var k = (fromM / GRADE_STEP).toInt().coerceAtLeast(0)
        val end = ((fromM + withinM) / GRADE_STEP).toInt().coerceAtMost(g.size - 1)
        while (k <= end && g[k] < minPct) k++
        if (k > end) return null
        val start = k
        var j = k
        // La montée continue tant que la pente reste positive (petits replats de 50 m tolérés).
        var flat = 0
        while (j < g.size - 1 && flat < 2) { j++; if (g[j] < minPct * 0.5f) flat++ else flat = 0 }
        val len = (j - start) * GRADE_STEP
        if (len < 50) return null
        val avg = (start until j).map { g[it] }.average()
        return Triple(start * GRADE_STEP, len, avg)
    }

    /** Position (lat, lon) à une distance donnée le long du tracé. */
    fun pointAt(m: Double): Pair<Double, Double> {
        if (size == 0) return 0.0 to 0.0
        val d = m.coerceIn(0.0, lengthM)
        var lo = 0
        var hi = size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (cum[mid] <= d) lo = mid else hi = mid
        }
        val seg = cum[hi] - cum[lo]
        val t = if (seg > 0) (d - cum[lo]) / seg else 0.0
        return (lat[lo] + (lat[hi] - lat[lo]) * t) to (lon[lo] + (lon[hi] - lon[lo]) * t)
    }

    /**
     * Virages : on rééchantillonne le tracé tous les 5 m, on compare le cap des 20 m avant et
     * des 20 m après chaque point, et on garde les maxima au-dessus de 35°, espacés de 40 m.
     * Les courbes larges d'une route ne sont pas des virages ; les épingles serrées en sont.
     */
    private fun detectTurns(): List<Turn> {
        if (lengthM < 60) return listOf(arrival())
        val step = 5.0
        val n = (lengthM / step).toInt()
        val pts = Array(n + 1) { pointAt(it * step) }
        val win = 4 // 4 × 5 m = 20 m de chaque côté
        val delta = DoubleArray(n + 1)
        for (i in win..n - win) {
            val a = pts[i - win]; val b = pts[i]; val c = pts[i + win]
            if (Geo.distance(a.first, a.second, b.first, b.second) < 8 || Geo.distance(b.first, b.second, c.first, c.second) < 8) continue
            val inB = Geo.bearing(a.first, a.second, b.first, b.second)
            val outB = Geo.bearing(b.first, b.second, c.first, c.second)
            delta[i] = Geo.norm(outB - inB)
        }
        val out = mutableListOf<Turn>()
        var i = win
        while (i <= n - win) {
            if (abs(delta[i]) < THRESHOLD) { i++; continue }
            // Groupe de points consécutifs au-dessus du seuil, dans le même sens : on prend le pic.
            val sign = delta[i] > 0
            var peak = i
            var j = i
            while (j <= n - win && abs(delta[j]) >= THRESHOLD * 0.6 && (delta[j] > 0) == sign) {
                if (abs(delta[j]) > abs(delta[peak])) peak = j
                j++
            }
            // Angle complet mesuré sur 40 m de chaque côté (une épingle s'étale sur plus de 20 m).
            var angle = delta[peak]
            if (peak - 2 * win >= 0 && peak + 2 * win <= n) {
                val a = pts[peak - 2 * win]; val b = pts[peak]; val c = pts[peak + 2 * win]
                val wide = Geo.norm(Geo.bearing(b.first, b.second, c.first, c.second) - Geo.bearing(a.first, a.second, b.first, b.second))
                if ((wide > 0) == sign && abs(wide) > abs(angle)) angle = wide
            }
            val at = peak * step
            if (out.isEmpty() || at - out.last().atM >= 40) {
                val p = pts[peak]
                out += Turn(at, angle, TurnKind.of(angle), p.first, p.second)
            }
            i = j + 1
        }
        out += arrival()
        return out
    }

    private fun arrival() = Turn(lengthM, 0.0, TurnKind.ARRIVE, lat.lastOrNull() ?: 0.0, lon.lastOrNull() ?: 0.0)

    fun reversed(newId: String): Route {
        val r = lat.indices.reversed()
        val known = Surfaces.reversedKnown(surfaceKnown.toList())
        return Route(newId, "$name (sens inverse)", source,
            r.map { lat[it] }.toDoubleArray(), r.map { lon[it] }.toDoubleArray(),
            ele?.let { e -> r.map { e[it] }.toDoubleArray() }, Surfaces.reversed(surfaces), surfaceProvider,
            gpxFingerprint, known.toBooleanArray(), known.isNotEmpty() && known.all { it })
    }

    /** Couleurs ARGB par point ; les sections absentes ont un gris distinct de UNKNOWN. */
    fun surfaceColors(): IntArray = Surfaces.colors(surfaces, surfaceKnown.toList())

    /** Parts par distance parmi les valeurs réellement chargées ; vide sans revêtement connu. */
    fun surfacePercentages(): List<Pair<SurfaceKind, Double>> =
        Surfaces.percentagesByDistance(cum, surfaces, surfaceKnown.toList())

    fun hasKnownSurfaces(): Boolean = Surfaces.hasKnown(size, surfaces, surfaceKnown.toList())

    fun hasCompleteSurfaces(): Boolean =
        Surfaces.isComplete(size, surfaces, surfaceKnown.toList(), surfaceComplete)

    companion object {
        private const val THRESHOLD = 35.0
        const val GRADE_STEP = 25.0
    }
}

/** Lecture des fichiers GPX : traces (trkpt), routes (rtept), à défaut points (wpt). */
object GpxReader {
    class Parsed(val name: String?, val lat: DoubleArray, val lon: DoubleArray, val ele: DoubleArray?)

    fun parse(input: InputStream): Parsed = parse(input.bufferedReader().readText())

    fun parse(text: String): Parsed {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(text))
        val trk = Pts(); val rte = Pts(); val wpt = Pts()
        var name: String? = null
        var current: Pts? = null
        var inPoint = false
        var depth = 0
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    depth++
                    when (local(parser.name)) {
                        "trkpt", "rtept", "wpt" -> {
                            val la = parser.getAttributeValue(null, "lat")?.toDoubleOrNull()
                            val lo = parser.getAttributeValue(null, "lon")?.toDoubleOrNull()
                            val target = when (local(parser.name)) { "trkpt" -> trk; "rtept" -> rte; else -> wpt }
                            if (la != null && lo != null) { target.add(la, lo); inPoint = true; current = target } else current = null
                        }
                        "ele" -> if (inPoint) {
                            val e = parser.nextText().toDoubleOrNull()
                            depth--
                            if (e != null) current?.setEle(e)
                        }
                        "name" -> if (!inPoint && name == null && depth <= 3) {
                            name = parser.nextText().trim().ifEmpty { null }
                            depth--
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    depth--
                    if (local(parser.name) in setOf("trkpt", "rtept", "wpt")) { inPoint = false; current = null }
                }
            }
        }
        val best = listOf(trk, rte, wpt).firstOrNull { it.lat.size >= 2 } ?: throw IllegalArgumentException("aucun point dans ce fichier GPX")
        return Parsed(name, best.lat.toDoubleArray(), best.lon.toDoubleArray(), if (best.hasEle) best.ele.toDoubleArray() else null)
    }

    private fun local(tag: String) = tag.substringAfter(':')

    private class Pts {
        val lat = ArrayList<Double>(); val lon = ArrayList<Double>(); val ele = ArrayList<Double>()
        var hasEle = false
        fun add(la: Double, lo: Double) {
            // Points en double (fréquents dans les exports) ignorés.
            if (lat.isNotEmpty() && lat.last() == la && lon.last() == lo) return
            lat += la; lon += lo; ele += (ele.lastOrNull() ?: 0.0)
        }
        fun setEle(e: Double) { if (ele.isNotEmpty()) { ele[ele.size - 1] = e; hasEle = true } }
    }
}

/**
 * Itinéraires enregistrés sur le téléphone : un fichier GPX par itinéraire dans files/routes,
 * et un index (nom, source, chiffres) pour afficher la liste sans tout relire.
 */
class Routes(context: Context) {
    private val dir = File(context.filesDir, "routes").apply { mkdirs() }
    private val prefs = context.applicationContext.getSharedPreferences("routes", Context.MODE_PRIVATE)
    private val files = RouteFileStore(dir, parseGpx = { text ->
        val parsed = GpxReader.parse(text)
        RouteGpx(parsed.name, parsed.lat, parsed.lon, parsed.ele)
    })

    class Entry(val id: String, val name: String, val source: String, val lengthM: Double, val gainM: Double, val turns: Int, val reversed: Boolean)

    var activeId: String?
        get() = prefs.getString("active", null)?.takeIf { id -> list().any { it.id == id } }
        set(v) = prefs.edit().putString("active", v).apply()

    fun list(): List<Entry> {
        val arr = JSONArray(prefs.getString("index", "[]"))
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            Entry(it.getString("id"), it.getString("name"), it.getString("source"), it.getDouble("length"),
                it.getDouble("gain"), it.getInt("turns"), it.optBoolean("reversed"))
        }
    }

    private fun save(entries: List<Entry>) {
        val arr = JSONArray()
        entries.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("source", it.source).put("length", it.lengthM)
                .put("gain", it.gainM).put("turns", it.turns).put("reversed", it.reversed))
        }
        prefs.edit().putString("index", arr.toString()).apply()
    }

    /**
     * Importe un GPX (texte) ; [id] stable pour Strava (réimport = remplacement).
     * [surfaceSegments] contient des tronçons Komoot à bornes inclusives ; ils sont convertis par
     * [Surfaces.intervalsFromKomoot] dans la convention d'intervalle entrant. Avec des segments,
     * ils remplacent l'ancien revêtement et sont sauvegardés avec l'empreinte de ce GPX. Sans
     * segments, un revêtement existant n'est conservé que si le texte du GPX est inchangé ; un GPX
     * modifié efface l'ancien fichier et invalide le cache de ce tracé. [surfaceSegments] a la
     * priorité sur [perPointSurfaces], qui peut contenir un ancien résultat OSM affiché. Cette
     * liste est acceptée seulement si [displayedCoordinates] correspond au NOUVEAU GPX importé,
     * y compris au premier import ou lors d'un remplacement ; elle fournit directement des valeurs
     * selon la même convention (même taille que le tracé, sinon ignorée). [surfaceProvider] est
     * conservé avec les nouvelles surfaces ; sans surfaces fournies, le provider existant est relu
     * seulement si le GPX est identique.
     */
    fun importGpx(
        gpx: String, fallbackName: String, source: String, id: String = "r" + System.currentTimeMillis(),
        surfaceSegments: List<SurfaceSegment> = emptyList(), perPointSurfaces: List<SurfaceKind> = emptyList(),
        surfaceProvider: String? = null, displayedCoordinates: SurfaceCoordinates? = null,
        perPointSurfaceKnown: BooleanArray? = null, surfacesComplete: Boolean? = null,
    ): Entry {
        val result = files.importGpx(gpx, fallbackName, source, id, surfaceSegments,
            perPointSurfaces, surfaceProvider, displayedCoordinates,
            perPointSurfaceKnown?.toList(), surfacesComplete)
        val route = result.route
        // Le plein écran doit relire le nouveau GPX au lieu de resservir l'ancien Route en mémoire.
        if (result.replaced) TrackCache.forget("route:$id")
        val e = Entry(id, route.name, source, route.lengthM, route.gainM, route.turns.size - 1, false)
        save(list().filter { it.id != id } + e)
        return e
    }

    /**
     * Sauvegarde les revêtements dans files/routes/revetement-<fileId>.json, dans le sens du GPX.
     * Le JSON contient la version, l'empreinte du GPX (taille et SHA-256), le provider et des
     * segments from/to/kind qui compressent le tableau dans la convention d'intervalle entrant ;
     * ce ne sont pas des tronçons Komoot à reconvertir. La version 4 ajoute le masque `known`
     * compressé en Base64 (un bit par point) et l'état `complete` ; les versions 1 à 3 restent
     * lues comme entièrement connues et migrées explicitement par [SurfaceStorage].
     * Le fichier est partagé par l'itinéraire et son sens inverse. Retourne false si les valeurs ne
     * correspondent pas au GPX actuel, si [expectedFingerprint] identifie une autre génération, ou
     * si l'écriture échoue.
     */
    @JvmOverloads
    fun saveSurfaces(
        id: String, surfaces: List<SurfaceKind>, surfaceProvider: String? = null,
        expectedFingerprint: SurfaceFingerprint? = null,
        known: BooleanArray? = null, complete: Boolean? = null,
    ): Boolean = files.saveSurfaces(id, surfaces, surfaceProvider, expectedFingerprint,
        known?.toList(), complete)

    /**
     * Fusionne une réponse partielle avec le JSON existant SOUS LE VERROU du fichier. Les valeurs
     * déjà connues priment dans les chevauchements ; Komoot refuse toute écriture OSM tardive.
     * [expectedFingerprint] refuse une réponse dont le GPX a été remplacé. Retourne le Route relu,
     * ou null si la réponse est obsolète, mal alignée ou si l'écriture échoue.
     */
    fun mergeSurfaces(
        id: String,
        section: OsmSurfaceSections.Section,
        values: List<SurfaceKind>,
        queryFrom: Int,
        expectedFingerprint: SurfaceFingerprint,
        provider: String? = SurfaceProviders.OPEN_STREET_MAP,
        fallbackName: String = id,
        source: String = "GPX",
    ): Route? = files.mergeSurfaces(id, section, values, queryFrom, expectedFingerprint, provider,
        fallbackName, source)

    /** Provider enregistré avec les surfaces de [id] (le provider ne change pas dans le sens inverse). */
    fun loadSurfaceProvider(id: String): String? = files.loadSurfaceProvider(id)

    /**
     * Relit les revêtements sauvegardés pour [id]. Un appel direct avec "-inv" applique
     * [Surfaces.reversed] une fois, sans créer de second fichier. [load] demande toujours le fichier
     * dans le sens GPX puis inverse le Route complet une seule fois. La version 4 est lue avec son
     * masque et son état complet/partiel ; les versions 1 à 3 sont migrées
     * par [SurfaceStorage], avec UNKNOWN pour les transitions historiques non localisables. Les
     * segments partiels sont complétés par UNKNOWN ; les segments inversés ou hors du tracé sont
     * ignorés. Retourne une liste vide si le fichier est absent/illisible, de version inconnue, si
     * son empreinte ne correspond pas au GPX actuel, si un segment JSON ou sa catégorie est
     * illisible, ou si aucun segment n'a des indices valides.
     */
    fun loadSurfaces(id: String): List<SurfaceKind> = files.loadSurfaces(id)

    /** Ajoute la version en sens inverse d'un itinéraire (même fichier, lu à l'envers). */
    fun addReversed(id: String): Entry? {
        val base = list().firstOrNull { it.id == id } ?: return null
        val fileId = id.removeSuffix("-inv")
        val newId = if (base.reversed) fileId else "$fileId-inv"
        list().firstOrNull { it.id == newId }?.let { return it }
        val r = load(newId) ?: return null
        val e = Entry(newId, r.name, base.source, r.lengthM, r.gainM, r.turns.size - 1, newId.endsWith("-inv"))
        save(list() + e)
        return e
    }

    /** Date d'import (ms) : l'horodatage d'un identifiant « r<ms> », sinon la date du fichier GPX ; 0 si inconnue. */
    fun createdAt(id: String): Long {
        val fileId = id.removeSuffix("-inv")
        fileId.removePrefix("r").takeIf { fileId.startsWith("r") }?.toLongOrNull()?.let { return it }
        return File(dir, "$fileId.gpx").lastModified()
    }

    fun load(id: String): Route? {
        val entry = list().firstOrNull { it.id == id }
        return files.load(id, entry?.name ?: "Itinéraire", entry?.source ?: "GPX")
    }

    fun delete(id: String) {
        val remaining = list().filter { it.id != id }
        save(remaining)
        val fileId = id.removeSuffix("-inv")
        TrackCache.forget("route:$id")
        if (remaining.none { it.id.removeSuffix("-inv") == fileId }) {
            TrackCache.forget("route:$fileId")
            TrackCache.forget("route:$fileId-inv")
            files.deleteFiles(fileId)
        }
        if (activeId == null) prefs.edit().remove("active").apply()
    }
}
