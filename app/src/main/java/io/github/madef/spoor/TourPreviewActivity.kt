package io.github.madef.spoor

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * Détail d'un tour Komoot ou d'un itinéraire Strava avant import : carte hors ligne, profil,
 * chiffres (et revêtement pour Komoot). [EXTRA_SOURCE] = « komoot » (défaut) ou « strava ».
 */
class TourPreviewActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: LinearLayout
    private var source = SOURCE_KOMOOT

    /** Itinéraire Strava sous la même forme qu'un tour Komoot (sans D− ni revêtement). */
    private fun stravaDetail(id: String): Komoot.TourDetail {
        val strava = Strava(this)
        val r = strava.route(id)
        return Komoot.TourDetail(id, r.name, r.sport, r.date, "", r.distanceM, r.movingS, r.gainM, Double.NaN, emptyList(), strava.routeGpx(id))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        source = if (intent.getStringExtra(EXTRA_SOURCE) == SOURCE_STRAVA) SOURCE_STRAVA else SOURCE_KOMOOT
        title = intent.getStringExtra(EXTRA_NAME) ?: if (source == SOURCE_STRAVA) "Itinéraire Strava" else "Tour Komoot"
        root = column()
        root.add(text("Chargement…", 15f))
        setContentView(ScrollView(this).apply { addView(root) })
        thread(name = "apercu-$source") {
            val result = runCatching {
                val d = if (source == SOURCE_STRAVA) stravaDetail(id) else Komoot(this).tour(id)
                Dem.init(this)
                val p = GpxReader.parse(d.gpx)
                d to RideTrack.fromPoints(p.lat, p.lon, p.ele)
            }
            main.post {
                if (isDestroyed) return@post
                result.onFailure { root.removeAllViews(); root.add(text("Lecture impossible : ${it.message}", 15f)) }
                result.onSuccess { (d, t) -> render(d, t) }
            }
        }
    }

    private fun render(d: Komoot.TourDetail, t: RideTrack) {
        title = d.name
        root.removeAllViews()
        root.add(text(listOfNotNull(
            Komoot.sportLabel(d.sport).ifEmpty { null }?.replaceFirstChar { it.uppercase() },
            d.date.takeIf { it.length == 10 }?.let { (if (source == SOURCE_STRAVA) "créé le " else "prévu le ") + "${it.substring(8, 10)}/${it.substring(5, 7)}/${it.substring(0, 4)}" },
            Komoot.gradeLabel(d.difficulty).ifEmpty { null },
        ).joinToString(" · "), 14f).apply { alpha = 0.7f })

        // Carte hors ligne et profil, colorés selon la pente comme dans Mes sorties.
        val key = "$source:${d.id}"
        TrackCache.put(key, t)
        val coloring = t.coloring(TrackMode.SLOPE)
        val map = TrackMapView(this, interactive = false).apply {
            track = t
            this.coloring = coloring
            setOnClickListener {
                startActivity(Intent(this@TourPreviewActivity, RideMapActivity::class.java)
                    .putExtra(RideMapActivity.EXTRA_NAME, key).putExtra(RideMapActivity.EXTRA_MODE, TrackMode.SLOPE.name))
            }
        }
        root.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(260)).apply { topMargin = dp(12) })
        root.add(text("Appui sur la carte : plein écran", 12f).apply { alpha = 0.6f })
        root.addView(trackLegend(coloring, dark = false), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        val profile = TrackProfileView(this).apply { track = t; this.coloring = coloring }
        val pointInfo = text("", 13f).apply { alpha = 0.7f }
        profile.onSelect = { i -> map.selected = i; pointInfo.text = if (i >= 0) t.describe(i) else "" }
        root.addView(profile, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(90)).apply { topMargin = dp(10) })
        root.add(pointInfo)

        val r1 = row()
        r1.add(big(Fmt.km(d.distanceM), "distance"), 1f)
        r1.add(big(if (d.durationS > 0) Fmt.duration(d.durationS) else "–", if (source == SOURCE_STRAVA) "durée estimée par Strava" else "durée estimée par Komoot"), 1f)
        root.add(r1)
        val r2 = row()
        r2.add(big("${Fmt.int(d.upM)} m", "dénivelé +"), 1f)
        val down = if (d.downM.isNaN()) t.profile.let { p -> (1 until p.size).sumOf { i -> if (!p[i].isNaN() && !p[i - 1].isNaN() && p[i] < p[i - 1]) p[i - 1] - p[i] else 0.0 } } else d.downM
        r2.add(big("${Fmt.int(down)} m", "dénivelé −"), 1f)
        root.add(r2)

        if (d.surfaces.isNotEmpty()) {
            root.add(section("REVÊTEMENT"))
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = GradientDrawable().apply { cornerRadius = dp(6).toFloat() }
                clipToOutline = true
            }
            val legend = text("", 13f).apply { alpha = 0.75f }
            d.surfaces.forEachIndexed { i, (_, part) ->
                bar.addView(View(this).apply { setBackgroundColor(SURFACE_COLORS[i % SURFACE_COLORS.size]) },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, part.toFloat()))
            }
            root.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(12)))
            legend.text = d.surfaces.joinToString("   ") { (label, part) -> "$label ${Math.round(part * 100)} %" }
            root.add(legend)
        }

        root.add(section("CARTE HORS LIGNE"))
        val mapStatus = root.add(text("Vérification…", 15f)) as TextView
        val mapBox = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        thread(name = "couverture-carte") {
            val start = OfflineMaps.covers(this, t.lat.first(), t.lon.first())
            val end = OfflineMaps.covers(this, t.lat.last(), t.lon.last())
            main.post {
                if (isDestroyed) return@post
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

    private fun import(routes: Routes, d: Komoot.TourDetail, routeId: String, follow: Boolean) {
        val result = runCatching { routes.importGpx(d.gpx, d.name, if (source == SOURCE_STRAVA) "Strava" else "Komoot", routeId) }
        result.onFailure { Toast.makeText(this, "Import impossible : ${it.message}", Toast.LENGTH_LONG).show(); return }
        TrackCache.get(this, "$source:${d.id}")?.let { TrackCache.put("route:$routeId", it) }
        if (follow) {
            routes.activeId = routeId
            if (Hub.serviceRunning) routes.load(routeId)?.let { Navigator.start(it) }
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
        private val SURFACE_COLORS = intArrayOf(
            Color.rgb(0xFF, 0x8A, 0x1F), Color.rgb(0xB8, 0xB8, 0xB8), Color.rgb(0x8A, 0x5A, 0x2E),
            Color.rgb(0xFF, 0xD0, 0x4A), Color.rgb(0x6E, 0x6E, 0x6E), Color.rgb(0xC0, 0x4A, 0x1A),
        )
    }
}
