package io.github.madef.spoor

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Connecteur Komoot par l'API interne de leurs applis (api.komoot.de), non documentée :
 * Komoot peut la changer ou la couper à tout moment. Même méthode que KomootGPX
 * (github.com/timschneeb/KomootGPX) : une connexion e-mail + mot de passe renvoie l'identifiant
 * de l'utilisateur et un jeton ; les appels suivants utilisent ce jeton en Basic.
 * Le mot de passe n'est jamais gardé ; le jeton est chiffré par une clé du Keystore Android.
 */
class Komoot(context: Context) {
    private val cacheDir = java.io.File(context.applicationContext.cacheDir, "komoot").apply { mkdirs() }
    private val prefs = context.applicationContext.getSharedPreferences("komoot", Context.MODE_PRIVATE)

    var userId: String
        get() = prefs.getString("userId", "")!!
        private set(v) = prefs.edit().putString("userId", v).apply()
    var displayName: String
        get() = prefs.getString("name", "")!!
        private set(v) = prefs.edit().putString("name", v).apply()

    private var token: String
        get() = prefs.getString("token", null)?.let { runCatching { decrypt(it) }.getOrNull() } ?: ""
        set(v) = prefs.edit().putString("token", encrypt(v)).apply()

    val connected: Boolean get() = userId.isNotEmpty() && prefs.contains("token")

    fun disconnect() {
        prefs.edit().clear().apply()
    }

    /** Connexion (hors du fil principal). Le mot de passe ne sert qu'à cet appel. */
    fun login(email: String, password: String) {
        val conn = URL("https://api.komoot.de/v006/account/email/${email.trim()}/").openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", basic(email.trim(), password))
        val json = try {
            JSONObject(read(conn))
        } catch (e: KomootError) {
            if (e.code == 401 || e.code == 403) throw KomootError(e.code,
                "Komoot refuse l'e-mail ou le mot de passe. Si tu te connectes à Komoot avec Google, Apple ou Facebook, " +
                    "crée d'abord un mot de passe Komoot (komoot.com → Paramètres → Mot de passe).")
            throw e
        }
        val id = json.optString("username")
        val tok = json.optString("password")
        if (id.isEmpty() || tok.isEmpty()) throw KomootError(0, "Réponse de Komoot inattendue : l'API a peut-être changé.")
        token = tok
        userId = id
        displayName = json.optJSONObject("user")?.let { it.optString("displayname").ifEmpty { it.optString("display_name") } } ?: ""
    }

    class TourSummary(val id: String, val name: String, val distanceM: Double, val gainM: Double, val sport: String, val date: String, val changedAt: String, val durationS: Long = 0)

    /** Tours prévus du compte, du plus récent au plus ancien. */
    fun plannedTours(): List<TourSummary> {
        val out = ArrayList<TourSummary>()
        var url: String? = "https://api.komoot.de/v007/users/$userId/tours/?type=tour_planned&sort_field=date&sort_direction=desc&limit=100&page=0"
        var pages = 0
        while (url != null && pages++ < 20) {
            val json = getJson(url)
            val tours = json.optJSONObject("_embedded")?.optJSONArray("tours")
            if (tours != null) for (i in 0 until tours.length()) {
                val t = tours.getJSONObject(i)
                if (t.optString("type", "tour_planned") != "tour_planned") continue
                out += TourSummary(t.get("id").toString(), t.optString("name", "Tour Komoot"), t.optDouble("distance", 0.0),
                    t.optDouble("elevation_up", 0.0), t.optString("sport"), t.optString("date").take(10), t.optString("changed_at"), t.optLong("duration"))
            }
            url = json.optJSONObject("_links")?.optJSONObject("next")?.optString("href")?.takeIf { it.startsWith("https://") }
        }
        return out
    }

    class RecordedTour(val id: String, val name: String, val startMs: Long, val distanceM: Double, val movingS: Long, val totalS: Long, val gainM: Double, val kind: Sport)

    /**
     * Tours réalisés (tous sports) absents de [known], du plus récent au plus ancien.
     * S'arrête aux tours commencés avant [untilMs] (0 = tout lire). Un tour envoyé tard peut
     * avoir une date plus ancienne qu'un tour déjà connu : d'où une marge plutôt qu'un arrêt
     * au premier tour connu.
     */
    fun recordedTours(known: Set<String>, untilMs: Long): List<RecordedTour> {
        val out = ArrayList<RecordedTour>()
        var url: String? = "https://api.komoot.de/v007/users/$userId/tours/?type=tour_recorded&sort_field=date&sort_direction=desc&limit=100&page=0"
        var pages = 0
        loop@ while (url != null && pages++ < 100) {
            val json = getJson(url)
            val tours = json.optJSONObject("_embedded")?.optJSONArray("tours")
            if (tours != null) for (i in 0 until tours.length()) {
                val t = tours.getJSONObject(i)
                if (t.optString("type", "tour_recorded") != "tour_recorded") continue
                val id = t.get("id").toString()
                val start = runCatching { java.time.OffsetDateTime.parse(t.getString("date")).toInstant().toEpochMilli() }.getOrNull() ?: continue
                if (start < untilMs) break@loop
                if (id in known) continue
                out += RecordedTour(id, t.optString("name", "Tour Komoot"), start, t.optDouble("distance", 0.0),
                    t.optLong("time_in_motion", t.optLong("duration")), t.optLong("duration"), t.optDouble("elevation_up", 0.0),
                    Sport.fromKomoot(t.optString("sport")))
            }
            url = json.optJSONObject("_links")?.optJSONObject("next")?.optString("href")?.takeIf { it.startsWith("https://") }
        }
        return out
    }

    /** Tracé d'un tour réalisé, avec l'heure de chaque point quand Komoot la donne. */
    fun recordedGpx(id: String, startMs: Long, name: String): String {
        val items = getJson("https://api.komoot.de/v007/tours/$id/coordinates").optJSONArray("items")
            ?: throw KomootError(0, "Komoot n'a pas renvoyé le tracé de ce tour.")
        val pts = ArrayList<GpxPoint>(items.length())
        for (i in 0 until items.length()) {
            val p = items.getJSONObject(i)
            pts += GpxPoint(p.getDouble("lat"), p.getDouble("lng"), if (p.has("alt")) p.getDouble("alt") else null,
                if (p.has("t")) startMs + p.getLong("t") else null, null, null, null)
        }
        return GpxPoint.write(name, pts)
    }

    class TourDetail(
        val id: String, val name: String, val sport: String, val date: String, val difficulty: String,
        val distanceM: Double, val durationS: Long, val upM: Double, val downM: Double,
        /** Revêtements (libellé, part de 0 à 1), du plus présent au moins présent. */
        val surfaces: List<Pair<String, Double>>,
        val gpx: String,
        /** Tronçons Komoot remappés sur les points du GPX (bornes inclusives), avant conversion en intervalles. */
        val surfaceSegments: List<SurfaceSegment> = emptyList(),
    )

    /** Détail d'un tour avec son tracé (converti en GPX, gardé en cache pour les vignettes et le plein écran). */
    fun tour(id: String): TourDetail {
        val json = getJson("https://api.komoot.de/v007/tours/$id?_embedded=coordinates,surfaces&format=coordinate_array")
        val items = json.optJSONObject("_embedded")?.optJSONObject("coordinates")?.optJSONArray("items")
            ?: getJson("https://api.komoot.de/v007/tours/$id/coordinates").optJSONArray("items")
            ?: throw KomootError(0, "Komoot n'a pas renvoyé le tracé de ce tour.")
        if (items.length() < 2) throw KomootError(0, "Tracé vide.")
        val name = json.optString("name", "Tour Komoot")
        val points = (0 until items.length()).map { i ->
            val p = items.getJSONObject(i)
            KomootGpxPoint(p.getDouble("lat"), p.getDouble("lng"), if (p.has("alt")) p.getDouble("alt") else null)
        }
        // Tous les items restent dans le GPX pour préserver les altitudes, y compris celles d'un
        // doublon suivi d'un doublon sans alt. Seuls les calculs et les indices de surfaces utilisent
        // les points que GpxReader conservera à la relecture.
        val gpx = KomootGpx.write(name, points)
        val deduplicated = Surfaces.deduplicateCoordinates(points.map { it.lat to it.lon })
        val n = deduplicated.coordinates.size
        if (n < 2) throw KomootError(0, "Tracé vide.")
        val lat = DoubleArray(n) { deduplicated.coordinates[it].first }
        val lon = DoubleArray(n) { deduplicated.coordinates[it].second }
        val cum = DoubleArray(n)
        for (i in 1 until n) cum[i] = cum[i - 1] + Geo.distance(lat[i - 1], lon[i - 1], lat[i], lon[i])
        val embeddedSurfaces = json.optJSONObject("_embedded")?.optJSONObject("surfaces")?.optJSONArray("items")
        val surfaceSegments = if (embeddedSurfaces == null) emptyList() else
            Surfaces.remapSegments(Surfaces.parseKomoot((0 until embeddedSurfaces.length()).mapNotNull { i ->
                embeddedSurfaces.optJSONObject(i)?.let { o ->
                    val item = HashMap<String, Any?>()
                    item["from"] = o.opt("from")
                    item["to"] = o.opt("to")
                    item["element"] = o.opt("element")
                    item["type"] = o.opt("type")
                    item
                }
            }), deduplicated.keptIndexBySourceIndex)
        runCatching {
            java.io.File(cacheDir, "$id.gpx").writeText(gpx)
            java.io.File(cacheDir, "$id.stamp").writeText(json.optString("changed_at"))
        }
        return TourDetail(id, name, json.optString("sport"), json.optString("date").take(10),
            json.optJSONObject("difficulty")?.optString("grade") ?: "",
            json.optDouble("distance", cum[n - 1]), json.optLong("duration", 0), json.optDouble("elevation_up", 0.0),
            json.optDouble("elevation_down", 0.0), surfaces(json, cum, surfaceSegments), gpx, surfaceSegments)
    }

    /** Tracé déjà lu (null s'il n'est pas en cache ou si le tour a changé depuis, quand [changedAt] est donné). */
    fun cachedGpx(id: String, changedAt: String? = null): String? {
        val f = java.io.File(cacheDir, "$id.gpx")
        if (!f.isFile) return null
        if (changedAt != null && runCatching { java.io.File(cacheDir, "$id.stamp").readText() }.getOrNull() != changedAt) return null
        return runCatching { f.readText() }.getOrNull()
    }

    /** Tracé du tour, depuis le cache s'il est à jour, sinon depuis Komoot. */
    fun gpxFor(t: TourSummary): String = cachedGpx(t.id, t.changedAt) ?: tour(t.id).gpx

    /**
     * Résumé : les parts globales summary restent prioritaires. À défaut, les segments localisés
     * sont convertis en parts par distance ; les anciens tableaux from/to restent aussi lus.
     */
    private fun surfaces(json: JSONObject, cum: DoubleArray, segments: List<SurfaceSegment> = emptyList()): List<Pair<String, Double>> {
        val summary = json.optJSONObject("summary")?.optJSONArray("surfaces") ?: json.optJSONArray("surfaces")
        if (summary == null && segments.isNotEmpty()) {
            return Surfaces.percentagesByDistance(cum, Surfaces.intervalsFromKomoot(segments, cum.size))
                .filter { it.second >= 0.005 }.map { it.first.label to it.second }
        }
        val arr = summary ?: json.optJSONObject("_embedded")?.optJSONObject("surfaces")?.optJSONArray("items") ?: return emptyList()
        val total = cum.last().coerceAtLeast(1.0)
        val parts = LinkedHashMap<String, Double>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val label = surfaceLabel(o.optString("type"))
            val amount = when {
                o.has("amount") -> o.optDouble("amount", 0.0).let { if (it > 1.0) it / 100 else it }
                o.has("from") && o.has("to") -> {
                    val a = o.optInt("from").coerceIn(0, cum.size - 1); val b = o.optInt("to").coerceIn(0, cum.size - 1)
                    (cum[b] - cum[a]) / total
                }
                else -> 0.0
            }
            parts[label] = (parts[label] ?: 0.0) + amount
        }
        return parts.entries.filter { it.value >= 0.005 }.sortedByDescending { it.value }.map { it.key to it.value }
    }

    class KomootError(val code: Int, message: String) : Exception(message)

    private fun getJson(url: String): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", basic(userId, token))
        conn.setRequestProperty("Accept", "application/hal+json, application/json")
        try {
            return JSONObject(read(conn))
        } catch (e: KomootError) {
            if (e.code == 401) throw KomootError(401, "Komoot n'accepte plus la connexion : déconnecte puis reconnecte Komoot.")
            throw e
        }
    }

    private fun read(conn: HttpURLConnection): String {
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        try {
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) throw KomootError(code, "Komoot a répondu $code : ${text.take(200)}")
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun basic(user: String, pass: String) =
        "Basic " + Base64.encodeToString("$user:$pass".toByteArray(), Base64.NO_WRAP)

    // --- Chiffrement du jeton (AES-GCM, clé non exportable du Keystore Android) ---

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(c.iv, Base64.NO_WRAP)
        return iv + ":" + Base64.encodeToString(c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val (iv, data) = stored.split(":", limit = 2)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        return String(c.doFinal(Base64.decode(data, Base64.NO_WRAP)))
    }

    companion object {
        private const val KEY_ALIAS = "spoor-komoot"

        fun isBike(sport: String) = sport.contains("bike") || sport.contains("bicycle") || sport.startsWith("mtb") || sport.startsWith("e_mtb")

        fun gradeLabel(g: String) = when (g) { "easy" -> "facile"; "moderate" -> "moyen"; "difficult" -> "difficile"; else -> g }

        fun surfaceLabel(type: String) = when (type.substringAfter('#')) {
            "asphalt" -> "Asphalte"
            "paved" -> "Revêtu"
            "concrete" -> "Béton"
            "cobbles", "cobblestone", "cobbles_compact", "sett", "paving_stones" -> "Pavés"
            "compacted" -> "Chemin compacté"
            "gravel" -> "Gravier"
            "fine_gravel" -> "Gravier fin"
            "unpaved", "alternative" -> "Non revêtu"
            "ground", "dirt", "earth", "natural" -> "Terre"
            "grass" -> "Herbe"
            "sand" -> "Sable"
            "stone", "rocky", "rock" -> "Rocailleux"
            "wood" -> "Bois"
            "", "unknown" -> "Inconnu"
            else -> type.substringAfter('#').replace('_', ' ').replaceFirstChar { it.uppercase() }
        }

        fun sportLabel(s: String) = when (s) {
            "touringbicycle" -> "vélo"
            "e_touringbicycle" -> "VAE"
            "racebike", "e_racebike" -> "route"
            "mtb_easy", "e_mtb_easy" -> "gravel"
            "mtb", "e_mtb", "mtb_advanced", "e_mtb_advanced", "downhillbike" -> "VTT"
            "hike", "mountaineering" -> "rando"
            "jogging" -> "course"
            else -> s
        }
    }
}
