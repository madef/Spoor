package io.github.madef.spoor

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max

/**
 * Météo d'une sortie enregistrée.
 *
 * - « Réel » : météo observée heure par heure aux points du tracé (Open-Meteo : modèles des
 *   3 derniers mois, puis archive de réanalyse depuis 1940). Marche aussi pour les anciennes
 *   sorties. Lue une fois puis gardée dans files/meteo/<sortie>.json.
 * - « Prévu » : prévision relevée au départ d'une sortie Spoor (s'il y avait du réseau), gardée
 *   dans files/meteo/prevu-<heure>.json et retrouvée par l'heure de départ.
 */
object RideWeather {

    fun dir(context: Context) = File(context.filesDir, "meteo").apply { mkdirs() }

    fun cached(context: Context, name: String): RouteWeather.Forecast? =
        File(dir(context), "$name.json").takeIf { it.isFile }?.let { f ->
            runCatching { RouteWeather.Forecast.fromJson(JSONObject(f.readText())) }.getOrNull()
        }

    /** Lit la météo observée pendant la sortie (réseau : hors du fil principal) et la garde. */
    fun fetch(context: Context, name: String, t: RideTrack): RouteWeather.Forecast {
        val first = t.time.firstOrNull { it != 0L } ?: throw IllegalStateException("Sortie sans heures")
        val last = t.time.lastOrNull { it != 0L } ?: first
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val range = "&start_date=${day.format(java.util.Date(first))}&end_date=${day.format(java.util.Date(last))}"
        val ageDays = (System.currentTimeMillis() - first) / 86_400_000
        // Moins de 3 mois : données des modèles (à jour) ; au-delà : archive de réanalyse.
        val base = if (ageDays < 85) "https://api.open-meteo.com/v1/forecast" else "https://archive-api.open-meteo.com/v1/archive"
        val f = RouteWeather.fetch(t, base, range)
        // Pas encore complète (sortie du jour en cours de mise à jour) : on ne garde pas.
        if (last / 1000 <= f.lastS && System.currentTimeMillis() - last > 3 * 3600_000) {
            runCatching { File(dir(context), "$name.json").writeText(f.toJson().toString()) }
        }
        return f
    }

    /** Météo point par point avec les vraies heures de passage. */
    fun observed(t: RideTrack, f: RouteWeather.Forecast): RouteWeather.Plan {
        val pass = LongArray(t.size)
        var last = t.time.firstOrNull { it != 0L } ?: 0L
        for (i in 0 until t.size) { if (t.time[i] != 0L) last = t.time[i]; pass[i] = last }
        val moving = t.speed.filter { it > 2 }
        return RouteWeather.evaluate(t, f, pass, if (moving.isEmpty()) 20.0 else moving.average(), t.speed)
    }

    // ---------- Résumé ----------
    class Summary(
        val tempMin: Double, val tempMax: Double, val feelMin: Double,
        val windAvg: Double, val windFrom: Double, val gustMax: Double,
        val rainMm: Double, val rainFromM: Double, val rainToM: Double,
        val facePct: Int, val sidePct: Int, val backPct: Int,
    )

    fun summary(t: RideTrack, f: RouteWeather.Forecast, p: RouteWeather.Plan): Summary {
        var face = 0.0; var side = 0.0; var back = 0.0
        var rain = 0.0; var rainFrom = -1.0; var rainTo = -1.0
        var u = 0.0; var v = 0.0; var ws = 0.0; var n = 0; var gust = 0.0
        for (i in 1 until t.size) {
            val d = t.cum[i] - t.cum[i - 1]
            val h = p.head[i]
            if (h.isNaN()) continue
            when { h > RouteWeather.HEAD_KMH -> face += d; h < -RouteWeather.HEAD_KMH -> back += d; else -> side += d }
            val dt = if (t.time[i] != 0L && t.time[i - 1] != 0L) (t.time[i] - t.time[i - 1]) / 3600_000.0 else 0.0
            if (dt in 0.0..0.05) rain += p.rain[i] * dt
            if (p.rain[i] >= RouteWeather.RAIN_MMH) { if (rainFrom < 0) rainFrom = t.cum[i]; rainTo = t.cum[i] }
            u += p.windKmh[i] * Math.sin(Math.toRadians(p.windFrom[i])); v += p.windKmh[i] * Math.cos(Math.toRadians(p.windFrom[i]))
            ws += p.windKmh[i]; n++
            val k = if (t.lengthM > 0) (t.cum[i] / t.lengthM * (f.samples - 1)).toInt().coerceIn(0, f.samples - 1) else 0
            val g = f.gust(k, p.passMs[i] / 1000)
            if (!g.isNaN()) gust = max(gust, g)
        }
        val tot = max(1.0, face + side + back)
        val temps = p.temp.filter { !it.isNaN() }
        val feels = p.feel.filter { !it.isNaN() }
        return Summary(
            temps.minOrNull() ?: Double.NaN, temps.maxOrNull() ?: Double.NaN, feels.minOrNull() ?: Double.NaN,
            if (n > 0) ws / n else 0.0, (Math.toDegrees(Math.atan2(u, v)) + 360) % 360, gust,
            rain, rainFrom, rainTo,
            (face / tot * 100).toInt(), (side / tot * 100).toInt(), (back / tot * 100).toInt(),
        )
    }

    /**
     * Temps gagné (négatif) ou perdu (positif) à cause du vent, estimé : à chaque point on garde
     * la même puissance et on cherche la vitesse qu'on aurait eue sans vent (mêmes formules que
     * la puissance estimée : pente, roulement, air).
     */
    fun windCostS(t: RideTrack, p: RouteWeather.Plan): Long? {
        if (!t.has(TrackMode.SPEED)) return null
        var cost = 0.0
        val m = t.massKg
        val crr = t.bikeType.crr; val cda = t.bikeType.cda
        fun power(v: Double, g: Double, air: Double, rho: Double): Double {
            val a = v + air / 3.6
            return (m * 9.81 * (crr + g) * v + 0.5 * rho * cda * a * abs(a) * v) / 0.97
        }
        for (i in 1 until t.size) {
            if (t.time[i] == 0L || t.time[i - 1] == 0L) continue
            val dt = (t.time[i] - t.time[i - 1]) / 1000.0
            val v = t.speed[i] / 3.6
            if (dt <= 0 || dt > 10 || v < 2) continue
            val h = p.head[i].takeIf { !it.isNaN() } ?: continue
            val g = (t.grade[i] / 100).coerceIn(-0.25, 0.25)
            val alt = t.profile[i].takeIf { !it.isNaN() } ?: 0.0
            val rho = 1.225 * Math.exp(-alt / 8434.0)
            val target = power(v, g, h, rho)
            if (target <= 5) continue // roue libre en descente : on ne sait pas
            var lo = 0.5; var hi = 30.0
            repeat(30) { val mid = (lo + hi) / 2; if (power(mid, g, 0.0, rho) < target) lo = mid else hi = mid }
            val v0 = (lo + hi) / 2
            cost += dt * (1 - v / v0)
        }
        return Math.round(cost)
    }

    // ---------- Prévu au départ ----------
    class Planned(val startMs: Long, val timesS: LongArray, val temp: DoubleArray, val rainProb: DoubleArray,
                  val rain: DoubleArray, val wind: DoubleArray, val windFrom: DoubleArray) {
        /** Valeurs entre deux heures (secondes) : min, max ou moyenne selon le besoin de l'écran. */
        fun range(fromS: Long, toS: Long): List<Int> = timesS.indices.filter { timesS[it] in (fromS - 3600)..toS }
    }

    /** Enregistre la prévision lue au départ (appelé par [Wind] au premier relevé de la sortie). */
    fun savePlanned(context: Context, json: JSONObject) {
        val start = json.getLong("startMs")
        runCatching { File(dir(context), "prevu-$start.json").writeText(json.toString()) }
    }

    /** Prévision relevée au départ d'une sortie commencée vers [startMs] (±20 min). */
    fun planned(context: Context, startMs: Long): Planned? {
        val f = dir(context).listFiles()?.filter { it.name.startsWith("prevu-") }
            ?.minByOrNull { abs((it.name.removePrefix("prevu-").removeSuffix(".json").toLongOrNull() ?: 0L) - startMs) }
            ?: return null
        val at = f.name.removePrefix("prevu-").removeSuffix(".json").toLongOrNull() ?: return null
        if (abs(at - startMs) > 20 * 60_000) return null
        return runCatching {
            val o = JSONObject(f.readText())
            val h = o.getJSONObject("hourly")
            fun arr(k: String) = h.optJSONArray(k)?.let { a -> DoubleArray(a.length()) { a.optDouble(it) } } ?: DoubleArray(0)
            val t = h.getJSONArray("time")
            Planned(at, LongArray(t.length()) { t.getLong(it) }, arr("temperature_2m"), arr("precipitation_probability"),
                arr("precipitation"), arr("wind_speed_10m"), arr("wind_direction_10m"))
        }.getOrNull()
    }

    /** Prévision horaire au point de départ, pour les 12 prochaines heures (réseau). */
    fun fetchPlanned(lat: Double, lon: Double): JSONObject {
        val url = URL(String.format(Locale.US, "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f", lat, lon) +
            "&hourly=temperature_2m,precipitation_probability,precipitation,wind_speed_10m,wind_direction_10m" +
            "&wind_speed_unit=kmh&timeformat=unixtime&timezone=GMT&forecast_hours=12")
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        try {
            return JSONObject(conn.inputStream.bufferedReader().readText()).put("startMs", System.currentTimeMillis())
        } finally {
            conn.disconnect()
        }
    }

    fun compass(deg: Double): String = listOf("N", "NE", "E", "SE", "S", "SO", "O", "NO")[(((deg % 360) + 382.5) / 45).toInt() % 8]
}
