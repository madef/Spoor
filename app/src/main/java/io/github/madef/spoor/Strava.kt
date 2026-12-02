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
    private val cacheDir = File(context.applicationContext.cacheDir, "strava").apply { mkdirs() }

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
        .appendQueryParameter("scope", "read,read_all,profile:read_all,activity:read_all,activity:write")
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
                old?.designation ?: "",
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

    /**
     * Met à jour une activité déjà sur Strava : nom, type de sport et vélo (seulement si le vélo
     * vient de Strava). Demande l'autorisation activity:write.
     */
    fun updateActivity(id: String, name: String, sport: BikeType?, bike: Bike?) {
        val params = linkedMapOf("name" to name)
        if (sport != null) params["sport_type"] = when (sport) {
            BikeType.GRAVEL -> "GravelRide"
            BikeType.MTB -> "MountainBikeRide"
            else -> "Ride"
        }
        if (bike != null && bike.id.startsWith("strava:")) params["gear_id"] = bike.id.removePrefix("strava:")
        val conn = URL("https://www.strava.com/api/v3/activities/$id").openConnection() as HttpURLConnection
        conn.requestMethod = "PUT"
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer " + token())
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        val body = params.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        conn.outputStream.use { it.write(body.toByteArray()) }
        read(conn)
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
    class RouteSummary(
        val id: String, val name: String, val distanceM: Double, val gainM: Double,
        /** Tracé simplifié (polyline encodée de Strava) pour les vignettes, sans autre requête. */
        val polyline: String, val movingS: Long, val sport: String, val date: String,
    )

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
                    r.optJSONObject("map")?.optString("summary_polyline") ?: "",
                    r.optLong("estimated_moving_time", 0), sportOf(r), r.optString("created_at").take(10),
                )
            }
            if (arr.length() < 50) break
            page++
        }
        return out
    }

    /** Fichier GPX d'un itinéraire Strava (gardé en cache pour le plein écran de l'aperçu). */
    fun routeGpx(id: String): String {
        val conn = URL("https://www.strava.com/api/v3/routes/$id/export_gpx").openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", "Bearer " + token())
        val gpx = read(conn)
        runCatching { File(cacheDir, "$id.gpx").writeText(gpx) }
        return gpx
    }

    fun cachedRouteGpx(id: String): String? = runCatching { File(cacheDir, "$id.gpx").readText() }.getOrNull()

    /** Détail d'un itinéraire (distance, D+, durée estimée, type). */
    fun route(id: String): RouteSummary {
        val r = getJson("https://www.strava.com/api/v3/routes/$id")
        return RouteSummary(id, r.optString("name").ifBlank { "Itinéraire Strava" }, r.optDouble("distance", 0.0),
            r.optDouble("elevation_gain", 0.0), r.optJSONObject("map")?.optString("summary_polyline") ?: "",
            r.optLong("estimated_moving_time", 0), sportOf(r), r.optString("created_at").take(10))
    }

    private fun sportOf(r: JSONObject): String = when (r.optInt("type")) {
        2 -> "course"
        else -> when (r.optInt("sub_type")) { 1 -> "route"; 2 -> "VTT"; 3 -> "cyclo-cross"; 4 -> "trail"; 5 -> "gravel"; else -> "vélo" }
    }

    /** Une activité vélo de Strava (sortie faite), sans son tracé. */
    class Activity(
        val id: String, val name: String, val startMs: Long, val distanceM: Double, val movingS: Long, val totalS: Long,
        val gainM: Double, val maxKmh: Double, val avgPower: Int?, val maxPower: Int?, val avgHr: Int?, val maxHr: Int?,
        val avgCad: Int?, val polyline: String,
    )

    /**
     * Activités vélo commencées après [afterS] (secondes epoch, 0 = toutes), par pages de 200.
     * Demande l'autorisation activity:read_all : une connexion d'avant le build 44 doit être refaite.
     */
    fun activities(afterS: Long): List<Activity> {
        val out = ArrayList<Activity>()
        var page = 1
        while (page <= 100) {
            val arr = try {
                getArray("https://www.strava.com/api/v3/athlete/activities?after=$afterS&per_page=200&page=$page")
            } catch (e: IllegalStateException) {
                if (e.message?.contains(" 401") == true || e.message?.contains(" 403") == true)
                    throw IllegalStateException("Strava refuse la lecture des sorties : reconnecte Strava (Configuration → Strava) pour l'autoriser.")
                throw e
            }
            for (i in 0 until arr.length()) {
                val a = arr.getJSONObject(i)
                val type = a.optString("sport_type").ifEmpty { a.optString("type") }
                if (!type.contains("Ride") && type != "Velomobile" && type != "Handcycle") continue
                val start = runCatching { java.time.Instant.parse(a.getString("start_date")).toEpochMilli() }.getOrNull() ?: continue
                fun intOrNull(k: String) = if (a.has(k) && !a.isNull(k)) Math.round(a.getDouble(k)).toInt().takeIf { it > 0 } else null
                out += Activity(
                    a.optString("id_str").ifEmpty { a.optLong("id").toString() }, a.optString("name"), start,
                    a.optDouble("distance", 0.0), a.optLong("moving_time"), a.optLong("elapsed_time"),
                    a.optDouble("total_elevation_gain", 0.0), a.optDouble("max_speed", 0.0) * 3.6,
                    if (a.optBoolean("device_watts", false)) intOrNull("average_watts") else null,
                    if (a.optBoolean("device_watts", false)) intOrNull("max_watts") else null,
                    intOrNull("average_heartrate"), intOrNull("max_heartrate"), intOrNull("average_cadence"),
                    a.optJSONObject("map")?.optString("summary_polyline") ?: "",
                )
            }
            if (arr.length() < 200) break
            page++
        }
        return out
    }

    /** Tracé complet d'une activité (flux Strava), converti en GPX avec puissance, cardio et cadence. */
    fun activityGpx(id: String, startMs: Long, name: String): String {
        val json = getJson("https://www.strava.com/api/v3/activities/$id/streams?keys=latlng,altitude,time,heartrate,watts,cadence&key_by_type=true")
        fun data(k: String) = json.optJSONObject(k)?.optJSONArray("data")
        val ll = data("latlng") ?: throw IllegalStateException("Cette activité Strava n'a pas de tracé GPS.")
        val time = data("time"); val alt = data("altitude"); val hr = data("heartrate"); val w = data("watts"); val cad = data("cadence")
        val pts = ArrayList<GpxPoint>(ll.length())
        for (i in 0 until ll.length()) {
            val p = ll.optJSONArray(i) ?: continue
            pts += GpxPoint(p.getDouble(0), p.getDouble(1), alt?.optDouble(i)?.takeIf { !it.isNaN() },
                time?.let { startMs + it.optLong(i) * 1000 }, w?.optInt(i, -1)?.takeIf { it >= 0 },
                hr?.optInt(i, 0)?.takeIf { it > 0 }, cad?.optInt(i, -1)?.takeIf { it >= 0 })
        }
        return GpxPoint.write(name, pts)
    }

    /** Meilleurs efforts d'une activité, sans son tracé. */
    class Efforts(val curve: IntArray, val hrPeak: Int, val hasPower: Boolean)

    /**
     * Meilleurs efforts de puissance et FC max (5 s) d'une activité, à partir des seuls flux
     * temps, puissance, cardio et « en mouvement » : environ dix fois plus léger que le tracé
     * complet, et marche aussi pour le home trainer (pas de GPS).
     */
    fun activityEfforts(id: String): Efforts {
        val json = getJson("https://www.strava.com/api/v3/activities/$id/streams?keys=time,watts,heartrate,moving&key_by_type=true")
        fun data(k: String) = json.optJSONObject(k)?.optJSONArray("data")
        val time = data("time") ?: return Efforts(IntArray(RideAnalysis.DURATIONS.size) { -1 }, 0, false)
        val w = data("watts"); val hr = data("heartrate"); val mv = data("moving")
        val p = ArrayList<Double>(time.length()); val h = ArrayList<Double>(time.length())
        for (i in 1 until time.length()) {
            val dt = time.optLong(i) - time.optLong(i - 1)
            if (dt <= 0 || dt > 10) continue
            if (mv != null && !mv.optBoolean(i, true)) continue
            val pw = w?.optDouble(i)?.takeIf { !it.isNaN() } ?: 0.0
            val hv = hr?.optDouble(i)?.takeIf { !it.isNaN() } ?: 0.0
            repeat(dt.toInt()) { p += pw; h += hv }
        }
        val curve = if (w != null) RideAnalysis.bests(p.toDoubleArray()) else IntArray(RideAnalysis.DURATIONS.size) { -1 }
        val peak = if (hr != null) RideAnalysis.bestAvg(h.toDoubleArray(), 5).coerceAtLeast(0) else 0
        return Efforts(curve, peak, w != null)
    }

    companion object {
        /** Décode une polyline Google/Strava en latitudes et longitudes. */
        fun decodePolyline(s: String): Pair<DoubleArray, DoubleArray> {
            val la = ArrayList<Double>(); val lo = ArrayList<Double>()
            var i = 0; var lat = 0; var lon = 0
            while (i < s.length) {
                for (k in 0..1) {
                    var result = 0; var shift = 0; var b: Int
                    do { b = s[i++].code - 63; result = result or ((b and 0x1f) shl shift); shift += 5 } while (b >= 0x20 && i < s.length)
                    val d = if (result and 1 != 0) (result shr 1).inv() else result shr 1
                    if (k == 0) lat += d else lon += d
                }
                la += lat / 1e5; lo += lon / 1e5
            }
            return la.toDoubleArray() to lo.toDoubleArray()
        }
    }

    private fun getArray(url: String): org.json.JSONArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", "Bearer " + token())
        return org.json.JSONArray(read(conn))
    }
}
