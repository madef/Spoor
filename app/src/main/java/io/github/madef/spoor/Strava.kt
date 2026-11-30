package io.github.madef.spoor

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Connecteur Strava. Chaque utilisateur crée sa propre « application API » Strava :
 * l'identifiant et le secret restent sur son téléphone, jamais dans le dépôt.
 */
class Strava(context: Context) {
    private val scheme = if (context.packageName.endsWith(".nav")) "spoornav" else "spoor"
    val redirect = "$scheme://localhost/strava"

    private val prefs = context.applicationContext.getSharedPreferences("strava", Context.MODE_PRIVATE)

    var clientId: String
        get() = prefs.getString("clientId", "")!!
        set(v) = prefs.edit().putString("clientId", v.trim()).apply()
    var clientSecret: String
        get() = prefs.getString("clientSecret", "")!!
        set(v) = prefs.edit().putString("clientSecret", v.trim()).apply()
    var autoUpload: Boolean
        get() = prefs.getBoolean("autoUpload", true)
        set(v) = prefs.edit().putBoolean("autoUpload", v).apply()

    /** Envoi automatique seulement au-delà de cette distance (m) et de ce temps en mouvement (min). */
    var minDistanceM: Int
        get() = prefs.getInt("minDistanceM", 10)
        set(v) = prefs.edit().putInt("minDistanceM", v).apply()

    var minMovingMin: Int
        get() = prefs.getInt("minMovingMin", 0)
        set(v) = prefs.edit().putInt("minMovingMin", v).apply()

    private fun dist(m: Double) = if (m < 1000) "${m.toInt()} m" else Fmt.km(m)

    /** Raison de ne pas envoyer automatiquement cette sortie, ou null si elle passe les seuils. */
    fun skipReason(s: RideSummary): String? = when {
        s.distanceM < minDistanceM -> "moins de ${dist(minDistanceM.toDouble())} (${dist(s.distanceM)})"
        s.movingS < minMovingMin * 60L -> "moins de $minMovingMin min en mouvement (${s.movingS / 60} min)"
        else -> null
    }

    private var accessToken: String
        get() = prefs.getString("access", "")!!
        set(v) = prefs.edit().putString("access", v).apply()
    private var refreshToken: String
        get() = prefs.getString("refresh", "")!!
        set(v) = prefs.edit().putString("refresh", v).apply()
    private var expiresAt: Long
        get() = prefs.getLong("expiresAt", 0)
        set(v) = prefs.edit().putLong("expiresAt", v).apply()
    var athleteName: String
        get() = prefs.getString("athlete", "")!!
        private set(v) = prefs.edit().putString("athlete", v).apply()

    val connected: Boolean get() = refreshToken.isNotEmpty()

    fun authorizeUri(): Uri = Uri.parse("https://www.strava.com/oauth/mobile/authorize").buildUpon()
        .appendQueryParameter("client_id", clientId)
        .appendQueryParameter("redirect_uri", redirect)
        .appendQueryParameter("response_type", "code")
        .appendQueryParameter("approval_prompt", "auto")
        .appendQueryParameter("scope", "read,read_all,profile:read_all,activity:write")
        .build()

    fun disconnect() {
        prefs.edit().remove("access").remove("refresh").remove("expiresAt").remove("athlete").apply()
    }

    /** Échange le code reçu au retour de Strava contre les jetons (hors du fil principal). */
    fun exchangeCode(code: String) {
        val json = postForm("https://www.strava.com/oauth/token", mapOf(
            "client_id" to clientId, "client_secret" to clientSecret,
            "code" to code, "grant_type" to "authorization_code",
        ))
        saveTokens(json)
        json.optJSONObject("athlete")?.let {
            athleteName = "${it.optString("firstname")} ${it.optString("lastname")}".trim()
        }
    }

    private fun saveTokens(json: JSONObject) {
        accessToken = json.getString("access_token")
        refreshToken = json.getString("refresh_token")
        expiresAt = json.getLong("expires_at")
    }

    private fun token(): String {
        if (!connected) throw IllegalStateException("Strava n'est pas connecté")
        if (System.currentTimeMillis() / 1000 > expiresAt - 120) {
            saveTokens(postForm("https://www.strava.com/oauth/token", mapOf(
                "client_id" to clientId, "client_secret" to clientSecret,
                "refresh_token" to refreshToken, "grant_type" to "refresh_token",
            )))
        }
        return accessToken
    }

    /**
     * Récupère le poids de l'athlète et ses vélos, et les fusionne avec les vélos locaux
     * (les capteurs associés sont conservés). Renvoie un résumé.
     */
    fun syncBikes(settings: Settings): String {
        val athlete = getJson("https://www.strava.com/api/v3/athlete")
        val weight = athlete.optDouble("weight", 0.0)
        if (weight > 30) settings.riderKg = Math.round(weight + 2) // + vêtements et chaussures
        val arr = athlete.optJSONArray("bikes") ?: org.json.JSONArray()
        val bikes = settings.bikes.toMutableList()
        var count = 0
        for (i in 0 until arr.length()) {
            val summary = arr.getJSONObject(i)
            val id = "strava:" + summary.getString("id")
            val gear = runCatching { getJson("https://www.strava.com/api/v3/gear/" + summary.getString("id")) }.getOrNull()
            val type = when (gear?.optInt("frame_type")) {
                1 -> BikeType.MTB
                3, 4 -> BikeType.ROAD
                else -> BikeType.GRAVEL
            }
            val existing = bikes.indexOfFirst { it.id == id }
            val gearWeight = gear?.optDouble("weight", 0.0) ?: 0.0
            val old = bikes.getOrNull(existing)
            val bike = Bike(
                id,
                summary.optString("name").ifBlank { gear?.optString("model_name") ?: "Vélo" },
                old?.type ?: type,
                if (gearWeight > 3) gearWeight else old?.weightKg ?: 10.0,
                old?.wheelMm ?: 2150,
                old?.sensors ?: emptySet(),
            )
            if (existing >= 0) bikes[existing] = bike else bikes += bike
            count++
        }
        settings.bikes = bikes
        return "$count vélo(s) importé(s)" + if (weight > 30) ", poids ${weight.toInt()} kg" else ""
    }

    /** Envoie un fichier GPX ; renvoie l'identifiant d'envoi Strava. */
    fun uploadGpx(file: File, name: String): String {
        val boundary = "spoor" + System.currentTimeMillis()
        val conn = URL("https://www.strava.com/api/v3/uploads").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer " + token())
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        DataOutputStream(conn.outputStream).use { out ->
            fun field(k: String, v: String) {
                out.writeBytes("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n")
                out.write(v.toByteArray()); out.writeBytes("\r\n")
            }
            field("data_type", "gpx")
            field("name", name)
            out.writeBytes("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"${file.name}\"\r\n")
            out.writeBytes("Content-Type: application/gpx+xml\r\n\r\n")
            file.inputStream().use { it.copyTo(out) }
            out.writeBytes("\r\n--$boundary--\r\n")
        }
        return JSONObject(read(conn)).optString("id_str", "?")
    }

    private fun getJson(url: String): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", "Bearer " + token())
        return JSONObject(read(conn))
    }

    private fun postForm(url: String, params: Map<String, String>): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        val body = params.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        conn.outputStream.use { it.write(body.toByteArray()) }
        return JSONObject(read(conn))
    }

    private fun read(conn: HttpURLConnection): String {
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        try {
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) throw IllegalStateException("Strava a répondu $code : ${text.take(200)}")
            return text
        } finally {
            conn.disconnect()
        }
    }

    /** Itinéraires Strava de l'athlète (les siens et ceux qu'il a enregistrés). */
    class RouteSummary(val id: String, val name: String, val distanceM: Double, val gainM: Double)

    fun listRoutes(): List<RouteSummary> {
        val athleteId = getJson("https://www.strava.com/api/v3/athlete").getLong("id")
        val out = mutableListOf<RouteSummary>()
        var page = 1
        while (page <= 5) {
            val arr = getArray("https://www.strava.com/api/v3/athletes/$athleteId/routes?per_page=50&page=$page")
            for (i in 0 until arr.length()) {
                val r = arr.getJSONObject(i)
                out += RouteSummary(
                    r.optString("id_str").ifEmpty { r.optLong("id").toString() },
                    r.optString("name").ifBlank { "Itinéraire Strava" },
                    r.optDouble("distance", 0.0), r.optDouble("elevation_gain", 0.0),
                )
            }
            if (arr.length() < 50) break
            page++
        }
        return out
    }

    /** Fichier GPX d'un itinéraire Strava. */
    fun routeGpx(id: String): String {
        val conn = URL("https://www.strava.com/api/v3/routes/$id/export_gpx").openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", "Bearer " + token())
        return read(conn)
    }

    private fun getArray(url: String): org.json.JSONArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", "Bearer " + token())
        return org.json.JSONArray(read(conn))
    }
}
