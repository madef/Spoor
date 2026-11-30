package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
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
        root.add(button("Depuis mes tours Komoot") { startActivity(Intent(this, KomootActivity::class.java)) })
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
    private lateinit var map: TrackMapView
    private lateinit var profile: TrackProfileView
    private lateinit var legendBox: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        val routes = Routes(this)
        val entry = routes.list().firstOrNull { it.id == id } ?: return finish()
        title = entry.name
        val root = column()
        // Carte hors ligne et profil d'altitude, comme dans Mes sorties ; appui = plein écran.
        map = TrackMapView(this, interactive = false).apply {
            setOnClickListener {
                startActivity(Intent(this@RouteActivity, RideMapActivity::class.java)
                    .putExtra(RideMapActivity.EXTRA_NAME, "route:$id").putExtra(RideMapActivity.EXTRA_MODE, TrackMode.SLOPE.name))
            }
        }
        root.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(260)))
        root.add(text("Appui sur la carte : plein écran", 12f).apply { alpha = 0.6f })
        legendBox = root.add(column().apply { setPadding(0, dp(6), 0, 0) }) as LinearLayout
        profile = TrackProfileView(this)
        val pointInfo = text("", 13f).apply { alpha = 0.7f }
        profile.onSelect = { i -> map.selected = i; pointInfo.text = profile.track?.takeIf { i >= 0 }?.describe(i) ?: "" }
        root.addView(profile, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(90)).apply { topMargin = dp(10) })
        root.add(pointInfo)
        root.add(text(routeSummary(entry), 15f))
        mapStatus = root.add(text("", 14f)) as TextView

        root.add(primaryButton("Suivre cet itinéraire") {
            routes.activeId = id
            if (Hub.serviceRunning) routes.load(id)?.let { Navigator.start(it) }
            Toast.makeText(this, "Itinéraire suivi : ${entry.name}", Toast.LENGTH_SHORT).show()
            finish()
        })
        root.add(button("Météo du parcours") {
            startActivity(Intent(this, WeatherActivity::class.java)
                .putExtra(WeatherActivity.EXTRA_KEY, "route:$id").putExtra(WeatherActivity.EXTRA_NAME, entry.name))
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
            val track = route?.let {
                Dem.init(this)
                RideTrack.fromPoints(it.lat, it.lon, it.ele).also { t -> TrackCache.put("route:$id", t) }
            }
            val coloring = track?.coloring(TrackMode.SLOPE)
            main.post {
                if (isDestroyed) return@post
                turnsBox.removeAllViews()
                if (route == null || track == null || coloring == null) { turnsBox.add(text("Fichier introuvable ou illisible.", 14f)); return@post }
                map.track = track; map.coloring = coloring
                profile.track = track; profile.coloring = coloring
                legendBox.addView(trackLegend(coloring, dark = false))
                checkCoverage(route)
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

    /** Indique si une carte hors ligne couvre le départ et l'arrivée. */
    private fun checkCoverage(route: Route) {
        mapStatus.text = "Carte hors ligne : vérification…"
        thread(name = "couverture-carte") {
            val start = OfflineMaps.covers(this, route.lat.first(), route.lon.first())
            val end = OfflineMaps.covers(this, route.lat.last(), route.lon.last())
            main.post {
                if (isDestroyed) return@post
                mapStatus.text = when {
                    start != null && end != null -> "Carte hors ligne : couvert ($start${if (end != start) ", $end" else ""})"
                    start != null || end != null -> "Carte hors ligne : couvert en partie seulement. Ajoute la région voisine dans Accueil → Cartes hors ligne."
                    else -> "Carte hors ligne : aucune carte ne couvre ce tracé. Télécharge sa région dans Accueil → Cartes hors ligne."
                }
            }
        }
    }

    companion object {
        const val EXTRA_ID = "id"
    }
}

/** Itinéraires Strava : liste avec vignettes, appui = aperçu avant import (TourPreviewActivity). */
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
                    status.text = if (items.isEmpty()) "Aucun itinéraire dans ton compte Strava." else "${items.size} itinéraire(s). Un appui pour voir le détail."
                    val known = routes.list().map { it.id }.toSet()
                    val thumbs = mutableListOf<Pair<Strava.RouteSummary, android.widget.ImageView>>()
                    items.forEach { s ->
                        val summary = listOfNotNull(
                            km(s.distanceM), "D+ ${s.gainM.toInt()} m", s.sport.ifEmpty { null },
                            if ("strava-${s.id}" in known) "déjà importé" else null,
                        ).joinToString(" · ")
                        val item = listItem(s.name, summary) {
                            startActivity(Intent(this, TourPreviewActivity::class.java)
                                .putExtra(TourPreviewActivity.EXTRA_ID, s.id).putExtra(TourPreviewActivity.EXTRA_NAME, s.name)
                                .putExtra(TourPreviewActivity.EXTRA_SOURCE, TourPreviewActivity.SOURCE_STRAVA))
                        }
                        val r = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
                        val thumb = android.widget.ImageView(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
                        r.addView(thumb, LinearLayout.LayoutParams(dp(96), dp(72)).apply { setMargins(0, 0, dp(12), 0) })
                        r.add(item, 1f)
                        r.setOnClickListener { item.performClick() }
                        list.add(r)
                        thumbs += s to thumb
                    }
                    // Vignettes à partir du tracé simplifié fourni avec la liste : aucune requête de plus.
                    val w = dp(96); val h = dp(72)
                    thread(name = "strava-vignettes") {
                        for ((s, v) in thumbs) {
                            if (isDestroyed) break
                            if (s.polyline.isEmpty()) continue
                            val key = "strava-${s.id}-${s.polyline.hashCode().toUInt()}"
                            val bmp = runCatching {
                                RideTrack.cachedThumbnail(this, key, w, h) {
                                    Strava.decodePolyline(s.polyline).let { (la, lo) -> if (la.size >= 2) RideTrack.fromPoints(la, lo, null) else null }
                                }
                            }.getOrNull() ?: continue
                            main.post { if (!isDestroyed) v.setImageBitmap(bmp) }
                        }
                    }
                }
            }
        }
    }
}
