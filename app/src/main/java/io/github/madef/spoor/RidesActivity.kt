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

/** Liste des sorties, avec les totaux de la semaine, du mois ou de l'année. Pas de carte pour l'instant. */
class RidesActivity : Activity() {

    private enum class Period(val label: String) { WEEK("Semaine"), MONTH("Mois"), YEAR("Année") }

    private val main = Handler(Looper.getMainLooper())
    private var rides: List<RideSummary> = emptyList()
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
        thread {
            val loaded = runCatching { Rides.list(this) }.getOrDefault(emptyList())
            main.post {
                if (isDestroyed) return@post
                rides = loaded
                render()
            }
        }
    }

    private fun renderTabs() {
        tabs.removeAllViews()
        for (p in Period.entries) {
            tabs.add(Button(this).apply {
                text = p.label
                isAllCaps = false
                alpha = if (p == period) 1f else 0.5f
                setOnClickListener { period = p; renderTabs(); render() }
            }, 1f)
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
        val inPeriod = rides.filter { it.startMs >= periodStart() }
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
        if (rides.isEmpty()) {
            list.add(text("Aucune sortie pour l'instant. Chaque sortie terminée apparaîtra ici.", 15f))
            return
        }
        val day = SimpleDateFormat("EEE d MMM yyyy · HH:mm", Locale.FRANCE)
        val thumbs = mutableListOf<Pair<String, android.widget.ImageView>>()
        for (s in rides) {
            val bike = s.bike?.let { "$it · " } ?: ""
            val summary = "$bike${Fmt.km(s.distanceM)} · ${Fmt.duration(s.movingS)} · ${Fmt.int(s.gainM)} m D+ · ${Fmt.dec(s.avgKmh)} km/h"
            val item = listItem(day.format(java.util.Date(s.startMs)).replaceFirstChar { it.uppercase() }, summary) {
                startActivity(Intent(this, RideDetailActivity::class.java).putExtra("name", s.name))
            }
            val r = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            val thumb = android.widget.ImageView(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
            r.addView(thumb, LinearLayout.LayoutParams(dp(96), dp(72)).apply { setMargins(0, 0, dp(12), 0) })
            r.add(item, 1f)
            r.setOnClickListener { item.performClick() }
            list.add(r)
            thumbs += s.name to thumb
        }
        // Vignettes des traces, une par une en arrière-plan (gardées en cache ensuite).
        val w = dp(96); val h = dp(72)
        thread {
            for ((n, v) in thumbs) {
                if (isDestroyed) break
                val bmp = runCatching { RideTrack.thumbnail(this, n, w, h) }.getOrNull() ?: continue
                main.post { if (!isDestroyed) v.setImageBitmap(bmp) }
            }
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

/** Mise en forme des chiffres des sorties. */
object Fmt {
    fun km(m: Double): String = if (m >= 100_000) "${int(m / 1000)} km" else "${dec(m / 1000)} km"
    fun dec(v: Double): String = String.format(Locale.FRANCE, "%.1f", v)
    fun int(v: Double): String = String.format(Locale.FRANCE, "%,d", Math.round(v)).replace(' ', ' ').replace(' ', ' ')
    fun duration(s: Long): String = String.format(Locale.FRANCE, "%d h %02d", s / 3600, (s % 3600) / 60)
}
