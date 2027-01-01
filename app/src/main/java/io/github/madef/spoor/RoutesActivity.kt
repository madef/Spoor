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
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.concurrent.thread

private fun km(m: Double) = String.format(Locale.FRANCE, "%.1f km", m / 1000)

fun routeSummary(e: Routes.Entry) =
    "${km(e.lengthM)}" + (if (e.gainM > 0) " · D+ ${e.gainM.toInt()} m" else "") + " · ${e.turns} virages · ${e.source}"

/**
 * Itinéraires : une seule liste (téléphone, tours prévus Komoot, itinéraires Strava, sans doublon),
 * filtres par source et favoris, recherche et distance ; import d'un GPX ; choix de la sortie libre.
 */
class RoutesActivity : Activity() {

    private lateinit var routes: Routes
    private lateinit var list: LinearLayout
    private lateinit var chips: LinearLayout
    private lateinit var status: TextView
    private lateinit var sortLabel: TextView
    private val main = Handler(Looper.getMainLooper())
    private var entries: List<RemoteRoutes.Entry> = emptyList()
    private var filter = ListFilter()
    private var source = "Tous"
    private var shown = PAGE
    private var syncing = false
    private var syncErrors: List<String> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        routes = Routes(this)
        val root = column()
        val top = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        top.add(text("Tes itinéraires du téléphone, de Komoot et de Strava, sans doublon.", 14f).apply { alpha = 0.7f }, 1f)
        top.add(choiceButton("+ GPX", false) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK_GPX)
        })
        root.add(top)
        chips = root.add(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }) as LinearLayout
        root.add(filterBar("Rechercher un nom, un lieu") { filter = it; shown = PAGE; render() })
        sortLabel = root.add(text("", 15f).apply {
            setTextColor(SPOOR_ORANGE)
            setPadding(0, dp(4), 0, dp(10))
            setOnClickListener { chooseSort() }
        }) as TextView
        updateSortLabel()
        status = root.add(text("", 14f)) as TextView
        list = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        setContentView(ScrollView(this).apply { addView(root) })
        handleShared(intent)
    }

    override fun onResume() {
        super.onResume()
        load(force = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShared(intent)
    }

    /** Affiche tout de suite la liste gardée, puis relit Komoot et Strava. */
    private fun load(force: Boolean) {
        thread(name = "itineraires") {
            val first = runCatching { RemoteRoutes.merged(this) }.getOrDefault(emptyList())
            val connected = Komoot(this).connected || Strava(this).connected
            main.post { if (!isDestroyed) { entries = first; syncing = connected; render() } }
            if (!connected) return@thread
            val errors = mutableListOf<String>()
            runCatching { RemoteRoutes.sync(this, force, errors) }.onFailure { errors += it.message ?: "erreur" }
            val again = runCatching { RemoteRoutes.merged(this) }.getOrNull()
            main.post {
                if (isDestroyed) return@post
                syncing = false; syncErrors = errors
                if (again != null) entries = again
                render()
            }
        }
    }

    private fun updateSortLabel() { sortLabel.text = "Trier : ${RemoteRoutes.sort(this).label} ▾" }

    /** Choix du tri, gardé d'une ouverture à l'autre ; les favoris restent en tête. */
    private fun chooseSort() {
        val all = RemoteRoutes.Sort.values()
        val current = RemoteRoutes.sort(this)
        AlertDialog.Builder(this)
            .setTitle("Trier les itinéraires")
            .setSingleChoiceItems(all.map { it.label }.toTypedArray(), all.indexOf(current)) { d, i ->
                RemoteRoutes.setSort(this, all[i])
                entries = RemoteRoutes.sorted(entries, all[i])
                shown = PAGE
                updateSortLabel()
                render()
                d.dismiss()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun renderChips() {
        chips.removeAllViews()
        val komootOn = Komoot(this).connected
        val stravaOn = Strava(this).connected
        val choices = listOfNotNull("Tous", "Favoris", RemoteRoutes.PHONE, if (komootOn) "Komoot" else null, if (stravaOn) "Strava" else null)
        if (source !in choices) source = "Tous"
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (c in choices) bar.addView(choiceButton(if (c == "Favoris") "★ Favoris" else c, c == source) { source = c; shown = PAGE; render() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, dp(6), 0) })
        chips.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bar) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private var visible: List<RemoteRoutes.Entry> = emptyList()
    private lateinit var rows: LinearLayout
    private lateinit var more: android.widget.Button

    private fun render() {
        renderChips()
        list.removeAllViews()
        val active = routes.activeId
        visible = entries.filter { e ->
            when (source) {
                "Tous" -> true
                "Favoris" -> e.favorite
                else -> source in e.sources
            } && filter.matches(e.distanceM, listOf(e.name, e.sport, Komoot.sportLabel(e.sport)) + e.sources)
        }
        val title = listOf(if (source == "Tous") "ITINÉRAIRES" else source.uppercase(Locale.FRANCE), filter.label().ifEmpty { null })
            .filterNotNull().joinToString(" · ")
        list.add(section("$title · ${visible.size}" + if (visible.size != entries.size) " SUR ${entries.size}" else ""))
        if (syncing) list.add(text("Lecture de Komoot et Strava…", 13f).apply { alpha = 0.6f })
        for (e in syncErrors) list.add(text(e, 13f).apply { setTextColor(SPOOR_ORANGE) })
        if (!Komoot(this).connected) list.add(link("Connecter Komoot") { startActivity(Intent(this, KomootActivity::class.java)) })
        if (!Strava(this).connected) list.add(link("Connecter Strava") { startActivity(Intent(this, StravaActivity::class.java)) })
        if (!syncing && (Komoot(this).connected || Strava(this).connected)) list.add(link("Actualiser Komoot et Strava") { syncErrors = emptyList(); load(force = true) })
        if (visible.isEmpty()) list.add(text(if (entries.isEmpty()) "Aucun itinéraire pour l'instant." else "Aucun itinéraire ne correspond.", 15f).apply { alpha = 0.7f })
        rows = column().apply { setPadding(0, 0, 0, 0) }
        list.add(rows)
        more = button("") { addRows(shown, minOf(visible.size, shown + PAGE)); shown = minOf(visible.size, shown + PAGE); updateMore() }
        list.add(more)
        addRows(0, minOf(visible.size, shown), active)
        updateMore()

    }

    private fun link(label: String, onClick: () -> Unit) = text(label, 14f).apply {
        setTextColor(SPOOR_ORANGE)
        setPadding(0, dp(6), 0, dp(6))
        setOnClickListener { onClick() }
    }

    private fun updateMore() {
        val left = visible.size - shown
        more.visibility = if (left > 0) View.VISIBLE else View.GONE
        more.text = "Afficher ${minOf(left, PAGE)} de plus ($left restants)"
    }

    private fun addRows(from: Int, to: Int, active: String? = routes.activeId) {
        val thumbs = mutableListOf<Pair<RemoteRoutes.Entry, android.widget.ImageView>>()
        for (e in visible.subList(from, to)) {
            val summary = listOfNotNull(
                km(e.distanceM),
                if (e.gainM > 0) "${e.gainM.toInt()} m D+" else null,
                if (e.durationS > 0) "≈ " + Fmt.duration(e.durationS) else null,
                e.turns?.let { "$it virages" },
            ).joinToString(" · ")
            val name = (if (e.favorite) "★ " else "") + e.name + if (e.localId != null && e.localId == active) "  · suivi" else ""
            val item = listItem(name, summary) { open(e) }
            item.addView(TextView(this).apply {
                text = (e.sources + listOfNotNull(Komoot.sportLabel(e.sport).ifEmpty { null }, e.date.takeIf { it.length == 10 }?.let { "${it.substring(8, 10)}/${it.substring(5, 7)}/${it.substring(0, 4)}" })).joinToString(" · ")
                textSize = 12f
                setTextColor(SPOOR_ORANGE)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val r = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            val thumb = android.widget.ImageView(this).apply { setBackgroundColor(Color.BLACK) }
            r.addView(thumb, LinearLayout.LayoutParams(dp(96), dp(72)).apply { setMargins(0, 0, dp(12), 0) })
            r.add(item, 1f)
            r.setOnClickListener { item.performClick() }
            val fav = View.OnLongClickListener {
                val now = RemoteRoutes.toggleFavorite(this, e.key)
                Toast.makeText(this, if (now) "Ajouté aux favoris" else "Retiré des favoris", Toast.LENGTH_SHORT).show()
                load(force = false)
                true
            }
            r.setOnLongClickListener(fav); item.setOnLongClickListener(fav)
            rows.add(r)
            thumbs += e to thumb
        }
        val w = dp(96); val h = dp(72)
        thread(name = "vignettes-itineraires") {
            for ((e, v) in thumbs) {
                if (isDestroyed) break
                val bmp = runCatching { thumbnail(e, w, h) }.getOrNull() ?: continue
                main.post { if (!isDestroyed) v.setImageBitmap(bmp) }
            }
        }
    }

    /** Vignette : tracé du téléphone, sinon polyline Strava, sinon tracé Komoot (demandé une fois). */
    private fun thumbnail(e: RemoteRoutes.Entry, w: Int, h: Int): android.graphics.Bitmap? {
        e.localId?.let { id ->
            return RideTrack.cachedThumbnail(this, "route-$id-${e.distanceM.toInt()}", w, h) {
                routes.load(id)?.let { RideTrack.fromPoints(it.lat, it.lon, it.ele) }
            }
        }
        e.stravaId?.let { id ->
            if (e.polyline.isEmpty()) return null
            return RideTrack.cachedThumbnail(this, "strava-$id-${e.polyline.hashCode().toUInt()}", w, h) {
                Strava.decodePolyline(e.polyline).let { (la, lo) -> if (la.size >= 2) RideTrack.fromPoints(la, lo, null) else null }
            }
        }
        e.komootId?.let { id ->
            val k = Komoot(this)
            val t = Komoot.TourSummary(id, e.name, e.distanceM, e.gainM, e.sport, e.date, e.changedAt)
            return RideTrack.cachedThumbnail(this, "komoot-$id-${e.changedAt.filter { it.isLetterOrDigit() }}", w, h) {
                GpxReader.parse(k.gpxFor(t)).let { RideTrack.fromPoints(it.lat, it.lon, it.ele) }
            }
        }
        return null
    }

    private fun open(e: RemoteRoutes.Entry) {
        when {
            e.localId != null -> startActivity(Intent(this, RouteActivity::class.java).putExtra(RouteActivity.EXTRA_ID, e.localId))
            e.komootId != null -> startActivity(Intent(this, TourPreviewActivity::class.java)
                .putExtra(TourPreviewActivity.EXTRA_ID, e.komootId).putExtra(TourPreviewActivity.EXTRA_NAME, e.name))
            e.stravaId != null -> startActivity(Intent(this, TourPreviewActivity::class.java)
                .putExtra(TourPreviewActivity.EXTRA_ID, e.stravaId).putExtra(TourPreviewActivity.EXTRA_NAME, e.name)
                .putExtra(TourPreviewActivity.EXTRA_SOURCE, TourPreviewActivity.SOURCE_STRAVA))
        }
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
                    load(force = false)
                    startActivity(Intent(this, RouteActivity::class.java).putExtra(RouteActivity.EXTRA_ID, it.id))
                }
                result.onFailure { status.text = "Import impossible : ${it.message}" }
            }
        }
    }

    companion object {
        private const val PICK_GPX = 7
        private const val PAGE = 30
    }
}

/** Détail d'un itinéraire : aperçu, chiffres, virages détectés, suivre ou simuler. */
class RouteActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var mapStatus: TextView
    private lateinit var initialStatus: TextView
    private lateinit var map: TrackMapView
    private lateinit var profile: TrackProfileView
    private lateinit var legendBox: LinearLayout
    private lateinit var statsBox: LinearLayout
    private lateinit var turnsBox: LinearLayout
    private lateinit var pointInfo: TextView
    private lateinit var routeId: String
    private lateinit var routeStore: Routes
    private lateinit var routeEntry: Routes.Entry
    @Volatile private var route: Route? = null
    @Volatile private var track: RideTrack? = null
    @Volatile private var mode = TrackMode.SLOPE
    @Volatile private var surfaceLoading = false
    @Volatile private var surfaceAttempted = false
    @Volatile private var surfaceError: String? = null
    @Volatile private var surfaceProgress: SurfaceProgress? = null
    @Volatile private var surfaceRequest = 0
    @Volatile private var destroyed = false
    private var rendered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        routeId = id
        routeStore = Routes(this)
        val routes = routeStore
        val entry = routes.list().firstOrNull { it.id == id } ?: return finish()
        routeEntry = entry
        title = entry.name
        val root = column()
        initialStatus = root.add(text("Lecture du tracé et du revêtement…", 14f)) as TextView
        // Carte hors ligne et profil d'altitude, comme dans Mes sorties ; le bouton ouvre le plein écran.
        map = TrackMapView(this, interactive = true)
        root.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(260)))
        legendBox = root.add(column().apply { setPadding(0, dp(6), 0, 0) }) as LinearLayout
        root.add(button("Plein écran") { openFullScreen() })
        profile = TrackProfileView(this)
        pointInfo = text("", 13f).apply { alpha = 0.7f }
        profile.onSelect = { i ->
            map.selected = i
            profile.selected = i
            pointInfo.text = track?.takeIf { i >= 0 }?.describe(i, mode) ?: ""
        }
        map.onSelect = { i ->
            if (i >= 0) {
                profile.selected = i
                pointInfo.text = track?.describe(i, mode) ?: ""
            }
        }
        root.addView(profile, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(90)).apply { topMargin = dp(10) })
        root.add(pointInfo)
        statsBox = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        mapStatus = root.add(text("", 14f)) as TextView

        root.add(primaryButton("Suivre cet itinéraire") {
            routes.activeId = id
            if (Hub.serviceRunning) routes.load(id)?.let { Navigator.start(it) }
            Toast.makeText(this, "Itinéraire suivi : ${entry.name}", Toast.LENGTH_SHORT).show()
            finish()
        })
        val favKey = id
        root.add(button(if (RemoteRoutes.isFavorite(this, favKey)) "★ Retirer des favoris" else "☆ Ajouter aux favoris") {}.apply {
            setOnClickListener {
                val now = RemoteRoutes.toggleFavorite(this@RouteActivity, favKey)
                text = if (now) "★ Retirer des favoris" else "☆ Ajouter aux favoris"
            }
        })
        root.add(button("Ouvrir dans l'atelier GPX") {
            startActivity(Intent(this, GpxWorkshopActivity::class.java).putExtra(GpxWorkshopActivity.EXTRA_ROUTE_ID, id))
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

        turnsBox = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        turnsBox.add(text("Lecture du tracé…", 14f))
        setContentView(ScrollView(this).apply { addView(root) })

        thread(name = "lecture-itineraire") {
            // Capture ciblée sur la construction du Route : un ancien masque incohérent ne doit pas
            // tuer ce fil. Les erreurs inattendues restent relancées.
            val loaded = SurfacePreparation.attempt { routes.load(id) }
            loaded.exceptionOrNull()?.let(::showSurfacePreparationError)
            val loadedRoute = loaded.getOrNull()
            route = loadedRoute
            // Construire le tracé une seule fois ; seule l'attache du revêtement est capturée.
            // Si elle est invalide, le GPX reste affichable sans le mode Revêtement.
            val loadedTrack = loadedRoute?.let {
                Dem.init(this)
                RideTrack.fromPoints(it.lat, it.lon, it.ele)
            }
            val prepared = if (loadedRoute != null && loadedTrack != null) SurfacePreparation.attempt {
                loadedTrack.withSurfaces(loadedRoute.surfaces, loadedRoute.surfaceProvider,
                    loadedRoute.surfaceKnown, loadedRoute.surfaceComplete)
                TrackCache.put("route:$id", loadedTrack)
            } else Result.success(Unit)
            prepared.exceptionOrNull()?.let(::showSurfacePreparationError)
            track = loadedTrack
            if (loadedTrack?.has(TrackMode.SURFACE) == true) mode = TrackMode.SURFACE
            // Une seule reprise automatique à l'ouverture ; une section complète n'est jamais redemandée.
            val initialFetch = if (loadedRoute != null && loadedTrack != null && loaded.isSuccess && prepared.isSuccess &&
                loadedRoute.surfaceProvider != SurfaceProviders.KOMOOT &&
                !loadedRoute.hasCompleteSurfaces()) {
                SurfacePreparation.attempt {
                    prepareSurfaceRequest(loadedRoute, loadedTrack, automatic = true)
                }.also { result ->
                    result.exceptionOrNull()?.let(::showSurfacePreparationError)
                }.getOrNull()
            } else null
            main.post {
                if (destroyed || isDestroyed) return@post
                if (initialFetch != null) initialStatus.text = "Chargement du revêtement OpenStreetMap…"
                if (loadedRoute == null || loadedTrack == null) {
                    initialStatus.text = if (loaded.isSuccess) "Fichier introuvable ou illisible."
                    else SurfacePreparation.UNAVAILABLE_MESSAGE
                    turnsBox.removeAllViews()
                    return@post
                }
                // Ne pas remplacer un track déjà enrichi par une réponse Overpass antérieure.
                if (track === loadedTrack) renderRoute()
            }
            if (initialFetch != null) runSurfaceRequest(initialFetch)
        }
    }

    /** Initialisation idempotente : le post initial et un résultat réseau rapide peuvent l'appeler. */
    private fun renderRoute() {
        val currentRoute = route ?: return
        val currentTrack = track ?: return
        if (rendered) {
            applyMode()
            statsBox.removeAllViews()
            showStats(statsBox, routeEntry, currentRoute)
            return
        }
        rendered = true
        initialStatus.visibility = android.view.View.GONE
        turnsBox.removeAllViews()
        map.track = currentTrack
        profile.track = currentTrack
        applyMode()
        checkCoverage(currentRoute)
        statsBox.removeAllViews()
        showStats(statsBox, routeEntry, currentRoute)
        val n = currentRoute.turns.count { it.kind != TurnKind.ARRIVE }
        turnsBox.add(button("Virages détectés ($n) ›") {
            startActivity(Intent(this, TurnsActivity::class.java).putExtra(EXTRA_ID, routeId))
        })
    }

    override fun onDestroy() {
        destroyed = true
        surfaceRequest++ // Les réponses d'un fil terminé ne doivent plus mettre à jour l'activité.
        super.onDestroy()
    }

    private fun applyMode() {
        val t = track ?: return
        if (mode == TrackMode.SURFACE && !t.has(TrackMode.SURFACE)) mode = TrackMode.SLOPE
        val coloring = t.coloring(mode)
        map.coloring = coloring
        profile.coloring = coloring
        legendBox.removeAllViews()
        legendBox.addView(trackModeChips(t, mode, dark = false, route = true, surfaceLoading = surfaceLoading) {
            mode = it
            applyMode()
        })
        val legend = if (mode == TrackMode.SURFACE) surfaceLegend(t, dark = false) else trackLegend(coloring, dark = false)
        legendBox.addView(legend)
        renderSurfaceStatus()
        pointInfo.text = ""
    }

    private fun renderSurfaceStatus() {
        val progress = surfaceProgress
        if (surfaceLoading || progress != null || surfaceError != null) {
            if (progress != null) {
                legendBox.addView(text(
                    if (surfaceLoading) SurfaceProgressText.section(progress)
                    else SurfaceProgressText.retained(progress), 13f))
                legendBox.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    this.progress = progress.percent
                    isIndeterminate = false
                    contentDescription = "Revêtement chargé à ${progress.percent} %"
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)).apply {
                    topMargin = dp(4); bottomMargin = dp(4)
                })
            } else if (surfaceLoading) {
                legendBox.addView(text("Chargement du revêtement OpenStreetMap…", 13f))
            }
            surfaceError?.let { legendBox.addView(text("Revêtement partiel : $it", 13f)) }
        }
        if (surfaceError != null && !surfaceLoading && route?.lengthM?.let {
                it <= OverpassQuery.MAX_TOTAL_ROUTE_M
            } == true) {
            val partial = track?.hasKnownSurfaces() == true
            legendBox.addView(button(SurfaceProgressText.retryButton(partial)) {
                fetchSurfaces(automatic = false)
            })
        }
    }

    private data class SurfaceRequest(
        val id: Int,
        val route: Route,
        val track: RideTrack,
        val lat: DoubleArray,
        val lon: DoubleArray,
        val cum: DoubleArray,
        val fingerprint: SurfaceFingerprint,
        val sections: List<OsmSurfaceSections.Section>,
        val allSections: List<OsmSurfaceSections.Section>,
        val totalSections: Int,
        val initiallyDone: Int,
    )

    /** Réserve une génération et calcule UNIQUEMENT les sections dont le masque est incomplet. */
    @Synchronized
    private fun prepareSurfaceRequest(currentRoute: Route, currentTrack: RideTrack, automatic: Boolean): SurfaceRequest? {
        if (destroyed || surfaceLoading || currentTrack.hasCompleteSurfaces() ||
            SurfaceProviders.normalize(currentTrack.surfaceProvider) == SurfaceProviders.KOMOOT) return null
        if (automatic && surfaceAttempted) return null
        surfaceAttempted = true
        if (currentRoute.lengthM > OverpassQuery.MAX_TOTAL_ROUTE_M) {
            surfaceError = "itinéraire de ${km(currentRoute.lengthM)} ; maximum ${km(OverpassQuery.MAX_TOTAL_ROUTE_M)} par chargement."
            return null
        }
        val fingerprint = currentRoute.gpxFingerprint ?: return null
        val known = currentTrack.surfaceKnown.toList().takeIf { it.size == currentTrack.size }
            ?: List(currentTrack.size) { false }
        val all = OsmSurfaceSections.all(currentTrack.lat, currentTrack.lon, currentTrack.cum)
        val missing = OsmSurfaceSections.missing(all, known, currentTrack.surfaceComplete)
        if (missing.isEmpty()) {
            surfaceError = null
            surfaceProgress = null
            return null
        }
        val done = OsmSurfaceSections.loadedCount(all, known)
        surfaceLoading = true
        surfaceError = null
        surfaceProgress = SurfaceProgress(done, all.size, done > 0)
        val request = ++surfaceRequest
        return SurfaceRequest(request, currentRoute, currentTrack,
            currentTrack.lat.copyOf(), currentTrack.lon.copyOf(), currentTrack.cum.copyOf(), fingerprint,
            missing, all, all.size, done)
    }

    private fun showSurfacePreparationError(error: Throwable, requestId: Int? = null) {
        val message = SurfacePreparation.message(error) ?: return
        if (requestId != null && requestId == surfaceRequest) surfaceRequest++ // Seule la requête en échec est invalidée.
        surfaceLoading = false
        surfaceError = message
        main.post {
            if (!destroyed && !isDestroyed) {
                initialStatus.text = SurfacePreparation.UNAVAILABLE_MESSAGE
                renderRoute()
            }
        }
    }

    private fun fetchSurfaces(automatic: Boolean) {
        val currentRoute = route ?: return
        val currentTrack = track ?: return
        val prepared = SurfacePreparation.attempt {
            prepareSurfaceRequest(currentRoute, currentTrack, automatic)
        }
        prepared.exceptionOrNull()?.let(::showSurfacePreparationError)
        val request = prepared.getOrNull() ?: run {
            if (!surfaceLoading) applyMode()
            return
        }
        applyMode()
        thread(name = "revetement-overpass") { runSurfaceRequest(request) }
    }

    /** Exécuté hors du fil principal : réseau, fusion et écriture d'UNE section à la fois. */
    private fun runSurfaceRequest(request: SurfaceRequest) {
        var failure: Throwable? = null
        var cancelled = false
        try {
            OsmSurfaces().fetchSections(request.lat, request.lon, request.sections,
                shouldContinue = {
                    val active = !destroyed && !isDestroyed && request.id == surfaceRequest && track === request.track
                    if (!active) cancelled = true
                    active
                }, onProgress = { section, done ->
                    main.post {
                        if (destroyed || isDestroyed || request.id != surfaceRequest || track !== request.track) return@post
                        surfaceProgress = SurfaceProgress(request.initiallyDone + done, request.totalSections,
                            partial = true, currentSection = section.number)
                        renderRoute()
                    }
                }) { result ->
                // Cette fusion relit le fichier sous son verrou : les écritures successives ne se perdent pas.
                val refreshed = routeStore.mergeSurfaces(routeId, result.section, result.values,
                    result.queryFrom, request.fingerprint, SurfaceProviders.OPEN_STREET_MAP,
                    routeEntry.name, routeEntry.source)
                    ?: throw OsmSurfacesException(
                        "section non sauvegardée : itinéraire remplacé ou données Komoot prioritaires ; rechargez-le.",
                        kind = OsmSurfacesException.Kind.LOCAL)
                main.post {
                    if (destroyed || isDestroyed || request.id != surfaceRequest || track !== request.track) return@post
                    // Le Route relu est dans le même sens que la requête, y compris pour « -inv ».
                    if (!refreshed.coordinates.matches(SurfaceCoordinates(request.lat, request.lon))) return@post
                    route = refreshed
                    val attached = SurfacePreparation.attempt {
                        request.track.withSurfaces(refreshed.surfaces, refreshed.surfaceProvider,
                            refreshed.surfaceKnown, refreshed.surfaceComplete)
                        TrackCache.putSurfaces("route:$routeId", request.track, refreshed.surfaces,
                            refreshed.surfaceProvider, refreshed.surfaceKnown, refreshed.surfaceComplete)
                    }
                    if (attached.isFailure) {
                        showSurfacePreparationError(attached.exceptionOrNull()!!, request.id)
                        return@post
                    }
                    val done = OsmSurfaceSections.loadedCount(request.allSections,
                        refreshed.surfaceKnown.toList())
                    surfaceProgress = SurfaceProgress(done, request.totalSections,
                        done < request.totalSections, currentSection = result.section.number.takeIf {
                            done < request.totalSections
                        })
                    if (refreshed.hasKnownSurfaces()) mode = TrackMode.SURFACE
                    renderRoute()
                }
            }
        } catch (error: Throwable) {
            failure = error
        }
        if (destroyed || isDestroyed || cancelled) return
        main.post {
            if (destroyed || isDestroyed || request.id != surfaceRequest || track !== request.track) return@post
            surfaceLoading = false
            val current = track
            val hasPartial = current?.hasKnownSurfaces() == true && current.hasCompleteSurfaces() != true
            if (failure != null) {
                surfaceError = SurfacePreparation.userMessage(failure)
                // Conserver les sections précédentes ; SLOPE seulement sans aucune donnée connue.
                mode = if (current?.hasKnownSurfaces() == true) TrackMode.SURFACE else TrackMode.SLOPE
            } else if (current?.hasCompleteSurfaces() == true) {
                surfaceError = null
                surfaceProgress = SurfaceProgress(request.totalSections, request.totalSections, false)
                mode = TrackMode.SURFACE
            } else if (hasPartial) {
                surfaceError = "chargement interrompu ; les sections déjà chargées sont conservées."
                mode = TrackMode.SURFACE
            }
            renderRoute()
        }
    }

    private fun openFullScreen() {
        val t = track ?: return
        SurfacePreparation.attempt {
            TrackCache.put("route:$routeId", t)
        }.exceptionOrNull()?.let(::showSurfacePreparationError)
        startActivity(Intent(this, RideMapActivity::class.java)
            .putExtra(RideMapActivity.EXTRA_NAME, "route:$routeId")
            .putExtra(RideMapActivity.EXTRA_MODE, mode.name))
    }

    /** Gros chiffres (comme pour les sorties), parcours et revêtement sauvegardé. */
    private fun showStats(box: LinearLayout, entry: Routes.Entry, route: Route) {
        val st = RouteStats.of(route)
        val speed = Settings(this).weatherSpeedKmh.coerceAtLeast(5)
        box.add(section(listOf(entry.source.uppercase(Locale.FRANCE), if (entry.reversed) "SENS INVERSE" else null).filterNotNull().joinToString(" · ")))
        val r1 = row()
        r1.add(big(km(route.lengthM), "distance"), 1f)
        r1.add(big("≈ " + Fmt.duration((route.lengthM / 1000 / speed * 3600).toLong()), "durée à $speed km/h"), 1f)
        box.add(r1)
        val r2 = row()
        r2.add(big("${route.gainM.toInt()} m", "dénivelé +"), 1f)
        r2.add(big("${st.lossM.toInt()} m", "dénivelé −"), 1f)
        box.add(r2)
        box.add(section("PARCOURS"))
        if (st.minEle != null && st.maxEle != null) line(box, "Altitude min · max", "${st.minEle.toInt()} m · ${st.maxEle.toInt()} m")
        if (st.maxGrade > 0) line(box, "Pente max (sur 100 m)", "${Math.round(st.maxGrade)} %")
        if (st.climbs > 0) line(box, "Montées de 3 % et plus", "${st.climbs} · ${km(st.climbM)}")
        line(box, "Virages annoncés", "${entry.turns}")
        line(box, "Boucle", if (st.endGapM < 300) "oui" else "non (arrivée à ${km(st.endGapM)} du départ)")
        // La légende du revêtement reste près de la carte, dans legendBox, sans doublon ici.
    }

    private fun big(value: String, label: String): LinearLayout = column().apply {
        setPadding(0, 0, 0, 0)
        add(TextView(context).apply {
            text = value
            textSize = 30f
            typeface = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD)
        })
        add(text(label, 13f).apply { alpha = 0.7f })
    }

    private fun line(box: LinearLayout, label: String, value: String) {
        val r = row()
        r.add(text(label, 15f), 1f)
        r.add(text(value, 15f))
        box.add(r)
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

/**
 * Virages d'un itinéraire : carte (un appui sur un virage la centre dessus), bilan (gauche/droite,
 * serrés, espacement, plus longue portion sans virage) et liste détaillée.
 */
class TurnsActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(RouteActivity.EXTRA_ID) ?: return finish()
        val root = column()
        val scroll = ScrollView(this).apply { addView(root) }
        val map = TrackMapView(this, interactive = true)
        root.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(300)))
        val info = root.add(text("Lecture du tracé…", 14f)) as TextView
        val box = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        setContentView(scroll)
        thread(name = "virages") {
            val route = Routes(this).load(id)
            val track = route?.let { Dem.init(this); RideTrack.fromPoints(it.lat, it.lon, it.ele) }
            val coloring = track?.coloring(TrackMode.SLOPE)
            main.post {
                if (isDestroyed) return@post
                if (route == null || track == null) { info.text = "Fichier introuvable ou illisible."; return@post }
                title = "Virages · ${route.name}"
                map.track = track; map.coloring = coloring
                val turns = route.turns.filter { it.kind != TurnKind.ARRIVE }
                // Indice du point du tracé le plus proche de chaque virage (même points que la carte).
                fun indexAt(m: Double): Int {
                    var lo = 0; var hi = route.size - 1
                    while (lo < hi) { val mid = (lo + hi) / 2; if (route.cum[mid] < m) lo = mid + 1 else hi = mid }
                    return lo
                }
                map.labels = turns.mapIndexed { k, t -> indexAt(t.atM) to "${k + 1}" }
                info.text = "Déduits de la forme du tracé (changement de direction de plus de 35° sur 20 m). Pas de noms de rue. " +
                    "Un appui sur un virage centre la carte dessus."
                box.add(section("BILAN"))
                val left = turns.count { it.delta < 0 }
                fun line(label: String, value: String) { val r = row(); r.add(text(label, 15f), 1f); r.add(text(value, 15f)); box.add(r) }
                line("Virages", "${turns.size} · $left à gauche · ${turns.size - left} à droite")
                line("Serrés et demi-tours", "${turns.count { it.kind == TurnKind.SHARP_LEFT || it.kind == TurnKind.SHARP_RIGHT || it.kind == TurnKind.U_TURN }}")
                line("Légers", "${turns.count { it.kind == TurnKind.SLIGHT_LEFT || it.kind == TurnKind.SLIGHT_RIGHT }}")
                if (turns.isNotEmpty()) line("Un virage tous les", km(route.lengthM / turns.size).replace(" km", "") + " km en moyenne")
                // Plus longue portion sans virage.
                val marks = listOf(0.0) + turns.map { it.atM } + route.lengthM
                var best = 0; for (k in 1 until marks.size) if (marks[k] - marks[k - 1] > marks[best + 1] - marks[best]) best = k - 1
                if (marks.size > 1) line("Plus longue portion sans virage", "${km(marks[best + 1] - marks[best])} (km ${Fmt.dec(marks[best] / 1000)} à ${Fmt.dec(marks[best + 1] / 1000)})")
                line("Enchaînés (moins de 100 m)", "${turns.zipWithNext().count { (a, b) -> b.atM - a.atM < 100 }}")

                box.add(section("LISTE"))
                turns.forEachIndexed { k, t ->
                    val prev = if (k == 0) 0.0 else turns[k - 1].atM
                    val next = turns.getOrNull(k + 1)
                    val grade = route.gradeAt(t.atM)
                    val i = indexAt(t.atM)
                    val alt = route.ele?.getOrNull(i)
                    val details = listOfNotNull(
                        if (k == 0) "${Math.round(t.atM)} m après le départ" else "${Math.round(t.atM - prev)} m après le précédent",
                        if (Math.abs(grade) >= 1) "pente ${Math.round(grade)} %" else "à plat",
                        alt?.let { "alt. ${it.toInt()} m" },
                        if (next != null && next.atM - t.atM < 100) "enchaîné avec le suivant" else null,
                    ).joinToString(" · ")
                    val item = listItem("${k + 1}. km ${Fmt.dec(t.atM / 1000)} · ${t.kind.label} · ${Math.round(Math.abs(t.delta))}°", details) {
                        map.focus(i, 1.2)
                        scroll.smoothScrollTo(0, 0)
                    }
                    box.add(item)
                }
                val arrive = route.turns.lastOrNull { it.kind == TurnKind.ARRIVE }
                if (arrive != null) box.add(listItem("Arrivée · km ${Fmt.dec(arrive.atM / 1000)}", null) {
                    map.focus(route.size - 1, 1.2); scroll.smoothScrollTo(0, 0)
                })
            }
        }
    }
}

/** Chiffres d'un tracé : D−, altitudes extrêmes, pente max sur 100 m, montées, écart arrivée-départ. */
class RouteStats(val lossM: Double, val minEle: Double?, val maxEle: Double?, val maxGrade: Double, val climbs: Int, val climbM: Double, val endGapM: Double) {
    companion object {
        fun of(r: Route): RouteStats {
            val e = r.ele
            var loss = 0.0
            var minE: Double? = null; var maxE: Double? = null
            if (e != null && e.isNotEmpty()) {
                var ref = e[0]
                for (v in e) {
                    if (v < ref - 3) { loss += ref - v; ref = v } else if (v > ref + 3) ref = v
                    minE = minOf(minE ?: v, v); maxE = maxOf(maxE ?: v, v)
                }
            }
            // Pentes tous les 25 m (sur ±50 m, donc environ 100 m) : max et montées continues de 3 % et plus sur 300 m au moins.
            val g = r.gradeSamples
            var maxG = 0.0
            var climbs = 0; var climbM = 0.0; var run = 0
            for (k in g.indices) {
                maxG = maxOf(maxG, g[k].toDouble())
                if (g[k] >= 3f) run++ else {
                    if (run * Route.GRADE_STEP >= 300) { climbs++; climbM += run * Route.GRADE_STEP }
                    run = 0
                }
            }
            if (run * Route.GRADE_STEP >= 300) { climbs++; climbM += run * Route.GRADE_STEP }
            val gap = if (r.size > 1) Geo.distance(r.lat.first(), r.lon.first(), r.lat.last(), r.lon.last()) else 0.0
            return RouteStats(loss, minE, maxE, maxG, climbs, climbM, gap)
        }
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
