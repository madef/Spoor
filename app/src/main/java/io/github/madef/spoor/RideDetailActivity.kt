package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * Détail et analyse d'une sortie : carte en haut (curseur partagé avec tous les graphiques),
 * puis de grosses icônes Général / Puissance / Cœur / Relief / Météo, chacune avec son écran.
 * Une icône n'apparaît que si la sortie a la donnée.
 */
class RideDetailActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: LinearLayout
    private lateinit var scroll: ScrollView
    private var name = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        name = intent.getStringExtra("name") ?: ""
        tab = savedInstanceState?.getString("tab")?.let { runCatching { Tab.valueOf(it) }.getOrNull() } ?: Tab.GENERAL
        root = column()
        root.add(text("Lecture…", 15f))
        scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        thread {
            val all = runCatching { RemoteRides.merged(this, Rides.list(this)) }.getOrDefault(emptyList())
            val e = all.firstOrNull { it.summary.name == name }
            main.post { if (!isDestroyed) { allRides = all.map { it.summary }; render(e) } }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("tab", tab.name)
    }

    private enum class Tab(val label: String, val icon: Int) {
        GENERAL("Général", R.drawable.ic_tab_general), POWER("Puissance", R.drawable.ic_tab_power),
        HEART("Cœur", R.drawable.ic_tab_heart), RELIEF("Relief", R.drawable.ic_tab_relief), WEATHER("Météo", R.drawable.ic_tab_weather),
    }

    private var entry: RemoteRides.Entry? = null
    private var allRides: List<RideSummary> = emptyList()
    private var tab = Tab.GENERAL
    private var analysis: RideAnalysis? = null
    private var facts: List<Pair<String, String>> = emptyList()
    private var ftpEstimated = false
    private var hrMaxEstimated = false
    private val tabsBox by lazy { LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL } }
    private val content by lazy { column().apply { setPadding(0, 0, 0, 0) } }
    private val charts = ArrayList<SeriesChart>()

    private fun render(e: RemoteRides.Entry?) {
        root.removeAllViews()
        entry = e
        val s = e?.summary
        if (s == null) {
            root.add(text("Sortie introuvable.", 15f))
            return
        }
        title = SimpleDateFormat("EEE d MMM · HH:mm", Locale.FRANCE).format(java.util.Date(s.startMs))
            .replaceFirstChar { it.uppercase() }
        root.add(trackBox)
        root.add(text(RideNames.of(Settings(this), s, e.title.takeIf { e.remoteOnly }), 22f, true).apply { setPadding(0, dp(12), 0, 0) })
        root.add(text((listOf("${s.kind.icon} ${s.kind.label}") + listOfNotNull(s.bike) + e.sources.map { it.label }).joinToString(" · "), 13f).apply { setTextColor(SPOOR_ORANGE) })
        root.addView(tabsBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        root.add(content)
        showTabs()
        showContent()
        loadTrack(s.name)
    }

    private fun available(): List<Tab> {
        val a = analysis ?: return listOf(Tab.GENERAL)
        val t = a.t
        return Tab.values().filter {
            when (it) {
                Tab.GENERAL -> true
                Tab.POWER -> a.pow != null
                Tab.HEART -> a.avgHr != null
                Tab.RELIEF -> t.profile.any { v -> !v.isNaN() }
                Tab.WEATHER -> a.hasTime
            }
        }
    }

    private fun showTabs() {
        tabsBox.removeAllViews()
        val list = available()
        if (tab !in list) tab = Tab.GENERAL
        if (list.size < 2) return
        list.forEachIndexed { i, t ->
            tabsBox.addView(bigTab(t.icon, t.label, t == tab) { if (tab != t) { tab = t; showTabs(); showContent() } },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(6) })
        }
    }

    private fun showContent() {
        content.removeAllViews()
        charts.clear()
        profiles.removeAll { !::profile.isInitialized || it !== profile }
        val a = analysis
        if (::map.isInitialized && tab != Tab.WEATHER) restoreMap()
        when (tab) {
            Tab.GENERAL -> general(a)
            Tab.POWER -> a?.let { power(it) }
            Tab.HEART -> a?.let { heart(it) }
            Tab.RELIEF -> a?.let { relief(it) }
            Tab.WEATHER -> a?.let { weather(it) }
        }
    }

    // ---------------------------------------------------------------- Général
    private fun general(a: RideAnalysis?) {
        val e = entry ?: return
        val s = e.summary
        val powerCell = when {
            a?.avgPower != null && !a.powerEstimated -> "${a.avgPower} W" to "puissance moy."
            s.avgPower != null -> "${s.avgPower} W" to "puissance moy."
            a?.avgPower != null -> "≈ ${a.avgPower} W" to "puissance estimée"
            else -> null
        }
        val hrCell = (a?.avgHr ?: s.avgHr)?.let { "$it" to "bpm moy." }
        content.add(grid(listOfNotNull(
            Fmt.km(s.distanceM) to "distance",
            Fmt.duration(a?.movingS?.toLong()?.takeIf { it > 0 } ?: s.movingS) to "en mouvement",
            "${Fmt.int(s.gainM)} m" to "dénivelé +",
            Fmt.dec(a?.avgKmh?.takeIf { it > 0 } ?: s.avgKmh) to "km/h moy.",
            powerCell, hrCell,
        )))
        if (facts.isNotEmpty()) {
            content.add(section("FAITS MARQUANTS"))
            for ((badge, txt) in facts) content.add(fact(badge, txt))
            content.add(note("Calculés sur le téléphone à partir de tes sorties."))
        }
        // Couleur de la trace et profil.
        content.add(generalTrack)
        if (a == null) {
            content.add(section("MOYENNES · MAXIMA"))
            if (s.avgPower != null) line("Puissance", "${s.avgPower} W · ${s.maxPower} W")
            if (s.avgHr != null) line("Cardio", "${s.avgHr} bpm · ${s.maxHr} bpm")
            if (s.maxKmh > 0) line("Vitesse max", "${Fmt.dec(s.maxKmh)} km/h")
            line("Temps total (pauses comprises)", Fmt.duration(s.totalS))
        } else if (a.hasTime) {
            content.add(section("TEMPS ET ARRÊTS"))
            line("En mouvement · total", "${Fmt.duration(a.movingS.toLong())} · ${Fmt.duration(a.totalS)}")
            val longest = a.stops.maxByOrNull { it.durationS }
            line("Arrêts (1 min et plus)", if (longest == null) "aucun" else "${a.stops.size} · le plus long ${dur(longest.durationS)} au km ${Fmt.dec(longest.atM / 1000).removeSuffix(",0")}")
            a.kj?.let { line("Énergie" + if (a.powerEstimated) " (estimée)" else "", "${Fmt.int(it.toDouble())} kJ ≈ ${Fmt.int(it.toDouble())} kcal") }
        }
        actions()
    }

    private fun actions() {
        val e = entry ?: return
        val s = e.summary
        content.add(section("ACTIONS"))
        val strava = Strava(this)
        if (strava.connected && !e.remoteOnly && RemoteRides.Source.STRAVA !in e.sources) content.add(button("Envoyer à Strava") { sendToStrava(s, strava) })
        e.stravaId?.let { id -> content.add(button("Ouvrir dans Strava") { open("https://www.strava.com/activities/$id") }) }
        e.komootId?.let { id -> content.add(button("Ouvrir dans Komoot") { open("https://www.komoot.com/tour/$id") }) }
        if (!e.remoteOnly && Rides.file(this, s.name) != null) content.add(button("Modifier la sortie") { editRide(s) })
        content.add(button("Partager le GPX") { share(s) })
        content.add(button("Ouvrir dans l'atelier GPX") {
            if (Rides.file(this, s.name) == null) return@button toast("Fichier GPX introuvable")
            startActivity(Intent(this, GpxWorkshopActivity::class.java).putExtra(GpxWorkshopActivity.EXTRA_RIDE, s.name)
                .putExtra(GpxWorkshopActivity.EXTRA_TITLE, RideNames.of(Settings(this), s, e.title.takeIf { e.remoteOnly })))
        })
        content.add(button(if (e.remoteOnly) "Retirer de la liste" else "Supprimer") { confirmDelete(s) })
    }

    // ---------------------------------------------------------------- Puissance
    private fun power(a: RideAnalysis) {
        val t = a.t
        val series = a.powerSeries() ?: return
        content.add(section(if (a.powerEstimated) "PUISSANCE ESTIMÉE" else "PUISSANCE"))
        content.add(chart(series, a.avgPower?.toDouble() ?: Double.NaN, 160) { i ->
            "${series[i].toInt()} W · ${kmAt(t, i)} · ${elapsed(t, i)}"
        })
        content.add(note("Altitude en fond, moyenne en pointillés. Glisse le doigt : la valeur s'affiche et le point suit sur la carte."))
        content.add(grid(listOfNotNull(
            a.avgPower?.let { "$it W" to "moyenne" },
            a.np?.let { "$it W" to "normalisée" },
            a.maxPower?.let { "$it W" to "max" },
            a.kj?.let { Fmt.int(it.toDouble()) to "kJ (≈ kcal)" },
            a.intensity?.let { String.format(Locale.FRANCE, "%.2f", it) to "intensité" },
            a.load?.let { "$it" to "charge" },
        )))
        if (a.powerEstimated) content.add(note("Pas de capteur de puissance : puissance estimée d'après la vitesse, la pente, le vent nul et ton poids (Vélos et cycliste)."))
        else if (a.powerCoverage < 0.98) content.add(note("Capteur de puissance sur ${Math.round(a.powerCoverage * 100)} % du temps en mouvement : le reste est estimé (vitesse, pente, poids). Les meilleurs efforts ne comptent que les mesures."))
        content.add(note(ftpNote()))

        content.add(section("MEILLEURS EFFORTS"))
        val year = SportProfile.yearBest(this, entry!!.summary.startMs, entry!!.summary.name)
        content.addView(CurveChart(this).apply { ride = a.curve; this.year = year },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(150)))
        content.add(note("Orange : cette sortie. Brun : ton meilleur de l'année (sorties avec capteur dont le tracé est sur le téléphone)."))
        val keys = intArrayOf(5, 60, 300, 1200, 3600)
        val cells = row()
        for (d in keys) {
            val k = RideAnalysis.DURATIONS.indexOf(d)
            val v = a.curve[k]
            val best = v > 0 && !a.powerEstimated && v >= year[k]
            cells.add(column().apply {
                setPadding(0, 0, 0, 0)
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                add(TextView(context).apply {
                    text = if (v > 0) "$v" else "—"
                    textSize = 20f
                    typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
                    if (best) setTextColor(SPOOR_ORANGE)
                })
                add(text(RideAnalysis.durationLabel(d) + if (best) " ★" else "", 12f).apply { alpha = 0.7f })
            }, 1f)
        }
        content.add(cells)
        if (keys.any { k -> RideAnalysis.DURATIONS.indexOf(k).let { a.curve[it] > 0 && !a.powerEstimated && a.curve[it] >= year[it] } })
            content.add(note("En orange avec ★ : meilleur de l'année."))

        a.powerZones?.let { z ->
            content.add(section("ZONES DE PUISSANCE"))
            content.add(zoneBars(z, a.powerZoneRanges(), RideAnalysis.POWER_ZONE_NAMES))
            content.add(note("Temps en mouvement seulement."))
        }

        a.cadSeries()?.let { cad ->
            content.add(section("CADENCE · ${a.avgCad ?: "—"} TR/MIN MOY. · ${a.maxCad ?: "—"} MAX"))
            content.add(chart(cad, a.avgCad?.toDouble() ?: Double.NaN, 90, altitude = false) { i -> "${cad[i].toInt()} tr/min · ${kmAt(t, i)}" })
            a.freewheelPct?.let { line("Temps sans pédaler (roue libre)", "$it %") }
        }
    }

    private fun ftpNote(): String {
        val a = analysis ?: return ""
        val now = SportProfile.ftpEstimateAt(SportProfile.records(this).values, System.currentTimeMillis())
        val f = a.ftp ?: return "Intensité, charge et zones demandent une FTP : définis-la dans Configuration › Profil sportif, ou roule avec un capteur de puissance pour qu'elle soit estimée."
        return if (ftpEstimated) "Intensité, charge et zones d'après ta FTP estimée à la date de la sortie : $f W (Profil sportif)."
        else "Intensité, charge et zones d'après ta FTP : $f W (définie dans Profil sportif" + (now?.let { " ; estimation actuelle $it W" } ?: "") + ")."
    }

    // ---------------------------------------------------------------- Cœur
    private fun heart(a: RideAnalysis) {
        val t = a.t
        val hr = a.hrSeries() ?: return
        content.add(section("CARDIO · ${a.avgHr} BPM MOY. · ${a.maxHrRide ?: "—"} MAX"))
        content.add(chart(hr, a.avgHr?.toDouble() ?: Double.NaN, 140, max = (a.maxHrRide ?: 190) * 1.05) { i -> "${hr[i].toInt()} bpm · ${kmAt(t, i)} · ${elapsed(t, i)}" })
        a.hrZones?.let { z ->
            content.add(section("ZONES CARDIO"))
            content.add(zoneBars(z, a.hrZoneRanges(), RideAnalysis.HR_ZONE_NAMES))
        }
        content.add(section("CARDIO ET EFFORT"))
        a.hrDrift?.let { line("Dérive cardiaque (2e moitié vs 1re)", (if (it > 0) "+" else "") + "$it %") }
        a.efficiency?.let { line("Efficacité (normalisée ÷ FC moy.)", String.format(Locale.FRANCE, "%.2f", it)) }
        val up = (0 until t.size).filter { t.grade[it] >= 3 && t.hr[it] > 0 }.map { t.hr[it] }
        val flat = (0 until t.size).filter { kotlin.math.abs(t.grade[it]) < 1 && t.hr[it] > 0 && t.speed[it] > 2 }.map { t.hr[it] }
        if (up.size > 60 && flat.size > 60) line("FC en montée · sur le plat", "${up.average().toInt()} · ${flat.average().toInt()} bpm")
        val m = a.hrMax
        content.add(note(when {
            m == null -> "Les zones demandent une FC max : définis-la dans Configuration › Profil sportif."
            hrMaxEstimated -> "Zones d'après ta FC max estimée à la date de la sortie : $m bpm (Profil sportif)."
            else -> "Zones d'après ta FC max définie : $m bpm (Profil sportif)."
        }))
    }

    // ---------------------------------------------------------------- Relief
    private fun relief(a: RideAnalysis) {
        val t = a.t
        content.add(section("ALTITUDE · ${Fmt.int(a.gainM)} M D+ · ${Fmt.int(a.lossM)} M D−"))
        val c = t.coloring(TrackMode.SLOPE)
        val prof = TrackProfileView(this).apply { track = t; coloring = c; onSelect = { i -> cursor(i) } }
        profiles += prof
        content.addView(prof, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(120)))
        content.add(trackLegend(c, dark = false))
        val ok = t.profile.filter { !it.isNaN() }
        val upM = a.climbs.sumOf { it.lengthM }
        content.add(grid(listOfNotNull(
            if (ok.isNotEmpty()) "${ok.min().toInt()}–${ok.max().toInt()} m" to "alt. min–max" else null,
            "${(t.grade.maxOrNull() ?: 0.0).toInt()} %" to "pente max",
            Fmt.km(upM) to "en montée ≥ 3 %",
        )))
        content.add(section("MONTÉES DÉTECTÉES · ${a.climbs.size}"))
        if (a.climbs.isEmpty()) content.add(note("Aucune montée d'au moins 300 m à 3 %."))
        for (cl in a.climbs) {
            val head = "km ${Fmt.dec(t.cum[cl.from] / 1000)} · ${Fmt.dec(cl.lengthM / 1000)} km à ${cl.grade.toInt()} %"
            val detail = listOfNotNull(cl.durationS?.let { dur(it) }, cl.avgPower?.let { (if (a.powerEstimated) "≈ " else "") + "$it W" }, cl.avgHr?.let { "$it bpm" },
                "+${cl.gainM.toInt()} m").joinToString(" · ")
            val v = column().apply {
                setPadding(0, dp(8), 0, dp(8))
                val attrs = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
                background = attrs.getDrawable(0); attrs.recycle()
                isClickable = true
                setOnClickListener { focusOn((cl.from + cl.to) / 2, cl.lengthM) }
                val r = row()
                r.add(text(head, 15f), 1f)
                cl.vam?.let { r.add(text("VAM ${it.toInt()} m/h", 14f).apply { setTextColor(SPOOR_ORANGE) }) }
                add(r)
                add(text(detail, 13f).apply { alpha = 0.7f })
            }
            content.add(v)
        }
        content.add(note("Montées détectées sur le téléphone (pas de segments Strava). Un appui centre la carte dessus."))
    }

    private fun focusOn(i: Int, lengthM: Double) {
        if (!::map.isInitialized) return
        map.focus(i, (lengthM / (map.width * 0.6)).coerceAtLeast(1.5))
        cursor(i)
        scroll.smoothScrollTo(0, 0)
    }

    // ---------------------------------------------------------------- Météo
    private fun weather(a: RideAnalysis) {
        val t = a.t
        val s = entry?.summary ?: return
        val cached = RideWeather.cached(this, s.name)
        if (cached != null) return showWeather(a, cached)
        val wait = text("Lecture de la météo de la sortie…", 15f)
        content.add(wait)
        thread {
            val r = runCatching { RideWeather.fetch(this, s.name, t) }
            main.post {
                if (isDestroyed || tab != Tab.WEATHER) return@post
                r.onSuccess { showContent() }
                r.onFailure { err ->
                    content.removeAllViews()
                    content.add(text("Météo indisponible : ${err.message}", 15f))
                    content.add(note("Il faut du réseau. La météo est ensuite gardée sur le téléphone."))
                    content.add(button("Réessayer") { showContent() })
                }
            }
        }
    }

    private var weatherFc: RouteWeather.Forecast? = null

    private fun showWeather(a: RideAnalysis, f: RouteWeather.Forecast) {
        val t = a.t
        weatherFc = f
        val p = RideWeather.observed(t, f)
        val sum = RideWeather.summary(t, f, p)
        if (::map.isInitialized) {
            map.coloring = RideTrack.Coloring(p.colors(), emptyList())
            map.highlight = p.raining()
            map.windFromDeg = sum.windFrom
            map.windText = "${RideWeather.compass(sum.windFrom)} ${sum.windAvg.toInt()} km/h"
            map.invalidate()
        }
        content.add(section("VENT LE LONG DU PARCOURS"))
        content.add(trackLegend(RideTrack.Coloring(IntArray(0), listOf(
            RouteWeather.FACE to "face ${sum.facePct} %", RouteWeather.SIDE to "côté ${sum.sidePct} %",
            RouteWeather.BACK to "dos ${sum.backPct} %", RouteWeather.RAIN to "pluie")), dark = false))
        content.add(note("Couleurs sur la carte en haut."))
        val cost = RideWeather.windCostS(t, p)
        content.add(grid(listOfNotNull(
            "${deg(sum.tempMin)} → ${deg(sum.tempMax)}" to "température",
            deg(sum.feelMin) to "ressenti min.",
            "${sum.windAvg.toInt()} km/h" to "vent moy. ${RideWeather.compass(sum.windFrom)}",
            if (!sum.gustMax.isNaN() && sum.gustMax > 0) "${sum.gustMax.toInt()} km/h" to "rafales max" else null,
            (if (sum.rainMm < 0.1) "0 mm" else String.format(Locale.FRANCE, "%.1f mm", sum.rainMm)) to
                (if (sum.rainFromM >= 0) "pluie, km ${(sum.rainFromM / 1000).toInt()}–${(sum.rainToM / 1000).toInt()}" else "pluie"),
            cost?.let { (if (it >= 0) "+" else "−") + dur(kotlin.math.abs(it)) } ?.let { it to "coût du vent (est.)" },
        )))
        content.add(section("TEMPÉRATURE ET VENT DE FACE"))
        val temps = p.temp.filter { !it.isNaN() }
        val head = DoubleArray(t.size) { max(0.0, p.head[it].takeIf { v -> !v.isNaN() } ?: 0.0) }
        val ch = SeriesChart(this).apply {
            track = t
            overlay = p.temp
            overlayMin = (temps.minOrNull() ?: 0.0) - 3
            overlayMax = (temps.maxOrNull() ?: 10.0) + 3
            under = head
            underMax = max(20.0, head.maxOrNull() ?: 20.0)
            format = { i -> "${deg(p.temp[i])} · vent ${p.windKmh[i].toInt()} km/h " + RouteWeather.sideLabel(p.relative(i)) }
            onSelect = { i -> cursor(i) }
        }
        charts += ch
        content.addView(ch, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(120)))
        content.add(note("Orange : température. Rouge : vent de face (composante contre toi). Altitude en fond."))

        val planned = RideWeather.planned(this, entry!!.summary.startMs)
        if (planned != null) {
            val firstS = (t.time.firstOrNull { it != 0L } ?: 0L) / 1000
            val lastS = (t.time.lastOrNull { it != 0L } ?: 0L) / 1000
            val idx = planned.range(firstS, lastS)
            if (idx.isNotEmpty()) {
                content.add(section("PRÉVU AU DÉPART · RÉEL"))
                val pt = idx.map { planned.temp[it] }.filter { !it.isNaN() }
                if (pt.isNotEmpty()) line("Température", "${deg(pt.min())} à ${deg(pt.max())} · ${deg(sum.tempMin)} à ${deg(sum.tempMax)}")
                val pw = idx.map { planned.wind[it] }.average()
                val pu = idx.sumOf { planned.wind[it] * Math.sin(Math.toRadians(planned.windFrom[it])) }
                val pv = idx.sumOf { planned.wind[it] * Math.cos(Math.toRadians(planned.windFrom[it])) }
                line("Vent", "${pw.toInt()} km/h ${RideWeather.compass((Math.toDegrees(Math.atan2(pu, pv)) + 360) % 360)} · ${sum.windAvg.toInt()} km/h ${RideWeather.compass(sum.windFrom)}")
                val prob = idx.map { planned.rainProb.getOrElse(it) { Double.NaN } }.filter { !it.isNaN() }.maxOrNull()
                val pr = idx.sumOf { planned.rain.getOrElse(it) { 0.0 } }
                line("Pluie", (prob?.let { "risque ${it.toInt()} % · " } ?: "") + String.format(Locale.FRANCE, "%.1f mm prévus · %.1f mm", pr, sum.rainMm))
            }
        }
        content.add(section("D'OÙ VIENNENT LES DONNÉES"))
        content.add(note("Open-Meteo, gratuit et sans compte : météo heure par heure aux points du tracé (tous les ~5 km). Moins de 3 mois : données des modèles météo ; au-delà : archive de réanalyse (depuis 1940, maille de 10 à 25 km). Gardée sur le téléphone après la première lecture. " +
            "« Prévu » : prévision relevée au départ d'une sortie Spoor, quand il y avait du réseau. Le coût du vent est estimé en gardant ta puissance et en calculant ta vitesse sans vent."))
    }

    private fun deg(v: Double) = if (v.isNaN()) "—" else "${Math.round(v)} °C"

    private fun restoreMap() {
        if (map.highlight == null && map.windFromDeg.isNaN()) return
        map.highlight = null
        map.windFromDeg = Double.NaN
        map.windText = ""
        track?.let { map.coloring = it.coloring(mode) }
    }

    // ---------------------------------------------------------------- Aides
    private fun chart(values: DoubleArray, avg: Double, heightDp: Int, altitude: Boolean = true, max: Double = Double.NaN, format: (Int) -> String): SeriesChart {
        val ch = SeriesChart(this).apply {
            track = analysis?.t
            this.values = values
            this.avg = avg
            showAltitude = altitude
            maxValue = max
            this.format = format
            onSelect = { i -> cursor(i) }
        }
        charts += ch
        ch.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp))
        return ch
    }

    private val profiles = ArrayList<TrackProfileView>()

    /** Curseur partagé : carte, profils et graphiques suivent le même point. */
    private fun cursor(i: Int) {
        if (::map.isInitialized) map.selected = i
        profiles.forEach { it.selected = i }
        charts.forEach { it.selected = i }
        modeChart?.selected = i
        if (::pointInfo.isInitialized) track?.let { pointInfo.text = if (i >= 0) it.describe(i) else "" }
    }

    private fun kmAt(t: RideTrack, i: Int) = "${Fmt.dec(t.cum[i] / 1000)} km"
    private fun elapsed(t: RideTrack, i: Int): String {
        val f = t.time.firstOrNull { it != 0L } ?: return ""
        if (t.time[i] == 0L) return ""
        val s = (t.time[i] - f) / 1000
        return String.format(Locale.FRANCE, "%d h %02d", s / 3600, (s % 3600) / 60)
    }
    private fun dur(s: Long): String = when {
        s < 60 -> "$s s"
        s < 3600 -> String.format(Locale.FRANCE, "%d min %02d", s / 60, s % 60)
        else -> Fmt.duration(s)
    }

    private fun note(v: String) = text(v, 12f).apply { alpha = 0.6f }

    private fun fact(badge: String, txt: String): LinearLayout = row().apply {
        gravity = android.view.Gravity.CENTER_VERTICAL
        setPadding(0, dp(4), 0, dp(4))
        val strong = badge != "i"
        addView(TextView(context).apply {
            text = badge
            gravity = android.view.Gravity.CENTER
            textSize = 14f
            setTextColor(if (strong) SPOOR_ORANGE else android.graphics.Color.GRAY)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setStroke(dp(if (strong) 2 else 1), if (strong) SPOOR_ORANGE else android.graphics.Color.rgb(0x5A, 0x3A, 0x1A))
            }
        }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(12) })
        addView(text(txt, 15f), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun grid(cells: List<Pair<String, String>>, cols: Int = 3): LinearLayout {
        val box = column().apply { setPadding(0, dp(8), 0, 0) }
        cells.chunked(cols).forEach { chunk ->
            val r = row()
            chunk.forEach { (v, l) -> r.add(big(v, l), 1f) }
            repeat(cols - chunk.size) { r.add(android.view.View(this), 1f) }
            box.add(r)
        }
        return box
    }

    private fun open(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
    }

    private val trackBox by lazy { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL } }
    private val generalTrack by lazy { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL } }
    private var track: RideTrack? = null
    private var mode = TrackMode.SLOPE
    private lateinit var map: TrackMapView
    private lateinit var profile: TrackProfileView
    private lateinit var pointInfo: TextView

    /** Carte, profil et analyse de la sortie, calculés en arrière-plan. */
    private fun loadTrack(n: String) {
        thread {
            // Sortie Strava/Komoot : tracé complet téléchargé à la première ouverture.
            val e = entry
            if (e != null && e.remoteOnly && Rides.file(this, n) == null) {
                main.post { if (!isDestroyed) trackBox.addView(text("Téléchargement du tracé…", 14f)) }
                val r = runCatching { RemoteRides.download(this, e.summary, e.title) }
                main.post {
                    if (isDestroyed) return@post
                    trackBox.removeAllViews()
                    r.exceptionOrNull()?.let { trackBox.addView(text("Tracé indisponible : ${it.message}", 14f)) }
                }
                if (r.isFailure) return@thread
                RideTrack.dropThumbnail(this, n) // la vignette venait du tracé simplifié
            }
            val t = TrackCache.get(this, n) ?: return@thread
            main.post { if (!isDestroyed) showTrack(t) }
            // Analyse : FTP et FC max en vigueur à la date de la sortie (définies ou estimées).
            val s = e?.summary ?: return@thread
            runCatching { SportProfile.update(this, allRides) }
            val (ftp, ftpEst) = SportProfile.ftpFor(this, s.startMs)
            val (hrm, hrEst) = SportProfile.hrMaxFor(this, s.startMs, allRides)
            val a = RideAnalysis.of(t, ftp, hrm)
            if (s.kind == Sport.BIKE) SportProfile.remember(this, n, s.startMs, a)
            val f = computeFacts(s, a)
            main.post {
                if (isDestroyed) return@post
                analysis = a; facts = f; ftpEstimated = ftpEst; hrMaxEstimated = hrEst
                applyMode()
                showTabs()
                showContent()
            }
        }
    }

    /** Faits marquants : classements parmi toutes les sorties, records de l'année, zone dominante. */
    private fun computeFacts(s: RideSummary, a: RideAnalysis): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val n = allRides.size
        if (n >= 5) {
            val rank = allRides.count { it.distanceM > s.distanceM } + 1
            if (rank == 1) out += "1" to "Plus longue sortie (sur ${Fmt.int(n.toDouble())})"
            else if (rank <= 10) out += "$rank" to "${rank}e plus longue sortie (sur ${Fmt.int(n.toDouble())})"
            val g = allRides.count { it.gainM > s.gainM } + 1
            if (g <= 10 && s.gainM > 100) out += "$g" to (if (g == 1) "Plus gros dénivelé" else "${g}e plus gros dénivelé") + " (${Fmt.int(s.gainM)} m)"
        }
        if (!a.powerEstimated) {
            val year = SportProfile.yearBest(this, s.startMs, s.name)
            val best = intArrayOf(3600, 1200, 300, 60).firstOrNull { d ->
                val k = RideAnalysis.DURATIONS.indexOf(d); a.curve[k] > 0 && a.curve[k] >= year[k] && year[k] > 0
            }
            best?.let { d -> out += "1" to "Meilleure puissance sur ${RideAnalysis.durationLabel(d)} de l'année : ${a.curve[RideAnalysis.DURATIONS.indexOf(d)]} W" }
        }
        a.hrZones?.let { z ->
            val k = z.indices.maxByOrNull { z[it] } ?: return@let
            out += "i" to "Effort surtout en ${RideAnalysis.HR_ZONE_NAMES[k]} : ${Math.round(z[k] * 100)} % du temps en zone cardio ${k + 1}."
        }
        return out
    }

    private fun showTrack(t: RideTrack) {
        track = t
        map = TrackMapView(this, interactive = false).apply {
            setOnClickListener {
                startActivity(Intent(this@RideDetailActivity, RideMapActivity::class.java)
                    .putExtra(RideMapActivity.EXTRA_NAME, name).putExtra(RideMapActivity.EXTRA_MODE, mode.name))
            }
        }
        map.track = t
        profile = TrackProfileView(this)
        profile.track = t
        profiles += profile
        pointInfo = text("", 13f).apply { alpha = 0.7f }
        profile.onSelect = { i -> cursor(i) }
        trackBox.removeAllViews()
        trackBox.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(240)))
        trackBox.addView(text("Appui sur la carte : plein écran", 12f).apply { alpha = 0.6f })
        applyMode()
    }

    private fun applyMode() {
        val t = track ?: return
        val c = t.coloring(mode)
        if (tab != Tab.WEATHER) map.coloring = c
        profile.coloring = c
        generalTrack.removeAllViews()
        (profile.parent as? android.view.ViewGroup)?.removeView(profile)
        (pointInfo.parent as? android.view.ViewGroup)?.removeView(pointInfo)
        generalTrack.addView(section("TRACÉ EN COULEUR"))
        generalTrack.addView(trackModeChips(t, mode, dark = false) { mode = it; applyMode() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        generalTrack.addView(trackLegend(c, dark = false), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        generalTrack.addView(profile, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(90)).apply { topMargin = dp(10) })
        generalTrack.addView(pointInfo)
        modeChart(t, c)
    }

    private var modeChart: SeriesChart? = null

    /** Courbe sous le profil : la donnée choisie au-dessus (pente, vitesse, puissance, cardio). */
    private fun modeChart(t: RideTrack, c: RideTrack.Coloring) {
        val a = analysis
        val raw: DoubleArray = when (mode) {
            TrackMode.SLOPE -> t.grade
            TrackMode.SPEED -> t.speed
            TrackMode.POWER, TrackMode.POWER_EST -> a?.powerSeries() ?: (if (mode == TrackMode.POWER) DoubleArray(t.size) { max(0, t.power[it]).toDouble() } else t.powerEst)
            TrackMode.HEART -> a?.hrSeries() ?: DoubleArray(t.size) { t.hr[it].toDouble() }
            // Jamais proposé pour une sortie : branche requise seulement par l'exhaustivité du when.
            TrackMode.SURFACE -> t.grade
        }
        val pos = raw.filter { it > 0 }
        val unit = when (mode) { TrackMode.SLOPE -> "%"; TrackMode.SPEED -> "km/h"; TrackMode.HEART -> "bpm"; else -> "W" }
        val fmt = { v: Double -> if (mode == TrackMode.SLOPE || mode == TrackMode.SPEED) Fmt.dec(v) else "${v.toInt()}" }
        val title = when (mode) {
            TrackMode.SLOPE -> "PENTE · MAX ${(raw.maxOrNull() ?: 0.0).toInt()} % · MIN ${(raw.minOrNull() ?: 0.0).toInt()} %"
            else -> mode.label.uppercase(Locale.FRANCE) + (if (pos.isNotEmpty()) " · MOY. ${fmt(pos.average())} · MAX ${fmt(pos.max())} ${unit.uppercase(Locale.FRANCE)}" else "")
        }
        generalTrack.addView(section(title))
        val ch = SeriesChart(this).apply {
            track = t
            values = raw
            if (mode == TrackMode.SLOPE) {
                minValue = (raw.minOrNull() ?: 0.0).coerceIn(-25.0, -2.0) * 1.1
                maxValue = (raw.maxOrNull() ?: 0.0).coerceIn(2.0, 25.0) * 1.1
                colors = IntArray(t.size) { i -> if (raw[i] < 0) android.graphics.Color.rgb(0x7A, 0x9C, 0xB0) else c.colors[i] }
                showAltitude = false
            } else {
                avg = if (pos.isNotEmpty()) pos.average() else Double.NaN
                colors = c.colors
            }
            format = { i -> "${fmt(raw[i])} $unit · ${kmAt(t, i)}" }
            onSelect = { i -> cursor(i) }
        }
        modeChart = ch
        generalTrack.addView(ch, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(120)))
        generalTrack.addView(note(if (mode == TrackMode.SLOPE) "Pente en % au fil du parcours (montée au-dessus de la ligne, descente en dessous), mêmes couleurs que le tracé." else "Mêmes couleurs que le tracé, moyenne en pointillés, altitude en fond."))
    }

    private fun big(value: String, label: String): LinearLayout = column().apply {
        setPadding(0, 0, dp(4), dp(8))
        add(TextView(context).apply {
            text = value
            textSize = 24f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        })
        add(text(label, 13f).apply { alpha = 0.7f })
    }

    private fun line(label: String, value: String) {
        val r = row()
        r.add(text(label, 15f), 1f)
        r.add(text(value, 15f).apply { gravity = android.view.Gravity.END })
        content.add(r)
    }

    private fun sendToStrava(s: RideSummary, strava: Strava) {
        val f = Rides.file(this, s.name) ?: return toast("Fichier GPX introuvable")
        val title = RideNames.of(Settings(this), s, entry?.title?.takeIf { entry?.remoteOnly == true })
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

    /** Modifier la sortie : nom, type de sortie et vélo (puissance estimée, nom, liste). */
    private fun editRide(s: RideSummary) {
        val settings = Settings(this)
        val bikes = settings.bikes
        val form = column()
        val name = EditText(this).apply {
            hint = RideNames.auto(settings, s.copy(title = null))
            setText(s.title ?: "")
            setSingleLine()
        }
        form.add(text("Nom (laisser vide : nom automatique)", 14f)); form.add(name)
        val sports = listOf("Selon le vélo") + BikeType.entries.map { it.label }
        val sport = Spinner(this).apply {
            adapter = ArrayAdapter(this@RideDetailActivity, android.R.layout.simple_spinner_dropdown_item, sports)
            setSelection(s.sport?.let { it.ordinal + 1 } ?: 0)
        }
        form.add(text("Type de sortie", 14f)); form.add(sport)
        // Un vélo supprimé depuis reste proposé, pour ne pas l'effacer sans le vouloir.
        val bikeNames = bikes.map { it.name } + listOfNotNull(s.bike?.takeIf { b -> bikes.none { it.name == b } })
        val bike = Spinner(this).apply {
            adapter = ArrayAdapter(this@RideDetailActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Aucun") + bikeNames)
            setSelection(bikeNames.indexOf(s.bike) + 1)
        }
        form.add(text("Vélo", 14f)); form.add(bike)
        val stravaId = entry?.stravaId
        val strava = Strava(this)
        val pushStrava = if (stravaId != null && strava.connected) CheckBox(this).apply {
            text = "Mettre aussi à jour sur Strava (nom, type, vélo s'il vient de Strava)"
            isChecked = true
        }.also { form.add(it) } else null
        AlertDialog.Builder(this)
            .setTitle("Modifier la sortie")
            .setView(ScrollView(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(form) })
            .setPositiveButton("Enregistrer") { _, _ ->
                val newBike = bikeNames.getOrNull(bike.selectedItemPosition - 1)
                val newSport = BikeType.entries.getOrNull(sport.selectedItemPosition - 1)
                val newTitle = name.text.toString().trim().ifBlank { null }
                val toStrava = pushStrava?.isChecked == true
                val changed = newBike != s.bike || newSport != s.sport || newTitle != s.title
                if (!changed && !toStrava) return@setPositiveButton
                val bikeChanged = newBike != s.bike
                val edited = s.copy(bike = newBike, sport = newSport, title = newTitle)
                thread {
                    val ok = !changed || runCatching { Rides.edit(this, s.name, newBike, newTitle, newSport) }.isSuccess
                    if (bikeChanged) TrackCache.forget(s.name)
                    val stravaMsg = if (!toStrava || stravaId == null) null else runCatching {
                        val b = bikes.firstOrNull { it.name == newBike }
                        strava.updateActivity(stravaId, RideNames.of(settings, edited), newSport ?: b?.type, b)
                    }.fold({ "mise à jour sur Strava" }, { "Strava : ${it.message}" })
                    main.post {
                        if (isDestroyed) return@post
                        val local = if (!ok) "Modification impossible" else if (changed) "Sortie modifiée" else "Sortie inchangée"
                        toast(local + (stravaMsg?.let { ", $it" } ?: if (stravaId != null) " (pas sur Strava)" else ""))
                        recreate()
                    }
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun confirmDelete(s: RideSummary) {
        if (entry?.remoteOnly == true) {
            AlertDialog.Builder(this)
                .setTitle("Retirer cette sortie de la liste ?")
                .setMessage("Elle reste sur ${entry?.sources?.joinToString(" et ") { it.label }}.")
                .setPositiveButton("Retirer") { _, _ ->
                    RemoteRides.hide(this, s.name)
                    RideTrack.dropThumbnail(this, s.name)
                    finish()
                }
                .setNegativeButton("Annuler", null)
                .show()
            return
        }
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
