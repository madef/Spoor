package io.github.madef.spoor

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Point géographique pur, sans dépendance à Android. */
data class OsmPoint(val lat: Double, val lon: Double)

/** Way OpenStreetMap et revêtement déduit de ses tags, dans le sens de sa géométrie. */
data class OsmWay(val id: Long, val kind: SurfaceKind, val points: List<OsmPoint>)

/** Échec réseau, HTTP ou JSON : l'appelant ne doit alors rien sauvegarder. */
class OsmSurfacesException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Transport injectable pour les tests ; aucune requête réelle n'est faite par la suite unitaire. */
fun interface OverpassTransport {
    fun post(endpoint: String, query: String): String
}

/** Calculs géographiques locaux utilisés par l'échantillonnage et le matcher, sans Android. */
object OsmGeo {
    private const val R = 6_371_000.0

    fun valid(point: OsmPoint): Boolean =
        point.lat.isFinite() && point.lon.isFinite() &&
            point.lat >= -90.0 && point.lat <= 90.0 && point.lon >= -180.0 && point.lon <= 180.0

    fun distanceM(a: OsmPoint, b: OsmPoint): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2) * sin(dLon / 2)
        val clamped = h.coerceIn(0.0, 1.0)
        return 2 * R * atan2(sqrt(clamped), sqrt(1 - clamped))
    }

    /** Projection équirectangulaire locale en mètres (x = est, y = nord). */
    fun toXY(origin: OsmPoint, point: OsmPoint): Pair<Double, Double> {
        val rawLon = point.lon - origin.lon
        val dLon = ((rawLon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        val x = Math.toRadians(dLon) * R * cos(Math.toRadians(origin.lat))
        val y = Math.toRadians(point.lat - origin.lat) * R
        return x to y
    }

    fun interpolate(a: OsmPoint, b: OsmPoint, t: Double): OsmPoint {
        if (t <= 0.0) return a
        if (t >= 1.0) return b
        val dLon = ((b.lon - a.lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        val lon = ((a.lon + dLon * t + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        return OsmPoint(a.lat + (b.lat - a.lat) * t, lon)
    }
}

/**
 * Requêtes Overpass bornées par bounding boxes le long du tracé. Chaque tronçon mesure au plus
 * [MAX_CHUNK_M] mètres et sa bbox ajoute [BBOX_MARGIN_M] mètres autour de tous ses points, ce qui
 * couvre aussi la tolérance du matcher. [MAX_REQUESTS] bbox au maximum donnent une limite exacte
 * de [MAX_ROUTE_M] mètres (250 km) si aucun tronçon ne franchit l'antiméridien ; chaque partie de
 * bbox franchissant ce méridien compte dans le plafond et peut donc réduire la distance acceptée.
 * 200 km nécessitent au plus 40 requêtes hors antiméridien. Une bbox regroupe les ways au lieu de
 * multiplier les cercles ; la réponse reste limitée à 8 MiB par requête. Le second
 * endpoint n'est contacté qu'après un échec, sans retry supplémentaire.
 */
object OverpassQuery {
    const val MAX_CHUNK_M = 5_000.0
    const val BBOX_MARGIN_M = 40.0
    const val MAX_REQUESTS = 50
    const val MAX_ROUTE_M = MAX_CHUNK_M * MAX_REQUESTS
    private const val TIMEOUT_S = 60
    private const val EARTH_RADIUS_M = 6_371_000.0

    /** Bbox simple, conservée pour les appelants ; [buildAll] gère aussi l'antiméridien. */
    fun build(points: List<OsmPoint>): String = buildAll(points).single()

    /**
     * Une ou deux requêtes locales par tronçon. Les longitudes sont projetées sur un axe continu
     * autour du premier point : traverser 180° ne produit donc jamais une bbox quasi mondiale.
     * Une zone à cheval sur l'antiméridien est divisée en deux bbox bornées à ±180°, comptées
     * séparément dans [MAX_REQUESTS]. Aucun nom, source ou contenu GPX n'est transmis.
     */
    fun buildAll(points: List<OsmPoint>): List<String> {
        require(points.isNotEmpty()) { "Au moins un point est nécessaire" }
        require(points.all { OsmGeo.valid(it) }) { "Coordonnée géographique invalide" }
        val minLat = points.minOf { it.lat }
        val maxLat = points.maxOf { it.lat }
        val originLon = normalizeLongitude(points.first().lon)
        val continuous = points.map { point ->
            val delta = ((point.lon - originLon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
            originLon + delta
        }
        val minLon = continuous.min()
        val maxLon = continuous.max()
        val latMargin = Math.toDegrees(BBOX_MARGIN_M / EARTH_RADIUS_M)
        // La marge en longitude est calculée à la latitude la plus élevée de la bbox : conservative.
        val marginLat = maxOf(kotlin.math.abs(minLat), kotlin.math.abs(maxLat)).coerceAtMost(89.999999)
        val lonMargin = Math.toDegrees(BBOX_MARGIN_M /
            (EARTH_RADIUS_M * cos(Math.toRadians(marginLat))))
        val south = (minLat - latMargin).coerceAtLeast(-90.0)
        val north = (maxLat + latMargin).coerceAtMost(90.0)
        val west = minLon - lonMargin
        val east = maxLon + lonMargin
        val zones = if (west >= -180.0 && east <= 180.0) {
            listOf(west to east)
        } else {
            require(east - west < 360.0) { "Bounding box trop large pour être découpée localement" }
            // Intersection de [west,east] avec les deux périodes canoniques voisines. La largeur
            // étant inférieure à 360°, une zone ne peut produire que deux requêtes locales.
            val firstPeriod = Math.floor((west + 180.0) / 360.0).toInt()
            val lastPeriod = Math.floor((east + 180.0) / 360.0).toInt()
            require(lastPeriod - firstPeriod <= 1) { "Bounding box trop large pour être découpée localement" }
            (firstPeriod..lastPeriod).mapNotNull { period ->
                val periodWest = -180.0 + period * 360.0
                val periodEast = periodWest + 360.0
                val a = max(west, periodWest)
                val b = min(east, periodEast)
                if (b <= a) return@mapNotNull null
                val shift = period * 360.0
                // Dans le repère canonique, chaque intersection est déjà bornée à ±180°.
                (a - shift) to (b - shift)
            }
        }
        return zones.map { (zoneWest, zoneEast) ->
            require(zoneWest <= zoneEast) { "Bounding box longitude invalide" }
            String.format(Locale.US,
                "[out:json][timeout:%d];way[\"highway\"](%.6f,%.6f,%.6f,%.6f);out tags geom;\n",
                TIMEOUT_S, south, zoneWest, north, zoneEast)
        }
    }

    private fun normalizeLongitude(lon: Double): Double {
        val normalized = ((lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        // Conserver le représentant +180 pour un point isolé sur le méridien : sa marge doit
        // produire deux petites zones de part et d'autre, et non une zone de [-180,180].
        return if (normalized == -180.0 && lon > 0.0) 180.0 else normalized
    }

    /**
     * Découpe la longueur géographique, y compris les longs intervalles entre deux points GPX.
     * Les tronçons consécutifs partagent leur point de jonction : leurs bbox avec marge se
     * chevauchent donc et ne laissent aucun trou dans le couloir du tracé.
     */
    fun plan(lat: DoubleArray, lon: DoubleArray): List<String> {
        validate(lat, lon)
        if (lat.isEmpty()) return emptyList()
        var total = 0.0
        for (i in 1 until lat.size) {
            total += OsmGeo.distanceM(OsmPoint(lat[i - 1], lon[i - 1]), OsmPoint(lat[i], lon[i]))
            if (total > MAX_ROUTE_M) throw limitError()
        }
        val queries = ArrayList<String>()
        var chunk = arrayListOf(OsmPoint(lat[0], lon[0]))
        var chunkLength = 0.0
        fun emit() {
            queries += buildAll(chunk)
            if (queries.size > MAX_REQUESTS) throw limitError()
        }
        for (i in 1 until lat.size) {
            val a = OsmPoint(lat[i - 1], lon[i - 1])
            val b = OsmPoint(lat[i], lon[i])
            val length = OsmGeo.distanceM(a, b)
            if (length == 0.0) continue
            var consumed = 0.0
            while (consumed < length) {
                val step = min(MAX_CHUNK_M - chunkLength, length - consumed)
                val end = OsmGeo.interpolate(a, b, (consumed + step) / length)
                if (chunk.lastOrNull() != end) chunk += end
                chunkLength += step
                consumed += step
                if (chunkLength >= MAX_CHUNK_M) {
                    emit()
                    chunk = arrayListOf(end)
                    chunkLength = 0.0
                }
            }
        }
        // Un point unique ou un tracé de doublons reste couvert par une petite bbox. Le suivi de
        // chunkLength est indispensable : un dernier tronçon peut ne contenir que son point de
        // jonction après interpolation, tout en représentant une distance géographique non nulle.
        if (queries.isEmpty() || chunkLength > 0.0) emit()
        return queries
    }

    private fun validate(lat: DoubleArray, lon: DoubleArray) {
        if (lat.size != lon.size) throw OsmSurfacesException("Latitude et longitude doivent avoir la même taille.")
        for (i in lat.indices) {
            if (!OsmGeo.valid(OsmPoint(lat[i], lon[i]))) {
                throw OsmSurfacesException("Coordonnée géographique invalide au point $i.")
            }
        }
    }

    private fun limitError() = OsmSurfacesException(String.format(Locale.US,
        "Itinéraire trop long pour Overpass : maximum %.1f km (%d bounding boxes de %.1f km), pour ménager le service public.",
        MAX_ROUTE_M / 1000.0, MAX_REQUESTS, MAX_CHUNK_M / 1000.0))
}

/**
 * Rapprochement pur tracé/ways. La distance est calculée au segment projeté localement, jamais
 * seulement aux sommets. Une grille indexe les segments avec la tolérance pour éviter le produit
 * cartésien entre tous les échantillons et tous les ways.
 */
object OsmSurfaceMatcher {
    const val SAMPLE_STEP_M = 25.0
    const val DEFAULT_TOLERANCE_M = 30.0
    const val MAJORITY_THRESHOLD = 0.60
    private const val GRID_CELL_M = 128.0
    private const val EPSILON_M = 0.000001

    /**
     * Une valeur par point GPX. Pour i > 0, [match][i] est la catégorie de l'intervalle i-1 → i,
     * conformément au dessin qui colore cet intervalle avec colors[i]. La valeur [0] est celle du
     * way le plus proche du point initial (ou UNKNOWN). Le sens des points dans un way n'a aucune
     * importance ; l'inversion d'une Route utilise ensuite Surfaces.reversed avec ses coordonnées.
     */
    fun match(
        lat: DoubleArray, lon: DoubleArray, ways: List<OsmWay>,
        toleranceM: Double = DEFAULT_TOLERANCE_M,
    ): List<SurfaceKind> {
        validate(lat, lon, toleranceM)
        if (lat.isEmpty()) return emptyList()
        val index = SpatialIndex(OsmPoint(lat[0], lon[0]), ways, toleranceM)
        if (lat.size == 1) return listOf(index.nearest(OsmPoint(lat[0], lon[0])))
        val out = ArrayList<SurfaceKind>(lat.size)
        out += index.nearest(OsmPoint(lat[0], lon[0]))
        for (i in 1 until lat.size) {
            out += intervalKind(OsmPoint(lat[i - 1], lon[i - 1]), OsmPoint(lat[i], lon[i]), index)
        }
        return out
    }

    /** Une catégorie par intervalle, dans l'ordre du tracé ; liste vide pour moins de deux points. */
    fun matchIntervals(
        lat: DoubleArray, lon: DoubleArray, ways: List<OsmWay>,
        toleranceM: Double = DEFAULT_TOLERANCE_M,
    ): List<SurfaceKind> {
        validate(lat, lon, toleranceM)
        if (lat.size < 2) return emptyList()
        val index = SpatialIndex(OsmPoint(lat[0], lon[0]), ways, toleranceM)
        return (1 until lat.size).map { i ->
            intervalKind(OsmPoint(lat[i - 1], lon[i - 1]), OsmPoint(lat[i], lon[i]), index)
        }
    }

    /** Distance en mètres entre un point et le segment [a]-[b], dans une projection locale. */
    fun distanceToSegmentM(point: OsmPoint, a: OsmPoint, b: OsmPoint): Double {
        val origin = point
        val start = OsmGeo.toXY(origin, a)
        val end = OsmGeo.toXY(origin, b)
        val dx = end.first - start.first
        val dy = end.second - start.second
        val lengthSq = dx * dx + dy * dy
        if (lengthSq == 0.0) return hypot(start.first, start.second)
        val t = (-start.first * dx - start.second * dy) / lengthSq
        val clamped = t.coerceIn(0.0, 1.0)
        return hypot(start.first + clamped * dx, start.second + clamped * dy)
    }

    /**
     * Le milieu de chaque sous-intervalle de 25 m au maximum vote pour le way le plus proche, avec
     * le poids de la longueur de ce sous-intervalle. Utiliser les milieux évite qu'une limite de way
     * située exactement sur une extrémité GPX invalide artificiellement tout l'intervalle.
     * Une catégorie connue doit couvrir au moins 60 % de la longueur totale (les échantillons sans
     * correspondance comptent donc contre elle) ; sinon l'intervalle est UNKNOWN. À égalité ou sans
     * majorité claire, on ne devine pas. Le way le plus proche prime ; une égalité de distance entre
     * catégories différentes est UNKNOWN.
     */
    private fun intervalKind(a: OsmPoint, b: OsmPoint, index: SpatialIndex): SurfaceKind {
        val length = OsmGeo.distanceM(a, b)
        if (length <= EPSILON_M) return index.nearest(a)
        val steps = ceil(length / SAMPLE_STEP_M).toInt().coerceAtLeast(1)
        val votes = HashMap<SurfaceKind, Double>()
        var total = 0.0
        for (j in 0 until steps) {
            val start = OsmGeo.interpolate(a, b, j.toDouble() / steps)
            val end = OsmGeo.interpolate(a, b, (j + 1).toDouble() / steps)
            val weight = OsmGeo.distanceM(start, end)
            val middle = OsmGeo.interpolate(start, end, 0.5)
            val kind = index.nearest(middle)
            votes[kind] = (votes[kind] ?: 0.0) + weight
            total += weight
        }
        val best = votes.entries.filter { it.key != SurfaceKind.UNKNOWN }.maxByOrNull { it.value }
        return if (best != null && total > 0.0 && best.value + EPSILON_M >= total * MAJORITY_THRESHOLD) {
            best.key
        } else {
            SurfaceKind.UNKNOWN
        }
    }

    private fun validate(lat: DoubleArray, lon: DoubleArray, toleranceM: Double) {
        require(lat.size == lon.size) { "Latitude et longitude doivent avoir la même taille" }
        require(toleranceM.isFinite() && toleranceM > 0.0) { "Tolérance invalide" }
        for (i in lat.indices) require(OsmGeo.valid(OsmPoint(lat[i], lon[i]))) { "Coordonnée invalide au point $i" }
    }

    private class IndexedSegment(
        val kind: SurfaceKind,
        val ax: Double, val ay: Double,
        val dx: Double, val dy: Double,
        val lengthSq: Double,
    )

    private class SpatialIndex(origin: OsmPoint, ways: List<OsmWay>, private val toleranceM: Double) {
        private data class Cell(val x: Int, val y: Int)

        private val origin = origin
        private val cells = HashMap<Cell, MutableList<IndexedSegment>>()

        init {
            for (way in ways) {
                if (way.points.size < 2 || way.points.any { !OsmGeo.valid(it) }) continue
                val projected = way.points.map { OsmGeo.toXY(origin, it) }
                for (i in 0 until projected.size - 1) {
                    val a = projected[i]
                    val b = projected[i + 1]
                    val dx = b.first - a.first
                    val dy = b.second - a.second
                    val lengthSq = dx * dx + dy * dy
                    if (lengthSq == 0.0) continue
                    // Découper un segment droit en morceaux colinéaires ne change pas sa distance.
                    // Cela évite qu'un long way diagonal remplisse tout son rectangle de grille.
                    val pieces = ceil(sqrt(lengthSq) / (2 * GRID_CELL_M)).toInt().coerceAtLeast(1)
                    for (piece in 0 until pieces) {
                        val t0 = piece.toDouble() / pieces
                        val t1 = (piece + 1).toDouble() / pieces
                        val ax = a.first + dx * t0
                        val ay = a.second + dy * t0
                        val pieceDx = dx * (t1 - t0)
                        val pieceDy = dy * (t1 - t0)
                        insert(IndexedSegment(way.kind, ax, ay, pieceDx, pieceDy,
                            pieceDx * pieceDx + pieceDy * pieceDy))
                    }
                }
            }
        }

        fun nearest(point: OsmPoint): SurfaceKind {
            val xy = OsmGeo.toXY(origin, point)
            // Un segment peut être à cheval sur plusieurs cellules : on parcourt aussi les voisines.
            val radius = ceil(toleranceM / GRID_CELL_M).toInt()
            val cx = floor(xy.first / GRID_CELL_M).toInt()
            val cy = floor(xy.second / GRID_CELL_M).toInt()
            // Un ensemble évite d'examiner plusieurs fois un segment indexé dans des cellules voisines.
            val candidates = HashSet<IndexedSegment>()
            for (x in cx - radius..cx + radius) for (y in cy - radius..cy + radius) {
                cells[Cell(x, y)]?.let { candidates += it }
            }
            var bestDistance = Double.POSITIVE_INFINITY
            var bestKind = SurfaceKind.UNKNOWN
            var ambiguous = false
            for (segment in candidates) {
                val t = ((xy.first - segment.ax) * segment.dx + (xy.second - segment.ay) * segment.dy) /
                    segment.lengthSq
                val clamped = t.coerceIn(0.0, 1.0)
                val distance = hypot(xy.first - (segment.ax + clamped * segment.dx),
                    xy.second - (segment.ay + clamped * segment.dy))
                if (distance > toleranceM + EPSILON_M || distance > bestDistance + EPSILON_M) continue
                if (distance < bestDistance - EPSILON_M) {
                    bestDistance = distance
                    bestKind = segment.kind
                    ambiguous = false
                } else if (segment.kind != bestKind) {
                    ambiguous = true
                }
            }
            return if (bestDistance <= toleranceM + EPSILON_M && !ambiguous) bestKind else SurfaceKind.UNKNOWN
        }

        private fun insert(segment: IndexedSegment) {
            val bx = segment.ax + segment.dx
            val by = segment.ay + segment.dy
            val minX = floor((min(segment.ax, bx) - toleranceM) / GRID_CELL_M).toInt()
            val maxX = floor((max(segment.ax, bx) + toleranceM) / GRID_CELL_M).toInt()
            val minY = floor((min(segment.ay, by) - toleranceM) / GRID_CELL_M).toInt()
            val maxY = floor((max(segment.ay, by) + toleranceM) / GRID_CELL_M).toInt()
            for (x in minX..maxX) for (y in minY..maxY) {
                cells.getOrPut(Cell(x, y)) { ArrayList() } += segment
            }
        }
    }
}

/**
 * Recherche en ligne des revêtements OpenStreetMap, à appeler hors du fil principal.
 * [fetch] retourne exactement une valeur par point, y compris une liste tout UNKNOWN en cas de
 * succès sans correspondance. Toute erreur réseau/HTTP/JSON lève [OsmSurfacesException] : ne rien
 * sauvegarder dans ce cas. Ce service n'écrit aucun fichier ; après succès seulement, l'UI appelle
 * Routes.saveSurfaces(id, valeurs, SurfaceProviders.OPEN_STREET_MAP), y compris pour tout UNKNOWN.
 */
class OsmSurfaces(
    private val transport: OverpassTransport = HttpOverpassTransport(),
    private val endpoints: List<String> = DEFAULT_ENDPOINTS,
) {
    fun fetch(lat: DoubleArray, lon: DoubleArray): List<SurfaceKind> {
        val queries = OverpassQuery.plan(lat, lon)
        if (queries.isEmpty()) return emptyList()
        val ways = LinkedHashMap<Long, OsmWay>()
        for (query in queries) {
            for (way in fetchWays(query)) ways.putIfAbsent(way.id, way)
        }
        return OsmSurfaceMatcher.match(lat, lon, ways.values.toList())
    }

    /** Le second endpoint ne sert qu'après un échec réseau, HTTP ou JSON du premier. */
    private fun fetchWays(query: String): List<OsmWay> {
        require(endpoints.isNotEmpty()) { "Aucun endpoint Overpass configuré" }
        val errors = ArrayList<String>()
        for (endpoint in endpoints) {
            try {
                return parseWays(transport.post(endpoint, query))
            } catch (e: Exception) {
                errors += "$endpoint : ${e.message ?: e.javaClass.simpleName}"
            }
        }
        throw OsmSurfacesException("Overpass indisponible après ${endpoints.size} endpoint(s) : " +
            errors.joinToString(" ; "))
    }

    companion object {
        const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
        val DEFAULT_ENDPOINTS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
        )

        /** Parsing JSON pur et borné ; les ways incomplets sont ignorés, pas une JSON invalide. */
        fun parseWays(json: String): List<OsmWay> {
            if (json.length > MAX_RESPONSE_BYTES || json.toByteArray(Charsets.UTF_8).size > MAX_RESPONSE_BYTES) {
                throw OsmSurfacesException("Réponse Overpass trop volumineuse (maximum $MAX_RESPONSE_BYTES octets).")
            }
            val root = try {
                JsonParser(json).parse()
            } catch (e: OsmSurfacesException) {
                throw e
            } catch (e: Exception) {
                throw OsmSurfacesException("Réponse JSON Overpass invalide : ${e.message}", e)
            }
            val obj = root as? Map<*, *> ?: throw OsmSurfacesException("Réponse JSON Overpass inattendue : objet racine absent.")
            val remark = obj["remark"] as? String
            if (!remark.isNullOrBlank()) throw OsmSurfacesException("Overpass a renvoyé une erreur : ${remark.take(300)}")
            val elements = obj["elements"] as? List<*> ?: throw OsmSurfacesException(
                "Réponse JSON Overpass inattendue : tableau elements absent.")
            val ways = LinkedHashMap<Long, OsmWay>()
            for (item in elements) {
                val element = item as? Map<*, *> ?: continue
                if (element["type"] != "way") continue
                val id = longValue(element["id"]) ?: continue
                val geometry = element["geometry"] as? List<*> ?: continue
                val points = ArrayList<OsmPoint>(geometry.size)
                var valid = true
                for (entry in geometry) {
                    val point = entry as? Map<*, *>
                    val lat = point?.get("lat")?.let { doubleValue(it) }
                    val lon = point?.get("lon")?.let { doubleValue(it) }
                    if (lat == null || lon == null || !OsmGeo.valid(OsmPoint(lat, lon))) {
                        valid = false
                        break
                    }
                    points += OsmPoint(lat, lon)
                }
                if (!valid || points.size < 2) continue
                val tagMap = element["tags"] as? Map<*, *>
                val kind = SurfaceKind.fromOsm(
                    tagMap?.get("surface")?.toString(),
                    tagMap?.get("tracktype")?.toString(),
                    tagMap?.get("highway")?.toString())
                ways.putIfAbsent(id, OsmWay(id, kind, points))
            }
            return ways.values.toList()
        }

        private fun longValue(value: Any?): Long? = when (value) {
            is Number -> value.toLong()
            is String -> value.toLongOrNull()
            else -> null
        }

        private fun doubleValue(value: Any?): Double? = when (value) {
            is Number -> value.toDouble().takeIf { it.isFinite() }
            is String -> value.toDoubleOrNull()?.takeIf { it.isFinite() }
            else -> null
        }
    }
}

/** POST Overpass borné, avec User-Agent Spoor et au plus un essai par endpoint. */
class HttpOverpassTransport : OverpassTransport {
    override fun post(endpoint: String, query: String): String {
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            val body = ("data=" + URLEncoder.encode(query, Charsets.UTF_8.name())).toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.let { readAtMost(it, 4096) }.orEmpty()
                throw OsmSurfacesException("HTTP $code ${detail.take(300)}".trim())
            }
            val stream = connection.inputStream ?: throw OsmSurfacesException("Réponse HTTP $code sans contenu.")
            return readBounded(stream, OsmSurfaces.MAX_RESPONSE_BYTES)
        } catch (e: OsmSurfacesException) {
            throw e
        } catch (e: Exception) {
            throw OsmSurfacesException("Erreur réseau Overpass : ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            connection.disconnect()
        }
    }

    private fun readBounded(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) throw OsmSurfacesException("Réponse Overpass trop volumineuse (maximum $maxBytes octets).")
            out.write(buffer, 0, count)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun readAtMost(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        var total = 0
        while (total < maxBytes) {
            val count = stream.read(buffer, 0, min(buffer.size, maxBytes - total))
            if (count < 0) break
            out.write(buffer, 0, count)
            total += count
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 75_000
        private const val USER_AGENT = "Spoor/0.1 (Android; OpenStreetMap surfaces)"
    }
}

/** Petit lecteur JSON pur pour garder Overpass et ses tests hors d'org.json/Android. */
internal class JsonParser(private val text: String) {
    private var index = 0

    fun parse(): Any? {
        skipSpace()
        val value = readValue(0)
        skipSpace()
        if (index != text.length) fail("caractère inattendu")
        return value
    }

    private fun readValue(depth: Int): Any? {
        if (depth > 64) fail("profondeur excessive")
        if (index >= text.length) fail("valeur absente")
        return when (text[index]) {
            '{' -> readObject(depth + 1)
            '[' -> readArray(depth + 1)
            '"' -> readString()
            't' -> readLiteral("true", true)
            'f' -> readLiteral("false", false)
            'n' -> readLiteral("null", null)
            else -> readNumber()
        }
    }

    private fun readObject(depth: Int): Map<String, Any?> {
        index++
        val out = LinkedHashMap<String, Any?>()
        skipSpace()
        if (consume('}')) return out
        while (true) {
            skipSpace()
            if (index >= text.length || text[index] != '"') fail("clé d'objet attendue")
            val key = readString()
            skipSpace()
            expect(':')
            skipSpace()
            out[key] = readValue(depth)
            skipSpace()
            if (consume('}')) return out
            expect(',')
        }
    }

    private fun readArray(depth: Int): List<Any?> {
        index++
        val out = ArrayList<Any?>()
        skipSpace()
        if (consume(']')) return out
        while (true) {
            skipSpace()
            out += readValue(depth)
            skipSpace()
            if (consume(']')) return out
            expect(',')
        }
    }

    private fun readString(): String {
        expect('"')
        val out = StringBuilder()
        while (index < text.length) {
            val c = text[index++]
            when (c) {
                '"' -> return out.toString()
                '\\' -> {
                    if (index >= text.length) fail("échappement incomplet")
                    when (val escaped = text[index++]) {
                        '"', '\\', '/' -> out.append(escaped)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (index + 4 > text.length) fail("échappement unicode incomplet")
                            var value = 0
                            repeat(4) {
                                val digit = Character.digit(text[index++], 16)
                                if (digit < 0) fail("échappement unicode invalide")
                                value = value * 16 + digit
                            }
                            out.append(value.toChar())
                        }
                        else -> fail("échappement invalide")
                    }
                }
                else -> {
                    if (c < ' ') fail("caractère de contrôle dans une chaîne")
                    out.append(c)
                }
            }
        }
        fail("chaîne non terminée")
    }

    private fun readNumber(): Any {
        val start = index
        consume('-')
        if (consume('0')) {
            if (index < text.length && text[index].isDigit()) fail("zéro initial invalide")
        } else {
            readDigits(required = true)
        }
        var integral = true
        if (consume('.')) {
            integral = false
            readDigits(required = true)
        }
        if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
            integral = false
            index++
            if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
            readDigits(required = true)
        }
        if (start == index) fail("valeur attendue")
        val token = text.substring(start, index)
        val number = if (integral) token.toLongOrNull() else null
        if (integral && number != null) return number
        val double = token.toDoubleOrNull() ?: fail("nombre invalide")
        if (!double.isFinite()) fail("nombre non fini")
        return double
    }

    private fun readDigits(required: Boolean) {
        val start = index
        while (index < text.length && text[index].isDigit()) index++
        if (required && start == index) fail("chiffre attendu")
    }

    private fun <T> readLiteral(literal: String, value: T): T {
        if (!text.regionMatches(index, literal, 0, literal.length)) fail("littéral invalide")
        index += literal.length
        return value
    }

    private fun skipSpace() {
        while (index < text.length && text[index] in " \t\r\n") index++
    }

    private fun consume(c: Char): Boolean {
        if (index < text.length && text[index] == c) {
            index++
            return true
        }
        return false
    }

    private fun expect(c: Char) {
        if (!consume(c)) fail("'$c' attendu")
    }

    private fun fail(message: String): Nothing =
        throw OsmSurfacesException("Réponse JSON Overpass invalide à la position $index : $message.")
}
