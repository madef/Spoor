package io.github.madef.spoor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Accueil : démarrer une sortie, gérer les capteurs, réglages, diagnostic. */
class MainActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var chips: LinearLayout
    private lateinit var stopRow: android.view.View
    private lateinit var routesBox: LinearLayout
    private lateinit var rideBox: LinearLayout
    private lateinit var navPage: ScrollView
    private lateinit var configPage: ScrollView
    private val tabViews = mutableListOf<Pair<TextView, android.widget.ImageView>>()
    private var tab = 0
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val refresh: () -> Unit = { updateStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Crash.install(this)
        settings = Settings(this)
        tab = savedInstanceState?.getInt("tab") ?: 0

        // ---- Onglet Naviguer : démarrer en libre ou sur un itinéraire récent, dernière sortie.
        val nav = column()
        nav.setPadding(dp(16), dp(12), dp(16), dp(20))
        // État : une pastille par source (GPS pendant une sortie, capteurs), orange quand elle émet.
        chips = row()
        nav.add(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        })
        nav.add(section("NAVIGUER"))
        nav.add(buildTile(HomeTile(R.drawable.ic_play, { startTitle() }, { startStatus() }, accent = true, wide = true) {
            if (!ensurePermissions()) return@HomeTile
            // Sortie libre : on quitte l'itinéraire suivi ; pendant une sortie, on la reprend telle quelle.
            if (!Hub.serviceRunning) Routes(this).activeId = null
            startActivity(Intent(this, RideActivity::class.java))
        }))
        stopRow = nav.add(buildTile(HomeTile(R.drawable.ic_stop, { "Terminer la sortie" }, { "Enregistre et envoie la sortie" }, accent = true, wide = true) {
            SpoorService.stop(this)
        }))
        nav.add(section("MES ITINÉRAIRES"))
        routesBox = nav.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        nav.add(section("MES SORTIES"))
        rideBox = nav.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        navPage = ScrollView(this).apply { addView(nav) }

        // ---- Onglet Configuration : tuiles grises.
        val conf = column()
        conf.setPadding(dp(16), dp(12), dp(16), dp(20))
        conf.add(section("CONFIGURATION"))
        val grid = conf.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        addTiles(grid, listOf(
            HomeTile(R.drawable.ic_offline, { "Cartes hors ligne" }, { mapsStatus() }) { startActivity(Intent(this, MapsActivity::class.java)) },
            HomeTile(R.drawable.ic_tiles, { "Profils d'écran" }, { "Utilisé : " + settings.activeProfile.name }) { startActivity(Intent(this, ProfilesActivity::class.java)) },
            HomeTile(R.drawable.ic_route, { "Atelier GPX" }, { "Fusionner, découper, comparer" }) { startActivity(Intent(this, GpxWorkshopActivity::class.java)) },
            HomeTile(R.drawable.ic_sensor, { "Capteurs" }, { sensorsStatus() }) { startActivity(Intent(this, SensorsActivity::class.java)) },
            HomeTile(R.drawable.ic_bike, { "Vélos et cycliste" }, { settings.bikes.size.let { n -> if (n == 0) "Aucun vélo" else "$n vélo" + (if (n > 1) "s" else "") } }) { startActivity(Intent(this, BikesActivity::class.java)) },
            HomeTile(R.drawable.ic_tab_heart, { "Profil sportif" }, { sportStatus() }) { startActivity(Intent(this, SportProfileActivity::class.java)) },
            HomeTile(R.drawable.ic_strava, { "Strava" }, { "Envoi des sorties" }) { startActivity(Intent(this, StravaActivity::class.java)) },
            HomeTile(R.drawable.ic_gear, { "Réglages" }, { "Écran, gestes, carte" }) { startActivity(Intent(this, SettingsActivity::class.java)) },
            HomeTile(R.drawable.ic_update, { "Mise à jour" }, { "Version ${versionName()}" }) { Updater.check(this, quiet = false) },
            HomeTile(R.drawable.ic_diag, { "Diagnostic" }, { "Journal et capteurs" }) {
                if (ensurePermissions()) startActivity(Intent(this, RideTestActivity::class.java))
            },
        ))
        configPage = ScrollView(this).apply { addView(conf) }

        // ---- Barre d'onglets en bas.
        val fg = TextView(this).currentTextColor
        val tabs = row().apply {
            setPadding(0, dp(6), 0, dp(10))
            background = android.graphics.drawable.LayerDrawable(arrayOf(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.argb(0x30, android.graphics.Color.red(fg), android.graphics.Color.green(fg), android.graphics.Color.blue(fg))),
                android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK),
            )).apply { setLayerInset(1, 0, dp(1), 0, 0) }
        }
        listOf(R.drawable.ic_play to "Naviguer", R.drawable.ic_gear to "Configuration").forEachIndexed { i, (icon, label) ->
            val cell = column().apply {
                setPadding(0, dp(4), 0, dp(4))
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(4), 0, dp(4))
                isClickable = true
                setOnClickListener { selectTab(i) }
            }
            val iv = android.widget.ImageView(this).apply { setImageResource(icon) }
            cell.addView(iv, LinearLayout.LayoutParams(dp(24), dp(24)))
            val tv = text(label, 12f).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL }
            cell.addView(tv)
            tabViews += tv to iv
            tabs.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        val pages = android.widget.FrameLayout(this).apply {
            addView(navPage); addView(configPage)
        }
        setContentView(column().apply {
            setPadding(0, 0, 0, 0)
            addView(pages, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(tabs, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        })
        selectTab(tab)
        ensurePermissions()
        // Recherche discrète au lancement, jamais pendant une sortie.
        if (savedInstanceState == null && !Hub.serviceRunning) Updater.check(this, quiet = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tab)
    }

    private fun selectTab(i: Int) {
        tab = i
        navPage.visibility = if (i == 0) android.view.View.VISIBLE else android.view.View.GONE
        configPage.visibility = if (i == 1) android.view.View.VISIBLE else android.view.View.GONE
        val fg = TextView(this).currentTextColor
        tabViews.forEachIndexed { j, (tv, iv) ->
            val c = if (j == i) SPOOR_ORANGE else android.graphics.Color.argb(0x99, android.graphics.Color.red(fg), android.graphics.Color.green(fg), android.graphics.Color.blue(fg))
            tv.setTextColor(c)
            iv.imageTintList = android.content.res.ColorStateList.valueOf(c)
        }
    }

    override fun onResume() {
        super.onResume()
        Hub.addDataListener(refresh)
        updateStatus()
        renderRoutes()
        loadLastRide()
    }

    override fun onPause() {
        Hub.removeDataListener(refresh)
        super.onPause()
    }

    private class HomeTile(
        val icon: Int, val title: () -> String, val status: () -> String,
        val accent: Boolean = false, val wide: Boolean = false, val onClick: () -> Unit,
    )
    private val tileTexts = mutableListOf<Triple<TextView, TextView, HomeTile>>()

    private fun addTiles(grid: LinearLayout, tiles: List<HomeTile>) {
        tiles.chunked(2).forEach { pair ->
            val r = row()
            pair.forEach { r.addView(buildTile(it), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)) }
            if (pair.size == 1) r.addView(android.view.View(this), LinearLayout.LayoutParams(0, 0, 1f))
            grid.add(r)
        }
    }

    /** Tuile de l'accueil : icône, titre et une ligne d'état. Contour orange pour Naviguer, gris pour la configuration. */
    private fun buildTile(t: HomeTile): android.view.View {
        val fg = TextView(this).currentTextColor
        val tint = if (t.accent) SPOOR_ORANGE else fg
        val box = LinearLayout(this).apply {
            orientation = if (t.wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            if (t.wide) gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                if (t.wide) setStroke(dp(2), SPOOR_ORANGE)
                else setStroke(dp(1), android.graphics.Color.argb(0x40, android.graphics.Color.red(fg), android.graphics.Color.green(fg), android.graphics.Color.blue(fg)))
            }
            isClickable = true
            foreground = getDrawable(android.R.drawable.list_selector_background)
            setOnClickListener { t.onClick() }
        }
        val iconSize = if (t.wide) 36 else 32
        box.addView(android.widget.ImageView(this).apply {
            setImageResource(t.icon)
            imageTintList = android.content.res.ColorStateList.valueOf(tint)
        }, LinearLayout.LayoutParams(dp(iconSize), dp(iconSize)))
        val texts = if (t.wide) LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            box.addView(this, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        } else box
        val title = text("", if (t.wide) 18f else 16f, true).apply {
            if (!t.wide) setPadding(0, dp(10), 0, 0)
            if (t.wide) setTextColor(SPOOR_ORANGE)
        }
        texts.addView(title)
        val st = text("", 13f).apply { alpha = 0.7f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        texts.addView(st)
        tileTexts += Triple(title, st, t)
        return android.widget.FrameLayout(this).apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(box, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        }
    }

    private fun activeRouteName(): String? =
        Routes(this).let { r -> r.activeId?.let { id -> r.list().firstOrNull { it.id == id }?.name } }

    private fun startTitle(): String =
        if (Hub.serviceRunning) "Reprendre la sortie" else "Démarrer une sortie libre"

    private fun startStatus(): String {
        if (Hub.serviceRunning) return activeRouteName()?.let { "Avec « $it »" } ?: "Sortie libre en cours"
        val bike = settings.defaultBikeId?.let { id -> settings.bikes.firstOrNull { it.id == id }?.name }
        return listOfNotNull("Sans itinéraire", "profil " + settings.activeProfile.name, bike?.let { "vélo $it" }).joinToString(" · ")
    }

    /** Petit bouton à contour orange (« Suivre »), plus bas que les boutons habituels. */
    private fun smallButton(label: String, filled: Boolean, onClick: () -> Unit): TextView = text(label, 13f, true).apply {
        setTextColor(if (filled) android.graphics.Color.BLACK else SPOOR_ORANGE)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(99).toFloat()
            setStroke(dp(2), SPOOR_ORANGE)
            if (filled) setColor(SPOOR_ORANGE)
        }
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun outlinedBox(): LinearLayout = LinearLayout(this).apply {
        val fg = TextView(this@MainActivity).currentTextColor
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), android.graphics.Color.argb(0x40, android.graphics.Color.red(fg), android.graphics.Color.green(fg), android.graphics.Color.blue(fg)))
        }
        isClickable = true
        foreground = getDrawable(android.R.drawable.list_selector_background)
    }

    private fun link(label: String, onClick: () -> Unit): TextView = text(label, 14f).apply {
        setTextColor(SPOOR_ORANGE)
        setPadding(dp(6), dp(8), dp(6), dp(8))
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** Itinéraires récents (le suivi en premier) avec vignette ; « Suivre » démarre la sortie dessus. */
    private fun renderRoutes() {
        routesBox.removeAllViews()
        val routes = Routes(this)
        val all = routes.list()
        val active = routes.activeId
        val recent = all.reversed().sortedByDescending { it.id == active }.take(3)
        if (all.isEmpty()) routesBox.add(text("Aucun itinéraire. Importe-en depuis Komoot, Strava ou un fichier GPX.", 14f).apply { alpha = 0.7f; setPadding(dp(6), 0, dp(6), 0) })
        val w = dp(64); val h = dp(48)
        recent.forEach { e ->
            val box = outlinedBox().apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setOnClickListener { startActivity(Intent(this@MainActivity, RouteActivity::class.java).putExtra(RouteActivity.EXTRA_ID, e.id)) }
            }
            val thumb = android.widget.ImageView(this).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(android.graphics.Color.BLACK) }
            }
            box.addView(thumb, LinearLayout.LayoutParams(w, h))
            val texts = column().apply { setPadding(dp(10), 0, dp(8), 0) }
            texts.addView(text(e.name, 15f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            texts.addView(text(String.format(java.util.Locale.FRANCE, "%.0f km", e.lengthM / 1000) +
                (if (e.gainM > 0) " · ${e.gainM.toInt()} m" else "") + " · ${e.source}", 12.5f).apply { alpha = 0.7f })
            box.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val followed = e.id == active && Hub.serviceRunning
            box.addView(smallButton(if (followed) "Suivi" else "Suivre", followed) {
                if (!ensurePermissions()) return@smallButton
                routes.activeId = e.id
                if (Hub.serviceRunning) routes.load(e.id)?.let { Navigator.start(it) }
                startActivity(Intent(this, RideActivity::class.java))
            })
            routesBox.addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
            kotlin.concurrent.thread(name = "vignette-accueil") {
                val bmp = runCatching {
                    RideTrack.cachedThumbnail(this, "route:${e.id}", w, h) {
                        routes.load(e.id)?.let { r -> RideTrack.fromPoints(r.lat, r.lon, r.ele) }
                    }
                }.getOrNull()
                main.post { if (!isDestroyed && bmp != null) thumb.setImageBitmap(bmp) }
            }
        }
        routesBox.add(link(if (all.isEmpty()) "Importer un itinéraire ›" else "Tous les itinéraires (${all.size}) ›") {
            startActivity(Intent(this, RoutesActivity::class.java))
        })
        routesBox.add(link("Atelier GPX : fusionner, découper, comparer ›") {
            startActivity(Intent(this, GpxWorkshopActivity::class.java))
        })
    }

    private fun chip(label: String, on: Boolean): TextView = TextView(this).apply {
        val fg = currentTextColor
        textSize = 12.5f
        setPadding(dp(10), dp(4), dp(10), dp(4))
        val dot = if (on) SPOOR_ORANGE else android.graphics.Color.argb(0x80, android.graphics.Color.red(fg), android.graphics.Color.green(fg), android.graphics.Color.blue(fg))
        setTextColor(android.graphics.Color.argb(0xB0, android.graphics.Color.red(fg), android.graphics.Color.green(fg), android.graphics.Color.blue(fg)))
        text = android.text.SpannableString("●  $label").apply {
            setSpan(android.text.style.ForegroundColorSpan(dot), 0, 1, 0)
        }
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(99).toFloat()
            setStroke(dp(1), android.graphics.Color.argb(0x40, android.graphics.Color.red(fg), android.graphics.Color.green(fg), android.graphics.Color.blue(fg)))
        }
    }

    private fun routesStatus(): String {
        val r = Routes(this)
        val l = r.list()
        val active = r.activeId?.let { id -> l.firstOrNull { it.id == id }?.name }
        return active?.let { "Suivi : $it" } ?: if (l.isEmpty()) "Aucun itinéraire" else "${l.size} itinéraire" + (if (l.size > 1) "s" else "")
    }

    private fun sportStatus(): String {
        val ftp = SportProfile.current(this, SportProfile.FTP)
        val hr = SportProfile.current(this, SportProfile.HR_MAX)
        return listOf(ftp?.let { "FTP $it W" } ?: "FTP estimée", hr?.let { "FC max $it" } ?: "FC max estimée").joinToString(" · ")
    }

    private fun mapsStatus(): String {
        val n = OfflineMaps.installed(this).size
        return if (n == 0) "Aucune carte" else "$n carte" + (if (n > 1) "s" else "") + " sur le téléphone"
    }

    private fun sensorsStatus(): String {
        val s = settings.sensors
        if (s.isEmpty()) return "Aucun capteur"
        val on = s.count { Hub.deviceStatus[it.address].let { st -> st != null && (st.startsWith("connecté") || st.startsWith("reçoit")) } }
        return if (Hub.serviceRunning) "$on sur ${s.size} connecté" + (if (on > 1) "s" else "") else "${s.size} enregistré" + (if (s.size > 1) "s" else "")
    }

    private fun updateStatus() {
        tileTexts.forEach { (title, st, t) -> title.text = t.title(); st.text = t.status() }
        stopRow.visibility = if (Hub.serviceRunning) android.view.View.VISIBLE else android.view.View.GONE
        chips.removeAllViews()
        val list = mutableListOf<Pair<String, Boolean>>()
        if (Hub.serviceRunning) list += (if (Hub.gpsFresh) "GPS" else "GPS en attente") to Hub.gpsFresh
        settings.sensors.forEach { s ->
            val st = Hub.deviceStatus[s.address]
            list += s.name to (st != null && (st.startsWith("connecté") || st.startsWith("reçoit")))
        }
        val missing = neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) list += "Autorisations manquantes" to false
        list.forEach { (label, on) ->
            chips.addView(chip(label, on), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        }
        chips.visibility = if (list.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    /** Dernière sortie (lecture des GPX hors du fil principal) : date et chiffres clés. */
    private fun loadLastRide() {
        kotlin.concurrent.thread(name = "derniere-sortie") {
            val last = runCatching { Rides.list(this).firstOrNull() }.getOrNull()
            main.post { if (!isDestroyed) renderLastRide(last) }
        }
    }

    private fun renderLastRide(last: RideSummary?) {
        rideBox.removeAllViews()
        if (last != null) {
            val box = outlinedBox().apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(12))
                setOnClickListener { startActivity(Intent(this@MainActivity, RideDetailActivity::class.java).putExtra("name", last.name)) }
            }
            val fr = java.util.Locale.FRANCE
            box.addView(text(java.text.SimpleDateFormat("EEEE d MMMM, HH:mm", fr).format(java.util.Date(last.startMs))
                .replaceFirstChar { it.uppercase() }, 13f).apply { alpha = 0.7f })
            val figures = row().apply { setPadding(0, dp(6), 0, 0) }
            fun fig(value: String, unit: String) {
                val c = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, dp(18), 0) }
                c.addView(text(value, 20f, true).apply { typeface = android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.BOLD) })
                c.addView(text(unit, 11f).apply { alpha = 0.6f })
                figures.addView(c)
            }
            fig(String.format(fr, "%.1f", last.distanceM / 1000), "km")
            fig(String.format(fr, "%d:%02d", last.movingS / 3600, last.movingS % 3600 / 60), "temps")
            fig("${last.gainM.toInt()}", "m D+")
            last.avgPower?.let { fig("$it", "W moy.") }
            box.addView(figures)
            rideBox.addView(box)
        } else rideBox.add(text("Aucune sortie pour l'instant.", 14f).apply { alpha = 0.7f; setPadding(dp(6), 0, dp(6), 0) })
        rideBox.add(link("Toutes les sorties ›") { startActivity(Intent(this, RidesActivity::class.java)) })
    }

    private fun neededPermissions(): List<String> {
        val list = mutableListOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        return list
    }

    /** Demande les autorisations manquantes ; renvoie vrai si tout est déjà accordé. */
    private fun ensurePermissions(): Boolean {
        val missing = neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return true
        requestPermissions(missing.toTypedArray(), 1)
        return false
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updateStatus()
    }

    private fun versionName(): String = packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
}
