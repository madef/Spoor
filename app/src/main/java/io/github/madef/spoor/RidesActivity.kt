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
 * Sorties (Spoor, Strava, Komoot, sans doublon, tous sports) : filtre par sport, histogramme des km par semaine, mois ou année,
 * un appui sur une barre choisit la période ; totaux et liste de cette période, par paquets de 30.
 */
class RidesActivity : Activity() {

    private enum class Period(val label: String) { WEEK("Semaine"), MONTH("Mois"), YEAR("Année") }

    private val main = Handler(Looper.getMainLooper())
    private var rides: List<RemoteRides.Entry> = emptyList()
    private var shown = PAGE
    private var syncing = false
    private var syncErrors: List<String> = emptyList()
    private var period = Period.MONTH
    private var filter = ListFilter()
    /** Sport affiché (nul : tous) ; gardé tant que l'appli vit, pour le retrouver en revenant. */
    private var sport: Sport? get() = chosenSport; set(v) { chosenSport = v }
    private val dayFmt = SimpleDateFormat("EEEE d MMMM yyyy", Locale.FRANCE)

    private val settings by lazy { Settings(this) }
    private fun matches(e: RemoteRides.Entry): Boolean = filter.matches(e.summary.distanceM,
        listOf(e.summary.kind.label, RideNames.of(settings, e.summary, e.title.takeIf { e.remoteOnly }), e.title, e.summary.bike, dayFmt.format(java.util.Date(e.summary.startMs))) + e.sources.map { it.label })
    private lateinit var tabs: LinearLayout
    private lateinit var sports: LinearLayout
    private lateinit var totals: LinearLayout
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = column()
        tabs = root.add(row()) as LinearLayout
        // Filtre par sport : une rangée qui défile, cachée tant qu'il n'y a que du vélo.
        sports = row()
        root.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(sports)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        // Recherche et filtre de distance, repliés par défaut.
        val filterBox = column().apply { setPadding(0, 0, 0, 0); visibility = android.view.View.GONE }
        filterBox.add(filterBar("Rechercher un nom, un vélo, une date") { filter = it; shown = PAGE; render() })
        root.add(text("Rechercher et filtrer", 14f).apply {
            setTextColor(SPOOR_ORANGE)
            setPadding(0, dp(8), 0, dp(4))
            setOnClickListener {
                val open = filterBox.visibility != android.view.View.VISIBLE
                filterBox.visibility = if (open) android.view.View.VISIBLE else android.view.View.GONE
                text = if (open) "Masquer la recherche" else "Rechercher et filtrer"
            }
        })
        root.add(filterBox)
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
            tabs.add(choiceButton(p.label, p == period) {
                // Depuis « Année » : l'année courante revient sur aujourd'hui, une autre sur son début.
                if (period == Period.YEAR && year == Calendar.getInstance(Locale.FRANCE).get(Calendar.YEAR)) selStart = System.currentTimeMillis()
                period = p; shown = PAGE; renderTabs(); render()
            }, 1f)
        }
    }

    /** Une période du graphique : [start, end[ en ms, et son libellé sous la barre. */
    private class Bucket(val start: Long, val end: Long, val label: String)

    /** Année affichée par le graphique (semaines et mois), et début de la période choisie. */
    private var year = Calendar.getInstance(Locale.FRANCE).get(Calendar.YEAR)
    private var selStart = System.currentTimeMillis()

    private fun cal(): Calendar = Calendar.getInstance(Locale.FRANCE).apply {
        firstDayOfWeek = Calendar.MONDAY
        minimalDaysInFirstWeek = 4 // semaines ISO
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }

    private fun buckets(): List<Bucket> {
        val out = ArrayList<Bucket>()
        when (period) {
            Period.MONTH -> {
                val letters = "JFMAMJJASOND"
                for (m in 0..11) {
                    val c = cal(); c.set(year, m, 1)
                    val start = c.timeInMillis
                    c.add(Calendar.MONTH, 1)
                    out += Bucket(start, c.timeInMillis, letters[m].toString())
                }
            }
            Period.WEEK -> {
                val c = cal()
                c.setWeekDate(year, 1, Calendar.MONDAY)
                var lastMonth = -1
                while (c.weekYear == year) {
                    val start = c.timeInMillis
                    // Initiale du mois sous la première semaine qui y commence.
                    val m = c.get(Calendar.MONTH)
                    val label = if (m != lastMonth) "JFMAMJJASOND"[m].toString().also { lastMonth = m } else ""
                    c.add(Calendar.DAY_OF_MONTH, 7)
                    out += Bucket(start, c.timeInMillis, label)
                }
            }
            Period.YEAR -> {
                val now = Calendar.getInstance(Locale.FRANCE).get(Calendar.YEAR)
                val first = rides.minOfOrNull { it.summary.startMs }?.let { cal().apply { timeInMillis = it }.get(Calendar.YEAR) } ?: now
                for (y in maxOf(first, now - 15)..now) {
                    val c = cal(); c.set(y, 0, 1)
                    val start = c.timeInMillis
                    c.add(Calendar.YEAR, 1)
                    out += Bucket(start, c.timeInMillis, if (now - first > 6) "'" + (y % 100).toString().padStart(2, '0') else y.toString())
                }
            }
        }
        return out
    }

    /** Période choisie : celle qui contient selStart, sinon la plus proche. */
    private fun selected(bs: List<Bucket>): Int {
        val i = bs.indexOfFirst { selStart >= it.start && selStart < it.end }
        if (i >= 0) return i
        return if (bs.isNotEmpty() && selStart < bs.first().start) 0 else bs.lastIndex
    }

    private fun periodTitle(b: Bucket): String = when (period) {
        Period.WEEK -> "SEMAINE DU " + SimpleDateFormat("d MMM yyyy", Locale.FRANCE).format(java.util.Date(b.start)).uppercase(Locale.FRANCE)
        Period.MONTH -> SimpleDateFormat("MMMM yyyy", Locale.FRANCE).format(java.util.Date(b.start)).uppercase(Locale.FRANCE)
        Period.YEAR -> SimpleDateFormat("yyyy", Locale.FRANCE).format(java.util.Date(b.start))
    }

    private fun periodName(b: Bucket): String = when (period) {
        Period.WEEK -> "DE LA SEMAINE"
        Period.MONTH -> "DE " + SimpleDateFormat("MMMM", Locale.FRANCE).format(java.util.Date(b.start)).uppercase(Locale.FRANCE)
        Period.YEAR -> "DE " + SimpleDateFormat("yyyy", Locale.FRANCE).format(java.util.Date(b.start))
    }

    /** Sorties de la période choisie, affichées dans la liste. */
    private var visible: List<RemoteRides.Entry> = emptyList()

    /** « Tout » puis un bouton par sport présent dans les sorties, avec son icône et son nombre. */
    private fun renderSports() {
        sports.removeAllViews()
        val counts = rides.groupingBy { it.summary.kind }.eachCount()
        if (sport != null && sport !in counts.keys) sport = null
        (sports.parent as android.view.View).visibility = if (counts.size > 1) android.view.View.VISIBLE else android.view.View.GONE
        if (counts.size <= 1) return
        fun chip(label: String, value: Sport?) {
            sports.addView(choiceButton(label, sport == value) { sport = value; shown = PAGE; render() },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        }
        chip("Tout", null)
        for (k in Sport.entries) counts[k]?.let { chip("${k.icon} ${k.label} · $it", k) }
    }

    private fun render() {
        val bs = buckets()
        val sel = selected(bs)
        val cur = bs[sel]
        if (selStart !in cur.start until cur.end) selStart = cur.start
        renderSports()
        val ofSport = sport?.let { k -> rides.filter { it.summary.kind == k } } ?: rides
        val base = if (filter.active) ofSport.filter { matches(it) } else ofSport
        val inPeriod = base.map { it.summary }.filter { it.startMs >= cur.start && it.startMs < cur.end }
        // Avec un filtre, la liste couvre toutes les périodes ; sinon, la période choisie.
        visible = if (filter.active) base else base.filter { it.summary.startMs >= cur.start && it.summary.startMs < cur.end }

        totals.removeAllViews()
        // ‹ › avancent d'une barre (et passent à l'année voisine au bout) ; l'année se choisit d'un appui.
        val nav = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        val now0 = System.currentTimeMillis()
        val canNext = if (sel < bs.lastIndex) bs[sel + 1].start <= now0 else period != Period.YEAR && year < Calendar.getInstance(Locale.FRANCE).get(Calendar.YEAR)
        val canPrev = sel > 0 || period != Period.YEAR
        nav.add(choiceButton("‹", false) { step(-1) }.apply { isEnabled = canPrev; alpha = if (canPrev) 1f else 0.3f })
        val label = if (period == Period.YEAR) "Choisir une année" else year.toString()
        nav.add(text("$label ▾", 18f, bold = true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { pickYear() }
        }, 1f)
        nav.add(choiceButton("›", false) { step(1) }.apply { isEnabled = canNext; alpha = if (canNext) 1f else 0.3f })
        totals.add(nav)
        val km = bs.map { b -> base.sumOf { if (it.summary.startMs >= b.start && it.summary.startMs < b.end) it.summary.distanceM else 0.0 } }
        val now = System.currentTimeMillis()
        totals.addView(BarsView(this, km.toDoubleArray(), bs.map { it.label }, sel, bs.map { it.start > now }.toBooleanArray()) { i ->
            selStart = bs[i].start
            if (period == Period.YEAR) year = cal().apply { timeInMillis = bs[i].start }.get(Calendar.YEAR)
            shown = PAGE; render()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(150)).apply { topMargin = dp(8) })

        totals.add(section(periodTitle(cur)))
        val r = row()
        r.add(stat(Fmt.km(inPeriod.sumOf { it.distanceM }), "distance"), 1f)
        r.add(stat(Fmt.duration(inPeriod.sumOf { it.movingS }), "en mouvement"), 1f)
        r.add(stat("${Fmt.int(inPeriod.sumOf { it.gainM })} m", "dénivelé"), 1f)
        totals.add(r)
        totals.add(text("${inPeriod.size} sortie${if (inPeriod.size > 1) "s" else ""}", 14f).apply { alpha = 0.7f })

        list.removeAllViews()
        list.add(section(if (filter.active) "${filter.label().uppercase(Locale.FRANCE)} · ${visible.size} SORTIE${if (visible.size > 1) "S" else ""}"
            else "SORTIES ${periodName(cur)} · ${visible.size}"))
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
        if (visible.isEmpty()) {
            list.add(text(if (filter.active) "Aucune sortie ne correspond." else "Aucune sortie sur cette période.", 15f).apply { alpha = 0.7f })
            return
        }
        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.add(rows)
        more = button("") { addRows(shown, minOf(visible.size, shown + PAGE)); shown = minOf(visible.size, shown + PAGE); updateMore() }
        list.add(more)
        addRows(0, minOf(visible.size, shown))
        updateMore()
    }

    private fun thisYear() = Calendar.getInstance(Locale.FRANCE).get(Calendar.YEAR)

    /** Barre précédente ou suivante ; au bout de l'année, passe à la dernière ou première barre de l'année voisine. */
    private fun step(d: Int) {
        val bs = buckets()
        val i = selected(bs) + d
        when {
            i in bs.indices -> {
                selStart = bs[i].start
                if (period == Period.YEAR) year = cal().apply { timeInMillis = selStart }.get(Calendar.YEAR)
            }
            period == Period.YEAR -> return
            else -> {
                year += d
                val nb = buckets()
                selStart = (if (d < 0) nb.last() else nb.first()).start
            }
        }
        shown = PAGE
        render()
    }

    /** Liste des années (de la première sortie à aujourd'hui) pour en choisir une. */
    private fun pickYear() {
        val now = thisYear()
        val first = rides.minOfOrNull { it.summary.startMs }?.let { cal().apply { timeInMillis = it }.get(Calendar.YEAR) } ?: now
        val years = (now downTo first).toList()
        android.app.AlertDialog.Builder(this)
            .setTitle("Année")
            .setItems(years.map { it.toString() }.toTypedArray()) { _, w ->
                val bs = buckets()
                val idx = selected(bs)
                year = years[w]
                val nb = buckets()
                // Même mois ou même semaine dans l'année choisie (sans dépasser aujourd'hui) ; en « Année », l'année elle-même.
                selStart = if (period == Period.YEAR) cal().apply { set(year, 0, 1) }.timeInMillis
                else nb[idx.coerceIn(0, nb.lastIndex)].start.coerceAtMost(System.currentTimeMillis())
                shown = PAGE
                render()
            }
            .show()
    }

    private lateinit var rows: LinearLayout
    private lateinit var more: Button

    private fun updateMore() {
        val left = visible.size - shown
        more.visibility = if (left > 0) android.view.View.VISIBLE else android.view.View.GONE
        more.text = "Afficher ${minOf(left, PAGE)} de plus ($left restantes)"
    }

    /** Ajoute les lignes [from, to) et charge leurs vignettes en arrière-plan. */
    private fun addRows(from: Int, to: Int) {
        val day = SimpleDateFormat("EEE d MMM yyyy · HH:mm", Locale.FRANCE)
        val thumbs = mutableListOf<Pair<RemoteRides.Entry, android.widget.ImageView>>()
        for (e in visible.subList(from, to)) {
            val s = e.summary
            val bike = s.bike?.let { "$it · " } ?: ""
            val summary = when {
                // Sans distance (renforcement, yoga…) : la durée seule.
                s.distanceM < 50 -> Fmt.duration(maxOf(s.movingS, s.totalS))
                // À pied : l'allure plutôt que la vitesse.
                s.kind.onFoot -> "${Fmt.km(s.distanceM)} · ${Fmt.duration(s.movingS)} · ${Fmt.int(s.gainM)} m D+ · ${Fmt.pace(s.distanceM, s.movingS)}"
                else -> "$bike${Fmt.km(s.distanceM)} · ${Fmt.duration(s.movingS)} · ${Fmt.int(s.gainM)} m D+ · ${Fmt.dec(s.avgKmh)} km/h"
            }
            val item = listItem(day.format(java.util.Date(s.startMs)).replaceFirstChar { it.uppercase() }, summary) {
                startActivity(Intent(this, RideDetailActivity::class.java).putExtra("name", s.name))
            }
            // Petite marque de source : Spoor, Strava, Komoot (toutes celles où figure la sortie).
            item.addView(TextView(this).apply {
                text = (listOf(RideNames.of(settings, s, e.title.takeIf { e.remoteOnly })) + e.sources.map { it.label }).joinToString(" · ")
                textSize = 12f
                setTextColor(SPOOR_ORANGE)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val r = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            val thumb = android.widget.ImageView(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
            // L'icône du sport en bas de la vignette : vélo, coureur, marcheur… d'un coup d'œil.
            val frame = android.widget.FrameLayout(this)
            frame.addView(thumb, android.widget.FrameLayout.LayoutParams(dp(96), dp(72)))
            frame.addView(TextView(this).apply {
                text = s.kind.icon
                textSize = 15f
                contentDescription = s.kind.label
                setPadding(dp(4), dp(1), dp(4), dp(1))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.argb(0xB0, 0, 0, 0))
                    cornerRadius = dp(8).toFloat()
                }
            }, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM or android.view.Gravity.START).apply { setMargins(dp(3), 0, 0, dp(3)) })
            r.addView(frame, LinearLayout.LayoutParams(dp(96), dp(72)).apply { setMargins(0, 0, dp(12), 0) })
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

/** Sport choisi dans le filtre des sorties (nul : tous). */
private var chosenSport: Sport? = null

/** Histogramme des km par période ; un appui choisit la période. Les périodes à venir sont grisées. */
private class BarsView(
    context: android.content.Context, val values: DoubleArray, val labels: List<String>, val selected: Int,
    val future: BooleanArray, val onPick: (Int) -> Unit,
) : android.view.View(context) {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val dim = android.graphics.Color.rgb(0x5A, 0x3A, 0x1A)
    private val muted = android.graphics.Color.rgb(0x9A, 0x95, 0x8F)
    private val density = resources.displayMetrics.density

    override fun onDraw(c: android.graphics.Canvas) {
        val n = values.size
        if (n == 0) return
        val labelH = 18 * density
        val valueH = 16 * density
        val slot = width.toFloat() / n
        val gap = if (slot > 12 * density) 4 * density else 1.5f * density
        val max = values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val top = valueH
        val h = height - labelH - top
        paint.textAlign = android.graphics.Paint.Align.CENTER
        for (i in 0 until n) {
            val x0 = i * slot + gap / 2
            val x1 = (i + 1) * slot - gap / 2
            val bh = if (values[i] > 0) maxOf(3 * density, (values[i] / max * h).toFloat()) else 1 * density
            paint.color = when { i == selected -> SPOOR_ORANGE; future[i] -> android.graphics.Color.rgb(0x26, 0x1A, 0x0E); else -> dim }
            c.drawRoundRect(x0, top + h - bh, x1, top + h, 2 * density, 2 * density, paint)
            if (labels[i].isNotEmpty()) {
                paint.color = if (i == selected) SPOOR_ORANGE else muted
                paint.textSize = 12 * density
                c.drawText(labels[i], (x0 + x1) / 2, height - 4 * density, paint)
            }
        }
        // Distance de la barre choisie, au-dessus d'elle.
        if (selected in 0 until n && values[selected] > 0) {
            paint.color = SPOOR_ORANGE
            paint.textSize = 12 * density
            val bh = maxOf(3 * density, (values[selected] / max * h).toFloat())
            val cx = ((selected + 0.5f) * slot).coerceIn(20 * density, width - 20 * density)
            c.drawText("${Math.round(values[selected] / 1000)} km", cx, top + h - bh - 4 * density, paint)
        }
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (e.action == android.view.MotionEvent.ACTION_DOWN) return true
        if (e.action == android.view.MotionEvent.ACTION_UP && values.isNotEmpty()) {
            val i = (e.x / (width.toFloat() / values.size)).toInt().coerceIn(0, values.size - 1)
            if (i != selected) onPick(i)
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}

/** Mise en forme des chiffres des sorties. */
object Fmt {
    fun km(m: Double): String = if (m >= 100_000) "${int(m / 1000)} km" else "${dec(m / 1000)} km"
    fun dec(v: Double): String = String.format(Locale.FRANCE, "%.1f", v)
    fun int(v: Double): String = String.format(Locale.FRANCE, "%,d", Math.round(v)).replace(' ', ' ').replace(' ', ' ')
    /** Allure à pied : « 5:42 /km ». */
    fun pace(distanceM: Double, movingS: Long): String {
        if (distanceM < 50 || movingS <= 0) return "—"
        val s = Math.round(movingS / (distanceM / 1000))
        return String.format(Locale.FRANCE, "%d:%02d /km", s / 60, s % 60)
    }
    fun duration(s: Long): String = String.format(Locale.FRANCE, "%d h %02d", s / 3600, (s % 3600) / 60)
}
