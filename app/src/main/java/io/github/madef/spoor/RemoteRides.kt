package io.github.madef.spoor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Point d'un tracé reconstruit (Strava, Komoot), écrit au même format GPX que les sorties Spoor. */
class GpxPoint(val lat: Double, val lon: Double, val ele: Double?, val timeMs: Long?, val power: Int?, val hr: Int?, val cad: Int?) {
    companion object {
        fun write(name: String, pts: List<GpxPoint>): String {
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val sb = StringBuilder("""<?xml version="1.0" encoding="UTF-8"?>
<gpx version="1.1" creator="Spoor" xmlns="http://www.topografix.com/GPX/1/1"
 xmlns:gpxtpx="http://www.garmin.com/xmlschemas/TrackPointExtension/v1">
<trk><name>""")
            sb.append(name.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")).append("</name><type>cycling</type><trkseg>\n")
            for (p in pts) {
                sb.append(String.format(Locale.US, "<trkpt lat=\"%.7f\" lon=\"%.7f\">", p.lat, p.lon))
                if (p.ele != null) sb.append(String.format(Locale.US, "<ele>%.1f</ele>", p.ele))
                if (p.timeMs != null) sb.append("<time>").append(iso.format(Date(p.timeMs))).append("</time>")
                if (p.power != null || p.hr != null || p.cad != null) {
                    sb.append("<extensions>")
                    if (p.power != null) sb.append("<power>").append(p.power).append("</power>")
                    if (p.hr != null || p.cad != null) {
                        sb.append("<gpxtpx:TrackPointExtension>")
                        if (p.hr != null) sb.append("<gpxtpx:hr>").append(p.hr).append("</gpxtpx:hr>")
                        if (p.cad != null) sb.append("<gpxtpx:cad>").append(p.cad).append("</gpxtpx:cad>")
                        sb.append("</gpxtpx:TrackPointExtension>")
                    }
                    sb.append("</extensions>")
                }
                sb.append("</trkpt>\n")
            }
            return sb.append("</trkseg></trk>\n</gpx>\n").toString()
        }
    }
}

/**
 * Sorties faites ailleurs (activités Strava, tours réalisés Komoot, tous sports), mêlées aux sorties Spoor
 * sans doublon. La liste est gardée sur le téléphone (files/sorties-ext/remote.json) : à chaque
 * synchronisation, seules les sorties plus récentes que la dernière connue sont demandées.
 * Le tracé complet n'est téléchargé qu'à l'ouverture d'une sortie (ou pour sa vignette).
 */
object RemoteRides {
    enum class Source(val label: String) { SPOOR("Spoor"), STRAVA("Strava"), KOMOOT("Komoot") }

    /** Une ligne de la liste : la sortie retenue et toutes les sources où elle figure. */
    class Entry(val summary: RideSummary, val sources: List<Source>, val title: String?, val stravaId: String?, val komootId: String?) {
        val remoteOnly: Boolean get() = Source.SPOOR !in sources
    }

    private class Remote(val source: Source, val id: String, val title: String, val s: RideSummary, val polyline: String)

    private const val CACHE = "remote.json"
    private const val SYNC_EVERY_MS = 5 * 60_000L

    fun dir(context: Context) = File(context.filesDir, "sorties-ext").apply { mkdirs() }

    fun isRemote(name: String) = name.startsWith("strava-") || name.startsWith("komoot-")

    private fun fileName(source: Source, id: String) = "${source.name.lowercase(Locale.ROOT)}-$id.gpx"

    // --- Cache ---

    @Synchronized
    private fun read(context: Context): JSONObject =
        runCatching { JSONObject(File(dir(context), CACHE).readText()) }.getOrDefault(JSONObject())

    @Synchronized
    private fun write(context: Context, o: JSONObject) {
        runCatching {
            val tmp = File(dir(context), "$CACHE.tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(File(dir(context), CACHE))
        }
    }

    private fun remotes(o: JSONObject, source: Source): List<Remote> {
        val arr = o.optJSONArray(source.name.lowercase(Locale.ROOT)) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            runCatching {
                val r = arr.getJSONObject(i)
                Remote(source, r.getString("id"), r.optString("title"), RideSummary.fromJson(r.getJSONObject("s")), r.optString("polyline"))
            }.getOrNull()
        }
    }

    private fun Remote.toJson() = JSONObject().put("id", id).put("title", title).put("s", s.toJson()).put("polyline", polyline)

    private fun hidden(o: JSONObject): MutableSet<String> {
        val arr = o.optJSONArray("hidden") ?: return mutableSetOf()
        return (0 until arr.length()).map { arr.getString(it) }.toMutableSet()
    }

    /** Retire une sortie Strava/Komoot de la liste (elle reste sur Strava/Komoot). */
    fun hide(context: Context, name: String) {
        val o = read(context)
        val h = hidden(o); h += name
        o.put("hidden", JSONArray(h.toList()))
        write(context, o)
        File(dir(context), name).delete()
    }

    // --- Synchronisation ---

    /**
     * Demande les nouvelles sorties à Strava et Komoot (hors du fil principal). Renvoie true si
     * la liste a changé, et les erreurs éventuelles dans [errors]. Pas plus d'une fois toutes
     * les 5 minutes, sauf [force].
     */
    fun sync(context: Context, force: Boolean, errors: MutableList<String>): Boolean {
        val o = read(context)
        if (!force && System.currentTimeMillis() - o.optLong("syncedAt") < SYNC_EVERY_MS) return false
        var changed = false
        // Avant, seules les sorties à vélo étaient reprises : une fois, tout l'historique est
        // relu pour y ajouter les autres sports (course, marche, natation…).
        val allSports = o.optBoolean("allSports")
        // « Actualiser » relit les 30 derniers jours ; la synchro automatique, les 7 derniers.
        val lookback = (if (force) 30L else 7L) * 24 * 3600_000L
        val strava = Strava(context)
        if (strava.connected) runCatching {
            val old = remotes(o, Source.STRAVA)
            // Marge en arrière : une activité envoyée tard (Karoo, montre) peut commencer avant la dernière connue.
            val after = if (!allSports) 0L else old.maxOfOrNull { it.s.startMs }?.let { (it - lookback) / 1000 } ?: 0L
            val known = old.map { it.id }.toSet()
            val fresh = strava.activities(after).filter { it.id !in known }.map { a ->
                Remote(Source.STRAVA, a.id, a.name, RideSummary(fileName(Source.STRAVA, a.id), a.startMs, a.distanceM, a.movingS,
                    a.totalS, a.gainM, a.maxKmh, a.avgPower, a.maxPower, a.avgHr, a.maxHr, a.avgCad, null, kind = a.kind), a.polyline)
            }
            if (fresh.isNotEmpty()) {
                o.put("strava", JSONArray((fresh + old).sortedByDescending { it.s.startMs }.map { it.toJson() }))
                changed = true
            }
        }.onFailure { errors += "Strava : ${it.message}" }
        val komoot = Komoot(context)
        if (komoot.connected) runCatching {
            val old = remotes(o, Source.KOMOOT)
            val until = if (!allSports) 0L else old.maxOfOrNull { it.s.startMs }?.let { it - lookback } ?: 0L
            val fresh = komoot.recordedTours(old.map { it.id }.toSet(), until).map { t ->
                Remote(Source.KOMOOT, t.id, t.name, RideSummary(fileName(Source.KOMOOT, t.id), t.startMs, t.distanceM, t.movingS,
                    t.totalS, t.gainM, 0.0, null, null, null, null, null, null, kind = t.kind), "")
            }
            if (fresh.isNotEmpty()) {
                o.put("komoot", JSONArray((fresh + old).sortedByDescending { it.s.startMs }.map { it.toJson() }))
                changed = true
            }
        }.onFailure { errors += "Komoot : ${it.message}" }
        if (errors.isEmpty()) o.put("syncedAt", System.currentTimeMillis()).put("allSports", true)
        write(context, o)
        return changed
    }

    // --- Fusion ---

    /** Même sortie : départ à moins de 15 min et distance à 10 % près (au moins 1 km d'écart permis). */
    private fun same(a: RideSummary, b: RideSummary): Boolean =
        // Même sport (une marche Strava et une rando Komoot sont la même chose : toutes deux à pied).
        (a.kind == b.kind || (a.kind.onFoot && b.kind.onFoot)) &&
        Math.abs(a.startMs - b.startMs) <= 15 * 60_000L &&
            Math.abs(a.distanceM - b.distanceM) <= maxOf(1000.0, 0.1 * maxOf(a.distanceM, b.distanceM))

    /** Sorties Spoor + Strava + Komoot, sans doublon, de la plus récente à la plus ancienne. */
    fun merged(context: Context, local: List<RideSummary>): List<Entry> {
        val o = read(context)
        val hidden = hidden(o)
        class Acc(val s: RideSummary, val sources: MutableList<Source>, var title: String?, var strava: String?, var komoot: String?)
        val acc = local.map { Acc(it, mutableListOf(Source.SPOOR), null, null, null) }.toMutableList()
        val sources = buildList {
            if (Strava(context).connected) addAll(remotes(o, Source.STRAVA))
            if (Komoot(context).connected) addAll(remotes(o, Source.KOMOOT))
        }
        for (r in sources) {
            val match = acc.firstOrNull { r.source !in it.sources && same(it.s, r.s) }
            if (match != null) {
                match.sources += r.source
                if (match.title == null && r.title.isNotBlank()) match.title = r.title
                if (r.source == Source.STRAVA) match.strava = r.id else match.komoot = r.id
            } else if (r.s.name !in hidden) {
                acc += Acc(r.s, mutableListOf(r.source), r.title.ifBlank { null },
                    if (r.source == Source.STRAVA) r.id else null, if (r.source == Source.KOMOOT) r.id else null)
            }
        }
        return acc.sortedByDescending { it.s.startMs }.map { Entry(it.s, it.sources.toList(), it.title, it.strava, it.komoot) }
    }

    /** Sport d'une sortie d'après son nom de fichier ; une sortie Spoor est toujours à vélo. */
    fun kindOf(context: Context, name: String): Sport {
        val source = when {
            name.startsWith("strava-") -> Source.STRAVA
            name.startsWith("komoot-") -> Source.KOMOOT
            else -> return Sport.BIKE
        }
        return remotes(read(context), source).firstOrNull { it.s.name == name }?.s?.kind ?: Sport.BIKE
    }

    /** Tracé simplifié d'une activité Strava (pour la vignette sans télécharger le tracé complet). */
    fun polyline(context: Context, name: String): String? {
        if (!name.startsWith("strava-")) return null
        val id = name.removePrefix("strava-").removeSuffix(".gpx")
        return remotes(read(context), Source.STRAVA).firstOrNull { it.id == id }?.polyline?.ifEmpty { null }
    }

    /** Télécharge le tracé complet d'une sortie Strava/Komoot s'il n'est pas encore là. */
    fun download(context: Context, s: RideSummary, title: String?): File {
        val f = File(dir(context), s.name)
        if (f.isFile) return f
        val id = s.name.substringAfter('-').removeSuffix(".gpx")
        val gpx = when {
            s.name.startsWith("strava-") -> Strava(context).activityGpx(id, s.startMs, title ?: "Sortie Strava")
            s.name.startsWith("komoot-") -> Komoot(context).recordedGpx(id, s.startMs, title ?: "Tour Komoot")
            else -> throw IllegalArgumentException(s.name)
        }
        val tmp = File(dir(context), "${s.name}.tmp")
        tmp.writeText(gpx)
        tmp.renameTo(f)
        return f
    }
}
