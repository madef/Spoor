package io.github.madef.spoor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class RouteFileStoreTest {
    private fun temporaryStore(
        beforeSurfaceWrite: ((String, SurfaceFingerprint) -> Unit)? = null,
    ): Pair<File, RouteFileStore> {
        val dir = Files.createTempDirectory("spoor-routes-test").toFile()
        val store = RouteFileStore(dir, parseGpx = ::parseTestGpx,
            beforeSurfaceWrite = beforeSurfaceWrite)
        return dir to store
    }

    @Test
    fun premierImportEtRemplacementEcriventEtRelisentLeJsonHorsLigne() {
        val (dir, store) = temporaryStore()
        try {
            val firstGpx = testGpx("premier", 45.0)
            val firstPoints = parseTestGpx(firstGpx)
            val displayed = SurfaceCoordinates(firstPoints.lat, firstPoints.lon)
            val osm = listOf(SurfaceKind.ASPHALT, SurfaceKind.GRAVEL, SurfaceKind.DIRT)

            // Premier import : aucun ancien fichier GPX/JSON n'existe.
            store.importGpx(firstGpx, "Premier", "Strava", "route-1",
                perPointSurfaces = osm, surfaceProvider = SurfaceProviders.OPEN_STREET_MAP,
                displayedCoordinates = displayed)
            val jsonFile = File(dir, "revetement-route-1.json")
            assertTrue("Le JSON doit exister après le premier import", jsonFile.isFile)
            assertEquals(osm, store.loadSurfaces("route-1"))
            assertEquals(SurfaceProviders.OPEN_STREET_MAP, store.loadSurfaceProvider("route-1"))
            assertEquals(osm, store.load("route-1", "Premier", "Strava")!!.surfaces)

            // Remplacement par un GPX différent, avec des surfaces OSM validées sur ce nouveau GPX.
            val replacementGpx = testGpx("remplacement", 46.0)
            val replacementPoints = parseTestGpx(replacementGpx)
            val replacementOsm = listOf(SurfaceKind.GRASS, SurfaceKind.SAND, SurfaceKind.ROCK)
            store.importGpx(replacementGpx, "Remplacement", "Strava", "route-1",
                perPointSurfaces = replacementOsm, surfaceProvider = SurfaceProviders.OPEN_STREET_MAP,
                displayedCoordinates = SurfaceCoordinates(replacementPoints.lat, replacementPoints.lon))
            assertEquals(replacementOsm, store.loadSurfaces("route-1"))
            assertEquals(replacementGpx, File(dir, "route-1.gpx").readText())
            assertTrue(File(dir, "revetement-route-1.json").readText()
                .contains(SurfaceFingerprint.of(replacementGpx).sha256))

            // Une autre instance relit bien le résultat sauvegardé, sans dépendre du cache mémoire.
            val reopened = RouteFileStore(dir, parseGpx = ::parseTestGpx)
            assertEquals(replacementOsm, reopened.loadSurfaces("route-1"))
            assertEquals(replacementOsm, reopened.load("route-1", "Remplacement", "Strava")!!.surfaces)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resultatOverpassSauvegardeEstReluParUneNouvelleInstanceDansLesDeuxSens() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = testGpx("sans-surfaces", 45.0)
            val imported = store.importGpx(gpx, "Sans surfaces", "GPX", "route-1")
            assertTrue(imported.route.surfaces.isEmpty())
            assertEquals(emptyList<SurfaceKind>(), store.loadSurfaces("route-1"))
            assertFalse(File(dir, "revetement-route-1.json").exists())

            // Trois valeurs distinctes : une inversion naïve ou une double inversion ne donnent
            // pas les couleurs géographiques attendues.
            val fingerprint = SurfaceFingerprint.of(gpx)
            val values = listOf(
                SurfaceKind.ASPHALT, // point initial, sans intervalle
                SurfaceKind.GRAVEL,  // intervalle 0 → 1
                SurfaceKind.DIRT,    // intervalle 1 → 2
            )
            assertTrue(store.saveSurfaces("route-1", values,
                SurfaceProviders.OPEN_STREET_MAP, expectedFingerprint = fingerprint))

            val jsonFile = File(dir, "revetement-route-1.json")
            assertTrue(jsonFile.isFile)
            val json = jsonFile.readText()
            assertTrue(json.contains("\"gpxSize\":${fingerprint.size}"))
            assertTrue(json.contains("\"gpxSha256\":\"${fingerprint.sha256}\""))
            assertTrue(json.contains("\"surfaceProvider\":\"OpenStreetMap\""))

            val reopened = RouteFileStore(dir, parseGpx = ::parseTestGpx)
            assertEquals(values, reopened.loadSurfaces("route-1"))
            assertEquals(SurfaceProviders.OPEN_STREET_MAP, reopened.loadSurfaceProvider("route-1"))
            val forward = reopened.load("route-1", "Sans surfaces", "GPX")!!
            assertEquals(values, forward.surfaces)
            assertEquals(SurfaceProviders.OPEN_STREET_MAP, forward.surfaceProvider)
            assertEquals(fingerprint, forward.gpxFingerprint)

            val backwardValues = Surfaces.reversed(values)
            assertEquals(backwardValues, reopened.loadSurfaces("route-1-inv"))
            assertEquals(SurfaceProviders.OPEN_STREET_MAP,
                reopened.loadSurfaceProvider("route-1-inv"))
            val backward = reopened.load("route-1-inv", "Sans surfaces", "GPX")!!
            assertEquals(backwardValues, backward.surfaces)
            assertEquals(SurfaceProviders.OPEN_STREET_MAP, backward.surfaceProvider)
            assertEquals(forward.lat.toList().asReversed(), backward.lat.toList())
            assertEquals(forward.lon.toList().asReversed(), backward.lon.toList())
            for (interval in 0 until values.size - 1) {
                assertEquals("intervalle géographique $interval",
                    values[interval + 1], backward.surfaces[values.size - 1 - interval])
            }
            assertNotEquals(values.asReversed(), backward.surfaces)
            assertNotEquals(Surfaces.reversed(backwardValues), backward.surfaces)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sauvegardeOsmEtReimportKomootSontSerialisesSurLeMemeVerrou() {
        val writeStarted = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val importStarted = CountDownLatch(1)
        val importFinished = CountDownLatch(1)
        val (dir, osmStore) = temporaryStore { _, _ ->
            writeStarted.countDown()
            assertTrue("Le test doit pouvoir libérer l'écriture", allowWrite.await(5, TimeUnit.SECONDS))
        }
        try {
            val oldGpx = testGpx("ancien", 45.0)
            osmStore.importGpx(oldGpx, "Ancien", "GPX", "route-1")
            val oldFingerprint = SurfaceFingerprint.of(oldGpx)
            val oldOsm = listOf(SurfaceKind.ASPHALT, SurfaceKind.ASPHALT, SurfaceKind.ASPHALT)

            // La sauvegarde détient le verrou après avoir validé l'ancienne génération, puis attend
            // juste avant l'écriture. Le réimport ne doit pas pouvoir écrire son GPX entre-temps.
            val saveResult = AtomicReference<Boolean>()
            val saveFailure = AtomicReference<Throwable>()
            val saver = thread(name = "test-save-osm") {
                try {
                    saveResult.set(osmStore.saveSurfaces("route-1", oldOsm,
                        SurfaceProviders.OPEN_STREET_MAP, expectedFingerprint = oldFingerprint))
                } catch (t: Throwable) {
                    saveFailure.set(t)
                }
            }
            assertTrue(writeStarted.await(5, TimeUnit.SECONDS))

            val newGpx = testGpx("nouveau-komoot", 46.0)
            val newPoints = parseTestGpx(newGpx)
            val komoot = listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.GRAVEL)
            val importer = thread(name = "test-reimport-komoot") {
                importStarted.countDown()
                osmStore.importGpx(newGpx, "Nouveau", "Komoot", "route-1",
                    perPointSurfaces = komoot, surfaceProvider = SurfaceProviders.KOMOOT,
                    displayedCoordinates = SurfaceCoordinates(newPoints.lat, newPoints.lon))
                importFinished.countDown()
            }
            assertTrue(importStarted.await(5, TimeUnit.SECONDS))
            assertFalse("Le réimport doit attendre le verrou de sauvegarde",
                importFinished.await(150, TimeUnit.MILLISECONDS))
            assertEquals(oldGpx, File(dir, "route-1.gpx").readText())

            allowWrite.countDown()
            saver.join(5000)
            importer.join(5000)
            assertTrue(importFinished.await(5, TimeUnit.SECONDS))
            assertEquals(null, saveFailure.get())
            assertEquals(true, saveResult.get())

            // Ordre sérialisé : ancien OSM puis nouveau Komoot. Le résultat final est donc Komoot,
            // avec le JSON et le GPX de la même génération, jamais un mélange des deux.
            val finalRoute = RouteFileStore(dir, parseGpx = ::parseTestGpx).load("route-1", "Nouveau", "Komoot")
            assertNotNull(finalRoute)
            assertEquals(newGpx, File(dir, "route-1.gpx").readText())
            assertEquals(SurfaceFingerprint.of(newGpx), finalRoute!!.gpxFingerprint)
            assertEquals(komoot, finalRoute.surfaces)
            assertEquals(SurfaceProviders.KOMOOT, finalRoute.surfaceProvider)
            assertEquals(komoot, RouteFileStore(dir, parseGpx = ::parseTestGpx).loadSurfaces("route-1"))
            assertEquals(newPoints.lat.toList(), finalRoute.lat.toList())
        } finally {
            allowWrite.countDown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun sauvegardeOsmAttenduePendantReimportKomootEstRefuseeApresLeVerrou() {
        val importWriteStarted = CountDownLatch(1)
        val allowImportWrite = CountDownLatch(1)
        val saveStarted = CountDownLatch(1)
        val saveFinished = CountDownLatch(1)
        val (dir, store) = temporaryStore { id, fingerprint ->
            // Ne bloquer que l'écriture Komoot du réimport, pas celle de l'import initial.
            if (fingerprint == SurfaceFingerprint.of(testGpx("nouveau-komoot", 46.0))) {
                importWriteStarted.countDown()
                assertTrue(allowImportWrite.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            val oldGpx = testGpx("ancien", 45.0)
            store.importGpx(oldGpx, "Ancien", "GPX", "route-1")
            val oldFingerprint = SurfaceFingerprint.of(oldGpx)
            val newGpx = testGpx("nouveau-komoot", 46.0)
            val newPoints = parseTestGpx(newGpx)
            val komoot = listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.GRAVEL)

            // Le réimport a écrit le nouveau GPX sous le verrou et attend avant son JSON Komoot.
            val importer = thread(name = "test-import-before-json") {
                store.importGpx(newGpx, "Nouveau", "Komoot", "route-1",
                    perPointSurfaces = komoot, surfaceProvider = SurfaceProviders.KOMOOT,
                    displayedCoordinates = SurfaceCoordinates(newPoints.lat, newPoints.lon))
            }
            assertTrue(importWriteStarted.await(5, TimeUnit.SECONDS))
            assertEquals(newGpx, File(dir, "route-1.gpx").readText())

            // L'ancienne réponse OSM tente de s'intercaler : elle doit attendre le même verrou.
            val saveResult = AtomicReference<Boolean>()
            val saver = thread(name = "test-old-osm-waits") {
                saveStarted.countDown()
                saveResult.set(store.saveSurfaces("route-1",
                    listOf(SurfaceKind.ASPHALT, SurfaceKind.ASPHALT, SurfaceKind.ASPHALT),
                    SurfaceProviders.OPEN_STREET_MAP, expectedFingerprint = oldFingerprint))
                saveFinished.countDown()
            }
            assertTrue(saveStarted.await(5, TimeUnit.SECONDS))
            assertFalse(saveFinished.await(150, TimeUnit.MILLISECONDS))

            allowImportWrite.countDown()
            importer.join(5000)
            saver.join(5000)
            assertTrue(saveFinished.await(5, TimeUnit.SECONDS))
            assertEquals(false, saveResult.get())

            val finalRoute = RouteFileStore(dir, parseGpx = ::parseTestGpx)
                .load("route-1", "Nouveau", "Komoot")!!
            assertEquals(komoot, finalRoute.surfaces)
            assertEquals(SurfaceProviders.KOMOOT, finalRoute.surfaceProvider)
            assertEquals(SurfaceFingerprint.of(newGpx), finalRoute.gpxFingerprint)
        } finally {
            allowImportWrite.countDown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun reimportTermineAvantLaSauvegardeFaitRefuserLAncienneEmpreinte() {
        val (dir, store) = temporaryStore()
        try {
            val oldGpx = testGpx("ancien", 45.0)
            store.importGpx(oldGpx, "Ancien", "GPX", "route-1")
            val oldFingerprint = SurfaceFingerprint.of(oldGpx)

            val newGpx = testGpx("nouveau-komoot", 46.0)
            val newPoints = parseTestGpx(newGpx)
            val komoot = listOf(SurfaceKind.GRAVEL, SurfaceKind.GRAVEL, SurfaceKind.GRAVEL)
            store.importGpx(newGpx, "Nouveau", "Komoot", "route-1",
                perPointSurfaces = komoot, surfaceProvider = SurfaceProviders.KOMOOT,
                displayedCoordinates = SurfaceCoordinates(newPoints.lat, newPoints.lon))

            val oldOsm = listOf(SurfaceKind.ASPHALT, SurfaceKind.ASPHALT, SurfaceKind.ASPHALT)
            assertFalse(store.saveSurfaces("route-1", oldOsm,
                SurfaceProviders.OPEN_STREET_MAP, expectedFingerprint = oldFingerprint))
            val reloaded = RouteFileStore(dir, parseGpx = ::parseTestGpx).load("route-1", "Nouveau", "Komoot")!!
            assertEquals(komoot, reloaded.surfaces)
            assertEquals(SurfaceProviders.KOMOOT, reloaded.surfaceProvider)
            assertEquals(SurfaceFingerprint.of(newGpx), reloaded.gpxFingerprint)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sectionsSuccessivesFusionneesSurVraisFichiersPuisReluesParUneNouvelleInstance() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = longTestGpx("sections", count = 6)
            val imported = store.importGpx(gpx, "Sections", "GPX", "route-sections").route
            val sections = OsmSurfaceSections.all(imported.lat, imported.lon, imported.cum)
            assertTrue(sections.size >= 2)
            val fingerprint = SurfaceFingerprint.of(gpx)

            val first = sections.first()
            val firstValues = List(first.queryTo - first.queryFrom + 1) { SurfaceKind.ASPHALT }
            val afterFirst = store.mergeSurfaces("route-sections", first, firstValues,
                first.queryFrom, fingerprint)!!
            assertTrue(afterFirst.hasKnownSurfaces())
            assertFalse(afterFirst.hasCompleteSurfaces())
            assertTrue(File(dir, "revetement-route-sections.json").readText().contains("\"version\":4"))
            assertTrue(File(dir, "revetement-route-sections.json").readText().contains("\"known\":"))

            // La reprise ne retient que les plages possédées encore inconnues, pas la section 1.
            val missing = OsmSurfaceSections.plan(afterFirst.lat, afterFirst.lon, afterFirst.cum,
                afterFirst.surfaceKnown.toList(), afterFirst.surfaceComplete)
            assertEquals(sections.drop(1), missing)

            for (section in missing) {
                val values = List(section.queryTo - section.queryFrom + 1) { index ->
                    if (section.queryFrom + index == section.ownedFrom) SurfaceKind.DIRT else SurfaceKind.GRAVEL
                }
                store.mergeSurfaces("route-sections", section, values, section.queryFrom, fingerprint)!!
            }
            val reopened = RouteFileStore(dir, parseGpx = ::parseTestGpx)
                .load("route-sections", "Sections", "GPX")!!
            assertTrue(reopened.hasCompleteSurfaces())
            assertTrue(reopened.surfaceKnown.all { it })
            assertEquals(SurfaceKind.ASPHALT, reopened.surfaces[first.ownedFrom])
            assertEquals(sections.drop(1).flatMap { section ->
                (section.ownedFrom..section.to).map { index ->
                    if (index == section.ownedFrom) SurfaceKind.DIRT else SurfaceKind.GRAVEL
                }
            }, sections.drop(1).flatMap { section ->
                (section.ownedFrom..section.to).map { index -> reopened.surfaces[index] }
            })
            assertEquals(emptyList<OsmSurfaceSections.Section>(), OsmSurfaceSections.plan(
                reopened.lat, reopened.lon, reopened.cum,
                reopened.surfaceKnown.toList(), reopened.surfaceComplete))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fusionEnSensInverseConserveValeursEtMasqueSurLesMêmesIntervalles() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = longTestGpx("inverse-sections", count = 6)
            val direct = store.importGpx(gpx, "Inverse", "GPX", "route-inverse").route
            val backward = direct.reversed("route-inverse-inv")
            val sections = OsmSurfaceSections.all(backward.lat, backward.lon, backward.cum)
            assertTrue(sections.size >= 2)
            val fingerprint = SurfaceFingerprint.of(gpx)
            for ((index, section) in sections.withIndex()) {
                val kind = if (index == 0) SurfaceKind.ASPHALT else SurfaceKind.GRAVEL
                val values = List(section.queryTo - section.queryFrom + 1) { kind }
                store.mergeSurfaces("route-inverse-inv", section, values, section.queryFrom, fingerprint)!!
            }
            val reopened = RouteFileStore(dir, parseGpx = ::parseTestGpx)
            val forward = reopened.load("route-inverse", "Inverse", "GPX")!!
            val reverse = reopened.load("route-inverse-inv", "Inverse", "GPX")!!
            assertTrue(forward.hasCompleteSurfaces())
            assertTrue(reverse.hasCompleteSurfaces())
            assertEquals(Surfaces.reversed(forward.surfaces), reverse.surfaces)
            assertEquals(Surfaces.reversedKnown(forward.surfaceKnown.toList()), reverse.surfaceKnown.toList())
            for (interval in 0 until forward.size - 1) {
                assertEquals(forward.surfaces[interval + 1], reverse.surfaces[forward.size - 1 - interval])
                assertEquals(forward.surfaceKnown[interval + 1], reverse.surfaceKnown[forward.size - 1 - interval])
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun reprisePartielleEnSensInversePreserveLesIntervallesEtSauteLesSectionsPresentes() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = longTestGpx("reprise-inverse", count = 6)
            val direct = store.importGpx(gpx, "Reprise inverse", "GPX", "route-resume").route
            val backward = direct.reversed("route-resume-inv")
            val sections = OsmSurfaceSections.all(backward.lat, backward.lon, backward.cum)
            assertTrue(sections.size >= 3)
            val fingerprint = SurfaceFingerprint.of(gpx)
            val first = sections.first()
            val values = List(first.queryTo - first.queryFrom + 1) { SurfaceKind.ASPHALT }
            store.mergeSurfaces("route-resume-inv", first, values, first.queryFrom, fingerprint)!!

            val reopened = RouteFileStore(dir, parseGpx = ::parseTestGpx)
            val forward = reopened.load("route-resume", "Reprise inverse", "GPX")!!
            val reverse = reopened.load("route-resume-inv", "Reprise inverse", "GPX")!!
            assertTrue(forward.surfaceKnown.any { it })
            assertTrue(reverse.surfaceKnown.any { it })
            assertFalse(forward.hasCompleteSurfaces())
            assertFalse(reverse.hasCompleteSurfaces())
            assertEquals(Surfaces.reversedKnown(forward.surfaceKnown.toList()),
                reverse.surfaceKnown.toList())
            for (interval in 0 until forward.size - 1) {
                assertEquals(forward.surfaceKnown[interval + 1],
                    reverse.surfaceKnown[forward.size - 1 - interval])
            }
            val missing = OsmSurfaceSections.plan(reverse.lat, reverse.lon, reverse.cum,
                reverse.surfaceKnown.toList(), reverse.surfaceComplete)
            assertEquals(sections.drop(1), missing)
            assertFalse(missing.contains(first))
            // Seuls les intervalles sont réversibles, comme pour Surfaces.reversed : aucune connaissance
            // n'est inventée au point initial lors de l'aller-retour de persistance.
            assertEquals(forward.surfaceKnown.last(), reverse.surfaceKnown.first())
            assertEquals(forward.surfaceComplete, reverse.surfaceComplete)
            assertFalse(forward.surfaceComplete)
            assertFalse(reverse.surfaceComplete)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ancienJsonV3ResteEntièrementConnuEtNouveauGpxInvalideLesSections() {
        val (dir, store) = temporaryStore()
        try {
            val oldGpx = testGpx("ancien-v3", 45.0)
            store.importGpx(oldGpx, "Ancien", "GPX", "route-v3")
            val fingerprint = SurfaceFingerprint.of(oldGpx)
            val values = listOf(SurfaceKind.UNKNOWN, SurfaceKind.ASPHALT, SurfaceKind.GRAVEL)
            val legacy = """{"version":3,"gpxSize":${fingerprint.size},"gpxSha256":"${fingerprint.sha256}","surfaceProvider":"OpenStreetMap","segments":[{"from":0,"to":0,"kind":"UNKNOWN"},{"from":1,"to":1,"kind":"ASPHALT"},{"from":2,"to":2,"kind":"GRAVEL"}]}"""
            File(dir, "revetement-route-v3.json").writeText(legacy)
            val old = RouteFileStore(dir, parseGpx = ::parseTestGpx).load("route-v3", "Ancien", "GPX")!!
            assertEquals(values, old.surfaces)
            assertEquals(List(3) { true }, old.surfaceKnown.toList())
            assertTrue(old.hasCompleteSurfaces()) // UNKNOWN v3 est une vraie réponse, pas une attente.

            val replacement = testGpx("nouveau-gpx", 46.0)
            val replaced = store.importGpx(replacement, "Nouveau", "GPX", "route-v3").route
            assertTrue(replaced.surfaces.isEmpty())
            assertFalse(replaced.hasKnownSurfaces())
            assertFalse(File(dir, "revetement-route-v3.json").exists())
            assertNull(store.mergeSurfaces("route-v3", OsmSurfaceSections.all(
                replaced.lat, replaced.lon, replaced.cum).first(),
                List(replaced.size) { SurfaceKind.DIRT }, 0, fingerprint))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fusionRefuseEmpreinteObsolèteEtNécraseJamaisKomoot() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = testGpx("priorites", 45.0, count = 4)
            val route = store.importGpx(gpx, "Priorités", "GPX", "route-priority").route
            val section = OsmSurfaceSections.all(route.lat, route.lon, route.cum).first()
            val values = List(section.queryTo - section.queryFrom + 1) { SurfaceKind.ASPHALT }
            assertNull(store.mergeSurfaces("route-priority", section, values, section.queryFrom,
                SurfaceFingerprint.of("autre generation")))

            val points = parseTestGpx(gpx)
            val komoot = List(points.lat.size) { SurfaceKind.GRAVEL }
            store.importGpx(gpx, "Priorités", "Komoot", "route-priority",
                perPointSurfaces = komoot, surfaceProvider = SurfaceProviders.KOMOOT,
                displayedCoordinates = SurfaceCoordinates(points.lat, points.lon))
            assertNull(store.mergeSurfaces("route-priority", section, values, section.queryFrom,
                SurfaceFingerprint.of(gpx)))
            val current = RouteFileStore(dir, parseGpx = ::parseTestGpx).load("route-priority", "Priorités", "Komoot")!!
            assertEquals(komoot, current.surfaces)
            assertEquals(SurfaceProviders.KOMOOT, current.surfaceProvider)
            assertTrue(current.hasCompleteSurfaces())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importPartielPuisReimportSansApportConserveLeMasque() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = testGpx("import-partiel", 45.0, count = 4)
            val points = parseTestGpx(gpx)
            val coordinates = SurfaceCoordinates(points.lat, points.lon)
            val values = List(points.lat.size) { SurfaceKind.UNKNOWN }
            val known = listOf(true, true, false, false)
            store.importGpx(gpx, "Partiel", "GPX", "route-partial",
                perPointSurfaces = values, surfaceProvider = SurfaceProviders.OPEN_STREET_MAP,
                displayedCoordinates = coordinates, perPointSurfaceKnown = known, surfacesComplete = false)
            val first = RouteFileStore(dir, parseGpx = ::parseTestGpx).load("route-partial", "Partiel", "GPX")!!
            assertEquals(known, first.surfaceKnown.toList())
            assertFalse(first.surfaceComplete)

            store.importGpx(gpx, "Partiel", "GPX", "route-partial")
            val second = RouteFileStore(dir, parseGpx = ::parseTestGpx).load("route-partial", "Partiel", "GPX")!!
            assertEquals(known, second.surfaceKnown.toList())
            assertFalse(second.surfaceComplete)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun saveSurfacesAvecMasqueFusionneLesEcrituresSuccessivesSansPerdreDeSection() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = testGpx("fusion-save", 45.0, count = 5)
            val route = store.importGpx(gpx, "Fusion", "GPX", "route-save").route
            val fingerprint = SurfaceFingerprint.of(gpx)
            val firstValues = List(route.size) { SurfaceKind.UNKNOWN }
            val firstKnown = listOf(true, true, false, false, false)
            assertTrue(store.saveSurfaces("route-save", firstValues, SurfaceProviders.OPEN_STREET_MAP,
                fingerprint, known = firstKnown, complete = false))
            val secondValues = List(route.size) { SurfaceKind.GRAVEL }
            val secondKnown = listOf(false, false, true, true, false)
            assertTrue(store.saveSurfaces("route-save", secondValues, SurfaceProviders.OPEN_STREET_MAP,
                fingerprint, known = secondKnown, complete = false))

            val reopened = RouteFileStore(dir, parseGpx = ::parseTestGpx)
                .load("route-save", "Fusion", "GPX")!!
            assertEquals(listOf(true, true, true, true, false), reopened.surfaceKnown.toList())
            assertEquals(SurfaceKind.UNKNOWN, reopened.surfaces[0])
            assertEquals(SurfaceKind.GRAVEL, reopened.surfaces[2])
            assertEquals(SurfaceKind.GRAVEL, reopened.surfaces[3])
            assertFalse(reopened.hasCompleteSurfaces())
            assertEquals(SurfaceProviders.OPEN_STREET_MAP, reopened.surfaceProvider)

            // Une valeur concurrente sur une position déjà validée ne la remplace pas.
            assertTrue(store.saveSurfaces("route-save", List(route.size) { SurfaceKind.DIRT },
                SurfaceProviders.OPEN_STREET_MAP, fingerprint,
                known = List(route.size) { true }, complete = true))
            val final = RouteFileStore(dir, parseGpx = ::parseTestGpx).load("route-save", "Fusion", "GPX")!!
            assertEquals(SurfaceKind.UNKNOWN, final.surfaces[0])
            assertEquals(SurfaceKind.GRAVEL, final.surfaces[2])
            assertEquals(SurfaceKind.DIRT, final.surfaces[4])
            assertTrue(final.hasCompleteSurfaces())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun saveSurfacesPartielEnSensInverseRelitLeMemeMasqueDansLesDeuxSens() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = testGpx("save-inverse", 45.0, count = 5)
            val direct = store.importGpx(gpx, "Save inverse", "GPX", "route-save").route
            val backward = direct.reversed("route-save-inv")
            val values = List(backward.size) { SurfaceKind.UNKNOWN }
            val known = listOf(true, true, false, true, false)
            assertTrue(store.saveSurfaces("route-save-inv", values, SurfaceProviders.OPEN_STREET_MAP,
                SurfaceFingerprint.of(gpx), known = known, complete = false))
            val reopened = RouteFileStore(dir, parseGpx = ::parseTestGpx)
            val forward = reopened.load("route-save", "Save inverse", "GPX")!!
            val reverse = reopened.load("route-save-inv", "Save inverse", "GPX")!!
            assertEquals(known, reverse.surfaceKnown.toList())
            assertEquals(Surfaces.reversedKnown(known), forward.surfaceKnown.toList())
            assertFalse(forward.hasCompleteSurfaces())
            assertFalse(reverse.hasCompleteSurfaces())
            assertEquals(forward.surfaceComplete, reverse.surfaceComplete)
            for (interval in 0 until forward.size - 1) {
                assertEquals(forward.surfaceKnown[interval + 1],
                    reverse.surfaceKnown[forward.size - 1 - interval])
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun saveSurfacesRefuseMasqueInvalideEtOsmTardifSurKomoot() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = testGpx("save-invalide", 45.0)
            val route = store.importGpx(gpx, "Invalide", "GPX", "route-invalid").route
            val fingerprint = SurfaceFingerprint.of(gpx)
            assertFalse(store.saveSurfaces("route-invalid", List(route.size) { SurfaceKind.ASPHALT },
                SurfaceProviders.OPEN_STREET_MAP, fingerprint, known = listOf(true), complete = false))
            val points = parseTestGpx(gpx)
            val komoot = List(route.size) { SurfaceKind.GRAVEL }
            store.importGpx(gpx, "Invalide", "Komoot", "route-invalid",
                perPointSurfaces = komoot, surfaceProvider = SurfaceProviders.KOMOOT,
                displayedCoordinates = SurfaceCoordinates(points.lat, points.lon))
            assertFalse(store.saveSurfaces("route-invalid", List(route.size) { SurfaceKind.ASPHALT },
                SurfaceProviders.OPEN_STREET_MAP, fingerprint,
                known = List(route.size) { true }, complete = true))
            assertEquals(komoot, RouteFileStore(dir, parseGpx = ::parseTestGpx)
                .load("route-invalid", "Invalide", "Komoot")!!.surfaces)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun grandGpxReelOuvertPuisDecoupeSansException() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = longTestGpx("grand-gpx", count = 34, stepM = 3_000.0)
            val route = store.importGpx(gpx, "Grand", "GPX", "route-grand").route
            val loaded = RouteFileStore(dir, parseGpx = ::parseTestGpx)
                .load("route-grand", "Grand", "GPX")!!
            assertEquals(route.size, loaded.size)
            val sections = OsmSurfaceSections.all(loaded.lat, loaded.lon, loaded.cum)
            assertEquals(loaded.size - 1, sections.size)
            assertTrue(sections.all { it.total == sections.size && it.ownedFrom <= it.to })
            val missing = OsmSurfaceSections.plan(loaded.lat, loaded.lon, loaded.cum,
                List(loaded.size) { false }, complete = false)
            assertEquals(sections, missing)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gpxSansRevetementReluPeutEtreAttacheAvecSonMasqueVide() {
        val (dir, store) = temporaryStore()
        try {
            store.importGpx(testGpx("sans-revetement", 45.0), "Sans revêtement", "GPX", "route-empty")
            val loaded = RouteFileStore(dir, parseGpx = ::parseTestGpx)
                .load("route-empty", "Sans revêtement", "GPX")!!
            assertTrue(loaded.size > 0)
            assertTrue(loaded.surfaces.isEmpty())
            assertEquals(0, loaded.surfaceKnown.size)

            val attached = SurfacePreparation.attempt {
                SurfaceAttachment.validated(loaded.size, loaded.surfaces, loaded.surfaceProvider,
                    loaded.surfaceKnown.toList(), loaded.surfaceComplete)
            }
            assertTrue(attached.isSuccess)
            assertEquals(SurfaceSelection(emptyList(), null, emptyList(), false),
                attached.getOrThrow())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ancienJsonValideEtMasqueV4IncoherentSontTraitesSansExceptionFatale() {
        val (dir, store) = temporaryStore()
        try {
            val gpx = testGpx("ancien-masque", 45.0, count = 3)
            store.importGpx(gpx, "Ancien", "GPX", "route-mask")
            val fingerprint = SurfaceFingerprint.of(gpx)
            val jsonFile = File(dir, "revetement-route-mask.json")
            val legacy = """{"version":3,"gpxSize":${fingerprint.size},"gpxSha256":"${fingerprint.sha256}","surfaceProvider":"OpenStreetMap","segments":[{"from":0,"to":2,"kind":"ASPHALT"}]}"""
            jsonFile.writeText(legacy)
            val old = RouteFileStore(dir, parseGpx = ::parseTestGpx)
                .load("route-mask", "Ancien", "GPX")!!
            assertEquals(List(3) { true }, old.surfaceKnown.toList())
            assertTrue(old.hasCompleteSurfaces())

            // Un masque partiel avec complete=true est refusé par le codec, puis ignoré par le store.
            val inconsistent = """{"version":4,"gpxSize":${fingerprint.size},"gpxSha256":"${fingerprint.sha256}","surfaceProvider":"OpenStreetMap","segments":[{"from":0,"to":2,"kind":"ASPHALT"}],"known":"AQ==","complete":true}"""
            jsonFile.writeText(inconsistent)
            val reopened = RouteFileStore(dir, parseGpx = ::parseTestGpx)
                .load("route-mask", "Ancien", "GPX")!!
            assertTrue(reopened.surfaces.isEmpty())
            assertFalse(reopened.hasKnownSurfaces())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun parseTestGpx(text: String): RouteGpx {
        val points = Regex("<trkpt lat=\"([^\"]+)\" lon=\"([^\"]+)\">")
            .findAll(text).map { it.groupValues[1].toDouble() to it.groupValues[2].toDouble() }.toList()
        require(points.size >= 2) { "GPX de test invalide" }
        val name = Regex("<name>([^<]+)</name>").find(text)?.groupValues?.get(1)
        return RouteGpx(name, points.map { it.first }.toDoubleArray(),
            points.map { it.second }.toDoubleArray(), null)
    }

    /** Environ 2,5 km entre chaque point : plusieurs sections réelles avec de vrais fichiers GPX. */
    private fun longTestGpx(name: String, count: Int, stepM: Double = 2_500.0): String {
        val points = (0 until count).joinToString("\n") { index ->
            val eastM = index * stepM
            val lat = 45.0
            val lon = 6.0 + Math.toDegrees(eastM / (6_371_000.0 * kotlin.math.cos(Math.toRadians(lat))))
            "<trkpt lat=\"$lat\" lon=\"$lon\"></trkpt>"
        }
        return "<gpx><trk><name>$name</name><trkseg>\n$points\n</trkseg></trk></gpx>"
    }

    private fun testGpx(name: String, firstLat: Double, count: Int = 3): String {
        val points = (0 until count).joinToString("\n") { i ->
            "<trkpt lat=\"${firstLat + i * 0.001}\" lon=\"${6.0 + i * 0.001}\"></trkpt>"
        }
        return "<gpx><trk><name>$name</name><trkseg>\n$points\n</trkseg></trk></gpx>"
    }
}
