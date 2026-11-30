package io.github.madef.spoor

import android.content.Context
import android.util.LruCache
import java.io.BufferedInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Relief (altitudes) hors ligne : dalles SRTM de 1° × 1° (jeu public « Terrain Tiles »),
 * téléchargées avec la carte d'une région et réduites à 3 secondes d'arc (≈ 90 m) pour
 * tenir en 2,9 Mo par dalle. Sert à colorer la pente des routes et des tracés sans altitude.
 */
object Dem {
    private const val N = 1201 // points par côté après réduction
    private var dir: File? = null
    private val cache = object : LruCache<String, ShortArray>(6) {}
    private val missing = HashSet<String>()

    fun init(context: Context) {
        if (dir == null) dir = File(context.getExternalFilesDir(null), "relief").apply { mkdirs() }
    }

    private fun name(lat: Int, lon: Int) = String.format(Locale.US, "%s%02d%s%03d",
        if (lat >= 0) "N" else "S", abs(lat), if (lon >= 0) "E" else "W", abs(lon))

    /** Altitude en mètres, ou null si la dalle n'est pas sur le téléphone. */
    fun elevation(lat: Double, lon: Double): Double? {
        val la = floor(lat).toInt(); val lo = floor(lon).toInt()
        val data = tile(la, lo) ?: return null
        // Ligne 0 = bord nord de la dalle.
        val y = (la + 1 - lat) * (N - 1)
        val x = (lon - lo) * (N - 1)
        val x0 = floor(x).toInt().coerceIn(0, N - 2); val y0 = floor(y).toInt().coerceIn(0, N - 2)
        val fx = x - x0; val fy = y - y0
        fun v(xx: Int, yy: Int): Double? = data[yy * N + xx].toInt().let { if (it == -32768) null else it.toDouble() }
        val a = v(x0, y0) ?: return null; val b = v(x0 + 1, y0) ?: a
        val c = v(x0, y0 + 1) ?: a; val d = v(x0 + 1, y0 + 1) ?: a
        return (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy
    }

    @Synchronized
    private fun tile(lat: Int, lon: Int): ShortArray? {
        val key = name(lat, lon)
        cache.get(key)?.let { return it }
        if (key in missing) return null
        val f = File(dir ?: return null, "$key.hgt")
        if (!f.exists() || f.length() != (N * N * 2).toLong()) { missing += key; return null }
        val buf = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.BIG_ENDIAN).asShortBuffer()
        val arr = ShortArray(N * N); buf.get(arr)
        cache.put(key, arr)
        return arr
    }

    /** Dalles nécessaires pour une zone (boîte englobante d'une carte). */
    fun tilesFor(minLat: Double, minLon: Double, maxLat: Double, maxLon: Double): List<Pair<Int, Int>> {
        val out = mutableListOf<Pair<Int, Int>>()
        for (la in floor(minLat).toInt() until ceil(maxLat).toInt()) for (lo in floor(minLon).toInt() until ceil(maxLon).toInt()) out += la to lo
        return out
    }

    fun has(lat: Int, lon: Int) = dir?.let { File(it, "${name(lat, lon)}.hgt").exists() } ?: false

    /**
     * Télécharge une dalle (≈ 7 à 25 Mo compressée à 1 seconde d'arc) et la réduit à 3 secondes.
     * Une dalle absente du jeu (mer) est ignorée. Hors du fil principal.
     */
    fun download(lat: Int, lon: Int) {
        val d = dir ?: throw IllegalStateException("relief non initialisé")
        val key = name(lat, lon)
        val url = "https://elevation-tiles-prod.s3.amazonaws.com/skadi/${key.substring(0, 3)}/$key.hgt.gz"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000; conn.readTimeout = 60_000
        try {
            if (conn.responseCode == 404 || conn.responseCode == 403) return // mer ou hors couverture
            if (conn.responseCode != 200) throw IllegalStateException("relief : réponse ${conn.responseCode}")
            val tmp = File(d, "$key.tmp")
            // Dalle à 1 ou 3 secondes d'arc selon les zones : on déduit la taille du contenu.
            val raw = BufferedInputStream(GZIPInputStream(conn.inputStream), 1 shl 16).use { it.readBytes() }
            val srcN = Math.round(Math.sqrt(raw.size / 2.0)).toInt()
            if (srcN < N || (srcN - 1) % (N - 1) != 0) throw IllegalStateException("relief : dalle inattendue ($srcN)")
            val step = (srcN - 1) / (N - 1)
            val out = ByteArray(N * N * 2)
            var o = 0
            for (r in 0 until N) for (c in 0 until N) {
                val i = ((r * step) * srcN + c * step) * 2
                out[o++] = raw[i]; out[o++] = raw[i + 1]
            }
            tmp.writeBytes(out)
            tmp.renameTo(File(d, "$key.hgt"))
            synchronized(this) { missing.remove(key) }
        } finally {
            conn.disconnect()
        }
    }

    /** Couleur de pente (en %, valeur absolue) : null sous 4 %. */
    fun slopeColor(gradePct: Double): Int? {
        val g = abs(gradePct)
        return when {
            g < 4 -> null
            g < 8 -> SLOPE_4
            g < 12 -> SLOPE_8
            else -> SLOPE_12
        }
    }

    val FLAT = android.graphics.Color.rgb(0xFF, 0x8A, 0x1F)
    val SLOPE_4 = android.graphics.Color.rgb(0xFF, 0x5A, 0x1F)
    val SLOPE_8 = android.graphics.Color.rgb(0xE8, 0x23, 0x1A)
    val SLOPE_12 = android.graphics.Color.rgb(0xFF, 0x1A, 0x6A)
}
