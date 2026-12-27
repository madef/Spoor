package io.github.madef.spoor

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread

/** Dernière trace lue, pour ne pas relire le GPX en passant du détail au plein écran. */
object TrackCache {
    private var name: String? = null
    private var track: RideTrack? = null

    /** Oublie la trace en mémoire (vélo de la sortie changé : puissance estimée à recalculer). */
    @Synchronized
    fun forget(n: String) {
        if (n == name) { name = null; track = null }
    }

    @Synchronized
    fun get(context: Context, n: String): RideTrack? {
        if (n == name) return track
        Dem.init(context)
        // Clés « route:<id> » (itinéraire enregistré), « komoot:<id> » et « strava:<id> » (aperçu avant import).
        if (n.startsWith("route:") || n.startsWith("komoot:") || n.startsWith("strava:")) {
            val gpx = when {
                n.startsWith("komoot:") -> Komoot(context).cachedGpx(n.removePrefix("komoot:"))
                n.startsWith("strava:") -> Strava(context).cachedRouteGpx(n.removePrefix("strava:"))
                else -> null
            }
            val t = if (n.startsWith("route:")) Routes(context).load(n.removePrefix("route:"))?.let { RideTrack.fromPoints(it.lat, it.lon, it.ele) }
            else gpx?.let { g -> runCatching { GpxReader.parse(g) }.getOrNull()?.let { RideTrack.fromPoints(it.lat, it.lon, it.ele) } }
            name = n; track = t
            return t
        }
        val t = Rides.file(context, n)?.let { RideTrack.load(it) }
        if (t != null) {
            // Course, marche… : pas de puissance estimée (c'est le bilan des forces d'un vélo).
            t.estimatePower = RemoteRides.kindOf(context, n) == Sport.BIKE
            // Vélo de la sortie (par son nom), sinon le vélo actuel, pour la puissance estimée.
            val settings = Settings(context)
            val bikeName = runCatching { Rides.list(context).firstOrNull { it.name == n }?.bike }.getOrNull()
            val bike = settings.bikes.firstOrNull { it.name == bikeName } ?: Bikes.active(settings)
            t.massKg = settings.riderKg + (bike?.weightKg ?: 10.0)
            t.bikeType = bike?.type ?: BikeType.GRAVEL
        }
        name = n; track = t
        return t
    }

    /** Trace déjà lue ailleurs (aperçu Komoot), pour ouvrir le plein écran sans relire. */
    @Synchronized
    fun put(n: String, t: RideTrack) { name = n; track = t }
}

/** Choix de la couleur de la trace : seulement les données présentes dans la sortie. */
fun Context.trackModeChips(t: RideTrack, current: TrackMode, dark: Boolean, onPick: (TrackMode) -> Unit): HorizontalScrollView {
    val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    val orange = Color.rgb(0xFF, 0x8A, 0x1F)
    val idle = if (dark) Color.rgb(0xC9, 0xC5, 0xBF) else TextView(this).currentTextColor
    TrackMode.entries.filter { t.has(it) }.forEach { m ->
        bar.addView(TextView(this).apply {
            text = m.label
            textSize = 14f
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setTextColor(if (m == current) orange else idle)
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), if (m == current) orange else Color.argb(0x60, Color.red(idle), Color.green(idle), Color.blue(idle)))
                if (dark) setColor(Color.argb(0xC0, 0, 0, 0))
            }
            setOnClickListener { onPick(m) }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, dp(8), 0) })
    }
    return HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bar) }
}

/** Légende des couleurs de la trace. */
fun Context.trackLegend(c: RideTrack.Coloring, dark: Boolean): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    c.legend.forEach { (color, label) ->
        addView(android.view.View(context).apply { setBackgroundColor(color) }, LinearLayout.LayoutParams(dp(14), dp(4)).apply { gravity = Gravity.CENTER_VERTICAL; setMargins(0, 0, dp(4), 0) })
        addView(TextView(context).apply {
            text = label; textSize = 12f
            if (dark) setTextColor(Color.rgb(0xC9, 0xC5, 0xBF)) else alpha = 0.7f
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, dp(12), 0) })
    }
}

/** Carte d'une sortie en plein écran : zoom et déplacement aux doigts, appui sur la trace = valeurs du point. */
class RideMapActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var map: TrackMapView
    private lateinit var info: TextView
    private lateinit var top: FrameLayout
    private var track: RideTrack? = null
    private var mode = TrackMode.SLOPE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra(EXTRA_NAME) ?: return finish()
        mode = TrackMode.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_MODE) } ?: TrackMode.SLOPE
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        map = TrackMapView(this, interactive = true)
        root.addView(map, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        top = FrameLayout(this).apply { setPadding(dp(12), dp(12), dp(12), dp(12)) }
        root.addView(top, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        info = TextView(this).apply {
            setTextColor(Color.rgb(0xEC, 0xEB, 0xE8)); textSize = 14f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.argb(0xC0, 0, 0, 0)) }
            text = "Touche la trace pour voir le point · double appui : vue entière"
        }
        root.addView(info, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            setMargins(dp(12), 0, dp(12), dp(40))
        })
        setContentView(root)
        // Les boutons du haut sous la barre d'état, la légende du bas au-dessus de la barre de gestes.
        root.setOnApplyWindowInsetsListener { _, ins ->
            val bars = ins.getInsets(android.view.WindowInsets.Type.systemBars())
            top.setPadding(dp(12), dp(12) + bars.top, dp(12), dp(12))
            (info.layoutParams as FrameLayout.LayoutParams).bottomMargin = dp(40) + bars.bottom
            info.requestLayout()
            ins
        }
        map.onSelect = { i -> track?.let { info.text = if (i >= 0) it.describe(i) else "Touche la trace pour voir le point" } }
        thread {
            val t = TrackCache.get(this, name)
            main.post {
                if (isDestroyed) return@post
                if (t == null) { info.text = "Trace illisible"; return@post }
                track = t
                map.track = t
                applyMode()
            }
        }
    }

    private fun applyMode() {
        val t = track ?: return
        val c = t.coloring(mode)
        map.coloring = c
        top.removeAllViews()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(trackModeChips(t, mode, dark = true) { mode = it; applyMode() })
        col.addView(trackLegend(c, dark = true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.argb(0xC0, 0, 0, 0)) }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        top.addView(col)
    }

    companion object {
        const val EXTRA_NAME = "name"
        const val EXTRA_MODE = "mode"
    }
}
