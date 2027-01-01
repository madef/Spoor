package io.github.madef.spoor

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.ArrayDeque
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

/**
 * Échec réseau, HTTP ou JSON : l'appelant ne doit alors rien sauvegarder.
 * [statusCode] conserve le statut HTTP pour le diagnostic interne et le choix du message utilisateur.
 * [Kind] distingue les erreurs attendues des défauts de programmation. [OsmSurfaces.userMessage]
 * ne masque pas les exceptions hors de ce type ni les erreurs `OTHER` non identifiées.
 */
class OsmSurfacesException(
    message: String,
    cause: Throwable? = null,
    val statusCode: Int? = null,
    val kind: Kind = Kind.OTHER,
    val debugDetail: String? = null,
) : Exception(message, cause) {
    enum class Kind { NETWORK, HTTP, RATE_LIMIT, TOO_LONG, RESPONSE, INPUT, LOCAL, OTHER }
}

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
 * Requêtes Overpass `around` ciblées sur un couloir continu de [RADIUS_M] mètres le long du tracé,
 * et non sur de larges bounding boxes. Les sommets GPX sont d'abord simplifiés par Douglas–Peucker
 * avec une tolérance de [SIMPLIFY_TOLERANCE_M] = 2 m : les virages significatifs sont conservés,
 * tandis qu'un GPX dense ne fait pas exploser le nombre de points. Chaque segment simplifié est ensuite
 * interpolé avec des centres distants de [SAMPLE_STEP_M] = 75 m au maximum.
 *
 * Chaque segment simplifié reçoit ses deux extrémités et des centres distants de [SAMPLE_STEP_M] au
 * maximum, epsilon compris. Un point du tracé original est donc à au plus 2 m du tracé simplifié et à
 * au plus 37,51 m d'un centre : avec [EPSILON_M] = 0,01 m, la borne totale reste sous le rayon de 40 m.
 * Les cercles couvrent ainsi continûment le couloir, y compris dans les virages conservés. Le rayon
 * correspond aussi à la tolérance de 30 m du matcher plus 10 m de marge.
 *
 * Constantes exactes : rayon [RADIUS_M] = 40 m ; pas [SAMPLE_STEP_M] = 75 m ; simplification
 * [SIMPLIFY_TOLERANCE_M] = 2 m ; epsilon [EPSILON_M] = 0,01 m ; au plus [POINTS_PER_REQUEST] = 100
 * points par requête ; au plus [MAX_REQUESTS] = 40 requêtes PAR APPEL/SECTION ; distance maximale
 * [MAX_ROUTE_M] = 250 000 m par appel historique. Les grands itinéraires sont découpés en sections
 * d'environ 5 km par [OsmSurfaceSections] : chaque section a donc son propre plafond de 40 requêtes.
 * [MAX_TOTAL_ROUTE_M] = 2 000 km borne seulement les entrées absurdes du chargement séquentiel ;
 * ce n'est pas une promesse de réussite. Un GPX dense est simplifié avant interpolation. L'antiméridien
 * ne multiplie pas les requêtes car chaque longitude est normalisée dans [-180, 180]. La réponse reste
 * limitée à 8 MiB par requête.
 */
object OverpassQuery {
    const val RADIUS_M = 40
    const val SAMPLE_STEP_M = 75.0
    const val SIMPLIFY_TOLERANCE_M = 2.0
    const val EPSILON_M = 0.01
    const val POINTS_PER_REQUEST = 100
    const val MAX_REQUESTS = 40
    const val MAX_ROUTE_M = 250_000.0
    const val MAX_TOTAL_ROUTE_M = 2_000_000.0
    private const val TIMEOUT_S = 60

    /** Une requête pour un tracé court ; utiliser [buildAll] pour un tracé plus long. */
    fun build(points: List<OsmPoint>): String = buildAll(points).single()

    /**
     * Simplifie, échantillonne puis regroupe les points par [POINTS_PER_REQUEST]. Aucun nom, source ou
     * contenu GPX n'est transmis : seules des coordonnées et le filtre `highway` apparaissent.
     */
    fun buildAll(points: List<OsmPoint>): List<String> {
        require(points.isNotEmpty()) { "Au moins un point est nécessaire" }
        require(points.all { OsmGeo.valid(it) }) { "Coordonnée géographique invalide" }
        var total = 0.0
        for (i in 1 until points.size) {
            total += OsmGeo.distanceM(points[i - 1], points[i])
            // L'epsilon évite de refuser un tracé de exactement 250 km à cause du cumul haversine.
            if (total > MAX_ROUTE_M + EPSILON_M) throw limitError()
        }
        val queries = sample(points).chunked(POINTS_PER_REQUEST).map { chunk -> format(chunk) }
        if (queries.size > MAX_REQUESTS) throw limitError()
        return queries
    }

    /**
     * Simplifie la polyligne sans perdre un virage de plus de [SIMPLIFY_TOLERANCE_M], puis interpole
     * chaque segment avec ses extrémités et des parts de [SAMPLE_STEP_M] au maximum. Les points à moins
     * de [EPSILON_M] sont dédupliqués sans déplacer les centres ; les extrémités et les virages conservés
     * restent couverts à epsilon près.
     */
    fun sample(points: List<OsmPoint>): List<OsmPoint> {
        require(points.isNotEmpty()) { "Au moins un point est nécessaire" }
        require(points.all { OsmGeo.valid(it) }) { "Coordonnée géographique invalide" }
        if (points.size == 1) return listOf(points.first())
        val simplified = simplify(points)
        val sampled = arrayListOf<OsmPoint>()
        fun add(point: OsmPoint) {
            // Ne jamais déplacer un centre déjà émis : cela pourrait créer un intervalle trop long.
            if (sampled.isEmpty() || OsmGeo.distanceM(sampled.last(), point) > EPSILON_M) {
                sampled += point
            }
        }
        add(simplified.first())
        for (i in 1 until simplified.size) {
            val a = simplified[i - 1]
            val b = simplified[i]
            val length = OsmGeo.distanceM(a, b)
            if (length <= EPSILON_M) {
                add(b)
                continue
            }
            // L'epsilon absorbe les erreurs haversine sans produire un intervalle de 75 m + epsilon
            // suivi d'un second point presque identique à l'extrémité.
            val pieces = ceil((length - EPSILON_M) / SAMPLE_STEP_M).toInt().coerceAtLeast(1)
            for (piece in 1..pieces) {
                add(OsmGeo.interpolate(a, b, piece.toDouble() / pieces))
            }
            add(b)
        }
        return sampled
    }

    /** Douglas–Peucker itératif : les sommets qui dévient de plus de 2 m sont toujours conservés. */
    private fun simplify(points: List<OsmPoint>): List<OsmPoint> {
        if (points.size <= 2) return points
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.lastIndex] = true
        val stack = ArrayDeque<IntRange>()
        stack.addLast(0..points.lastIndex)
        while (stack.isNotEmpty()) {
            val range = stack.removeLast()
            val first = range.first
            val last = range.last
            if (last <= first + 1) continue
            val a = points[first]
            val b = points[last]
            var farthest = -1
            var maxDistance = SIMPLIFY_TOLERANCE_M + EPSILON_M
            for (i in first + 1 until last) {
                val distance = OsmSurfaceMatcher.distanceToSegmentM(points[i], a, b)
                if (distance > maxDistance) {
                    maxDistance = distance
                    farthest = i
                }
            }
            if (farthest >= 0) {
                keep[farthest] = true
                stack.addLast(first..farthest)
                stack.addLast(farthest..last)
            }
        }
        return points.filterIndexed { index, _ -> keep[index] }
    }

    private fun format(points: List<OsmPoint>): String {
        val coordinates = points.joinToString(",") { point ->
            String.format(Locale.US, "%.6f,%.6f", point.lat, normalizeLongitude(point.lon))
        }
        return String.format(Locale.US, "[out:json][timeout:%d];way(around:%d,%s)[\"highway\"];out tags geom;\n",
            TIMEOUT_S, RADIUS_M, coordinates)
    }

    private fun normalizeLongitude(lon: Double): Double {
        val normalized = ((lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        // +180 et -180 désignent le même méridien ; conserver le signe d'origine pour les tests et
        // les journaux ne change pas la zone `around`, qui reste locale dans les deux cas.
        return if (normalized == -180.0 && lon > 0.0) 180.0 else normalized
    }

    /** Plan borné pour tout le tracé ; la limite de distance est vérifiée avant tout appel réseau. */
    fun plan(lat: DoubleArray, lon: DoubleArray): List<String> {
        validate(lat, lon)
        if (lat.isEmpty()) return emptyList()
        return buildAll(List(lat.size) { i -> OsmPoint(lat[i], lon[i]) })
    }

    private fun validate(lat: DoubleArray, lon: DoubleArray) {
        if (lat.size != lon.size) throw OsmSurfacesException("Latitude et longitude doivent avoir la même taille.",
            kind = OsmSurfacesException.Kind.INPUT)
        for (i in lat.indices) {
            if (!OsmGeo.valid(OsmPoint(lat[i], lon[i]))) {
                throw OsmSurfacesException("Coordonnée géographique invalide au point $i.",
                    kind = OsmSurfacesException.Kind.INPUT)
            }
        }
    }

    private fun limitError() = OsmSurfacesException(String.format(Locale.US,
        "Itinéraire trop long pour Overpass : maximum %.1f km (%d requêtes de %d points espacés de %.1f m au maximum), pour ménager le service public.",
        MAX_ROUTE_M / 1000.0, MAX_REQUESTS, POINTS_PER_REQUEST, SAMPLE_STEP_M),
        kind = OsmSurfacesException.Kind.TOO_LONG)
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
 * Les appels sont espacés de [REQUEST_PAUSE_MS] millisecondes et toute saturation arrête immédiatement
 * le fetch, sans second endpoint ni morceau suivant.
 */
class OsmSurfaces(
    private val transport: OverpassTransport = HttpOverpassTransport(),
    private val endpoints: List<String> = DEFAULT_ENDPOINTS,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) {
    /** Résultat d'UNE section, avec ses valeurs replacées sur les indices globaux. */
    data class SectionResult(
        val section: OsmSurfaceSections.Section,
        val values: List<SurfaceKind>,
        val queryFrom: Int,
    )

    internal class RequestPacer(private val sleeper: (Long) -> Unit) {
        private var calls = 0

        fun beforeCall() {
            if (calls > 0) sleeper(REQUEST_PAUSE_MS)
            calls++
        }
    }

    /** API historique bornée à [OverpassQuery.MAX_ROUTE_M], conservée pour compatibilité et tests. */
    fun fetch(lat: DoubleArray, lon: DoubleArray): List<SurfaceKind> {
        require(endpoints.isNotEmpty()) { "Aucun endpoint Overpass configuré" }
        val queries = OverpassQuery.plan(lat, lon)
        if (queries.isEmpty()) return emptyList()
        val ways = LinkedHashMap<Long, OsmWay>()
        val pacer = RequestPacer(sleeper)
        for (query in queries) fetchWays(query, ways, pacer)
        return OsmSurfaceMatcher.match(lat, lon, ways.values.toList())
    }

    /**
     * Fetch d'UNE section seulement. Le plafond [OverpassQuery.MAX_REQUESTS] et la distance
     * [OverpassQuery.MAX_ROUTE_M] s'appliquent à cet appel, pas à tout le trajet. Les ways sont
     * dédupliqués entre les requêtes de cette section ; la saturation arrête immédiatement celle-ci.
     */
    fun fetchSection(
        lat: DoubleArray,
        lon: DoubleArray,
        section: OsmSurfaceSections.Section,
    ): SectionResult = fetchSectionInternal(lat, lon, section, null)

    internal fun fetchSectionInternal(
        lat: DoubleArray,
        lon: DoubleArray,
        section: OsmSurfaceSections.Section,
        pacer: RequestPacer?,
    ): SectionResult {
        require(endpoints.isNotEmpty()) { "Aucun endpoint Overpass configuré" }
        val (sectionLat, sectionLon) = OsmSurfaceSections.queryPoints(lat, lon, section)
        val queries = OverpassQuery.plan(sectionLat, sectionLon)
        val ways = LinkedHashMap<Long, OsmWay>()
        val calls = pacer ?: RequestPacer(sleeper)
        for (query in queries) fetchWays(query, ways, calls)
        return SectionResult(section,
            OsmSurfaceMatcher.match(sectionLat, sectionLon, ways.values.toList()), section.queryFrom)
    }

    /**
     * Charge les sections SÉQUENTIELLEMENT. Avant chaque section, [onProgress] reçoit son numéro
     * global et le nombre déjà terminé ; après chaque succès, [onSection] reçoit le résultat pur.
     * C'est l'appelant qui fusionne, persiste et met à jour l'écran. Une exception arrête la boucle :
     * aucune section suivante n'est demandée et les succès précédents restent chez l'appelant.
     * [shouldContinue] permet à l'UI d'annuler sans nouvelle requête.
     */
    fun fetchSections(
        lat: DoubleArray,
        lon: DoubleArray,
        sections: List<OsmSurfaceSections.Section>,
        shouldContinue: () -> Boolean = { true },
        onProgress: (section: OsmSurfaceSections.Section, done: Int) -> Unit = { _, _ -> },
        onSection: (SectionResult) -> Unit,
    ) {
        if (sections.isEmpty()) return
        if (cumDistance(lat, lon) > OverpassQuery.MAX_TOTAL_ROUTE_M + OverpassQuery.EPSILON_M) {
            throw OsmSurfacesException(
                "Itinéraire trop long pour un chargement par sections : maximum ${OverpassQuery.MAX_TOTAL_ROUTE_M / 1000.0} km.",
                kind = OsmSurfacesException.Kind.TOO_LONG)
        }
        val pacer = RequestPacer(sleeper)
        var done = 0
        for (section in sections) {
            if (!shouldContinue()) return
            onProgress(section, done)
            val result = fetchSectionInternal(lat, lon, section, pacer)
            // Même si l'écran se ferme pendant la requête, ce succès est livré pour être persisté ;
            // shouldContinue sera revérifié avant la section suivante.
            onSection(result)
            done++
        }
    }

    private fun fetchWays(query: String, ways: LinkedHashMap<Long, OsmWay>, pacer: RequestPacer) {
        var lastError: OsmSurfacesException? = null
        for (endpoint in endpoints.take(MAX_ENDPOINT_ATTEMPTS)) {
            pacer.beforeCall()
            try {
                val response = transport.post(endpoint, query)
                for (way in parseWays(response)) ways.putIfAbsent(way.id, way)
                lastError = null
                break
            } catch (e: OsmSurfacesException) {
                val error = classifyExpected(e) ?: throw e
                lastError = error
                if (isSaturation(error)) throw error
            } catch (e: IOException) {
                // Un transport injectable peut laisser passer l'exception Java d'origine.
                val error = OsmSurfacesException("Erreur réseau Overpass.", e,
                    kind = OsmSurfacesException.Kind.NETWORK, debugDetail = e.message)
                lastError = error
                if (isSaturation(error)) throw error
            }
        }
        if (lastError != null) throw lastError
    }

    private fun cumDistance(lat: DoubleArray, lon: DoubleArray): Double {
        if (lat.size != lon.size) throw OsmSurfacesException("Latitude et longitude doivent avoir la même taille.",
            kind = OsmSurfacesException.Kind.INPUT)
        var total = 0.0
        for (i in 1 until lat.size) total += OsmGeo.distanceM(
            OsmPoint(lat[i - 1], lon[i - 1]), OsmPoint(lat[i], lon[i]))
        return total
    }

    companion object {
        const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
        const val REQUEST_PAUSE_MS = 400L
        const val MAX_ENDPOINT_ATTEMPTS = 2
        private const val MAX_ERROR_PREVIEW_CHARS = 1000
        const val SATURATED_MESSAGE = "OpenStreetMap est saturé pour le moment. Réessaie dans quelques minutes."
        const val NETWORK_MESSAGE = "OpenStreetMap ne répond pas. Vérifie ta connexion puis réessaie."
        const val GENERIC_MESSAGE = "Le revêtement OpenStreetMap n'a pas pu être chargé. Réessaie plus tard."
        val DEFAULT_ENDPOINTS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
        )

        /**
         * Classe les anciennes erreurs Overpass dont le message identifie clairement une cause attendue.
         * Null signifie « erreur de programmation ou cause inconnue » : elle doit rester visible.
         */
        private fun classifyExpected(error: OsmSurfacesException): OsmSurfacesException? {
            if (error.kind != OsmSurfacesException.Kind.OTHER) return error
            val detail = error.message.orEmpty()
            val lower = detail.lowercase(Locale.FRANCE)
            val status = Regex("\\bHTTP\\s+(\\d{3})\\b", RegexOption.IGNORE_CASE)
                .find(detail)?.groupValues?.get(1)?.toIntOrNull() ?: error.statusCode
            val kind = when {
                status == 429 || status == 503 || hasSaturationWording(lower) ->
                    OsmSurfacesException.Kind.RATE_LIMIT
                status != null -> OsmSurfacesException.Kind.HTTP
                isNetworkWordings(lower) || error.cause is IOException ->
                    OsmSurfacesException.Kind.NETWORK
                else -> return null
            }
            return OsmSurfacesException(error.message ?: "Erreur Overpass.", error.cause,
                statusCode = status, kind = kind, debugDetail = error.debugDetail ?: detail)
        }

        private fun isNetworkWordings(lower: String): Boolean =
            "timeout" in lower || "timed out" in lower || "network" in lower || "réseau" in lower ||
                "connection" in lower || "connexion" in lower || "unknownhost" in lower || "dns" in lower

        /** Vrai pour les réponses qui demandent d'arrêter tout de suite, pas de tenter un autre serveur. */
        fun isSaturation(error: Throwable): Boolean {
            if (error is IOException) return hasSaturationWording(error.message.orEmpty())
            if (error !is OsmSurfacesException) return false
            if (error.kind == OsmSurfacesException.Kind.RATE_LIMIT) return true
            if (error.statusCode == 429 || error.statusCode == 503) return true
            val detail = listOfNotNull(error.message, error.debugDetail,
                error.cause?.message).joinToString(" ").lowercase(Locale.FRANCE)
            return hasSaturationWording(detail)
        }

        private fun hasSaturationWording(detail: String): Boolean {
            val normalized = detail.lowercase(Locale.FRANCE)
            return "rate limit" in normalized || "capacity" in normalized || "queue is full" in normalized
        }

        /**
         * Message court destiné à l'UI pour les erreurs réseau/HTTP/réponse attendues. Les erreurs
         * `OTHER` non identifiées et les exceptions non Overpass/IOException sont relancées : un défaut
         * de programmation ne doit pas être masqué par un message réseau générique.
         */
        fun userMessage(error: Throwable): String {
            if (error is IOException) {
                return if (isSaturation(error)) SATURATED_MESSAGE else NETWORK_MESSAGE
            }
            if (error !is OsmSurfacesException) throw error
            val expected = classifyExpected(error) ?: throw error
            return when {
                isSaturation(expected) -> SATURATED_MESSAGE
                expected.kind == OsmSurfacesException.Kind.TOO_LONG ||
                    expected.kind == OsmSurfacesException.Kind.INPUT ||
                    expected.kind == OsmSurfacesException.Kind.LOCAL -> expected.message ?: GENERIC_MESSAGE
                isNetwork(expected) -> NETWORK_MESSAGE
                else -> GENERIC_MESSAGE
            }
        }

        private fun isNetwork(error: OsmSurfacesException): Boolean {
            if (error.kind == OsmSurfacesException.Kind.NETWORK) return true
            var cause: Throwable? = error
            while (cause != null) {
                if (cause is SocketTimeoutException || cause is UnknownHostException || cause is IOException) return true
                cause = cause.cause
            }
            val detail = listOfNotNull(error.message, error.debugDetail).joinToString(" ").lowercase(Locale.FRANCE)
            return isNetworkWordings(detail)
        }

        /** Parsing JSON pur et borné ; les ways incomplets sont ignorés, pas une JSON invalide. */
        fun parseWays(json: String): List<OsmWay> {
            if (json.length > MAX_RESPONSE_BYTES || json.toByteArray(Charsets.UTF_8).size > MAX_RESPONSE_BYTES) {
                throw responseError("Réponse Overpass trop volumineuse (maximum $MAX_RESPONSE_BYTES octets).")
            }
            val root = try {
                JsonParser(json).parse()
            } catch (e: OsmSurfacesException) {
                val kind = if (hasSaturationWording(json)) {
                    OsmSurfacesException.Kind.RATE_LIMIT
                } else {
                    OsmSurfacesException.Kind.RESPONSE
                }
                throw OsmSurfacesException("Réponse Overpass invalide.", e,
                    kind = kind, debugDetail = json.take(MAX_ERROR_PREVIEW_CHARS))
            } catch (e: Exception) {
                throw responseError("Réponse JSON Overpass invalide.", e, e.message)
            }
            val obj = root as? Map<*, *> ?: throw responseError("Réponse JSON Overpass inattendue : objet racine absent.")
            val remark = obj["remark"] as? String
            if (!remark.isNullOrBlank()) {
                val detail = remark.take(300)
                val kind = if (hasSaturationWording(detail)) {
                    OsmSurfacesException.Kind.RATE_LIMIT
                } else {
                    OsmSurfacesException.Kind.RESPONSE
                }
                throw OsmSurfacesException("Overpass a renvoyé une erreur.", kind = kind, debugDetail = detail)
            }
            val elements = obj["elements"] as? List<*> ?: throw responseError(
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

        private fun responseError(message: String, cause: Throwable? = null, detail: String? = null) =
            OsmSurfacesException(message, cause, kind = OsmSurfacesException.Kind.RESPONSE, debugDetail = detail)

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
class HttpOverpassTransport(
    private val openConnection: (String) -> HttpURLConnection = { URL(it).openConnection() as HttpURLConnection },
) : OverpassTransport {
    override fun post(endpoint: String, query: String): String {
        val connection = openConnection(endpoint)
        var code: Int? = null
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
            code = connection.responseCode
            if (code !in 200..299) {
                // Le statut est déjà connu : une panne de lecture du debug ne doit jamais le faire perdre.
                val detail = try {
                    connection.errorStream?.let { readAtMost(it, MAX_ERROR_DETAIL_BYTES) }.orEmpty()
                } catch (_: IOException) {
                    ""
                }
                val kind = if (code == 429 || code == 503 || OsmSurfaces.isSaturation(
                        OsmSurfacesException("HTTP $code", debugDetail = detail))) {
                    OsmSurfacesException.Kind.RATE_LIMIT
                } else {
                    OsmSurfacesException.Kind.HTTP
                }
                throw OsmSurfacesException("Overpass a répondu HTTP $code.", statusCode = code,
                    kind = kind, debugDetail = detail.take(MAX_ERROR_DETAIL_CHARS))
            }
            val stream = connection.inputStream ?: throw OsmSurfacesException(
                "Réponse HTTP $code sans contenu.", statusCode = code,
                kind = OsmSurfacesException.Kind.RESPONSE)
            return readBounded(stream, OsmSurfaces.MAX_RESPONSE_BYTES)
        } catch (e: OsmSurfacesException) {
            throw e
        } catch (e: IOException) {
            // Si le statut a été lu, le conserver même si une autre lecture réseau échoue ensuite.
            val status = code
            if (status == 429 || status == 503) {
                throw OsmSurfacesException("Overpass a répondu HTTP $status.", e,
                    statusCode = status, kind = OsmSurfacesException.Kind.RATE_LIMIT,
                    debugDetail = e.message)
            }
            throw OsmSurfacesException("Erreur réseau Overpass.",
                e, statusCode = status, kind = OsmSurfacesException.Kind.NETWORK,
                debugDetail = e.javaClass.simpleName + ": " + (e.message ?: ""))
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
            if (total > maxBytes) throw OsmSurfacesException(
                "Réponse Overpass trop volumineuse (maximum $maxBytes octets).",
                kind = OsmSurfacesException.Kind.RESPONSE)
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
        private const val MAX_ERROR_DETAIL_BYTES = 4096
        private const val MAX_ERROR_DETAIL_CHARS = 1000
        private const val USER_AGENT = "Spoor/0.1 (Android; https://github.com/madef/Spoor; OpenStreetMap surfaces)"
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
