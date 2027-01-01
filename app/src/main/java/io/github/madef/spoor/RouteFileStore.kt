package io.github.madef.spoor

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/** Contenu GPX lu par [RouteFileStore], sans dépendance au parseur Android. */
class RouteGpx(
    val name: String?,
    val lat: DoubleArray,
    val lon: DoubleArray,
    val ele: DoubleArray?,
)

/**
 * Fichiers d'un itinéraire (GPX, fond de carte et revêtements), sérialisés par fichier logique.
 * Le verrou est partagé par toutes les instances portant sur le même répertoire : une réponse
 * Overpass ne peut donc pas lire un GPX, laisser un import écrire le suivant, puis écrire son JSON.
 * [parseGpx] est injecté pour tester les vrais fichiers sous JVM sans Android.
 * [beforeSurfaceWrite] est un point d'interlaçage réservé aux tests de concurrence ; la production
 * utilise la valeur null et ne suspend jamais une écriture sous le verrou.
 */
class RouteFileStore(
    private val dir: File,
    private val parseGpx: (String) -> RouteGpx,
    internal val beforeSurfaceWrite: ((String, SurfaceFingerprint) -> Unit)? = null,
) {
    class ImportResult(val route: Route, val replaced: Boolean)

    private val canonicalDir = dir.apply { mkdirs() }.canonicalFile

    fun importGpx(
        gpx: String,
        fallbackName: String,
        source: String,
        id: String,
        surfaceSegments: List<SurfaceSegment> = emptyList(),
        perPointSurfaces: List<SurfaceKind> = emptyList(),
        surfaceProvider: String? = null,
        displayedCoordinates: SurfaceCoordinates? = null,
    ): ImportResult = withLock(id) {
        val p = parseGpx(gpx)
        val fingerprint = SurfaceFingerprint.of(gpx)
        val gpxFile = File(canonicalDir, "$id.gpx")
        val previousGpx = runCatching { gpxFile.readText() }.getOrNull()
        val previousFingerprint = previousGpx?.let { SurfaceFingerprint.of(it) }
        val previous = if (previousFingerprint == fingerprint) {
            readSurfaceFile(id, previousGpx, fingerprint = fingerprint)
        } else null
        val decision = SurfaceSources.decideImport(SurfaceCoordinates(p.lat, p.lon), fingerprint,
            surfaceSegments, perPointSurfaces, surfaceProvider, displayedCoordinates,
            previousFingerprint, previous)
        val selection = decision.selection
        val route = Route(id, p.name ?: fallbackName, source, p.lat, p.lon, p.ele,
            selection.surfaces, selection.provider, fingerprint)

        // GPX et JSON forment une seule opération vis-à-vis des autres fils utilisant ce store.
        gpxFile.writeText(gpx)
        File(canonicalDir, "carte-$id.bin").delete()
        when {
            decision.supplied -> writeSurfaces(id, selection.surfaces, fingerprint, selection.provider)
            previousGpx != gpx -> surfaceFile(id).delete()
        }
        ImportResult(route, previousGpx != gpx)
    }

    /**
     * Écrit les revêtements dans le sens GPX sous le même verrou que [importGpx]. Si
     * [expectedFingerprint] est fourni (réponse Overpass), la génération et l'absence de nouveau
     * revêtement Komoot sont revérifiées ici, après acquisition du verrou, pas seulement par l'UI.
     */
    fun saveSurfaces(
        id: String,
        surfaces: List<SurfaceKind>,
        surfaceProvider: String? = null,
        expectedFingerprint: SurfaceFingerprint? = null,
    ): Boolean = withLock(id) {
        val fileId = id.removeSuffix("-inv")
        val gpx = runCatching { File(canonicalDir, "$fileId.gpx").readText() }.getOrNull()
            ?: return@withLock false
        val fingerprint = SurfaceFingerprint.of(gpx)
        if (!SurfaceSources.fingerprintMatchesWrite(expectedFingerprint, fingerprint)) {
            return@withLock false
        }
        val parsed = runCatching { parseGpx(gpx) }.getOrNull() ?: return@withLock false
        if (surfaces.size != parsed.lat.size) return@withLock false
        if (expectedFingerprint != null) {
            val current = readSurfaceFile(id, gpx, parsed, fingerprint)
            if (SurfaceProviders.normalize(current?.provider) == SurfaceProviders.KOMOOT) {
                return@withLock false
            }
        }
        val stored = if (id.endsWith("-inv")) Surfaces.reversed(surfaces) else surfaces
        writeSurfaces(id, stored, fingerprint,
            SurfaceProviders.normalize(surfaceProvider, surfaces.isNotEmpty()))
    }

    fun loadSurfaces(id: String): List<SurfaceKind> = withLock(id) {
        readSurfaceFile(id)?.surfaces.orEmpty()
    }

    fun loadSurfaceProvider(id: String): String? = withLock(id) {
        readSurfaceFile(id)?.provider
    }

    /** Lit GPX et JSON sous le verrou, puis applique au plus une inversion pour "-inv". */
    fun load(id: String, fallbackName: String, source: String): Route? = withLock(id) {
        val fileId = id.removeSuffix("-inv")
        val gpx = runCatching { File(canonicalDir, "$fileId.gpx").readText() }.getOrNull()
            ?: return@withLock null
        val parsed = runCatching { parseGpx(gpx) }.getOrNull() ?: return@withLock null
        val fingerprint = SurfaceFingerprint.of(gpx)
        val stored = readSurfaceFile(fileId, gpx, parsed, fingerprint)
        val base = Route(fileId, parsed.name ?: fallbackName, source,
            parsed.lat, parsed.lon, parsed.ele, stored?.surfaces.orEmpty(), stored?.provider, fingerprint)
        if (id.endsWith("-inv")) base.reversed(id) else base
    }

    fun deleteFiles(id: String) = withLock(id) {
        val fileId = id.removeSuffix("-inv")
        File(canonicalDir, "$fileId.gpx").delete()
        File(canonicalDir, "carte-$fileId.bin").delete()
        surfaceFile(fileId).delete()
    }

    private fun writeSurfaces(
        id: String,
        surfaces: List<SurfaceKind>,
        fingerprint: SurfaceFingerprint,
        provider: String?,
    ): Boolean {
        beforeSurfaceWrite?.invoke(id, fingerprint)
        val json = SurfaceStorage.encode(surfaces, fingerprint, provider)
        return runCatching { surfaceFile(id).writeText(json) }.isSuccess
    }

    /** Appelé avec le verrou de [id] déjà détenu. */
    private fun readSurfaceFile(
        id: String,
        gpx: String? = null,
        parsed: RouteGpx? = null,
        fingerprint: SurfaceFingerprint? = null,
    ): StoredSurfaceData? {
        val fileId = id.removeSuffix("-inv")
        val text = gpx ?: runCatching { File(canonicalDir, "$fileId.gpx").readText() }.getOrNull()
            ?: return null
        val print = fingerprint ?: SurfaceFingerprint.of(text)
        val points = parsed ?: runCatching { parseGpx(text) }.getOrNull() ?: return null
        val json = runCatching { surfaceFile(fileId).readText() }.getOrNull() ?: return null
        return runCatching {
            SurfaceStorage.decode(json, points.lat.size, print, reversed = id.endsWith("-inv"))
        }.getOrNull()
    }

    private fun surfaceFile(id: String) =
        File(canonicalDir, "revetement-${id.removeSuffix("-inv")}.json")

    private fun <T> withLock(id: String, block: () -> T): T {
        val lock = locks.computeIfAbsent(File(canonicalDir, id.removeSuffix("-inv")).path) {
            ReentrantLock()
        }
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    companion object {
        /** Une seule file de verrous par chemin canonical et fileId, commune à toutes les instances. */
        private val locks = ConcurrentHashMap<String, ReentrantLock>()
    }
}
