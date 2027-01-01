package io.github.madef.spoor

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/** Résultat du plein écran : le GPX reste utilisable si seul le revêtement est invalide. */
data class FullScreenTrack(val track: RideTrack?, val surfaceError: Throwable? = null)

/** Dernière trace lue, pour ne pas relire le GPX en passant du détail au plein écran. */
object TrackCache {
    private var name: String? = null
    private var track: RideTrack? = null

    /** Oublie la trace en mémoire (vélo de la sortie changé : puissance estimée à recalculer). */
    @Synchronized
    fun forget(n: String) {
        if (n == name) { name = null; track = null }
    }

    /** Lecture historique des autres écrans : aucune erreur de revêtement n'est avalée ici. */
    @Synchronized
    fun get(context: Context, n: String): RideTrack? = load(context, n, fullScreen = false).track

    /** Lecture du plein écran : seule cette API signale une donnée de revêtement indisponible. */
    @Synchronized
    fun getForFullScreen(context: Context, n: String): FullScreenTrack =
        load(context, n, fullScreen = true)

    private fun load(context: Context, n: String, fullScreen: Boolean): FullScreenTrack {
        var surfaceError: Throwable? = null
        fun report(error: Throwable?) {
            if (error != null) surfaceError = error
        }
        val cached = track?.takeIf { n == name }
        // Seule une sortie enregistrée peut être resservie sans relire son fichier. Pour un
        // itinéraire, le GPX local est toujours relu : il a pu être remplacé depuis le cache.
        if (cached != null && !isRouteKey(n)) return FullScreenTrack(cached)
        Dem.init(context)
        // Clés « route:<id> » (itinéraire enregistré), « komoot:<id> » et « strava:<id> » (aperçu avant import).
        if (isRouteKey(n)) {
            val t = if (n.startsWith("route:")) {
                val id = n.removePrefix("route:")
                val loadedRoute = if (fullScreen) SurfacePreparation.attempt { Routes(context).load(id) }
                else Result.success(Routes(context).load(id))
                // La construction reste hors de attempt : seules les erreurs typées de la lecture
                // du Route peuvent être signalées comme un revêtement indisponible.
                val loaded = loadedRoute.map { route ->
                    route?.let {
                        val track = RideTrack.fromPoints(it.lat, it.lon, it.ele)
                        if (fullScreen) report(attachSurfaces(track, it.surfaces, it.surfaceProvider,
                            it.surfaceKnown, it.surfaceComplete))
                        else track.withSurfaces(it.surfaces, it.surfaceProvider,
                            it.surfaceKnown, it.surfaceComplete)
                        track
                    }
                }
                SurfacePreparation.read(loaded, cached, fullScreen).also { report(it.error) }.value
            } else {
                val gpx = when {
                    n.startsWith("komoot:") -> Komoot(context).cachedGpx(n.removePrefix("komoot:"))
                    else -> Strava(context).cachedRouteGpx(n.removePrefix("strava:"))
                }
                gpx?.let { g -> runCatching { GpxReader.parse(g) }.getOrNull()?.let { RideTrack.fromPoints(it.lat, it.lon, it.ele) } }
            }
            val result = t ?: cached
            if (result != null) {
                if (cached != null) {
                    val restored = SurfaceSources.restore(result.lat, result.lon,
                        result.surfaces, result.surfaceProvider,
                        cached.lat, cached.lon, cached.surfaces, cached.surfaceProvider,
                        result.surfaceKnown.toList(), cached.surfaceKnown.toList(),
                        result.surfaceComplete, cached.surfaceComplete)
                    if (fullScreen) report(attachSurfaces(result, restored.surfaces, restored.provider,
                        restored.known.toBooleanArray(), restored.complete))
                    else result.withSurfaces(restored.surfaces, restored.provider,
                        restored.known.toBooleanArray(), restored.complete)
                }
                if (!result.has(TrackMode.SURFACE)) {
                    if (fullScreen) report(attachImportedSurfaces(context, n, result))
                    else attachImportedSurfaces(context, n, result, capture = false)
                }
            }
            name = n; track = result
            return FullScreenTrack(result, surfaceError)
        }
        if (cached != null) return FullScreenTrack(cached)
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
        return FullScreenTrack(t)
    }

    /** Trace déjà lue ailleurs (aperçu Komoot), pour ouvrir le plein écran sans relire. */
    @Synchronized
    fun put(n: String, t: RideTrack) {
        // Ne pas perdre les revêtements déjà chargés si un autre écran relit le même itinéraire.
        val previous = track?.takeIf { name == n }
        if (previous != null && previous !== t && t.lat.contentEquals(previous.lat) &&
            t.lon.contentEquals(previous.lon)) {
            val current = SurfaceSelection(t.surfaces.ifEmpty { List(t.size) { SurfaceKind.UNKNOWN } },
                t.surfaceProvider, t.surfaceKnown.toList().ifEmpty { List(t.size) { false } }, t.surfaceComplete)
            val cached = SurfaceSelection(previous.surfaces.ifEmpty { List(t.size) { SurfaceKind.UNKNOWN } },
                previous.surfaceProvider, previous.surfaceKnown.toList().ifEmpty { List(t.size) { false } },
                previous.surfaceComplete)
            // Komoot prime ; à source égale, le plus de sections connues est conservé.
            val currentKomoot = SurfaceProviders.normalize(current.provider) == SurfaceProviders.KOMOOT
            val cachedKomoot = SurfaceProviders.normalize(cached.provider) == SurfaceProviders.KOMOOT
            val merged = when {
                currentKomoot && !cachedKomoot -> current
                cachedKomoot && !currentKomoot -> cached
                else -> SurfaceSources.mergeKnown(t.size, current, cached, preferCurrent = true)
            }
            if (merged != null) t.withSurfaces(merged.surfaces, merged.provider,
                merged.known.toBooleanArray(), merged.complete)
        }
        name = n; track = t
    }

    /**
     * Met à jour les revêtements après un fetch, sans déclencher de lecture réseau dans [get].
     * Sur le même tracé, un nouveau Komoot prime sur l'OSM et un OSM tardif ne remplace pas un
     * Komoot déjà présent. Un autre tracé ne reçoit jamais ces valeurs.
     */
    @Synchronized
    @JvmOverloads
    fun putSurfaces(
        n: String,
        t: RideTrack,
        surfaces: List<SurfaceKind>,
        provider: String?,
        known: BooleanArray? = null,
        complete: Boolean? = null,
    ) {
        if (surfaces.size != t.size) return
        val previous = track?.takeIf { name == n && it !== t }
        if (previous != null && (!previous.lat.contentEquals(t.lat) || !previous.lon.contentEquals(t.lon))) {
            name = n; track = t
            return
        }
        // Une réponse OSM ne remplace jamais un Komoot déjà attaché, même partiel.
        if (SurfaceProviders.normalize(t.surfaceProvider) == SurfaceProviders.KOMOOT &&
            SurfaceProviders.normalize(provider) != SurfaceProviders.KOMOOT) return
        if (previous != null && SurfaceProviders.normalize(previous.surfaceProvider) == SurfaceProviders.KOMOOT &&
            SurfaceProviders.normalize(provider) != SurfaceProviders.KOMOOT) return
        val mask = known ?: BooleanArray(surfaces.size) { true }
        if (mask.size != surfaces.size) return
        val incoming = SurfaceSelection(surfaces, provider, mask.toList(),
            complete ?: (mask.isNotEmpty() && mask.all { it }))
        val current = SurfaceSelection(t.surfaces.ifEmpty { List(t.size) { SurfaceKind.UNKNOWN } },
            t.surfaceProvider, t.surfaceKnown.toList().ifEmpty { List(t.size) { false } }, t.surfaceComplete)
        val merged = if (previous == null) {
            SurfaceSources.mergeKnown(t.size, incoming, current, preferCurrent = true)
        } else {
            val cached = SurfaceSelection(previous.surfaces.ifEmpty { List(t.size) { SurfaceKind.UNKNOWN } },
                previous.surfaceProvider, previous.surfaceKnown.toList().ifEmpty { List(t.size) { false } },
                previous.surfaceComplete)
            SurfaceSources.mergeKnown(t.size, incoming, cached, preferCurrent = true)
        } ?: return
        t.withSurfaces(merged.surfaces, merged.provider, merged.known.toBooleanArray(), merged.complete)
        name = n; track = t
    }

    /**
     * Attache seulement un revêtement valide. Une donnée invalide laisse la trace et son état
     * précédent intacts ; les autres exceptions sont relancées par SurfacePreparation.
     */
    private fun attachSurfaces(
        t: RideTrack,
        surfaces: List<SurfaceKind>,
        provider: String?,
        known: BooleanArray?,
        complete: Boolean?,
    ): Throwable? = SurfacePreparation.attempt {
        t.withSurfaces(surfaces, provider, known, complete)
    }.exceptionOrNull()

    private fun isRouteKey(n: String) = n.startsWith("route:") || n.startsWith("komoot:") || n.startsWith("strava:")

    /** Retrouve les données locales d'un itinéraire déjà importé, sans requête distante. */
    private fun attachImportedSurfaces(
        context: Context,
        key: String,
        t: RideTrack,
        capture: Boolean = true,
    ): Throwable? {
        val routes = Routes(context)
        val id = when {
            key.startsWith("route:") -> key.removePrefix("route:")
            // Un aperçu distant est toujours dans le sens du GPX distant, jamais dans le sens inverse local.
            key.startsWith("komoot:") -> "komoot-" + key.removePrefix("komoot:")
            key.startsWith("strava:") -> "strava-" + key.removePrefix("strava:")
            else -> return null
        }
        val loaded = if (capture) SurfacePreparation.attempt { routes.load(id) }
        else Result.success(routes.load(id))
        val read = SurfacePreparation.read(loaded, cached = null, fullScreen = capture)
        val route = read.value ?: return read.error
        // Le nombre de points ne suffit pas : un ancien GPX peut avoir la même taille.
        val restored = SurfaceSources.restore(t.lat, t.lon, t.surfaces, t.surfaceProvider,
            route.lat, route.lon, route.surfaces, route.surfaceProvider,
            t.surfaceKnown.toList(), route.surfaceKnown.toList(),
            t.surfaceComplete, route.surfaceComplete)
        return if (capture) attachSurfaces(t, restored.surfaces, restored.provider,
            restored.known.toBooleanArray(), restored.complete)
        else {
            t.withSurfaces(restored.surfaces, restored.provider,
                restored.known.toBooleanArray(), restored.complete)
            null
        }
    }
}

/** Choix de la couleur : SURFACE est réservé aux itinéraires, jamais aux sorties enregistrées. */
fun Context.trackModeChips(
    t: RideTrack, current: TrackMode, dark: Boolean,
    route: Boolean = false, surfaceLoading: Boolean = false,
    onPick: (TrackMode) -> Unit,
): HorizontalScrollView {
    val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    val orange = Color.rgb(0xFF, 0x8A, 0x1F)
    val idle = if (dark) Color.rgb(0xC9, 0xC5, 0xBF) else TextView(this).currentTextColor
    TrackMode.entries.filter { m ->
        (m != TrackMode.SURFACE || route) && (t.has(m) || (m == TrackMode.SURFACE && surfaceLoading))
    }.forEach { m ->
        val pending = m == TrackMode.SURFACE && surfaceLoading && !t.has(m)
        bar.addView(TextView(this).apply {
            text = if (pending) "Revêtement…" else m.label
            textSize = 14f
            isEnabled = !pending
            alpha = if (pending) 0.6f else 1f
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setTextColor(if (m == current) orange else idle)
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), if (m == current) orange else Color.argb(0x60, Color.red(idle), Color.green(idle), Color.blue(idle)))
                if (dark) setColor(Color.argb(0xC0, 0, 0, 0))
            }
            setOnClickListener { if (!pending) onPick(m) }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, dp(8), 0) })
    }
    return HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bar) }
}

/** Légende des couleurs de la trace. */
fun Context.trackLegend(c: RideTrack.Coloring, dark: Boolean): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    c.legend.forEach { (color, label) ->
        addView(android.view.View(context).apply {
            setBackgroundColor(color)
            contentDescription = label
        }, LinearLayout.LayoutParams(dp(14), dp(4)).apply { gravity = Gravity.CENTER_VERTICAL; setMargins(0, 0, dp(4), 0) })
        addView(TextView(context).apply {
            text = label; textSize = 12f
            if (dark) setTextColor(Color.rgb(0xC9, 0xC5, 0xBF)) else alpha = 0.7f
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, dp(12), 0) })
    }
}

/** Légende commune aux itinéraires et au plein écran, sur plusieurs lignes. */
fun Context.surfaceLegend(track: RideTrack, dark: Boolean): LinearLayout =
    surfaceLegend(track.cum, track.surfaces, track.surfaceProvider, dark,
        track.surfaceKnown.toList(), track.surfaceComplete)

@JvmOverloads
fun Context.surfaceLegend(
    cum: DoubleArray, surfaces: List<SurfaceKind>, provider: String?, dark: Boolean,
    known: List<Boolean> = List(surfaces.size) { true },
    complete: Boolean = known.isNotEmpty() && known.all { it },
): LinearLayout {
    val labels = Surfaces.legendLabels(cum, surfaces, known).map { (kind, label) -> kind.color to label }
        .toMutableList()
    Surfaces.pendingLegendLabel(cum, known)?.let { labels += it }
    return surfaceLegend(labels, surfaces, provider, dark, known, complete)
}

private fun Context.surfaceLegend(
    labels: List<Pair<Int, String>>, surfaces: List<SurfaceKind>, provider: String?, dark: Boolean,
    known: List<Boolean>, complete: Boolean,
): LinearLayout {
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    box.addView(legendView(labels, dark))
    if (known.any { it }) {
        box.addView(TextView(this).apply {
            text = Surfaces.sourceLabel(provider)
            textSize = 11f
            setPadding(0, dp(4), 0, 0)
            if (dark) setTextColor(Color.rgb(0xC9, 0xC5, 0xBF)) else alpha = 0.65f
        })
        if (complete) {
            Surfaces.unavailableMessage(surfaces, provider)?.let { message ->
                box.addView(TextView(this).apply {
                    text = message
                    textSize = 12f
                    setPadding(0, dp(4), 0, 0)
                    if (dark) setTextColor(Color.rgb(0xEC, 0xEB, 0xE8)) else setTextColor(SPOOR_ORANGE)
                })
            }
        } else {
            box.addView(TextView(this).apply {
                text = "Données partielles : le gris foncé indique les sections pas encore chargées, pas un revêtement inconnu OSM."
                textSize = 12f
                setPadding(0, dp(4), 0, 0)
                if (dark) setTextColor(Color.rgb(0xEC, 0xEB, 0xE8)) else setTextColor(SPOOR_ORANGE)
            })
        }
    }
    return box
}

/** Une catégorie par ligne : lisible même avec les treize catégories sur un petit écran. */
private fun Context.legendView(items: List<Pair<Int, String>>, dark: Boolean): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        items.forEach { (color, label) ->
            val line = LinearLayout(this@legendView).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            line.addView(android.view.View(this@legendView).apply {
                setBackgroundColor(color)
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(14), dp(14)).apply { setMargins(0, 0, dp(8), dp(3)) })
            line.addView(TextView(this@legendView).apply {
                text = label
                textSize = 12f
                if (dark) setTextColor(Color.rgb(0xC9, 0xC5, 0xBF)) else alpha = 0.75f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { bottomMargin = dp(3) })
            addView(line)
        }
    }

/**
 * Hauteur du ScrollView de légende, bornée par l'espace restant sous les chips.
 * Seule une absence réelle d'espace peut masquer la légende, jamais les chips,
 * qui sont mesurés séparément.
 */
internal fun boundedSurfaceLegendHeight(
    rootHeight: Int,
    topPadding: Int,
    bottomPadding: Int,
    chipsHeight: Int,
    legendTopMargin: Int,
    bottomInfoHeight: Int,
    bottomInfoMargin: Int,
    extraReserve: Int,
    contentHeight: Int,
): Int {
    val available = rootHeight - topPadding - bottomPadding - chipsHeight.coerceAtLeast(0) -
        legendTopMargin - bottomInfoHeight - bottomInfoMargin - extraReserve
    if (available <= 0 || contentHeight <= 0) return 0
    return minOf(contentHeight, available)
}

/**
 * Racine plein écran : info est mesuré AVANT top et la hauteur de CE traversal est transmise à
 * la colonne. Ainsi aucun calcul de légende ne dépend de height/width encore nuls au premier layout.
 */
private class RideMapRootLayout(context: Context) : FrameLayout(context) {
    var bottomInfo: View? = null
    var surfaceColumn: SurfaceLegendColumn? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        bottomInfo?.let { info ->
            if (info.parent === this && info.visibility != View.GONE) {
                measureChildWithMargins(info, widthMeasureSpec, 0, heightMeasureSpec, 0)
            }
        }
        surfaceColumn?.rootHeight = MeasureSpec.getSize(heightMeasureSpec) -
            paddingTop - paddingBottom
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** ScrollView dont la borne est fixée par son parent AVANT sa propre mesure. */
private class BoundedLegendScrollView(context: Context) : ScrollView(context) {
    var maxHeight: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // AT_MOST borne le viewport AVANT la mesure ; ScrollView mesure son enfant sans borne
        // verticale, qui conserve donc toute sa hauteur de défilement.
        val boundedSpec = if (maxHeight > 0) {
            MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST)
        } else heightMeasureSpec
        super.onMeasure(widthMeasureSpec, boundedSpec)
    }
}

/** Colonne SURFACE dont les trois phases de mesure ont lieu dans le même traversal. */
private class SurfaceLegendColumn(
    context: Context,
    private val topPadding: () -> Int,
    private val bottomPadding: () -> Int,
    private val bottomInfoHeight: () -> Int,
    private val bottomInfoMargin: () -> Int,
    private val extraReserve: Int,
) : LinearLayout(context) {
    var rootHeight: Int = 0

    init {
        orientation = VERTICAL
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val chips = getChildAt(0)
        val legend = getChildAt(1) as BoundedLegendScrollView
        val chipsParams = chips.layoutParams as LayoutParams
        val legendParams = legend.layoutParams as LayoutParams

        // 1. Les chips gardent leur hauteur intrinsèque, même s'il ne reste plus de place.
        measureChild(chips, widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))

        // 2. Mesurer le contenu à la largeur réelle, sans borne verticale, pour connaître son besoin.
        val content = legend.getChildAt(0)
        val contentWidth = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight -
            legendParams.leftMargin - legendParams.rightMargin
        content.measure(
            MeasureSpec.makeMeasureSpec(contentWidth.coerceAtLeast(0), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))

        // 3. Borner le ScrollView AVANT de le mesurer. rootHeight et info.measuredHeight sont les
        // dimensions du traversal courant, transmises par RideMapRootLayout, jamais des height lus
        // après coup. À espace nul, seule la légende est repliée ; les chips restent mesurés.
        legend.maxHeight = boundedSurfaceLegendHeight(
            rootHeight, topPadding(), bottomPadding(), chips.measuredHeight,
            legendParams.topMargin, bottomInfoHeight(), bottomInfoMargin(), extraReserve,
            content.measuredHeight)
        legend.visibility = if (legend.maxHeight > 0) View.VISIBLE else View.GONE
        if (legend.visibility == View.VISIBLE) {
            measureChild(legend, widthMeasureSpec, heightMeasureSpec)
        }

        val chipsHeight = chipsParams.topMargin + chipsParams.bottomMargin + chips.measuredHeight
        val legendHeight = if (legend.visibility == View.VISIBLE) {
            legendParams.topMargin + legendParams.bottomMargin + legend.measuredHeight
        } else 0
        val desiredWidth = paddingLeft + paddingRight + maxOf(
            chipsParams.leftMargin + chipsParams.rightMargin + chips.measuredWidth,
            legendParams.leftMargin + legendParams.rightMargin + legend.measuredWidth)
        setMeasuredDimension(
            resolveSize(desiredWidth, widthMeasureSpec),
            resolveSize(paddingTop + paddingBottom + chipsHeight + legendHeight, heightMeasureSpec))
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
    private var routeKey = false
    private lateinit var root: RideMapRootLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra(EXTRA_NAME) ?: return finish()
        routeKey = name.startsWith("route:") || name.startsWith("komoot:") || name.startsWith("strava:")
        mode = TrackMode.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_MODE) } ?: TrackMode.SLOPE
        root = RideMapRootLayout(this).apply { setBackgroundColor(Color.BLACK) }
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
        root.bottomInfo = info
        setContentView(root)
        // Les boutons du haut sous la barre d'état, la légende du bas au-dessus de la barre de gestes.
        root.setOnApplyWindowInsetsListener { _, ins ->
            val bars = ins.getInsets(android.view.WindowInsets.Type.systemBars())
            top.setPadding(dp(12), dp(12) + bars.top, dp(12), dp(12))
            (info.layoutParams as FrameLayout.LayoutParams).bottomMargin = dp(40) + bars.bottom
            info.requestLayout()
            top.requestLayout()
            root.surfaceColumn?.requestLayout()
            ins
        }
        map.onSelect = { i ->
            track?.let {
                info.text = if (i >= 0) it.describe(i, mode) else "Touche la trace pour voir le point"
                // Sa hauteur peut changer : recalculer la borne de la légende dans le prochain traversal.
                top.requestLayout()
                root.surfaceColumn?.requestLayout()
            }
        }
        thread {
            val loaded = TrackCache.getForFullScreen(this, name)
            main.post {
                if (isDestroyed) return@post
                val t = loaded.track
                if (t == null) {
                    info.text = loaded.surfaceError?.let(SurfacePreparation::message) ?: "Trace illisible"
                    return@post
                }
                track = t
                map.track = t
                applyMode()
                loaded.surfaceError?.let(SurfacePreparation::message)?.let { info.text = it }
            }
        }
    }

    private fun applyMode() {
        val t = track ?: return
        if (mode == TrackMode.SURFACE && (!routeKey || !t.has(TrackMode.SURFACE))) mode = TrackMode.SLOPE
        val c = t.coloring(mode)
        map.coloring = c
        top.removeAllViews()
        root.surfaceColumn = null
        val col = if (mode == TrackMode.SURFACE) {
            SurfaceLegendColumn(this,
                topPadding = { top.paddingTop }, bottomPadding = { top.paddingBottom },
                bottomInfoHeight = { info.measuredHeight },
                bottomInfoMargin = {
                    (info.layoutParams as? FrameLayout.LayoutParams)?.bottomMargin ?: dp(40)
                }, extraReserve = dp(12))
        } else LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val chips = trackModeChips(t, mode, dark = true, route = routeKey) {
            mode = it
            applyMode()
            if (::info.isInitialized) {
                info.text = "Touche la trace pour voir le point"
                top.requestLayout()
                root.surfaceColumn?.requestLayout()
            }
        }
        col.addView(chips)
        val legend = if (mode == TrackMode.SURFACE) {
            BoundedLegendScrollView(this).apply {
                isVerticalScrollBarEnabled = true
                addView(surfaceLegend(t, dark = true).apply {
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.argb(0xC0, 0, 0, 0)) }
                })
            }
        } else trackLegend(c, dark = true).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.argb(0xC0, 0, 0, 0)) }
        }
        val legendParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        col.addView(legend, legendParams)
        top.addView(col)
        if (col is SurfaceLegendColumn) root.surfaceColumn = col
    }

    companion object {
        const val EXTRA_NAME = "name"
        const val EXTRA_MODE = "mode"
    }
}
