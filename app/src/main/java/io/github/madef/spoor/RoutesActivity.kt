package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.concurrent.thread

private fun km(m: Double) = String.format(Locale.FRANCE, "%.1f km", m / 1000)

fun routeSummary(e: Routes.Entry) =
    "${km(e.lengthM)}" + (if (e.gainM > 0) " · D+ ${e.gainM.toInt()} m" else "") + " · ${e.turns} virages · ${e.source}"

/** Liste des itinéraires : import d'un GPX, import depuis Strava, choix de l'itinéraire à suivre. */
class RoutesActivity : Activity() {

    private lateinit var routes: Routes
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        routes = Routes(this)
        val root = column()
        root.add(button("Importer un fichier GPX") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK_GPX)
        })
        root.add(button("Depuis mes itinéraires Strava") {
            if (Strava(this).connected) startActivity(Intent(this, StravaRoutesActivity::class.java))
            else {
                Toast.makeText(this, "Connecte d'abord Strava", Toast.LENGTH_LONG).show()
                startActivity(Intent(this, StravaActivity::class.java))
            }
        })
        root.add(text("Komoot n'a pas d'API publique : dans Komoot, exporte le tour en GPX, puis importe le fichier ici.", 13f).apply { alpha = 0.6f })
        status = root.add(text("", 14f)) as TextView
        list = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        setContentView(ScrollView(this).apply { addView(root) })
        handleShared(intent)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShared(intent)
    }

    private fun render() {
        list.removeAllViews()
        val active = routes.activeId
        val entries = routes.list()
        list.add(section("SUR LE TÉLÉPHONE"))
        if (entries.isEmpty()) list.add(text("Aucun itinéraire pour l'instant.", 15f))
        entries.sortedBy { it.name.lowercase() }.forEach { e ->
            list.add(listItem(e.name + if (e.id == active) "  · suivi" else "", routeSummary(e)) {
                startActivity(Intent(this, RouteActivity::class.java).putExtra(RouteActivity.EXTRA_ID, e.id))
            })
        }
        list.add(section("SANS ITINÉRAIRE"))
        list.add(listItem("Sortie libre" + if (active == null) "  · choisi" else "", "Pas de navigation, écran habituel") {
            routes.activeId = null
            if (Navigator.active) Navigator.stop()
            render()
        })
    }

    @Deprecated("API simple suffisante ici")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_GPX && resultCode == RESULT_OK) data?.data?.let { importUri(it) }
    }

    /** Fichier GPX ouvert ou partagé depuis une autre appli (gestionnaire de fichiers, Komoot…). */
    @Suppress("DEPRECATION")
    private fun handleShared(intent: Intent?) {
        val uri = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            else -> null
        } ?: return
        importUri(uri)
    }

    private fun importUri(uri: Uri) {
        status.text = "Import en cours…"
        thread(name = "import-gpx") {
            val result = runCatching {
                val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }?.substringBeforeLast('.') ?: "Itinéraire"
                val text = contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() } ?: error("fichier illisible")
                routes.importGpx(text, name, "GPX")
            }
            main.post {
                result.onSuccess {
                    status.text = "Importé : ${it.name} (${routeSummary(it)})"
                    render()
                    startActivity(Intent(this, RouteActivity::class.java).putExtra(RouteActivity.EXTRA_ID, it.id))
                }
                result.onFailure { status.text = "Import impossible : ${it.message}" }
            }
        }
    }

    companion object {
        private const val PICK_GPX = 7
    }
}

/** Détail d'un itinéraire : aperçu, chiffres, virages détectés, suivre ou simuler. */
class RouteActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var mapStatus: TextView
    private lateinit var mapButton: android.widget.Button
    private lateinit var preview: RoutePreview
    private var loaded: Route? = null
    private var downloading = false

    private fun renderMap(id: String) {
        if (downloading) return
        if (MapData.exists(this, id)) {
            mapStatus.text = "Fond de carte hors ligne : téléchargé (${MapData.sizeKb(this, id)} Ko, couloir de 300 m, © OpenStreetMap)"
            mapButton.text = "Retélécharger le fond de carte"
        } else {
            mapStatus.text = "Fond de carte : pas encore téléchargé (réseau nécessaire une fois, avant la sortie)"
            mapButton.text = "Télécharger le fond de carte"
        }
    }

    private fun downloadMap(id: String) {
        val route = loaded ?: return
        if (downloading) return
        downloading = true
        mapButton.isEnabled = false
        mapStatus.text = "Téléchargement du fond de carte OpenStreetMap… (jusqu'à une ou deux minutes)"
        thread(name = "fond-de-carte") {
            val result = runCatching { MapData.download(this, route) }
            main.post {
                downloading = false
                if (isDestroyed) return@post
                mapButton.isEnabled = true
                renderMap(id)
                result.onSuccess {
                    preview.map = MapData.load(this, id)
                    if (Navigator.route?.id == id) Navigator.map = preview.map
                }
                result.onFailure { mapStatus.text = "Fond de carte impossible à télécharger : ${it.message}" }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        val routes = Routes(this)
        val entry = routes.list().firstOrNull { it.id == id } ?: return finish()
        title = entry.name
        val root = column()
        root.add(text(entry.name, 20f, true))
        preview = RoutePreview(this)
        root.addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(220)))
        root.add(text(routeSummary(entry), 15f))
        mapStatus = root.add(text("", 14f)) as TextView
        mapButton = root.add(button("Télécharger le fond de carte") { downloadMap(id) }) as android.widget.Button

        root.add(primaryButton("Suivre cet itinéraire") {
            routes.activeId = id
            if (Hub.serviceRunning) routes.load(id)?.let { Navigator.start(it, MapData.load(this, id)) }
            Toast.makeText(this, "Itinéraire suivi : ${entry.name}", Toast.LENGTH_SHORT).show()
            finish()
        })
        val actions = row()
        actions.add(button("Simuler") {
            startActivity(Intent(this, RideActivity::class.java).putExtra(RideActivity.EXTRA_SIMULATE, id))
        }, 1f)
        actions.add(button("Sens inverse") {
            routes.addReversed(id)?.let { startActivity(Intent(this, RouteActivity::class.java).putExtra(EXTRA_ID, it.id)) }
        }, 1f)
        actions.add(button("Supprimer") {
            AlertDialog.Builder(this).setTitle("Supprimer « ${entry.name} » ?")
                .setPositiveButton("Supprimer") { _, _ -> routes.delete(id); finish() }
                .setNegativeButton("Annuler", null).show()
        }, 1f)
        root.add(actions)
        root.add(text("Simuler : un cycliste virtuel parcourt le tracé à 25 km/h pour voir les annonces. La sortie ainsi lancée n'est pas envoyée à Strava.", 13f).apply { alpha = 0.6f })

        root.add(section("VIRAGES DÉTECTÉS"))
        val turnsBox = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        turnsBox.add(text("Lecture du tracé…", 14f))
        setContentView(ScrollView(this).apply { addView(root) })

        thread(name = "lecture-itineraire") {
            val route = routes.load(id)
            main.post {
                if (isDestroyed) return@post
                turnsBox.removeAllViews()
                if (route == null) { turnsBox.add(text("Fichier introuvable ou illisible.", 14f)); return@post }
                loaded = route
                preview.map = MapData.load(this, id)
                preview.route = route
                renderMap(id)
                // Juste après un import : fond de carte téléchargé d'office.
                if (!MapData.exists(this, id)) downloadMap(id)
                turnsBox.add(text("Déduits de la forme du tracé (changement de direction de plus de 35°). Pas de noms de rue.", 13f).apply { alpha = 0.6f })
                turnsBox.add(turnRow("0,0 km", "Départ"))
                route.turns.forEach { turnsBox.add(turnRow(String.format(Locale.FRANCE, "%.1f km", it.atM / 1000), it.kind.label)) }
            }
        }
    }

    private fun turnRow(at: String, what: String): View = row().apply {
        setPadding(0, dp(6), 0, dp(6))
        add(TextView(context).apply { text = at; textSize = 14f; alpha = 0.6f; setWidth(dp(80)) })
        add(TextView(context).apply { text = what; textSize = 15f })
    }

    companion object {
        const val EXTRA_ID = "id"
    }
}

/** Aperçu d'un tracé : la forme en orange sur fond noir, départ en point plein, virages en petits points. */
class RoutePreview(context: android.content.Context) : View(context) {
    var route: Route? = null
        set(v) { field = v; invalidate() }
    var map: List<MapWay>? = null
        set(v) { field = v; invalidate() }
    private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = resources.displayMetrics.density }
    private val amber = Color.rgb(0xFF, 0x8A, 0x1F)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = amber; style = Paint.Style.STROKE; strokeWidth = 3 * resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = amber }
    private val turnDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x9A, 0x52, 0x0F) }

    init { setBackgroundColor(Color.BLACK) }

    override fun onDraw(c: Canvas) {
        val r = route ?: return
        if (r.size < 2) return
        val lat0 = r.lat.average(); val lon0 = r.lon.average()
        val xs = DoubleArray(r.size); val ys = DoubleArray(r.size)
        for (i in 0 until r.size) { val (x, y) = Geo.toXY(lat0, lon0, r.lat[i], r.lon[i]); xs[i] = x; ys[i] = y }
        val pad = 16 * resources.displayMetrics.density
        val w = (xs.max() - xs.min()).coerceAtLeast(1.0); val h = (ys.max() - ys.min()).coerceAtLeast(1.0)
        val scale = minOf((width - 2 * pad) / w, (height - 2 * pad) / h)
        val ox = (width - w * scale) / 2 - xs.min() * scale
        val oy = (height + h * scale) / 2 + ys.min() * scale
        fun px(i: Int) = (ox + xs[i] * scale).toFloat()
        fun py(i: Int) = (oy - ys[i] * scale).toFloat()
        map?.let { ways ->
            val kx = 111_320.0 * Math.cos(Math.toRadians(lat0)) / 1e6; val ky = 111_320.0 / 1e6
            val la0 = lat0 * 1e6; val lo0 = lon0 * 1e6
            val p = Path()
            for (w in ways) {
                p.rewind()
                for (i in w.lat.indices) {
                    val x = (ox + (w.lon[i] - lo0) * kx * scale).toFloat(); val y = (oy - (w.lat[i] - la0) * ky * scale).toFloat()
                    if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
                }
                if (w.area) { p.close(); base.style = Paint.Style.FILL } else base.style = Paint.Style.STROKE
                base.color = when (w.kind) {
                    MapKind.FOREST -> NavPainter.MAP_FOREST
                    MapKind.WATER -> NavPainter.MAP_WATER
                    MapKind.MAJOR, MapKind.MEDIUM -> NavPainter.MAP_MEDIUM
                    MapKind.STREAM -> NavPainter.MAP_STREAM
                    else -> NavPainter.MAP_RIDDEN
                }
                c.drawPath(p, base)
            }
        }
        val path = Path().apply { moveTo(px(0), py(0)); for (i in 1 until r.size) lineTo(px(i), py(i)) }
        c.drawPath(path, line)
        val d = resources.displayMetrics.density
        r.turns.forEach { t ->
            val (x, y) = Geo.toXY(lat0, lon0, t.lat, t.lon)
            c.drawCircle((ox + x * scale).toFloat(), (oy - y * scale).toFloat(), 2.5f * d, turnDot)
        }
        c.drawCircle(px(0), py(0), 5 * d, dot)
    }
}

/** Itinéraires Strava : liste, import en un appui. */
class StravaRoutesActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val strava = Strava(this)
        val routes = Routes(this)
        val root = column()
        val status = root.add(text("Chargement de tes itinéraires Strava…", 15f)) as TextView
        val list = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        setContentView(ScrollView(this).apply { addView(root) })

        thread(name = "strava-itineraires") {
            val result = runCatching { strava.listRoutes() }
            main.post {
                if (isDestroyed) return@post
                result.onFailure {
                    status.text = "Lecture impossible : ${it.message}\n\nSi Strava répond 401 ou 403, déconnecte puis reconnecte Strava " +
                        "pour autoriser la lecture des itinéraires."
                }
                result.onSuccess { items ->
                    status.text = if (items.isEmpty()) "Aucun itinéraire dans ton compte Strava." else "${items.size} itinéraire(s). Un appui pour importer."
                    val known = routes.list().map { it.id }.toSet()
                    items.forEach { s ->
                        val id = "strava-${s.id}"
                        val summary = "${km(s.distanceM)} · D+ ${s.gainM.toInt()} m" + if (id in known) " · déjà importé" else ""
                        list.add(listItem(s.name, summary) { importRoute(strava, routes, s, id, status) })
                    }
                }
            }
        }
    }

    private fun importRoute(strava: Strava, routes: Routes, s: Strava.RouteSummary, id: String, status: TextView) {
        status.text = "Import de « ${s.name} »…"
        thread(name = "strava-import") {
            val result = runCatching { routes.importGpx(strava.routeGpx(s.id), s.name, "Strava", id) }
            main.post {
                result.onSuccess {
                    startActivity(Intent(this, RouteActivity::class.java).putExtra(RouteActivity.EXTRA_ID, it.id))
                    finish()
                }
                result.onFailure { status.text = "Import impossible : ${it.message}" }
            }
        }
    }
}
