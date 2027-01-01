package io.github.madef.spoor

import java.security.MessageDigest
import java.util.Locale

/** Catégorie de revêtement, avec sa couleur ARGB utilisable directement par les vues Android. */
enum class SurfaceKind(val label: String, val color: Int) {
    UNKNOWN("Inconnu", 0xFF616161.toInt()),
    PAVED("Revêtu", 0xFFB0BEC5.toInt()),
    ASPHALT("Asphalte", 0xFF64B5F6.toInt()),
    CONCRETE("Béton", 0xFFE0E0E0.toInt()),
    PAVING("Pavés", 0xFFFF8A65.toInt()),
    COMPACTED("Chemin compacté", 0xFFD7CCC8.toInt()),
    GRAVEL("Gravier", 0xFFFFD54F.toInt()),
    DIRT("Terre", 0xFF8D6E63.toInt()),
    GRASS("Herbe", 0xFF81C784.toInt()),
    SAND("Sable", 0xFFFFF59D.toInt()),
    ROCK("Rocailleux", 0xFFCE93D8.toInt()),
    WOOD("Bois", 0xFFBCAAA4.toInt()),
    OTHER("Autre", 0xFFF06292.toInt());

    companion object {
        /** Convertit une valeur Komoot (« sf#asphalt ») ou OSM (« asphalt ») en catégorie. */
        fun fromKomoot(type: String?): SurfaceKind = when (type?.trim()?.lowercase()?.substringAfter('#') ?: "") {
            "asphalt" -> ASPHALT
            "paved", "pavement" -> PAVED
            "concrete", "concrete:lanes", "concrete:plates" -> CONCRETE
            "paving", "paving_stones", "sett", "cobbles", "cobblestone", "cobbles_compact",
            "unhewn_cobblestone" -> PAVING
            "compacted" -> COMPACTED
            "gravel", "fine_gravel", "pebblestone" -> GRAVEL
            "ground", "dirt", "earth", "natural", "mud", "soil" -> DIRT
            "grass", "grass_paver" -> GRASS
            "sand" -> SAND
            "stone", "stones", "rocky", "rock", "rock_slab" -> ROCK
            "wood", "woodchips", "boardwalk", "planks" -> WOOD
            "", "unknown" -> UNKNOWN
            else -> OTHER // Une surface explicite mais non reconnue ne doit pas être déduite du highway.
        }

        /**
         * Convertit les tags OSM. Une [surface] explicite est toujours prioritaire. Sans surface,
         * seul un [tracktype] sur highway=track est exploité : grade 1 = revêtu, grades 2–3 =
         * compacté, grades 4–5 = terre. Le [highway] seul ne permet aucune déduction.
         */
        fun fromOsm(surface: String?, tracktype: String?, highway: String?): SurfaceKind {
            if (!surface.isNullOrBlank()) return fromKomoot(surface)
            val road = highway?.trim()?.lowercase() ?: ""
            if (road != "track") return UNKNOWN
            return when (tracktype?.trim()?.lowercase()) {
                "grade1" -> PAVED
                "grade2", "grade3" -> COMPACTED
                "grade4", "grade5" -> DIRT
                else -> UNKNOWN
            }
        }
    }
}

/** Source des revêtements, enregistrée avec eux pour que l'UI respecte la priorité Komoot. */
object SurfaceProviders {
    const val KOMOOT = "Komoot"
    const val OPEN_STREET_MAP = "OpenStreetMap"
    /** Des revêtements existent, mais leur source est absente ou inconnue (notamment JSON v1). */
    const val UNKNOWN = "Inconnu"

    /** Normalise une source ; null ou une source non reconnue restent null, le sentinel « Inconnu » est conservé. */
    fun normalize(provider: String?): String? = when (provider?.trim()?.lowercase()) {
        "komoot" -> KOMOOT
        "openstreetmap" -> OPEN_STREET_MAP
        "inconnu", "unknown" -> UNKNOWN
        else -> null
    }

    /**
     * Normalise la source en distinguant l'absence de revêtements d'une source inconnue.
     * [hasSurfaces] doit être vrai uniquement si une liste de revêtements existe réellement.
     */
    fun normalize(provider: String?, hasSurfaces: Boolean): String? =
        if (!hasSurfaces) null else normalize(provider) ?: UNKNOWN
}

/**
 * Bornes inclusives [from]..[to]. Pour Komoot, il s'agit d'un tronçon de points à convertir avec
 * [Surfaces.intervalsFromKomoot]. Dans le JSON de Routes, il compresse seulement un tableau déjà
 * aligné sur les intervalles entrants : ne pas lui appliquer une seconde conversion Komoot.
 */
data class SurfaceSegment(val from: Int, val to: Int, val kind: SurfaceKind)

/** Un point Komoot à écrire dans le GPX ; une altitude absente reste absente, comme dans la réponse. */
data class KomootGpxPoint(val lat: Double, val lon: Double, val ele: Double?)

/** Correspondance entre les items Komoot et les points conservés par la relecture du GPX. */
class DeduplicatedCoordinates(
    /** Coordonnées conservées, dans l'ordre du tracé. */
    val coordinates: List<Pair<Double, Double>>,
    /** Indice conservé associé à chaque item Komoot ; les doublons pointent sur leur groupe. */
    val keptIndexBySourceIndex: IntArray,
)

/** Génération du GPX Komoot, isolée pour garantir que tous les items et leurs altitudes sont écrits. */
object KomootGpx {
    fun write(name: String, points: List<KomootGpxPoint>): String {
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"Spoor\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n<trk><name>")
            .append(xml(name)).append("</name><trkseg>\n")
        for (point in points) {
            sb.append("<trkpt lat=\"").append(point.lat).append("\" lon=\"").append(point.lon).append("\">")
            if (point.ele != null) sb.append("<ele>").append(point.ele).append("</ele>")
            sb.append("</trkpt>\n")
        }
        return sb.append("</trkseg></trk>\n</gpx>\n").toString()
    }

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

/** Empreinte du GPX associée aux revêtements sauvegardés, sans coordonnée ni nom dans le JSON. */
data class SurfaceFingerprint(val size: Int, val sha256: String) {
    companion object {
        fun of(gpx: String): SurfaceFingerprint {
            val bytes = gpx.toByteArray(Charsets.UTF_8)
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            return SurfaceFingerprint(bytes.size, hash.joinToString("") { "%02x".format(it) })
        }
    }
}

/**
 * Résultat pur de la lecture d'un fichier de surfaces, avant application du sens demandé.
 * [known] distingue une valeur OSM réellement lue (y compris UNKNOWN) d'un point pas encore chargé.
 * Les anciens JSON sans masque sont entièrement connus. [complete] est persisté explicitement en v4.
 */
data class StoredSurfaceData(
    val surfaces: List<SurfaceKind>,
    val provider: String?,
    val known: List<Boolean> = List(surfaces.size) { true },
    val complete: Boolean = known.isNotEmpty() && known.all { it },
)

/** Surfaces, masque de présence et source choisis par les règles pures d'import et de cache. */
data class SurfaceSelection(
    val surfaces: List<SurfaceKind>,
    val provider: String?,
    val known: List<Boolean> = List(surfaces.size) { true },
    val complete: Boolean = known.isNotEmpty() && known.all { it },
)

/** Validation pure de l'attachement d'un revêtement à un tracé, avant toute publication dans la vue. */
object SurfaceAttachment {
    fun validated(
        pointCount: Int,
        values: List<SurfaceKind>,
        provider: String?,
        known: List<Boolean>?,
        complete: Boolean?,
    ): SurfaceSelection {
        // RouteFileStore représente l'absence de revêtement par deux listes vides, même sur un
        // tracé non vide. Ce couple est une absence de données, pas un masque désaligné.
        if (values.isEmpty() && known?.isEmpty() == true) {
            return SurfaceSelection(emptyList(), null, emptyList(), false)
        }
        if (known != null && known.size != pointCount) {
            throw SurfaceDataException("Il faut un masque de revêtement par point")
        }
        val surfaces = if (values.size == pointCount) values else emptyList()
        val mask = known ?: List(surfaces.size) { true }
        val actualKnown = if (surfaces.isEmpty()) emptyList() else mask
        val actualComplete = if (surfaces.isEmpty()) false else {
            val expected = actualKnown.isNotEmpty() && actualKnown.all { it }
            val state = complete ?: expected
            if (state != expected) throw SurfaceDataException("État de revêtement incomplet incohérent")
            state
        }
        val actualProvider = if (actualKnown.any { it }) SurfaceProviders.normalize(provider, true) else null
        return SurfaceSelection(surfaces, actualProvider, actualKnown, actualComplete)
    }
}

/** Progression pure partagée par le détail, l'aperçu et leurs tests JVM. */
data class SurfaceProgress(
    val done: Int,
    val total: Int,
    val partial: Boolean,
    /** Numéro global de la section en cours ; null quand le chargement est terminé ou arrêté. */
    val currentSection: Int? = null,
) {
    init {
        require(done >= 0 && total >= 0 && done <= total) { "Progression de sections invalide" }
    }

    val percent: Int get() = if (total == 0) 100 else (done * 100 / total).coerceIn(0, 100)
}

/** Donnée de tracé ou de revêtement invalide, distincte d'un défaut de programmation. */
class SurfaceDataException(message: String) : IllegalArgumentException(message)

/** Lecture plein écran explicite : le repli cached ne doit jamais effacer [error]. */
data class SurfaceRead<out T>(val value: T?, val error: Throwable? = null)

/** Préparation des revêtements : les données invalides sont signalées, pas les bugs inattendus. */
object SurfacePreparation {
    const val UNAVAILABLE_MESSAGE = "Revêtement indisponible"

    /** Message pour une entrée ou un état de revêtement invalide ; null pour une erreur à relancer. */
    fun message(error: Throwable): String? = when (error) {
        is SurfaceDataException -> UNAVAILABLE_MESSAGE
        is OsmSurfacesException -> when (error.kind) {
            OsmSurfacesException.Kind.INPUT,
            OsmSurfacesException.Kind.TOO_LONG -> UNAVAILABLE_MESSAGE
            else -> null // LOCAL peut signaler une incompatibilité de programmation : ne pas l'avaler.
        }
        else -> null
    }

    /** Exécute une préparation bornée et retourne l'erreur de données sans masquer les autres défauts. */
    fun <T> attempt(block: () -> T): Result<T> {
        try {
            return Result.success(block())
        } catch (error: Throwable) {
            if (message(error) == null) throw error
            return Result.failure(error)
        }
    }

    /**
     * Décision pure d'une lecture de tracé. Hors plein écran, toute erreur est relancée comme
     * historiquement. Au plein écran, seule une donnée de revêtement invalide peut utiliser le
     * cached ; l'erreur reste dans le résultat et n'est jamais convertie en succès. Sans cached,
     * la lecture reste explicitement en échec. Les autres exceptions sont toujours relancées.
     */
    fun <T> read(loaded: Result<T>, cached: T?, fullScreen: Boolean): SurfaceRead<T> {
        if (loaded.isSuccess) return SurfaceRead(loaded.getOrThrow())
        val error = loaded.exceptionOrNull()!!
        if (!fullScreen || message(error) == null) throw error
        return SurfaceRead(cached, error)
    }

    /** Message réseau habituel ; seule une donnée locale invalide reçoit le message générique. */
    fun userMessage(error: Throwable): String =
        if (error is SurfaceDataException) UNAVAILABLE_MESSAGE else OsmSurfaces.userMessage(error)
}

/** Textes courts de progression, sans dépendance Android. */
object SurfaceProgressText {
    fun section(progress: SurfaceProgress): String {
        if (progress.total == 0) return "Revêtement : aucune section à charger"
        val current = progress.currentSection ?: (progress.done + 1).coerceAtMost(progress.total)
        return "Revêtement : section $current/${progress.total} · ${progress.percent} %"
    }

    fun retained(progress: SurfaceProgress): String =
        "Revêtement : ${progress.done}/${progress.total} sections chargées · ${progress.percent} %"

    fun retryButton(hasPartialData: Boolean): String =
        if (hasPartialData) "Continuer le revêtement" else "Réessayer le revêtement"
}

/** Coordonnées pures partagées par l'import, le cache et les tests JVM. */
data class SurfaceCoordinates(val lat: DoubleArray, val lon: DoubleArray) {
    fun matches(other: SurfaceCoordinates): Boolean =
        lat.contentEquals(other.lat) && lon.contentEquals(other.lon)

    /** Même tracé parcouru en sens inverse. */
    fun reversed(): SurfaceCoordinates = SurfaceCoordinates(lat.reversedArray(), lon.reversedArray())
}

/** Décision complète d'import ; [supplied] indique que les nouvelles valeurs doivent être sauvegardées. */
data class SurfaceImportDecision(val selection: SurfaceSelection, val supplied: Boolean)

/** Décisions de source sans Context Android, afin de les vérifier par des tests JVM. */
object SurfaceSources {
    /**
     * Choisit les nouvelles valeurs d'un import : les segments Komoot priment sur les valeurs
     * affichées, qui peuvent être un ancien résultat OSM. Une liste vide signifie qu'aucun des
     * deux apports n'est utilisable ; l'appelant pourra alors relire l'ancien fichier si le GPX
     * est inchangé.
     */
    fun chooseImport(
        imported: SurfaceCoordinates,
        segments: List<SurfaceSegment>,
        perPointSurfaces: List<SurfaceKind>,
        surfaceProvider: String?,
        displayed: SurfaceCoordinates? = null,
        displayedKnown: List<Boolean> = List(perPointSurfaces.size) { true },
        displayedComplete: Boolean = displayedKnown.isNotEmpty() && displayedKnown.all { it },
    ): SurfaceSelection {
        val fromSegments = Surfaces.intervalsFromKomoot(segments, imported.lat.size)
        if (fromSegments.isNotEmpty()) {
            // Les segments de ce GPX sont la source Komoot, même si l'aperçu affichait de l'OSM.
            return SurfaceSelection(fromSegments, SurfaceProviders.KOMOOT)
        }
        // La validation porte sur le GPX importé, jamais sur l'ancien fichier : elle reste donc
        // valable au premier import comme lors du remplacement d'un tracé.
        val samePoints = displayed?.matches(imported) == true
        if (samePoints && perPointSurfaces.isNotEmpty() && perPointSurfaces.size == imported.lat.size &&
            displayedKnown.size == imported.lat.size) {
            return SurfaceSelection(perPointSurfaces, SurfaceProviders.normalize(surfaceProvider, displayedKnown.any { it }),
                displayedKnown, displayedComplete)
        }
        return SurfaceSelection(emptyList(), null)
    }

    /**
     * Décision utilisée par Routes.importGpx, y compris la reprise de l'ancien fichier seulement
     * lorsque le texte GPX est identique. [previousFingerprint] est null au premier import.
     */
    fun decideImport(
        imported: SurfaceCoordinates,
        importedFingerprint: SurfaceFingerprint,
        segments: List<SurfaceSegment>,
        perPointSurfaces: List<SurfaceKind>,
        surfaceProvider: String?,
        displayed: SurfaceCoordinates?,
        previousFingerprint: SurfaceFingerprint?,
        previous: StoredSurfaceData?,
        displayedKnown: List<Boolean> = List(perPointSurfaces.size) { true },
        displayedComplete: Boolean = displayedKnown.isNotEmpty() && displayedKnown.all { it },
    ): SurfaceImportDecision {
        val selection = chooseImport(imported, segments, perPointSurfaces, surfaceProvider, displayed,
            displayedKnown, displayedComplete)
        if (selection.surfaces.isNotEmpty()) return SurfaceImportDecision(selection, supplied = true)
        // Sans nouvel apport, seules les surfaces dont l'empreinte correspond au GPX actuel sont relues.
        if (previousFingerprint == importedFingerprint && previous != null) {
            return SurfaceImportDecision(SurfaceSelection(previous.surfaces, previous.provider,
                previous.known, previous.complete), supplied = false)
        }
        return SurfaceImportDecision(SurfaceSelection(emptyList(), null), supplied = false)
    }

    /**
     * Réconcilie l'aperçu avec le Route relu après import. Des segments Komoot frais ou des points
     * différents imposent les valeurs importées ; sinon les valeurs affichées et alignées restent
     * utilisables. Jamais une ancienne liste d'une autre taille.
     */
    fun chooseAfterImport(
        pointCount: Int,
        importedSurfaces: List<SurfaceKind>,
        importedProvider: String?,
        displayedSurfaces: List<SurfaceKind>,
        displayedProvider: String?,
        samePoints: Boolean,
        hasKomootSegments: Boolean,
        importedKnown: List<Boolean> = List(importedSurfaces.size) { true },
        importedComplete: Boolean = importedKnown.isNotEmpty() && importedKnown.all { it },
        displayedKnown: List<Boolean> = List(displayedSurfaces.size) { true },
        displayedComplete: Boolean = displayedKnown.isNotEmpty() && displayedKnown.all { it },
    ): SurfaceSelection {
        if (hasKomootSegments || !samePoints) {
            return SurfaceSelection(importedSurfaces, importedProvider, importedKnown, importedComplete)
        }
        if (displayedSurfaces.isNotEmpty() && displayedSurfaces.size == pointCount &&
            displayedKnown.size == pointCount) {
            return SurfaceSelection(displayedSurfaces, SurfaceProviders.normalize(displayedProvider, displayedKnown.any { it }),
                displayedKnown, displayedComplete)
        }
        return SurfaceSelection(importedSurfaces, importedProvider, importedKnown, importedComplete)
    }

    /**
     * Autorise une réponse Overpass seulement si le Route rechargé est encore celui qui a lancé
     * la requête. [requestFingerprint] identifie le GPX de la génération demandée ; des coordonnées
     * identiques mais un texte GPX remplacé refusent aussi l'écriture. Le provider Komoot du fichier
     * ou du track courant prime toujours sur l'OSM tardif.
     */
    fun canSaveFetched(
        requestLat: DoubleArray,
        requestLon: DoubleArray,
        requestFingerprint: SurfaceFingerprint?,
        current: SurfaceCoordinates?,
        currentFingerprint: SurfaceFingerprint?,
        currentProvider: String?,
        trackProvider: String?,
    ): Boolean {
        if (requestFingerprint == null || current == null || currentFingerprint != requestFingerprint) return false
        // Routes.load(routeId) et request.track sont dans le même sens, y compris pour "-inv".
        if (!current.matches(SurfaceCoordinates(requestLat, requestLon))) return false
        return SurfaceProviders.normalize(currentProvider) != SurfaceProviders.KOMOOT &&
            SurfaceProviders.normalize(trackProvider) != SurfaceProviders.KOMOOT
    }

    /** La génération lue au moment de l'écriture doit être celle validée pour la réponse réseau. */
    fun fingerprintMatchesWrite(expected: SurfaceFingerprint?, actual: SurfaceFingerprint): Boolean =
        expected == null || expected == actual

    /**
     * Choisit les valeurs à sauvegarder après un fetch. Sur le même tracé, un Komoot déjà présent
     * prime sur un résultat OSM tardif. Retourne null lorsque l'appelant doit conserver ses valeurs
     * actuelles ou si la liste reçue n'est pas alignée sur le tracé.
     */
    fun chooseFetched(
        lat: DoubleArray, lon: DoubleArray,
        currentSurfaces: List<SurfaceKind>, currentProvider: String?,
        fetchedSurfaces: List<SurfaceKind>, fetchedProvider: String?,
    ): SurfaceSelection? {
        if (fetchedSurfaces.size != lat.size) return null
        val hasCurrent = currentSurfaces.isNotEmpty() && currentSurfaces.size == lat.size
        if (hasCurrent && SurfaceProviders.normalize(currentProvider) == SurfaceProviders.KOMOOT &&
            SurfaceProviders.normalize(fetchedProvider) != SurfaceProviders.KOMOOT) return null
        return SurfaceSelection(fetchedSurfaces, SurfaceProviders.normalize(fetchedProvider, true))
    }

    /**
     * Fusionne deux instantanés du MÊME tracé sans perdre de section. Les valeurs déjà connues
     * priment ; [preferCurrent] départage deux valeurs connues différentes (Komoot reste géré par
     * l'appelant). Utilisé par le cache entre une réponse partielle et une relecture locale.
     */
    fun mergeKnown(
        pointCount: Int,
        current: SurfaceSelection,
        other: SurfaceSelection,
        preferCurrent: Boolean = true,
    ): SurfaceSelection? {
        if (current.surfaces.size != pointCount || current.known.size != pointCount ||
            other.surfaces.size != pointCount || other.known.size != pointCount) return null
        val primary = if (preferCurrent) current else other
        val secondary = if (preferCurrent) other else current
        val values = primary.surfaces.toMutableList()
        val known = primary.known.toMutableList()
        for (i in 0 until pointCount) {
            if (known[i]) continue
            if (secondary.known[i]) {
                values[i] = secondary.surfaces[i]
                known[i] = true
            }
        }
        val primaryKomoot = SurfaceProviders.normalize(primary.provider) == SurfaceProviders.KOMOOT
        val secondaryKomoot = SurfaceProviders.normalize(secondary.provider) == SurfaceProviders.KOMOOT
        if (primaryKomoot != secondaryKomoot) {
            // Ne jamais mélanger des segments Komoot avec une réponse OSM dans le même tableau.
            return if (primaryKomoot) primary else secondary
        }
        // Si le primaire est vide, normalize(null, true) vaudrait « Inconnu » et masquerait la
        // vraie source du secondaire. Tant qu'il n'a fourni aucune valeur, c'est donc la source
        // du côté qui alimente le masque qui doit être conservée (notamment OpenStreetMap).
        val provider = if (primary.known.any { it }) {
            SurfaceProviders.normalize(primary.provider, true)
        } else {
            SurfaceProviders.normalize(secondary.provider, known.any { it })
        }
        return SurfaceSelection(values, provider, known, known.isNotEmpty() && known.all { it })
    }

    /**
     * Restaure des surfaces en cache seulement sur des coordonnées identiques. Des surfaces déjà
     * présentes et alignées sur le track courant sont conservées, quelle que soit leur source ;
     * une liste invalide peut être remplacée si les coordonnées cached correspondent. Sinon une
     * liste cached alignée complète un track vide. Le résultat courant est retourné si le cache ne
     * correspond pas.
     */
    @JvmOverloads
    fun restore(
        lat: DoubleArray, lon: DoubleArray,
        surfaces: List<SurfaceKind>, provider: String?,
        cachedLat: DoubleArray, cachedLon: DoubleArray,
        cachedSurfaces: List<SurfaceKind>, cachedProvider: String?,
        known: List<Boolean> = List(surfaces.size) { true },
        cachedKnown: List<Boolean> = List(cachedSurfaces.size) { true },
        complete: Boolean = known.isNotEmpty() && known.all { it },
        cachedComplete: Boolean = cachedKnown.isNotEmpty() && cachedKnown.all { it },
    ): SurfaceSelection {
        val sameCoordinates = lat.contentEquals(cachedLat) && lon.contentEquals(cachedLon)
        if ((surfaces.isNotEmpty() && surfaces.size == lat.size && known.size == lat.size && known.any { it }) ||
            !sameCoordinates) {
            return SurfaceSelection(surfaces, provider, known, complete)
        }
        if (cachedSurfaces.isNotEmpty() && cachedSurfaces.size == lat.size && cachedKnown.size == lat.size) {
            return SurfaceSelection(cachedSurfaces, cachedProvider, cachedKnown, cachedComplete)
        }
        return SurfaceSelection(surfaces, provider, known, complete)
    }
}

/**
 * Codec JSON pur des revêtements, partageable par Routes et les tests JVM sans Context Android.
 * Version 4 : segments compressant des valeurs d'intervalles entrants, masque `known` en Base64
 * (un bit par point), et état `complete`. Versions 1/2/3 : ancien format entièrement connu ; OSM v2
 * était déjà aligné sur les intervalles, Komoot et les fichiers sans provider contenaient des valeurs
 * par point. Les transitions historiques impossibles à localiser entre deux catégories connues
 * différentes deviennent UNKNOWN, sans inventer de position ni de 50/50.
 */
object SurfaceStorage {
    const val CURRENT_VERSION = 4

    @JvmOverloads
    fun encode(
        surfaces: List<SurfaceKind>,
        fingerprint: SurfaceFingerprint,
        provider: String?,
        known: List<Boolean> = List(surfaces.size) { true },
        complete: Boolean = known.isNotEmpty() && known.all { it },
    ): String {
        require(known.size == surfaces.size) { "Il faut un masque de connaissance par point" }
        val segments = Surfaces.fromPerPoint(surfaces).joinToString(",") {
            "{\"from\":${it.from},\"to\":${it.to},\"kind\":\"${it.kind.name}\"}"
        }
        val normalizedProvider = SurfaceProviders.normalize(provider, known.any { it })
        val providerJson = normalizedProvider?.let { ",\"surfaceProvider\":\"${jsonString(it)}\"" }.orEmpty()
        // Un octet par point, en Base64 sans retour à la ligne : simple à relire et sans dépendance.
        val knownJson = if (known.all { it }) "" else ",\"known\":\"${encodeKnown(known)}\""
        return "{\"version\":$CURRENT_VERSION,\"gpxSize\":${fingerprint.size}," +
            "\"gpxSha256\":\"${fingerprint.sha256}\",\"segments\":[$segments]$providerJson" +
            "$knownJson,\"complete\":$complete}"
    }

    private fun encodeKnown(known: List<Boolean>): String {
        val bytes = ByteArray((known.size + 7) / 8)
        known.forEachIndexed { index, value ->
            if (value) bytes[index / 8] = (bytes[index / 8].toInt() or (1 shl (index % 8))).toByte()
        }
        return java.util.Base64.getEncoder().encodeToString(bytes)
    }

    private fun decodeKnown(value: Any?, pointCount: Int): List<Boolean>? {
        val encoded = value as? String ?: return null
        val bytes = try {
            java.util.Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (bytes.size != (pointCount + 7) / 8) return null
        if (pointCount % 8 != 0 && bytes.isNotEmpty()) {
            val unused = bytes.last().toInt() and (0xFF shl (pointCount % 8))
            if (unused != 0) return null
        }
        return List(pointCount) { index -> bytes[index / 8].toInt() and (1 shl (index % 8)) != 0 }
    }

    /** Retourne null si le JSON, sa version, ses segments ou son empreinte sont invalides. */
    fun decode(
        json: String,
        pointCount: Int,
        fingerprint: SurfaceFingerprint,
        reversed: Boolean = false,
    ): StoredSurfaceData? {
        val root = try {
            JsonParser(json).parse() as? Map<*, *> ?: return null
        } catch (_: Exception) {
            return null
        }
        val version = (root["version"] as? Number)?.toInt() ?: return null
        if (version !in 1..CURRENT_VERSION) return null
        if ((root["gpxSize"] as? Number)?.toInt() != fingerprint.size ||
            root["gpxSha256"] != fingerprint.sha256) return null
        val items = root["segments"] as? List<*> ?: return null
        if (items.isEmpty()) return null
        val segments = ArrayList<SurfaceSegment>(items.size)
        for (item in items) {
            val obj = item as? Map<*, *> ?: return null
            val from = (obj["from"] as? Number)?.toInt() ?: return null
            val to = (obj["to"] as? Number)?.toInt() ?: return null
            val kind = try {
                SurfaceKind.valueOf(obj["kind"] as? String ?: return null)
            } catch (_: IllegalArgumentException) {
                return null
            }
            segments += SurfaceSegment(from, to, kind)
        }
        val stored = Surfaces.toPerPoint(segments, pointCount)
        if (stored.size != pointCount) return null
        val rawProvider = root["surfaceProvider"] as? String
        val provider = SurfaceProviders.normalize(rawProvider)
        // OSM v2 utilisait déjà result[i] pour l'intervalle i-1→i. Les autres anciens fichiers
        // décrivaient des valeurs par point et leur sens inverse utilisait asReversed().
        val forward = if (version >= 3 || provider == SurfaceProviders.OPEN_STREET_MAP) stored
            else Surfaces.intervalsFromLegacyPerPoint(stored)
        val storedKnown = if (version >= 4 && root.containsKey("known")) {
            decodeKnown(root["known"], pointCount) ?: return null
        } else {
            // v1/v2/v3 décrivaient une recherche terminée : UNKNOWN y est une vraie réponse OSM.
            List(pointCount) { true }
        }
        val storedComplete = if (version >= 4 && root["complete"] is Boolean) {
            root["complete"] as Boolean
        } else {
            true
        }
        // Le drapeau du fichier décrit le sens GPX. Il doit être cohérent avec le masque stocké,
        // avant toute inversion.
        if (storedComplete != (storedKnown.isNotEmpty() && storedKnown.all { it })) return null
        val known = if (reversed) Surfaces.reversedKnown(storedKnown) else storedKnown
        val surfaces = if (reversed) Surfaces.reversed(forward) else forward
        val hasKnown = known.any { it }
        val normalizedProvider = SurfaceProviders.normalize(provider, hasKnown)
        // Le point initial n'a pas d'intervalle et n'est pas réversible. L'état retourné doit donc
        // être cohérent avec le masque effectivement exposé à RideTrack, sans contredire withSurfaces.
        val complete = known.isNotEmpty() && known.all { it }
        return StoredSurfaceData(surfaces, normalizedProvider, known, complete)
    }

    private fun jsonString(value: String): String = buildString {
        for (char in value) {
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(char)
            }
        }
    }
}

/**
 * Découpage pur d'un tracé en sections d'environ [SECTION_M], sans Android ni réseau.
 *
 * Les bornes [from]..[to] indexent le tableau GLOBAL des valeurs `surfaces[i]`. Pour i > 0,
 * surfaces[i] décrit l'intervalle i-1 → i : une section couvre donc les intervalles dont le point
 * d'arrivée est dans from..to. La requête géographique part au point from-1 et se termine à to,
 * puis est étendue de [MARGIN_M] de chaque côté pour récupérer les ways à la frontière. Les sections
 * successives partagent au moins un point de valeurs et leurs requêtes se chevauchent géographiquement.
 * La section 0 possède aussi surfaces[0], valeur du point initial sans intervalle.
 */
object OsmSurfaceSections {
    const val SECTION_M = 5_000.0
    const val MARGIN_M = 40.0
    private const val EPSILON_M = 0.01
    private const val MAX_POINTS = 2_000_000
    private const val MAX_SECTIONS = 10_000

    data class Section(
        val number: Int,
        val total: Int,
        val from: Int,
        val to: Int,
        val startM: Double,
        val endM: Double,
        val queryFrom: Int,
        val queryTo: Int,
    ) {
        init {
            require(number in 1..total && total > 0) { "Numérotation de section invalide" }
            require(from in 0..to && queryFrom in 0..from && queryTo >= to) { "Bornes de section invalides" }
        }

        val size: Int get() = to - from + 1

        /**
         * Indices dont CETTE section est responsable. Le point initial de jonction est déjà couvert
         * par la section précédente : il reste dans from..to pour le chevauchement, mais ne doit pas
         * faire redemander deux sections lors d'une reprise partielle.
         */
        val ownedFrom: Int get() = if (from == 0) from else from + 1

        fun owns(index: Int): Boolean = index in inspectedRange(this)
    }

    /** Plage à inspecter ; une jonction dégénérée retombe sur son unique point, jamais sur 5..4. */
    private fun inspectedRange(section: Section): IntRange =
        if (section.ownedFrom <= section.to) section.ownedFrom..section.to else section.from..section.to

    /** Vrai si au moins un indice à charger dans cette section n'a pas encore de réponse. */
    fun needsLoading(section: Section, existing: List<Boolean>): Boolean =
        inspectedRange(section).any { index -> existing.getOrElse(index) { false } != true }

    /** Nombre de sections entièrement connues ; une plage vide ne produit jamais un faux all=true. */
    fun loadedCount(sections: List<Section>, existing: List<Boolean>): Int =
        sections.count { section ->
            inspectedRange(section).all { index -> existing.getOrElse(index) { false } }
        }

    /** Filtre un plan déjà calculé ; le total et les numéros restent ceux du trajet complet. */
    fun missing(
        all: List<Section>,
        existing: List<Boolean>?,
        complete: Boolean = existing?.isNotEmpty() == true && existing.all { it },
    ): List<Section> {
        if (all.isEmpty()) return emptyList()
        if (existing == null) return all
        if (complete && existing.all { it }) return emptyList()
        // Une section déjà entièrement connue n'est jamais redemandée. Une plage partiellement connue
        // est reprise en entier : la fusion conservera les valeurs validées aux jonctions.
        return all.filter { section -> needsLoading(section, existing) }
    }

    @JvmOverloads
    fun plan(
        lat: DoubleArray,
        lon: DoubleArray,
        cum: DoubleArray,
        existing: List<Boolean>? = null,
        complete: Boolean = existing?.isNotEmpty() == true && existing.all { it },
    ): List<Section> {
        validate(lat, lon, cum, existing)
        if (lat.isEmpty() || (complete && existing?.all { it } == true)) return emptyList()
        return missing(split(lat, lon, cum), existing, complete)
    }

    /** Toutes les sections, même celles déjà connues ; utile pour assembler et tester les jonctions. */
    fun all(lat: DoubleArray, lon: DoubleArray, cum: DoubleArray): List<Section> {
        validate(lat, lon, cum, null)
        return if (lat.isEmpty()) emptyList() else split(lat, lon, cum)
    }

    private fun split(lat: DoubleArray, lon: DoubleArray, cum: DoubleArray): List<Section> {
        val n = lat.size
        if (n == 1) return listOf(Section(1, 1, 0, 0, 0.0, 0.0, 0, 0))
        val bounds = ArrayList<Section>()
        var from = 0
        while (from < n) {
            val target = cum[from] + SECTION_M
            var to = from
            // La limite exacte de 5 km appartient à la section courante ; epsilon pour le haversine.
            while (to + 1 < n && cum[to + 1] <= target + EPSILON_M) to++
            // Un intervalle GPX plus long que 5 km ne peut pas être coupé sans inventer un indice :
            // on l'inclut entier (OverpassQuery.sample l'interpolera) et on garantit surtout l'avance.
            if (to == from && from < n - 1) to = from + 1
            if (bounds.size >= MAX_SECTIONS) throw SurfaceDataException("Tracé trop découpé")
            val queryFrom = geographicStart(lat, lon, cum, from, if (from == 0) 0 else from - 1)
            val queryTo = geographicEnd(lat, lon, cum, to)
            // Le total dépend des intervalles réellement présents, pas seulement de la distance :
            // un GPX clairsemé peut produire bien plus de sections que la distance / 5 km.
            bounds += Section(bounds.size + 1, bounds.size + 1,
                from, to, cum[from], cum[to], queryFrom, queryTo)
            if (to >= n - 1) break
            // Le point d'arrivée reste dans la section suivante : au moins un indice de chevauchement.
            from = to
        }
        return bounds.map { it.copy(total = bounds.size) }
    }

    private fun geographicStart(
        lat: DoubleArray, lon: DoubleArray, cum: DoubleArray, valueFrom: Int, candidate: Int,
    ): Int {
        var index = candidate
        // candidate est déjà from-1 : au moins un point est toujours partagé. On recule tant que
        // le point inclus est à moins de 40 m, afin de ne pas s'arrêter à une marge de 20 m.
        while (index > 0 && cum[valueFrom] - cum[index] < MARGIN_M - EPSILON_M) index--
        return index
    }

    private fun geographicEnd(lat: DoubleArray, lon: DoubleArray, cum: DoubleArray, valueTo: Int): Int {
        var index = valueTo
        while (index + 1 < lat.size && cum[index] - cum[valueTo] < MARGIN_M - EPSILON_M) index++
        return index
    }

    /** Points globaux à transmettre à Overpass pour une section, sans copier les autres sections. */
    fun queryPoints(lat: DoubleArray, lon: DoubleArray, section: Section): Pair<DoubleArray, DoubleArray> {
        require(section.queryFrom in lat.indices && section.queryTo in lat.indices &&
            section.queryFrom <= section.queryTo) { "Section hors du tracé" }
        return lat.copyOfRange(section.queryFrom, section.queryTo + 1) to
            lon.copyOfRange(section.queryFrom, section.queryTo + 1)
    }

    /**
     * Replace les valeurs locales d'une section aux indices globaux, sans décaler les intervalles.
     * [previouslyKnown] prime sur les nouvelles valeurs dans le chevauchement : une jonction validée
     * ne produit donc pas de faux changement de revêtement. Retourne null si les tailles ne concordent pas.
     */
    fun mergeSection(
        pointCount: Int,
        current: List<SurfaceKind>,
        currentKnown: List<Boolean>,
        section: Section,
        localValues: List<SurfaceKind>,
        queryFrom: Int = section.queryFrom,
    ): SurfaceSelection? {
        if (pointCount <= 0 || section.from !in 0 until pointCount || section.to !in section.from until pointCount ||
            queryFrom !in 0..section.from || section.queryTo >= pointCount) return null
        val expected = section.queryTo - queryFrom + 1
        if (localValues.size != expected) return null
        if (current.size != pointCount || currentKnown.size != pointCount) return null
        val values = current.toMutableList()
        val known = currentKnown.toMutableList()
        for (global in section.from..section.to) {
            // On écrit toute la plage demandée (y compris la jonction si elle était absente), mais
            // une valeur déjà validée prime toujours : pas de faux changement aux jonctions.
            if (known[global]) continue
            val local = global - queryFrom
            if (local !in localValues.indices) return null
            values[global] = localValues[local]
            known[global] = true
        }
        return SurfaceSelection(values, SurfaceProviders.OPEN_STREET_MAP, known,
            known.isNotEmpty() && known.all { it })
    }

    private fun validate(
        lat: DoubleArray,
        lon: DoubleArray,
        cum: DoubleArray,
        existing: List<Boolean>?,
    ) {
        if (lat.size != lon.size || lat.size != cum.size) {
            throw SurfaceDataException("Coordonnées et distances doivent être alignées")
        }
        if (lat.size > MAX_POINTS) throw SurfaceDataException("Tracé contenant trop de points")
        if (existing != null && existing.size != lat.size) {
            throw SurfaceDataException("Masque existant mal aligné")
        }
        var previous = 0.0
        for (i in lat.indices) {
            if (!OsmGeo.valid(OsmPoint(lat[i], lon[i]))) {
                throw SurfaceDataException("Coordonnée invalide au point $i")
            }
            if (!cum[i].isFinite() || cum[i] < previous) {
                throw SurfaceDataException("Distances cumulées invalides au point $i")
            }
            previous = cum[i]
        }
    }
}

/**
 * Accumulateur thread-safe des sections d'un aperçu. Le réseau calcule hors du fil principal ;
 * cette fusion atomique empêche deux callbacks rapides de partir de la même copie et de perdre
 * l'une des sections avant leur publication sur le fil UI.
 */
class OsmSurfaceSectionAccumulator(pointCount: Int, initial: SurfaceSelection? = null) {
    private val lock = Any()
    private var values = initial?.surfaces?.takeIf { it.size == pointCount }
        ?: List(pointCount) { SurfaceKind.UNKNOWN }
    private var known = initial?.known?.takeIf { it.size == pointCount } ?: List(pointCount) { false }

    fun merge(result: OsmSurfaces.SectionResult): SurfaceSelection = synchronized(lock) {
        val merged = OsmSurfaceSections.mergeSection(values.size, values, known,
            result.section, result.values, result.queryFrom)
            ?: throw OsmSurfacesException("Section incompatible avec le tracé.",
                kind = OsmSurfacesException.Kind.LOCAL)
        values = merged.surfaces
        known = merged.known
        merged.copy(complete = known.isNotEmpty() && known.all { it })
    }

    fun snapshot(): SurfaceSelection = synchronized(lock) {
        SurfaceSelection(values, SurfaceProviders.OPEN_STREET_MAP, known,
            known.isNotEmpty() && known.all { it })
    }
}

/** Conversions pures entre segments, valeurs par point, couleurs et parts kilométriques. */
object Surfaces {
    /**
     * Repère les doublons consécutifs exactement comme GpxReader, sans modifier le GPX Komoot.
     * Les comparaisons primitives sur lat et lon sont volontairement identiques à GpxReader :
     * notamment, -0.0 et 0.0 sont fusionnés, contrairement à Pair.equals. La table retournée
     * ramène les surfaces, indexées sur les items Komoot, aux points conservés à la relecture.
     */
    fun deduplicateCoordinates(coordinates: List<Pair<Double, Double>>): DeduplicatedCoordinates {
        val kept = ArrayList<Pair<Double, Double>>(coordinates.size)
        val mapping = IntArray(coordinates.size) { -1 }
        coordinates.forEachIndexed { sourceIndex, coordinate ->
            val previous = coordinates.getOrNull(sourceIndex - 1)
            if (previous != null && previous.first == coordinate.first && previous.second == coordinate.second) {
                mapping[sourceIndex] = kept.size - 1
            } else {
                mapping[sourceIndex] = kept.size
                kept += coordinate
            }
        }
        return DeduplicatedCoordinates(kept, mapping)
    }

    /**
     * Convertit des bornes indexées sur les items Komoot vers les points conservés. Les bornes
     * négatives ou trop grandes sont limitées comme dans [normalize] ; un segment hors tracé ou
     * inversé est ignoré.
     */
    fun remapSegments(segments: List<SurfaceSegment>, keptIndexBySourceIndex: IntArray): List<SurfaceSegment> {
        if (keptIndexBySourceIndex.isEmpty()) return emptyList()
        val last = keptIndexBySourceIndex.size - 1
        return segments.mapNotNull { segment ->
            if (segment.from > segment.to || segment.to < 0 || segment.from > last) return@mapNotNull null
            val from = keptIndexBySourceIndex[segment.from.coerceAtLeast(0)]
            val to = keptIndexBySourceIndex[segment.to.coerceAtMost(last)]
            if (from < 0 || to < 0 || from > to) null else SurfaceSegment(from, to, segment.kind)
        }
    }

    /** Extrait les segments Komoot d'un objet JSON simple, sans dépendre d'org.json sur la JVM. */
    fun parseKomoot(items: List<Map<String, Any?>>): List<SurfaceSegment> = items.mapNotNull { item ->
        val from = (item["from"] as? Number)?.toInt() ?: (item["from"] as? String)?.toIntOrNull() ?: return@mapNotNull null
        val to = (item["to"] as? Number)?.toInt() ?: (item["to"] as? String)?.toIntOrNull() ?: return@mapNotNull null
        val type = (item["element"] as? String)?.takeIf { it.isNotBlank() } ?: item["type"] as? String
        SurfaceSegment(from, to, SurfaceKind.fromKomoot(type))
    }

    /**
     * Borne et trie les segments, puis les rend disjoints. Le dernier segment de la liste prime
     * sur les chevauchements. Si au moins un segment est valide, les trous sont des segments
     * UNKNOWN ; le résultat couvre donc tous les points, dans l'ordre.
     */
    fun normalize(segments: List<SurfaceSegment>, pointCount: Int): List<SurfaceSegment> {
        if (pointCount <= 0 || segments.isEmpty()) return emptyList()
        val points = Array(pointCount) { SurfaceKind.UNKNOWN }
        var valid = false
        for (segment in segments) {
            if (segment.from > segment.to || segment.to < 0 || segment.from >= pointCount) continue
            valid = true
            val from = segment.from.coerceAtLeast(0)
            val to = segment.to.coerceAtMost(pointCount - 1)
            for (i in from..to) points[i] = segment.kind
        }
        return if (valid) fromPerPoint(points.asList()) else emptyList()
    }

    /**
     * Décompresse des segments qui indexent déjà des valeurs alignées, notamment ceux du JSON.
     * Ne pas utiliser pour des tronçons Komoot bruts : dans ce cas, utiliser [intervalsFromKomoot].
     * Liste vide si aucun segment valide n'est fourni.
     */
    fun toPerPoint(segments: List<SurfaceSegment>, pointCount: Int): List<SurfaceKind> {
        if (pointCount <= 0 || segments.isEmpty()) return emptyList()
        // Une seule liste mutable : pas de tableau temporaire de normalize, de compression en
        // segments puis de seconde liste pour la décompression.
        val points = MutableList(pointCount) { SurfaceKind.UNKNOWN }
        var valid = false
        for (segment in segments) {
            if (segment.from > segment.to || segment.to < 0 || segment.from >= pointCount) continue
            valid = true
            val from = segment.from.coerceAtLeast(0)
            val to = segment.to.coerceAtMost(pointCount - 1)
            for (i in from..to) points[i] = segment.kind
        }
        return if (valid) points else emptyList()
    }

    /** Compresse les valeurs consécutives identiques en segments triés à bornes inclusives. */
    fun fromPerPoint(surfaces: List<SurfaceKind>): List<SurfaceSegment> {
        if (surfaces.isEmpty()) return emptyList()
        val out = ArrayList<SurfaceSegment>()
        var from = 0
        for (i in 1..surfaces.size) {
            if (i == surfaces.size || surfaces[i] != surfaces[from]) {
                out += SurfaceSegment(from, i - 1, surfaces[from])
                from = i
            }
        }
        return out
    }

    /**
     * Convertit les segments Komoot en valeurs alignées sur le dessin : le résultat a exactement
     * [pointCount] valeurs, [0] décrit le point initial et, pour i > 0, la valeur i colore
     * exclusivement l'intervalle i-1 → i. Un segment Komoot from..to couvre les intervalles dont
     * les deux points sont dans from..to. Si aucun tronçon ne couvre les deux extrémités (transition
     * ou trous), la surface du point d'arrivée i est utilisée ; hors de tout segment, UNKNOWN.
     * Les segments sont bornés, le dernier prime sur les chevauchements. Il n'y a pas de partage 50/50.
     */
    fun intervalsFromKomoot(segments: List<SurfaceSegment>, pointCount: Int): List<SurfaceKind> {
        if (pointCount <= 0 || segments.isEmpty()) return emptyList()
        val intervals = arrayOfNulls<SurfaceKind>(pointCount - 1)
        val bounded = ArrayList<SurfaceSegment>()
        var initial: SurfaceKind? = null
        for (segment in segments) {
            if (segment.from > segment.to || segment.to < 0 || segment.from >= pointCount) continue
            val from = segment.from.coerceAtLeast(0)
            val to = segment.to.coerceAtMost(pointCount - 1)
            val current = SurfaceSegment(from, to, segment.kind)
            bounded += current
            if (from == 0) initial = segment.kind
            // from..to est un tronçon géographique : il couvre from→from+1 jusqu'à to-1→to.
            // Les affectations successives conservent la règle « dernier segment prime ».
            for (interval in from until to) intervals[interval] = segment.kind
        }
        if (bounded.isEmpty()) return emptyList()
        // Entre deux tronçons disjoints, ou pour un tronçon réduit à un point, aucun segment ne
        // couvre les deux extrémités. On suit alors la surface du point d'arrivée i, sans écraser
        // un intervalle déjà couvert par un tronçon (notamment une borne Komoot partagée).
        for (i in 1 until pointCount) {
            if (intervals[i - 1] != null) continue
            val containing = bounded.lastOrNull { it.from <= i && i <= it.to }
            intervals[i - 1] = containing?.kind ?: SurfaceKind.UNKNOWN
        }
        return listOf(initial ?: SurfaceKind.UNKNOWN) + intervals.map { it ?: SurfaceKind.UNKNOWN }
    }

    /**
     * Migre les anciennes valeurs par point vers les intervalles entrants. Une transition entre
     * deux catégories connues différentes devient UNKNOWN : l'ancien JSON ne permet pas de savoir
     * où elle se situe. Si une seule extrémité est connue, cette catégorie est conservée.
     */
    fun intervalsFromLegacyPerPoint(values: List<SurfaceKind>): List<SurfaceKind> {
        if (values.isEmpty()) return emptyList()
        return listOf(values[0]) + (1 until values.size).map { i ->
            val from = values[i - 1]
            val to = values[i]
            when {
                from == to -> to
                from == SurfaceKind.UNKNOWN -> to
                to == SurfaceKind.UNKNOWN -> from
                else -> SurfaceKind.UNKNOWN
            }
        }
    }

    /**
     * Inverse les coordonnées et leurs valeurs d'intervalles entrants sans décaler les transitions.
     * L'intervalle géographique j → j+1, coloré par surfaces[j+1] en direct, devient l'intervalle
     * n-2-j → n-1-j en inverse et doit y être coloré par reversed[n-1-j]. La valeur du point
     * initial inverse est celle du dernier point direct ; surfaces[0] ne colore aucun intervalle.
     * Cette valeur initiale n'est donc pas restaurée par un second appel : seule la liste drop(1)
     * est réversible, ce qui est sans effet sur les couleurs et les distances.
     */
    fun reversed(surfaces: List<SurfaceKind>): List<SurfaceKind> {
        if (surfaces.size < 2) return surfaces.asReversed()
        return listOf(surfaces.last()) + surfaces.drop(1).asReversed()
    }

    /** Gris distinct du UNKNOWN OSM : la section n'a pas encore été demandée ou a échoué. */
    const val NOT_LOADED_COLOR: Int = 0xFF303030.toInt()
    const val NOT_LOADED_LABEL = "Pas encore chargé"

    /** Une couleur ARGB par point ; sans masque, toutes les valeurs sont considérées connues. */
    @JvmOverloads
    fun colors(
        surfaces: List<SurfaceKind>,
        known: List<Boolean> = List(surfaces.size) { true },
    ): IntArray {
        if (known.size != surfaces.size) return IntArray(0)
        return IntArray(surfaces.size) { if (known[it]) surfaces[it].color else NOT_LOADED_COLOR }
    }

    /**
     * Inverse le masque avec EXACTEMENT la convention de [reversed] : known[i] décrit l'intervalle
     * i-1→i pour i > 0. Comme pour les valeurs de surface, seule la liste drop(1) est réversible ;
     * la valeur initiale sans intervalle ne doit pas être inventée lors d'un aller-retour.
     */
    fun reversedKnown(known: List<Boolean>): List<Boolean> {
        if (known.size < 2) return known.asReversed()
        return listOf(known.last()) + known.drop(1).asReversed()
    }

    /** Vrai si le masque décrit au moins une valeur connue alignée sur le tracé. */
    fun hasKnown(pointCount: Int, surfaces: List<SurfaceKind>, known: List<Boolean>): Boolean =
        pointCount > 0 && surfaces.size == pointCount && known.size == pointCount && known.any { it }

    /** Vrai seulement si toutes les positions du tracé ont une réponse effectivement chargée. */
    fun isComplete(pointCount: Int, surfaces: List<SurfaceKind>, known: List<Boolean>, complete: Boolean): Boolean =
        complete && pointCount > 0 && surfaces.size == pointCount && known.size == pointCount && known.all { it }

    /**
     * Parts de 0 à 1 par distance selon la convention d'intervalle entrant : l'intervalle
     * i-1 → i est attribué en entier à surfaces[i] pour i > 0, jamais partagé à 50/50. surfaces[0]
     * ne décrit que le point initial et n'a donc aucune distance. Pour inverser le résultat,
     * utiliser [reversed] sur les valeurs avec les coordonnées ; les pourcentages sont alors
     * identiques. Triées par distance décroissante, leur somme vaut 1 si toutes les valeurs sont
     * connues et la distance valide ; avec un masque partiel, elle vaut la part réellement chargée.
     */
    @JvmOverloads
    fun percentagesByDistance(
        cum: DoubleArray,
        surfaces: List<SurfaceKind>,
        known: List<Boolean> = List(surfaces.size) { true },
    ): List<Pair<SurfaceKind, Double>> {
        if (surfaces.isEmpty()) return emptyList()
        require(cum.size == surfaces.size && known.size == surfaces.size) {
            "Il faut une distance, un revêtement et un masque par point"
        }
        if (cum.size < 2) return emptyList()
        val distances = LinkedHashMap<SurfaceKind, Double>()
        var total = 0.0
        for (i in 1 until cum.size) {
            val d = cum[i] - cum[i - 1]
            if (!d.isFinite() || d <= 0.0 || !known[i]) continue
            val kind = surfaces[i]
            distances[kind] = (distances[kind] ?: 0.0) + d
            total += d
        }
        if (total == 0.0) return emptyList()
        // Le dénominateur reste la distance totale du tracé : une légende partielle ne doit pas
        // présenter la première section comme 100 % du parcours. Les parts connues peuvent donc
        // sommer à moins de 1 ; la ligne « Pas encore chargé » complète le total.
        val routeDistance = validDistance(cum)
        if (routeDistance <= 0.0) return emptyList()
        return distances.entries.sortedByDescending { it.value }.map { it.key to it.value / routeDistance }
    }

    /** Distance réellement chargée, utilisée pour les distances de la légende partielle. */
    fun knownDistance(cum: DoubleArray, known: List<Boolean>): Double {
        if (cum.size != known.size) return 0.0
        var total = 0.0
        for (i in 1 until cum.size) {
            val d = cum[i] - cum[i - 1]
            if (known[i] && d.isFinite() && d > 0.0) total += d
        }
        return total
    }

    /** Distance des intervalles dont l'arrivée n'est pas encore chargée. */
    fun pendingDistance(cum: DoubleArray, known: List<Boolean>): Double =
        validDistance(cum) - knownDistance(cum, known)

    /** Une couleur par point, ou un tableau vide si les valeurs ne sont pas alignées sur le tracé. */
    @JvmOverloads
    fun alignedColors(
        pointCount: Int,
        surfaces: List<SurfaceKind>,
        known: List<Boolean> = List(surfaces.size) { true },
    ): IntArray = if (pointCount > 0 && surfaces.size == pointCount && known.size == pointCount) {
        colors(surfaces, known)
    } else {
        IntArray(0)
    }

    /**
     * Libellés textuels de la légende : catégorie, distance et part de la distance totale.
     * Les valeurs doivent être alignées sur les points ; une liste mal alignée ne produit rien.
     */
    @JvmOverloads
    fun legendLabels(
        cum: DoubleArray,
        surfaces: List<SurfaceKind>,
        known: List<Boolean> = List(surfaces.size) { true },
    ): List<Pair<SurfaceKind, String>> {
        if (cum.size != surfaces.size || known.size != surfaces.size) return emptyList()
        return legendLabels(percentagesByDistance(cum, surfaces, known), validDistance(cum))
    }

    /** Une ligne grise « Pas encore chargé », distincte du vrai UNKNOWN OSM, avec sa distance. */
    fun pendingLegendLabel(cum: DoubleArray, known: List<Boolean>): Pair<Int, String>? {
        if (cum.size != known.size) return null
        val distance = pendingDistance(cum, known)
        if (distance <= 0.0) return null
        val total = validDistance(cum)
        val percent = if (total > 0.0) Math.round(distance * 100.0 / total).toInt() else 0
        return NOT_LOADED_COLOR to "$NOT_LOADED_LABEL · ${formatDistance(distance)} · $percent %"
    }

    /** Mise en forme commune à partir des parts déjà calculées, notamment par [Route.surfacePercentages]. */
    fun legendLabels(parts: List<Pair<SurfaceKind, Double>>, totalM: Double): List<Pair<SurfaceKind, String>> =
        parts.map { (kind, part) ->
            val distanceM = part * totalM
            val percent = Math.round(part * 100).toInt()
            kind to "${kind.label} · ${formatDistance(distanceM)} · $percent %"
        }

    /** Distance totale des intervalles pris en compte par [percentagesByDistance]. */
    fun validDistance(cum: DoubleArray): Double {
        var total = 0.0
        for (i in 1 until cum.size) {
            val d = cum[i] - cum[i - 1]
            if (d.isFinite() && d > 0.0) total += d
        }
        return total
    }

    /** Distance courte en mètres, puis en kilomètres avec une décimale. */
    fun formatDistance(meters: Double): String = if (meters < 1000.0) {
        "${Math.round(meters)} m"
    } else {
        String.format(Locale.FRANCE, "%.1f km", meters / 1000.0)
    }

    /** Source affichée sous la légende ; null signifie qu'elle est absente ou inconnue. */
    fun sourceLabel(provider: String?): String = when (SurfaceProviders.normalize(provider)) {
        SurfaceProviders.KOMOOT -> "Source : Komoot"
        SurfaceProviders.OPEN_STREET_MAP -> "Source : OpenStreetMap — données © contributeurs OSM"
        else -> "Source du revêtement inconnue"
    }

    /** Message explicite pour un succès Overpass sans aucun revêtement renseigné. */
    fun unavailableMessage(surfaces: List<SurfaceKind>, provider: String?): String? {
        if (surfaces.isEmpty() || surfaces.any { it != SurfaceKind.UNKNOWN }) return null
        return if (SurfaceProviders.normalize(provider) == SurfaceProviders.OPEN_STREET_MAP) {
            "Revêtement non renseigné dans OpenStreetMap"
        } else {
            "Revêtement non renseigné pour cet itinéraire"
        }
    }
}
