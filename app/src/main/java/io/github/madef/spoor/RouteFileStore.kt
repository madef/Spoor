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
        perPointSurfaceKnown: List<Boolean>? = null,
        surfacesComplete: Boolean? = null,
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
            previousFingerprint, previous, perPointSurfaceKnown ?: List(perPointSurfaces.size) { true },
            surfacesComplete ?: (perPointSurfaceKnown?.isNotEmpty() == true && perPointSurfaceKnown.all { it }))
        val selection = decision.selection
        val suppliedKnown = if (!decision.supplied && previousGpx == gpx && previous != null) {
            previous.known // Réimport sans nouvel apport : le masque relu reste celui du fichier.
        } else {
            perPointSurfaceKnown?.takeIf {
                it.size == selection.surfaces.size && selection.surfaces.isNotEmpty()
            } ?: List(selection.surfaces.size) { true }
        }
        val known = if (selection.provider == SurfaceProviders.KOMOOT) {
            List(selection.surfaces.size) { true } // Des tronçons Komoot sont toujours une donnée complète.
        } else {
            suppliedKnown
        }
        val complete = if (selection.provider == SurfaceProviders.KOMOOT) true else {
            if (!decision.supplied && previousGpx == gpx && previous != null) previous.complete
            else surfacesComplete ?: (known.isNotEmpty() && known.all { it })
        }
        if (complete != (known.isNotEmpty() && known.all { it })) {
            throw SurfaceDataException("État complet contredit par le masque de revêtement")
        }
        val route = Route(id, p.name ?: fallbackName, source, p.lat, p.lon, p.ele,
            selection.surfaces, selection.provider, fingerprint,
            known.toBooleanArray(), complete)

        // GPX et JSON forment une seule opération vis-à-vis des autres fils utilisant ce store.
        gpxFile.writeText(gpx)
        File(canonicalDir, "carte-$id.bin").delete()
        when {
            decision.supplied -> writeSurfaces(id, selection.surfaces, fingerprint, selection.provider, known, complete)
            previousGpx != gpx -> surfaceFile(id).delete() // Nouveau GPX : anciennes sections invalidées.
        }
        ImportResult(route, previousGpx != gpx)
    }

    /**
     * Écrit les revêtements dans le sens GPX sous le même verrou que [importGpx]. Si
     * [expectedFingerprint] est fourni (réponse Overpass), la génération et l'absence de nouveau
     * revêtement Komoot sont revérifiées ici, après acquisition du verrou, pas seulement par l'UI.
     * Sans [known], l'ancien comportement de remplacement complet est conservé. Avec un masque
     * partiel, les positions déjà connues du fichier priment et les nouvelles valeurs ne font que
     * compléter les trous : deux écritures successives ne perdent aucune section.
     */
    @JvmOverloads
    fun saveSurfaces(
        id: String,
        surfaces: List<SurfaceKind>,
        surfaceProvider: String? = null,
        expectedFingerprint: SurfaceFingerprint? = null,
        known: List<Boolean>? = null,
        complete: Boolean? = null,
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
        val current = readSurfaceFile(id, gpx, parsed, fingerprint)
        if (SurfaceProviders.normalize(current?.provider) == SurfaceProviders.KOMOOT &&
            SurfaceProviders.normalize(surfaceProvider) != SurfaceProviders.KOMOOT) {
            return@withLock false
        }
        val suppliedKnown = known ?: List(surfaces.size) { true }
        if (suppliedKnown.size != surfaces.size) return@withLock false
        val requestedComplete = complete ?: (suppliedKnown.isNotEmpty() && suppliedKnown.all { it })
        if (requestedComplete != (suppliedKnown.isNotEmpty() && suppliedKnown.all { it })) return@withLock false
        val reversed = id.endsWith("-inv")
        // current est lu avec le même id : surfaces, masque fourni et existant sont dans le même sens.
        val mergedValues: List<SurfaceKind>
        val mergedKnown: List<Boolean>
        if (known == null) {
            mergedValues = surfaces
            mergedKnown = suppliedKnown
        } else {
            // current a été lu avec le même id : il est donc dans le même sens que la requête.
            val existingValues = current?.surfaces ?: List(surfaces.size) { SurfaceKind.UNKNOWN }
            val existingKnown = current?.known ?: List(surfaces.size) { false }
            if (existingValues.size != surfaces.size || existingKnown.size != surfaces.size) return@withLock false
            val values = existingValues.toMutableList()
            val mask = existingKnown.toMutableList()
            for (index in surfaces.indices) {
                if (mask[index] || !suppliedKnown[index]) continue
                values[index] = surfaces[index]
                mask[index] = suppliedKnown[index]
            }
            mergedValues = values
            mergedKnown = mask
        }
        val stored = if (reversed) Surfaces.reversed(mergedValues) else mergedValues
        val storedKnown = if (reversed) Surfaces.reversedKnown(mergedKnown) else mergedKnown
        val storedComplete = storedKnown.isNotEmpty() && storedKnown.all { it }
        writeSurfaces(id, stored, fingerprint,
            SurfaceProviders.normalize(surfaceProvider, mergedKnown.any { it }), storedKnown, storedComplete)
    }

    /**
     * Lit, fusionne et réécrit une section dans la même section critique. Aucune instance concurrente
     * ne peut ainsi écraser la section précédente avec une copie ancienne du fichier.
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
    ): Route? = withLock(id) {
        val fileId = id.removeSuffix("-inv")
        val gpx = runCatching { File(canonicalDir, "$fileId.gpx").readText() }.getOrNull()
            ?: return@withLock null
        val fingerprint = SurfaceFingerprint.of(gpx)
        if (fingerprint != expectedFingerprint) return@withLock null
        val parsed = runCatching { parseGpx(gpx) }.getOrNull() ?: return@withLock null
        val current = readSurfaceFile(fileId, gpx, parsed, fingerprint)
        // Komoot déjà présent prime ; on n'invente jamais une source Komoot pour une réponse OSM.
        if (SurfaceProviders.normalize(current?.provider) == SurfaceProviders.KOMOOT ||
            SurfaceProviders.normalize(provider) == SurfaceProviders.KOMOOT) {
            return@withLock null
        }
        val pointCount = parsed.lat.size
        val directValues = current?.surfaces ?: List(pointCount) { SurfaceKind.UNKNOWN }
        val directKnown = current?.known ?: List(pointCount) { false }
        // readSurfaceFile(fileId) est dans le sens GPX. Pour « -inv », on convertit d'abord le
        // tableau complet dans le sens de la requête : les bornes et les valeurs locales restent
        // ainsi dans le même repère, sans transformation manuelle des indices de section.
        val reversed = id.endsWith("-inv")
        val requestValues = if (reversed) Surfaces.reversed(directValues) else directValues
        val requestKnown = if (reversed) Surfaces.reversedKnown(directKnown) else directKnown
        val merged = OsmSurfaceSections.mergeSection(pointCount, requestValues, requestKnown,
            section, values, queryFrom) ?: return@withLock null
        // Le fichier partagé reste toujours dans le sens GPX, avec la même convention pour le masque.
        val storedValues = if (reversed) Surfaces.reversed(merged.surfaces) else merged.surfaces
        val storedKnown = if (reversed) Surfaces.reversedKnown(merged.known) else merged.known
        val storedComplete = storedKnown.isNotEmpty() && storedKnown.all { it }
        if (!writeSurfaces(fileId, storedValues, fingerprint, merged.provider,
                storedKnown, storedComplete)) return@withLock null
        // L'état vient d'être validé et écrit sous le verrou : inutile de relire et décoder le même
        // JSON une seconde fois pour chaque section ; le GPX est déjà parsé plus haut.
        val base = Route(fileId, parsed.name ?: fallbackName, source, parsed.lat, parsed.lon, parsed.ele,
            storedValues, merged.provider, fingerprint, storedKnown.toBooleanArray(), storedComplete)
        return@withLock if (reversed) base.reversed(id) else base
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
            parsed.lat, parsed.lon, parsed.ele, stored?.surfaces.orEmpty(), stored?.provider, fingerprint,
            stored?.known?.toBooleanArray() ?: BooleanArray(0), stored?.complete ?: false)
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
        known: List<Boolean> = List(surfaces.size) { true },
        complete: Boolean = known.isNotEmpty() && known.all { it },
    ): Boolean {
        beforeSurfaceWrite?.invoke(id, fingerprint)
        val json = SurfaceStorage.encode(surfaces, fingerprint, provider, known, complete)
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
