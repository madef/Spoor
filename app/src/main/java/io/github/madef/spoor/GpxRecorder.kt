package io.github.madef.spoor

import android.content.ContentValues
import android.content.Context
import android.location.Location
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Enregistre la sortie en GPX (un point par seconde), avec puissance, cardio et cadence
 * dans les extensions lues par Strava et Komoot. À la fin, copie le fichier dans
 * Téléchargements/Spoor.
 */
class GpxRecorder(private val context: Context) {
    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private val startDate = Date()
    private val file = File(File(context.filesDir, "sorties").apply { mkdirs() }, "en-cours.gpx")
    private var writer: FileWriter? = null
    var points = 0
        private set
    var lastFile: File? = null
        private set
    var lastName: String? = null
        private set

    fun start() {
        writer = FileWriter(file, false).apply {
            write("""<?xml version="1.0" encoding="UTF-8"?>
<gpx version="1.1" creator="Spoor" xmlns="http://www.topografix.com/GPX/1/1"
 xmlns:gpxtpx="http://www.garmin.com/xmlschemas/TrackPointExtension/v1">
<metadata><time>${iso.format(startDate)}</time></metadata>
<trk><name>Sortie Spoor</name><type>cycling</type><trkseg>
""")
            flush()
        }
    }

    fun add(loc: Location) {
        val w = writer ?: return
        val sb = StringBuilder()
        sb.append(String.format(Locale.US, "<trkpt lat=\"%.7f\" lon=\"%.7f\">", loc.latitude, loc.longitude))
        if (loc.hasAltitude()) sb.append(String.format(Locale.US, "<ele>%.1f</ele>", loc.altitude))
        sb.append("<time>").append(iso.format(Date(loc.time))).append("</time>")
        val power = if (Hub.power.fresh) Hub.power.value?.toInt() else null
        val hr = if (Hub.heartRate.fresh) Hub.heartRate.value?.toInt() else null
        val cad = if (Hub.cadence.fresh) Hub.cadence.value?.toInt() else null
        if (power != null || hr != null || cad != null) {
            sb.append("<extensions>")
            if (power != null) sb.append("<power>").append(power).append("</power>")
            if (hr != null || cad != null) {
                sb.append("<gpxtpx:TrackPointExtension>")
                if (hr != null) sb.append("<gpxtpx:hr>").append(hr).append("</gpxtpx:hr>")
                if (cad != null) sb.append("<gpxtpx:cad>").append(cad).append("</gpxtpx:cad>")
                sb.append("</gpxtpx:TrackPointExtension>")
            }
            sb.append("</extensions>")
        }
        sb.append("</trkpt>\n")
        w.write(sb.toString())
        points++
        if (points % 30 == 0) w.flush()
    }

    /**
     * Termine le fichier, le garde dans l'appli (écran Sorties) et le copie dans
     * Téléchargements/Spoor. Renvoie le nom, ou null.
     */
    fun finish(bike: String? = null): String? {
        val w = writer ?: return null
        writer = null
        w.write("</trkseg></trk>\n</gpx>\n")
        w.close()
        if (points == 0) return null
        val name = "spoor-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.FRANCE).format(startDate) + ".gpx"
        try { Rides.keep(context, file, name, bike) } catch (e: Exception) { Hub.log("Copie de la sortie impossible : ${e.message}") }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/gpx+xml")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Spoor")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
        lastFile = file
        lastName = name
        return "Téléchargements/Spoor/$name"
    }
}
