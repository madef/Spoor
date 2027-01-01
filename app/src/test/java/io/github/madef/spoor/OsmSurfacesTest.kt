package io.github.madef.spoor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.cos

class OsmSurfacesTest {
    private val lat0 = 45.0
    private val lon0 = 6.0

    @Test
    fun requeteOverpassEstUnAroundDeQuaranteMetresAvecSeulementHighway() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            val query = OverpassQuery.build(listOf(OsmPoint(45.123456, 6.654321)))
            assertEquals("[out:json][timeout:60];way(around:40,45.123456,6.654321)[\"highway\"];out tags geom;\n", query)
            assertFalse(query.contains("45,123456"))
            assertFalse(query.contains("Secret"))
            assertFalse(query.contains("<gpx"))
            assertFalse(query.contains("trkpt"))
            assertFalse(query.contains("name"))
            assertFalse(query.contains("source"))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun antimeridienResteLocalAvecDesLongitudesNormaliseesSansDoublerLesRequetes() {
        val points = listOf(OsmPoint(lat0, 179.9999), OsmPoint(lat0, -179.9999))
        val queries = OverpassQuery.buildAll(points)
        assertEquals(1, queries.size)
        val coordinates = aroundPoints(queries.single())
        assertEquals(179.9999, coordinates.first().lon, 0.0000001)
        assertEquals(-179.9999, coordinates.last().lon, 0.0000001)
        assertTrue(coordinates.all { it.lon >= -180.0 && it.lon <= 180.0 })
        assertTrue(coordinates.zipWithNext().all { (a, b) ->
            OsmGeo.distanceM(a, b) <= OverpassQuery.SAMPLE_STEP_M + OverpassQuery.EPSILON_M
        })
        assertEquals(queries, OverpassQuery.plan(
            doubleArrayOf(lat0, lat0), doubleArrayOf(179.9999, -179.9999)))
        val dateline = aroundPoints(OverpassQuery.build(listOf(OsmPoint(lat0, 180.0))))
        assertEquals(180.0, dateline.single().lon, 0.0)
        val negativeDateline = aroundPoints(OverpassQuery.build(listOf(OsmPoint(lat0, -180.0))))
        assertEquals(-180.0, negativeDateline.single().lon, 0.0)
    }

    @Test
    fun antimeridienSurUnLongTraceNeChangePasLeNombreDeRequetes() {
        val (lat, lon) = eastLine(200_000.0)
        val shifted = DoubleArray(lon.size) { normalizeTestLongitude(179.0 + lon[it] - lon0) }
        val queries = OverpassQuery.plan(lat, shifted)
        assertEquals(OverpassQuery.plan(lat, lon).size, queries.size)
        assertTrue(queries.flatMap { aroundPoints(it) }.all { it.lon >= -180.0 && it.lon <= 180.0 })
        assertTrue(queries.flatMap { aroundPoints(it) }.any { it.lon < -179.0 })
        assertTrue(queries.flatMap { aroundPoints(it) }.any { it.lon > 179.0 })
    }

    @Test
    fun doublonsEtPetitsDeplacementSontDedupliquesSansPerdreLaFin() {
        val end = east(OverpassQuery.EPSILON_M / 2)
        val samples = OverpassQuery.sample(listOf(
            OsmPoint(lat0, lon0), OsmPoint(lat0, lon0), end, end))
        assertEquals(1, samples.size)
        assertEquals(0.0, OsmGeo.distanceM(samples.single(), OsmPoint(lat0, lon0)), OverpassQuery.EPSILON_M)
        val route = listOf(OsmPoint(lat0, lon0), OsmPoint(lat0, lon0), east(100.0), east(100.0))
        val sampled = OverpassQuery.sample(route)
        assertEquals(east(100.0), sampled.last())
        assertTrue(sampled.zipWithNext().all { (a, b) ->
            OsmGeo.distanceM(a, b) <= OverpassQuery.SAMPLE_STEP_M + OverpassQuery.EPSILON_M
        })
    }

    @Test
    fun pointsSontRegroupesParCentEtRequetesBornes() {
        val (lat, lon) = eastLine(12_000.0)
        val queries = OverpassQuery.plan(lat, lon)
        assertEquals(2, queries.size)
        assertEquals(161, queries.sumOf { aroundPoints(it).size }) // 0, 75, … 12 000 m.
        queries.forEach { query ->
            assertEquals(1, Regex("way\\(around:").findAll(query).count())
            assertTrue(query.contains(")[\"highway\"];out tags geom;"))
            assertTrue(aroundPoints(query).size <= OverpassQuery.POINTS_PER_REQUEST)
        }
        val densePoints = List(OverpassQuery.POINTS_PER_REQUEST * 2 + 1) { i ->
            OsmPoint(lat0, lon0 + metersToLon(i * 1.0))
        }
        // La simplification et le rééchantillonnage bornent un GPX dense.
        val denseChunks = OverpassQuery.buildAll(densePoints)
        assertEquals(1, denseChunks.size)
        assertTrue(aroundPoints(denseChunks.single()).size <= OverpassQuery.POINTS_PER_REQUEST)
        val spaced = List(OverpassQuery.POINTS_PER_REQUEST * 2 + 1) { i ->
            OsmPoint(lat0, lon0 + metersToLon(i * OverpassQuery.SAMPLE_STEP_M))
        }
        val chunks = OverpassQuery.buildAll(spaced)
        assertEquals(3, chunks.size)
        assertEquals(listOf(100, 100, 1), chunks.map { aroundPoints(it).size })
    }

    @Test
    fun longIntervalleEstEchantillonneEtLeCouloirConserveSesExtremites() {
        val samples = OverpassQuery.sample(listOf(OsmPoint(lat0, lon0), east(1_000.0)))
        assertEquals(15, samples.size)
        assertEquals(OsmPoint(lat0, lon0), samples.first())
        assertEquals(east(1_000.0), samples.last())
        for (i in 1 until samples.size) {
            val distance = OsmGeo.distanceM(samples[i - 1], samples[i])
            assertTrue("intervalle de $distance m", distance <= OverpassQuery.SAMPLE_STEP_M + OverpassQuery.EPSILON_M)
        }
        // Le couloir est échantillonné le long du segment, pas seulement à ses deux sommets GPX.
        for (distance in listOf(0.0, 75.0, 150.0, 500.0, 999.0, 1_000.0)) {
            val point = east(distance)
            assertTrue(samples.any { OsmGeo.distanceM(point, it) <= OverpassQuery.RADIUS_M })
        }
        val dense = OverpassQuery.sample(List(101) { i -> east(i * 10.0) })
        assertEquals(15, dense.size) // Un GPX dense ne multiplie pas les cercles.
        val again = OverpassQuery.sample(dense)
        assertEquals(dense.size, again.size)
        for (i in dense.indices) {
            assertEquals(dense[i].lat, again[i].lat, 0.000000001)
            assertEquals(dense[i].lon, again[i].lon, 0.000000001)
        }
        assertEquals(emptyList<String>(), OverpassQuery.plan(doubleArrayOf(), doubleArrayOf()))
        assertEquals(1, OverpassQuery.plan(
            doubleArrayOf(lat0, lat0, lat0), doubleArrayOf(lon0, lon0, lon0)).size)
        assertEquals(1, OverpassQuery.plan(doubleArrayOf(lat0), doubleArrayOf(lon0)).size)
        val tinyLat = doubleArrayOf(lat0, lat0)
        val tinyLon = doubleArrayOf(lon0, lon0 + 0.000000000001)
        assertEquals(1, aroundPoints(OverpassQuery.plan(tinyLat, tinyLon).single()).size)
    }

    @Test
    fun couvertureGeometriqueContinueSurLigneDroiteEtDansUnVirage() {
        val routes = listOf(
            listOf(OsmPoint(lat0, lon0), east(2_000.0)),
            listOf(
                OsmPoint(lat0, lon0),
                east(500.0),
                north(500.0, east(500.0)),
                north(500.0, east(1_500.0)),
            ),
        )
        for (route in routes) {
            val samples = OverpassQuery.sample(route)
            assertTrue(route.all { original ->
                samples.any { OsmGeo.distanceM(original, it) <= OverpassQuery.SIMPLIFY_TOLERANCE_M + OverpassQuery.EPSILON_M }
            })
            for (i in 1 until route.size) {
                val a = route[i - 1]
                val b = route[i]
                val length = OsmGeo.distanceM(a, b)
                val pieces = (length * 4).toInt().coerceAtLeast(1)
                for (piece in 0..pieces) {
                    val point = OsmGeo.interpolate(a, b, piece.toDouble() / pieces)
                    val nearest = samples.minOf { OsmGeo.distanceM(point, it) }
                    assertTrue("point hors couloir, distance=$nearest", nearest <= OverpassQuery.RADIUS_M)
                }
            }
        }
    }

    @Test
    fun couvertureResteBornesSurPlusieursViragesDeterministes() {
        val route = arrayListOf(OsmPoint(lat0, lon0))
        var current = route.first()
        val random = java.util.Random(4)
        var heading = random.nextDouble() * 2 * Math.PI
        repeat(40) {
            heading += random.nextDouble() * 3.0 - 1.5
            val distance = 0.1 + random.nextDouble() * 199.9
            current = OsmPoint(
                current.lat + metersToLat(distance * kotlin.math.cos(heading)),
                current.lon + metersToLon(distance * kotlin.math.sin(heading)))
            route += current
        }
        val samples = OverpassQuery.sample(route)
        for (i in 1 until route.size) {
            val a = route[i - 1]
            val b = route[i]
            val pieces = (OsmGeo.distanceM(a, b) * 2).toInt().coerceAtLeast(1)
            for (piece in 0..pieces) {
                val point = OsmGeo.interpolate(a, b, piece.toDouble() / pieces)
                val nearest = samples.minOf { OsmGeo.distanceM(point, it) }
                assertTrue("distance=$nearest", nearest <= OverpassQuery.RADIUS_M)
            }
        }
    }

    @Test
    fun limitesNumeriquesOntUneEpsilonEtDedupliquentLesExtremites() {
        val exact = OsmGeo.distanceM(OsmPoint(lat0, lon0), east(OverpassQuery.SAMPLE_STEP_M))
        assertTrue(kotlin.math.abs(exact - OverpassQuery.SAMPLE_STEP_M) < 0.001)
        val exactSamples = OverpassQuery.sample(listOf(OsmPoint(lat0, lon0), east(OverpassQuery.SAMPLE_STEP_M)))
        assertEquals(2, exactSamples.size)
        val justAbove = OverpassQuery.sample(listOf(OsmPoint(lat0, lon0),
            east(OverpassQuery.SAMPLE_STEP_M + OverpassQuery.EPSILON_M / 2)))
        assertEquals(2, justAbove.size) // Pas de second point presque identique à l'extrémité.
        val clearlyAbove = OverpassQuery.sample(listOf(OsmPoint(lat0, lon0),
            east(OverpassQuery.SAMPLE_STEP_M + 2 * OverpassQuery.EPSILON_M)))
        assertEquals(3, clearlyAbove.size)
        val nearDuplicate = east(OverpassQuery.EPSILON_M / 2)
        assertEquals(1, OverpassQuery.sample(listOf(OsmPoint(lat0, lon0), nearDuplicate)).size)
    }

    @Test
    fun limite250KmAccepteExactEtRefuseReellementAuDela() {
        // Un tracé dense dont la somme haversine dépasse la limite de quelques micro-mètres reste accepté.
        val (denseLat, denseLon) = eastLine(OverpassQuery.MAX_ROUTE_M, step = 1.0)
        OverpassQuery.plan(denseLat, denseLon)
        val below = listOf(OsmPoint(lat0, lon0), east(OverpassQuery.MAX_ROUTE_M - 100.0))
        OverpassQuery.buildAll(below)
        val above = listOf(OsmPoint(lat0, lon0), east(OverpassQuery.MAX_ROUTE_M + 100.0))
        assertTrue(OsmGeo.distanceM(above[0], above[1]) > OverpassQuery.MAX_ROUTE_M + OverpassQuery.EPSILON_M)
        try {
            OverpassQuery.buildAll(above)
            fail("Un tracé réellement au-delà de la limite doit être refusé")
        } catch (expected: OsmSurfacesException) {
            assertEquals(OsmSurfacesException.Kind.TOO_LONG, expected.kind)
        }
    }

    @Test
    fun traceDenseDe250KmResteDansLePlafondDeRequetes() {
        val (lat, lon) = eastLine(OverpassQuery.MAX_ROUTE_M, step = 1.0)
        val queries = OverpassQuery.plan(lat, lon)
        assertEquals(34, queries.size)
        assertEquals(3_335, queries.sumOf { aroundPoints(it).size })
        assertTrue(queries.all { aroundPoints(it).size <= OverpassQuery.POINTS_PER_REQUEST })
    }

    @Test
    fun traceDe250KmEstAccepteAvecRequetesBornes() {
        val (lat200, lon200) = eastLine(200_000.0)
        assertEquals(27, OverpassQuery.plan(lat200, lon200).size)
        val (lat, lon) = eastLine(OverpassQuery.MAX_ROUTE_M)
        val queries = OverpassQuery.plan(lat, lon)
        assertEquals(34, queries.size)
        assertTrue(queries.size <= OverpassQuery.MAX_REQUESTS)
        assertEquals(40, OverpassQuery.MAX_REQUESTS)
        assertEquals(250_000.0, OverpassQuery.MAX_ROUTE_M, 0.0)
        assertTrue(queries.all { aroundPoints(it).size <= OverpassQuery.POINTS_PER_REQUEST })
        assertEquals(3_335, queries.sumOf { aroundPoints(it).size })
        assertEquals(100, aroundPoints(queries.first()).size)
        assertEquals(35, aroundPoints(queries.last()).size)
        assertTrue(queries.maxOf { it.length } < 2_500)
    }

    @Test
    fun traceAuDelaDe250KmEstRefuseAvantToutAppelReseau() {
        val (lat, lon) = eastLine(OverpassQuery.MAX_ROUTE_M)
        val extendedLat = lat + lat0
        val extendedLon = lon + (lon.last() + metersToLon(100.0))
        var calls = 0
        val service = OsmSurfaces(OverpassTransport { _, _ -> calls++; "" }, sleeper = { })
        try {
            service.fetch(extendedLat, extendedLon)
            fail("La limite doit être refusée")
        } catch (e: OsmSurfacesException) {
            assertTrue(e.message, e.message!!.contains("trop long"))
            assertTrue(e.message, e.message!!.contains("250.0 km"))
            assertTrue(e.message, e.message!!.contains(OverpassQuery.MAX_REQUESTS.toString()))
        }
        assertEquals(0, calls)
    }

    @Test
    fun buildAllRefuseAussiUnTraceTropLongAvantReseau() {
        // La conversion de longitude du test est approximative : +100 m donne bien > 250 km en haversine.
        val points = listOf(OsmPoint(lat0, lon0), east(OverpassQuery.MAX_ROUTE_M + 100.0))
        assertTrue(OsmGeo.distanceM(points[0], points[1]) > OverpassQuery.MAX_ROUTE_M)
        try {
            OverpassQuery.buildAll(points)
            fail("La limite doit aussi s'appliquer à buildAll")
        } catch (expected: OsmSurfacesException) {
            assertEquals(OsmSurfacesException.Kind.TOO_LONG, expected.kind)
            assertTrue(expected.message!!.contains("250.0 km"))
        }
    }

    @Test
    fun requeteRefuseUneListeVideEtCoordonneesInvalides() {
        try {
            OverpassQuery.build(emptyList())
            fail("Une requête doit contenir au moins un point")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("Au moins un point"))
        }
        try {
            OverpassQuery.plan(doubleArrayOf(lat0, 91.0), doubleArrayOf(lon0, lon0))
            fail("La latitude doit être valide")
        } catch (expected: OsmSurfacesException) {
            assertTrue(expected.message!!.contains("invalide"))
        }
        try {
            OverpassQuery.plan(doubleArrayOf(lat0), doubleArrayOf())
            fail("Les tableaux doivent avoir la même taille")
        } catch (expected: OsmSurfacesException) {
            assertTrue(expected.message!!.contains("même taille"))
        }
    }

    @Test
    fun parsingLitGeometryTagsEtDedupliqueLesWays() {
        val json = """{"elements":[
            {"type":"way","id":1,"tags":{"highway":"residential","surface":"asphalt"},
             "geometry":[{"lat":45.0,"lon":6.0},{"lat":45.0,"lon":6.001}]},
            {"type":"way","id":"2","tags":{"highway":"track","tracktype":"grade2"},
             "geometry":[{"lat":"45.001","lon":"6.0"},{"lat":"45.001","lon":"6.001"}]},
            {"type":"way","id":3,"tags":{"highway":"primary","tracktype":"grade1"},
             "geometry":[{"lat":45.002,"lon":6.0},{"lat":45.002,"lon":6.001}]},
            {"type":"way","id":4,"tags":{"highway":"track","tracktype":"grade1","surface":"sand"},
             "geometry":[{"lat":45.003,"lon":6.0},{"lat":45.003,"lon":6.001}]},
            {"type":"way","id":1,"tags":{"surface":"gravel"},
             "geometry":[{"lat":45.0,"lon":6.0},{"lat":45.0,"lon":6.001}]},
            {"type":"node","id":9,"lat":45.0,"lon":6.0},
            {"type":"way","id":10,"tags":{"surface":"dirt"},"geometry":[{"lat":45.0}]}
        ]}"""
        val ways = OsmSurfaces.parseWays(json)
        assertEquals(4, ways.size)
        assertEquals(SurfaceKind.ASPHALT, ways[0].kind) // Le doublon ultérieur ne remplace pas le premier.
        assertEquals(1L, ways[0].id)
        assertEquals(2, ways[0].points.size)
        assertEquals(SurfaceKind.COMPACTED, ways[1].kind)
        assertEquals(SurfaceKind.UNKNOWN, ways[2].kind) // highway + tracktype ne suffisent pas hors track.
        assertEquals(SurfaceKind.SAND, ways[3].kind) // surface explicite prioritaire sur tracktype.
    }

    @Test
    fun parsingNeDeduitPasAsphalteDuSeulHighway() {
        val ways = OsmSurfaces.parseWays(wayJson(8, "primary", null, null,
            listOf(OsmPoint(lat0, lon0), east(100.0))))
        assertEquals(SurfaceKind.UNKNOWN, ways.single().kind)
    }

    @Test
    fun parsingSignaleJsonInvalideReponseInattendueEtRemarque() {
        assertOsmError("pas du json")
        assertOsmError("{}")
        assertOsmError("""{"remark":"runtime error","elements":[]}""")
        assertOsmError(" ".repeat(OsmSurfaces.MAX_RESPONSE_BYTES + 1))
    }

    @Test
    fun distanceEstCelleDuSegmentPasSeulementDeSesSommets() {
        val a = OsmPoint(lat0, lon0)
        val b = east(100.0)
        val middle = OsmPoint(lat0 + metersToLat(10.0), lon0 + metersToLon(50.0))
        val distance = OsmSurfaceMatcher.distanceToSegmentM(middle, a, b)
        assertEquals(10.0, distance, 0.05)
        assertTrue(distance < OsmGeo.distanceM(middle, a) / 2)
        val beyond = OsmPoint(lat0, lon0 + metersToLon(130.0))
        assertEquals(30.0, OsmSurfaceMatcher.distanceToSegmentM(beyond, a, b), 0.05)
    }

    @Test
    fun toleranceAccepteePuisRefusee() {
        val way = OsmWay(1, SurfaceKind.ASPHALT, listOf(west(50.0), east(50.0)))
        assertEquals(SurfaceKind.ASPHALT, matchSingle(north(29.0), listOf(way)))
        assertEquals(SurfaceKind.UNKNOWN, matchSingle(north(31.0), listOf(way)))
    }

    @Test
    fun wayLePlusProchePrimeEtEgaliteEntreCategoriesResteInconnue() {
        val asphalt = OsmWay(1, SurfaceKind.ASPHALT, listOf(west(50.0), east(50.0)))
        val gravel = OsmWay(2, SurfaceKind.GRAVEL,
            listOf(north(20.0, west(50.0)), north(20.0, east(50.0))))
        assertEquals(SurfaceKind.ASPHALT, matchSingle(north(5.0), listOf(gravel, asphalt)))
        assertEquals(SurfaceKind.UNKNOWN, matchSingle(north(10.0), listOf(gravel, asphalt)))
    }

    @Test
    fun grilleFonctionneAuxLimitesNegativesEtPositives() {
        val way = OsmWay(1, SurfaceKind.DIRT, listOf(
            OsmPoint(lat0, lon0 + metersToLon(-500.0)),
            OsmPoint(lat0, lon0 + metersToLon(500.0))))
        for (x in listOf(-128.0, 0.0, 128.0)) {
            val point = OsmPoint(lat0 + metersToLat(20.0), lon0 + metersToLon(x))
            assertEquals("x=$x", SurfaceKind.DIRT, matchSingle(point, listOf(way)))
        }
    }

    @Test
    fun tresLongSegmentDecoupeDansLaGrilleSansChangerLaDistance() {
        val diagonal = OsmWay(1, SurfaceKind.GRAVEL,
            listOf(OsmPoint(0.0, 0.0), OsmPoint(4.0, 4.0)))
        assertEquals(SurfaceKind.GRAVEL, matchSingle(OsmPoint(2.0001, 2.0), listOf(diagonal)))
    }

    @Test
    fun intervalleSansCorrespondanceEstInconnuEtTailleExacte() {
        val (lat, lon) = eastLine(100.0, step = 10.0)
        val distant = OsmWay(1, SurfaceKind.ASPHALT,
            listOf(north(100.0, west(50.0)), north(100.0, east(150.0))))
        val result = OsmSurfaceMatcher.match(lat, lon, listOf(distant))
        assertEquals(lat.size, result.size)
        assertTrue(result.all { it == SurfaceKind.UNKNOWN })
        assertEquals(emptyList<SurfaceKind>(), OsmSurfaceMatcher.match(doubleArrayOf(), doubleArrayOf(), emptyList()))
        assertEquals(1, OsmSurfaceMatcher.match(doubleArrayOf(lat0), doubleArrayOf(lon0), emptyList()).size)
    }

    @Test
    fun intervalleMixteSansMajoriteClaireEstInconnu() {
        val (lat, lon) = eastLine(100.0)
        val ways = listOf(
            OsmWay(1, SurfaceKind.ASPHALT, listOf(OsmPoint(lat0, lon0), east(50.0))),
            OsmWay(2, SurfaceKind.GRAVEL, listOf(east(50.0), east(100.0))),
        )
            assertEquals(listOf(SurfaceKind.UNKNOWN),
                OsmSurfaceMatcher.matchIntervals(lat, lon, ways))
    }

    @Test
    fun intervalleMixteAvecMajoriteClaireGardeLaCategorieDominante() {
        val (lat, lon) = eastLine(100.0)
        val ways = listOf(
            OsmWay(1, SurfaceKind.ASPHALT, listOf(OsmPoint(lat0, lon0), east(80.0))),
            OsmWay(2, SurfaceKind.GRAVEL, listOf(east(80.0), east(100.0))),
        )
        assertEquals(listOf(SurfaceKind.ASPHALT), OsmSurfaceMatcher.matchIntervals(lat, lon, ways))
    }

    @Test
    fun longIntervalleDetecteLesChangementsInterieursEtLeFonctionneDansLesDeuxSens() {
        val lat = doubleArrayOf(lat0, lat0, lat0, lat0)
        val lon = doubleArrayOf(lon0, lon0 + metersToLon(25.0),
            lon0 + metersToLon(75.0), lon0 + metersToLon(100.0))
        val ways = listOf(
            OsmWay(1, SurfaceKind.ASPHALT, listOf(OsmPoint(lat0, lon0), east(50.0))),
            OsmWay(2, SurfaceKind.GRAVEL, listOf(east(50.0), east(100.0))),
        )
        val forward = OsmSurfaceMatcher.matchIntervals(lat, lon, ways)
        val backward = OsmSurfaceMatcher.matchIntervals(lat.reversedArray(), lon.reversedArray(), ways)
        assertEquals(listOf(SurfaceKind.ASPHALT, SurfaceKind.UNKNOWN, SurfaceKind.GRAVEL), forward)
        assertEquals(forward, backward.asReversed())
        val perPoint = OsmSurfaceMatcher.match(lat, lon, ways)
        assertEquals(lat.size, perPoint.size)
        assertEquals(listOf(SurfaceKind.ASPHALT) + forward, perPoint)
    }

    @Test
    fun sensDesPointsDuWayNeChangePasLeMatching() {
        val (lat, lon) = eastLine(100.0, step = 25.0)
        val forwardWay = OsmWay(1, SurfaceKind.ASPHALT, listOf(west(50.0), east(150.0)))
        val backwardWay = forwardWay.copy(points = forwardWay.points.asReversed())
        assertEquals(OsmSurfaceMatcher.match(lat, lon, listOf(forwardWay)),
            OsmSurfaceMatcher.match(lat, lon, listOf(backwardWay)))
    }

    @Test
    fun limiteDeWaySurUnPointGpxNeInvalidePasLesIntervallesCourts() {
        val lat = doubleArrayOf(lat0, lat0, lat0)
        val lon = doubleArrayOf(lon0, lon0 + metersToLon(50.0), lon0 + metersToLon(100.0))
        val ways = listOf(
            OsmWay(1, SurfaceKind.ASPHALT, listOf(OsmPoint(lat0, lon0), east(50.0))),
            OsmWay(2, SurfaceKind.GRAVEL, listOf(east(50.0), east(100.0))),
        )
        assertEquals(listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL),
            OsmSurfaceMatcher.matchIntervals(lat, lon, ways))
        assertEquals(listOf(SurfaceKind.GRAVEL, SurfaceKind.ASPHALT),
            OsmSurfaceMatcher.matchIntervals(lat.reversedArray(), lon.reversedArray(), ways))
    }

    @Test
    fun valeursParPointCorrespondentAuxIntervallesColores() {
        val lat = doubleArrayOf(lat0, lat0, lat0)
        val lon = doubleArrayOf(lon0, lon0 + metersToLon(50.0), lon0 + metersToLon(100.0))
        val ways = listOf(
            OsmWay(1, SurfaceKind.ASPHALT, listOf(OsmPoint(lat0, lon0), east(50.0))),
            OsmWay(2, SurfaceKind.GRAVEL, listOf(east(50.0), east(100.0))),
        )
        val result = OsmSurfaceMatcher.match(lat, lon, ways)
        assertEquals(lat.size, result.size)
        assertEquals(SurfaceKind.ASPHALT, result[1]) // Intervalle 0 → 1, dessiné avec colors[1].
        assertEquals(SurfaceKind.GRAVEL, result[2]) // Intervalle 1 → 2, dessiné avec colors[2].
        assertEquals(result.drop(1), OsmSurfaceMatcher.matchIntervals(lat, lon, ways))
    }

    @Test
    fun inversionOsmConserveLesCouleursDesIntervallesGeographiques() {
        val lat = doubleArrayOf(lat0, lat0, lat0, lat0)
        val lon = doubleArrayOf(lon0, lon0 + metersToLon(25.0),
            lon0 + metersToLon(50.0), lon0 + metersToLon(75.0))
        val ways = listOf(
            OsmWay(1, SurfaceKind.ASPHALT, listOf(west(10.0), east(25.0))),
            OsmWay(2, SurfaceKind.GRAVEL, listOf(east(25.0), east(50.0))),
            OsmWay(3, SurfaceKind.DIRT, listOf(east(50.0), east(100.0))),
        )
        val forward = OsmSurfaceMatcher.match(lat, lon, ways)
        val backward = Surfaces.reversed(forward)
        assertEquals(forward.drop(1), backward.drop(1).asReversed())
        assertNotEquals(forward.asReversed(), backward)
        assertEquals(forward, OsmSurfaceMatcher.match(lat, lon, ways))
    }

    @Test
    fun fetchSansCorrespondanceRetourneToutInconnuPourSauvegardeUlterieure() {
        val (lat, lon) = eastLine(100.0, step = 20.0)
        val service = OsmSurfaces(OverpassTransport { _, _ -> """{"elements":[]}""" },
            endpoints = listOf("https://example.test/overpass"), sleeper = { })
        val result = service.fetch(lat, lon)
        assertEquals(lat.size, result.size)
        assertTrue(result.all { it == SurfaceKind.UNKNOWN })
    }

    @Test
    fun fetchVideNeFaitAucunAppelNiPause() {
        var calls = 0
        val pauses = ArrayList<Long>()
        val service = OsmSurfaces(OverpassTransport { _, _ -> calls++; "" }, sleeper = { pauses += it })
        assertEquals(emptyList<SurfaceKind>(), service.fetch(doubleArrayOf(), doubleArrayOf()))
        assertEquals(0, calls)
        assertEquals(emptyList<Long>(), pauses)
    }

    @Test
    fun secondEndpointNEstPasContacteApresUnSucces() {
        val calls = ArrayList<String>()
        val service = OsmSurfaces(OverpassTransport { endpoint, _ ->
            calls += endpoint
            """{"elements":[]}"""
        }, endpoints = listOf("https://first.test", "https://second.test"), sleeper = { })
        service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
        assertEquals(listOf("https://first.test"), calls)
    }

    @Test
    fun pauseInjecteeEntreLesAppelsEtJamaisAvantLePremier() {
        val events = ArrayList<String>()
        val (lat, lon) = eastLine(13_000.0)
        val queryCount = OverpassQuery.plan(lat, lon).size
        assertTrue(queryCount > 1)
        val service = OsmSurfaces(OverpassTransport { _, _ ->
            events += "appel"
            """{"elements":[]}"""
        }, endpoints = listOf("https://example.test"), sleeper = { events += "pause:$it" })
        service.fetch(lat, lon)
        val expected = ArrayList<String>()
        repeat(queryCount) {
            if (expected.isNotEmpty()) expected += "pause:${OsmSurfaces.REQUEST_PAUSE_MS}"
            expected += "appel"
        }
        assertEquals(expected, events)
        assertEquals(400L, OsmSurfaces.REQUEST_PAUSE_MS)
    }

    @Test
    fun secondEndpointSeulementApresEchecOrdinaireEtSansRetryInfini() {
        val calls = ArrayList<String>()
        val pauses = ArrayList<Long>()
        val service = OsmSurfaces(OverpassTransport { endpoint, _ ->
            calls += endpoint
            if (calls.size == 1) throw OsmSurfacesException("réseau coupé",
                kind = OsmSurfacesException.Kind.NETWORK)
            wayJson(1, "residential", "asphalt", null, listOf(west(50.0), east(50.0)))
        }, endpoints = listOf("https://first.test", "https://second.test", "https://third.test"),
            sleeper = { pauses += it })
        val result = service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
        assertEquals(listOf(SurfaceKind.ASPHALT), result)
        assertEquals(listOf("https://first.test", "https://second.test"), calls)
        assertEquals(listOf(OsmSurfaces.REQUEST_PAUSE_MS), pauses)
    }

    @Test
    fun erreurReseauOrdinaireEssaieLeSecondEndpointPuisEchoueSansTroisieme() {
        val calls = ArrayList<String>()
        val service = OsmSurfaces(OverpassTransport { endpoint, _ ->
            calls += endpoint
            throw OsmSurfacesException("réseau coupé", kind = OsmSurfacesException.Kind.NETWORK)
        }, endpoints = listOf("https://first.test", "https://second.test", "https://third.test"), sleeper = { })
        try {
            service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
            fail("L'erreur doit être propagée")
        } catch (e: OsmSurfacesException) {
            assertEquals(OsmSurfacesException.Kind.NETWORK, e.kind)
            assertEquals("réseau coupé", e.message)
        }
        assertEquals(listOf("https://first.test", "https://second.test"), calls)
    }

    @Test
    fun anciennesErreursReseauEtHttpSontClassifieesSansMasquerUnBug() {
        val legacyNetwork = OsmSurfacesException("réseau coupé")
        val calls = ArrayList<String>()
        val service = OsmSurfaces(OverpassTransport { endpoint, _ ->
            calls += endpoint
            if (calls.size == 1) throw legacyNetwork
            """{"elements":[]}"""
        }, endpoints = listOf("https://first.test", "https://second.test"), sleeper = { })
        service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
        assertEquals(listOf("https://first.test", "https://second.test"), calls)
        assertEquals(OsmSurfaces.NETWORK_MESSAGE, OsmSurfaces.userMessage(legacyNetwork))

        val legacy429 = OsmSurfacesException("HTTP 429 # 429 Too Many Requests")
        assertEquals(OsmSurfaces.SATURATED_MESSAGE, OsmSurfaces.userMessage(legacy429))
        var saturationCalls = 0
        val saturated = OsmSurfaces(OverpassTransport { _, _ ->
            saturationCalls++
            throw legacy429
        }, endpoints = listOf("https://first.test", "https://second.test"), sleeper = { })
        try {
            saturated.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
            fail("Le 429 historique doit arrêter le fetch")
        } catch (expected: OsmSurfacesException) {
            assertEquals(429, expected.statusCode)
        }
        assertEquals(1, saturationCalls)
    }

    @Test
    fun IOExceptionDuTransportResteUneErreurReseauAvecFallbackUnique() {
        val calls = ArrayList<String>()
        val service = OsmSurfaces(OverpassTransport { endpoint, _ ->
            calls += endpoint
            if (calls.size == 1) throw java.io.IOException("connexion réinitialisée")
            """{"elements":[]}"""
        }, endpoints = listOf("https://first.test", "https://second.test"), sleeper = { })
        assertEquals(1, service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0)).size)
        assertEquals(listOf("https://first.test", "https://second.test"), calls)
    }

    @Test
    fun IOExceptionCapacityDuTransportArreteSansFallback() {
        var calls = 0
        val service = OsmSurfaces(OverpassTransport { _, _ ->
            calls++
            throw java.io.IOException("This Overpass API server is currently at capacity")
        }, endpoints = listOf("https://first.test", "https://second.test"), sleeper = { })
        try {
            service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
            fail("La saturation doit être propagée")
        } catch (expected: OsmSurfacesException) {
            assertEquals(OsmSurfaces.SATURATED_MESSAGE, OsmSurfaces.userMessage(expected))
        }
        assertEquals(1, calls)
    }

    @Test
    fun http429RestesRateLimitMemeSiLectureDuCorpsEchoueSansFallback() {
        for (status in listOf(429, 503)) {
            val connection = FakeHttpConnection(status, failErrorStream = true)
            val transport = HttpOverpassTransport { connection }
            val calls = ArrayList<String>()
            val service = OsmSurfaces(OverpassTransport { endpoint, query ->
                calls += endpoint
                transport.post(endpoint, query)
            }, endpoints = listOf("https://first.test", "https://second.test"), sleeper = { })
            try {
                service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
                fail("La saturation doit être propagée")
            } catch (expected: OsmSurfacesException) {
                assertEquals(status, expected.statusCode)
                assertEquals(OsmSurfacesException.Kind.RATE_LIMIT, expected.kind)
                assertEquals(OsmSurfaces.SATURATED_MESSAGE, OsmSurfaces.userMessage(expected))
            }
            assertEquals(listOf("https://first.test"), calls)
            assertTrue(connection.disconnected)
        }
    }

    @Test
    fun saturation429ArreteImmediatementSansSecondEndpointNiMorceauSuivant() {
        val calls = ArrayList<String>()
        val pauses = ArrayList<Long>()
        val (lat, lon) = eastLine(25_000.0)
        assertTrue(OverpassQuery.plan(lat, lon).size > 3) // Le 429 au 3e : aucun 4e appel ne suit.
        val service = OsmSurfaces(OverpassTransport { endpoint, _ ->
            calls += endpoint
            if (calls.size <= 2) return@OverpassTransport """{"elements":[]}"""
            throw OsmSurfacesException("HTTP 429", statusCode = 429,
                kind = OsmSurfacesException.Kind.RATE_LIMIT, debugDetail = "Too Many Requests")
        }, endpoints = listOf("https://first.test", "https://second.test"), sleeper = { pauses += it })
        try {
            service.fetch(lat, lon)
            fail("La saturation doit être propagée")
        } catch (e: OsmSurfacesException) {
            assertEquals(429, e.statusCode)
            assertEquals(OsmSurfaces.SATURATED_MESSAGE, OsmSurfaces.userMessage(e))
        }
        assertEquals(List(3) { "https://first.test" }, calls)
        assertEquals(List(2) { OsmSurfaces.REQUEST_PAUSE_MS }, pauses)
    }

    @Test
    fun saturation503EtMessageCapacityArretentAussiLeFetch() {
        for (error in listOf(
            OsmSurfacesException("HTTP 503", statusCode = 503, kind = OsmSurfacesException.Kind.HTTP),
            OsmSurfacesException("erreur", kind = OsmSurfacesException.Kind.RESPONSE,
                debugDetail = "This Overpass API server is currently at capacity"),
            OsmSurfacesException("erreur", kind = OsmSurfacesException.Kind.RESPONSE,
                debugDetail = "rate limit reached"),
            OsmSurfacesException("erreur", kind = OsmSurfacesException.Kind.RESPONSE,
                debugDetail = "queue is full"),
            OsmSurfacesException("erreur", java.io.IOException("server at capacity"),
                kind = OsmSurfacesException.Kind.NETWORK),
        )) {
            var calls = 0
            val service = OsmSurfaces(OverpassTransport { _, _ ->
                calls++
                throw error
            }, endpoints = listOf("https://first.test", "https://second.test"), sleeper = { })
            try {
                service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
                fail("La saturation doit être propagée")
            } catch (expected: OsmSurfacesException) {
                assertEquals(OsmSurfaces.SATURATED_MESSAGE, OsmSurfaces.userMessage(expected))
            }
            assertEquals(1, calls)
        }
    }

    @Test
    fun waysIdentiquesEntreMorceauxSontDedupliquesParIdentifiant() {
        val (lat, lon) = eastLine(13_000.0)
        val queryCount = OverpassQuery.plan(lat, lon).size
        assertTrue(queryCount > 1)
        var calls = 0
        val service = OsmSurfaces(OverpassTransport { _, _ ->
            calls++
            val kind = if (calls == 1) "asphalt" else "gravel"
            wayJson(7, "residential", kind, null, listOf(OsmPoint(lat0, lon0), east(13_000.0)))
        }, endpoints = listOf("https://example.test"), sleeper = { })
        val result = service.fetch(lat, lon)
        assertEquals(queryCount, calls)
        assertEquals(lat.size, result.size)
        assertTrue(result.all { it == SurfaceKind.ASPHALT })
    }

    @Test
    fun fetchNeTransmetNiNomNiContenuGpx() {
        val queries = ArrayList<String>()
        val service = OsmSurfaces(OverpassTransport { _, query ->
            queries += query
            """{"elements":[]}"""
        }, endpoints = listOf("https://example.test"), sleeper = { })
        service.fetch(doubleArrayOf(lat0, lat0), doubleArrayOf(lon0, lon0 + 0.0001))
        assertEquals(1, queries.size)
        val query = queries.single()
        assertFalse(query.contains("Mon itinéraire secret"))
        assertFalse(query.contains("Strava"))
        assertFalse(query.contains("Komoot"))
        assertFalse(query.contains("<trkpt"))
        assertTrue(Regex("around:40,[-0-9.]+,[-0-9.]+").containsMatchIn(query))
    }

    @Test
    fun messagesFrancaisCourtsPourSaturationTimeoutEtAutreErreur() {
        val saturated = OsmSurfacesException("HTTP 429", statusCode = 429,
            kind = OsmSurfacesException.Kind.RATE_LIMIT, debugDetail = "<html>Too Many Requests</html>")
        assertEquals(OsmSurfaces.SATURATED_MESSAGE, OsmSurfaces.userMessage(saturated))
        val timeout = OsmSurfacesException("Erreur réseau Overpass.",
            java.net.SocketTimeoutException("timeout"), kind = OsmSurfacesException.Kind.NETWORK)
        assertEquals(OsmSurfaces.NETWORK_MESSAGE, OsmSurfaces.userMessage(timeout))
        assertEquals(OsmSurfaces.NETWORK_MESSAGE,
            OsmSurfaces.userMessage(java.net.SocketTimeoutException("timeout")))
        val other = OsmSurfacesException("HTTP 500", statusCode = 500,
            kind = OsmSurfacesException.Kind.HTTP, debugDetail = "https://secret.test <html>English dump</html>")
        val generic = OsmSurfaces.userMessage(other)
        assertEquals(OsmSurfaces.GENERIC_MESSAGE, generic)
        for (message in listOf(OsmSurfaces.userMessage(saturated), OsmSurfaces.userMessage(timeout), generic)) {
            assertTrue(message.length < 120)
            assertFalse(message.contains("http", ignoreCase = true))
            assertFalse(message.contains("<html"))
            assertFalse(message.contains("Overpass"))
            assertFalse(message.contains("HTTP"))
        }
    }

    @Test
    fun remarqueCapacityDuServeurDevientLeMessageCourtSansDump() {
        val error = try {
            OsmSurfaces.parseWays("""{"remark":"This Overpass API server is currently at capacity... ## What to","elements":[]}""")
            fail("La remarque doit être refusée")
            null
        } catch (expected: OsmSurfacesException) {
            expected
        }!!
        assertEquals(OsmSurfacesException.Kind.RATE_LIMIT, error.kind)
        assertEquals(OsmSurfaces.SATURATED_MESSAGE, OsmSurfaces.userMessage(error))
        assertFalse(error.message!!.contains("capacity"))
        assertTrue(error.debugDetail!!.contains("capacity"))
    }

    @Test
    fun corpsHtmlCapacityHorsJsonEstAussiReconnuCommeSaturation() {
        val html = "<html><body>This Overpass API server is currently at capacity... ## What to</body></html>"
        val error = try {
            OsmSurfaces.parseWays(html)
            fail("Le HTML doit être refusé")
            null
        } catch (expected: OsmSurfacesException) {
            expected
        }!!
        assertEquals(OsmSurfacesException.Kind.RATE_LIMIT, error.kind)
        assertEquals(OsmSurfaces.SATURATED_MESSAGE, OsmSurfaces.userMessage(error))
        assertFalse(error.message!!.contains("<html"))
        assertTrue(error.debugDetail!!.contains("capacity"))
    }

    @Test
    fun messageDeLaCaptureEstRemplaceParLeTexteCourtFrancais() {
        val capture = "Revêtement indisponible : Overpass indisponible après 2 endpoint(s) : " +
            "https://overpass-api.de/api/interpreter : HTTP 429 # 429 Too Many Requests " +
            "This Overpass API server is currently at capacity... ## What to"
        val error = OsmSurfacesException(capture, statusCode = 429,
            kind = OsmSurfacesException.Kind.RATE_LIMIT, debugDetail = capture)
        val message = OsmSurfaces.userMessage(error)
        assertEquals("OpenStreetMap est saturé pour le moment. Réessaie dans quelques minutes.", message)
        assertFalse(message.contains("endpoint"))
        assertFalse(message.contains("429"))
        assertFalse(message.contains("capacity"))
        assertFalse(message.contains("What to"))
        assertFalse(message.contains("https://"))
    }

    @Test
    fun messageTropLongResteClairEtErreurProgrammationNestPasMasquee() {
        val tooLong = OsmSurfacesException("Itinéraire trop long : maximum 250.0 km.",
            kind = OsmSurfacesException.Kind.TOO_LONG)
        assertEquals(tooLong.message, OsmSurfaces.userMessage(tooLong))
        val local = OsmSurfacesException("sauvegarde locale impossible",
            kind = OsmSurfacesException.Kind.LOCAL)
        assertEquals(local.message, OsmSurfaces.userMessage(local))
        val generic = OsmSurfacesException("erreur technique inattendue",
            kind = OsmSurfacesException.Kind.RESPONSE)
        assertEquals(OsmSurfaces.GENERIC_MESSAGE, OsmSurfaces.userMessage(generic))
        val bug = IllegalStateException("index invalide")
        try {
            OsmSurfaces.userMessage(bug)
            fail("Une erreur de programmation doit être relancée")
        } catch (expected: IllegalStateException) {
            assertEquals(bug, expected)
        }
        val untyped = OsmSurfacesException("bug interne")
        try {
            OsmSurfaces.userMessage(untyped)
            fail("Une erreur Overpass non classée ne doit pas être masquée")
        } catch (expected: OsmSurfacesException) {
            assertEquals(untyped, expected)
        }
    }

    @Test
    fun grandTraceEstChargeSectionParSectionAvecValeursAuxIndicesGlobaux() {
        val (lat, lon) = eastLine(12_000.0, step = 1_000.0)
        val cum = DoubleArray(lat.size) { index -> index * 1_000.0 }
        val sections = OsmSurfaceSections.all(lat, lon, cum)
        assertTrue(sections.size >= 3)
        val calls = ArrayList<String>()
        val pauses = ArrayList<Long>()
        val service = OsmSurfaces(OverpassTransport { _, query ->
            val points = aroundPoints(query)
            calls += "${points.first().lon}:${points.last().lon}"
            // Un way unique couvre toute la réponse : le matcher doit retrouver la catégorie locale.
            wayJson(1, "residential", "asphalt", null,
                listOf(points.first(), points.last()))
        }, endpoints = listOf("https://example.test"), sleeper = { pauses += it })
        val results = ArrayList<OsmSurfaces.SectionResult>()
        service.fetchSections(lat, lon, sections) { results += it }

        assertEquals(sections.map { it.number }, results.map { it.section.number })
        assertEquals(sections.size, results.size)
        for (result in results) {
            val section = result.section
            assertEquals(section.queryTo - section.queryFrom + 1, result.values.size)
            assertEquals(section.queryFrom, result.queryFrom)
            assertTrue(result.values.all { it == SurfaceKind.ASPHALT })
        }
        // Les requêtes around:40 sont inchangées et les pauses restent globales, entre sections aussi.
        assertTrue(calls.isNotEmpty())
        assertEquals(calls.size - 1, pauses.size)
        assertTrue(pauses.all { it == OsmSurfaces.REQUEST_PAUSE_MS })
        val assembled = OsmSurfaceSectionAccumulator(lat.size)
        results.forEach { assembled.merge(it) }
        assertTrue(assembled.snapshot().known.all { it })
        assertTrue(assembled.snapshot().surfaces.all { it == SurfaceKind.ASPHALT })
    }

    @Test
    fun saturationApresUneSectionArreteLaBoucleSansEffacerLeSuccesPrecedent() {
        val (lat, lon) = eastLine(12_000.0, step = 1_000.0)
        val cum = DoubleArray(lat.size) { index -> index * 1_000.0 }
        val sections = OsmSurfaceSections.all(lat, lon, cum)
        assertTrue(sections.size >= 3)
        var calls = 0
        val service = OsmSurfaces(OverpassTransport { _, query ->
            calls++
            val points = aroundPoints(query)
            if (calls == 1) {
                wayJson(1, "residential", "asphalt", null, listOf(points.first(), points.last()))
            } else {
                throw OsmSurfacesException("HTTP 429", statusCode = 429,
                    kind = OsmSurfacesException.Kind.RATE_LIMIT)
            }
        }, endpoints = listOf("https://first.test", "https://second.test"), sleeper = { })
        val results = ArrayList<OsmSurfaces.SectionResult>()
        try {
            service.fetchSections(lat, lon, sections) { results += it }
            fail("La saturation doit arrêter le chargement")
        } catch (expected: OsmSurfacesException) {
            assertEquals(OsmSurfacesException.Kind.RATE_LIMIT, expected.kind)
        }
        // La première section tient en une requête ; l'échec suivant ne déclenche ni fallback ni section 3.
        assertEquals(2, calls)
        assertEquals(listOf(sections.first().number), results.map { it.section.number })
        val retained = OsmSurfaceSectionAccumulator(lat.size)
        results.forEach { retained.merge(it) }
        assertTrue(retained.snapshot().known.any { it })
        assertFalse(retained.snapshot().complete)
        val missing = OsmSurfaceSections.plan(lat, lon, cum, retained.snapshot().known, complete = false)
        assertEquals(sections.drop(1), missing) // La reprise ne redemande pas la section sauvegardée.
    }

    @Test
    fun limiteDeQuaranteRequetesSAppliqueParSectionPasAuTrajetEntier() {
        // 4 499 segments d'environ 51 m, avec des zigzags de 10 m conservés par Douglas–Peucker :
        // plus de 4 000 échantillons, mais moins de 250 km de distance géographique réelle.
        val points = List(4_500) { index ->
            OsmPoint(lat0 + metersToLat(if (index % 2 == 0) -10.0 else 10.0),
                lon0 + metersToLon(index * 50.0))
        }
        val lat = points.map { it.lat }.toDoubleArray()
        val lon = points.map { it.lon }.toDoubleArray()
        val cum = DoubleArray(lat.size)
        for (i in 1 until lat.size) {
            cum[i] = cum[i - 1] + OsmGeo.distanceM(points[i - 1], points[i])
        }
        assertTrue(cum.last() < OverpassQuery.MAX_ROUTE_M)
        val sampleCount = OverpassQuery.sample(points).size
        assertTrue("échantillons=$sampleCount", sampleCount > OverpassQuery.MAX_REQUESTS * OverpassQuery.POINTS_PER_REQUEST)

        // Un appel unique sur ce tracé reste refusé avant tout réseau par son propre plafond.
        val wholeSection = OsmSurfaceSections.Section(1, 1, 0, lat.lastIndex,
            0.0, cum.last(), 0, lat.lastIndex)
        var singleCalls = 0
        val single = OsmSurfaces(OverpassTransport { _, _ ->
            singleCalls++; """{"elements":[]}"""
        }, sleeper = { })
        try {
            single.fetchSection(lat, lon, wholeSection)
            fail("Le plafond de l'appel unique doit être appliqué avant le réseau")
        } catch (expected: OsmSurfacesException) {
            assertEquals(OsmSurfacesException.Kind.TOO_LONG, expected.kind)
        }
        assertEquals(0, singleCalls)

        // Le même trajet est accepte par sections : chaque appel respecte 40 requetes, sans plafond global.
        val sections = OsmSurfaceSections.all(lat, lon, cum)
        assertTrue(sections.size > 1)
        var calls = 0
        val callbacks = ArrayList<Int>()
        val segmented = OsmSurfaces(OverpassTransport { _, _ ->
            calls++; """{"elements":[]}"""
        }, endpoints = listOf("https://example.test"), sleeper = { })
        segmented.fetchSections(lat, lon, sections) { callbacks += it.section.number }
        assertEquals(sections.map { it.number }, callbacks)
        assertTrue(calls > OverpassQuery.MAX_REQUESTS)
        val queriesPerSection = sections.map { section ->
            val (sectionLat, sectionLon) = OsmSurfaceSections.queryPoints(lat, lon, section)
            OverpassQuery.plan(sectionLat, sectionLon).size
        }
        assertEquals(queriesPerSection.sum(), calls)
        assertTrue(queriesPerSection.all { it <= OverpassQuery.MAX_REQUESTS })
        assertEquals(40, OverpassQuery.MAX_REQUESTS)
        assertEquals(250_000.0, OverpassQuery.MAX_ROUTE_M, 0.0)
        assertEquals(2_000_000.0, OverpassQuery.MAX_TOTAL_ROUTE_M, 0.0)
    }

    @Test
    fun progressionAvantChaqueSectionGardeLesNumerosGlobauxLorsDuneReprise() {
        val (lat, lon) = eastLine(15_000.0, step = 1_000.0)
        val cum = DoubleArray(lat.size) { index -> index * 1_000.0 }
        val all = OsmSurfaceSections.all(lat, lon, cum)
        val missing = listOf(all[0], all[2])
        val service = OsmSurfaces(OverpassTransport { _, query ->
            val points = aroundPoints(query)
            wayJson(1, "residential", "asphalt", null, listOf(points.first(), points.last()))
        }, endpoints = listOf("https://example.test"), sleeper = { })
        val events = ArrayList<Pair<Int, Int>>()
        service.fetchSections(lat, lon, missing, onProgress = { section, done ->
            events += section.number to done
        }) { }
        assertEquals(listOf(all[0].number to 0, all[2].number to 1), events)
        assertEquals("Revêtement : section ${all[2].number}/${all.size} · 33 %",
            SurfaceProgressText.section(SurfaceProgress(1, all.size, true,
                currentSection = events.last().first)))
    }

    @Test
    fun annulationEntreDeuxSectionsNeFaitAucunAppelSupplementaire() {
        val (lat, lon) = eastLine(12_000.0, step = 1_000.0)
        val cum = DoubleArray(lat.size) { index -> index * 1_000.0 }
        val sections = OsmSurfaceSections.all(lat, lon, cum)
        var calls = 0
        var callbacks = 0
        val service = OsmSurfaces(OverpassTransport { _, query ->
            calls++
            val points = aroundPoints(query)
            wayJson(1, "residential", "asphalt", null, listOf(points.first(), points.last()))
        }, endpoints = listOf("https://example.test"), sleeper = { })
        service.fetchSections(lat, lon, sections, shouldContinue = { callbacks == 0 }) {
            callbacks++
        }
        assertEquals(1, callbacks)
        val firstQueries = OverpassQuery.plan(
            lat.copyOfRange(sections.first().queryFrom, sections.first().queryTo + 1),
            lon.copyOfRange(sections.first().queryFrom, sections.first().queryTo + 1)).size
        assertEquals(firstQueries, calls)
    }

    /** Connexion HTTP factice : aucune socket n'est ouverte par les tests. */
    private class FakeHttpConnection(
        private val status: Int,
        private val failErrorStream: Boolean,
    ) : HttpURLConnection(URL("https://example.test")) {
        var disconnected = false
        private val output = ByteArrayOutputStream()

        override fun getResponseCode(): Int = status
        override fun getOutputStream(): ByteArrayOutputStream = output
        override fun getErrorStream(): InputStream {
            if (failErrorStream) throw IOException("lecture du debug impossible")
            return ByteArrayInputStream(ByteArray(0))
        }
        override fun getInputStream(): InputStream = ByteArrayInputStream("""{"elements":[]}""".toByteArray())
        override fun disconnect() { disconnected = true }
        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
    }

    private fun normalizeTestLongitude(lon: Double): Double =
        ((lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0

    /** Points lat/lon dans le groupe `around:40,...` d'une requête. */
    private fun aroundPoints(query: String): List<OsmPoint> {
        val coordinates = Regex("around:40,([^)]+)\\)\\[\\\"highway\\\"\\]")
            .find(query)!!.groupValues[1]
        val values = coordinates.split(",").map { it.toDouble() }
        assertEquals(0, values.size % 2)
        return values.chunked(2).map { OsmPoint(it[0], it[1]) }
    }

    private fun matchSingle(point: OsmPoint, ways: List<OsmWay>): SurfaceKind =
        OsmSurfaceMatcher.match(doubleArrayOf(point.lat), doubleArrayOf(point.lon), ways).single()

    private fun assertOsmError(json: String) {
        try {
            OsmSurfaces.parseWays(json)
            fail("La réponse doit être refusée")
        } catch (expected: OsmSurfacesException) {
            assertTrue(expected.message!!.isNotBlank())
        }
    }

    private fun eastLine(lengthM: Double, step: Double = lengthM): Pair<DoubleArray, DoubleArray> {
        val count = (lengthM / step).toInt().coerceAtLeast(1)
        val lat = DoubleArray(count + 1) { lat0 }
        val lon = DoubleArray(count + 1) { i -> lon0 + metersToLon(lengthM * i / count) }
        return lat to lon
    }

    private fun east(distanceM: Double): OsmPoint = OsmPoint(lat0, lon0 + metersToLon(distanceM))
    private fun west(distanceM: Double): OsmPoint = east(-distanceM)
    private fun north(distanceM: Double, point: OsmPoint = OsmPoint(lat0, lon0)): OsmPoint =
        OsmPoint(point.lat + metersToLat(distanceM), point.lon)

    private fun metersToLat(meters: Double): Double = Math.toDegrees(meters / 6_371_000.0)
    private fun metersToLon(meters: Double): Double =
        Math.toDegrees(meters / (6_371_000.0 * cos(Math.toRadians(lat0))))

    private fun wayJson(
        id: Long, highway: String, surface: String?, tracktype: String?, points: List<OsmPoint>,
    ): String {
        val tags = listOfNotNull(
            "\"highway\":\"$highway\"",
            surface?.let { "\"surface\":\"$it\"" },
            tracktype?.let { "\"tracktype\":\"$it\"" },
        ).joinToString(",")
        val geometry = points.joinToString(",") { "{\"lat\":${it.lat},\"lon\":${it.lon}}" }
        return """{"elements":[{"type":"way","id":$id,"tags":{$tags},"geometry":[$geometry]}]}"""
    }
}
