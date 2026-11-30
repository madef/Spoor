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
    private lateinit var stopTile: android.view.View
    private val refresh: () -> Unit = { updateStatus() }
    @Volatile private var lastRideText: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)

        val root = column()
        root.setPadding(dp(16), dp(12), dp(16), dp(20))
        // État : une pastille par source (GPS pendant une sortie, capteurs), orange quand elle émet.
        chips = row()
        root.add(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        })

        root.add(section("NAVIGUER"))
        root.add(buildTile(HomeTile(R.drawable.ic_play, { startTitle() }, { startStatus() }, accent = true, wide = true) {
            if (ensurePermissions()) startActivity(Intent(this, RideActivity::class.java))
        }))
        stopTile = root.add(buildTile(HomeTile(R.drawable.ic_stop, { "Terminer la sortie" }, { "Enregistre et envoie la sortie" }, accent = true, wide = true) {
            SpoorService.stop(this)
        }))
        val navGrid = root.add(column()) as LinearLayout
        addTiles(navGrid, listOf(
            HomeTile(R.drawable.ic_route, { "Mes itinéraires" }, { routesStatus() }, accent = true) { startActivity(Intent(this, RoutesActivity::class.java)) },
            HomeTile(R.drawable.ic_rides, { "Mes sorties" }, { lastRideText ?: "Distance, temps, dénivelé" }, accent = true) { startActivity(Intent(this, RidesActivity::class.java)) },
        ))

        root.add(section("CONFIGURATION"))
        val grid = root.add(column()) as LinearLayout
        addTiles(grid, listOf(
            HomeTile(R.drawable.ic_offline, { "Cartes hors ligne" }, { mapsStatus() }) { startActivity(Intent(this, MapsActivity::class.java)) },
            HomeTile(R.drawable.ic_tiles, { "Profils d'écran" }, { "Utilisé : " + settings.activeProfile.name }) { startActivity(Intent(this, ProfilesActivity::class.java)) },
            HomeTile(R.drawable.ic_sensor, { "Capteurs" }, { sensorsStatus() }) { startActivity(Intent(this, SensorsActivity::class.java)) },
            HomeTile(R.drawable.ic_bike, { "Vélos et cycliste" }, { settings.bikes.size.let { n -> if (n == 0) "Aucun vélo" else "$n vélo" + (if (n > 1) "s" else "") } }) { startActivity(Intent(this, BikesActivity::class.java)) },
            HomeTile(R.drawable.ic_strava, { "Strava" }, { "Envoi des sorties" }) { startActivity(Intent(this, StravaActivity::class.java)) },
            HomeTile(R.drawable.ic_gear, { "Réglages" }, { "Écran, gestes, carte" }) { startActivity(Intent(this, SettingsActivity::class.java)) },
            HomeTile(R.drawable.ic_update, { "Mise à jour" }, { "Version ${versionName()}" }) { Updater.check(this, quiet = false) },
            HomeTile(R.drawable.ic_diag, { "Diagnostic" }, { "Journal et capteurs" }) {
                if (ensurePermissions()) startActivity(Intent(this, RideTestActivity::class.java))
            },
        ))

        setContentView(ScrollView(this).apply { addView(root) })
        ensurePermissions()
        // Recherche discrète au lancement, jamais pendant une sortie.
        if (savedInstanceState == null && !Hub.serviceRunning) Updater.check(this, quiet = true)
    }

    override fun onResume() {
        super.onResume()
        Hub.addDataListener(refresh)
        updateStatus()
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

    private fun startTitle(): String = when {
        Hub.serviceRunning -> "Reprendre la sortie"
        activeRouteName() != null -> "Démarrer la sortie"
        else -> "Démarrer une sortie libre"
    }

    private fun startStatus(): String {
        val route = activeRouteName()
        val bike = settings.defaultBikeId?.let { id -> settings.bikes.firstOrNull { it.id == id }?.name }
        val tail = listOfNotNull("Profil " + settings.activeProfile.name, bike?.let { "vélo $it" }).joinToString(" · ")
        return if (route != null) "Avec « $route » · $tail" else tail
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
        stopTile.visibility = if (Hub.serviceRunning) android.view.View.VISIBLE else android.view.View.GONE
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

    /** Résumé de la dernière sortie pour la tuile « Mes sorties » (lecture des GPX hors du fil principal). */
    private fun loadLastRide() {
        Thread {
            val last = runCatching { Rides.list(this).firstOrNull() }.getOrNull() ?: return@Thread
            val day = java.text.SimpleDateFormat("d MMM", java.util.Locale.FRANCE).format(java.util.Date(last.startMs))
            lastRideText = "Dernière : $day · " + String.format(java.util.Locale.FRANCE, "%.0f km", last.distanceM / 1000)
            runOnUiThread { updateStatus() }
        }.start()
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
