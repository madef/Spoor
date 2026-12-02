package io.github.madef.spoor

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Analyse d'une sortie, calculée sur le téléphone à partir de sa trace : puissance (moyenne,
 * normalisée, intensité, charge, énergie), meilleurs efforts, zones de puissance et de cardio,
 * dérive cardiaque, cadence, arrêts et montées.
 *
 * Les calculs se font sur une série « une valeur par seconde en mouvement » : chaque point est
 * répété autant de secondes qu'il en couvre, les arrêts (vitesse < 2 km/h ou trou de plus de 10 s)
 * sont retirés.
 */
class RideAnalysis private constructor(val t: RideTrack, ftpW: Int?, hrMaxBpm: Int?) {

    /** Seconde en mouvement → indice du point de la trace (pour le curseur partagé). */
    private val secIdx: IntArray
    val movingS: Int
    val pow: DoubleArray?      // W par seconde en mouvement (mesurée ou estimée)
    val powerEstimated: Boolean
    /** Part du temps en mouvement couverte par le capteur de puissance (0 à 1) ; le reste est estimé. */
    val powerCoverage: Double
    /** Puissance mesurée seule (0 où le capteur manquait), pour les records. */
    private val powMeasured: DoubleArray?
    private val hrS: IntArray?
    private val cadS: IntArray?

    init {
        val hasP = t.has(TrackMode.POWER)
        val hasEst = !hasP && t.has(TrackMode.POWER_EST)
        powerEstimated = hasEst
        val idx = ArrayList<Int>(t.size)
        for (i in 1 until t.size) {
            if (t.time[i] == 0L || t.time[i - 1] == 0L) continue
            val dt = (t.time[i] - t.time[i - 1]) / 1000.0
            if (dt <= 0 || dt > 10 || t.speed[i] < 2) continue
            repeat(max(1, dt.roundToInt())) { idx += i }
        }
        secIdx = idx.toIntArray()
        movingS = secIdx.size
        // Capteur arrivé en cours de route (ou perdu un moment) : les secondes sans mesure
        // prennent la puissance estimée, pour que moyenne et énergie restent justes.
        val measured = if (hasP) secIdx.count { t.power[it] >= 0 } else 0
        powerCoverage = if (hasP && movingS > 0) measured.toDouble() / movingS else 0.0
        powMeasured = if (hasP) DoubleArray(movingS) { max(0, t.power[secIdx[it]]).toDouble() } else null
        pow = when {
            hasP && powerCoverage >= 0.98 -> powMeasured
            hasP -> DoubleArray(movingS) { val p = t.power[secIdx[it]]; if (p >= 0) p.toDouble() else t.powerEst[secIdx[it]] }
            hasEst -> DoubleArray(movingS) { t.powerEst[secIdx[it]] }
            else -> null
        }
        hrS = if (t.has(TrackMode.HEART)) IntArray(movingS) { t.hr[secIdx[it]] } else null
        cadS = if (t.cad.count { it >= 0 } > t.size / 10) IntArray(movingS) { t.cad[secIdx[it]] } else null
    }

    val hasTime get() = movingS > 60

    // ---------- Puissance ----------
    val ftp = ftpW?.takeIf { it > 0 }
    val avgPower: Int? = pow?.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
    val maxPower: Int? = pow?.maxOrNull()?.roundToInt()
    val kj: Int? = pow?.sum()?.let { (it / 1000).roundToInt() }

    /** Puissance normalisée : moyenne glissante 30 s, puissance 4, moyenne, racine 4e. */
    val np: Int? = pow?.takeIf { it.size >= 30 }?.let { p ->
        var sum = 0.0; var acc = 0.0; var n = 0
        for (i in p.indices) {
            sum += p[i]
            if (i >= 30) sum -= p[i - 30]
            if (i >= 29) { acc += (sum / 30).pow(4); n++ }
        }
        (acc / n).pow(0.25).roundToInt()
    }
    val intensity: Double? = if (np != null && ftp != null) np.toDouble() / ftp else null
    val load: Int? = if (intensity != null && np != null && ftp != null) (movingS * np * intensity / (ftp * 3600.0) * 100).roundToInt() else null

    /** Meilleure puissance moyenne sur chaque durée de [DURATIONS] ; −1 si la sortie est plus courte. */
    val curve: IntArray = bests(powMeasured ?: pow)

    /** Part du temps dans chaque zone de puissance (7 zones, % de la FTP). */
    val powerZones: DoubleArray? = if (pow != null && ftp != null) shares(pow.size, 7) { i ->
        val r = pow[i] / ftp
        POWER_ZONES.indexOfFirst { r < it }.let { if (it < 0) 6 else it }
    } else null

    fun powerZoneRanges(): List<String> {
        val f = ftp ?: return emptyList()
        val b = POWER_ZONES.map { (it * f).roundToInt() }
        return List(7) { z -> when (z) { 0 -> "0–${b[0] - 1} W"; 6 -> "${b[5]} W +"; else -> "${b[z - 1]}–${b[z] - 1} W" } }
    }

    // ---------- Cardio ----------
    val hrMax = hrMaxBpm?.takeIf { it > 0 }
    val avgHr: Int? = hrS?.filter { it > 0 }?.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
    val maxHrRide: Int? = hrS?.maxOrNull()?.takeIf { it > 0 }
    /** FC max « propre » de la sortie : meilleure moyenne sur 5 s (écarte un pic isolé de la ceinture). */
    val hrPeak5s: Int? = hrS?.let { h -> bestAvg(DoubleArray(h.size) { h[it].toDouble() }, 5) }?.takeIf { it > 0 }

    val hrZones: DoubleArray? = if (hrS != null && hrMax != null) shares(hrS.size, 5) { i ->
        val r = hrS[i].toDouble() / hrMax
        HR_ZONES.indexOfFirst { r < it }.let { if (it < 0) 4 else it }
    } else null

    fun hrZoneRanges(): List<String> {
        val m = hrMax ?: return emptyList()
        val b = HR_ZONES.map { (it * m).roundToInt() }
        return List(5) { z -> when (z) { 0 -> "0–${b[0] - 1}"; 4 -> "${b[3]} +"; else -> "${b[z - 1]}–${b[z] - 1}" } + " bpm" }
    }

    /** Dérive cardiaque : FC moyenne de la 2e moitié par rapport à la 1re (en %). */
    val hrDrift: Int? = hrS?.takeIf { it.size > 1200 }?.let { h ->
        val a = h.copyOfRange(0, h.size / 2).filter { it > 0 }.average()
        val b = h.copyOfRange(h.size / 2, h.size).filter { it > 0 }.average()
        if (a > 0 && !b.isNaN()) ((b / a - 1) * 100).roundToInt() else null
    }

    /** Efficacité : puissance normalisée ÷ FC moyenne (seulement avec un vrai capteur de puissance). */
    val efficiency: Double? = if (!powerEstimated && np != null && avgHr != null && avgHr > 0) np.toDouble() / avgHr else null

    // ---------- Cadence ----------
    val avgCad: Int? = cadS?.filter { it > 0 }?.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
    val maxCad: Int? = cadS?.maxOrNull()?.takeIf { it > 0 }
    val freewheelPct: Int? = cadS?.let { c -> (c.count { it == 0 } * 100.0 / max(1, c.count { it >= 0 })).roundToInt() }

    // ---------- Vitesse, temps, arrêts ----------
    val totalS: Long = run {
        val f = t.time.firstOrNull { it != 0L } ?: 0L
        val l = t.time.lastOrNull { it != 0L } ?: 0L
        (l - f) / 1000
    }
    val avgKmh: Double = if (movingS > 0) {
        var d = 0.0
        var last = -1
        for (i in secIdx) if (i != last) { d += t.cum[i] - t.cum[i - 1]; last = i }
        d / movingS * 3.6
    } else 0.0
    val maxKmh: Double = t.speed.maxOrNull() ?: 0.0

    class Stop(val atM: Double, val durationS: Long)

    /** Arrêts d'au moins une minute. */
    val stops: List<Stop> = run {
        val out = ArrayList<Stop>()
        var startMs = 0L; var at = 0.0
        for (i in 1 until t.size) {
            if (t.time[i] == 0L || t.time[i - 1] == 0L) continue
            val dt = t.time[i] - t.time[i - 1]
            val still = dt > 10_000 || t.speed[i] < 2
            if (still && startMs == 0L) { startMs = t.time[i - 1]; at = t.cum[i - 1] }
            if (!still && startMs != 0L) {
                val d = (t.time[i - 1] - startMs) / 1000 + if (dt > 10_000) dt / 1000 else 0
                if (d >= 60) out += Stop(at, d)
                startMs = 0L
            }
        }
        out
    }

    // ---------- Montées ----------
    class Climb(val from: Int, val to: Int, val lengthM: Double, val gainM: Double, val durationS: Long?, val avgPower: Int?, val avgHr: Int?) {
        val grade get() = if (lengthM > 0) gainM / lengthM * 100 else 0.0
        val vam get() = durationS?.takeIf { it > 0 }?.let { gainM / it * 3600 }
    }

    /**
     * Montées : suites de points à au moins 2 % (petits replats de moins de 150 m tolérés),
     * gardées si elles font au moins 300 m, 3 % de moyenne et 15 m de dénivelé.
     */
    val climbs: List<Climb> = run {
        val e = t.profile
        val out = ArrayList<Climb>()
        var a = -1; var lastUp = -1
        fun close() {
            if (a < 0 || lastUp <= a) { a = -1; return }
            val len = t.cum[lastUp] - t.cum[a]
            val gain = if (!e[a].isNaN() && !e[lastUp].isNaN()) e[lastUp] - e[a]
            else (a until lastUp).sumOf { t.grade[it] / 100 * (t.cum[it + 1] - t.cum[it]) }
            if (len >= 300 && gain >= 15 && gain / len >= 0.03) {
                val dur = if (t.time[a] != 0L && t.time[lastUp] != 0L) (t.time[lastUp] - t.time[a]) / 1000 else null
                val pw = when {
                    t.has(TrackMode.POWER) -> (a..lastUp).map { t.power[it] }.filter { it >= 0 }.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
                    t.has(TrackMode.POWER_EST) -> (a..lastUp).map { t.powerEst[it] }.average().roundToInt()
                    else -> null
                }
                val hr = (a..lastUp).map { t.hr[it] }.filter { it > 0 }.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
                out += Climb(a, lastUp, len, gain, dur, pw, hr)
            }
            a = -1
        }
        for (i in 0 until t.size) {
            if (t.grade[i] >= 2) {
                if (a < 0) a = i
                lastUp = i
            } else if (a >= 0 && t.cum[i] - t.cum[lastUp] > 150) close()
        }
        close()
        out
    }

    val gainM: Double = run {
        val e = t.profile
        var g = 0.0; var ref = Double.NaN
        for (v in e) {
            if (v.isNaN()) continue
            if (ref.isNaN()) ref = v
            // Hystérésis de 3 m : le bruit de l'altitude ne compte pas.
            if (v > ref + 3) { g += v - ref; ref = v } else if (v < ref - 3) ref = v
        }
        g
    }
    val lossM: Double = run {
        val e = t.profile
        var g = 0.0; var ref = Double.NaN
        for (v in e) {
            if (v.isNaN()) continue
            if (ref.isNaN()) ref = v
            if (v < ref - 3) { g += ref - v; ref = v } else if (v > ref + 3) ref = v
        }
        g
    }

    // ---------- Séries pour les graphiques (indexées par point de la trace) ----------
    fun powerSeries(): DoubleArray? = when {
        t.has(TrackMode.POWER) -> DoubleArray(t.size) { if (t.power[it] >= 0) t.power[it].toDouble() else t.powerEst[it] }
        t.has(TrackMode.POWER_EST) -> t.powerEst
        else -> null
    }?.let { smooth(it, 15) }
    fun hrSeries(): DoubleArray? = if (hrS != null) smooth(DoubleArray(t.size) { t.hr[it].toDouble() }, 5) else null
    fun cadSeries(): DoubleArray? = if (cadS != null) smooth(DoubleArray(t.size) { max(0, t.cad[it]).toDouble() }, 5) else null

    private fun smooth(v: DoubleArray, half: Int): DoubleArray {
        val out = DoubleArray(v.size)
        var sum = 0.0; var a = 0; var b = -1
        for (i in v.indices) {
            while (b < min(v.size - 1, i + half)) { b++; sum += v[b] }
            while (a < i - half) { sum -= v[a]; a++ }
            out[i] = sum / (b - a + 1)
        }
        return out
    }

    private inline fun shares(n: Int, zones: Int, zone: (Int) -> Int): DoubleArray {
        val c = DoubleArray(zones)
        var k = 0
        for (i in 0 until n) { c[zone(i)]++; k++ }
        return DoubleArray(c.size) { if (k > 0) c[it] / k else 0.0 }
    }

    companion object {
        /** Durées des meilleurs efforts (s). */
        val DURATIONS = intArrayOf(5, 15, 30, 60, 120, 300, 600, 1200, 3600, 7200, 14400)
        fun durationLabel(s: Int) = when {
            s < 60 -> "$s s"
            s < 3600 -> "${s / 60} min"
            else -> "${s / 3600} h"
        }
        /** Bornes hautes des zones de puissance (fraction de FTP) : récup, endurance, tempo, seuil, VO2max, anaérobie. */
        val POWER_ZONES = doubleArrayOf(0.55, 0.75, 0.90, 1.05, 1.20, 1.50)
        val POWER_ZONE_NAMES = listOf("récupération", "endurance", "tempo", "seuil", "VO2max", "anaérobie", "sprint")
        /** Bornes hautes des zones cardio (fraction de FC max). */
        val HR_ZONES = doubleArrayOf(0.59, 0.78, 0.87, 0.97)
        val HR_ZONE_NAMES = listOf("récupération", "endurance", "endurance active", "seuil", "maximum")

        fun of(t: RideTrack, ftpW: Int?, hrMaxBpm: Int?) = RideAnalysis(t, ftpW, hrMaxBpm)

        fun bests(p: DoubleArray?): IntArray = IntArray(DURATIONS.size) { k -> p?.let { bestAvg(it, DURATIONS[k]) } ?: -1 }

        /** Meilleure moyenne glissante sur [d] secondes ; −1 si la série est plus courte. */
        fun bestAvg(p: DoubleArray, d: Int): Int {
            if (p.size < d) return -1
            var sum = 0.0
            for (i in 0 until d) sum += p[i]
            var best = sum
            for (i in d until p.size) { sum += p[i] - p[i - d]; if (sum > best) best = sum }
            return (best / d).roundToInt()
        }
    }
}
