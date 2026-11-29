package io.github.madef.spoor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView

/** Accueil : démarrer une sortie, gérer les capteurs, réglages, diagnostic. */
class MainActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var status: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private val refresh: () -> Unit = { updateStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)

        val root = column()
        root.setPadding(dp(20), dp(20), dp(20), dp(20))
        startButton = root.add(primaryButton("Démarrer une sortie") {
            if (ensurePermissions()) startActivity(Intent(this, RideActivity::class.java))
        }) as Button
        stopButton = root.add(button("Terminer la sortie") { SpoorService.stop(this) }) as Button

        root.add(section("ÉTAT"))
        status = root.add(text("", 15f)) as TextView

        root.add(section("CONFIGURATION"))
        root.add(listItem("Itinéraires", "Importer un GPX ou un itinéraire Strava, choisir celui à suivre") {
            startActivity(Intent(this, RoutesActivity::class.java))
        })
        root.add(listItem("Cartes hors ligne", "Télécharger la carte d'une région ou d'un pays sur le téléphone") {
            startActivity(Intent(this, MapsActivity::class.java))
        })
        root.add(listItem("Capteurs", "Rechercher, ajouter et retirer des capteurs Bluetooth") {
            startActivity(Intent(this, SensorsActivity::class.java))
        })
        root.add(listItem("Strava", "Connexion, import des vélos, envoi automatique des sorties") {
            startActivity(Intent(this, StravaActivity::class.java))
        })
        root.add(listItem("Vélos et cycliste", "Vélo choisi selon les capteurs, poids pour la puissance estimée") {
            startActivity(Intent(this, BikesActivity::class.java))
        })
        root.add(listItem("Champs de l'écran", "Ordre et visibilité des données affichées") {
            startActivity(Intent(this, FieldsActivity::class.java))
        })
        root.add(listItem("Réglages", "Écran de sortie, gestes, roue, autorisations") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        root.add(listItem("Mise à jour", "Chercher une nouvelle version sur GitHub") {
            Updater.check(this, quiet = false)
        })
        root.add(listItem("Diagnostic", "Journal, gestes et valeurs brutes des capteurs") {
            if (ensurePermissions()) startActivity(Intent(this, RideTestActivity::class.java))
        })
        root.add(text("Version ${versionName()}", 13f).apply { alpha = 0.6f; setPadding(0, dp(24), 0, 0) })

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

    private fun updateStatus() {
        val routeName = Routes(this).let { r -> r.activeId?.let { id -> r.list().firstOrNull { it.id == id }?.name } }
        startButton.text = when {
            Hub.serviceRunning -> "Reprendre la sortie"
            routeName != null -> "Démarrer avec « $routeName »"
            else -> "Démarrer une sortie"
        }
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
