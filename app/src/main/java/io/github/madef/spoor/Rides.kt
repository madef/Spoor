package io.github.madef.spoor

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Xml
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Chiffres d'une sortie, calculés une fois depuis son GPX. */
data class RideSummary(
    val name: String,       // nom du fichier (spoor-AAAA-MM-JJ-HHMM.gpx)
    val startMs: Long,
    val distanceM: Double,
    val movingS: Long,
    val totalS: Long,
    val gainM: Double,
    val maxKmh: Double,
    val avgPower: Int?, val maxPower: Int?,
    val avgHr: Int?, val maxHr: Int?,
    val avgCad: Int?,
    val bike: String?,
    val title: String? = null,    // nom donné à la main (sinon nom automatique, voir RideNames)
    val sport: BikeType? = null,  // type de sortie choisi à la main (sinon celui du vélo)
    val kind: Sport = Sport.BIKE, // vélo, course, marche… (toujours vélo pour une sortie Spoor)
) {
    val avgKmh: Double get() = if (movingS > 0) distanceM / movingS * 3.6 else 0.0

    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("startMs", startMs).put("distanceM", distanceM)
        .put("movingS", movingS).put("totalS", totalS).put("gainM", gainM).put("maxKmh", maxKmh)
        .putOpt("avgPower", avgPower).putOpt("maxPower", maxPower)
        .putOpt("avgHr", avgHr).putOpt("maxHr", maxHr).putOpt("avgCad", avgCad)
        .putOpt("bike", bike).putOpt("title", title).putOpt("sport", sport?.name)
        .put("kind", kind.name)

    companion object {
        private fun JSONObject.intOrNull(k: String) = if (has(k)) getInt(k) else null
        fun fromJson(o: JSONObject) = RideSummary(
            o.getString("name"), o.getLong("startMs"), o.getDouble("distanceM"),
            o.getLong("movingS"), o.getLong("totalS"), o.getDouble("gainM"), o.getDouble("maxKmh"),
            o.intOrNull("avgPower"), o.intOrNull("maxPower"), o.intOrNull("avgHr"), o.intOrNull("maxHr"),
            o.intOrNull("avgCad"), o.optString("bike").ifBlank { null },
            o.optString("title").ifBlank { null },
            BikeType.entries.firstOrNull { it.name == o.optString("sport") },
            Sport.of(o.optString("kind")),
        )
    }
}

/**
 * Nom des sorties : le nom donné à la main ; sinon « Sortie » + désignation du vélo
 * (« Sortie vélo trekking ») ; sinon « Sortie » + type + moment (« Sortie gravel du matin »).
 */
object RideNames {
    fun moment(ms: Long): String = when (java.util.Calendar.getInstance().apply { timeInMillis = ms }.get(java.util.Calendar.HOUR_OF_DAY)) {
        in 5..10 -> "du matin"
        in 11..13 -> "du midi"
        in 14..17 -> "de l'après-midi"
        in 18..21 -> "du soir"
        else -> "de nuit"
    }

    fun auto(settings: Settings, s: RideSummary): String {
        if (s.kind != Sport.BIKE) return "${s.kind.label} ${moment(s.startMs)}"
        val bike = settings.bikes.firstOrNull { it.name == s.bike }
        val type = s.sport ?: bike?.type
        if (bike != null && bike.designation.isNotBlank() && type == bike.type) return "Sortie " + bike.designation.trim()
        return listOfNotNull("Sortie", type?.ride, moment(s.startMs)).joinToString(" ")
    }

    /** Nom affiché : nom donné à la main, puis titre Strava/Komoot, puis nom automatique. */
    fun of(settings: Settings, s: RideSummary, remoteTitle: String? = null): String =
        s.title ?: remoteTitle ?: auto(settings, s)
}

/**
 * Sorties enregistrées. Chaque sortie terminée est gardée dans le stockage de l'appli
 * (files/sorties), en plus de la copie dans Téléchargements/Spoor. Les GPX de
 * Téléchargements/Spoor créés par cette installation sont repris au premier affichage.
 */
object Rides {
    private const val INDEX = "index.json"
    private const val SIDE = ".json" // à côté du GPX : vélo de la sortie

    fun dir(context: Context) = File(context.filesDir, "sorties").apply { mkdirs() }

    fun file(context: Context, name: String): File? {
        if (name.contains('/') || !name.endsWith(".gpx") || name == "en-cours.gpx") return null
        if (RemoteRides.isRemote(name)) return File(RemoteRides.dir(context), name).takeIf { it.isFile }
        return File(dir(context), name).takeIf { it.isFile }
    }

    /** Appelé en fin de sortie : garde une copie et le nom du vélo. */
    fun keep(context: Context, gpx: File, name: String, bike: String?) {
        val d = dir(context)
        gpx.copyTo(File(d, name), overwrite = true)
        if (bike != null) File(d, name + SIDE).writeText(JSONObject().put("bike", bike).toString())
        prefs(context).edit().remove("deleted:$name").apply()
    }

    /**
     * Change le vélo, le nom et le type d'une sortie enregistrée (fichier à côté du GPX) et oublie
     * son résumé en cache. Nom ou type nul : automatique.
     */
    fun edit(context: Context, name: String, bike: String?, title: String?, sport: BikeType?) {
        if (file(context, name) == null || RemoteRides.isRemote(name)) error("sortie introuvable")
        val d = dir(context)
        val side = File(d, name + SIDE)
        val o = runCatching { JSONObject(side.readText()) }.getOrDefault(JSONObject())
        o.remove("bike"); o.remove("title"); o.remove("sport")
        o.putOpt("bike", bike).putOpt("title", title?.trim()?.ifBlank { null }).putOpt("sport", sport?.name)
        side.writeText(o.toString())
        val index = readIndex(context)
        index.remove(name)
        writeIndex(context, index)
    }

    fun delete(context: Context, name: String) {
        val d = dir(context)
        File(d, name).delete()
        File(d, name + SIDE).delete()
        // Ne pas la reprendre depuis Téléchargements au prochain affichage.
        prefs(context).edit().putBoolean("deleted:$name", true).apply()
        val index = readIndex(context)
        index.remove(name)
        writeIndex(context, index)
    }

    /** Toutes les sorties, de la plus récente à la plus ancienne. Lent la première fois : hors du fil principal. */
    fun list(context: Context): List<RideSummary> {
        importDownloads(context)
        val d = dir(context)
        val index = readIndex(context)
        val files = d.listFiles { f -> f.name.endsWith(".gpx") && f.name != "en-cours.gpx" }.orEmpty()
        val out = ArrayList<RideSummary>()
        var changed = false
        for (f in files) {
            val cached = index.optJSONObject(f.name)
            if (cached != null && cached.optLong("length") == f.length()) {
                runCatching { out += RideSummary.fromJson(cached.getJSONObject("summary")) }
                continue
            }
            val side = runCatching { JSONObject(File(d, f.name + SIDE).readText()) }.getOrNull()
            val bike = side?.optString("bike")?.ifBlank { null }
            val s = runCatching {
                parse(f, bike).copy(
                    title = side?.optString("title")?.ifBlank { null },
                    sport = BikeType.entries.firstOrNull { it.name == side?.optString("sport") },
                )
            }.getOrNull() ?: continue
            if (s.distanceM < 50) continue // essais à l'arrêt
            out += s
            index.put(f.name, JSONObject().put("length", f.length()).put("summary", s.toJson()))
            changed = true
        }
        val names = files.map { it.name }.toSet()
        index.keys().asSequence().toList().filter { it !in names }.forEach { index.remove(it); changed = true }
        if (changed) writeIndex(context, index)
        return out.sortedByDescending { it.startMs }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("rides", Context.MODE_PRIVATE)

    private fun readIndex(context: Context): JSONObject =
        runCatching { JSONObject(File(dir(context), INDEX).readText()) }.getOrDefault(JSONObject())

    private fun writeIndex(context: Context, index: JSONObject) {
        runCatching { File(dir(context), INDEX).writeText(index.toString()) }
    }

    /** Reprend les GPX de Téléchargements/Spoor lisibles par l'appli (ceux créés depuis l'installation). */
    private fun importDownloads(context: Context) {
        val d = dir(context)
        val prefs = prefs(context)
        val cols = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME)
        val where = "${MediaStore.Downloads.DISPLAY_NAME} LIKE 'spoor-%.gpx'"
        runCatching {
            context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cols, where, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (name.contains('/') || File(d, name).exists() || prefs.getBoolean("deleted:$name", false)) continue
                    val uri = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0))
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            File(d, name).outputStream().use { input.copyTo(it) }
                        }
                    }
                }
            }
        }
    }

    private class Pt(val lat: Double, val lon: Double, val ele: Double?, val t: Long?)

    /** Lit un GPX Spoor et calcule distance, temps en mouvement, dénivelé, moyennes. */
    fun parse(f: File, bike: String?): RideSummary {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        var distance = 0.0
        var moving = 0L
        var gain = 0.0
        var maxKmh = 0.0
        var first: Long? = null
        var last: Long? = null
        var prev: Pt? = null
        var eleRef: Double? = null
        val window = ArrayDeque<Pair<Long, Double>>() // (temps, distance cumulée) pour la vitesse max lissée
        var pSum = 0L; var pN = 0; var pMax = 0
        var hSum = 0L; var hN = 0; var hMax = 0
        var cSum = 0L; var cN = 0

        // Valeurs du point en cours de lecture.
        var lat = 0.0; var lon = 0.0
        var ele: Double? = null; var time: Long? = null
        var power: Int? = null; var hr: Int? = null; var cad: Int? = null

        val parser = Xml.newPullParser()
        f.inputStream().buffered().use { input ->
            parser.setInput(input, "UTF-8")
            var tag = ""
            var inPt = false
            while (true) {
                when (parser.next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> {
                        tag = parser.name.substringAfter(':')
                        if (tag == "trkpt") {
                            inPt = true
                            lat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull() ?: 0.0
                            lon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull() ?: 0.0
                            ele = null; time = null; power = null; hr = null; cad = null
                        }
                    }
                    XmlPullParser.TEXT -> if (inPt) {
                        val v = parser.text.trim()
                        if (v.isNotEmpty()) when (tag) {
                            "ele" -> ele = v.toDoubleOrNull()
                            "time" -> time = runCatching { iso.parse(v)?.time }.getOrNull()
                            "power" -> power = v.toIntOrNull()
                            "hr" -> hr = v.toIntOrNull()
                            "cad" -> cad = v.toIntOrNull()
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name.substringAfter(':') == "trkpt") {
                            inPt = false
                            val p = Pt(lat, lon, ele, time)
                            val t = p.t
                            if (t != null) { if (first == null) first = t; last = t }
                            var isMoving = false
                            val q = prev
                            if (q != null) {
                                val dm = haversine(q.lat, q.lon, p.lat, p.lon)
                                val qt = q.t
                                val dt: Long = if (t != null && qt != null) (t - qt) / 1000 else 0L
                                if (dt in 1L..30L && dm / dt * 3.6 >= 3.0) {
                                    distance += dm
                                    moving += dt
                                    isMoving = true
                                } else if (dt <= 0L || dt > 30L) {
                                    distance += dm // trou dans l'enregistrement : on compte la distance seule
                                }
                            }
                            if (t != null) {
                                window.addLast(Pair(t, distance))
                                while (window.size > 1 && t - window.first().first > 5000) window.removeFirst()
                                val span = (t - window.first().first) / 1000.0
                                if (span >= 4) maxKmh = maxOf(maxKmh, (distance - window.first().second) / span * 3.6)
                            }
                            val e = p.ele
                            if (e != null) {
                                val r = eleRef
                                if (r == null) {
                                    eleRef = e
                                } else if (e - r >= 3) {
                                    gain += e - r
                                    eleRef = e
                                } else if (r - e >= 3) {
                                    eleRef = e
                                }
                            }
                            val pw = power
                            val cd = cad
                            val h = hr
                            if (isMoving && pw != null) { pSum += pw; pN++; pMax = maxOf(pMax, pw) }
                            if (isMoving && cd != null && cd > 0) { cSum += cd; cN++ }
                            if (h != null && h > 0) { hSum += h; hN++; hMax = maxOf(hMax, h) }
                            prev = p
                        }
                        tag = ""
                    }
                }
            }
        }
        val start = first ?: f.lastModified()
        return RideSummary(
            f.name, start, distance, moving, ((last ?: start) - start) / 1000, gain, maxKmh,
            if (pN > 0) (pSum / pN).toInt() else null, if (pN > 0) pMax else null,
            if (hN > 0) (hSum / hN).toInt() else null, if (hN > 0) hMax else null,
            if (cN > 0) (cSum / cN).toInt() else null, bike,
        )
    }

    private fun haversine(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2).let { it * it } +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2).let { it * it }
        return 2 * r * Math.asin(Math.sqrt(a))
    }
}

/** Donne accès en lecture aux GPX des sorties, pour le partage (sans bibliothèque AndroidX). */
class RidesProvider : ContentProvider() {
    override fun onCreate() = true

    private fun fileFor(uri: Uri): File? = context?.let { c -> uri.lastPathSegment?.let { Rides.file(c, it) } }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? =
        fileFor(uri)?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }

    override fun getType(uri: Uri) = "application/gpx+xml"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        val f = fileFor(uri) ?: return null
        val cols = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols).apply { addRow(arrayOf<Any>(f.name, f.length())) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        fun uri(context: Context, name: String): Uri = Uri.parse("content://${context.packageName}.rides/$name")
    }
}
