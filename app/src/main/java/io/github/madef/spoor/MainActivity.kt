package io.github.madef.spoor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Accueil : démarrer une sortie, gérer les capteurs, réglages, diagnostic. */
class MainActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var status: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var routeLine: TextView
    private val refresh: () -> Unit = { updateStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)

        val root = column()
        root.setPadding(dp(20), dp(20), dp(20), dp(20))
        startButton = root.add(primaryButton("Démarrer une sortie") {
            if (ensurePermissions()) startActivity(Intent(this, RideActivity::class.java))
        }) as Button
        routeLine = root.add(text("", 14f).apply {
            alpha = 0.75f
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setOnClickListener { startActivity(Intent(this@MainActivity, RoutesActivity::class.java)) }
        }) as TextView
        stopButton = root.add(button("Terminer la sortie") { SpoorService.stop(this) }) as Button

        root.add(section("ÉTAT"))
        status = root.add(text("", 15f)) as TextView

        root.add(section("SORTIES"))
        root.add(listItem("Mes sorties", "Distance, temps et dénivelé de tes sorties") {
            startActivity(Intent(this, RidesActivity::class.java))
        })

        root.add(section("CONFIGURATION"))
        val grid = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        val tiles = listOf(
            HomeTile(R.drawable.ic_route, "Itinéraires", { routesStatus() }) { startActivity(Intent(this, RoutesActivity::class.java)) },
            HomeTile(R.drawable.ic_offline, "Cartes hors ligne", { mapsStatus() }) { startActivity(Intent(this, MapsActivity::class.java)) },
            HomeTile(R.drawable.ic_tiles, "Profils d'écran", { "Utilisé : " + settings.activeProfile.name }) { startActivity(Intent(this, ProfilesActivity::class.java)) },
            HomeTile(R.drawable.ic_sensor, "Capteurs", { sensorsStatus() }) { startActivity(Intent(this, SensorsActivity::class.java)) },
            HomeTile(R.drawable.ic_bike, "Vélos et cycliste", { settings.bikes.size.let { n -> if (n == 0) "Aucun vélo" else "$n vélo" + (if (n > 1) "s" else "") } }) { startActivity(Intent(this, BikesActivity::class.java)) },
            HomeTile(R.drawable.ic_strava, "Strava", { "Envoi des sorties" }) { startActivity(Intent(this, StravaActivity::class.java)) },
            HomeTile(R.drawable.ic_gear, "Réglages", { "Écran, gestes, carte" }) { startActivity(Intent(this, SettingsActivity::class.java)) },
            HomeTile(R.drawable.ic_update, "Mise à jour", { "Version ${versionName()}" }) { Updater.check(this, quiet = false) },
            HomeTile(R.drawable.ic_diag, "Diagnostic", { "Journal et capteurs" }) {
                if (ensurePermissions()) startActivity(Intent(this, RideTestActivity::class.java))
            },
        )
        tiles.chunked(2).forEach { pair ->
            val r = row()
            pair.forEach { r.addView(buildTile(it), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)) }
            if (pair.size == 1) r.addView(android.view.View(this), LinearLayout.LayoutParams(0, 0, 1f))
            grid.add(r)
        }

        setContentView(ScrollView(this).apply { addView(root) })
        ensurePermissions()
        // Recherche discrète au lancement, jamais pendant une sortie.
        if (savedInstanceState == null && !Hub.serviceRunning) Updater.check(this, quiet = true)
    }

    override fun onResume() {
        super.onResume()
        Hub.addDataListener(refresh)
        updateStatus()
    }

    override fun onPause() {
        Hub.removeDataListener(refresh)
        super.onPause()
    }

    private class HomeTile(val icon: Int, val title: String, val status: () -> String, val onClick: () -> Unit)
    private val tileStatus = mutableListOf<Pair<TextView, () -> String>>()

    /** Tuile de l'accueil : icône, titre et une ligne d'état. */
    private fun buildTile(t: HomeTile): android.view.View {
        val fg = TextView(this).currentTextColor
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), android.graphics.Color.argb(0x40, android.graphics.Color.red(fg), android.graphics.Color.green(fg), android.graphics.Color.blue(fg)))
            }
            isClickable = true
            foreground = getDrawable(android.R.drawable.list_selector_background)
            setOnClickListener { t.onClick() }
        }
        box.addView(android.widget.ImageView(this).apply {
            setImageResource(t.icon)
            imageTintList = android.content.res.ColorStateList.valueOf(fg)
        }, LinearLayout.LayoutParams(dp(32), dp(32)))
        box.addView(text(t.title, 16f, true).apply { setPadding(0, dp(10), 0, 0) })
        val st = text("", 13f).apply { alpha = 0.7f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        box.addView(st)
        tileStatus += st to t.status
        return android.widget.FrameLayout(this).apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(box, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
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
        tileStatus.forEach { (v, f) -> v.text = f() }
        val routeName = Routes(this).let { r -> r.activeId?.let { id -> r.list().firstOrNull { it.id == id }?.name } }
        startButton.text = if (Hub.serviceRunning) "Reprendre la sortie" else "Démarrer une sortie"
        // Le nom de l'itinéraire suivi sous le bouton (il peut être long) ; un appui pour en changer.
        routeLine.text = if (routeName != null) "Avec l'itinéraire « $routeName »" else "Sans itinéraire"
        stopButton.visibility = if (Hub.serviceRunning) android.view.View.VISIBLE else android.view.View.GONE
        val lines = mutableListOf<String>()
        lines += if (Hub.serviceRunning) "Sortie en cours" else "Aucune sortie en cours"
        if (!Hub.serviceRunning) Hub.lastRide?.let { lines += it }
        val sensors = settings.sensors
        lines += if (sensors.isEmpty()) "Aucun capteur enregistré" else sensors.joinToString("\n") {
            "${it.name} (${it.kind}) : ${Hub.deviceStatus[it.address] ?: "non connecté"}"
        }
        val missing = neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) lines += "Autorisations manquantes : ${missing.joinToString { it.substringAfterLast('.') }}"
        status.text = lines.joinToString("\n")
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
