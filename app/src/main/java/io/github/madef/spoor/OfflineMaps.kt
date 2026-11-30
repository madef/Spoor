package io.github.madef.spoor

import android.app.DownloadManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.LruCache
import org.mapsforge.core.model.LatLong
import org.mapsforge.core.model.Tile
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.datastore.MultiMapDataStore
import org.mapsforge.map.layer.cache.InMemoryTileCache
import org.mapsforge.map.layer.labels.TileBasedLabelStore
import org.mapsforge.map.layer.renderer.DatabaseRenderer
import org.mapsforge.map.layer.renderer.RendererJob
import org.mapsforge.map.model.DisplayModel
import org.mapsforge.map.reader.MapFile
import org.mapsforge.map.rendertheme.StreamRenderTheme
import org.mapsforge.map.rendertheme.rule.RenderThemeFuture
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tan

/**
 * Cartes hors ligne par région : fichiers Mapsforge (.map, données OpenStreetMap) téléchargés
 * une fois sur le téléphone depuis download.mapsforge.org, puis dessinés sans réseau avec
 * notre thème orange sur noir (assets/spoor-theme.xml).
 */
object OfflineMaps {
    const val BASE = "https://download.mapsforge.org/maps/v5/"

    private fun dir(context: Context) = File(context.getExternalFilesDir(null), "maps").apply { mkdirs() }
    private fun downloadDir(context: Context) = File(context.getExternalFilesDir(null), "maps-dl").apply { mkdirs() }

    class MapEntry(val file: File, val name: String, val sizeMb: Long)

    /** Cartes présentes (en déplaçant d'abord les téléchargements terminés). */
    fun installed(context: Context): List<MapEntry> {
        finishDownloads(context)
        return dir(context).listFiles { f -> f.name.endsWith(".map") }.orEmpty().sortedBy { it.name }.map {
            MapEntry(it, it.name.removeSuffix(".map").replace("_", " / ").replace('-', ' '), it.length() / 1_048_576)
        }
    }

    fun delete(context: Context, entry: MapEntry) {
        entry.file.delete()
        Tiles.reset()
    }

    /** Une entrée du catalogue en ligne : dossier (continent, pays) ou fichier de carte. */
    class CatalogItem(val name: String, val path: String, val isDir: Boolean, val info: String)

    /** Lit une page du catalogue (index des fichiers du serveur). Hors du fil principal. */
    fun catalog(path: String): List<CatalogItem> {
        val conn = URL(BASE + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000; conn.readTimeout = 20_000
        val html = try {
            if (conn.responseCode != 200) throw IllegalStateException("le serveur a répondu ${conn.responseCode}")
            conn.inputStream.bufferedReader().readText()
        } finally { conn.disconnect() }
        val re = Regex("""<a href="([^"?/][^"]*)">[^<]*</a>([^\n<]*)""")
        return re.findAll(html).mapNotNull { m ->
            val href = m.groupValues[1]
            if (href.startsWith("http") || href.startsWith("..")) return@mapNotNull null
            val isDir = href.endsWith("/")
            if (!isDir && !href.endsWith(".map")) return@mapNotNull null
            val name = Uri.decode(href).removeSuffix("/").removeSuffix(".map").replace('-', ' ').replaceFirstChar { it.uppercase() }
            val info = m.groupValues[2].trim().split(Regex("\\s+")).lastOrNull()?.takeIf { !isDir && it != "-" } ?: ""
            CatalogItem(name, path + href, isDir, info)
        }.toList()
    }

    /** Taille réelle d'un fichier du catalogue, en Mo (requête HEAD). */
    fun sizeMb(path: String): Long {
        val conn = URL(BASE + path).openConnection() as HttpURLConnection
        conn.requestMethod = "HEAD"
        conn.connectTimeout = 15_000
        return try { conn.contentLengthLong / 1_048_576 } finally { conn.disconnect() }
    }

    /** Nom local : « france_rhone-alpes.map » pour europe/france/rhone-alpes.map. */
    private fun localName(path: String) = path.trimEnd('/').split('/').takeLast(2).joinToString("_")

    /** Lance le téléchargement par le gestionnaire d'Android (reprise, notification, Wi-Fi seul). */
    fun download(context: Context, item: CatalogItem, wifiOnly: Boolean) {
        val req = DownloadManager.Request(Uri.parse(BASE + item.path))
            .setTitle("Carte Spoor : ${item.name}")
            .setDescription("Carte hors ligne OpenStreetMap")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationUri(Uri.fromFile(File(downloadDir(context), localName(item.path))))
            .setAllowedOverMetered(!wifiOnly)
            .setAllowedOverRoaming(false)
        context.getSystemService(DownloadManager::class.java).enqueue(req)
    }

    class Pending(val name: String, val percent: Int, val status: String)

    /** Téléchargements en cours. */
    fun pending(context: Context): List<Pending> {
        val dm = context.getSystemService(DownloadManager::class.java)
        val out = mutableListOf<Pending>()
        dm.query(DownloadManager.Query().setFilterByStatus(
            DownloadManager.STATUS_PENDING or DownloadManager.STATUS_RUNNING or DownloadManager.STATUS_PAUSED or DownloadManager.STATUS_FAILED,
        ))?.use { c ->
            while (c.moveToNext()) {
                val uri = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)) ?: c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_URI))
                if (uri == null || !uri.contains("maps")) continue
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val status = when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                    DownloadManager.STATUS_PAUSED -> "en pause (attente du Wi-Fi ?)"
                    DownloadManager.STATUS_FAILED -> "échec"
                    DownloadManager.STATUS_PENDING -> "en attente"
                    else -> "en cours"
                }
                out += Pending(c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)) ?: "carte",
                    if (total > 0) (done * 100 / total).toInt() else 0, status)
            }
        }
        return out
    }

    /** Déplace les fichiers terminés vers le dossier des cartes (un fichier partiel n'y entre jamais). */
    private fun finishDownloads(context: Context) {
        val dm = context.getSystemService(DownloadManager::class.java)
        val running = mutableSetOf<String>()
        dm.query(DownloadManager.Query().setFilterByStatus(DownloadManager.STATUS_PENDING or DownloadManager.STATUS_RUNNING or DownloadManager.STATUS_PAUSED))?.use { c ->
            while (c.moveToNext()) c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))?.let { running += Uri.parse(it).lastPathSegment ?: "" }
        }
        var moved = false
        downloadDir(context).listFiles { f -> f.name.endsWith(".map") && f.name !in running }.orEmpty().forEach {
            if (it.length() > 0 && it.renameTo(File(dir(context), it.name))) moved = true
        }
        if (moved) Tiles.reset()
    }

    /** Vrai si une carte installée couvre ce point. */
    fun covers(context: Context, lat: Double, lon: Double): String? {
        for (m in installed(context)) {
            val ok = runCatching { MapFile(m.file).let { f -> f.boundingBox().contains(LatLong(lat, lon)).also { f.close() } } }.getOrDefault(false)
            if (ok) return m.name
        }
        return null
    }

    /**
     * Rendu des tuiles en arrière-plan (un fil dédié), gardées en mémoire. L'écran de sortie
     * demande les tuiles visibles ; celles qui manquent sont dessinées puis l'écran est rafraîchi.
     */
    object Tiles {
        private var app: Context? = null
        private var thread: HandlerThread? = null
        private var worker: Handler? = null
        private var renderer: DatabaseRenderer? = null
        private var store: MultiMapDataStore? = null
        private var theme: RenderThemeFuture? = null
        private var display: DisplayModel? = null
        @Volatile var available = false
            private set
        @Volatile private var generation = 0
        private val cache = object : LruCache<String, Bitmap>(96) {}
        /** Tuiles visibles au dernier affichage : une tuile qui n'y est plus n'est pas dessinée. */
        @Volatile private var wanted: Set<String> = emptySet()
        /** Dossier des tuiles déjà dessinées, propre au jeu de cartes installé et au thème. */
        @Volatile private var diskDir: File? = null
        private val queued = ConcurrentHashMap.newKeySet<String>()

        val tileSize: Int get() = display?.tileSize ?: 256

        fun init(context: Context) {
            if (app != null) return
            app = context.applicationContext
            AndroidGraphicFactory.createInstance(context.applicationContext as android.app.Application)
            Dem.init(context)
            thread = HandlerThread("spoor-carte").apply { start() }
            worker = Handler(thread!!.looper)
            worker!!.post { open() }
        }

        /** Nouvelle carte installée ou supprimée : on rouvre tout. */
        fun reset() {
            val w = worker ?: return
            generation++
            w.post { close(); cache.evictAll(); queued.clear(); open() }
        }

        private fun open() {
            val ctx = app ?: return
            val files = installed(ctx)
            if (files.isEmpty()) { available = false; roadSlopes = emptyList(); return }
            try {
                val multi = MultiMapDataStore()
                files.forEach { multi.addMapDataStore(MapFile(it.file), false, false) }
                val dm = DisplayModel()
                val tf = RenderThemeFuture(AndroidGraphicFactory.INSTANCE,
                    StreamRenderTheme("", ctx.assets.open("spoor-theme.xml")), dm)
                tf.run()
                store = multi; display = dm; theme = tf
                renderer = DatabaseRenderer(multi, AndroidGraphicFactory.INSTANCE, InMemoryTileCache(4),
                    TileBasedLabelStore(64), true, true, null)
                val sig = (files.joinToString { "${it.name}:${it.file.length()}" } + THEME_VERSION).hashCode().toUInt().toString(16)
                val base = File(ctx.cacheDir, "tuiles")
                base.listFiles()?.filter { it.name != sig }?.forEach { it.deleteRecursively() }
                diskDir = File(base, sig).apply { mkdirs() }
                available = true
                Hub.log("Cartes hors ligne : ${files.joinToString { it.name }}")
            } catch (e: Exception) {
                available = false
                Hub.log("Cartes hors ligne illisibles : ${e.message}")
            }
        }

        private fun close() {
            available = false
            runCatching { theme?.decrementRefCount() }
            runCatching { store?.close() }
            renderer = null; store = null; theme = null
        }

        /** Sur le fil de la carte : tuile lue sur le disque, sinon dessinée (si encore utile ou [force]). */
        private fun load(x: Int, y: Int, z: Int, key: String, force: Boolean): Bitmap? {
            cache.get(key)?.let { return it }
            // Déjà dessinée lors d'un affichage précédent : lue sur le disque, bien plus vite.
            val f = diskDir?.let { File(it, "${z}_${x}_$y.png") }
            if (f != null && f.isFile) {
                android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                })?.let { cache.put(key, it); return it }
            }
            // Plus à l'écran (carte déplacée ou zoomée entre-temps) : inutile de la dessiner.
            if (!force && key !in wanted) return null
            val r = renderer ?: return null
            val job = RendererJob(Tile(x, y, z.toByte(), tileSize), store, theme, display, 1f, false, false)
            val tb = r.executeJob(job) ?: return null
            val bmp = AndroidGraphicFactory.getBitmap(tb).copy(Bitmap.Config.RGB_565, false)
            tb.decrementRefCount()
            cache.put(key, bmp)
            if (f != null) runCatching { f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            return bmp
        }

        /** Tuile dessinée en attendant le résultat (vignettes). Jamais sur le fil principal. */
        private fun getBlocking(x: Int, y: Int, z: Int): Bitmap? {
            val key = "$z/$x/$y"
            cache.get(key)?.let { return it }
            val w = worker ?: return null
            var out: Bitmap? = null
            val latch = java.util.concurrent.CountDownLatch(1)
            w.post { try { out = runCatching { load(x, y, z, key, force = true) }.getOrNull() } finally { latch.countDown() } }
            latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
            return out
        }

        /** Attend que les cartes soient ouvertes ; vrai s'il y en a. Jamais sur le fil principal. */
        fun awaitReady(): Boolean {
            val w = worker ?: return false
            val latch = java.util.concurrent.CountDownLatch(1)
            w.post { latch.countDown() }
            latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
            return available
        }

        /** Identifiant du jeu de cartes installé (pour les vignettes en cache), ou null sans carte. */
        val signature: String? get() = if (available) diskDir?.name else null

        /** Tuile déjà dessinée, ou null (et elle est mise en file). */
        fun get(x: Int, y: Int, z: Int): Bitmap? {
            val key = "$z/$x/$y"
            cache.get(key)?.let { return it }
            if (!available || !queued.add(key)) return null
            val gen = generation
            worker?.post {
                try {
                    if (gen != generation) return@post
                    if (load(x, y, z, key, force = false) != null) Hub.notifyData()
                } catch (e: Exception) {
                    Hub.log("Rendu de carte impossible : ${e.message}")
                } finally {
                    queued.remove(key)
                }
            }
            return null
        }

        /** Tronçon de route proche, coloré selon sa pente (relief hors ligne). */
        class SlopeSeg(val lat1: Double, val lon1: Double, val lat2: Double, val lon2: Double, val color: Int)

        @Volatile var roadSlopes: List<SlopeSeg> = emptyList()
            private set
        private var slopesLat = 0.0
        private var slopesLon = 0.0
        @Volatile private var slopesBusy = false

        /**
         * Pentes des routes et chemins à moins de 400 m : relues quand on s'est déplacé de plus
         * de 80 m. Calcul sur le fil de la carte, à partir des chemins de la carte et du relief.
         */
        fun requestRoadSlopes(lat: Double, lon: Double) {
            if (!available || slopesBusy) return
            if (roadSlopes.isNotEmpty() && Geo.distance(lat, lon, slopesLat, slopesLon) < 80) return
            slopesBusy = true
            worker?.post {
                try {
                    roadSlopes = computeSlopes(lat, lon)
                    slopesLat = lat; slopesLon = lon
                    Hub.notifyData()
                } catch (e: Exception) {
                    Hub.log("Pentes des routes : ${e.message}")
                } finally {
                    slopesBusy = false
                }
            }
        }

        private fun computeSlopes(lat: Double, lon: Double): List<SlopeSeg> {
            val st = store ?: return emptyList()
            if (Dem.elevation(lat, lon) == null) return emptyList()
            val z: Byte = 15
            val n = 1 shl 15
            val tx = ((lon + 180) / 360 * n).toInt()
            val latR = Math.toRadians(lat)
            val ty = ((1 - ln(tan(latR) + 1 / cos(latR)) / PI) / 2 * n).toInt()
            val res = st.readMapData(Tile(tx - 1, ty - 1, z, tileSize), Tile(tx + 1, ty + 1, z, tileSize)) ?: return emptyList()
            val out = ArrayList<SlopeSeg>()
            for (w in res.ways) {
                if (w.tags.none { it.key == "highway" && it.value !in setOf("footway", "steps", "pedestrian") }) continue
                for (line in w.latLongs) {
                    for (i in 0 until line.size - 1) {
                        val a = line[i]; val b = line[i + 1]
                        val len = Geo.distance(a.latitude, a.longitude, b.latitude, b.longitude)
                        val steps = max(1, (len / 40).toInt())
                        for (k in 0 until steps) {
                            val t1 = k.toDouble() / steps; val t2 = (k + 1).toDouble() / steps
                            val la1 = a.latitude + (b.latitude - a.latitude) * t1; val lo1 = a.longitude + (b.longitude - a.longitude) * t1
                            val la2 = a.latitude + (b.latitude - a.latitude) * t2; val lo2 = a.longitude + (b.longitude - a.longitude) * t2
                            if (Geo.distance(lat, lon, la1, lo1) > 400) continue
                            val e1 = Dem.elevation(la1, lo1) ?: continue
                            val e2 = Dem.elevation(la2, lo2) ?: continue
                            val d = len / steps
                            if (d < 15) continue
                            val color = Dem.slopeColor((e2 - e1) / d * 100) ?: continue
                            out += SlopeSeg(la1, lo1, la2, lo2, color)
                        }
                    }
                }
            }
            return out
        }

        /** Boîte englobante d'une carte installée (pour télécharger son relief). */
        fun bounds(entry: MapEntry): DoubleArray? = runCatching {
            MapFile(entry.file).let { f -> f.boundingBox().let { b -> doubleArrayOf(b.minLatitude, b.minLongitude, b.maxLatitude, b.maxLongitude) }.also { f.close() } }
        }.getOrNull()

        private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val srcRect = android.graphics.Rect()
        private val dstRect = android.graphics.RectF()
        /** À changer quand le thème change, pour ne pas reprendre d'anciennes tuiles du disque. */
        private const val THEME_VERSION = "theme-2"

        /**
         * Dessine le fond de carte centré sur (lat, lon), tourné de [headingDeg], à l'échelle
         * [metersPerPx], le point central en (cx, cy). Les tuiles manquantes restent noires.
         */
        fun draw(c: Canvas, lat: Double, lon: Double, headingDeg: Double, metersPerPx: Double, cx: Float, cy: Float, radiusPx: Float, blocking: Boolean = false) {
            if (!available) return
            val t = tileSize
            // Zoom dont la résolution est la plus proche de celle demandée (sans dépasser 18).
            val mAtZ0 = 2 * PI * 6_378_137.0 * cos(Math.toRadians(lat)) / t
            val z = (ln(mAtZ0 / metersPerPx) / ln(2.0)).let { floor(it + 0.5).toInt() }.coerceIn(8, 18)
            val mPerWorldPx = mAtZ0 / 2.0.pow(z)
            val scale = (mPerWorldPx / metersPerPx).toFloat()
            val n = 2.0.pow(z)
            val wx = (lon + 180) / 360 * n * t
            val latR = Math.toRadians(lat)
            val wy = (1 - ln(tan(latR) + 1 / cos(latR)) / PI) / 2 * n * t
            val r = radiusPx / scale
            val x0 = floor((wx - r) / t).toInt(); val x1 = floor((wx + r) / t).toInt()
            val y0 = max(0, floor((wy - r) / t).toInt()); val y1 = min(n.toInt() - 1, floor((wy + r) / t).toInt())
            c.save()
            c.translate(cx, cy)
            c.rotate(-headingDeg.toFloat())
            c.scale(scale, scale)
            c.translate(-wx.toFloat(), -wy.toFloat())
            // Les tuiles du centre d'abord ; en attendant une tuile, on agrandit une tuile
            // moins détaillée déjà prête (image floue plutôt que noire).
            val tiles = ArrayList<IntArray>()
            for (ty in y0..y1) for (tx in x0..x1) tiles += intArrayOf(tx, ty)
            val ctx = wx / t; val cty = wy / t
            tiles.sortBy { (it[0] + 0.5 - ctx).pow(2) + (it[1] + 0.5 - cty).pow(2) }
            if (!blocking) wanted = tiles.map { "$z/${Math.floorMod(it[0], n.toInt())}/${it[1]}" }.toHashSet()
            for ((tx, ty) in tiles.map { it[0] to it[1] }) {
                val bmp = if (blocking) getBlocking(Math.floorMod(tx, n.toInt()), ty, z) else get(Math.floorMod(tx, n.toInt()), ty, z)
                if (bmp != null) { c.drawBitmap(bmp, (tx * t).toFloat(), (ty * t).toFloat(), tilePaint); continue }
                for (up in 1..4) {
                    val pz = z - up
                    if (pz < 0) break
                    val px = Math.floorMod(tx, n.toInt()) shr up; val py = ty shr up
                    val parent = cache.get("$pz/$px/$py") ?: continue
                    val sub = t shr up
                    val sx = (Math.floorMod(tx, n.toInt()) - (px shl up)) * sub
                    val sy = (ty - (py shl up)) * sub
                    srcRect.set(sx, sy, sx + sub, sy + sub)
                    dstRect.set((tx * t).toFloat(), (ty * t).toFloat(), ((tx + 1) * t).toFloat(), ((ty + 1) * t).toFloat())
                    c.drawBitmap(parent, srcRect, dstRect, tilePaint)
                    break
                }
            }
            c.restore()
        }
    }
}
