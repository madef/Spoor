package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Météo du parcours : carte du vent (tracé coloré de face / de côté / de dos, pluie surlignée),
 * choix de la meilleure heure de départ, et profil météo en second onglet.
 * [EXTRA_KEY] = clé TrackCache (« route:<id> », « komoot:<id> », « strava:<id> »).
 */
class WeatherActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var settings: Settings
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private lateinit var content: LinearLayout
    private var track: RideTrack? = null
    private var forecast: RouteWeather.Forecast? = null
    private var departMs = 0L
    private var avgKmh = 22.0
    private var avgFromPlan = false
    private var showProfile = false

    private val orange = Color.rgb(0xFF, 0x8A, 0x1F)
    private val dim = Color.rgb(0x9A, 0x52, 0x0F)
    private val light = Color.rgb(0xEF, 0xE6, 0xDD)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = intent.getStringExtra(EXTRA_KEY) ?: return finish()
        title = "Météo · " + (intent.getStringExtra(EXTRA_NAME) ?: "itinéraire")
        settings = Settings(this)
        avgKmh = settings.weatherSpeedKmh.toDouble()
        // Départ par défaut : la prochaine heure pleine.
        departMs = Calendar.getInstance().apply {
            add(Calendar.HOUR_OF_DAY, 1); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        root = column()
        root.setBackgroundColor(Color.BLACK)
        status = root.add(label("Lecture du tracé…", 15f, light)) as TextView
        content = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(root) })

        val plannedS = intent.getLongExtra(EXTRA_DURATION_S, 0L)
        thread(name = "meteo-parcours") {
            val result = runCatching {
                val t = TrackCache.get(this, key) ?: error("tracé introuvable")
                status("Prévision Open-Meteo…")
                t to RouteWeather.fetch(t)
            }
            main.post {
                if (isDestroyed) return@post
                result.onFailure { status.text = "Météo indisponible : ${it.message}\nIl faut du réseau pour la prévision." }
                result.onSuccess { (t, f) ->
                    track = t; forecast = f
                    if (plannedS > 0 && t.lengthM > 0) { avgKmh = t.lengthM / plannedS * 3.6; avgFromPlan = true }
                    render()
                }
            }
        }
    }

    private fun status(s: String) = main.post { if (!isDestroyed) status.text = s }

    private fun render() {
        val t = track ?: return
        val f = forecast ?: return
        val plan = RouteWeather.plan(t, f, departMs, avgKmh)
        status.text = ""
        status.visibility = View.GONE
        content.removeAllViews()

        // Départ et vitesse.
        val ctl = row()
        ctl.add(chip(dayFmt.format(Date(departMs)) + " · " + hourFmt.format(Date(departMs)), orange, true) { pickDeparture() })
        ctl.add(chip("${avgKmh.roundToInt()} km/h" + if (avgFromPlan) " (prévu)" else "", orange, true) { pickSpeed() })
        content.add(ctl)

        // Meilleure heure de départ ce jour-là.
        content.add(small("HEURE DE DÉPART · NOTE SUR 10"))
        content.add(bestHours(t, f))

        val tabs = row()
        tabs.add(choiceButton("Carte du vent", !showProfile) { showProfile = false; render() }, 1f)
        tabs.add(choiceButton("Profil météo", showProfile) { showProfile = true; render() }, 1f)
        content.addView(tabs, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        if (showProfile) renderProfile(t, plan) else renderMap(t, plan)

        if (plan.beyond) content.add(label("Une partie du parcours tombe après la fin de la prévision (7 jours) : la dernière heure connue est reprise.", 13f, orange))
        val hoursAhead = (departMs - System.currentTimeMillis()) / 3_600_000.0
        if (hoursAhead > 72) content.add(label("Départ dans plus de 3 jours : prévision incertaine.", 13f, orange))
        content.add(label("Prévision Open-Meteo, demandée à l'ouverture de cet écran. Heures de passage estimées à ${avgKmh.roundToInt()} km/h de moyenne, plus lent en montée. " +
            "Ressenti : température avec le vent vu par le cycliste (ta vitesse + vent de face).", 12f, light).apply { alpha = 0.6f; setPadding(0, dp(16), 0, 0) })
    }

    private fun renderMap(t: RideTrack, plan: RouteWeather.Plan) {
        val colors = plan.colors()
        val coloring = RideTrack.Coloring(colors, listOf(
            RouteWeather.FACE to "de face", RouteWeather.SIDE to "de côté", RouteWeather.BACK to "dans le dos", RouteWeather.RAIN to "pluie",
        ))
        val map = TrackMapView(this, interactive = true).apply {
            track = t
            this.coloring = coloring
            highlight = plan.raining().takeIf { r -> r.any { it } }
            labels = (0..4).map { k ->
                val i = (t.size - 1) * k / 4
                i to "${hourFmt.format(Date(plan.passMs[i]))} · ${plan.temp[i].roundToInt()}°"
            }
            val mid = t.size / 2
            windFromDeg = plan.windFrom[mid]
            windText = "vent ${plan.windKmh[mid].roundToInt()} km/h"
        }
        content.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(340)).apply { topMargin = dp(8) })
        content.add(label("Pincer pour zoomer, double appui pour tout voir. Appui sur le tracé : détail du point.", 12f, light).apply { alpha = 0.6f })
        val pointInfo = content.add(label("", 13f, light)) as TextView
        map.onSelect = { i -> pointInfo.text = if (i >= 0) describe(t, plan, i) else "" }
        content.addView(trackLegend(coloring, dark = true), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        // Trois chiffres.
        val step = { i: Int -> if (i > 0) t.cum[i] - t.cum[i - 1] else 0.0 }
        var faceM = 0.0; var backM = 0.0; var rainM = 0.0
        for (i in 0 until t.size) {
            if (plan.head[i] > RouteWeather.HEAD_KMH) faceM += step(i)
            if (plan.head[i] < -RouteWeather.HEAD_KMH) backM += step(i)
            if (plan.rain[i] >= RouteWeather.RAIN_MMH) rainM += step(i)
        }
        val tmin = plan.temp.filter { !it.isNaN() }.minOrNull() ?: Double.NaN
        val tmax = plan.temp.filter { !it.isNaN() }.maxOrNull() ?: Double.NaN
        val fmin = plan.feel.filter { !it.isNaN() }.minOrNull() ?: Double.NaN
        val r = row()
        r.add(stat("VENT DE FACE", "${(faceM / 1000).roundToInt()} km", "dans le dos : ${(backM / 1000).roundToInt()} km"), 1f)
        r.add(stat("PLUIE", "${(rainM / 1000).roundToInt()} km", if (rainM > 0) "sur le parcours" else "aucune prévue"), 1f)
        r.add(stat("TEMPÉRATURE", "${tmin.roundToInt()}→${tmax.roundToInt()} °C", "ressenti mini ${fmin.roundToInt()} °C"), 1f)
        content.addView(r, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        content.add(small("À RETENIR"))
        keyPoints(t, plan).forEach { (color, title, sub) ->
            val line = row().apply { setPadding(0, dp(6), 0, dp(6)); gravity = Gravity.CENTER_VERTICAL }
            line.addView(View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) } },
                LinearLayout.LayoutParams(dp(10), dp(10)).apply { setMargins(0, 0, dp(10), 0) })
            val col = column().apply { setPadding(0, 0, 0, 0) }
            col.add(label(title, 15f, light).apply { setPadding(0, 0, 0, 0) })
            col.add(label(sub, 13f, light).apply { alpha = 0.6f; setPadding(0, 0, 0, 0) })
            line.add(col, 1f)
            content.add(line)
        }
    }

    private fun renderProfile(t: RideTrack, plan: RouteWeather.Plan) {
        val view = WeatherProfileView(this).apply { track = t; this.plan = plan }
        content.addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(320)).apply { topMargin = dp(12) })
        val info = content.add(label("Glisse le doigt sur le profil pour lire un point.", 14f, light)) as TextView
        view.onSelect = { i -> info.text = describe(t, plan, i) }
        val lg = row().apply { setPadding(0, dp(6), 0, 0) }
        lg.add(label("━ température", 12f, Color.rgb(0xFF, 0xB0, 0x2E)).apply { setPadding(0, 0, dp(12), 0) })
        lg.add(label("┅ ressenti à vélo", 12f, Color.rgb(0xFF, 0x5A, 0x1F)).apply { setPadding(0, 0, dp(12), 0) })
        lg.add(label("↑ = vent de face", 12f, light))
        content.add(lg)
    }

    private fun describe(t: RideTrack, plan: RouteWeather.Plan, i: Int): String {
        val parts = mutableListOf("km ${Fmt.dec(t.cum[i] / 1000)} · passage à ${hourFmt.format(Date(plan.passMs[i]))}")
        if (!t.profile[i].isNaN()) parts[0] += " · ${t.profile[i].roundToInt()} m"
        val wind = "Vent ${plan.windKmh[i].roundToInt()} km/h ${RouteWeather.sideLabel(plan.relative(i))}"
        val temp = "${plan.temp[i].roundToInt()} °C, ressenti ${plan.feel[i].roundToInt()} °C"
        val rain = if (plan.rain[i] >= 0.05) "pluie ${Fmt.dec(plan.rain[i])} mm/h" else "pas de pluie"
        return parts[0] + "\n" + wind + " · " + temp + " · " + rain
    }

    /** Plus long tronçon de vent de face, pluie, point le plus froid. */
    private fun keyPoints(t: RideTrack, plan: RouteWeather.Plan): List<Triple<Int, String, String>> {
        val out = mutableListOf<Triple<Int, String, String>>()
        var best: IntRange? = null; var start = -1
        for (i in 0..t.size) {
            val face = i < t.size && plan.head[i] > RouteWeather.HEAD_KMH
            if (face && start < 0) start = i
            if (!face && start >= 0) {
                val r = start until i
                if (best == null || t.cum[r.last] - t.cum[r.first] > t.cum[best.last] - t.cum[best.first]) best = r
                start = -1
            }
        }
        best?.takeIf { t.cum[it.last] - t.cum[it.first] > 2000 }?.let { r ->
            val maxHead = r.maxOf { plan.head[it] }
            out += Triple(RouteWeather.FACE, "Vent de face km ${(t.cum[r.first] / 1000).roundToInt()}–${(t.cum[r.last] / 1000).roundToInt()}",
                "${hourFmt.format(Date(plan.passMs[r.first]))}–${hourFmt.format(Date(plan.passMs[r.last]))} · jusqu'à ${maxHead.roundToInt()} km/h dans l'axe")
        }
        val wet = (0 until t.size).filter { plan.rain[it] >= RouteWeather.RAIN_MMH }
        if (wet.isNotEmpty()) {
            out += Triple(RouteWeather.RAIN, "Pluie entre les km ${(t.cum[wet.first()] / 1000).roundToInt()} et ${(t.cum[wet.last()] / 1000).roundToInt()}",
                "${hourFmt.format(Date(plan.passMs[wet.first()]))}–${hourFmt.format(Date(plan.passMs[wet.last()]))} · jusqu'à ${Fmt.dec(wet.maxOf { plan.rain[it] })} mm/h")
        } else out += Triple(RouteWeather.BACK, "Pas de pluie prévue", "sur tout le parcours")
        val cold = (0 until t.size).filter { !plan.feel[it].isNaN() }.minByOrNull { plan.feel[it] }
        if (cold != null) out += Triple(Color.rgb(0xFF, 0xB0, 0x2E), "Plus froid au km ${(t.cum[cold] / 1000).roundToInt()}",
            "${hourFmt.format(Date(plan.passMs[cold]))} · ${plan.temp[cold].roundToInt()} °C, ressenti ${plan.feel[cold].roundToInt()} °C à vélo")
        return out
    }

    /** Une pastille par heure de départ (5 h – 20 h) du jour choisi, avec sa note ; la meilleure en vert. */
    private fun bestHours(t: RideTrack, f: RouteWeather.Forecast): View {
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val day = Calendar.getInstance().apply { timeInMillis = departMs; set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        val now = System.currentTimeMillis()
        val options = (5..20).mapNotNull { h ->
            val ms = (day.clone() as Calendar).apply { set(Calendar.HOUR_OF_DAY, h) }.timeInMillis
            if (ms < now - 3_600_000 || ms / 1000 > f.lastS) null else ms to RouteWeather.plan(t, f, ms, avgKmh)
        }
        val bestMs = options.filter { !it.second.beyond }.maxByOrNull { it.second.score() }?.first
        val current = Calendar.getInstance().apply { timeInMillis = departMs }
        options.forEach { (ms, p) ->
            val h = Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.HOUR_OF_DAY)
            val selected = h == current.get(Calendar.HOUR_OF_DAY)
            val color = if (ms == bestMs) RouteWeather.BACK else if (selected) orange else Color.rgb(0xA6, 0x95, 0x88)
            bar.addView(chip("$h h · ${p.score()}/10", color, selected) {
                departMs = (Calendar.getInstance().apply { timeInMillis = departMs; set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, 0) }).timeInMillis
                render()
            })
        }
        if (options.isEmpty()) bar.addView(label("Pas de prévision pour ce jour.", 13f, light))
        return HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bar) }
    }

    private fun pickDeparture() {
        val c = Calendar.getInstance().apply { timeInMillis = departMs }
        DatePickerDialog(this, { _, y, m, d ->
            TimePickerDialog(this, { _, h, min ->
                departMs = Calendar.getInstance().apply { set(y, m, d, h, min, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
                render()
            }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), true).show()
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).apply {
            datePicker.minDate = System.currentTimeMillis() - 1000
            datePicker.maxDate = System.currentTimeMillis() + 6L * 24 * 3_600_000
        }.show()
    }

    private fun pickSpeed() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(avgKmh.roundToInt().toString())
            setSelection(text.length)
        }
        AlertDialog.Builder(this).setTitle("Vitesse moyenne prévue (km/h)")
            .setMessage("Sert à calculer l'heure de passage à chaque point. Plus lent en montée, plus rapide en descente.")
            .setView(column().apply { addView(input) })
            .setPositiveButton("OK") { _, _ ->
                input.text.toString().toIntOrNull()?.takeIf { it in 5..60 }?.let {
                    avgKmh = it.toDouble(); avgFromPlan = false; settings.weatherSpeedKmh = it; render()
                }
            }
            .setNegativeButton("Annuler", null).show()
    }

    // --- petits éléments d'interface sur fond noir ---

    private fun label(s: String, size: Float, color: Int): TextView = text(s, size).apply { setTextColor(color) }

    private fun small(s: String): TextView = TextView(this).apply {
        text = s; textSize = 11f; letterSpacing = 0.1f; setTextColor(dim); setPadding(0, dp(14), 0, dp(4))
    }

    private fun chip(s: String, color: Int, strong: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = s; textSize = 14f
        setTextColor(color)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setStroke(dp(if (strong) 2 else 1), if (strong) color else Color.rgb(0x5A, 0x34, 0x10))
        }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(4), dp(8), dp(4)) }
    }

    private fun stat(title: String, value: String, sub: String): LinearLayout = column().apply {
        setPadding(0, dp(6), dp(6), 0)
        add(TextView(context).apply { text = title; textSize = 10f; letterSpacing = 0.1f; setTextColor(dim) })
        add(TextView(context).apply {
            text = value; textSize = 22f; setTextColor(orange)
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        })
        add(TextView(context).apply { text = sub; textSize = 11f; setTextColor(light); alpha = 0.6f })
    }

    companion object {
        const val EXTRA_KEY = "key"
        const val EXTRA_NAME = "name"
        const val EXTRA_DURATION_S = "durationS"
        private val dayFmt = SimpleDateFormat("EEE d MMM", Locale.FRANCE)
        private val hourFmt = SimpleDateFormat("H'h'mm", Locale.FRANCE)
    }
}

/**
 * Profil météo : altitude, puis bandes alignées sur les kilomètres — vent (couleur selon le sens
 * de marche, flèche vers le haut = de face), pluie (barres), température et ressenti à vélo.
 */
class WeatherProfileView(context: Context) : View(context) {
    var track: RideTrack? = null
    var plan: RouteWeather.Plan? = null
        set(v) { field = v; invalidate() }
    var selected = -1
    var onSelect: (Int) -> Unit = {}

    private val d = resources.displayMetrics.density
    private val fill = Paint()
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10 * d; color = Color.rgb(0x9A, 0x52, 0x0F) }
    private val hourFmt = SimpleDateFormat("H'h'mm", Locale.FRANCE)

    override fun onDraw(c: Canvas) {
        val t = track ?: return
        val p = plan ?: return
        if (t.size < 2 || width == 0) return
        val w = width.toFloat(); val h = height.toFloat()
        // Zones verticales.
        val eTop = 14 * d; val eBot = h * 0.36f
        val windY = eBot + 18 * d; val windH = 8 * d; val arrowY = windY + windH + 12 * d
        val rainTop = arrowY + 20 * d; val rainBot = rainTop + 34 * d
        val tTop = rainBot + 20 * d; val tBot = h - 26 * d
        val idx = IntArray(width)
        var j = 0
        for (px in 0 until width) {
            val m = t.lengthM * px / max(1, width - 1)
            while (j < t.size - 1 && t.cum[j] < m) j++
            idx[px] = j
        }
        // Altitude.
        val prof = t.profile
        val ok = prof.filter { !it.isNaN() }
        if (ok.isNotEmpty()) {
            val lo = ok.min(); val hi = max(ok.max(), lo + 30)
            fill.color = Color.rgb(0x2A, 0x16, 0x05)
            val line = Path(); var started = false
            for (px in 0 until width) {
                val e = prof[idx[px]]; if (e.isNaN()) continue
                val y = (eBot - (e - lo) / (hi - lo) * (eBot - eTop)).toFloat()
                c.drawLine(px.toFloat(), y, px.toFloat(), eBot, fill)
                if (!started) { line.moveTo(px.toFloat(), y); started = true } else line.lineTo(px.toFloat(), y)
            }
            stroke.color = Color.rgb(0xFF, 0x8A, 0x1F); stroke.strokeWidth = 1.6f * d; stroke.pathEffect = null
            c.drawPath(line, stroke)
            c.drawText("ALTITUDE ${lo.roundToInt()}–${ok.max().roundToInt()} m", 0f, 10 * d, txt)
        }
        // Vent.
        c.drawText("VENT SELON TON SENS DE MARCHE", 0f, windY - 5 * d, txt)
        val colors = p.colors()
        for (px in 0 until width) { fill.color = colors[idx[px]]; c.drawLine(px.toFloat(), windY, px.toFloat(), windY + windH, fill) }
        stroke.color = Color.rgb(0xD9, 0xCA, 0xBD); stroke.strokeWidth = 1.5f * d
        val n = 10
        for (k in 0 until n) {
            val px = ((k + 0.5f) / n * width).toInt().coerceIn(0, width - 1)
            val i = idx[px]
            val s = 6 * d
            c.save(); c.rotate(p.relative(i).toFloat(), px.toFloat(), arrowY)
            c.drawLine(px.toFloat(), arrowY + s, px.toFloat(), arrowY - s, stroke)
            c.drawLine(px - s * 0.55f, arrowY - s * 0.4f, px.toFloat(), arrowY - s, stroke)
            c.drawLine(px + s * 0.55f, arrowY - s * 0.4f, px.toFloat(), arrowY - s, stroke)
            c.restore()
        }
        // Pluie (échelle 0–4 mm/h).
        c.drawText("PLUIE", 0f, rainTop - 4 * d, txt)
        stroke.color = Color.rgb(0x2A, 0x16, 0x05); stroke.strokeWidth = 1 * d
        c.drawLine(0f, rainBot, w, rainBot, stroke)
        fill.color = RouteWeather.RAIN
        for (px in 0 until width step 3) {
            val r = p.rain[idx[px]]
            if (r < 0.05) continue
            val bh = (r / 4.0).coerceAtMost(1.0).toFloat() * (rainBot - rainTop)
            c.drawRect(px.toFloat(), rainBot - bh, px + 2 * d, rainBot, fill)
        }
        // Température et ressenti.
        val vals = (p.temp + p.feel).filter { !it.isNaN() }
        if (vals.isNotEmpty()) {
            val lo = vals.min() - 1; val hi = max(vals.max() + 1, lo + 6)
            val y = { v: Double -> (tBot - (v - lo) / (hi - lo) * (tBot - tTop)).toFloat() }
            c.drawText("TEMPÉRATURE ${vals.min().roundToInt()}–${vals.max().roundToInt()} °C", 0f, tTop - 6 * d, txt)
            if (lo < 0 && hi > 0) {
                stroke.color = Color.rgb(0x3A, 0x1F, 0x06); stroke.strokeWidth = 1 * d; stroke.pathEffect = DashPathEffect(floatArrayOf(3 * d, 3 * d), 0f)
                c.drawLine(0f, y(0.0), w, y(0.0), stroke)
                c.drawText("0 °C", 2 * d, y(0.0) - 2 * d, txt)
            }
            for ((arr, color, dash) in listOf(Triple(p.temp, Color.rgb(0xFF, 0xB0, 0x2E), false), Triple(p.feel, Color.rgb(0xFF, 0x5A, 0x1F), true))) {
                val path = Path()
                for (px in 0 until width) { val v = arr[idx[px]]; if (px == 0) path.moveTo(0f, y(v)) else path.lineTo(px.toFloat(), y(v)) }
                stroke.color = color; stroke.strokeWidth = 1.6f * d
                stroke.pathEffect = if (dash) DashPathEffect(floatArrayOf(4 * d, 3 * d), 0f) else null
                c.drawPath(path, stroke)
            }
            stroke.pathEffect = null
        }
        // Axe : km et heure de passage.
        val km = t.lengthM / 1000
        val stepKm = listOf(5, 10, 20, 25, 50, 100, 200).firstOrNull { km / it <= 5 } ?: 500
        var k = 0
        while (k <= km) {
            val px = (k * 1000 / t.lengthM * w).toFloat()
            val i = t.cum.indexOfFirst { it >= k * 1000.0 }.let { if (it < 0) t.size - 1 else it }
            val s1 = "$k"; val s2 = hourFmt.format(Date(p.passMs[i]))
            val x = px.coerceIn(0f, w - txt.measureText(s2))
            c.drawText(s1, x, h - 14 * d, txt)
            c.drawText(s2, x, h - 2 * d, txt)
            k += stepKm
        }
        if (selected in 0 until t.size) {
            val x = (t.cum[selected] / t.lengthM * w).toFloat()
            stroke.color = Color.WHITE; stroke.strokeWidth = 1.5f * d
            c.drawLine(x, eTop, x, tBot, stroke)
        }
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        val t = track ?: return false
        if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN || e.actionMasked == android.view.MotionEvent.ACTION_MOVE) {
            parent?.requestDisallowInterceptTouchEvent(true)
            val m = (e.x / width).coerceIn(0f, 1f) * t.lengthM
            var i = t.cum.indexOfFirst { it >= m }
            if (i < 0) i = t.size - 1
            selected = i
            invalidate()
            onSelect(i)
        }
        return true
    }
}
