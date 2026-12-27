package io.github.madef.spoor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * Profil sportif : FTP et FC max.
 *
 * - Valeurs définies par l'utilisateur, avec leur historique (chaque changement est daté ;
 *   une sortie utilise la valeur en vigueur à sa date).
 * - Estimations recalculées à partir de toutes les sorties dont le tracé est sur le téléphone :
 *   FTP = 95 % du meilleur 20 min des 90 jours précédents (puissance mesurée seulement) ;
 *   FC max = meilleure FC sur 5 s des 12 mois précédents, confirmée par une 2e sortie à 5 bpm près (la FC max donnée par Strava sert pour
 *   les sorties dont le tracé n'est pas téléchargé).
 *
 * Les meilleurs efforts de chaque sortie sont gardés dans files/analyse/records.json pour ne
 * pas relire tous les GPX.
 */
object SportProfile {

    const val FTP = "ftp"
    const val HR_MAX = "hrmax"
    private const val DAY = 86_400_000L

    class Def(val ms: Long, val value: Int) // value 0 = définition retirée

    private fun prefs(c: Context) = c.getSharedPreferences("sport", Context.MODE_PRIVATE)

    fun defs(c: Context, key: String): List<Def> = runCatching {
        val a = JSONArray(prefs(c).getString(key, "[]"))
        List(a.length()) { a.getJSONObject(it).let { o -> Def(o.getLong("ms"), o.getInt("v")) } }.sortedBy { it.ms }
    }.getOrDefault(emptyList())

    private fun saveDefs(c: Context, key: String, l: List<Def>) {
        prefs(c).edit().putString(key, JSONArray().apply { l.forEach { put(JSONObject().put("ms", it.ms).put("v", it.value)) } }.toString()).apply()
    }

    fun define(c: Context, key: String, value: Int) = saveDefs(c, key, defs(c, key) + Def(System.currentTimeMillis(), value))
    fun removeDef(c: Context, key: String, ms: Long) = saveDefs(c, key, defs(c, key).filter { it.ms != ms })

    /** Valeur définie en vigueur à [ms] (null si aucune ou retirée). */
    fun definedAt(c: Context, key: String, ms: Long): Int? = defs(c, key).lastOrNull { it.ms <= ms }?.value?.takeIf { it > 0 }
    fun current(c: Context, key: String): Int? = definedAt(c, key, Long.MAX_VALUE)

    // ---------- Meilleurs efforts par sortie ----------
    class Record(val name: String, val startMs: Long, val curve: IntArray, val powerEst: Boolean, val hrPeak: Int)

    private fun recordsFile(c: Context) = File(File(c.filesDir, "analyse").apply { mkdirs() }, "records.json")
    @Volatile private var cache: MutableMap<String, Record>? = null

    @Synchronized
    fun records(c: Context): MutableMap<String, Record> {
        cache?.let { return it }
        val m = java.util.concurrent.ConcurrentHashMap<String, Record>()
        runCatching {
            val o = JSONObject(recordsFile(c).readText())
            for (k in o.keys()) {
                val r = o.getJSONObject(k)
                val cu = r.getJSONArray("c")
                m[k] = Record(k, r.getLong("t"), IntArray(cu.length()) { cu.getInt(it) }, r.optBoolean("e"), r.optInt("h"))
            }
        }
        cache = m
        return m
    }

    @Synchronized
    private fun saveRecords(c: Context) {
        val m = cache ?: return
        val o = JSONObject()
        for ((k, r) in m) o.put(k, JSONObject().put("t", r.startMs).put("c", JSONArray().apply { r.curve.forEach { put(it) } })
            .put("e", r.powerEst).put("h", r.hrPeak))
        runCatching { recordsFile(c).writeText(o.toString()) }
    }

    /** Garde les meilleurs efforts d'une sortie qu'on vient d'analyser. */
    fun remember(c: Context, name: String, startMs: Long, a: RideAnalysis) {
        records(c)[name] = Record(name, startMs, a.curve, a.powerEstimated, a.hrPeak5s ?: 0)
        saveRecords(c)
    }

    /** Garde des meilleurs efforts lus ailleurs (flux Strava sans tracé). */
    fun rememberRaw(c: Context, name: String, startMs: Long, curve: IntArray, powerEst: Boolean, hrPeak: Int, save: Boolean = true) {
        records(c)[name] = Record(name, startMs, curve, powerEst, hrPeak)
        if (save) saveRecords(c)
    }

    fun flush(c: Context) = saveRecords(c)

    /**
     * Analyse les sorties dont le GPX est sur le téléphone et qui ne sont pas encore dans les
     * records (hors du fil principal). [progress] reçoit (faites, à faire).
     */
    fun update(c: Context, rides: List<RideSummary>, progress: (Int, Int) -> Unit = { _, _ -> }) {
        val rec = records(c)
        // Le profil (FTP, FC max à vélo, records de puissance) ne se nourrit que des sorties à vélo.
        val todo = rides.filter { it.kind == Sport.BIKE && it.name !in rec && Rides.file(c, it.name) != null }
        todo.forEachIndexed { i, s ->
            progress(i, todo.size)
            val t = Rides.file(c, s.name)?.let { RideTrack.load(it) }
            val a = t?.let { RideAnalysis.of(it, null, null) }
            rec[s.name] = Record(s.name, s.startMs, a?.curve ?: IntArray(RideAnalysis.DURATIONS.size) { -1 },
                a?.powerEstimated ?: true, a?.hrPeak5s ?: 0)
            if (i % 20 == 19) saveRecords(c)
        }
        if (todo.isNotEmpty()) saveRecords(c)
        progress(todo.size, todo.size)
    }

    // ---------- Estimations ----------
    private val I20 = RideAnalysis.DURATIONS.indexOf(1200)

    /** FTP estimée à la date [ms] : 95 % du meilleur 20 min (puissance mesurée) des 90 jours précédents. */
    fun ftpEstimateAt(rec: Collection<Record>, ms: Long): Int? =
        rec.filter { !it.powerEst && it.startMs in (ms - 90 * DAY)..ms && it.curve.getOrElse(I20) { -1 } > 0 }
            .maxOfOrNull { it.curve[I20] }?.let { (it * 0.95).roundToInt() }

    /** FC max estimée à la date [ms] : la plus haute des 12 mois précédents. */
    fun hrMaxEstimateAt(rec: Map<String, Record>, rides: List<RideSummary>, ms: Long): Int? {
        val from = ms - 365 * DAY
        val a = rec.values.filter { it.startMs in from..ms && it.hrPeak in 90..230 }.map { it.hrPeak }
        val b = rides.filter { it.kind == Sport.BIKE && it.name !in rec && it.startMs in from..ms }.mapNotNull { it.maxHr }.filter { it in 90..230 }
        val all = (a + b).sortedDescending()
        if (all.isEmpty()) return null
        // Une valeur isolée (ceinture qui décroche) ne compte pas : il faut une 2e sortie à 5 bpm près.
        for (k in 0 until all.size - 1) if (all[k] - all[k + 1] <= 5) return all[k]
        return all.last()
    }

    /** FTP utilisée pour une sortie : celle définie à sa date, sinon l'estimation à sa date, sinon l'actuelle. */
    fun ftpFor(c: Context, ms: Long): Pair<Int?, Boolean> {
        definedAt(c, FTP, ms)?.let { return it to false }
        val rec = records(c).values
        ftpEstimateAt(rec, ms)?.let { return it to true }
        current(c, FTP)?.let { return it to false }
        return ftpEstimateAt(rec, System.currentTimeMillis()) to true
    }

    fun hrMaxFor(c: Context, ms: Long, rides: List<RideSummary>): Pair<Int?, Boolean> {
        definedAt(c, HR_MAX, ms)?.let { return it to false }
        val rec = records(c)
        hrMaxEstimateAt(rec, rides, ms)?.let { return it to true }
        current(c, HR_MAX)?.let { return it to false }
        return hrMaxEstimateAt(rec, rides, System.currentTimeMillis()) to true
    }

    /** Meilleure courbe de puissance de l'année de [ms], sans la sortie [except]. */
    fun yearBest(c: Context, ms: Long, except: String): IntArray {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        val y = cal.get(java.util.Calendar.YEAR)
        val out = IntArray(RideAnalysis.DURATIONS.size) { -1 }
        for (r in records(c).values) {
            if (r.name == except || r.powerEst) continue
            cal.timeInMillis = r.startMs
            if (cal.get(java.util.Calendar.YEAR) != y) continue
            for (k in out.indices) if (r.curve.getOrElse(k) { -1 } > out[k]) out[k] = r.curve[k]
        }
        return out
    }
}
