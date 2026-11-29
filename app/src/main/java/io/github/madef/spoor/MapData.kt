package io.github.madef.spoor

import android.content.Context
import android.util.JsonReader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** Catégories d'éléments du fond de carte, dans l'ordre de dessin. */
enum class MapKind { FOREST, WATER, RAIL, STREAM, PATH, TRACK, MINOR, MEDIUM, MAJOR }

/** Un élément du fond de carte : ligne ou surface, points en microdegrés, avec sa boîte englobante. */
class MapWay(val kind: MapKind, val lat: IntArray, val lon: IntArray) {
    val minLat = lat.min(); val maxLat = lat.max(); val minLon = lon.min(); val maxLon = lon.max()
    val area get() = kind == MapKind.FOREST || kind == MapKind.WATER
}

/**
 * Fond de carte hors ligne : les routes, chemins, cours d'eau, lacs et forêts d'OpenStreetMap
 * dans un couloir de 300 m autour du tracé, téléchargés une fois (API Overpass) et gardés
 * sur le téléphone. Rien n'est téléchargé pendant la sortie.
 */
object MapData {
    private val servers = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
    )

    private fun file(context: Context, routeId: String) =
        File(File(context.filesDir, "routes").apply { mkdirs() }, "carte-${routeId.removeSuffix("-inv")}.bin")

    fun exists(context: Context, routeId: String) = file(context, routeId).exists()

    fun sizeKb(context: Context, routeId: String) = file(context, routeId).length() / 1024

    fun delete(context: Context, routeId: String) { file(context, routeId).delete() }

    /** Télécharge le fond de carte du tracé (hors du fil principal). Renvoie le nombre d'éléments. */
    fun download(context: Context, route: Route): Int {
        val coords = corridor(route)
        // Un seul calcul du couloir, puis filtrage des types utiles.
        val q = "[out:json][timeout:180][maxsize:200000000];" +
            "way(around:300,$coords)->.c;" +
            "(way.c[highway];way.c[waterway~\"^(river|stream|canal)$\"];way.c[railway=rail];" +
            "way.c[natural=water];way.c[landuse=forest];way.c[natural=wood];);out geom qt;"
        var lastError: Exception? = null
        for (server in servers) {
            try {
                val ways = fetch(server, q)
                save(file(context, route.id), ways)
                return ways.size
            } catch (e: Exception) {
                lastError = e
                Hub.log("Fond de carte : $server a échoué (${e.message})")
            }
        }
        throw lastError ?: IllegalStateException("aucun serveur")
    }

    /** Points du tracé tous les 150 m environ, pour la requête « autour du tracé ». */
    private fun corridor(route: Route): String {
        val step = 150.0
        val n = (route.lengthM / step).toInt().coerceAtLeast(1)
        return (0..n).joinToString(",") {
            val (la, lo) = route.pointAt(it * step)
            String.format(Locale.US, "%.5f,%.5f", la, lo)
        }
    }

    private fun fetch(server: String, query: String): List<MapWay> {
        val conn = URL(server).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 20_000
        conn.readTimeout = 200_000
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        conn.setRequestProperty("User-Agent", "Spoor (compteur vélo open source)")
        conn.outputStream.use { it.write(("data=" + URLEncoder.encode(query, "UTF-8")).toByteArray()) }
        try {
            if (conn.responseCode != 200) throw IllegalStateException("réponse ${conn.responseCode}")
            return JsonReader(conn.inputStream.bufferedReader()).use { parse(it) }
        } finally {
            conn.disconnect()
        }
    }

    /** Lecture en flux de la réponse Overpass (elements[] avec tags et geometry). */
    private fun parse(r: JsonReader): List<MapWay> {
        val out = ArrayList<MapWay>()
        r.beginObject()
        while (r.hasNext()) {
            if (r.nextName() != "elements") { r.skipValue(); continue }
            r.beginArray()
            while (r.hasNext()) {
                var tags = emptyMap<String, String>()
                val lat = ArrayList<Int>(); val lon = ArrayList<Int>()
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "tags" -> {
                            val m = HashMap<String, String>()
                            r.beginObject()
                            while (r.hasNext()) { val k = r.nextName(); m[k] = r.nextString() }
                            r.endObject()
                            tags = m
                        }
                        "geometry" -> {
                            r.beginArray()
                            while (r.hasNext()) {
                                var la = 0.0; var lo = 0.0
                                r.beginObject()
                                while (r.hasNext()) when (r.nextName()) {
                                    "lat" -> la = r.nextDouble(); "lon" -> lo = r.nextDouble(); else -> r.skipValue()
                                }
                                r.endObject()
                                lat += (la * 1e6).toInt(); lon += (lo * 1e6).toInt()
                            }
                            r.endArray()
                        }
                        else -> r.skipValue()
                    }
                }
                r.endObject()
                val kind = classify(tags)
                if (kind != null && lat.size >= 2) out += MapWay(kind, lat.toIntArray(), lon.toIntArray())
            }
            r.endArray()
        }
        r.endObject()
        return out
    }

    private fun classify(t: Map<String, String>): MapKind? {
        t["highway"]?.let { h ->
            return when (h) {
                "motorway", "trunk", "primary", "motorway_link", "trunk_link", "primary_link" -> MapKind.MAJOR
                "secondary", "tertiary", "secondary_link", "tertiary_link" -> MapKind.MEDIUM
                "residential", "unclassified", "service", "living_street", "road", "pedestrian" -> MapKind.MINOR
                "track" -> MapKind.TRACK
                "path", "footway", "cycleway", "bridleway", "steps" -> MapKind.PATH
                else -> null
            }
        }
        if (t["waterway"] != null) return MapKind.STREAM
        if (t["railway"] == "rail") return MapKind.RAIL
        if (t["natural"] == "water") return MapKind.WATER
        if (t["landuse"] == "forest" || t["natural"] == "wood") return MapKind.FOREST
        return null
    }

    private fun save(f: File, ways: List<MapWay>) {
        val tmp = File(f.path + ".tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { o ->
            o.writeInt(1) // version du format
            o.writeInt(ways.size)
            for (w in ways) {
                o.writeByte(w.kind.ordinal)
                o.writeInt(w.lat.size)
                for (i in w.lat.indices) { o.writeInt(w.lat[i]); o.writeInt(w.lon[i]) }
            }
        }
        tmp.renameTo(f)
    }

    fun load(context: Context, routeId: String): List<MapWay>? {
        val f = file(context, routeId)
        if (!f.exists()) return null
        return runCatching {
            DataInputStream(f.inputStream().buffered()).use { i ->
                if (i.readInt() != 1) return null
                val n = i.readInt()
                val kinds = MapKind.values()
                List(n) {
                    val kind = kinds[i.readByte().toInt()]
                    val c = i.readInt()
                    val lat = IntArray(c); val lon = IntArray(c)
                    for (k in 0 until c) { lat[k] = i.readInt(); lon[k] = i.readInt() }
                    MapWay(kind, lat, lon)
                }.sortedBy { it.kind.ordinal }
            }
        }.getOrNull()
    }
}
