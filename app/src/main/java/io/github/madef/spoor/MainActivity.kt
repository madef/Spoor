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
        startButton = root.add(button("Démarrer une sortie") {
            if (ensurePermissions()) startActivity(Intent(this, RideActivity::class.java))
        }.apply { textSize = 20f }) as Button
        stopButton = root.add(button("Terminer la sortie") {
            SpoorService.stop(this)
        }) as Button

        root.add(title("État"))
        status = root.add(text("", 15f)) as TextView

        root.add(title("Configuration"))
        root.add(button("Capteurs") { startActivity(Intent(this, SensorsActivity::class.java)) })
        root.add(button("Réglages") { startActivity(Intent(this, SettingsActivity::class.java)) })
        root.add(button("Diagnostic (journal, gestes, capteurs bruts)") {
            if (ensurePermissions()) startActivity(Intent(this, RideTestActivity::class.java))
        })
        root.add(button("Accorder les autorisations") { ensurePermissions() })
        root.add(button("Rechercher une mise à jour") { Updater.check(this, quiet = false) })
        root.add(text("Version ${versionName()}", 13f))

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
        startButton.text = if (Hub.serviceRunning) "Reprendre l'écran de sortie" else "Démarrer une sortie"
        stopButton.isEnabled = Hub.serviceRunning
        val lines = mutableListOf<String>()
        lines += if (Hub.serviceRunning) "Sortie en cours" else "Aucune sortie en cours"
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
