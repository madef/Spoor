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

/** Résultat pur de la lecture d'un fichier de surfaces, avant application du sens demandé. */
data class StoredSurfaceData(val surfaces: List<SurfaceKind>, val provider: String?)

/** Surfaces et source choisies par les règles pures d'import, de réconciliation et de cache. */
data class SurfaceSelection(val surfaces: List<SurfaceKind>, val provider: String?)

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
    ): SurfaceSelection {
        val fromSegments = Surfaces.intervalsFromKomoot(segments, imported.lat.size)
        if (fromSegments.isNotEmpty()) {
            // Les segments de ce GPX sont la source Komoot, même si l'aperçu affichait de l'OSM.
            return SurfaceSelection(fromSegments, SurfaceProviders.KOMOOT)
        }
        // La validation porte sur le GPX importé, jamais sur l'ancien fichier : elle reste donc
        // valable au premier import comme lors du remplacement d'un tracé.
        val samePoints = displayed?.matches(imported) == true
        if (samePoints && perPointSurfaces.isNotEmpty() && perPointSurfaces.size == imported.lat.size) {
            return SurfaceSelection(perPointSurfaces, SurfaceProviders.normalize(surfaceProvider, true))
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
    ): SurfaceImportDecision {
        val selection = chooseImport(imported, segments, perPointSurfaces, surfaceProvider, displayed)
        if (selection.surfaces.isNotEmpty()) return SurfaceImportDecision(selection, supplied = true)
        // Sans nouvel apport, seules les surfaces dont l'empreinte correspond au GPX actuel sont relues.
        if (previousFingerprint == importedFingerprint && previous != null) {
            return SurfaceImportDecision(SurfaceSelection(previous.surfaces, previous.provider), supplied = false)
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
    ): SurfaceSelection {
        if (hasKomootSegments || !samePoints) {
            return SurfaceSelection(importedSurfaces, importedProvider)
        }
        if (displayedSurfaces.isNotEmpty() && displayedSurfaces.size == pointCount) {
            return SurfaceSelection(displayedSurfaces, SurfaceProviders.normalize(displayedProvider, true))
        }
        return SurfaceSelection(importedSurfaces, importedProvider)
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
     * Restaure des surfaces en cache seulement sur des coordonnées identiques. Des surfaces déjà
     * présentes et alignées sur le track courant sont conservées, quelle que soit leur source ;
     * une liste invalide peut être remplacée si les coordonnées cached correspondent. Sinon une
     * liste cached alignée complète un track vide. Le résultat courant est retourné si le cache ne
     * correspond pas.
     */
    fun restore(
        lat: DoubleArray, lon: DoubleArray,
        surfaces: List<SurfaceKind>, provider: String?,
        cachedLat: DoubleArray, cachedLon: DoubleArray,
        cachedSurfaces: List<SurfaceKind>, cachedProvider: String?,
    ): SurfaceSelection {
        val sameCoordinates = lat.contentEquals(cachedLat) && lon.contentEquals(cachedLon)
        if ((surfaces.isNotEmpty() && surfaces.size == lat.size) || !sameCoordinates) {
            return SurfaceSelection(surfaces, provider)
        }
        if (cachedSurfaces.isNotEmpty() && cachedSurfaces.size == lat.size) {
            return SurfaceSelection(cachedSurfaces, cachedProvider)
        }
        return SurfaceSelection(surfaces, provider)
    }
}

/**
 * Codec JSON pur des revêtements, partageable par Routes et les tests JVM sans Context Android.
 * Version 3 : segments compressant des valeurs d'intervalles entrants. Versions 1/2 : ancien
 * format ; OSM v2 était déjà aligné sur les intervalles, Komoot et les fichiers sans provider
 * contenaient des valeurs par point. Les transitions historiques impossibles à localiser entre
 * deux catégories connues différentes deviennent UNKNOWN, sans inventer de position ni de 50/50.
 */
object SurfaceStorage {
    const val CURRENT_VERSION = 3

    fun encode(surfaces: List<SurfaceKind>, fingerprint: SurfaceFingerprint, provider: String?): String {
        val segments = Surfaces.fromPerPoint(surfaces).joinToString(",") {
            "{\"from\":${it.from},\"to\":${it.to},\"kind\":\"${it.kind.name}\"}"
        }
        val normalizedProvider = SurfaceProviders.normalize(provider, surfaces.isNotEmpty())
        val providerJson = normalizedProvider?.let { ",\"surfaceProvider\":\"${jsonString(it)}\"" }.orEmpty()
        return "{\"version\":$CURRENT_VERSION,\"gpxSize\":${fingerprint.size}," +
            "\"gpxSha256\":\"${fingerprint.sha256}\",\"segments\":[$segments]$providerJson}"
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
        val surfaces = if (reversed) Surfaces.reversed(forward) else forward
        return StoredSurfaceData(surfaces,
            SurfaceProviders.normalize(provider, stored.isNotEmpty()))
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
        val normalized = normalize(segments, pointCount)
        if (normalized.isEmpty()) return emptyList()
        val out = ArrayList<SurfaceKind>(pointCount)
        for (segment in normalized) for (i in segment.from..segment.to) out += segment.kind
        return out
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

    /** Une couleur ARGB par point, dans le même ordre que [surfaces]. */
    fun colors(surfaces: List<SurfaceKind>): IntArray = IntArray(surfaces.size) { surfaces[it].color }

    /**
     * Parts de 0 à 1 par distance selon la convention d'intervalle entrant : l'intervalle
     * i-1 → i est attribué en entier à surfaces[i] pour i > 0, jamais partagé à 50/50. surfaces[0]
     * ne décrit que le point initial et n'a donc aucune distance. Pour inverser le résultat,
     * utiliser [reversed] sur les valeurs avec les coordonnées ; les pourcentages sont alors
     * identiques. Triées par distance décroissante, leur somme vaut 1 si la distance est valide.
     */
    fun percentagesByDistance(cum: DoubleArray, surfaces: List<SurfaceKind>): List<Pair<SurfaceKind, Double>> {
        if (surfaces.isEmpty()) return emptyList()
        require(cum.size == surfaces.size) { "Il faut une distance cumulée et un revêtement par point" }
        if (cum.size < 2) return emptyList()
        val distances = LinkedHashMap<SurfaceKind, Double>()
        var total = 0.0
        for (i in 1 until cum.size) {
            val d = cum[i] - cum[i - 1]
            if (!d.isFinite() || d <= 0.0) continue
            val kind = surfaces[i]
            distances[kind] = (distances[kind] ?: 0.0) + d
            total += d
        }
        if (total == 0.0) return emptyList()
        return distances.entries.sortedByDescending { it.value }.map { it.key to it.value / total }
    }

    /** Une couleur par point, ou un tableau vide si les valeurs ne sont pas alignées sur le tracé. */
    fun alignedColors(pointCount: Int, surfaces: List<SurfaceKind>): IntArray =
        if (pointCount > 0 && surfaces.size == pointCount) colors(surfaces) else IntArray(0)

    /**
     * Libellés textuels de la légende : catégorie, distance et part de la distance totale.
     * Les valeurs doivent être alignées sur les points ; une liste mal alignée ne produit rien.
     */
    fun legendLabels(cum: DoubleArray, surfaces: List<SurfaceKind>): List<Pair<SurfaceKind, String>> {
        if (cum.size != surfaces.size) return emptyList()
        return legendLabels(percentagesByDistance(cum, surfaces), validDistance(cum))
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
