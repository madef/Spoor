package io.github.madef.spoor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Locale
import kotlin.math.cos

class OsmSurfacesTest {
    private val lat0 = 45.0
    private val lon0 = 6.0

    @Test
    fun requeteOverpassEstUneBoundingBoxAvecMargeEtSeulementHighway() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            val query = OverpassQuery.build(listOf(OsmPoint(45.123456, 6.654321)))
            assertTrue(query.startsWith("[out:json][timeout:60];way[\"highway\"]("))
            assertTrue(query.endsWith(");out tags geom;\n"))
            val coordinates = Regex("\\((-?[0-9.]+),(-?[0-9.]+),(-?[0-9.]+),(-?[0-9.]+)\\)")
                .find(query)!!.groupValues.drop(1).map { it.toDouble() }
            val (south, west, north, east) = coordinates
            assertTrue(south < 45.123456 && north > 45.123456)
            assertTrue(west < 6.654321 && east > 6.654321)
            assertEquals(OverpassQuery.BBOX_MARGIN_M,
                OsmGeo.distanceM(OsmPoint(45.123456, 6.654321), OsmPoint(south, 6.654321)), 0.05)
            assertFalse(query.contains("around:"))
            assertFalse(query.contains("45,123456"))
            assertFalse(query.contains("Secret"))
            assertFalse(query.contains("<gpx"))
            assertFalse(query.contains("trkpt"))
            assertFalse(query.contains("name"))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun antiméridienEstDecoupeEnDeuxBoundingBoxesLocalesEtCouvreLesDeuxCotes() {
        val points = listOf(OsmPoint(lat0, 179.9999), OsmPoint(lat0, -179.9999))
        val queries = OverpassQuery.buildAll(points)
        assertEquals(2, queries.size)
        val boxes = queries.map { bbox(it) }
        assertTrue(boxes.any { it[1] > 179.9 && it[3] == 180.0 })
        assertTrue(boxes.any { it[1] == -180.0 && it[3] < -179.9 })
        boxes.forEach { box ->
            assertTrue("bbox trop large : $box", box[3] - box[1] < 0.01)
            assertTrue(box[1] >= -180.0 && box[3] <= 180.0)
        }
        // Les deux extrémités et la marge de 40 m sont couvertes par au moins une zone.
        assertTrue(boxes.any { it[1] <= 179.9999 && 179.9999 <= it[3] })
        assertTrue(boxes.any { it[1] <= -179.9999 && -179.9999 <= it[3] })
        assertEquals(queries, OverpassQuery.plan(
            doubleArrayOf(lat0, lat0), doubleArrayOf(179.9999, -179.9999)))
        val reverse = OverpassQuery.buildAll(points.asReversed())
        assertEquals(2, reverse.size)
        reverse.map { bbox(it) }.forEach { box ->
            assertTrue("bbox inverse trop large : $box", box[3] - box[1] < 0.01)
        }
        assertTrue(reverse.map { bbox(it) }.any { it[1] > 179.9 && it[3] == 180.0 })
        assertTrue(reverse.map { bbox(it) }.any { it[1] == -180.0 && it[3] < -179.9 })
        // Une longitude exactement à 180° a sa marge des deux côtés : deux petites zones locales.
        val dateline = OverpassQuery.buildAll(listOf(OsmPoint(lat0, 180.0))).map { bbox(it) }
        assertEquals(2, dateline.size)
        dateline.forEach { box -> assertTrue(box[3] - box[1] < 0.01) }
        assertTrue(dateline.any { it[1] > 179.9 && it[3] == 180.0 })
        assertTrue(dateline.any { it[1] == -180.0 && it[3] < -179.9 })
    }

    @Test
    fun partiesAntimeridienComptentDansLePlafondDeRequetes() {
        // Un franchissement unique ajoute une bbox : 200 km = 41 requêtes, 249 km = 51 et est refusé.
        val startLon = 179.0
        val (lat200, lon200) = eastLine(200_000.0)
        val shiftedLon200 = DoubleArray(lon200.size) { normalizeTestLongitude(startLon + lon200[it] - lon0) }
        assertEquals(41, OverpassQuery.plan(lat200, shiftedLon200).size)
        val (lat249, lon249) = eastLine(249_000.0)
        val shiftedLon249 = DoubleArray(lon249.size) { normalizeTestLongitude(startLon + lon249[it] - lon0) }
        try {
            OverpassQuery.plan(lat249, shiftedLon249)
            fail("La bbox supplémentaire de l'antiméridien doit compter dans le plafond")
        } catch (expected: OsmSurfacesException) {
            assertTrue(expected.message!!.contains("50"))
        }
    }

    @Test
    fun requetesSontDecoupeesEnBoundingBoxesDeCinqKm() {
        val (lat, lon) = eastLine(12_000.0)
        val queries = OverpassQuery.plan(lat, lon)
        assertEquals(3, queries.size)
        queries.forEach { query ->
            assertEquals(1, Regex("way\\[\\\"highway\\\"\\]\\(").findAll(query).count())
            assertFalse(query.contains("around:"))
            assertTrue(query.contains("out tags geom;"))
        }
        // Les bbox de tronçons consécutifs se chevauchent grâce à leur marge de 40 m.
        val boxes = queries.map { bbox(it) }
        for (i in 1 until boxes.size) {
            assertTrue(boxes[i][0] <= boxes[i - 1][2]) // sud suivant <= nord précédent
            assertTrue(boxes[i][1] <= boxes[i - 1][3]) // ouest suivant <= est précédent
        }
    }

    @Test
    fun longIntervalleEtDoublonsRestentCouvertsSansAncienEchantillonnage() {
        val (lat, lon) = eastLine(OverpassQuery.MAX_CHUNK_M * 2)
        assertEquals(2, OverpassQuery.plan(lat, lon).size)
        assertEquals(emptyList<String>(), OverpassQuery.plan(doubleArrayOf(), doubleArrayOf()))
        assertEquals(1, OverpassQuery.plan(
            doubleArrayOf(lat0, lat0, lat0), doubleArrayOf(lon0, lon0, lon0)).size)
        assertEquals(1, OverpassQuery.plan(doubleArrayOf(lat0), doubleArrayOf(lon0)).size)
        // Même un très court déplacement non nul doit être inclus dans la bbox.
        val tinyLat = doubleArrayOf(lat0, lat0)
        val tinyLon = doubleArrayOf(lon0, lon0 + 0.000000000001)
        assertEquals(1, OverpassQuery.plan(tinyLat, tinyLon).size)
    }

    @Test
    fun traceDe200KmEstAccepteEtLimiteExacteEst250Km() {
        val (lat200, lon200) = eastLine(200_000.0)
        assertEquals(40, OverpassQuery.plan(lat200, lon200).size)
        val (lat, lon) = eastLine(OverpassQuery.MAX_ROUTE_M)
        assertEquals(OverpassQuery.MAX_REQUESTS, OverpassQuery.plan(lat, lon).size)
        assertEquals(250_000.0, OverpassQuery.MAX_ROUTE_M, 0.0)
    }

    @Test
    fun traceAuDelaDe250KmEstRefuseAvantToutAppelReseau() {
        val (lat, lon) = eastLine(OverpassQuery.MAX_ROUTE_M)
        val extendedLat = lat + lat0
        val extendedLon = lon + (lon.last() + metersToLon(100.0))
        var calls = 0
        val service = OsmSurfaces(OverpassTransport { _, _ -> calls++; "" })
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
    fun requeteRefuseUneBboxVideEtCoordonneesInvalides() {
        try {
            OverpassQuery.build(emptyList())
            fail("Une bbox doit contenir au moins un point")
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
            endpoints = listOf("https://example.test/overpass"))
        val result = service.fetch(lat, lon)
        assertEquals(lat.size, result.size)
        assertTrue(result.all { it == SurfaceKind.UNKNOWN })
    }

    @Test
    fun fetchVideNeFaitAucunAppel() {
        var calls = 0
        val service = OsmSurfaces(OverpassTransport { _, _ -> calls++; "" })
        assertEquals(emptyList<SurfaceKind>(), service.fetch(doubleArrayOf(), doubleArrayOf()))
        assertEquals(0, calls)
    }

    @Test
    fun secondEndpointNEstPasContacteApresUnSucces() {
        val calls = ArrayList<String>()
        val service = OsmSurfaces(OverpassTransport { endpoint, _ ->
            calls += endpoint
            """{"elements":[]}"""
        }, endpoints = listOf("https://first.test", "https://second.test"))
        service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
        assertEquals(listOf("https://first.test"), calls)
    }

    @Test
    fun secondEndpointSeulementApresEchecEtSansRetryInfini() {
        val calls = ArrayList<String>()
        val service = OsmSurfaces(OverpassTransport { endpoint, _ ->
            calls += endpoint
            if (calls.size == 1) return@OverpassTransport "JSON invalide"
            wayJson(1, "residential", "asphalt", null, listOf(west(50.0), east(50.0)))
        }, endpoints = listOf("https://first.test", "https://second.test"))
        val result = service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
        assertEquals(listOf(SurfaceKind.ASPHALT), result)
        assertEquals(listOf("https://first.test", "https://second.test"), calls)
    }

    @Test
    fun erreurReseauEstDistinguableEtNeRetournePasDeFauxSucces() {
        var calls = 0
        val service = OsmSurfaces(OverpassTransport { _, _ ->
            calls++
            throw OsmSurfacesException("réseau coupé")
        }, endpoints = listOf("https://first.test", "https://second.test"))
        try {
            service.fetch(doubleArrayOf(lat0), doubleArrayOf(lon0))
            fail("L'erreur doit être propagée")
        } catch (e: OsmSurfacesException) {
            assertTrue(e.message!!.contains("indisponible"))
            assertTrue(e.message!!.contains("réseau coupé"))
        }
        assertEquals(2, calls)
    }

    @Test
    fun waysIdentiquesEntreMorceauxSontDedupliquesParIdentifiant() {
        val (lat, lon) = eastLine(OverpassQuery.MAX_CHUNK_M * 2)
        var calls = 0
        val service = OsmSurfaces(OverpassTransport { _, _ ->
            calls++
            val kind = if (calls == 1) "asphalt" else "gravel"
            wayJson(7, "residential", kind, null,
                listOf(OsmPoint(lat0, lon0), east(OverpassQuery.MAX_CHUNK_M * 2)))
        }, endpoints = listOf("https://example.test"))
        val result = service.fetch(lat, lon)
        assertEquals(2, calls)
        assertEquals(lat.size, result.size)
        assertTrue(result.all { it == SurfaceKind.ASPHALT })
    }

    @Test
    fun fetchNeTransmetNiNomNiContenuGpx() {
        val queries = ArrayList<String>()
        val service = OsmSurfaces(OverpassTransport { _, query ->
            queries += query
            """{"elements":[]}"""
        }, endpoints = listOf("https://example.test"))
        service.fetch(doubleArrayOf(lat0, lat0), doubleArrayOf(lon0, lon0 + 0.0001))
        assertEquals(1, queries.size)
        val query = queries.single()
        assertFalse(query.contains("Mon itinéraire secret"))
        assertFalse(query.contains("Strava"))
        assertFalse(query.contains("Komoot"))
        assertFalse(query.contains("<trkpt"))
        assertTrue(Regex("[-0-9.]+,[-0-9.]+").containsMatchIn(query))
    }

    private fun normalizeTestLongitude(lon: Double): Double =
        ((lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0

    /** Quadruplet sud, ouest, nord, est d'une requête bbox. */
    private fun bbox(query: String): List<Double> =
        Regex("\\((-?[0-9.]+),(-?[0-9.]+),(-?[0-9.]+),(-?[0-9.]+)\\)")
            .find(query)!!.groupValues.drop(1).map { it.toDouble() }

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
