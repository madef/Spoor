package io.github.madef.spoor

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Liste des sorties (Spoor, Strava, Komoot, sans doublon), avec les totaux de la semaine, du mois
 * ou de l'année. Affichée par paquets de 30 pour rester rapide avec des centaines de sorties.
 */
class RidesActivity : Activity() {

    private enum class Period(val label: String) { WEEK("Semaine"), MONTH("Mois"), YEAR("Année") }

    private val main = Handler(Looper.getMainLooper())
    private var rides: List<RemoteRides.Entry> = emptyList()
    private var shown = PAGE
    private var syncing = false
    private var syncErrors: List<String> = emptyList()
    private var period = Period.MONTH
    private lateinit var tabs: LinearLayout
    private lateinit var totals: LinearLayout
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = column()
        tabs = root.add(row()) as LinearLayout
        totals = root.add(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }) as LinearLayout
        list = root.add(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }) as LinearLayout
        setContentView(ScrollView(this).apply { addView(root) })
        renderTabs()
    }

    override fun onResume() {
        super.onResume()
        if (rides.isEmpty()) {
            list.removeAllViews()
            list.add(text("Lecture des sorties…", 15f))
        }
        load(sync = true)
    }

    /** Affiche tout de suite ce qui est sur le téléphone, puis demande les nouvelles sorties à Strava et Komoot. */
    private fun load(sync: Boolean, force: Boolean = false) {
        thread {
            val local = runCatching { Rides.list(this) }.getOrDefault(emptyList())
            val merged = runCatching { RemoteRides.merged(this, local) }.getOrElse { local.map { RemoteRides.Entry(it, listOf(RemoteRides.Source.SPOOR), null, null, null) } }
            main.post {
                if (isDestroyed) return@post
                rides = merged
                if (sync) syncing = Strava(this).connected || Komoot(this).connected
                render()
            }
            if (!sync) return@thread
            val errors = mutableListOf<String>()
            val changed = runCatching { RemoteRides.sync(this, force, errors) }.getOrElse { errors += it.message ?: "erreur"; false }
            val again = if (changed) runCatching { RemoteRides.merged(this, local) }.getOrNull() else null
            main.post {
                if (isDestroyed) return@post
                syncing = false
                syncErrors = errors
                if (again != null) rides = again
                render()
            }
        }
    }

    private fun renderTabs() {
        tabs.removeAllViews()
        for (p in Period.entries) {
            tabs.add(choiceButton(p.label, p == period) { period = p; renderTabs(); render() }, 1f)
        }
    }

    /** Début de la période en cours (lundi pour la semaine). */
    private fun periodStart(): Long {
        val c = Calendar.getInstance(Locale.FRANCE)
        c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
        when (period) {
            Period.WEEK -> c.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
            Period.MONTH -> c.set(Calendar.DAY_OF_MONTH, 1)
            Period.YEAR -> c.set(Calendar.DAY_OF_YEAR, 1)
        }
        return c.timeInMillis
    }

    private fun periodTitle(): String {
        val now = java.util.Date()
        return when (period) {
            Period.WEEK -> "CETTE SEMAINE"
            Period.MONTH -> SimpleDateFormat("MMMM yyyy", Locale.FRANCE).format(now).uppercase(Locale.FRANCE)
            Period.YEAR -> SimpleDateFormat("yyyy", Locale.FRANCE).format(now)
        }
    }

    private fun render() {
        val inPeriod = rides.map { it.summary }.filter { it.startMs >= periodStart() }
        totals.removeAllViews()
        totals.add(section(periodTitle()))
        val r = row()
        r.add(stat(Fmt.km(inPeriod.sumOf { it.distanceM }), "distance"), 1f)
        r.add(stat(Fmt.duration(inPeriod.sumOf { it.movingS }), "en mouvement"), 1f)
        r.add(stat("${Fmt.int(inPeriod.sumOf { it.gainM })} m", "dénivelé"), 1f)
        totals.add(r)
        totals.add(text("${inPeriod.size} sortie${if (inPeriod.size > 1) "s" else ""}", 14f).apply { alpha = 0.7f })

        list.removeAllViews()
        list.add(section("TOUTES LES SORTIES · ${rides.size}"))
        if (syncing) list.add(text("Recherche des nouvelles sorties Strava et Komoot…", 13f).apply { alpha = 0.6f })
        for (e in syncErrors) list.add(text(e, 13f).apply { setTextColor(SPOOR_ORANGE) })
        if (!syncing) list.add(text("Actualiser Strava et Komoot", 13f).apply {
            setTextColor(SPOOR_ORANGE)
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener { syncErrors = emptyList(); load(sync = true, force = true) }
        })
        if (rides.isEmpty()) {
            list.add(text("Aucune sortie pour l'instant. Chaque sortie terminée apparaîtra ici.", 15f))
            return
        }
        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.add(rows)
        more = button("") { addRows(shown, minOf(rides.size, shown + PAGE)); shown = minOf(rides.size, shown + PAGE); updateMore() }
        list.add(more)
        addRows(0, minOf(rides.size, shown))
        updateMore()
    }

    private lateinit var rows: LinearLayout
    private lateinit var more: Button

    private fun updateMore() {
        val left = rides.size - shown
        more.visibility = if (left > 0) android.view.View.VISIBLE else android.view.View.GONE
        more.text = "Afficher ${minOf(left, PAGE)} de plus ($left restantes)"
    }

    /** Ajoute les lignes [from, to) et charge leurs vignettes en arrière-plan. */
    private fun addRows(from: Int, to: Int) {
        val day = SimpleDateFormat("EEE d MMM yyyy · HH:mm", Locale.FRANCE)
        val thumbs = mutableListOf<Pair<RemoteRides.Entry, android.widget.ImageView>>()
        for (e in rides.subList(from, to)) {
            val s = e.summary
            val bike = s.bike?.let { "$it · " } ?: ""
            val summary = "$bike${Fmt.km(s.distanceM)} · ${Fmt.duration(s.movingS)} · ${Fmt.int(s.gainM)} m D+ · ${Fmt.dec(s.avgKmh)} km/h"
            val item = listItem(day.format(java.util.Date(s.startMs)).replaceFirstChar { it.uppercase() }, summary) {
                startActivity(Intent(this, RideDetailActivity::class.java).putExtra("name", s.name))
            }
            // Petite marque de source : Spoor, Strava, Komoot (toutes celles où figure la sortie).
            item.addView(TextView(this).apply {
                text = (listOfNotNull(e.title?.takeIf { e.remoteOnly }) + e.sources.map { it.label }).joinToString(" · ")
                textSize = 12f
                setTextColor(SPOOR_ORANGE)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val r = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            val thumb = android.widget.ImageView(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
            r.addView(thumb, LinearLayout.LayoutParams(dp(96), dp(72)).apply { setMargins(0, 0, dp(12), 0) })
            r.add(item, 1f)
            r.setOnClickListener { item.performClick() }
            rows.add(r)
            thumbs += e to thumb
        }
        // Vignettes des traces, une par une en arrière-plan (gardées en cache ensuite).
        val w = dp(96); val h = dp(72)
        thread {
            for ((e, v) in thumbs) {
                if (isDestroyed) break
                val bmp = runCatching { thumbnail(e, w, h) }.getOrNull() ?: continue
                main.post { if (!isDestroyed) v.setImageBitmap(bmp) }
            }
        }
    }

    /** Vignette : GPX local, sinon tracé simplifié Strava, sinon tracé Komoot téléchargé une fois. */
    private fun thumbnail(e: RemoteRides.Entry, w: Int, h: Int): android.graphics.Bitmap? {
        val n = e.summary.name
        return RideTrack.cachedThumbnail(this, n, w, h) {
            Rides.file(this, n)?.let { RideTrack.load(it) }
                ?: RemoteRides.polyline(this, n)?.let { p -> Strava.decodePolyline(p).let { (la, lo) -> if (la.size > 1) RideTrack.fromPoints(la, lo, null) else null } }
                ?: if (n.startsWith("komoot-")) RideTrack.load(RemoteRides.download(this, e.summary, e.title)) else null
        }
    }

    private fun stat(value: String, label: String): LinearLayout = column().apply {
        setPadding(0, 0, 0, 0)
        add(TextView(context).apply {
            text = value
            textSize = 22f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        })
        add(text(label, 13f).apply { alpha = 0.7f })
    }
}

private const val PAGE = 30

/** Mise en forme des chiffres des sorties. */
object Fmt {
    fun km(m: Double): String = if (m >= 100_000) "${int(m / 1000)} km" else "${dec(m / 1000)} km"
    fun dec(v: Double): String = String.format(Locale.FRANCE, "%.1f", v)
    fun int(v: Double): String = String.format(Locale.FRANCE, "%,d", Math.round(v)).replace(' ', ' ').replace(' ', ' ')
    fun duration(s: Long): String = String.format(Locale.FRANCE, "%d h %02d", s / 3600, (s % 3600) / 60)
}
