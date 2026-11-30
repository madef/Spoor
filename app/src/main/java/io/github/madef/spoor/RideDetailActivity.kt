package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.concurrent.thread

/** Détail d'une sortie : chiffres principaux, moyennes et maxima, Strava, partage, suppression. */
class RideDetailActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: LinearLayout
    private var name = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        name = intent.getStringExtra("name") ?: ""
        root = column()
        root.add(text("Lecture…", 15f))
        setContentView(ScrollView(this).apply { addView(root) })
        thread {
            val s = runCatching { Rides.list(this).firstOrNull { it.name == name } }.getOrNull()
            main.post { if (!isDestroyed) render(s) }
        }
    }

    private fun render(s: RideSummary?) {
        root.removeAllViews()
        if (s == null) {
            root.add(text("Sortie introuvable.", 15f))
            return
        }
        title = SimpleDateFormat("EEE d MMM · HH:mm", Locale.FRANCE).format(java.util.Date(s.startMs))
            .replaceFirstChar { it.uppercase() }
        root.add(trackBox)
        loadTrack(s.name)
        root.add(section((s.bike ?: "SORTIE").uppercase(Locale.FRANCE)))
        val r1 = row()
        r1.add(big(Fmt.km(s.distanceM), "distance"), 1f)
        r1.add(big(Fmt.duration(s.movingS), "en mouvement"), 1f)
        root.add(r1)
        val r2 = row()
        r2.add(big("${Fmt.int(s.gainM)} m", "dénivelé +"), 1f)
        r2.add(big("${Fmt.dec(s.avgKmh)} km/h", "vitesse moyenne"), 1f)
        root.add(r2)

        root.add(section("MOYENNES · MAXIMA"))
        if (s.avgPower != null) line("Puissance", "${s.avgPower} W · ${s.maxPower} W")
        else root.add(estLine)
        if (s.avgHr != null) line("Cardio", "${s.avgHr} bpm · ${s.maxHr} bpm")
        if (s.avgCad != null) line("Cadence", "${s.avgCad} rpm")
        line("Vitesse max", "${Fmt.dec(s.maxKmh)} km/h")
        line("Temps total (pauses comprises)", Fmt.duration(s.totalS))

        root.add(section("ACTIONS"))
        val strava = Strava(this)
        if (strava.connected) root.add(button("Envoyer à Strava") { sendToStrava(s, strava) })
        root.add(button("Partager le GPX") { share(s) })
        root.add(button("Supprimer") { confirmDelete(s) })
    }

    private val trackBox by lazy { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL } }
    private var track: RideTrack? = null
    private val estLine by lazy { text("", 15f).apply { visibility = android.view.View.GONE } }
    private var mode = TrackMode.SLOPE
    private lateinit var map: TrackMapView
    private lateinit var profile: TrackProfileView
    private lateinit var pointInfo: TextView

    /** Carte et profil d'altitude de la sortie, lus en arrière-plan. */
    private fun loadTrack(n: String) {
        thread {
            val t = TrackCache.get(this, n)
            main.post {
                if (isDestroyed || t == null) return@post
                track = t
                map = TrackMapView(this, interactive = false).apply {
                    setOnClickListener {
                        startActivity(Intent(this@RideDetailActivity, RideMapActivity::class.java)
                            .putExtra(RideMapActivity.EXTRA_NAME, n).putExtra(RideMapActivity.EXTRA_MODE, mode.name))
                    }
                }
                map.track = t
                profile = TrackProfileView(this)
                profile.track = t
                pointInfo = text("", 13f).apply { alpha = 0.7f }
                profile.onSelect = { i -> map.selected = i; pointInfo.text = if (i >= 0) t.describe(i) else "" }
                applyMode()
                if (t.has(TrackMode.POWER_EST)) t.averagePowerEst()?.let { w ->
                    estLine.text = "≈ $w W (estimée d'après la vitesse, la pente et le poids)"
                    estLine.visibility = android.view.View.VISIBLE
                }
            }
        }
    }

    private fun applyMode() {
        val t = track ?: return
        val c = t.coloring(mode)
        map.coloring = c
        profile.coloring = c
        trackBox.removeAllViews()
        (map.parent as? android.view.ViewGroup)?.removeView(map)
        (profile.parent as? android.view.ViewGroup)?.removeView(profile)
        (pointInfo.parent as? android.view.ViewGroup)?.removeView(pointInfo)
        trackBox.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(260)))
        trackBox.addView(text("Appui sur la carte : plein écran", 12f).apply { alpha = 0.6f })
        trackBox.addView(trackModeChips(t, mode, dark = false) { mode = it; applyMode() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        trackBox.addView(trackLegend(c, dark = false), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        trackBox.addView(profile, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(90)).apply { topMargin = dp(10) })
        trackBox.addView(pointInfo)
    }

    private fun big(value: String, label: String): LinearLayout = column().apply {
        setPadding(0, 0, 0, 0)
        add(TextView(context).apply {
            text = value
            textSize = 30f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        })
        add(text(label, 13f).apply { alpha = 0.7f })
    }

    private fun line(label: String, value: String) {
        val r = row()
        r.add(text(label, 15f), 1f)
        r.add(text(value, 15f))
        root.add(r)
    }

    private fun sendToStrava(s: RideSummary, strava: Strava) {
        val f = Rides.file(this, s.name) ?: return toast("Fichier GPX introuvable")
        val title = "Sortie Spoor" + (s.bike?.let { " · $it" } ?: "")
        toast("Envoi à Strava…")
        thread {
            val copy = File(cacheDir, s.name)
            val result = runCatching { f.copyTo(copy, overwrite = true); strava.uploadGpx(copy, title) }
            main.post {
                toast(result.fold({ "Sortie envoyée à Strava (traitement en cours chez Strava)" }, { "Envoi Strava impossible : ${it.message}" }))
            }
        }
    }

    private fun share(s: RideSummary) {
        if (Rides.file(this, s.name) == null) return toast("Fichier GPX introuvable")
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/gpx+xml")
            .putExtra(Intent.EXTRA_STREAM, RidesProvider.uri(this, s.name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Partager la sortie"))
    }

    private fun confirmDelete(s: RideSummary) {
        AlertDialog.Builder(this)
            .setTitle("Supprimer cette sortie ?")
            .setMessage("Elle disparaît de la liste. La copie dans Téléchargements/Spoor est conservée.")
            .setPositiveButton("Supprimer") { _, _ ->
                Rides.delete(this, s.name)
                RideTrack.dropThumbnail(this, s.name)
                finish()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
