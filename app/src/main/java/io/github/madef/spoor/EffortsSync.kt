package io.github.madef.spoor

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Lecture en tâche de fond des meilleurs efforts (puissance, FC max) des activités Strava dont
 * le tracé n'est pas sur le téléphone, pour les estimations du profil sportif.
 *
 * Strava limite la lecture à environ 100 requêtes par quart d'heure et 1 000 par jour : on en
 * fait au plus [PER_RUN] tous les quarts d'heure et [PER_DAY] par jour (en Wi-Fi seulement si on le demande), jusqu'à ce que
 * tout soit lu. Rien n'est gardé à part les meilleurs efforts (quelques dizaines d'octets par sortie).
 */
object EffortsSync {
    private const val JOB_PERIODIC = 4710
    private const val JOB_NOW = 4711
    const val PER_RUN = 50
    const val PER_DAY = 850

    private fun prefs(c: Context) = c.getSharedPreferences("efforts", Context.MODE_PRIVATE)

    /** Lire seulement en Wi-Fi (sinon aussi en données mobiles). */
    fun wifiOnly(c: Context) = prefs(c).getBoolean("wifiOnly", false)
    fun setWifiOnly(c: Context, v: Boolean) {
        prefs(c).edit().putBoolean("wifiOnly", v).apply()
        if (prefs(c).getBoolean("active", false)) start(c)
    }

    fun start(c: Context) {
        val net = if (wifiOnly(c)) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
        val js = c.getSystemService(JobScheduler::class.java)
        val cn = ComponentName(c, EffortsJob::class.java)
        js.schedule(JobInfo.Builder(JOB_PERIODIC, cn)
            .setPeriodic(15 * 60_000L)
            .setRequiredNetworkType(net)
            .setPersisted(true)
            .build())
        js.schedule(JobInfo.Builder(JOB_NOW, cn)
            .setRequiredNetworkType(net)
            .setOverrideDeadline(60_000)
            .build())
        // Actif seulement une fois la planification acceptée par Android.
        prefs(c).edit().putBoolean("active", true).putString("error", null).apply()
    }

    fun stop(c: Context) {
        prefs(c).edit().putBoolean("active", false).apply()
        val js = c.getSystemService(JobScheduler::class.java)
        js.cancel(JOB_PERIODIC)
        js.cancel(JOB_NOW)
    }

    class Status(val active: Boolean, val doneTotal: Int, val lastRunMs: Long, val error: String?)

    fun status(c: Context) = prefs(c).let { Status(it.getBoolean("active", false), it.getInt("doneTotal", 0), it.getLong("lastRun", 0), it.getString("error", null)) }

    /** Activités Strava encore à lire (ni tracé sur le téléphone, ni meilleurs efforts gardés). */
    fun pending(c: Context, entries: List<RemoteRides.Entry>): List<RemoteRides.Entry> {
        val rec = SportProfile.records(c)
        return entries.filter { it.summary.kind == Sport.BIKE && it.stravaId != null && it.summary.name !in rec && Rides.file(c, it.summary.name) == null }
            .sortedByDescending { it.summary.startMs }
    }

    private val running = java.util.concurrent.atomic.AtomicBoolean(false)
    val isRunning get() = running.get()

    /** Une passe, sans jamais en lancer deux à la fois ; une erreur inattendue est notée pour l'écran. */
    fun runOnce(c: Context) {
        if (!running.compareAndSet(false, true)) return
        try {
            prefs(c).edit().putLong("lastStart", System.currentTimeMillis()).apply()
            pass(c)
        } catch (e: Throwable) {
            prefs(c).edit().putString("error", "erreur : ${e.javaClass.simpleName} ${e.message ?: ""}").putLong("lastRun", System.currentTimeMillis()).apply()
        } finally {
            running.set(false)
        }
    }

    /** Une passe : au plus [PER_RUN] activités (et le plafond du jour). Hors du fil principal. */
    private fun pass(c: Context) {
        val p = prefs(c)
        if (!p.getBoolean("active", false)) return
        val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        var today = if (p.getString("day", "") == day) p.getInt("dayCount", 0) else 0
        val entries = RemoteRides.merged(c, Rides.list(c))
        runCatching { SportProfile.update(c, entries.map { it.summary }) }
        val todo = pending(c, entries)
        if (todo.isEmpty()) { stop(c); return }
        val strava = Strava(c)
        if (!strava.connected) { p.edit().putString("error", "Strava n'est pas connecté").apply(); return }
        var done = 0
        var error: String? = null
        for (e in todo) {
            if (done >= PER_RUN || today >= PER_DAY || !p.getBoolean("active", false)) break
            val s = e.summary
            // Sans cardio ni capteur de puissance d'après Strava : rien à apprendre, pas de requête.
            if (s.avgHr == null && s.avgPower == null) {
                SportProfile.rememberRaw(c, s.name, s.startMs, IntArray(RideAnalysis.DURATIONS.size) { -1 }, true, 0, save = false)
                continue
            }
            val r = runCatching { strava.activityEfforts(e.stravaId!!) }
            today++
            r.onSuccess { ef ->
                SportProfile.rememberRaw(c, s.name, s.startMs, ef.curve, !ef.hasPower, ef.hrPeak, save = false)
                done++
                // Avancement visible à l'écran pendant la passe.
                p.edit().putInt("doneTotal", p.getInt("doneTotal", 0) + 1).apply()
                if (done % 10 == 0) SportProfile.flush(c)
            }
            r.onFailure { err ->
                val m = err.message ?: "erreur"
                if (m.contains(" 429 ") || m.contains("Rate Limit", true)) { error = "limite Strava atteinte, reprise au prochain quart d'heure"; return@onFailure }
                if (err is java.io.IOException) { error = "réseau : $m"; return@onFailure }
                // Activité sans flux (supprimée, manuelle…) : on la marque pour ne plus la demander.
                SportProfile.rememberRaw(c, s.name, s.startMs, IntArray(RideAnalysis.DURATIONS.size) { -1 }, true, 0, save = false)
            }
            if (error != null) break
        }
        SportProfile.flush(c)
        p.edit().putString("day", day).putInt("dayCount", today)
            .putLong("lastRun", System.currentTimeMillis()).putString("error", error ?: if (today >= PER_DAY) "plafond du jour atteint, reprise demain" else null).apply()
        if (pending(c, entries).isEmpty()) stop(c)
    }
}

/** Tâche planifiée par [EffortsSync]. */
class EffortsJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Crash.install(applicationContext)
        thread(name = "spoor-efforts") {
            runCatching { EffortsSync.runOnce(applicationContext) }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}
