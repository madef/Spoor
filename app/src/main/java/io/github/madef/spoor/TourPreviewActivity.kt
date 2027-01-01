package io.github.madef.spoor

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * Détail d'un tour Komoot ou d'un itinéraire Strava avant import : carte hors ligne, profil,
 * chiffres et revêtement Komoot ou OpenStreetMap. [EXTRA_SOURCE] = « komoot » (défaut) ou « strava ».
 */
class TourPreviewActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: LinearLayout
    private var initialStatus: TextView? = null
    private var source = SOURCE_KOMOOT
    @Volatile private var detail: Komoot.TourDetail? = null
    @Volatile private var track: RideTrack? = null
    private var map: TrackMapView? = null
    private var profile: TrackProfileView? = null
    private var pointInfo: TextView? = null
    private var modeBox: LinearLayout? = null
    @Volatile private var mode = TrackMode.SLOPE
    @Volatile private var surfaceLoading = false
    @Volatile private var surfaceAttempted = false
    @Volatile private var surfaceError: String? = null
    @Volatile private var surfaceProgress: SurfaceProgress? = null
    @Volatile private var surfaceRequest = 0
    @Volatile private var destroyed = false

    /** Itinéraire Strava sous la même forme qu'un tour Komoot (sans D− ni revêtement). */
    private fun stravaDetail(id: String): Komoot.TourDetail {
        val strava = Strava(this)
        val r = strava.route(id)
        return Komoot.TourDetail(id, r.name, r.sport, r.date, "", r.distanceM, r.movingS, r.gainM, Double.NaN,
            emptyList(), strava.routeGpx(id), emptyList())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        source = if (intent.getStringExtra(EXTRA_SOURCE) == SOURCE_STRAVA) SOURCE_STRAVA else SOURCE_KOMOOT
        title = intent.getStringExtra(EXTRA_NAME) ?: if (source == SOURCE_STRAVA) "Itinéraire Strava" else "Tour Komoot"
        root = column()
        initialStatus = root.add(text("Chargement de l’itinéraire et du revêtement…", 15f)) as TextView
        setContentView(ScrollView(this).apply { addView(root) })
        thread(name = "apercu-$source") {
            val result = runCatching {
                val d = if (source == SOURCE_STRAVA) stravaDetail(id) else Komoot(this).tour(id)
                Dem.init(this)
                val p = GpxReader.parse(d.gpx)
                val t = RideTrack.fromPoints(p.lat, p.lon, p.ele)
                d to t
            }
            val initial = result.getOrNull()
            if (initial != null) {
                // Publier le tracé avant l'attache : même un revêtement invalide laisse l'aperçu utilisable.
                detail = initial.first
                track = initial.second
            }
            val prepared = if (initial != null) SurfacePreparation.attempt {
                val (d, t) = initial
                val values = Surfaces.intervalsFromKomoot(d.surfaceSegments, t.size)
                if (values.isNotEmpty()) t.withSurfaces(values, SurfaceProviders.KOMOOT)
                // Réconcilier avec le cache avant toute décision : put peut restaurer des surfaces valides.
                TrackCache.put("$source:${d.id}", t)
                if (t.has(TrackMode.SURFACE)) mode = TrackMode.SURFACE
            } else Result.success(Unit)
            prepared.exceptionOrNull()?.let(::showSurfacePreparationError)
            val request = if (initial != null && prepared.isSuccess && !initial.second.hasCompleteSurfaces() &&
                SurfaceProviders.normalize(initial.second.surfaceProvider) != SurfaceProviders.KOMOOT) {
                SurfacePreparation.attempt {
                    prepareSurfaceRequest(initial.first.id, initial.second, automatic = true)
                }.also { preparation ->
                    preparation.exceptionOrNull()?.let(::showSurfacePreparationError)
                }.getOrNull()
            } else null
            if (destroyed || isDestroyed) return@thread
            main.post {
                if (destroyed || isDestroyed) return@post
                if (request != null) initialStatus?.text = "Chargement du revêtement OpenStreetMap…"
                result.onFailure {
                    root.removeAllViews()
                    initialStatus = null
                    root.add(text("Lecture impossible : ${it.message}", 15f))
                }
                result.onSuccess { (d, t) -> render(d, t) }
            }
            // Le rendu est posté avant le résultat réseau ; le fetch reste dans ce fil initial.
            if (request != null) runSurfaceRequest(request)
        }
    }

    override fun onDestroy() {
        destroyed = true
        surfaceRequest++
        super.onDestroy()
    }

    private fun render(d: Komoot.TourDetail, t: RideTrack) {
        title = d.name
        root.removeAllViews()
        initialStatus = null
        root.add(text(listOfNotNull(
            Komoot.sportLabel(d.sport).ifEmpty { null }?.replaceFirstChar { it.uppercase() },
            d.date.takeIf { it.length == 10 }?.let { (if (source == SOURCE_STRAVA) "créé le " else "prévu le ") + "${it.substring(8, 10)}/${it.substring(5, 7)}/${it.substring(0, 4)}" },
            Komoot.gradeLabel(d.difficulty).ifEmpty { null },
        ).joinToString(" · "), 14f).apply { alpha = 0.7f })

        // Carte hors ligne et profil, avec le même choix Pente/Revêtement que l'itinéraire importé.
        // Le track a déjà été réconcilié avec TrackCache dans le thread initial.
        val key = "$source:${d.id}"
        val map = TrackMapView(this, interactive = true).apply { track = t }
        this.map = map
        root.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(260)).apply { topMargin = dp(12) })
        modeBox = root.add(column().apply { setPadding(0, dp(6), 0, 0) }) as LinearLayout
        root.add(button("Plein écran") { openFullScreen() })
        val profile = TrackProfileView(this).apply { track = t }
        this.profile = profile
        val pointInfo = text("", 13f).apply { alpha = 0.7f }
        this.pointInfo = pointInfo
        profile.onSelect = { i -> selectPoint(i) }
        map.onSelect = { i -> if (i >= 0) selectPoint(i) }
        root.addView(profile, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(90)).apply { topMargin = dp(10) })
        root.add(pointInfo)
        applyMode()

        val r1 = row()
        r1.add(big(Fmt.km(d.distanceM), "distance"), 1f)
        r1.add(big(if (d.durationS > 0) Fmt.duration(d.durationS) else "–", if (source == SOURCE_STRAVA) "durée estimée par Strava" else "durée estimée par Komoot"), 1f)
        root.add(r1)
        val r2 = row()
        r2.add(big("${Fmt.int(d.upM)} m", "dénivelé +"), 1f)
        val down = if (d.downM.isNaN()) t.profile.let { p -> (1 until p.size).sumOf { i -> if (!p[i].isNaN() && !p[i - 1].isNaN() && p[i] < p[i - 1]) p[i - 1] - p[i] else 0.0 } } else d.downM
        r2.add(big("${Fmt.int(down)} m", "dénivelé −"), 1f)
        root.add(r2)

        root.add(section("CARTE HORS LIGNE"))
        val mapStatus = root.add(text("Vérification…", 15f)) as TextView
        val mapBox = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        thread(name = "couverture-carte") {
            val start = OfflineMaps.covers(this, t.lat.first(), t.lon.first())
            val end = OfflineMaps.covers(this, t.lat.last(), t.lon.last())
            main.post {
                if (destroyed || isDestroyed) return@post
                mapStatus.text = when {
                    start != null && end != null -> "Couvert ($start${if (end != start) ", $end" else ""})"
                    start != null || end != null -> "Couvert en partie seulement : ajoute la région voisine."
                    else -> "Pas de carte hors ligne pour cette région : le tracé est affiché seul."
                }
                if (start == null || end == null) mapBox.add(button("Télécharger la carte de la région") {
                    startActivity(Intent(this, MapsActivity::class.java))
                })
            }
        }

        val routes = Routes(this)
        val routeId = "$source-${d.id}"
        val known = routes.list().any { it.id == routeId }
        root.addView(primaryButton(if (known) "Mettre à jour et suivre" else "Importer et suivre") { import(routes, d, routeId, follow = true) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(24) })
        root.add(button(if (RemoteRoutes.isFavorite(this, routeId)) "★ Retirer des favoris" else "☆ Ajouter aux favoris") {}.apply {
            setOnClickListener {
                val now = RemoteRoutes.toggleFavorite(this@TourPreviewActivity, routeId)
                text = if (now) "★ Retirer des favoris" else "☆ Ajouter aux favoris"
            }
        })
        root.add(button("Météo du parcours") {
            startActivity(Intent(this, WeatherActivity::class.java)
                .putExtra(WeatherActivity.EXTRA_KEY, key).putExtra(WeatherActivity.EXTRA_NAME, d.name)
                .putExtra(WeatherActivity.EXTRA_DURATION_S, d.durationS.toLong()))
        })
        root.add(button(if (known) "Mettre à jour depuis ${if (source == SOURCE_STRAVA) "Strava" else "Komoot"}" else "Importer seulement") { import(routes, d, routeId, follow = false) })
        val app = if (source == SOURCE_STRAVA) "Strava" else "Komoot"
        root.add(button("Ouvrir dans $app") {
            val url = if (source == SOURCE_STRAVA) "https://www.strava.com/routes/${d.id}" else "https://www.komoot.com/tour/${d.id}"
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        })
        if (known) root.add(text("Déjà importé : « Mettre à jour » remplace le tracé par la version actuelle de $app.", 13f).apply { alpha = 0.6f })
    }

    private fun selectPoint(i: Int) {
        val t = track ?: return
        map?.selected = i
        profile?.selected = i
        pointInfo?.text = t.describe(i, mode)
    }

    private fun applyMode() {
        val t = track ?: return
        if (mode == TrackMode.SURFACE && !t.has(TrackMode.SURFACE)) mode = TrackMode.SLOPE
        val coloring = t.coloring(mode)
        map?.coloring = coloring
        profile?.coloring = coloring
        val box = modeBox ?: return
        box.removeAllViews()
        box.addView(trackModeChips(t, mode, dark = false, route = true, surfaceLoading = surfaceLoading) {
            mode = it
            applyMode()
        })
        box.addView(if (mode == TrackMode.SURFACE) surfaceLegend(t, dark = false) else trackLegend(coloring, dark = false))
        val progress = surfaceProgress
        if (progress != null) {
            box.add(text(if (surfaceLoading) SurfaceProgressText.section(progress)
                else SurfaceProgressText.retained(progress), 13f))
            box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100; this.progress = progress.percent; isIndeterminate = false
                contentDescription = "Revêtement chargé à ${progress.percent} %"
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)).apply {
                topMargin = dp(4); bottomMargin = dp(4)
            })
        } else if (surfaceLoading) {
            box.add(text("Chargement du revêtement OpenStreetMap…", 13f))
        }
        surfaceError?.let { box.add(text("Revêtement partiel : $it", 13f)) }
        if (surfaceError != null && !surfaceLoading && t.lengthM <= OverpassQuery.MAX_TOTAL_ROUTE_M) {
            box.add(button(SurfaceProgressText.retryButton(t.hasKnownSurfaces())) {
                fetchSurfaces(automatic = false)
            })
        }
        pointInfo?.text = ""
    }

    private data class SurfaceRequest(
        val id: Int,
        val detailId: String,
        val track: RideTrack,
        val sections: List<OsmSurfaceSections.Section>,
        val allSections: List<OsmSurfaceSections.Section>,
        val totalSections: Int,
        val initiallyDone: Int,
    )

    @Synchronized
    private fun prepareSurfaceRequest(detailId: String, t: RideTrack, automatic: Boolean): SurfaceRequest? {
        if (destroyed || surfaceLoading || t.hasCompleteSurfaces() ||
            SurfaceProviders.normalize(t.surfaceProvider) == SurfaceProviders.KOMOOT) return null
        if (automatic && surfaceAttempted) return null
        surfaceAttempted = true
        if (t.lengthM > OverpassQuery.MAX_TOTAL_ROUTE_M) {
            surfaceError = "itinéraire de ${Fmt.km(t.lengthM)} ; maximum ${Fmt.km(OverpassQuery.MAX_TOTAL_ROUTE_M)} par chargement."
            return null
        }
        val known = t.surfaceKnown.toList().takeIf { it.size == t.size } ?: List(t.size) { false }
        val all = OsmSurfaceSections.all(t.lat, t.lon, t.cum)
        val missing = OsmSurfaceSections.missing(all, known, t.surfaceComplete)
        if (missing.isEmpty()) {
            surfaceError = null
            surfaceProgress = null
            return null
        }
        val done = OsmSurfaceSections.loadedCount(all, known)
        surfaceLoading = true
        surfaceError = null
        surfaceProgress = SurfaceProgress(done, all.size, done > 0)
        return SurfaceRequest(++surfaceRequest, detailId, t, missing, all, all.size, done)
    }

    private fun showSurfacePreparationError(error: Throwable, requestId: Int? = null) {
        val message = SurfacePreparation.message(error) ?: return
        if (requestId != null && requestId == surfaceRequest) surfaceRequest++ // Seule la requête en échec est invalidée.
        surfaceLoading = false
        surfaceError = message
        main.post {
            if (!destroyed && !isDestroyed) {
                initialStatus?.text = SurfacePreparation.UNAVAILABLE_MESSAGE
                applyMode()
            }
        }
    }

    /** Fetch d'aperçu uniquement : aucune écriture dans Routes avant l'import explicite. */
    private fun fetchSurfaces(automatic: Boolean) {
        val t = track ?: return
        val detailId = detail?.id ?: return
        val prepared = SurfacePreparation.attempt {
            prepareSurfaceRequest(detailId, t, automatic)
        }
        prepared.exceptionOrNull()?.let(::showSurfacePreparationError)
        val request = prepared.getOrNull() ?: run {
            if (!surfaceLoading) applyMode()
            return
        }
        applyMode()
        thread(name = "apercu-revetement") { runSurfaceRequest(request) }
    }

    private fun runSurfaceRequest(request: SurfaceRequest) {
        val t = request.track
        // Le cache peut avoir été enrichi entre la réservation et l'exécution de la requête.
        if (t.hasCompleteSurfaces() || SurfaceProviders.normalize(t.surfaceProvider) == SurfaceProviders.KOMOOT) {
            main.post {
                if (destroyed || isDestroyed || request.id != surfaceRequest || track !== t) return@post
                surfaceLoading = false
                surfaceError = null
                applyMode()
            }
            return
        }
        var failure: Throwable? = null
        var cancelled = false
        // Réinjecte les sections déjà affichées/reprises : elles priment dans les chevauchements.
        val accumulated = OsmSurfaceSectionAccumulator(t.size, SurfaceSelection(
            t.surfaces.ifEmpty { List(t.size) { SurfaceKind.UNKNOWN } },
            t.surfaceProvider, t.surfaceKnown.toList().ifEmpty { List(t.size) { false } }, t.surfaceComplete))
        try {
            OsmSurfaces().fetchSections(t.lat, t.lon, request.sections, shouldContinue = {
                val active = !destroyed && !isDestroyed && request.id == surfaceRequest && track === t &&
                    SurfaceProviders.normalize(t.surfaceProvider) != SurfaceProviders.KOMOOT
                if (!active) cancelled = true
                active
            }, onProgress = { section, done ->
                main.post {
                    if (destroyed || isDestroyed || request.id != surfaceRequest || track !== t) return@post
                    surfaceProgress = SurfaceProgress(request.initiallyDone + done, request.totalSections,
                        partial = true, currentSection = section.number)
                    applyMode()
                }
            }) { result ->
                // Aperçu : fusion atomique en mémoire et affichage immédiat, SANS écriture avant import.
                val merged = accumulated.merge(result)
                main.post {
                    if (destroyed || isDestroyed || request.id != surfaceRequest || track !== t ||
                        SurfaceProviders.normalize(t.surfaceProvider) == SurfaceProviders.KOMOOT) return@post
                    val attached = SurfacePreparation.attempt {
                        t.withSurfaces(merged.surfaces, SurfaceProviders.OPEN_STREET_MAP,
                            merged.known.toBooleanArray(), merged.complete)
                        TrackCache.putSurfaces("$source:${request.detailId}", t, merged.surfaces,
                            SurfaceProviders.OPEN_STREET_MAP, merged.known.toBooleanArray(), merged.complete)
                    }
                    if (attached.isFailure) {
                        showSurfacePreparationError(attached.exceptionOrNull()!!, request.id)
                        return@post
                    }
                    val done = OsmSurfaceSections.loadedCount(request.allSections, merged.known)
                    surfaceProgress = SurfaceProgress(done, request.totalSections,
                        done < request.totalSections, currentSection = result.section.number.takeIf {
                            done < request.totalSections
                        })
                    mode = TrackMode.SURFACE
                    applyMode()
                }
            }
        } catch (error: Throwable) {
            failure = error
        }
        if (destroyed || isDestroyed || cancelled) return
        main.post {
            if (destroyed || isDestroyed || request.id != surfaceRequest || track !== t) return@post
            surfaceLoading = false
            if (failure != null) {
                surfaceError = SurfacePreparation.userMessage(failure)
                mode = if (t.hasKnownSurfaces()) TrackMode.SURFACE else TrackMode.SLOPE
            } else if (t.hasCompleteSurfaces()) {
                surfaceError = null
                surfaceProgress = SurfaceProgress(request.totalSections, request.totalSections, false)
                mode = TrackMode.SURFACE
            } else if (t.hasKnownSurfaces()) {
                surfaceError = "chargement interrompu ; les sections déjà affichées pourront être importées."
                mode = TrackMode.SURFACE
            }
            applyMode()
        }
    }

    private fun openFullScreen() {
        val d = detail ?: return
        val t = track ?: return
        val key = "$source:${d.id}"
        SurfacePreparation.attempt {
            TrackCache.put(key, t)
        }.exceptionOrNull()?.let(::showSurfacePreparationError)
        startActivity(Intent(this, RideMapActivity::class.java)
            .putExtra(RideMapActivity.EXTRA_NAME, key)
            .putExtra(RideMapActivity.EXTRA_MODE, mode.name))
    }

    @Synchronized
    private fun import(routes: Routes, d: Komoot.TourDetail, routeId: String, follow: Boolean) {
        val t = track
        val parsed = runCatching { GpxReader.parse(d.gpx) }.getOrNull()
        val samePoints = t != null && parsed != null &&
            parsed.lat.contentEquals(t.lat) && parsed.lon.contentEquals(t.lon)
        val displayedSurfaces = t?.surfaces?.takeIf { samePoints && t.hasKnownSurfaces() }.orEmpty()
        val displayedKnown = t?.surfaceKnown?.takeIf { samePoints && displayedSurfaces.isNotEmpty() }
        // Les segments frais de ce détail sont explicitement importés comme Komoot, jamais comme OSM.
        val provider = if (d.surfaceSegments.isNotEmpty()) SurfaceProviders.KOMOOT else t?.surfaceProvider
        val result = runCatching {
            routes.importGpx(d.gpx, d.name, if (source == SOURCE_STRAVA) "Strava" else "Komoot", routeId,
                surfaceSegments = d.surfaceSegments,
                perPointSurfaces = displayedSurfaces,
                surfaceProvider = provider,
                displayedCoordinates = t?.let { SurfaceCoordinates(it.lat, it.lon) },
                perPointSurfaceKnown = displayedKnown,
                surfacesComplete = t?.surfaceComplete)
        }
        // En cas d'échec, le fetch et son état restent intacts : sa réponse ou le bouton Réessayer restent utilisables.
        result.onFailure { Toast.makeText(this, "Import impossible : ${it.message}", Toast.LENGTH_LONG).show(); return }
        surfaceRequest++ // Import réussi : une réponse Overpass tardive ne doit plus modifier l'aperçu importé.
        surfaceLoading = false
        val imported = routes.load(routeId)
        if (t != null && imported != null) {
            val selection = SurfaceSources.chooseAfterImport(imported.size,
                imported.surfaces, imported.surfaceProvider,
                t.surfaces.takeIf { samePoints && t.hasKnownSurfaces() }.orEmpty(), t.surfaceProvider,
                samePoints, Surfaces.intervalsFromKomoot(d.surfaceSegments, imported.size).isNotEmpty(),
                imported.surfaceKnown.toList(), imported.surfaceComplete,
                t.surfaceKnown.toList(), t.surfaceComplete)
            val attached = SurfacePreparation.attempt {
                t.withSurfaces(selection.surfaces, selection.provider,
                    selection.known.toBooleanArray(), selection.complete)
                TrackCache.put("route:$routeId", t)
            }
            attached.exceptionOrNull()?.let(::showSurfacePreparationError)
        }
        if (follow) {
            routes.activeId = routeId
            if (Hub.serviceRunning) imported?.let { Navigator.start(it) }
            Toast.makeText(this, "Itinéraire suivi : ${d.name}", Toast.LENGTH_SHORT).show()
        }
        startActivity(Intent(this, RouteActivity::class.java).putExtra(RouteActivity.EXTRA_ID, routeId))
        finish()
    }

    private fun big(value: String, label: String): LinearLayout = column().apply {
        setPadding(0, dp(12), 0, 0)
        add(TextView(context).apply {
            text = value
            textSize = 26f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        })
        add(text(label, 13f).apply { alpha = 0.7f })
    }

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_NAME = "name"
        const val EXTRA_SOURCE = "source"
        const val SOURCE_KOMOOT = "komoot"
        const val SOURCE_STRAVA = "strava"
    }
}
