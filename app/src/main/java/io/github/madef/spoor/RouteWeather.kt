package io.github.madef.spoor

import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Météo prévue le long d'un itinéraire : on estime l'heure de passage à chaque point (vitesse
 * moyenne, ralentie en montée), puis on lit la prévision horaire Open-Meteo à cet endroit et à
 * ce moment. Une seule requête couvre tout le tracé (points tous les ~5 km) et 7 jours, ce qui
 * permet de changer l'heure de départ sans nouvel appel réseau.
 */
object RouteWeather {

    val FACE = Color.rgb(0xE8, 0x23, 0x1A)
    val SIDE = Color.rgb(0xC9, 0xB7, 0xA6)
    val BACK = Color.rgb(0x5F, 0xD0, 0x68)
    val RAIN = Color.rgb(0xB3, 0x8C, 0xFF)

    /** Seuil de vent de face / de dos (km/h, composante dans l'axe du tracé). */
    const val HEAD_KMH = 5.0
    /** Pluie comptée à partir de ce cumul horaire (mm/h). */
    const val RAIN_MMH = 0.3

    /** Prévision horaire aux points d'échantillonnage (répartis régulièrement le long du tracé). */
    class Forecast(
        val samples: Int,
        val timesS: LongArray,
        val temp: Array<DoubleArray>,
        val rain: Array<DoubleArray>,
        val windU: Array<DoubleArray>, // composantes du vecteur « d'où vient le vent », km/h
        val windV: Array<DoubleArray>,
        val gust: Array<DoubleArray>? = null,
    ) {
        val firstS get() = timesS.first()
        val lastS get() = timesS.last()

        /** Valeur interpolée entre deux heures ; NaN hors de la prévision. */
        private fun at(arr: DoubleArray, s: Long): Double {
            if (s < timesS.first() || s > timesS.last()) return Double.NaN
            var i = timesS.binarySearch(s)
            if (i >= 0) return arr[i]
            i = -i - 2
            val f = (s - timesS[i]).toDouble() / (timesS[i + 1] - timesS[i])
            return arr[i] + (arr[i + 1] - arr[i]) * f
        }

        fun temp(k: Int, s: Long) = at(temp[k], s)
        fun gust(k: Int, s: Long) = gust?.let { at(it[k], s) } ?: Double.NaN

        /** Pour garder la météo d'une sortie dans un fichier. */
        fun toJson(): JSONObject {
            fun arr(a: Array<DoubleArray>) = JSONArray().apply { a.forEach { r -> put(JSONArray().apply { r.forEach { put(Math.round(it * 10) / 10.0) } }) } }
            return JSONObject().put("samples", samples).put("times", JSONArray().apply { timesS.forEach { put(it) } })
                .put("temp", arr(temp)).put("rain", arr(rain)).put("u", arr(windU)).put("v", arr(windV))
                .apply { gust?.let { put("gust", arr(it)) } }
        }
        fun rain(k: Int, s: Long) = at(rain[k], s)

        /** Vent (km/h) et direction d'où il vient (degrés). */
        fun wind(k: Int, s: Long): Pair<Double, Double> {
            val u = at(windU[k], s); val v = at(windV[k], s)
            return sqrt(u * u + v * v) to (Math.toDegrees(atan2(u, v)) + 360) % 360
        }

        companion object {
            fun fromJson(o: JSONObject): Forecast {
                fun arr(k: String) = o.getJSONArray(k).let { a -> Array(a.length()) { i -> a.getJSONArray(i).let { r -> DoubleArray(r.length()) { r.getDouble(it) } } } }
                val t = o.getJSONArray("times")
                return Forecast(o.getInt("samples"), LongArray(t.length()) { t.getLong(it) }, arr("temp"), arr("rain"), arr("u"), arr("v"),
                    if (o.has("gust")) arr("gust") else null)
            }
        }
    }

    /** Prévision Open-Meteo pour le tracé (réseau : hors du fil principal). */
    fun fetch(t: RideTrack): Forecast = fetch(t, "https://api.open-meteo.com/v1/forecast", "&forecast_days=7")

    /**
     * Météo horaire Open-Meteo aux points du tracé : [base] est l'adresse de l'API (prévision ou
     * archive), [range] la période (« &forecast_days=7 » ou « &start_date=…&end_date=… »).
     */
    fun fetch(t: RideTrack, base: String, range: String): Forecast {
        val n = ((t.lengthM / 5000).toInt() + 1).coerceIn(2, 60)
        val idx = IntArray(n) { k -> indexAt(t, t.lengthM * k / (n - 1)) }
        val lats = idx.joinToString(",") { String.format(Locale.US, "%.3f", t.lat[it]) }
        val lons = idx.joinToString(",") { String.format(Locale.US, "%.3f", t.lon[it]) }
        val url = URL("$base?latitude=$lats&longitude=$lons" +
            "&hourly=temperature_2m,precipitation,wind_speed_10m,wind_direction_10m,wind_gusts_10m" +
            "&wind_speed_unit=kmh&timeformat=unixtime&timezone=GMT$range")
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        val body = try {
            if (conn.responseCode != 200) {
                val err = conn.errorStream?.bufferedReader()?.readText().orEmpty()
                throw IllegalStateException("Open-Meteo ${conn.responseCode} ${runCatching { JSONObject(err).optString("reason") }.getOrDefault("")}")
            }
            conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
        val arr = if (body.trimStart().startsWith("[")) JSONArray(body) else JSONArray().put(JSONObject(body))
        val first = arr.getJSONObject(0).getJSONObject("hourly").getJSONArray("time")
        val times = LongArray(first.length()) { first.getLong(it) }
        fun series(k: Int, name: String): DoubleArray {
            val a = arr.getJSONObject(k).getJSONObject("hourly").getJSONArray(name)
            val out = DoubleArray(times.size) { a.optDouble(it) }
            // Trous éventuels : on recopie la dernière valeur connue.
            var last = out.firstOrNull { !it.isNaN() } ?: 0.0
            for (i in out.indices) if (out[i].isNaN()) out[i] = last else last = out[i]
            return out
        }
        val temp = Array(n) { series(it, "temperature_2m") }
        val rain = Array(n) { series(it, "precipitation") }
        val ws = Array(n) { series(it, "wind_speed_10m") }
        val wd = Array(n) { series(it, "wind_direction_10m") }
        val u = Array(n) { k -> DoubleArray(times.size) { ws[k][it] * sin(Math.toRadians(wd[k][it])) } }
        val v = Array(n) { k -> DoubleArray(times.size) { ws[k][it] * cos(Math.toRadians(wd[k][it])) } }
        val gust = runCatching { Array(n) { series(it, "wind_gusts_10m") } }.getOrNull()
        return Forecast(n, times, temp, rain, u, v, gust)
    }

    private fun indexAt(t: RideTrack, m: Double): Int {
        var i = t.cum.indexOfFirst { it >= m }
        if (i < 0) i = t.size - 1
        return i
    }

    /** Heures de passage et météo en chaque point du tracé, pour un départ donné. */
    class Plan(
        val departMs: Long,
        val avgKmh: Double,
        val passMs: LongArray,
        val heading: DoubleArray,
        val windKmh: DoubleArray,
        val windFrom: DoubleArray,
        val head: DoubleArray,   // composante de face (+) ou de dos (−), km/h
        val temp: DoubleArray,
        val feel: DoubleArray,   // ressenti à vélo (vent relatif compris)
        val rain: DoubleArray,   // mm/h
        val beyond: Boolean,     // une partie du parcours sort de la prévision
    ) {
        val endMs get() = passMs.last()

        /** Angle du vent par rapport au cycliste au point [i] : 0 = de face, 90 = de droite. */
        fun relative(i: Int) = ((windFrom[i] - heading[i]) % 360 + 360) % 360

        fun colors(): IntArray = IntArray(head.size) { i ->
            when {
                head[i].isNaN() -> RideTrack.DIM
                head[i] > HEAD_KMH -> FACE
                head[i] < -HEAD_KMH -> BACK
                else -> SIDE
            }
        }

        fun raining(): BooleanArray = BooleanArray(rain.size) { rain[it] >= RAIN_MMH }

        /** Pénibilité moyenne (0 = idéal) : vent de face, pluie, froid ressenti. */
        fun penalty(): Double {
            var s = 0.0; var n = 0
            for (i in head.indices) {
                if (head[i].isNaN()) continue
                s += max(0.0, head[i]) / 20 + rain[i] * 0.9 + max(0.0, 2 - feel[i]) / 10
                n++
            }
            return if (n == 0) Double.NaN else s / n
        }

        /** Note sur 10 (10 = conditions idéales). */
        fun score(): Int = penalty().let { if (it.isNaN()) 0 else (10 - it * 7).roundToInt().coerceIn(0, 10) }
    }

    /**
     * Heures de passage : vitesse relative plus faible en montée et plus forte en descente,
     * puis mise à l'échelle pour que la moyenne sur tout le tracé soit [avgKmh].
     */
    fun plan(t: RideTrack, f: Forecast, departMs: Long, avgKmh: Double): Plan {
        val n = t.size
        val grade = t.grade
        val raw = DoubleArray(n)
        for (i in 1 until n) {
            val v = (avgKmh + 1.2 - 1.6 * grade[i]).coerceIn(8.0, 45.0)
            raw[i] = raw[i - 1] + (t.cum[i] - t.cum[i - 1]) / (v / 3.6)
        }
        val totalS = t.lengthM / (avgKmh / 3.6)
        val scale = if (raw[n - 1] > 0) totalS / raw[n - 1] else 1.0
        val pass = LongArray(n) { departMs + (raw[it] * scale * 1000).toLong() }
        return evaluate(t, f, pass, avgKmh, null)
    }

    /**
     * Météo en chaque point pour des heures de passage données : prévues ([plan]) ou réelles
     * (sortie enregistrée, avec sa vitesse [speedKmh] point par point pour le ressenti).
     */
    fun evaluate(t: RideTrack, f: Forecast, pass: LongArray, avgKmh: Double, speedKmh: DoubleArray?): Plan {
        val n = t.size
        val departMs = pass.first()

        // Cap lissé sur ±100 m.
        val heading = DoubleArray(n)
        var a = 0; var b = 0
        for (i in 0 until n) {
            while (t.cum[i] - t.cum[a] > 100) a++
            while (b < n - 1 && t.cum[b] - t.cum[i] < 100) b++
            heading[i] = if (a != b) Geo.bearing(t.lat[a], t.lon[a], t.lat[b], t.lon[b]) else 0.0
        }

        val ws = DoubleArray(n); val wf = DoubleArray(n); val head = DoubleArray(n)
        val temp = DoubleArray(n); val feel = DoubleArray(n); val rain = DoubleArray(n)
        var beyond = false
        for (i in 0 until n) {
            val k = if (t.lengthM > 0) (t.cum[i] / t.lengthM * (f.samples - 1)).roundToInt().coerceIn(0, f.samples - 1) else 0
            var s = pass[i] / 1000
            if (s > f.lastS) { beyond = true; s = f.lastS }
            if (s < f.firstS) s = f.firstS
            val (speed, from) = f.wind(k, s)
            ws[i] = speed; wf[i] = from
            head[i] = speed * cos(Math.toRadians(from - heading[i]))
            temp[i] = f.temp(k, s)
            rain[i] = f.rain(k, s)
            feel[i] = cyclistFeel(temp[i], (speedKmh?.get(i)?.takeIf { it > 2 } ?: avgKmh) + head[i])
        }
        return Plan(departMs, avgKmh, pass, heading, ws, wf, head, temp, feel, rain, beyond)
    }

    /**
     * Ressenti à vélo : refroidissement éolien (formule canadienne) avec la vitesse de l'air
     * vue par le cycliste. Au-dessus de 15 °C on garde la température.
     */
    fun cyclistFeel(tempC: Double, airKmh: Double): Double {
        if (tempC.isNaN() || tempC > 15) return tempC
        val v = max(5.0, airKmh).pow(0.16)
        return 13.12 + 0.6215 * tempC - 11.37 * v + 0.3965 * tempC * v
    }

    fun sideLabel(rel: Double): String {
        val a = if (rel > 180) 360 - rel else rel
        return when {
            a < 30 -> "de face"
            a < 70 -> "de 3/4 face"
            a < 110 -> "de côté"
            a < 150 -> "de 3/4 dos"
            else -> "dans le dos"
        }
    }
}
