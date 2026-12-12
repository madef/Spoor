package io.github.madef.spoor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Liste unique des itinéraires : ceux du téléphone, les tours prévus Komoot et les itinéraires
 * Strava, sans doublon (un tour importé garde l'identifiant « komoot-<id> » ou « strava-<id> »).
 * Les listes Komoot et Strava sont gardées sur le téléphone pour s'afficher tout de suite,
 * puis relues en arrière-plan (au plus toutes les 5 minutes, sauf demande).
 */
object RemoteRoutes {
    const val PHONE = "Téléphone"

    class Entry(
        /** Clé stable (favoris) : identifiant local, sinon « komoot-<id> » ou « strava-<id> ». */
        val key: String,
        val name: String, val distanceM: Double, val gainM: Double, val durationS: Long, val turns: Int?,
        val sources: List<String>, val localId: String?, val komootId: String?, val stravaId: String?,
        val sport: String, val date: String, val polyline: String, val changedAt: String,
        val favorite: Boolean,
        /** Date de création (ms) : celle de Komoot ou Strava, sinon l'import sur le téléphone ; 0 si inconnue. */
        val createdMs: Long = 0,
    )

    /** Tris proposés dans la liste des itinéraires (les favoris restent toujours en tête). */
    enum class Sort(val label: String) {
        RECENT("Plus récents"), OLDEST("Plus anciens"), NAME("Nom (A → Z)"),
        SHORTEST("Plus courts"), LONGEST("Plus longs"),
        FLATTEST("Moins de dénivelé"), HILLIEST("Plus de dénivelé"),
        QUICKEST("Plus rapides"), SLOWEST("Plus longs à faire"),
    }

    fun sort(context: Context): Sort =
        prefs(context).getString("tri", null)?.let { n -> Sort.values().firstOrNull { it.name == n } } ?: Sort.RECENT

    fun setSort(context: Context, s: Sort) = prefs(context).edit().putString("tri", s.name).apply()

    /** Favoris d'abord, puis le tri choisi ; à égalité, les plus récents puis le nom. */
    fun sorted(entries: List<Entry>, sort: Sort): List<Entry> {
        val byName = compareBy<Entry> { ListFilter.norm(it.name) }
        val recent = compareByDescending<Entry> { it.createdMs }
        val main: Comparator<Entry> = when (sort) {
            Sort.RECENT -> recent
            Sort.OLDEST -> compareBy<Entry> { if (it.createdMs > 0) it.createdMs else Long.MAX_VALUE }
            Sort.NAME -> byName
            Sort.SHORTEST -> compareBy { it.distanceM }
            Sort.LONGEST -> compareByDescending { it.distanceM }
            Sort.FLATTEST -> compareBy { it.gainM }
            Sort.HILLIEST -> compareByDescending { it.gainM }
            Sort.QUICKEST -> compareBy { if (it.durationS > 0) it.durationS else Long.MAX_VALUE }
            Sort.SLOWEST -> compareByDescending { it.durationS }
        }
        return entries.sortedWith(compareByDescending<Entry> { it.favorite }.then(main).then(recent).then(byName))
    }

    /** « 2026-11-27 » → millisecondes (minuit, heure locale) ; 0 si illisible. */
    private fun dayMs(date: String): Long = runCatching {
        java.time.LocalDate.parse(date.take(10)).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrDefault(0L)

    private fun dayString(ms: Long): String = if (ms <= 0) "" else
        java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()

    private fun file(context: Context) = File(context.filesDir, "itineraires-distants.json")

    @Synchronized
    private fun read(context: Context): JSONObject = runCatching { JSONObject(file(context).readText()) }.getOrDefault(JSONObject())

    @Synchronized
    private fun write(context: Context, o: JSONObject) {
        runCatching { val t = File(file(context).path + ".tmp"); t.writeText(o.toString()); t.renameTo(file(context)) }
    }

    /** Relit les listes Komoot et Strava. Renvoie true si quelque chose a été relu. */
    fun sync(context: Context, force: Boolean, errors: MutableList<String>): Boolean {
        val o = read(context)
        if (!force && System.currentTimeMillis() - o.optLong("syncedAt") < 5 * 60_000L) return false
        var done = false
        val komoot = Komoot(context)
        if (komoot.connected) runCatching {
            val arr = JSONArray()
            komoot.plannedTours().forEach { t ->
                arr.put(JSONObject().put("id", t.id).put("name", t.name).put("distance", t.distanceM).put("gain", t.gainM)
                    .put("sport", t.sport).put("date", t.date).put("changedAt", t.changedAt).put("duration", t.durationS))
            }
            o.put("komoot", arr); done = true
        }.onFailure { errors += "Komoot : ${it.message}" }
        val strava = Strava(context)
        if (strava.connected) runCatching {
            val arr = JSONArray()
            strava.listRoutes().forEach { r ->
                arr.put(JSONObject().put("id", r.id).put("name", r.name).put("distance", r.distanceM).put("gain", r.gainM)
                    .put("sport", r.sport).put("date", r.date).put("polyline", r.polyline).put("duration", r.movingS))
            }
            o.put("strava", arr); done = true
        }.onFailure { errors += "Strava : ${it.message}" }
        if (errors.isEmpty()) o.put("syncedAt", System.currentTimeMillis())
        write(context, o)
        return done
    }

    // --- Favoris ---

    private fun prefs(context: Context) = context.getSharedPreferences("routes", Context.MODE_PRIVATE)

    fun favorites(context: Context): Set<String> = prefs(context).getStringSet("favoris", emptySet())!!.toSet()

    fun isFavorite(context: Context, key: String) = key in favorites(context)

    fun toggleFavorite(context: Context, key: String): Boolean {
        val f = favorites(context).toMutableSet()
        val now = if (key in f) { f.remove(key); false } else { f.add(key); true }
        prefs(context).edit().putStringSet("favoris", f).apply()
        return now
    }

    // --- Fusion ---

    fun merged(context: Context): List<Entry> {
        val o = read(context)
        val fav = favorites(context)
        val speed = Settings(context).weatherSpeedKmh.coerceAtLeast(5)
        val komootOn = Komoot(context).connected
        val stravaOn = Strava(context).connected
        fun arr(k: String) = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()
        val komoot = if (komootOn) arr("komoot").associateBy { it.getString("id") } else emptyMap()
        val strava = if (stravaOn) arr("strava").associateBy { it.getString("id") } else emptyMap()
        val out = ArrayList<Entry>()
        val usedK = HashSet<String>(); val usedS = HashSet<String>()
        val localRoutes = Routes(context)
        for (e in localRoutes.list()) {
            val base = e.id.removeSuffix("-inv")
            val kId = base.removePrefix("komoot-").takeIf { base.startsWith("komoot-") && !e.reversed }
            val sId = base.removePrefix("strava-").takeIf { base.startsWith("strava-") && !e.reversed }
            val k = kId?.let { komoot[it] }; val s = sId?.let { strava[it] }
            if (k != null && kId != null) usedK += kId
            if (s != null && sId != null) usedS += sId
            val remote = k ?: s
            val dur = remote?.optLong("duration")?.takeIf { it > 0 } ?: (e.lengthM / 1000 / speed * 3600).toLong()
            val remoteDate = remote?.optString("date").orEmpty()
            val created = dayMs(remoteDate).takeIf { it > 0 } ?: localRoutes.createdAt(e.id)
            out += Entry(e.id, e.name, e.lengthM, e.gainM, dur, e.turns,
                listOf(PHONE, e.source.ifBlank { "GPX" }),
                e.id, if (k != null) kId else null, if (s != null) sId else null,
                remote?.optString("sport").orEmpty(), remoteDate.ifEmpty { dayString(created) }, remote?.optString("polyline").orEmpty(),
                remote?.optString("changedAt").orEmpty(), e.id in fav, created)
        }
        for ((id, k) in komoot) if (id !in usedK) {
            val key = "komoot-$id"
            out += Entry(key, k.optString("name", "Tour Komoot"), k.optDouble("distance"), k.optDouble("gain"), k.optLong("duration"), null,
                listOf("Komoot"), null, id, null, k.optString("sport"), k.optString("date"), "", k.optString("changedAt"), key in fav, dayMs(k.optString("date")))
        }
        for ((id, s) in strava) if (id !in usedS) {
            val key = "strava-$id"
            out += Entry(key, s.optString("name", "Itinéraire Strava"), s.optDouble("distance"), s.optDouble("gain"), s.optLong("duration"), null,
                listOf("Strava"), null, null, id, s.optString("sport"), s.optString("date"), s.optString("polyline"), "", key in fav, dayMs(s.optString("date")))
        }
        return sorted(out, sort(context))
    }
}
