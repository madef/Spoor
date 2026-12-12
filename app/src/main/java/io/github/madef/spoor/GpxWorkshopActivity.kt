package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.max

private fun Context.frameOf(traces: List<Trace>): RideTrack {
    val all = traces.flatMap { it.pts }
    return RideTrack.fromPoints(DoubleArray(all.size) { all[it].lat }, DoubleArray(all.size) { all[it].lon }, null)
}

private fun Context.colorTag(color: Int): View = View(this).apply {
    setBackgroundColor(color)
    layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).apply { setMargins(0, 0, dp(10), 0) }
}

private fun Context.toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

/**
 * Atelier GPX : on y charge des GPX du téléphone, des itinéraires ou des sorties (sans rien ajouter
 * à la collection), puis on fusionne, découpe ou compare. Le résultat se télécharge ou s'enregistre
 * dans les itinéraires ou les sorties (écran Résultat).
 */
class GpxWorkshopActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var map: TrackMapView
    private lateinit var listBox: LinearLayout
    private lateinit var header: TextView
    private lateinit var status: TextView
    private var items: List<GpxWorkshop.Item> = emptyList()
    private val traces = HashMap<String, Trace>()
    private val selected = LinkedHashSet<String>()
    private val speed by lazy { Settings(this).weatherSpeedKmh }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Dem.init(this)
        val root = column()
        root.add(text("Charge des GPX du téléphone, des itinéraires ou des sorties, puis fusionne, découpe ou compare. Rien n'est ajouté à tes itinéraires ou sorties sans ton accord.", 14f).apply { alpha = 0.7f })
        map = TrackMapView(this, interactive = true).apply { showMain = false }
        root.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(300)).apply { topMargin = dp(8) })
        root.add(text("Pincer pour zoomer, glisser pour déplacer, double appui pour tout voir.", 12f).apply { alpha = 0.6f })
        root.add(section("AJOUTER UN TRACÉ"))
        val adds = row()
        adds.add(button("Fichier") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), PICK_GPX)
        }, 1f)
        adds.add(button("Itinéraire") { pickRoute() }, 1f)
        adds.add(button("Sortie") { pickRide() }, 1f)
        root.add(adds)
        val h = row().apply { gravity = Gravity.CENTER_VERTICAL }
        header = h.add(section("CHARGÉS"), 1f) as TextView
        h.add(TextView(this).apply {
            text = "Vider"; textSize = 14f; setTextColor(SPOOR_ORANGE); setPadding(dp(8), dp(24), 0, dp(6))
            setOnClickListener {
                if (items.isEmpty()) return@setOnClickListener
                AlertDialog.Builder(this@GpxWorkshopActivity).setTitle("Vider l'atelier ?")
                    .setMessage("Les tracés chargés sont retirés de l'atelier. Tes itinéraires et tes sorties ne changent pas.")
                    .setPositiveButton("Vider") { _, _ -> GpxWorkshop.clear(this@GpxWorkshopActivity); selected.clear(); traces.clear(); reload() }
                    .setNegativeButton("Annuler", null).show()
            }
        })
        root.add(h)
        listBox = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        root.add(section("OUTILS"))
        val tools = row()
        tools.add(button("Fusionner") { merge() }, 1f)
        tools.add(button("Comparer") { compare() }, 1f)
        tools.add(button("Découper") { cut() }, 1f)
        root.add(tools)
        root.add(text("Coche les tracés à utiliser. Fusionner : 2 ou plus (tous si rien n'est coché) · Comparer : 2 · Découper : 1. Appui sur un tracé : ordre, sens inverse, nom.", 13f).apply { alpha = 0.6f })
        status = root.add(text("", 14f)) as TextView
        setContentView(ScrollView(this).apply { addView(root) })
        handleShared(intent)
        intent.getStringExtra(EXTRA_ROUTE_ID)?.let { id -> intent.removeExtra(EXTRA_ROUTE_ID); addRoute(id) }
        intent.getStringExtra(EXTRA_RIDE)?.let { name -> intent.removeExtra(EXTRA_RIDE); addRideFile(name, intent.getStringExtra(EXTRA_TITLE) ?: "Sortie") }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShared(intent)
    }

    private fun reload() {
        thread(name = "atelier") {
            val list = GpxWorkshop.list(this)
            for (it in list) if (it.id !in traces) GpxWorkshop.load(this, it)?.let { t -> traces[it.id] = t }
            main.post {
                if (isDestroyed) return@post
                items = list.filter { it.id in traces }
                selected.retainAll(items.map { it.id }.toSet())
                render()
            }
        }
    }

    private fun color(i: Int) = GpxWorkshop.COLORS[i % GpxWorkshop.COLORS.size]

    private fun render() {
        header.text = "CHARGÉS · ${items.size}"
        listBox.removeAllViews()
        if (items.isEmpty()) listBox.add(text("Aucun tracé pour l'instant. Ajoute un fichier GPX, un itinéraire ou une sortie.", 14f).apply { alpha = 0.7f })
        val loaded = items.mapNotNull { traces[it.id] }
        for ((i, item) in items.withIndex()) {
            val t = traces[item.id] ?: continue
            val r = row().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4)) }
            r.addView(CheckBox(this).apply {
                isChecked = item.id in selected
                setOnCheckedChangeListener { _, on -> if (on) selected += item.id else selected -= item.id }
            })
            r.addView(colorTag(color(i)))
            val info = listOfNotNull(item.source, t.summary(speed), if (t.timed) "horodaté" else null).joinToString(" · ")
            r.add(listItem(t.name, info) { menu(item, t) }, 1f)
            listBox.add(r)
        }
        if (loaded.isEmpty()) { map.track = null; map.overlays = emptyList(); return }
        map.track = frameOf(loaded)
        map.overlays = loaded.mapIndexed { i, t -> TrackMapView.Overlay(t.track(), color(i)) }
    }

    private fun menu(item: GpxWorkshop.Item, t: Trace) {
        val actions = listOf("Monter", "Descendre", "Sens inverse", "Renommer", "Retirer de l'atelier")
        AlertDialog.Builder(this).setTitle(t.name).setItems(actions.toTypedArray()) { _, which ->
            when (which) {
                0 -> { GpxWorkshop.move(this, item, -1); reload() }
                1 -> { GpxWorkshop.move(this, item, 1); reload() }
                2 -> {
                    val rev = t.reversed()
                    GpxWorkshop.replace(this, item, rev); traces[item.id] = rev; reload()
                    if (t.timed) toast("Sens inverse : les heures sont retirées")
                }
                3 -> {
                    val e = EditText(this).apply { setText(t.name); setSingleLine() }
                    AlertDialog.Builder(this).setTitle("Renommer").setView(e)
                        .setPositiveButton("OK") { _, _ ->
                            val n = e.text.toString().trim().ifEmpty { t.name }
                            GpxWorkshop.rename(this, item, n); traces[item.id] = t.renamed(n); reload()
                        }.setNegativeButton("Annuler", null).show()
                }
                4 -> { GpxWorkshop.remove(this, item); traces.remove(item.id); selected.remove(item.id); reload() }
            }
        }.show()
    }

    private fun chosen(): List<Pair<GpxWorkshop.Item, Trace>> =
        items.filter { it.id in selected }.mapNotNull { i -> traces[i.id]?.let { i to it } }

    private fun merge() {
        val parts = chosen().ifEmpty { items.mapNotNull { i -> traces[i.id]?.let { i to it } } }.map { it.second }
        if (parts.size < 2) return toast("Il faut au moins 2 tracés pour fusionner")
        val name = if (parts.all { it.timed }) parts.minBy { it.startMs!! }.name else parts.first().name + " + " + parts.drop(1).joinToString(" + ") { it.name }
        val m = GpxTools.merge(parts, name.take(120))
        val notes = mutableListOf<String>()
        if (m.chronological) notes += "Morceaux remis dans l'ordre des heures."
        if (m.timesDropped) notes += "Un des morceaux n'a pas d'heures : le résultat n'en a pas (il ne peut pas devenir une sortie)."
        val big = m.gapsM.withIndex().filter { it.value >= 100 }
        if (big.isNotEmpty()) notes += big.joinToString(" ; ") { "Trou de ${Fmt.km(it.value).let { s -> if (it.value < 1000) "${it.value.toInt()} m" else s }} entre ${it.index + 1} et ${it.index + 2}, relié en ligne droite" } + "."
        GpxWorkshop.setResults(this, listOf(m.trace))
        startActivity(Intent(this, GpxResultActivity::class.java).putExtra(GpxResultActivity.EXTRA_NOTE, notes.joinToString("\n")))
    }

    private fun compare() {
        val c = chosen().ifEmpty { if (items.size == 2) items.mapNotNull { i -> traces[i.id]?.let { i to it } } else emptyList() }
        if (c.size != 2) return toast("Coche exactement 2 tracés à comparer")
        startActivity(Intent(this, GpxCompareActivity::class.java).putExtra(GpxCompareActivity.EXTRA_A, c[0].first.id).putExtra(GpxCompareActivity.EXTRA_B, c[1].first.id))
    }

    private fun cut() {
        val c = chosen().ifEmpty { if (items.size == 1) items.mapNotNull { i -> traces[i.id]?.let { i to it } } else emptyList() }
        if (c.size != 1) return toast("Coche un seul tracé à découper")
        startActivity(Intent(this, GpxCutActivity::class.java).putExtra(GpxCutActivity.EXTRA_ID, c[0].first.id))
    }

    // --- Ajouts ---

    private fun busy(msg: String) { status.text = msg }

    private fun addAsync(label: String, source: String, load: () -> Trace) {
        busy("Chargement de « $label »…")
        thread(name = "atelier-ajout") {
            val r = runCatching { GpxWorkshop.add(this, load(), source) }
            main.post {
                if (isDestroyed) return@post
                status.text = r.fold({ "" }, { "« $label » : ${it.message}" })
                reload()
            }
        }
    }

    private fun pickRoute() {
        busy("Lecture des itinéraires…")
        thread {
            val list = runCatching { RemoteRoutes.merged(this) }.getOrDefault(emptyList())
            main.post {
                status.text = ""
                if (list.isEmpty()) return@post toast("Aucun itinéraire")
                val labels = list.map { e -> "${e.name}\n${Fmt.km(e.distanceM)} · ${e.sources.joinToString(" · ")}" }
                AlertDialog.Builder(this).setTitle("Ajouter un itinéraire").setItems(labels.toTypedArray()) { _, i ->
                    val e = list[i]
                    addAsync(e.name, "Itinéraire") { GpxWorkshop.fromRoute(this, e) }
                }.setNegativeButton("Annuler", null).show()
            }
        }
    }

    private fun pickRide() {
        busy("Lecture des sorties…")
        thread {
            val settings = Settings(this)
            val list = runCatching { RemoteRides.merged(this, Rides.list(this)) }.getOrDefault(emptyList())
            val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRANCE)
            main.post {
                status.text = ""
                if (list.isEmpty()) return@post toast("Aucune sortie")
                val names = list.map { RideNames.of(settings, it.summary, it.title) }
                val labels = list.mapIndexed { i, e -> "${names[i]}\n${fmt.format(e.summary.startMs)} · ${Fmt.km(e.summary.distanceM)}" }
                AlertDialog.Builder(this).setTitle("Ajouter une sortie").setItems(labels.toTypedArray()) { _, i ->
                    addAsync(names[i], "Sortie") { GpxWorkshop.fromRide(this, list[i], names[i]) }
                }.setNegativeButton("Annuler", null).show()
            }
        }
    }

    private fun addRoute(id: String) {
        val e = Routes(this).list().firstOrNull { it.id == id } ?: return
        addAsync(e.name, "Itinéraire") {
            val r = Routes(this).load(id) ?: error("itinéraire introuvable")
            Trace(e.name, r.lat.indices.map { GpxPoint(r.lat[it], r.lon[it], r.ele?.get(it)?.takeIf { v -> !v.isNaN() }, null, null, null, null) })
        }
    }

    private fun addRideFile(name: String, title: String) {
        val f = Rides.file(this, name) ?: return toast("Fichier GPX introuvable")
        addAsync(title, "Sortie") { GpxTools.read(f.readText(), title).renamed(title) }
    }

    private fun addUri(uri: Uri) {
        val name = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()?.substringBeforeLast('.') ?: "Fichier GPX"
        addAsync(name, "Fichier") {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: error("fichier illisible")
            GpxTools.read(text, name)
        }
    }

    @Suppress("DEPRECATION")
    private fun handleShared(intent: Intent?) {
        val uris: List<Uri> = when (intent?.action) {
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> emptyList()
        }
        intent?.action = null
        uris.forEach { addUri(it) }
    }

    @Deprecated("API simple suffisante ici")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_GPX || resultCode != RESULT_OK || data == null) return
        val clip = data.clipData
        if (clip != null) for (i in 0 until clip.itemCount) addUri(clip.getItemAt(i).uri)
        else data.data?.let { addUri(it) }
    }

    companion object {
        private const val PICK_GPX = 11
        const val EXTRA_ROUTE_ID = "route"
        const val EXTRA_RIDE = "ride"
        const val EXTRA_TITLE = "title"
    }
}

/** Découper un tracé de l'atelier : coupes posées sur le profil ou la carte. */
class GpxCutActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var map: TrackMapView
    private lateinit var profile: TrackProfileView
    private lateinit var info: TextView
    private lateinit var parts: LinearLayout
    private var trace: Trace? = null
    private var track: RideTrack? = null
    private val cuts = ArrayList<Int>()
    private var current = -1
    private val speed by lazy { Settings(this).weatherSpeedKmh }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Dem.init(this)
        val id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        title = "Découper"
        val root = column()
        map = TrackMapView(this, interactive = true)
        root.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(320)))
        root.add(text("Pincer pour zoomer, glisser pour déplacer, double appui pour tout voir.", 12f).apply { alpha = 0.6f })
        profile = TrackProfileView(this)
        root.addView(profile, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(90)).apply { topMargin = dp(10) })
        info = root.add(text("Glisse sur le profil ou touche la carte pour choisir où couper.", 14f).apply { alpha = 0.7f }) as TextView
        map.onSelect = { i -> select(i) }
        profile.onSelect = { i -> select(i) }
        val r = row()
        r.add(button("◂ 100 m") { nudge(-100.0) }, 1f)
        r.add(button("+ Coupe") { addCut() }, 1f)
        r.add(button("100 m ▸") { nudge(100.0) }, 1f)
        root.add(r)
        root.add(section("PARTIES"))
        parts = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        root.add(primaryButton("Créer les parties") { create() })
        root.add(text("Chaque partie pourra ensuite être téléchargée ou enregistrée ; le tracé de l'atelier ne change pas.", 13f).apply { alpha = 0.6f })
        setContentView(ScrollView(this).apply { addView(root) })
        thread {
            val item = GpxWorkshop.list(this).firstOrNull { it.id == id }
            val t = item?.let { GpxWorkshop.load(this, it) }
            val tr = t?.track()
            tr?.profile; tr?.grade
            main.post {
                if (isDestroyed) return@post
                if (t == null || tr == null) { toast("Tracé introuvable"); finish(); return@post }
                trace = t; track = tr
                title = "Découper « ${t.name} »"
                val col = tr.coloring(TrackMode.SLOPE)
                map.track = tr; map.coloring = col
                profile.track = tr; profile.coloring = col
                renderParts()
            }
        }
    }

    private fun select(i: Int) {
        val tr = track ?: return
        if (i !in 0 until tr.size) return
        current = i
        map.selected = i; profile.selected = i
        info.text = tr.describe(i)
    }

    private fun nudge(m: Double) {
        val tr = track ?: return
        if (current < 0) return select(tr.size / 2)
        val target = tr.cum[current] + m
        var i = current
        if (m > 0) while (i < tr.size - 1 && tr.cum[i] < target) i++ else while (i > 0 && tr.cum[i] > target) i--
        select(i)
    }

    private fun addCut() {
        val tr = track ?: return
        if (current <= 0 || current >= tr.size - 1) return toast("Choisis d'abord un point sur le profil ou la carte")
        if (current !in cuts) cuts += current
        cuts.sort()
        renderParts()
    }

    private fun renderParts() {
        val t = trace ?: return
        val tr = track ?: return
        map.labels = cuts.mapIndexed { k, i -> i to "✂ ${k + 1} · km ${Fmt.dec(tr.cum[i] / 1000)}" }
        parts.removeAllViews()
        val ps = GpxTools.split(t, cuts)
        for ((k, p) in ps.withIndex()) {
            val r = row().apply { gravity = Gravity.CENTER_VERTICAL }
            r.add(text("Partie ${k + 1}", 15f), 1f)
            r.add(text(p.summary(speed), 14f).apply { alpha = 0.8f })
            parts.add(r)
        }
        if (cuts.isNotEmpty()) parts.add(TextView(this).apply {
            text = "Retirer la dernière coupe"; textSize = 14f; setTextColor(SPOOR_ORANGE); setPadding(0, dp(8), 0, dp(8))
            setOnClickListener { cuts.removeAt(cuts.size - 1); renderParts() }
        })
    }

    private fun create() {
        val t = trace ?: return
        if (cuts.isEmpty()) return toast("Ajoute au moins une coupe")
        GpxWorkshop.setResults(this, GpxTools.split(t, cuts))
        startActivity(Intent(this, GpxResultActivity::class.java))
    }

    companion object { const val EXTRA_ID = "id" }
}

/** Deux tracés sur la même carte, leurs chiffres côte à côte et leurs profils superposés. */
class GpxCompareActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var box: LinearLayout
    private val speed by lazy { Settings(this).weatherSpeedKmh }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Dem.init(this)
        title = "Comparer"
        box = column()
        setContentView(ScrollView(this).apply { addView(box) })
        load(intent.getStringExtra(EXTRA_A) ?: return finish(), intent.getStringExtra(EXTRA_B) ?: return finish())
    }

    private fun load(idA: String, idB: String) {
        box.removeAllViews()
        box.add(text("Comparaison en cours…", 14f).apply { alpha = 0.7f })
        thread {
            val list = GpxWorkshop.list(this)
            val a = list.firstOrNull { it.id == idA }?.let { GpxWorkshop.load(this, it) }
            val b = list.firstOrNull { it.id == idB }?.let { GpxWorkshop.load(this, it) }
            val cmp = if (a != null && b != null) GpxTools.compare(a, b) else null
            val ta = a?.track(); val tb = b?.track()
            ta?.profile; tb?.profile
            main.post {
                if (isDestroyed) return@post
                if (a == null || b == null || cmp == null || ta == null || tb == null) { toast("Tracés introuvables"); finish(); return@post }
                show(idA, idB, a, b, ta, tb, cmp)
            }
        }
    }

    private fun show(idA: String, idB: String, a: Trace, b: Trace, ta: RideTrack, tb: RideTrack, cmp: GpxTools.Comparison) {
        box.removeAllViews()
        val blue = GpxWorkshop.COLORS[1]
        val map = TrackMapView(this, interactive = true).apply { showMain = false }
        box.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(380)))
        box.add(text("Pincer pour zoomer, glisser pour déplacer, double appui pour tout voir.", 12f).apply { alpha = 0.6f })
        map.track = frameOf(listOf(a, b))
        map.overlays = listOf(TrackMapView.Overlay(ta, SPOOR_ORANGE, 5f), TrackMapView.Overlay(tb, blue, 3f))
        // Les premiers points du cadre sont ceux de A : les indices de A y sont valables.
        map.labels = cmp.divergences.map { (i, len) -> i to "écart ${if (len < 1000) "${len.toInt()} m" else Fmt.km(len)}" }
        fun legend(c: Int, label: String, t: Trace) {
            val r = row().apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, 0) }
            r.addView(colorTag(c)); r.add(text("$label · ${t.name}", 15f), 1f); box.add(r)
        }
        legend(SPOOR_ORANGE, "A", a); legend(blue, "B", b)
        box.add(TextView(this).apply {
            text = "⇄ Inverser A et B"; textSize = 14f; setTextColor(SPOOR_ORANGE); setPadding(0, dp(8), 0, 0)
            setOnClickListener { load(idB, idA) }
        })
        box.add(section("CHIFFRES"))
        fun line(label: String, va: String, vb: String, diff: String) {
            val r = row()
            r.add(text(label, 14f), 1.3f); r.add(text(va, 14f).apply { setTextColor(SPOOR_ORANGE) }, 1f)
            r.add(text(vb, 14f).apply { setTextColor(blue) }, 1f); r.add(text(diff, 14f).apply { alpha = 0.8f; gravity = Gravity.END }, 0.9f)
            box.add(r)
        }
        fun signed(v: Double, unit: String, dec: Boolean = false) = (if (v >= 0) "+" else "−") + (if (dec) Fmt.dec(Math.abs(v)) else Math.abs(v).toInt().toString()) + " $unit"
        line("", "A", "B", "écart")
        line("Distance", Fmt.km(a.lengthM), Fmt.km(b.lengthM), signed((b.lengthM - a.lengthM) / 1000, "km", true))
        line("D+", "${a.gainM.toInt()} m", "${b.gainM.toInt()} m", signed(b.gainM - a.gainM, "m"))
        fun dur(t: Trace) = t.movingS ?: (t.lengthM / 1000 / speed.coerceAtLeast(5) * 3600).toLong()
        fun durLabel(t: Trace) = (if (t.movingS == null) "≈ " else "") + Fmt.duration(dur(t))
        val dd = (dur(b) - dur(a)) / 60
        line(if (a.movingS != null || b.movingS != null) "Durée" else "Durée est.", durLabel(a), durLabel(b), (if (dd >= 0) "+" else "−") + "${Math.abs(dd)} min")
        if (a.timed) line("Départ", hour(a.startMs!!), if (b.timed) hour(b.startMs!!) else "—", "")
        box.add(text("Tracé commun (à 50 m près) : ${(cmp.commonA * 100).toInt()} % de A est sur B, ${(cmp.commonB * 100).toInt()} % de B est sur A.", 14f).apply { setPadding(0, dp(10), 0, 0) })
        if (cmp.divergences.isNotEmpty()) box.add(text("Portions de A qui s'écartent de B : signalées sur la carte avec leur longueur.", 13f).apply { alpha = 0.6f })
        box.add(section("PROFILS"))
        val info = text("", 13f).apply { alpha = 0.7f }
        val pv = CompareProfileView(this, ta, tb, SPOOR_ORANGE, blue) { s -> info.text = s }
        box.addView(pv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(120)))
        box.add(info)
        box.add(text("Glisse sur les profils pour lire l'altitude des deux tracés au même kilomètre.", 13f).apply { alpha = 0.6f })
        box.add(section("GARDER"))
        val r = row()
        r.add(button("Garder A") { GpxWorkshop.setResults(this, listOf(a)); startActivity(Intent(this, GpxResultActivity::class.java)) }, 1f)
        r.add(button("Garder B") { GpxWorkshop.setResults(this, listOf(b)); startActivity(Intent(this, GpxResultActivity::class.java)) }, 1f)
        box.add(r)
    }

    private fun hour(ms: Long) = SimpleDateFormat("dd/MM HH:mm", Locale.FRANCE).format(ms)

    companion object { const val EXTRA_A = "a"; const val EXTRA_B = "b" }
}

/** Profils d'altitude de deux tracés, au même kilomètre ; un appui lit les deux altitudes. */
class CompareProfileView(
    context: Context, private val a: RideTrack, private val b: RideTrack,
    private val ca: Int, private val cb: Int, private val onRead: (String) -> Unit,
) : View(context) {
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * d; strokeJoin = Paint.Join.ROUND }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11 * d; color = Color.GRAY }
    private val mark = Paint().apply { color = Color.WHITE; strokeWidth = 1.5f * d }
    private var sel = -1f
    private val maxLen = max(a.lengthM, b.lengthM).coerceAtLeast(1.0)
    private val all = (a.profile + b.profile).filter { !it.isNaN() }
    private val lo = all.minOrNull() ?: 0.0
    private val hi = max(all.maxOrNull() ?: 1.0, lo + 30)

    private fun at(t: RideTrack, m: Double): Double {
        if (m > t.lengthM) return Double.NaN
        var i = t.cum.indexOfFirst { it >= m }
        if (i < 0) i = t.size - 1
        return t.profile[i]
    }

    override fun onDraw(c: Canvas) {
        if (all.isEmpty()) { c.drawText("Pas d'altitude pour ces tracés", 0f, height / 2f, txt); return }
        val top = 14 * d
        for ((t, col) in listOf(a to ca, b to cb)) {
            line.color = col
            val path = Path(); var started = false
            var j = 0
            for (px in 0 until width step 2) {
                val m = maxLen * px / max(1, width - 1)
                if (m > t.lengthM) break
                while (j < t.size - 1 && t.cum[j] < m) j++
                val e = t.profile[j]
                if (e.isNaN()) continue
                val y = (height - (e - lo) / (hi - lo) * (height - top)).toFloat()
                if (!started) { path.moveTo(px.toFloat(), y); started = true } else path.lineTo(px.toFloat(), y)
            }
            c.drawPath(path, line)
        }
        c.drawText("altitude ${lo.toInt()} – ${all.max().toInt()} m · ${Fmt.km(maxLen)}", 0f, 11 * d, txt)
        if (sel >= 0) c.drawLine(sel, top, sel, height.toFloat(), mark)
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN || e.actionMasked == android.view.MotionEvent.ACTION_MOVE) {
            parent?.requestDisallowInterceptTouchEvent(true)
            sel = e.x.coerceIn(0f, width.toFloat())
            val m = maxLen * sel / max(1, width)
            fun v(x: Double) = if (x.isNaN()) "—" else "${x.toInt()} m"
            onRead("km ${Fmt.dec(m / 1000)} · A ${v(at(a, m))} · B ${v(at(b, m))}")
            invalidate()
        }
        return true
    }
}

/** Résultat d'une fusion, d'une découpe ou d'un choix : télécharger, enregistrer, ou remettre dans l'atelier. */
class GpxResultActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: LinearLayout
    private val speed by lazy { Settings(this).weatherSpeedKmh }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Dem.init(this)
        title = "Résultat"
        root = column()
        setContentView(ScrollView(this).apply { addView(root) })
        intent.getStringExtra(EXTRA_NOTE)?.takeIf { it.isNotBlank() }?.let { root.add(text(it, 14f).apply { setTextColor(SPOOR_ORANGE) }) }
        thread {
            val items = GpxWorkshop.list(this, GpxWorkshop.RESULTS)
            val traces = items.mapNotNull { GpxWorkshop.load(this, it, GpxWorkshop.RESULTS) }
            val tracks = traces.map { it.track() }
            main.post {
                if (isDestroyed) return@post
                if (traces.isEmpty()) { toast("Aucun résultat"); finish(); return@post }
                traces.forEachIndexed { i, t -> card(t, tracks[i], if (traces.size > 1) "PARTIE ${i + 1} SUR ${traces.size}" else "TRACÉ OBTENU") }
            }
        }
    }

    private fun card(t0: Trace, tr: RideTrack, head: String) {
        root.add(section(head))
        val map = TrackMapView(this, interactive = false)
        map.track = tr; map.coloring = tr.coloring(TrackMode.SLOPE)
        root.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(180)))
        val name = EditText(this).apply { setText(t0.name); setSingleLine(); hint = "Nom" }
        root.add(name)
        val facts = listOfNotNull(t0.summary(speed), if (t0.timed) "horodaté" else "sans heures", if (t0.hasSensors) "capteurs gardés" else null)
        root.add(text(facts.joinToString(" · "), 14f).apply { alpha = 0.7f })
        fun current() = t0.renamed(name.text.toString().trim().ifEmpty { t0.name })
        root.add(button("Télécharger le GPX") { download(current()) })
        root.add(button("Enregistrer dans les itinéraires") { saveRoute(current()) })
        val strava = Strava(this)
        val send = CheckBox(this).apply { text = "Envoyer aussi à Strava"; visibility = if (strava.connected && t0.timed) View.VISIBLE else View.GONE }
        root.add(button("Enregistrer dans les sorties") {
            if (!t0.timed) toast("Ce tracé n'a pas d'heures (itinéraire ou sens inverse) : il ne peut pas devenir une sortie")
            else saveRide(current(), send.isChecked)
        }.apply { alpha = if (t0.timed) 1f else 0.4f })
        root.add(send)
        if (!t0.timed) root.add(text("« Sorties » demande un tracé horodaté : une sortie, ou un GPX enregistré pendant une sortie.", 13f).apply { alpha = 0.6f })
        root.add(button("Remettre dans l'atelier") {
            thread { GpxWorkshop.add(this, current(), "Résultat"); main.post { toast("Ajouté à l'atelier"); finish() } }
        })
    }

    private fun safe(n: String) = n.replace(Regex("[^\\p{L}\\p{N} ._()-]+"), "-").trim().take(80).ifEmpty { "trace" }

    /** Copie dans Téléchargements/Spoor, puis la feuille de partage. */
    private fun download(t: Trace) {
        thread {
            val r = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safe(t.name) + ".gpx")
                    put(MediaStore.Downloads.MIME_TYPE, "application/gpx+xml")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Spoor")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Téléchargements inaccessibles")
                contentResolver.openOutputStream(uri)?.use { it.write(t.toGpx().toByteArray()) } ?: error("écriture impossible")
                uri
            }
            main.post {
                r.fold({ uri ->
                    toast("Enregistré dans Téléchargements/Spoor")
                    val share = Intent(Intent.ACTION_SEND).setType("application/gpx+xml").putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(Intent.createChooser(share, "Partager le GPX"))
                }, { toast("Téléchargement impossible : ${it.message}") })
            }
        }
    }

    private fun saveRoute(t: Trace) {
        thread {
            val r = runCatching { Routes(this).importGpx(t.toGpx(), t.name, "Atelier") }
            main.post { toast(r.fold({ "Ajouté aux itinéraires : ${it.name}" }, { "Enregistrement impossible : ${it.message}" })) }
        }
    }

    private fun saveRide(t: Trace, toStrava: Boolean) {
        thread {
            val r = runCatching {
                val base = "spoor-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.FRANCE).format(t.startMs!!)
                val dir = Rides.dir(this)
                var fname = "$base.gpx"; var k = 2
                while (File(dir, fname).exists()) { fname = "$base-$k.gpx"; k++ }
                File(dir, fname).writeText(t.toGpx())
                Rides.edit(this, fname, null, t.name, null)
                fname
            }
            val up = if (toStrava && r.isSuccess) runCatching {
                val copy = File(cacheDir, r.getOrThrow()); copy.writeText(t.toGpx())
                Strava(this).uploadGpx(copy, t.name)
            } else null
            main.post {
                toast(r.fold({ "Ajouté aux sorties" + when {
                    up == null -> ""
                    up.isSuccess -> " et envoyé à Strava"
                    else -> " ; envoi Strava impossible : ${up.exceptionOrNull()?.message}"
                } }, { "Enregistrement impossible : ${it.message}" }))
            }
        }
    }

    companion object { const val EXTRA_NOTE = "note" }
}
