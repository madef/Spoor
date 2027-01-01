package io.github.madef.spoor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OsmSurfaceSectionsTest {
    private val lat0 = 45.0
    private val lon0 = 6.0

    @Test
    fun petitTraceTientEnUneSeuleSection() {
        val (lat, lon, cum) = line(listOf(0.0, 100.0, 1_000.0, 4_999.0))
        val sections = OsmSurfaceSections.plan(lat, lon, cum)
        assertEquals(1, sections.size)
        val section = sections.single()
        assertEquals(1, section.number)
        assertEquals(1, section.total)
        assertEquals(0, section.from)
        assertEquals(3, section.to)
        assertEquals(0.0, section.startM, 0.0)
        assertEquals(4_999.0, section.endM, 0.0)
        assertEquals(5_000.0, OsmSurfaceSections.SECTION_M, 0.0)
    }

    @Test
    fun limiteExacteDeCinqKmResteDansLaPremiereSection() {
        val (lat, lon, cum) = line(listOf(0.0, 2_500.0, 5_000.0, 5_001.0, 10_000.0))
        val sections = OsmSurfaceSections.all(lat, lon, cum)
        assertEquals(2, sections.size)
        assertEquals(2, sections[0].to) // 5 000 m exacts sont inclus, pas reportés.
        assertEquals(5_000.0, sections[0].endM, 0.0)
        assertEquals(2, sections[1].from) // Le point de jonction est partagé.
        assertEquals(3, sections[1].ownedFrom) // Mais il appartient à la première section.
        assertEquals(4, sections[1].to)
        assertEquals(listOf(1, 2), sections.map { it.number })
        assertTrue(sections.all { it.total == 2 })
    }

    @Test
    fun pointsDensesNeCreentPasDeMicroSections() {
        val distances = (0..10_000).map { it.toDouble() }
        val (lat, lon, cum) = line(distances)
        val sections = OsmSurfaceSections.all(lat, lon, cum)
        assertEquals(2, sections.size)
        assertEquals(listOf(0, 5_000), sections.map { it.from })
        assertEquals(listOf(5_000, 10_000), sections.map { it.to })
    }

    @Test
    fun pointsRaresEtLongIntervalleFontToujoursAvancerLePlan() {
        val (lat, lon, cum) = line(listOf(0.0, 12_000.0, 12_100.0))
        val sections = OsmSurfaceSections.all(lat, lon, cum)
        assertEquals(2, sections.size)
        assertEquals(0, sections[0].from)
        assertEquals(1, sections[0].to) // Intervalle de 12 km conservé entier, échantillonné par Overpass.
        assertEquals(12_000.0, sections[0].endM, 0.0)
        assertEquals(1, sections[1].from)
        assertEquals(2, sections[1].to)
        assertTrue(sections.zipWithNext().all { (a, b) -> b.from > a.from || b.to > a.to })
    }

    @Test
    fun chevauchementContientAuMoinsUnPointEtQuaranteMetresGeographiques() {
        val (lat, lon, cum) = line(listOf(0.0, 4_980.0, 5_000.0, 5_020.0, 5_040.0, 10_000.0))
        val sections = OsmSurfaceSections.all(lat, lon, cum)
        assertTrue(sections.size >= 2)
        for ((previous, next) in sections.zipWithNext()) {
            assertEquals(previous.to, next.from)
            assertTrue(next.queryFrom < next.from)
            assertTrue(cum[next.from] - cum[next.queryFrom] >= OsmSurfaceSections.MARGIN_M)
            assertTrue(previous.queryTo > previous.to || previous.to == cum.lastIndex)
            if (previous.to < cum.lastIndex) {
                assertTrue(cum[previous.queryTo] - cum[previous.to] >= OsmSurfaceSections.MARGIN_M)
            }
            assertTrue(next.queryFrom <= previous.queryTo) // Les corridors se recouvrent.
        }
    }

    @Test
    fun sensInverseCouvreLesMemesIntervallesGeographiques() {
        val distances = listOf(0.0, 1_000.0, 5_000.0, 6_000.0, 11_000.0)
        val (lat, lon, cum) = line(distances)
        val forward = OsmSurfaceSections.all(lat, lon, cum)
        val reverseCum = DoubleArray(cum.size) { cum.last() - cum[cum.lastIndex - it] }
        val backward = OsmSurfaceSections.all(lat.reversedArray(), lon.reversedArray(), reverseCum)
        val forwardIntervals = forward.flatMap { section ->
            (section.from..section.to).filter { it > 0 }.map { it - 1 to it }
        }.toSet()
        val backwardIntervals = backward.flatMap { section ->
            (section.from..section.to).filter { it > 0 }.map {
                val geographic = cum.lastIndex - it
                minOf(geographic, geographic + 1) to maxOf(geographic, geographic + 1)
            }
        }.toSet()
        assertEquals(forwardIntervals, backwardIntervals)
        assertEquals(forward.size, backward.size)
    }

    @Test
    fun assemblageSansTrouNiDoublonEtJonctionDejaValideePrioritaire() {
        val (lat, lon, cum) = line(listOf(0.0, 2_000.0, 5_000.0, 7_000.0, 10_000.0))
        val sections = OsmSurfaceSections.all(lat, lon, cum)
        var values = List(lat.size) { SurfaceKind.UNKNOWN }
        var known = List(lat.size) { false }
        for (section in sections) {
            val local = List(section.queryTo - section.queryFrom + 1) { index ->
                val global = section.queryFrom + index
                if (global <= 2) SurfaceKind.ASPHALT else SurfaceKind.GRAVEL
            }
            val merged = OsmSurfaceSections.mergeSection(lat.size, values, known, section, local)!!
            values = merged.surfaces
            known = merged.known
        }
        assertTrue(known.all { it })
        assertEquals(List(lat.size) { SurfaceKind.UNKNOWN }.mapIndexed { index, _ ->
            if (index <= 2) SurfaceKind.ASPHALT else SurfaceKind.GRAVEL
        }, values)
        val covered = sections.flatMap { section -> (section.from..section.to).filter { it > 0 } }
        assertEquals((1 until lat.size).toList(), covered.distinct().sorted())
        assertEquals(covered.distinct().size + sections.size - 1, covered.size) // Seules jonctions partagées.

        // Une nouvelle réponse différente à la jonction ne doit pas créer de faux changement.
        val junction = sections[1]
        val conflicting = List(junction.queryTo - junction.queryFrom + 1) { SurfaceKind.DIRT }
        val again = OsmSurfaceSections.mergeSection(lat.size, values, known, junction, conflicting)!!
        assertEquals(values, again.surfaces)
    }

    @Test
    fun fusionReplaceAuxBonsIndicesGlobauxSansDecalerLesIntervalles() {
        val (lat, lon, cum) = line(listOf(0.0, 1_000.0, 5_000.0, 6_000.0, 10_000.0))
        val section = OsmSurfaceSections.all(lat, lon, cum)[1]
        assertTrue(section.from > 0)
        val local = List(section.queryTo - section.queryFrom + 1) { index ->
            if (section.queryFrom + index == section.from) SurfaceKind.DIRT else SurfaceKind.SAND
        }
        val merged = OsmSurfaceSections.mergeSection(lat.size,
            List(lat.size) { SurfaceKind.UNKNOWN }, List(lat.size) { false }, section, local)!!
        for (i in lat.indices) {
            val expectedKnown = i in section.from..section.to
            assertEquals("connu à $i", expectedKnown, merged.known[i])
            if (expectedKnown) {
                assertEquals(local[i - section.queryFrom], merged.surfaces[i])
            }
        }
        assertNull(OsmSurfaceSections.mergeSection(lat.size,
            List(lat.size) { SurfaceKind.UNKNOWN }, List(lat.size) { false }, section, local.drop(1)))
    }

    @Test
    fun repriseSauteLesSectionsExistantesEtGardeLeursNumeros() {
        val (lat, lon, cum) = line(listOf(0.0, 5_000.0, 10_000.0, 15_000.0))
        val all = OsmSurfaceSections.all(lat, lon, cum)
        assertEquals(3, all.size)
        val known = BooleanArray(lat.size) { index -> index <= all[0].to }.toList()
        val missing = OsmSurfaceSections.plan(lat, lon, cum, known, complete = false)
        assertEquals(all.drop(1), missing)
        assertEquals(listOf(2, 3), missing.map { it.number })
        assertTrue(missing.all { it.total == all.size })
        assertEquals(emptyList<OsmSurfaceSections.Section>(),
            OsmSurfaceSections.plan(lat, lon, cum, List(lat.size) { true }, complete = true))
    }

    @Test
    fun repriseDuneSectionPartielleNeRedemandePasLesAutres() {
        val (lat, lon, cum) = line(listOf(0.0, 5_000.0, 10_000.0, 15_000.0))
        val all = OsmSurfaceSections.all(lat, lon, cum)
        val known = List(lat.size) { index -> index !in all[1].ownedFrom..all[1].to }
        val missing = OsmSurfaceSections.plan(lat, lon, cum, known, complete = false)
        assertEquals(listOf(all[1]), missing)
    }

    @Test
    fun masqueInverseSuitLaConventionDesIntervallesEtPasUnSimpleRetournement() {
        val known = listOf(true, true, false, true, false)
        val reversed = Surfaces.reversedKnown(known)
        assertEquals(listOf(false, false, true, false, true), reversed)
        assertNotEquals(known.asReversed(), reversed)
        for (interval in 0 until known.size - 1) {
            assertEquals(known[interval + 1], reversed[known.lastIndex - interval])
        }
        assertEquals(known.drop(1), Surfaces.reversedKnown(reversed).drop(1))
    }

    @Test
    fun masqueDistingeInconnuOsmChargeDeSectionEnAttente() {
        val cum = doubleArrayOf(0.0, 10.0, 20.0, 40.0)
        val values = listOf(SurfaceKind.UNKNOWN, SurfaceKind.UNKNOWN, SurfaceKind.ASPHALT, SurfaceKind.UNKNOWN)
        val known = listOf(true, true, false, true)
        val colors = Surfaces.alignedColors(4, values, known)
        assertEquals(SurfaceKind.UNKNOWN.color, colors[1])
        assertEquals(Surfaces.NOT_LOADED_COLOR, colors[2])
        assertNotEquals(SurfaceKind.UNKNOWN.color, Surfaces.NOT_LOADED_COLOR)
        assertEquals(listOf(SurfaceKind.UNKNOWN), Surfaces.percentagesByDistance(cum, values, known).map { it.first })
        assertEquals(0.75, Surfaces.percentagesByDistance(cum, values, known).single().second, 0.0)
        assertEquals("Inconnu · 30 m · 75 %", Surfaces.legendLabels(cum, values, known).single().second)
        assertEquals(30.0, Surfaces.knownDistance(cum, known), 0.0)
        assertEquals(10.0, Surfaces.pendingDistance(cum, known), 0.0)
        assertEquals("Pas encore chargé · 10 m · 25 %", Surfaces.pendingLegendLabel(cum, known)!!.second)
        assertTrue(Surfaces.hasKnown(4, values, known))
        assertFalse(Surfaces.isComplete(4, values, known, complete = false))
        assertFalse(Surfaces.hasKnown(4, values, List(4) { false }))
    }

    @Test
    fun progressionEtBoutonsSontDesTextesPursEtBornes() {
        val loading = SurfaceProgress(1, 4, partial = true)
        assertEquals(25, loading.percent)
        assertEquals("Revêtement : section 2/4 · 25 %", SurfaceProgressText.section(loading))
        assertEquals("Revêtement : section 3/4 · 25 %",
            SurfaceProgressText.section(loading.copy(currentSection = 3)))
        assertEquals("Revêtement : 1/4 sections chargées · 25 %", SurfaceProgressText.retained(loading))
        assertEquals("Continuer le revêtement", SurfaceProgressText.retryButton(true))
        assertEquals("Réessayer le revêtement", SurfaceProgressText.retryButton(false))
        assertEquals(100, SurfaceProgress(0, 0, false).percent)
        try {
            SurfaceProgress(3, 2, true)
            fail("Une progression done>total doit être refusée")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("invalide"))
        }
    }

    @Test
    fun entreesVidesEtInvalidesSontTraiteesSansReseau() {
        assertEquals(emptyList<OsmSurfaceSections.Section>(), OsmSurfaceSections.plan(
            doubleArrayOf(), doubleArrayOf(), doubleArrayOf()))
        val single = OsmSurfaceSections.plan(doubleArrayOf(lat0), doubleArrayOf(lon0), doubleArrayOf(0.0))
        assertEquals(1, single.size)
        assertEquals(0, single.single().queryFrom)
        assertEquals(0, single.single().queryTo)
        try {
            OsmSurfaceSections.plan(doubleArrayOf(lat0, lat0), doubleArrayOf(lon0),
                doubleArrayOf(0.0, 1.0))
            fail("Les tableaux doivent être alignés")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("alignées"))
        }
    }

    /** Distances synthétiques exactes ; les coordonnées restent valides et monotones. */
    private fun line(distances: List<Double>): Triple<DoubleArray, DoubleArray, DoubleArray> {
        require(distances.isNotEmpty() && distances.first() == 0.0 && distances.zipWithNext().all { it.first <= it.second })
        val lat = DoubleArray(distances.size) { lat0 }
        val lon = DoubleArray(distances.size) { index -> lon0 + index * 0.00001 }
        return Triple(lat, lon, distances.toDoubleArray())
    }
}
