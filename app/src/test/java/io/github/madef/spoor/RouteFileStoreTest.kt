package io.github.madef.spoor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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

    private fun parseTestGpx(text: String): RouteGpx {
        val points = Regex("<trkpt lat=\"([^\"]+)\" lon=\"([^\"]+)\">")
            .findAll(text).map { it.groupValues[1].toDouble() to it.groupValues[2].toDouble() }.toList()
        require(points.size >= 2) { "GPX de test invalide" }
        val name = Regex("<name>([^<]+)</name>").find(text)?.groupValues?.get(1)
        return RouteGpx(name, points.map { it.first }.toDoubleArray(),
            points.map { it.second }.toDoubleArray(), null)
    }

    private fun testGpx(name: String, firstLat: Double): String {
        val points = (0 until 3).joinToString("\n") { i ->
            "<trkpt lat=\"${firstLat + i * 0.001}\" lon=\"${6.0 + i * 0.001}\"></trkpt>"
        }
        return "<gpx><trk><name>$name</name><trkseg>\n$points\n</trkseg></trk></gpx>"
    }
}
