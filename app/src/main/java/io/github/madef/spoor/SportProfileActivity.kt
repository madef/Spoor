package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Configuration › Profil sportif : FTP et FC max. On peut les définir (avec historique) ;
 * l'estimation tirée de toutes les sorties reste toujours affichée, avec sa courbe d'évolution.
 */
class SportProfileActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: LinearLayout
    private var rides: List<RideSummary> = emptyList()
    private var spanDays = 365
    @Volatile private var downloading = false
    private val status by lazy { text("", 13f).apply { alpha = 0.7f } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Profil sportif"
        root = column()
        root.add(text("Analyse des sorties…", 15f))
        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }

    override fun onDestroy() {
        downloading = false
        super.onDestroy()
    }

    private fun refresh() {
        thread {
            val all = runCatching { RemoteRides.merged(this, Rides.list(this)).map { it.summary } }.getOrDefault(emptyList())
            SportProfile.update(this, all) { done, todo ->
                if (todo > 0) main.post { if (!isDestroyed) { root.removeAllViews(); root.add(text("Analyse des sorties… $done / $todo", 15f)) } }
            }
            main.post { if (!isDestroyed) { rides = all; render() } }
        }
    }

    private fun render() {
        root.removeAllViews()
        root.add(note("Sert aux zones, à l'intensité et à la charge dans l'analyse des sorties. Chaque sortie utilise la valeur en vigueur à sa date."))
        val chips = row()
        listOf(365 to "1 an", 3 * 365 to "3 ans", 0 to "Tout").forEach { (d, l) ->
            chips.add(choiceButton(l, d == spanDays) { spanDays = d; render() }, 1f)
        }
        root.add(chips)

        val rec = SportProfile.records(this)
        val now = System.currentTimeMillis()
        val sorted = rec.values.sortedBy { it.startMs }
        val first = (sorted.firstOrNull()?.startMs ?: now) .coerceAtMost(rides.minOfOrNull { it.startMs } ?: now)
        val from = if (spanDays == 0) first else now - spanDays * 86_400_000L

        // ---- FTP
        root.add(section("FTP (SEUIL DE PUISSANCE)"))
        val i20 = RideAnalysis.DURATIONS.indexOf(1200)
        val ftpNow = SportProfile.ftpEstimateAt(rec.values, now)
        val ftp3m = SportProfile.ftpEstimateAt(rec.values, now - 90 * 86_400_000L)
        root.add(cards(SportProfile.FTP, "W", ftpNow,
            when {
                ftpNow == null -> "il faut des sorties avec capteur"
                ftp3m == null -> "95 % du meilleur 20 min (90 j)"
                else -> trend(ftpNow - ftp3m, "W")
            }))
        root.add(evolution(
            from, now,
            sorted.filter { !it.powerEst && it.curve.getOrElse(i20) { -1 } > 0 }.map { it.startMs to it.curve[i20] },
            (sorted.map { it.startMs } + now).mapNotNull { ms -> SportProfile.ftpEstimateAt(rec.values, ms)?.let { ms to it } },
            SportProfile.defs(this, SportProfile.FTP),
        ))
        root.add(note("Orange : FTP estimée jour après jour sur tes sorties passées (95 % du meilleur 20 min des 90 jours précédents, puissance mesurée seulement). Points : meilleur 20 min de chaque sortie. Pointillés : valeurs que tu as définies."))
        history(SportProfile.FTP, "W")

        // ---- FC max
        root.add(section("FC MAX"))
        val hrNow = SportProfile.hrMaxEstimateAt(rec, rides, now)
        root.add(cards(SportProfile.HR_MAX, "bpm", hrNow, if (hrNow == null) "il faut des sorties avec cardio" else "plus haute sur 12 mois"))
        val hrPoints = sorted.filter { it.hrPeak > 0 }.map { it.startMs to it.hrPeak } +
            rides.filter { it.name !in rec && it.maxHr != null && it.maxHr in 90..230 }.map { it.startMs to it.maxHr!! }
        root.add(evolution(
            from, now, hrPoints,
            (hrPoints.map { it.first }.sorted() + now).mapNotNull { ms -> SportProfile.hrMaxEstimateAt(rec, rides, ms)?.let { ms to it } },
            SportProfile.defs(this, SportProfile.HR_MAX),
        ))
        root.add(note("Orange : FC max estimée (plus haute FC sur 5 s des 12 mois précédents, ce qui écarte un pic isolé de la ceinture ; FC max Strava pour les sorties dont le tracé n'est pas sur le téléphone). Points : FC max de chaque sortie."))
        history(SportProfile.HR_MAX, "bpm")

        // ---- Données analysées
        root.add(section("SORTIES ANALYSÉES"))
        val local = rides.count { Rides.file(this, it.name) != null }
        val remote = rides.filter { Rides.file(this, it.name) == null && (it.name.startsWith("strava-") || it.name.startsWith("komoot-")) }
        root.add(text("$local sorties sur ${rides.size} ont leur tracé sur le téléphone.", 15f))
        if (remote.isNotEmpty()) {
            root.add(note("Les autres viennent de Strava ou Komoot sans leur tracé complet. Les télécharger affine les estimations (meilleurs efforts de puissance). Strava limite à environ 100 tracés par quart d'heure et 1 000 par jour : relance plus tard si ça s'arrête."))
            root.add(status)
            root.add(button(if (downloading) "Arrêter le téléchargement" else "Télécharger les ${remote.size} tracés manquants") {
                if (downloading) downloading = false else download(remote.sortedByDescending { it.startMs })
                render()
            })
        }
    }

    private fun trend(d: Int, unit: String) = when {
        d > 0 -> "↑ $d $unit sur 3 mois"
        d < 0 -> "↓ ${-d} $unit sur 3 mois"
        else -> "stable sur 3 mois"
    }

    private fun cards(key: String, unit: String, estimate: Int?, estimateNote: String): LinearLayout {
        val r = row()
        val defs = SportProfile.defs(this, key)
        val cur = SportProfile.current(this, key)
        val since = defs.lastOrNull()?.takeIf { it.value > 0 }?.let { SimpleDateFormat("d MMM yyyy", Locale.FRANCE).format(java.util.Date(it.ms)) }
        r.add(card(if (cur != null) "Définie (depuis le $since)" else "Non définie", cur?.let { "$it" + if (unit == "W") " W" else "" } ?: "—",
            if (cur != null) "Modifier" else "Définir", true) { edit(key, unit, cur ?: estimate) }, 1f)
        r.addView(android.view.View(this), LinearLayout.LayoutParams(dp(10), 1))
        r.add(card("Estimée aujourd'hui", estimate?.let { "$it" + if (unit == "W") " W" else "" } ?: "—", estimateNote, false, null), 1f)
        return r
    }

    private fun card(label: String, value: String, foot: String, defined: Boolean, onClick: (() -> Unit)?): LinearLayout = column().apply {
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            if (defined) setStroke(dp(2), SPOOR_ORANGE) else setStroke(dp(1), android.graphics.Color.rgb(0x5A, 0x3A, 0x1A))
        }
        add(text(label, 12f).apply { alpha = 0.7f })
        add(TextView(context).apply {
            text = value
            textSize = 30f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            if (!defined) setTextColor(SPOOR_ORANGE)
        })
        add(text(foot, 13f).apply { if (onClick != null) setTextColor(SPOOR_ORANGE) else alpha = 0.7f })
        if (onClick != null) { isClickable = true; setOnClickListener { onClick() } }
    }

    private fun evolution(from: Long, to: Long, points: List<Pair<Long, Int>>, estimate: List<Pair<Long, Int>>, defs: List<SportProfile.Def>): EvolutionChart =
        EvolutionChart(this).apply {
            fromMs = from; toMs = to
            this.points = points
            this.estimate = estimate
            defined = defs
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(170)).apply { topMargin = dp(10) }
        }

    private fun history(key: String, unit: String) {
        val defs = SportProfile.defs(this, key)
        if (defs.isEmpty()) return
        root.add(text("Historique des définitions", 14f, true).apply { setPadding(0, dp(10), 0, 0) })
        val f = SimpleDateFormat("d MMM yyyy", Locale.FRANCE)
        for (d in defs.reversed()) {
            val r = row().apply {
                setPadding(0, dp(6), 0, dp(6))
                isClickable = true
                setOnClickListener {
                    AlertDialog.Builder(this@SportProfileActivity)
                        .setTitle("Supprimer cette ligne de l'historique ?")
                        .setMessage("Les sorties de cette période utiliseront la définition précédente, ou l'estimation.")
                        .setPositiveButton("Supprimer") { _, _ -> SportProfile.removeDef(this@SportProfileActivity, key, d.ms); render() }
                        .setNegativeButton("Annuler", null).show()
                }
            }
            r.add(text(f.format(java.util.Date(d.ms)), 15f), 1f)
            r.add(text(if (d.value > 0) "${d.value} $unit" else "retirée (estimation)", 15f))
            root.add(r)
        }
        root.add(note("Appui sur une ligne pour la supprimer."))
    }

    private fun edit(key: String, unit: String, initial: Int?) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            initial?.let { setText("$it") }
            hint = unit
        }
        val box = column().apply { addView(input) }
        val b = AlertDialog.Builder(this)
            .setTitle(if (key == SportProfile.FTP) "FTP ($unit)" else "FC max ($unit)")
            .setView(box)
            .setPositiveButton("Enregistrer") { _, _ ->
                val v = input.text.toString().trim().toIntOrNull()
                val ok = if (key == SportProfile.FTP) v in 50..600 else v in 100..230
                if (v != null && ok) { SportProfile.define(this, key, v); render() }
            }
            .setNegativeButton("Annuler", null)
        if (SportProfile.current(this, key) != null) b.setNeutralButton("Utiliser l'estimation") { _, _ -> SportProfile.define(this, key, 0); render() }
        b.show()
    }

    /** Télécharge les tracés Strava/Komoot manquants, un par un, puis les analyse. */
    private fun download(list: List<RideSummary>) {
        downloading = true
        val titles = runCatching { RemoteRides.merged(this, Rides.list(this)).associate { it.summary.name to it.title } }.getOrDefault(emptyMap())
        thread {
            var done = 0
            var error: String? = null
            for (s in list) {
                if (!downloading) break
                main.post { if (!isDestroyed) status.text = "Téléchargement $done / ${list.size}…" }
                val r = runCatching { RemoteRides.download(this, s, titles[s.name]) }
                if (r.isFailure) { error = r.exceptionOrNull()?.message; break }
                done++
                if (done % 10 == 0) runCatching { SportProfile.update(this, rides) }
            }
            downloading = false
            runCatching { SportProfile.update(this, rides) }
            main.post {
                if (isDestroyed) return@post
                render()
                status.text = "$done tracés téléchargés" + (error?.let { ". Arrêt : $it" } ?: ".")
            }
        }
    }

    private fun note(v: String) = text(v, 12f).apply { alpha = 0.6f }
}
