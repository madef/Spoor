package io.github.madef.spoor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceTest {
    @Test
    fun komootRetireLePrefixeEtNormaliseLaCasse() {
        assertEquals(SurfaceKind.ASPHALT, SurfaceKind.fromKomoot("sf#asphalt"))
        assertEquals(SurfaceKind.GRAVEL, SurfaceKind.fromKomoot(" SF#Fine_Gravel "))
        assertEquals(SurfaceKind.PAVING, SurfaceKind.fromKomoot("cobblestone"))
        assertEquals(SurfaceKind.WOOD, SurfaceKind.fromKomoot("boardwalk"))
    }

    @Test
    fun komootDistingueInconnuEtSurfaceExpliciteNonReconnue() {
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromKomoot(null))
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromKomoot(""))
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromKomoot("sf#unknown"))
        assertEquals(SurfaceKind.OTHER, SurfaceKind.fromKomoot("sf#nouveau_revetement"))
    }

    @Test
    fun surfaceOsmExpliciteEstPrioritaireSurLesAutresTags() {
        assertEquals(SurfaceKind.SAND, SurfaceKind.fromOsm("sand", "grade1", "track"))
        assertEquals(SurfaceKind.GRASS, SurfaceKind.fromOsm("grass", "grade5", "path"))
        assertEquals(SurfaceKind.OTHER, SurfaceKind.fromOsm("surface_inconnue", "grade1", "track"))
    }

    @Test
    fun tracktypeNEstUtiliseQueSurUneTrack() {
        assertEquals(SurfaceKind.PAVED, SurfaceKind.fromOsm(null, "grade1", "track"))
        assertEquals(SurfaceKind.COMPACTED, SurfaceKind.fromOsm("", "grade2", "track"))
        assertEquals(SurfaceKind.COMPACTED, SurfaceKind.fromOsm(null, "grade3", "TRACK"))
        assertEquals(SurfaceKind.DIRT, SurfaceKind.fromOsm(null, "grade4", "track"))
        assertEquals(SurfaceKind.DIRT, SurfaceKind.fromOsm(null, "grade5", "track"))
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromOsm(null, "grade1", "path"))
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromOsm(null, "grade1", "cycleway"))
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromOsm(null, "grade1", "residential"))
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromOsm(null, "grade1", "primary"))
    }

    @Test
    fun highwayOuTracktypeSeulsNeInvententPasUnRevetement() {
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromOsm(null, null, "asphalt"))
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromOsm(null, null, "track"))
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromOsm(null, null, "path"))
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromOsm(null, "grade2", null))
        assertEquals(SurfaceKind.UNKNOWN, SurfaceKind.fromOsm(null, "unknown", "track"))
    }

    @Test
    fun parsingKomootLitElementPuisTypeEtExigeLesBornes() {
        val parsed = Surfaces.parseKomoot(listOf(
            mapOf("from" to 2, "to" to 4, "element" to "sf#asphalt"),
            mapOf("from" to "5", "to" to "6", "type" to "gravel"),
            mapOf("from" to 7, "to" to 8, "element" to "", "type" to "sand"),
            mapOf("from" to 9, "element" to "sf#dirt"),
            mapOf("to" to 10, "element" to "sf#dirt"),
        ))
        assertEquals(listOf(
            SurfaceSegment(2, 4, SurfaceKind.ASPHALT),
            SurfaceSegment(5, 6, SurfaceKind.GRAVEL),
            SurfaceSegment(7, 8, SurfaceKind.SAND),
        ), parsed)
    }

    @Test
    fun parsingKomootConserveLesBornesAvantLeurNormalisation() {
        assertEquals(listOf(SurfaceSegment(-2, 20, SurfaceKind.OTHER)),
            Surfaces.parseKomoot(listOf(mapOf("from" to -2, "to" to 20, "element" to "sf#inconnu"))))
    }

    @Test
    fun doublonKomootConservesLesMemesPointsQueLeGpxRelu() {
        val coordinates = listOf(
            45.0 to 6.0,
            45.0 to 6.0, // doublon supprimé par GpxReader
            45.001 to 6.001,
            45.002 to 6.002,
        )
        val deduplicated = Surfaces.deduplicateCoordinates(coordinates)
        assertEquals(listOf(45.0 to 6.0, 45.001 to 6.001, 45.002 to 6.002), deduplicated.coordinates)
        assertEquals(listOf(0, 0, 1, 2), deduplicated.keptIndexBySourceIndex.toList())

        val segments = Surfaces.remapSegments(
            listOf(SurfaceSegment(1, 3, SurfaceKind.GRAVEL)), deduplicated.keptIndexBySourceIndex)
        assertEquals(listOf(SurfaceSegment(0, 2, SurfaceKind.GRAVEL)), segments)

        assertEquals(3, Surfaces.toPerPoint(segments, deduplicated.coordinates.size).size)
        assertEquals(listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.GRAVEL),
            Surfaces.toPerPoint(segments, deduplicated.coordinates.size))

        // Le doublon porte une autre surface : il doit modifier le point conservé, pas décaler B/C.
        val changingSurfaces = Surfaces.toPerPoint(Surfaces.remapSegments(listOf(
            SurfaceSegment(0, 0, SurfaceKind.ASPHALT),
            SurfaceSegment(1, 1, SurfaceKind.GRAVEL),
            SurfaceSegment(2, 2, SurfaceKind.DIRT),
            SurfaceSegment(3, 3, SurfaceKind.GRASS),
        ), deduplicated.keptIndexBySourceIndex), deduplicated.coordinates.size)
        assertEquals(listOf(SurfaceKind.GRAVEL, SurfaceKind.DIRT, SurfaceKind.GRASS), changingSurfaces)
    }

    @Test
    fun gpxKomootConserveToutesLesAltitudesDesDoublons() {
        val points = listOf(
            KomootGpxPoint(45.0, 6.0, 100.0),
            KomootGpxPoint(45.0, 6.0, 125.0), // doublon portant la dernière altitude rencontrée
            KomootGpxPoint(45.0, 6.0, null),  // ce doublon sans ele ne doit pas la faire disparaître
            KomootGpxPoint(45.001, 6.001, null),
        )
        val gpx = KomootGpx.write("Tour <test> & essai", points)
        assertEquals(4, Regex("<trkpt ").findAll(gpx).count())
        assertEquals(2, Regex("<ele>").findAll(gpx).count())
        assertTrue(gpx.contains("<trkpt lat=\"45.0\" lon=\"6.0\"><ele>100.0</ele></trkpt>"))
        assertTrue(gpx.contains("<trkpt lat=\"45.0\" lon=\"6.0\"><ele>125.0</ele></trkpt>"))
        assertTrue(gpx.contains("<trkpt lat=\"45.0\" lon=\"6.0\"></trkpt>"))
        assertTrue(gpx.contains("<name>Tour &lt;test&gt; &amp; essai</name>"))
        assertEquals(listOf(0, 0, 0, 1),
            Surfaces.deduplicateCoordinates(points.map { it.lat to it.lon }).keptIndexBySourceIndex.toList())
    }

    @Test
    fun deduplicationFusionneMoinsZeroEtZeroCommeGpxReader() {
        val coordinates = listOf(
            -0.0 to 6.0,
            0.0 to 6.0,
            45.0 to -0.0,
            45.0 to 0.0,
            45.001 to 6.001,
        )
        assertTrue((coordinates[0].first == coordinates[1].first))
        assertNotEquals(coordinates[0], coordinates[1]) // Pair.equals, contrairement aux doubles primitifs.
        val deduplicated = Surfaces.deduplicateCoordinates(coordinates)
        assertEquals(3, deduplicated.coordinates.size)
        assertEquals(listOf(0, 0, 1, 1, 2), deduplicated.keptIndexBySourceIndex.toList())
        assertEquals(listOf(SurfaceSegment(0, 2, SurfaceKind.GRAVEL)), Surfaces.remapSegments(
            listOf(SurfaceSegment(0, 4, SurfaceKind.GRAVEL)), deduplicated.keptIndexBySourceIndex))
        assertEquals(listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.GRAVEL),
            Surfaces.toPerPoint(Surfaces.remapSegments(
                listOf(SurfaceSegment(0, 4, SurfaceKind.GRAVEL)), deduplicated.keptIndexBySourceIndex), 3))
    }

    @Test
    fun remappageDesSegmentsTraitePlusieursDoublonsEtBornesSurDoublons() {
        val deduplicated = Surfaces.deduplicateCoordinates(listOf(
            45.0 to 6.0,
            45.0 to 6.0,
            45.0 to 6.0,
            45.001 to 6.001,
            45.001 to 6.001,
            45.002 to 6.002,
        ))
        assertEquals(listOf(0, 0, 0, 1, 1, 2), deduplicated.keptIndexBySourceIndex.toList())
        assertEquals(listOf(
            SurfaceSegment(0, 0, SurfaceKind.ASPHALT),
            SurfaceSegment(1, 1, SurfaceKind.GRAVEL),
            SurfaceSegment(2, 2, SurfaceKind.DIRT),
        ), Surfaces.remapSegments(listOf(
            SurfaceSegment(0, 2, SurfaceKind.ASPHALT),
            SurfaceSegment(3, 4, SurfaceKind.GRAVEL),
            SurfaceSegment(5, 5, SurfaceKind.DIRT),
        ), deduplicated.keptIndexBySourceIndex))
    }

    @Test
    fun remappageIgnoreLesSegmentsInvalidesEtLesCoordonneesVides() {
        val empty = Surfaces.deduplicateCoordinates(emptyList())
        assertEquals(emptyList<Pair<Double, Double>>(), empty.coordinates)
        assertEquals(0, empty.keptIndexBySourceIndex.size)
        assertEquals(emptyList<SurfaceSegment>(), Surfaces.remapSegments(
            listOf(SurfaceSegment(0, 0, SurfaceKind.ASPHALT)), empty.keptIndexBySourceIndex))
        assertEquals(listOf(
            SurfaceSegment(0, 0, SurfaceKind.ASPHALT),
            SurfaceSegment(0, 1, SurfaceKind.DIRT),
        ), Surfaces.remapSegments(listOf(
            SurfaceSegment(-1, 0, SurfaceKind.ASPHALT),
            SurfaceSegment(2, 1, SurfaceKind.GRAVEL),
            SurfaceSegment(0, 4, SurfaceKind.DIRT),
        ), intArrayOf(0, 1)))
    }

    @Test
    fun segmentsSontTriesBornesEtLesTrousSontInconnus() {
        val result = Surfaces.normalize(listOf(
            SurfaceSegment(4, 5, SurfaceKind.GRAVEL),
            SurfaceSegment(0, 1, SurfaceKind.ASPHALT),
        ), 7)
        assertEquals(listOf(
            SurfaceSegment(0, 1, SurfaceKind.ASPHALT),
            SurfaceSegment(2, 3, SurfaceKind.UNKNOWN),
            SurfaceSegment(4, 5, SurfaceKind.GRAVEL),
            SurfaceSegment(6, 6, SurfaceKind.UNKNOWN),
        ), result)
    }

    @Test
    fun bornesNegativesEtTropGrandesSontLimiteesAuxPoints() {
        assertEquals(listOf(SurfaceSegment(0, 2, SurfaceKind.DIRT)),
            Surfaces.normalize(listOf(SurfaceSegment(-5, 99, SurfaceKind.DIRT)), 3))
        assertEquals(emptyList<SurfaceSegment>(),
            Surfaces.normalize(listOf(SurfaceSegment(5, 8, SurfaceKind.DIRT)), 3))
        assertEquals(emptyList<SurfaceSegment>(),
            Surfaces.normalize(listOf(SurfaceSegment(2, 1, SurfaceKind.DIRT)), 3))
    }

    @Test
    fun dernierSegmentChevauchantPrendLeDessus() {
        assertEquals(
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.DIRT),
            Surfaces.toPerPoint(listOf(
                SurfaceSegment(0, 2, SurfaceKind.ASPHALT),
                SurfaceSegment(1, 2, SurfaceKind.GRAVEL),
                SurfaceSegment(3, 3, SurfaceKind.DIRT),
            ), 4))
    }

    @Test
    fun segmentsVidesOuNombreDePointsNulRestentVides() {
        assertEquals(emptyList<SurfaceKind>(), Surfaces.toPerPoint(emptyList(), 10))
        assertEquals(emptyList<SurfaceKind>(), Surfaces.toPerPoint(listOf(SurfaceSegment(0, 0, SurfaceKind.ASPHALT)), 0))
        assertEquals(emptyList<SurfaceSegment>(), Surfaces.fromPerPoint(emptyList()))
    }

    @Test
    fun conversionPointSegmentPointConserveUneSeuleValeur() {
        val values = listOf(SurfaceKind.ASPHALT)
        assertEquals(listOf(SurfaceSegment(0, 0, SurfaceKind.ASPHALT)), Surfaces.fromPerPoint(values))
        assertEquals(values, Surfaces.toPerPoint(Surfaces.fromPerPoint(values), 1))
    }

    @Test
    fun conversionCompresseLesValeursConsecutives() {
        val values = listOf(SurfaceKind.ASPHALT, SurfaceKind.ASPHALT, SurfaceKind.GRASS, SurfaceKind.GRASS, SurfaceKind.ASPHALT)
        assertEquals(listOf(
            SurfaceSegment(0, 1, SurfaceKind.ASPHALT),
            SurfaceSegment(2, 3, SurfaceKind.GRASS),
            SurfaceSegment(4, 4, SurfaceKind.ASPHALT),
        ), Surfaces.fromPerPoint(values))
    }

    @Test
    fun pourcentagesUtilisentLesDistancesEtPasLeNombreDePoints() {
        val result = Surfaces.percentagesByDistance(
            doubleArrayOf(0.0, 10.0, 110.0, 130.0),
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.DIRT))
        // Chaque intervalle appartient en entier à sa valeur d'arrivée : 10 + 100 m GRAVEL, 20 m DIRT.
        assertEquals(SurfaceKind.GRAVEL, result[0].first)
        assertEquals(110.0 / 130.0, result[0].second, 0.000001)
        assertEquals(SurfaceKind.DIRT, result[1].first)
        assertEquals(20.0 / 130.0, result[1].second, 0.000001)
        assertEquals(2, result.size) // ASPHALT[0] est le point initial, sans intervalle à son nom.
        assertEquals(1.0, result.sumOf { it.second }, 0.000001)
    }

    @Test
    fun pourcentagesAdditionnentLesIntervallesDeMemeCategorie() {
        val result = Surfaces.percentagesByDistance(
            doubleArrayOf(0.0, 10.0, 20.0, 50.0),
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.ASPHALT, SurfaceKind.GRASS))
        assertEquals(SurfaceKind.GRASS, result[0].first)
        assertEquals(0.6, result[0].second, 0.000001)
        // À distance égale, le tri stable conserve l'ordre de première rencontre des intervalles.
        assertEquals(SurfaceKind.GRAVEL, result[1].first)
        assertEquals(0.2, result[1].second, 0.000001)
        assertEquals(SurfaceKind.ASPHALT, result[2].first)
        assertEquals(0.2, result[2].second, 0.000001)
    }

    @Test
    fun pourcentagesIgnorentLesDistancesNullesOuInvalides() {
        assertEquals(emptyList<Pair<SurfaceKind, Double>>(),
            Surfaces.percentagesByDistance(doubleArrayOf(0.0, 0.0, 0.0),
                listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.DIRT)))
        val result = Surfaces.percentagesByDistance(doubleArrayOf(0.0, Double.NaN, 10.0, 20.0),
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.DIRT, SurfaceKind.GRASS))
        // NaN invalide les deux premiers intervalles ; seul le dernier, de 10 m et GRASS, compte.
        assertEquals(listOf(SurfaceKind.GRASS to 1.0), result)
    }

    @Test
    fun pourcentagesSontIdentiquesDansLeSensInverse() {
        val cum = doubleArrayOf(0.0, 10.0, 30.0, 80.0)
        val values = listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.GRASS, SurfaceKind.DIRT)
        val forward = Surfaces.percentagesByDistance(cum, values).toMap()
        val backward = Surfaces.percentagesByDistance(
            doubleArrayOf(0.0, 50.0, 70.0, 80.0), Surfaces.reversed(values)).toMap()
        assertEquals(forward.keys, backward.keys)
        forward.forEach { (kind, part) -> assertEquals(part, backward.getValue(kind), 0.000001) }
    }

    @Test
    fun pourcentagesGerentLesListesVidesEtUnSeulPoint() {
        assertEquals(emptyList<Pair<SurfaceKind, Double>>(), Surfaces.percentagesByDistance(doubleArrayOf(), emptyList()))
        assertEquals(emptyList<Pair<SurfaceKind, Double>>(),
            Surfaces.percentagesByDistance(doubleArrayOf(0.0), listOf(SurfaceKind.ASPHALT)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun pourcentagesRefusentDesTaillesDifferentes() {
        Surfaces.percentagesByDistance(doubleArrayOf(0.0, 1.0), listOf(SurfaceKind.ASPHALT))
    }

    @Test
    fun couleursOntUneValeurParPointEtSontDistinctes() {
        val colors = Surfaces.colors(listOf(SurfaceKind.UNKNOWN, SurfaceKind.ASPHALT, SurfaceKind.GRASS))
        assertEquals(3, colors.size)
        assertEquals(SurfaceKind.UNKNOWN.color, colors[0])
        assertEquals(SurfaceKind.ASPHALT.color, colors[1])
        assertEquals(SurfaceKind.values().size, SurfaceKind.values().map { it.color }.toSet().size)
        assertNotEquals(SurfaceKind.UNKNOWN.color, SurfaceKind.ASPHALT.color)
    }

    @Test
    fun toutesLesCouleursSontLisiblesSurFondNoir() {
        fun luminance(color: Int): Double {
            val channels = intArrayOf((color shr 16) and 0xFF, (color shr 8) and 0xFF, color and 0xFF)
            val linear = channels.map { channel ->
                val value = channel / 255.0
                if (value <= 0.04045) value / 12.92 else Math.pow((value + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2]
        }
        SurfaceKind.values().forEach { kind ->
            val contrast = (luminance(kind.color) + 0.05) / 0.05
            assertTrue("${kind.name} a un contraste insuffisant : $contrast", contrast >= 3.0)
        }
    }

    @Test
    fun inconnueEstGriseEtLesLibellesSontRenseignes() {
        val unknown = SurfaceKind.UNKNOWN.color
        assertEquals(0xFF, unknown ushr 24)
        assertEquals((unknown shr 16) and 0xFF, (unknown shr 8) and 0xFF)
        assertEquals((unknown shr 8) and 0xFF, unknown and 0xFF)
        assertTrue(SurfaceKind.values().all { it.label.isNotBlank() })
    }

    @Test
    fun routeInverseLesRevêtementsSansDecalerLesIntervalles() {
        val route = Route("r", "Test", "GPX",
            doubleArrayOf(45.0, 45.001, 45.002), doubleArrayOf(6.0, 6.001, 6.002), null,
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.GRASS), SurfaceProviders.OPEN_STREET_MAP)
        val reversed = route.reversed("r-inv")
        assertEquals(route.lat.toList().asReversed(), reversed.lat.toList())
        assertEquals(Surfaces.reversed(route.surfaces), reversed.surfaces)
        assertEquals(SurfaceProviders.OPEN_STREET_MAP, reversed.surfaceProvider)
        assertEquals(emptyList<SurfaceKind>(), Route("v", "Vide", "GPX",
            doubleArrayOf(45.0, 45.001), doubleArrayOf(6.0, 6.001), null).surfaces)
    }

    @Test
    fun conversionKomootAligneLaTransitionSurLIntervalleEntrant() {
        val segments = listOf(
            SurfaceSegment(0, 2, SurfaceKind.ASPHALT),
            SurfaceSegment(2, 4, SurfaceKind.GRAVEL),
        )
        val values = Surfaces.intervalsFromKomoot(segments, 5)
        assertEquals(listOf(
            SurfaceKind.ASPHALT, // point initial
            SurfaceKind.ASPHALT, // 0 → 1, colors[1]
            SurfaceKind.ASPHALT, // 1 → 2, colors[2] : l'ancienne conversion mettait GRAVEL ici
            SurfaceKind.GRAVEL,  // 2 → 3, colors[3]
            SurfaceKind.GRAVEL,  // 3 → 4, colors[4]
        ), values)
        assertNotEquals(Surfaces.toPerPoint(segments, 5), values)
        assertEquals(SurfaceKind.GRAVEL, Surfaces.toPerPoint(segments, 5)[2])
        assertEquals(SurfaceKind.ASPHALT, values[2])
        assertEquals(SurfaceKind.GRAVEL, values[3])
        val backward = Surfaces.reversed(values)
        for (interval in 0 until values.size - 1) {
            assertEquals(values[interval + 1], backward[values.size - 1 - interval])
        }
    }

    @Test
    fun inversionConserveLaCouleurDeChaqueIntervalleGeographique() {
        val forward = listOf(
            SurfaceKind.UNKNOWN,
            SurfaceKind.ASPHALT,
            SurfaceKind.ASPHALT,
            SurfaceKind.GRAVEL,
            SurfaceKind.DIRT,
        )
        val backward = Surfaces.reversed(forward)
        assertEquals(listOf(
            SurfaceKind.DIRT,
            SurfaceKind.DIRT,
            SurfaceKind.GRAVEL,
            SurfaceKind.ASPHALT,
            SurfaceKind.ASPHALT,
        ), backward)
        // Ancien défaut démontré : inverser tout le tableau décale la transition d'un point.
        assertNotEquals(forward.asReversed(), backward)
        for (interval in 0 until forward.size - 1) {
            val geographicKind = forward[interval + 1]
            val reversedIndex = forward.size - 1 - interval
            assertEquals("intervalle $interval", geographicKind, backward[reversedIndex])
        }
        // Les intervalles sont réversibles ; seule la valeur du point initial, sans intervalle,
        // est remplacée par celle du point d'arrivée lors d'un aller-retour.
        assertEquals(forward.drop(1), Surfaces.reversed(backward).drop(1))
    }

    @Test
    fun conversionKomootGereTrousBornesEtDernierChevauchement() {
        assertEquals(listOf(
            SurfaceKind.ASPHALT,
            SurfaceKind.ASPHALT,
            SurfaceKind.GRAVEL,
            SurfaceKind.UNKNOWN,
            SurfaceKind.DIRT,
        ), Surfaces.intervalsFromKomoot(listOf(
            SurfaceSegment(-2, 1, SurfaceKind.ASPHALT),
            SurfaceSegment(1, 2, SurfaceKind.GRAVEL),
            SurfaceSegment(4, 9, SurfaceKind.DIRT),
        ), 5))
        assertEquals(emptyList<SurfaceKind>(), Surfaces.intervalsFromKomoot(emptyList(), 5))
        assertEquals(emptyList<SurfaceKind>(), Surfaces.intervalsFromKomoot(
            listOf(SurfaceSegment(0, 1, SurfaceKind.ASPHALT)), 0))
        assertEquals(listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL,
            SurfaceKind.ASPHALT), Surfaces.intervalsFromKomoot(listOf(
            SurfaceSegment(0, 2, SurfaceKind.GRAVEL),
            SurfaceSegment(1, 2, SurfaceKind.ASPHALT),
        ), 3))
    }

    @Test
    fun cycleSauvegardeInverseNeDoubleInversePasLesIntervalles() {
        val forward = listOf(
            SurfaceKind.ASPHALT,
            SurfaceKind.ASPHALT,
            SurfaceKind.GRAVEL,
            SurfaceKind.DIRT,
            SurfaceKind.DIRT,
        )
        val backward = Surfaces.reversed(forward)
        // saveSurfaces("r-inv", backward) stocke Surfaces.reversed(backward) dans le sens GPX.
        val stored = Surfaces.toPerPoint(Surfaces.fromPerPoint(Surfaces.reversed(backward)), forward.size)
        // loadSurfaces("r-inv") applique ensuite une seule inversion à ce fichier.
        val loaded = Surfaces.reversed(stored)
        assertEquals(backward.drop(1), loaded.drop(1))
        for (interval in 0 until forward.size - 1) {
            assertEquals(forward[interval + 1], loaded[forward.size - 1 - interval])
        }
    }

    @Test
    fun jsonHistoriqueV1SansProviderEstMigreDansLesDeuxSens() {
        val fingerprint = SurfaceFingerprint.of("<gpx>historique-v1</gpx>")
        val json = """{"version":1,"gpxSize":${fingerprint.size},"gpxSha256":"${fingerprint.sha256}","segments":[{"from":0,"to":1,"kind":"ASPHALT"},{"from":2,"to":3,"kind":"GRAVEL"}]}"""
        val forward = SurfaceStorage.decode(json, 4, fingerprint)!!
        assertEquals(listOf(
            SurfaceKind.ASPHALT,
            SurfaceKind.ASPHALT,
            SurfaceKind.UNKNOWN, // transition historique ASPHALT/GRAVEL non localisable
            SurfaceKind.GRAVEL,
        ), forward.surfaces)
        assertEquals(SurfaceProviders.UNKNOWN, forward.provider)
        val backward = SurfaceStorage.decode(json, 4, fingerprint, reversed = true)!!
        assertEquals(Surfaces.reversed(forward.surfaces), backward.surfaces)
        assertEquals(SurfaceProviders.UNKNOWN, backward.provider)
        assertEquals(listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL,
            SurfaceKind.UNKNOWN, SurfaceKind.ASPHALT), backward.surfaces)
    }

    @Test
    fun jsonHistoriqueV2DistingueKomootEtOpenStreetMapDansLesDeuxSens() {
        val fingerprint = SurfaceFingerprint.of("<gpx>historique-v2</gpx>")
        fun json(provider: String) = """{"version":2,"gpxSize":${fingerprint.size},"gpxSha256":"${fingerprint.sha256}","surfaceProvider":"$provider","segments":[{"from":0,"to":1,"kind":"ASPHALT"},{"from":2,"to":3,"kind":"GRAVEL"}]}"""
        val komoot = SurfaceStorage.decode(json("Komoot"), 4, fingerprint)!!
        assertEquals(SurfaceKind.UNKNOWN, komoot.surfaces[2])
        assertEquals(SurfaceProviders.KOMOOT, komoot.provider)
        assertEquals(Surfaces.reversed(komoot.surfaces),
            SurfaceStorage.decode(json("Komoot"), 4, fingerprint, reversed = true)!!.surfaces)

        // OSM v2 utilisait déjà la convention entrante : aucune migration de ses valeurs.
        val osmJson = json(SurfaceProviders.OPEN_STREET_MAP)
        val osm = SurfaceStorage.decode(osmJson, 4, fingerprint)!!
        assertEquals(listOf(SurfaceKind.ASPHALT, SurfaceKind.ASPHALT,
            SurfaceKind.GRAVEL, SurfaceKind.GRAVEL), osm.surfaces)
        val osmBackward = SurfaceStorage.decode(osmJson, 4, fingerprint, reversed = true)!!
        assertEquals(Surfaces.reversed(osm.surfaces), osmBackward.surfaces)
        assertEquals(SurfaceProviders.OPEN_STREET_MAP, osmBackward.provider)
    }

    @Test
    fun jsonCourantEstDistinguableEtFaitUnRoundTripExactDansLesDeuxSens() {
        val fingerprint = SurfaceFingerprint.of("<gpx>format-courant</gpx>")
        val values = listOf(SurfaceKind.UNKNOWN, SurfaceKind.ASPHALT,
            SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.DIRT)
        val json = SurfaceStorage.encode(values, fingerprint, null)
        assertTrue(json.contains("\"version\":${SurfaceStorage.CURRENT_VERSION}"))
        assertTrue(json.contains("\"complete\":true"))
        assertTrue(json.contains("\"surfaceProvider\":\"Inconnu\""))
        val forward = SurfaceStorage.decode(json, values.size, fingerprint)!!
        assertEquals(values, forward.surfaces)
        assertEquals(SurfaceProviders.UNKNOWN, forward.provider)
        val backward = SurfaceStorage.decode(json, values.size, fingerprint, reversed = true)!!
        assertEquals(Surfaces.reversed(values), backward.surfaces)
        assertEquals(null, SurfaceStorage.decode(json, values.size,
            SurfaceFingerprint.of("<gpx>autre</gpx>")))
    }

    @Test
    fun providerDistingueDonneesSansSourceEtAbsenceDeDonnees() {
        assertEquals(SurfaceProviders.UNKNOWN, SurfaceProviders.normalize(null, hasSurfaces = true))
        assertEquals(SurfaceProviders.UNKNOWN, SurfaceProviders.normalize("ancienne source", true))
        assertEquals(SurfaceProviders.KOMOOT, SurfaceProviders.normalize(" komoot ", true))
        assertEquals(SurfaceProviders.OPEN_STREET_MAP,
            SurfaceProviders.normalize("OpenStreetMap", true))
        assertEquals(null, SurfaceProviders.normalize(null, hasSurfaces = false))
        assertEquals(null, SurfaceProviders.normalize(SurfaceProviders.KOMOOT, hasSurfaces = false))
        // L'ancienne signature reste compatible et ne transforme pas null en fausse présence.
        assertEquals(null, SurfaceProviders.normalize(null))
    }

    @Test
    fun surfaceNestedProposeeSeulementAvecUneValeurParPoint() {
        assertEquals(null, TrackMode.surfaceIfAvailable(3, emptyList()))
        assertEquals(null, TrackMode.surfaceIfAvailable(3, listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL)))
        assertEquals(null, TrackMode.surfaceIfAvailable(0, emptyList()))
        assertEquals(TrackMode.SURFACE, TrackMode.surfaceIfAvailable(3,
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.DIRT)))
    }

    @Test
    fun legendeUtiliseLesIntervallesEtLeurDistanceReelle() {
        val labels = Surfaces.legendLabels(
            doubleArrayOf(0.0, 10.0, 110.0, 130.0),
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.DIRT))
        assertEquals(listOf(SurfaceKind.GRAVEL, SurfaceKind.DIRT), labels.map { it.first })
        assertEquals("Gravier · 110 m · 85 %", labels[0].second)
        assertEquals("Terre · 20 m · 15 %", labels[1].second)
        assertFalse(labels.any { it.first == SurfaceKind.ASPHALT }) // Le point initial n'a pas de distance.
    }

    @Test
    fun legendeIgnoreLesCategoriesSansIntervalleValide() {
        assertEquals(emptyList<Pair<SurfaceKind, String>>(), Surfaces.legendLabels(
            doubleArrayOf(0.0, 0.0, 0.0),
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.DIRT)))
        val labels = Surfaces.legendLabels(doubleArrayOf(0.0, Double.NaN, 10.0, 20.0),
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.DIRT, SurfaceKind.GRASS))
        // Seul le dernier intervalle a une différence finie : NaN→10 est ignoré, 10→20 compte.
        assertEquals(listOf(SurfaceKind.GRASS to "Herbe · 10 m · 100 %"), labels)
    }

    @Test
    fun couleursSurfaceSuiventExactementLesIntervallesEntrants() {
        val values = listOf(
            SurfaceKind.ASPHALT, // point initial uniquement
            SurfaceKind.GRAVEL,  // intervalle 0 → 1 : 10 m
            SurfaceKind.GRAVEL,  // intervalle 1 → 2 : 100 m
            SurfaceKind.DIRT,    // intervalle 2 → 3 : 20 m
        )
        val colors = Surfaces.alignedColors(4, values)
        assertEquals(SurfaceKind.GRAVEL.color, colors[1])
        assertEquals(SurfaceKind.GRAVEL.color, colors[2])
        assertEquals(SurfaceKind.DIRT.color, colors[3])
        val parts = Surfaces.percentagesByDistance(doubleArrayOf(0.0, 10.0, 110.0, 130.0), values)
        assertEquals(110.0 / 130.0, parts.single { it.first == SurfaceKind.GRAVEL }.second, 0.000001)
        assertEquals(20.0 / 130.0, parts.single { it.first == SurfaceKind.DIRT }.second, 0.000001)
        assertFalse(parts.any { it.first == SurfaceKind.ASPHALT })
    }

    @Test
    fun couleursEtMessageUnknownSontExplicites() {
        val values = listOf(SurfaceKind.UNKNOWN, SurfaceKind.UNKNOWN)
        assertEquals(SurfaceKind.UNKNOWN.color, Surfaces.alignedColors(2, values)[0])
        assertEquals(0, Surfaces.alignedColors(3, values).size)
        assertEquals("Revêtement non renseigné dans OpenStreetMap",
            Surfaces.unavailableMessage(values, SurfaceProviders.OPEN_STREET_MAP))
        assertEquals(null, Surfaces.unavailableMessage(
            listOf(SurfaceKind.UNKNOWN, SurfaceKind.ASPHALT), SurfaceProviders.OPEN_STREET_MAP))
        assertEquals("Source : OpenStreetMap — données © contributeurs OSM",
            Surfaces.sourceLabel(SurfaceProviders.OPEN_STREET_MAP))
        assertEquals("Source : Komoot", Surfaces.sourceLabel(SurfaceProviders.KOMOOT))
    }

    private fun coordinates(vararg lat: Double): SurfaceCoordinates =
        SurfaceCoordinates(lat, DoubleArray(lat.size) { 6.0 + it * 0.001 })

    @Test
    fun importKomootFraisPrimeSurAncienOsmAffiche() {
        val oldOsm = listOf(SurfaceKind.DIRT, SurfaceKind.DIRT, SurfaceKind.DIRT, SurfaceKind.DIRT)
        val imported = coordinates(45.0, 45.001, 45.002, 45.003)
        val selection = SurfaceSources.chooseImport(imported,
            listOf(SurfaceSegment(0, 3, SurfaceKind.GRAVEL)), oldOsm,
            SurfaceProviders.OPEN_STREET_MAP, imported)
        assertEquals(listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL,
            SurfaceKind.GRAVEL, SurfaceKind.GRAVEL), selection.surfaces)
        assertEquals(SurfaceProviders.KOMOOT, selection.provider)

        // La réconciliation ne remet pas non plus les valeurs OSM de l'aperçu par-dessus l'import.
        val afterImport = SurfaceSources.chooseAfterImport(4,
            selection.surfaces, selection.provider, oldOsm, SurfaceProviders.OPEN_STREET_MAP,
            samePoints = true, hasKomootSegments = true)
        assertEquals(selection, afterImport)
    }

    @Test
    fun premierImportEtRemplacementSauventOsmValideSurLeNouveauGpx() {
        val osm = listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL,
            SurfaceKind.GRAVEL, SurfaceKind.DIRT)
        val imported = coordinates(45.0, 45.001, 45.002, 45.003)
        val fingerprint = SurfaceFingerprint.of("<gpx>nouveau</gpx>")
        // previousGpx == null au premier import : aucune comparaison avec un ancien fichier n'est requise.
        val firstImport = SurfaceSources.decideImport(imported, fingerprint, emptyList(), osm,
            SurfaceProviders.OPEN_STREET_MAP, displayed = imported,
            previousFingerprint = null, previous = null)
        assertEquals(SurfaceSelection(osm, SurfaceProviders.OPEN_STREET_MAP), firstImport.selection)
        assertTrue(firstImport.supplied) // Routes.importGpx doit bien écrire le JSON hors ligne.

        // Remplacement : l'ancien GPX peut être différent, mais les valeurs affichées sont validées
        // contre le nouveau GPX et doivent donc être conservées pour la sauvegarde hors ligne.
        val oldGpx = coordinates(46.0, 46.001, 46.002, 46.003)
        val oldFingerprint = SurfaceFingerprint.of("<gpx>ancien</gpx>")
        assertFalse(oldGpx.matches(imported))
        val replacement = SurfaceSources.decideImport(imported, fingerprint, emptyList(), osm,
            SurfaceProviders.OPEN_STREET_MAP, displayed = imported,
            previousFingerprint = oldFingerprint,
            previous = StoredSurfaceData(listOf(SurfaceKind.DIRT), SurfaceProviders.OPEN_STREET_MAP))
        assertEquals(firstImport, replacement)

        // En revanche, des valeurs d'un autre tracé ne sont jamais acceptées, même de même taille.
        val wrongTrack = SurfaceSources.chooseImport(imported, emptyList(), osm,
            SurfaceProviders.OPEN_STREET_MAP, displayed = oldGpx)
        assertEquals(SurfaceSelection(emptyList(), null), wrongTrack)
        val wrongSize = SurfaceSources.chooseImport(imported, emptyList(), osm.dropLast(1),
            SurfaceProviders.OPEN_STREET_MAP, displayed = imported)
        assertEquals(SurfaceSelection(emptyList(), null), wrongSize)
    }

    @Test
    fun reconciliationApresImportNeReusePasAnciennesValeursSurAutresPoints() {
        val imported = listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.DIRT)
        val old = listOf(SurfaceKind.ASPHALT, SurfaceKind.ASPHALT, SurfaceKind.ASPHALT)
        val selection = SurfaceSources.chooseAfterImport(3,
            imported, SurfaceProviders.KOMOOT, old, SurfaceProviders.OPEN_STREET_MAP,
            samePoints = false, hasKomootSegments = false)
        assertEquals(SurfaceSelection(imported, SurfaceProviders.KOMOOT), selection)
        // Même tracé et pas de nouveau Komoot : l'OSM affiché reste conservé.
        assertEquals(SurfaceSelection(old, SurfaceProviders.OPEN_STREET_MAP),
            SurfaceSources.chooseAfterImport(3, imported, SurfaceProviders.KOMOOT,
                old, SurfaceProviders.OPEN_STREET_MAP, samePoints = true, hasKomootSegments = false))
    }

    @Test
    fun cacheRestaureSeulementSurCoordonneesIdentiquesEtSansEcraserSourcePresente() {
        val lat = doubleArrayOf(45.0, 45.001, 45.002)
        val lon = doubleArrayOf(6.0, 6.001, 6.002)
        val otherLat = doubleArrayOf(46.0, 46.001, 46.002)
        val komoot = listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.DIRT)
        val osm = listOf(SurfaceKind.ASPHALT, SurfaceKind.ASPHALT, SurfaceKind.ASPHALT)

        val restored = SurfaceSources.restore(lat, lon, emptyList(), null,
            lat.copyOf(), lon.copyOf(), osm, SurfaceProviders.OPEN_STREET_MAP)
        assertEquals(SurfaceSelection(osm, SurfaceProviders.OPEN_STREET_MAP), restored)
        val differentRoute = SurfaceSources.restore(lat, lon, emptyList(), null,
            otherLat, lon.copyOf(), osm, SurfaceProviders.OPEN_STREET_MAP)
        assertEquals(SurfaceSelection(emptyList(), null), differentRoute)
        val existingKomoot = SurfaceSources.restore(lat, lon, komoot, SurfaceProviders.KOMOOT,
            lat.copyOf(), lon.copyOf(), osm, SurfaceProviders.OPEN_STREET_MAP)
        assertEquals(SurfaceSelection(komoot, SurfaceProviders.KOMOOT), existingKomoot)
        val existingOsm = SurfaceSources.restore(lat, lon, osm, SurfaceProviders.OPEN_STREET_MAP,
            lat.copyOf(), lon.copyOf(), komoot, SurfaceProviders.KOMOOT)
        assertEquals(SurfaceSelection(osm, SurfaceProviders.OPEN_STREET_MAP), existingOsm)
    }

    @Test
    fun fusionCacheVideConserveLaSourceOsmDuCachePartielOuComplet() {
        val empty = SurfaceSelection(List(4) { SurfaceKind.UNKNOWN }, null,
            List(4) { false }, complete = false)
        val partial = SurfaceSelection(
            listOf(SurfaceKind.ASPHALT, SurfaceKind.UNKNOWN, SurfaceKind.UNKNOWN, SurfaceKind.UNKNOWN),
            SurfaceProviders.OPEN_STREET_MAP, listOf(true, true, false, false), complete = false)
        val restoredPartial = SurfaceSources.mergeKnown(4, empty, partial)!!
        assertEquals(SurfaceProviders.OPEN_STREET_MAP, restoredPartial.provider)
        assertEquals(partial.known, restoredPartial.known)
        assertFalse(restoredPartial.complete)

        val complete = partial.copy(known = List(4) { true }, complete = true)
        val restoredComplete = SurfaceSources.mergeKnown(4, empty, complete)!!
        assertEquals(SurfaceProviders.OPEN_STREET_MAP, restoredComplete.provider)
        assertEquals(complete.surfaces, restoredComplete.surfaces)
        assertTrue(restoredComplete.complete)

        // Dans l'autre sens, un primaire partiel conserve aussi sa propre source et complète les trous.
        val otherValues = List(4) { SurfaceKind.GRAVEL }
        val other = SurfaceSelection(otherValues, SurfaceProviders.OPEN_STREET_MAP,
            listOf(false, false, true, true), complete = false)
        val merged = SurfaceSources.mergeKnown(4, partial, other)!!
        assertEquals(SurfaceProviders.OPEN_STREET_MAP, merged.provider)
        assertEquals(List(4) { true }, merged.known)
        assertEquals(listOf(SurfaceKind.ASPHALT, SurfaceKind.UNKNOWN,
            SurfaceKind.GRAVEL, SurfaceKind.GRAVEL), merged.surfaces)
        assertTrue(merged.complete)
    }

    @Test
    fun fusionCacheNeMélangeJamaisKomootEtOsm() {
        val osm = SurfaceSelection(List(3) { SurfaceKind.ASPHALT }, SurfaceProviders.OPEN_STREET_MAP,
            listOf(true, false, false), complete = false)
        val komoot = SurfaceSelection(List(3) { SurfaceKind.GRAVEL }, SurfaceProviders.KOMOOT,
            List(3) { true }, complete = true)
        assertEquals(komoot, SurfaceSources.mergeKnown(3, osm, komoot))
        assertEquals(komoot, SurfaceSources.mergeKnown(3, komoot, osm))
    }

    @Test
    fun inversionRecalculeCompleteSelonLeMasqueRetourne() {
        val known = listOf(false, true, true, true)
        val route = Route(
            id = "r", name = "Test", source = "GPX",
            lat = doubleArrayOf(45.0, 45.001, 45.002, 45.003),
            lon = doubleArrayOf(6.0, 6.001, 6.002, 6.003), ele = null,
            surfaces = List(4) { SurfaceKind.UNKNOWN },
            surfaceProvider = SurfaceProviders.OPEN_STREET_MAP,
            surfaceKnown = known.toBooleanArray(), surfaceComplete = false)
        val reversed = route.reversed("r-inv")
        assertTrue(reversed.surfaceKnown.all { it })
        assertTrue(reversed.surfaceComplete)
        assertEquals(reversed.surfaceKnown.all { it }, reversed.surfaceComplete)
    }

    @Test
    fun lectureInverseRecalculeCompleteSansContradictionAvecLeMasque() {
        val fingerprint = SurfaceFingerprint.of("<gpx>complete-inverse</gpx>")
        val known = listOf(false, true, true, true)
        val json = SurfaceStorage.encode(List(4) { SurfaceKind.UNKNOWN }, fingerprint,
            SurfaceProviders.OPEN_STREET_MAP, known, complete = false)
        val backward = SurfaceStorage.decode(json, 4, fingerprint, reversed = true)!!
        assertTrue(backward.known.all { it })
        assertTrue(backward.complete)
        assertEquals(backward.known.all { it }, backward.complete)
    }

    @Test
    fun cacheRestaureLesValeursConnuesQuandLeTrackCourantNeContientQueDesTrous() {
        val lat = doubleArrayOf(45.0, 45.001, 45.002)
        val lon = doubleArrayOf(6.0, 6.001, 6.002)
        val empty = SurfaceSelection(List(3) { SurfaceKind.UNKNOWN }, null,
            List(3) { false }, complete = false)
        val cached = SurfaceSelection(
            listOf(SurfaceKind.ASPHALT, SurfaceKind.UNKNOWN, SurfaceKind.UNKNOWN),
            SurfaceProviders.OPEN_STREET_MAP, listOf(true, false, false), complete = false)
        val restored = SurfaceSources.restore(lat, lon,
            empty.surfaces, empty.provider, lat.copyOf(), lon.copyOf(),
            cached.surfaces, cached.provider,
            empty.known, cached.known, empty.complete, cached.complete)
        assertEquals(cached, restored)
    }

    @Test
    fun fetchOsmTardifNeRemplacePasKomootPresent() {
        val lat = doubleArrayOf(45.0, 45.001, 45.002)
        val lon = doubleArrayOf(6.0, 6.001, 6.002)
        val komoot = listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.DIRT)
        val osm = listOf(SurfaceKind.ASPHALT, SurfaceKind.ASPHALT, SurfaceKind.ASPHALT)
        assertEquals(null, SurfaceSources.chooseFetched(lat, lon,
            komoot, SurfaceProviders.KOMOOT, osm, SurfaceProviders.OPEN_STREET_MAP))
        assertEquals(SurfaceSelection(osm, SurfaceProviders.OPEN_STREET_MAP),
            SurfaceSources.chooseFetched(lat, lon, emptyList(), null,
                osm, SurfaceProviders.OPEN_STREET_MAP))
        assertEquals(SurfaceSelection(komoot, SurfaceProviders.KOMOOT),
            SurfaceSources.chooseFetched(lat, lon, osm, SurfaceProviders.OPEN_STREET_MAP,
                komoot, SurfaceProviders.KOMOOT))
    }

    @Test
    fun reponseOverpassRefuseeSiRouteReimporteePendantFetch() {
        val request = coordinates(45.0, 45.001, 45.002)
        val fingerprint = SurfaceFingerprint.of("<gpx>generation-1</gpx>")
        val sameCoordinatesNewGeneration = SurfaceFingerprint.of("<gpx>generation-2-meme-points</gpx>")
        val newCoordinates = coordinates(46.0, 46.001, 46.002)

        assertTrue(SurfaceSources.canSaveFetched(request.lat, request.lon, fingerprint,
            request, fingerprint, null, null))
        // Même nombre de points et mêmes coordonnées, mais le GPX a été réimporté : génération différente.
        assertFalse(SurfaceSources.canSaveFetched(request.lat, request.lon, fingerprint,
            request, sameCoordinatesNewGeneration, null, null))
        // Nouveau tracé de même taille : les coordonnées doivent aussi correspondre.
        assertFalse(SurfaceSources.canSaveFetched(request.lat, request.lon, fingerprint,
            newCoordinates, fingerprint, null, null))
        // Un nouveau fichier Komoot prime, même si sa génération et ses points sont identiques.
        assertFalse(SurfaceSources.canSaveFetched(request.lat, request.lon, fingerprint,
            request, fingerprint, SurfaceProviders.KOMOOT, null))
        assertFalse(SurfaceSources.canSaveFetched(request.lat, request.lon, fingerprint,
            request, fingerprint, null, SurfaceProviders.KOMOOT))
        // Une génération inconnue ou un Route supprimé ne peut pas être validé.
        assertFalse(SurfaceSources.canSaveFetched(request.lat, request.lon, null,
            request, fingerprint, null, null))
        assertFalse(SurfaceSources.canSaveFetched(request.lat, request.lon, fingerprint,
            null, fingerprint, null, null))

        // Routes.load("r-inv") retourne déjà les coordonnées inversées, comme request.track :
        // il ne faut donc pas appliquer une seconde inversion dans ce contrôle.
        val loadedReverse = request.reversed()
        assertTrue(SurfaceSources.canSaveFetched(loadedReverse.lat, loadedReverse.lon, fingerprint,
            loadedReverse, fingerprint, null, null))
        assertFalse(SurfaceSources.canSaveFetched(request.lat, request.lon, fingerprint,
            loadedReverse, fingerprint, null, null))

        // Dernier contrôle au moment de l'écriture : un remplacement entre-temps change l'empreinte.
        assertTrue(SurfaceSources.fingerprintMatchesWrite(fingerprint, fingerprint))
        assertFalse(SurfaceSources.fingerprintMatchesWrite(fingerprint, sameCoordinatesNewGeneration))
        assertTrue(SurfaceSources.fingerprintMatchesWrite(null, sameCoordinatesNewGeneration))
    }

    @Test
    fun cycleDirectInverseDirectConserveToutesLesCouleursGeographiques() {
        val forward = listOf(SurfaceKind.UNKNOWN, SurfaceKind.ASPHALT,
            SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.DIRT)
        val backward = Surfaces.reversed(forward)
        val roundTrip = Surfaces.reversed(backward)
        assertEquals(forward.drop(1), roundTrip.drop(1))
        for (interval in 0 until forward.size - 1) {
            assertEquals(forward[interval + 1], backward[forward.size - 1 - interval])
            assertEquals(forward[interval + 1], roundTrip[interval + 1])
        }
        // Seule la valeur du point initial, sans distance, peut changer lors de l'aller-retour.
        assertEquals(listOf(forward.first()) + roundTrip.drop(1), forward)
    }

    @Test
    fun legendeSurfaceNeDepasseJamaisLespaceDisponible() {
        // Il reste 20 px : la légende est bornée à 20 px, sans plancher de 48 px.
        // Les chips sont mesurés séparément et ne sont jamais ramenés à zéro par ce calcul.
        val available = 20
        val tiny = boundedSurfaceLegendHeight(
            rootHeight = 200, topPadding = 20, bottomPadding = 10,
            chipsHeight = 40, legendTopMargin = 8,
            bottomInfoHeight = 50, bottomInfoMargin = 40,
            extraReserve = 12, contentHeight = 500)
        assertEquals(available, tiny)
        assertTrue(tiny <= available)

        // Un contenu court garde sa hauteur naturelle lorsque l'espace suffit.
        assertEquals(30, boundedSurfaceLegendHeight(
            800, 20, 10, 40, 8, 50, 40, 12, 30))
        assertEquals(80, boundedSurfaceLegendHeight(
            800, 20, 10, 40, 8, 50, 40, 12, 80))

        // Seul un espace réellement nul replie la légende ; un contenu absent reste à zéro.
        assertEquals(0, boundedSurfaceLegendHeight(
            180, 20, 10, 40, 8, 50, 40, 12, 500))
        assertEquals(0, boundedSurfaceLegendHeight(
            800, 20, 10, 40, 8, 50, 40, 12, -1))
    }

    @Test
    fun preparationSignaleLesDonneesInvalidesSansMasquerUnBug() {
        val invalid = SurfacePreparation.attempt<Int> {
            throw SurfaceDataException("masque invalide")
        }
        assertTrue(invalid.isFailure)
        assertEquals(SurfacePreparation.UNAVAILABLE_MESSAGE,
            SurfacePreparation.message(invalid.exceptionOrNull()!!))

        val bug = IllegalStateException("index invalide")
        try {
            SurfacePreparation.attempt<Unit> { throw bug }
            org.junit.Assert.fail("Un bug de programmation doit être relancé")
        } catch (expected: IllegalStateException) {
            assertEquals(bug, expected)
        }
        try {
            SurfacePreparation.attempt<Unit> { throw IllegalArgumentException("bug") }
            org.junit.Assert.fail("Une IllegalArgumentException générique n'est pas une donnée invalide")
        } catch (expected: IllegalArgumentException) {
            assertEquals("bug", expected.message)
        }
        val local = OsmSurfacesException("section incompatible", kind = OsmSurfacesException.Kind.LOCAL)
        try {
            SurfacePreparation.attempt<Unit> { throw local }
            org.junit.Assert.fail("Une erreur LOCAL de programmation ne doit pas être avalée")
        } catch (expected: OsmSurfacesException) {
            assertEquals(local, expected)
        }
    }

    @Test
    fun preparationCaptureInputEtTooLongMaisPasLesErreursReseau() {
        listOf(OsmSurfacesException.Kind.INPUT, OsmSurfacesException.Kind.TOO_LONG).forEach { kind ->
            val error = OsmSurfacesException("données invalides", kind = kind)
            val result = SurfacePreparation.attempt<String> { throw error }
            assertTrue(result.isFailure)
            assertEquals(error, result.exceptionOrNull())
        }
        val network = OsmSurfacesException("réseau", kind = OsmSurfacesException.Kind.NETWORK)
        try {
            SurfacePreparation.attempt<Unit> { throw network }
            org.junit.Assert.fail("Une erreur réseau ne doit pas être prise pour un revêtement invalide")
        } catch (expected: OsmSurfacesException) {
            assertEquals(network, expected)
        }
    }

    @Test
    fun lecturePleinEcranConserveLeCacheMaisJamaisLErreurCommeSucces() {
        val error = SurfaceDataException("revêtements invalides")
        val loaded = SurfacePreparation.attempt<String> { throw error }
        val withCache = SurfacePreparation.read(loaded, "tracé cached", fullScreen = true)
        assertEquals("tracé cached", withCache.value)
        assertEquals(error, withCache.error)
        assertEquals(SurfacePreparation.UNAVAILABLE_MESSAGE,
            SurfacePreparation.message(withCache.error!!))

        val withoutCache = SurfacePreparation.read(loaded, null, fullScreen = true)
        assertEquals(null, withoutCache.value)
        assertEquals(error, withoutCache.error)
    }

    @Test
    fun lecturePleinEcranSignaleInputEtTooLongSansLesConvertirEnSucces() {
        listOf(OsmSurfacesException.Kind.INPUT, OsmSurfacesException.Kind.TOO_LONG).forEach { kind ->
            val error = OsmSurfacesException("données invalides", kind = kind)
            val read = SurfacePreparation.read(
                Result.failure<String>(error), "tracé cached", fullScreen = true)
            assertEquals("tracé cached", read.value)
            assertEquals(error, read.error)
            assertEquals(SurfacePreparation.UNAVAILABLE_MESSAGE,
                SurfacePreparation.message(read.error!!))
        }
    }

    @Test
    fun lectureHistoriqueRelanceMemeUneErreurDeSurfaces() {
        val error = SurfaceDataException("revêtements invalides")
        val loaded = SurfacePreparation.attempt<String> { throw error }
        try {
            SurfacePreparation.read(loaded, "tracé cached", fullScreen = false)
            org.junit.Assert.fail("get ne doit pas avaler SurfaceDataException")
        } catch (expected: SurfaceDataException) {
            assertEquals(error, expected)
        }
    }

    @Test
    fun lecturePleinEcranRelanceLesErreursGeneriquesEtLocales() {
        val generic = IllegalArgumentException("GPX ou bug générique")
        try {
            SurfacePreparation.read(Result.failure<String>(generic), "cached", fullScreen = true)
            org.junit.Assert.fail("Une IllegalArgumentException générique doit être relancée")
        } catch (expected: IllegalArgumentException) {
            assertEquals(generic, expected)
        }

        val local = OsmSurfacesException("section incompatible",
            kind = OsmSurfacesException.Kind.LOCAL)
        try {
            SurfacePreparation.read(Result.failure<String>(local), "cached", fullScreen = true)
            org.junit.Assert.fail("Une erreur LOCAL doit être relancée")
        } catch (expected: OsmSurfacesException) {
            assertEquals(local, expected)
        }
    }

    @Test
    fun lectureReussieNeConserveNiCacheNiErreur() {
        val read = SurfacePreparation.read(Result.success("nouveau"), "cached", fullScreen = true)
        assertEquals("nouveau", read.value)
        assertEquals(null, read.error)
    }

    @Test
    fun masqueDeRouteIncoherentEstUneErreurDeDonneesCapturee() {
        val invalid = SurfacePreparation.attempt {
            Route("r", "Test", "GPX",
                doubleArrayOf(45.0, 45.001), doubleArrayOf(6.0, 6.001), null,
                listOf(SurfaceKind.ASPHALT), surfaceKnown = BooleanArray(0))
        }
        assertTrue(invalid.isFailure)
        assertTrue(invalid.exceptionOrNull() is SurfaceDataException)
        assertEquals(SurfacePreparation.UNAVAILABLE_MESSAGE,
            SurfacePreparation.message(invalid.exceptionOrNull()!!))
    }

    @Test
    fun attachementIncoherentEstRefuseSansPublierUnFauxEtat() {
        val initial = SurfaceAttachment.validated(2,
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL), SurfaceProviders.OPEN_STREET_MAP,
            listOf(true, false), complete = false)
        assertEquals(listOf(true, false), initial.known)
        assertFalse(initial.complete)

        val invalid = SurfacePreparation.attempt {
            SurfaceAttachment.validated(2, listOf(SurfaceKind.DIRT, SurfaceKind.DIRT),
                SurfaceProviders.OPEN_STREET_MAP, listOf(false, false), complete = true)
        }
        assertTrue(invalid.exceptionOrNull() is SurfaceDataException)
        // Le résultat précédent reste intact : l'appelant ne publie qu'un validated réussi.
        assertEquals(listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL), initial.surfaces)
        assertEquals(listOf(true, false), initial.known)
        assertFalse(initial.complete)
    }

    @Test
    fun absenceDeRevetementAccepteUnMasqueVideSurUnTraceNonVide() {
        val selection = SurfaceAttachment.validated(3, emptyList(), null, emptyList(), false)
        assertEquals(SurfaceSelection(emptyList(), null, emptyList(), false), selection)
    }

    @Test
    fun valeursAligneesAvecMasqueVideSontRefusees() {
        val invalid = SurfacePreparation.attempt {
            SurfaceAttachment.validated(3, List(3) { SurfaceKind.ASPHALT },
                SurfaceProviders.OPEN_STREET_MAP, emptyList(), null)
        }
        assertTrue(invalid.exceptionOrNull() is SurfaceDataException)
    }

    @Test
    fun masqueNonVideMalAligneResteRefuseMemeSansValeurs() {
        val invalid = SurfacePreparation.attempt {
            SurfaceAttachment.validated(3, emptyList(), null, listOf(true), null)
        }
        assertTrue(invalid.exceptionOrNull() is SurfaceDataException)
    }

    @Test
    fun restaurationDuPleinEcranAttacheUneAbsenceDeRevetementSansErreur() {
        val lat = doubleArrayOf(45.0, 45.001, 45.002)
        val lon = doubleArrayOf(6.0, 6.001, 6.002)
        val restored = SurfaceSources.restore(lat, lon, emptyList(), null,
            lat.copyOf(), lon.copyOf(), emptyList(), null,
            known = emptyList(), cachedKnown = emptyList(),
            complete = false, cachedComplete = false)
        val attached = SurfacePreparation.attempt {
            SurfaceAttachment.validated(lat.size, restored.surfaces, restored.provider,
                restored.known, restored.complete)
        }
        assertTrue(attached.isSuccess)
        assertEquals(SurfaceSelection(emptyList(), null, emptyList(), false), attached.getOrThrow())
    }

    @Test
    fun restaurationInvalideDuPleinEcranEstSignaleeCommeDonneeInvalide() {
        val lat = doubleArrayOf(45.0, 45.001, 45.002)
        val lon = doubleArrayOf(6.0, 6.001, 6.002)
        val values = List(3) { SurfaceKind.ASPHALT }
        val restored = SurfaceSources.restore(lat, lon,
            values, SurfaceProviders.OPEN_STREET_MAP, lat.copyOf(), lon.copyOf(),
            emptyList(), null,
            known = emptyList(), cachedKnown = emptyList(),
            complete = false, cachedComplete = false)
        assertEquals(values, restored.surfaces)
        assertTrue(restored.known.isEmpty())

        val attached = SurfacePreparation.attempt {
            SurfaceAttachment.validated(lat.size, restored.surfaces, restored.provider,
                restored.known, restored.complete)
        }
        assertTrue(attached.exceptionOrNull() is SurfaceDataException)
        assertEquals(SurfacePreparation.UNAVAILABLE_MESSAGE,
            SurfacePreparation.message(attached.exceptionOrNull()!!))
    }

    @Test
    fun restaurationPartielleDuPleinEcranResteAcceptee() {
        val lat = doubleArrayOf(45.0, 45.001, 45.002)
        val lon = doubleArrayOf(6.0, 6.001, 6.002)
        val cached = SurfaceSelection(
            listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.UNKNOWN),
            SurfaceProviders.OPEN_STREET_MAP, listOf(true, true, false), false)
        val restored = SurfaceSources.restore(lat, lon, emptyList(), null,
            lat.copyOf(), lon.copyOf(), cached.surfaces, cached.provider,
            known = emptyList(), cachedKnown = cached.known,
            complete = false, cachedComplete = false)
        val attached = SurfacePreparation.attempt {
            SurfaceAttachment.validated(lat.size, restored.surfaces, restored.provider,
                restored.known, restored.complete)
        }
        assertTrue(attached.isSuccess)
        assertEquals(cached, attached.getOrThrow())
    }

    @Test
    fun empreinteChangeAvecLeGpxEtContientLaTaille() {
        val first = SurfaceFingerprint.of("<gpx>un</gpx>")
        val same = SurfaceFingerprint.of("<gpx>un</gpx>")
        val replaced = SurfaceFingerprint.of("<gpx>deux</gpx>")
        assertEquals(first, same)
        assertEquals("<gpx>un</gpx>".toByteArray().size, first.size)
        assertEquals(64, first.sha256.length)
        assertFalse(first == replaced)
        assertTrue(first.sha256.matches(Regex("[0-9a-f]{64}")))
    }
}
