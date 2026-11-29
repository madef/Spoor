package io.github.madef.spoor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max
import kotlin.math.min

enum class NavAlert { APPROACH, OFF_ROUTE, BACK_ON_ROUTE, ARRIVED }

/**
 * Suivi d'un tracé importé. Chaque position GPS est projetée sur le tracé (en cherchant
 * d'abord un peu avant et après la dernière position, pour ne pas sauter sur une autre
 * portion qui repasse au même endroit), puis on en déduit le prochain virage, ce qui reste,
 * et si l'on est sorti du tracé.
 */
object Navigator {
    const val APPROACH_M = 150.0
    private const val OFF_M = 40.0
    private const val BACK_M = 25.0
    private const val OFF_FIXES = 5

    private val main = Handler(Looper.getMainLooper())

    @Volatile var route: Route? = null
        private set
    /** Fond de carte du tracé, s'il a été téléchargé. */
    @Volatile var map: List<MapWay>? = null

    // État courant, lu par l'écran de sortie.
    @Volatile var hasFix = false
    @Volatile var posLat = 0.0
    @Volatile var posLon = 0.0
    /** Cap de déplacement (degrés), null tant qu'on ne roule pas. */
    @Volatile var heading: Double? = null
    @Volatile var alongM = 0.0
    @Volatile var offDistM = 0.0
    @Volatile var offRoute = false
    @Volatile var arrived = false
    @Volatile var nextTurnIndex = 0
    /** Point du tracé le plus proche (pour rejoindre quand on est hors tracé). */
    @Volatile var snapLat = 0.0
    @Volatile var snapLon = 0.0

    @Volatile var simulating = false
        private set

    private var segIndex = -1
    private var offCount = 0
    private var announcedTurn = -1
    private var prevLat = 0.0
    private var prevLon = 0.0
    private var prevAt = 0L

    private val alertListeners = CopyOnWriteArrayList<(NavAlert) -> Unit>()
    fun addAlertListener(l: (NavAlert) -> Unit) = alertListeners.add(l)
    fun removeAlertListener(l: (NavAlert) -> Unit) = alertListeners.remove(l)
    private fun alert(a: NavAlert) {
        Hub.log("Navigation : $a")
        main.post { alertListeners.forEach { it(a) } }
    }

    val active: Boolean get() = route != null

    fun start(r: Route, mapWays: List<MapWay>? = null) {
        stopSimulation()
        route = r
        map = mapWays
        reset()
        Hub.log("Navigation : ${r.name}, ${"%.1f".format(r.lengthM / 1000)} km, ${r.turns.size - 1} virages")
        Hub.notifyData()
    }

    fun stop() {
        stopSimulation()
        route = null
        map = null
        reset()
        Hub.notifyData()
    }

    private fun reset() {
        segIndex = -1; offCount = 0; announcedTurn = -1
        hasFix = false; heading = null; alongM = 0.0; offDistM = 0.0
        offRoute = false; arrived = false; nextTurnIndex = 0; prevAt = 0
    }

    /** Position GPS réelle (ignorée pendant une simulation). */
    fun onLocation(lat: Double, lon: Double, bearing: Double?) {
        if (simulating) return
        update(lat, lon, bearing)
    }

    private fun update(lat: Double, lon: Double, bearing: Double?) {
        val r = route ?: return
        if (r.size < 2) return
        // Cap : celui du GPS s'il est fourni, sinon calculé entre deux positions assez éloignées.
        if (bearing != null) heading = bearing
        else if (prevAt != 0L && Geo.distance(prevLat, prevLon, lat, lon) > 4) heading = Geo.bearing(prevLat, prevLon, lat, lon)
        if (prevAt == 0L || Geo.distance(prevLat, prevLon, lat, lon) > 4) {
            prevLat = lat; prevLon = lon; prevAt = SystemClock.elapsedRealtime()
        }
        posLat = lat; posLon = lon; hasFix = true

        // Projection : fenêtre autour de la dernière position, sinon tout le tracé.
        var best = project(r, lat, lon, if (segIndex < 0) 0 else max(0, segIndex - 30), if (segIndex < 0) r.size - 2 else min(r.size - 2, segIndex + 400))
        if (segIndex >= 0 && best.dist > OFF_M * 2) {
            val global = project(r, lat, lon, 0, r.size - 2)
            if (global.dist < best.dist - 20) best = global
        }
        segIndex = best.seg
        alongM = best.along
        offDistM = best.dist
        snapLat = best.lat; snapLon = best.lon

        // Hors tracé après plusieurs positions loin du tracé, retour sous 25 m.
        if (best.dist > OFF_M) offCount++ else offCount = 0
        if (!offRoute && offCount >= OFF_FIXES) { offRoute = true; alert(NavAlert.OFF_ROUTE) }
        else if (offRoute && best.dist < BACK_M) { offRoute = false; alert(NavAlert.BACK_ON_ROUTE) }

        // Prochain virage.
        val idx = r.turns.indexOfFirst { it.atM > alongM + 5 }.let { if (it < 0) r.turns.size - 1 else it }
        nextTurnIndex = idx
        val toTurn = r.turns[idx].atM - alongM
        if (!arrived && alongM > r.lengthM - 30 && !offRoute) { arrived = true; alert(NavAlert.ARRIVED) }
        else if (!offRoute && toTurn <= APPROACH_M && announcedTurn != idx && r.turns[idx].kind != TurnKind.ARRIVE) {
            announcedTurn = idx
            alert(NavAlert.APPROACH)
        }
        Hub.notifyData()
    }

    private class Proj(val seg: Int, val along: Double, val dist: Double, val lat: Double, val lon: Double)

    private fun project(r: Route, lat: Double, lon: Double, from: Int, to: Int): Proj {
        var best = Proj(from, r.cum[from], Double.MAX_VALUE, r.lat[from], r.lon[from])
        for (i in from..to) {
            val (ax, ay) = Geo.toXY(lat, lon, r.lat[i], r.lon[i])
            val (bx, by) = Geo.toXY(lat, lon, r.lat[i + 1], r.lon[i + 1])
            val dx = bx - ax; val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 > 0) ((-ax * dx - ay * dy) / len2).coerceIn(0.0, 1.0) else 0.0
            val px = ax + t * dx; val py = ay + t * dy
            val d = Math.hypot(px, py)
            if (d < best.dist) {
                val segLen = r.cum[i + 1] - r.cum[i]
                best = Proj(i, r.cum[i] + t * segLen, d,
                    r.lat[i] + (r.lat[i + 1] - r.lat[i]) * t, r.lon[i] + (r.lon[i + 1] - r.lon[i]) * t)
            }
        }
        return best
    }

    // Valeurs dérivées pour l'affichage.
    fun nextTurn(): Turn? = route?.turns?.getOrNull(nextTurnIndex)
    fun turnAfter(): Turn? = route?.turns?.getOrNull(nextTurnIndex + 1)
    fun distToNext(): Double? = nextTurn()?.let { (it.atM - alongM).coerceAtLeast(0.0) }
    fun remainingM(): Double = route?.let { (it.lengthM - alongM).coerceAtLeast(0.0) } ?: 0.0
    fun remainingGainM(): Double {
        val r = route ?: return 0.0
        val i = segIndex.coerceIn(0, r.size - 1)
        return (r.gainM - r.gainCum[i]).coerceAtLeast(0.0)
    }
    /** Angle vers le point de retour sur le tracé, par rapport au sens de marche (positif = droite). */
    fun rejoinRelDeg(): Double? {
        val h = heading ?: return null
        return Geo.norm(Geo.bearing(posLat, posLon, snapLat, snapLon) - h)
    }

    // Simulation : un cycliste virtuel parcourt le tracé, pour voir les annonces sans rouler.
    private var simM = 0.0
    private var simSpeedMs = 25 / 3.6
    private val simTick = object : Runnable {
        override fun run() {
            val r = route ?: return stopSimulation()
            simM += simSpeedMs
            if (simM > r.lengthM + 50) return stopSimulation()
            val (la, lo) = r.pointAt(simM)
            val (la2, lo2) = r.pointAt(simM + 8)
            update(la, lo, Geo.bearing(la, lo, la2, lo2))
            main.postDelayed(this, 1000)
        }
    }

    fun startSimulation(speedKmh: Double = 25.0) {
        val r = route ?: return
        main.removeCallbacks(simTick)
        reset()
        simulating = true
        Hub.simulationUsed = true
        simSpeedMs = speedKmh / 3.6
        simM = 0.0
        Hub.log("Simulation de ${r.name} à ${speedKmh.toInt()} km/h")
        main.post(simTick)
    }

    /** Avance la simulation (pour sauter une portion sans virage). */
    fun simulationSkip(m: Double) { if (simulating) simM += m }

    fun stopSimulation() {
        main.removeCallbacks(simTick)
        if (simulating) Hub.log("Simulation terminée")
        simulating = false
    }
}
