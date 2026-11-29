package io.github.madef.spoor

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView

/** Écran d'accueil : permissions, réglages des gestes et accès aux autres écrans. */
class MainActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var status: TextView
    private val refresh: () -> Unit = { updateStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)

        val root = column()
        root.add(text("Version de test ${versionName()}", 14f))

        root.add(title("Écrans"))
        root.add(button("Capteurs : rechercher et ajouter") {
            startActivity(Intent(this, SensorsActivity::class.java))
        })
        root.add(button("Écran de test (données, gestes, tactile)") {
            if (ensurePermissions()) startActivity(Intent(this, RideTestActivity::class.java))
        })
        root.add(button("Arrêter le service") { SpoorService.stop(this) })

        root.add(title("État"))
        status = root.add(text("", 14f)) as TextView

        root.add(title("Gestes du capteur de proximité"))
        root.add(text("Passage simple : la main passe devant le capteur moins de « durée max d'un passage ». " +
            "Double passage : deux passages dans le « délai du second passage ». " +
            "Main posée : la main reste devant au moins « durée main posée ».", 14f))
        root.add(numberField("Durée max d'un passage (ms)", settings.maxPassMs) { settings.maxPassMs = it })
        root.add(numberField("Délai du second passage (ms)", settings.doubleWindowMs) { settings.doubleWindowMs = it })
        root.add(numberField("Durée main posée (ms)", settings.holdMs) { settings.holdMs = it })
        root.add(CheckBox(this).apply {
            text = "Rallumer l'écran sur un geste quand il est éteint"
            isChecked = settings.wakeOnGesture
            setOnCheckedChangeListener { _, checked -> settings.wakeOnGesture = checked }
        })

        root.add(title("Capteur de vitesse"))
        root.add(numberField("Circonférence de roue (mm)", settings.wheelMm.toLong()) { settings.wheelMm = it.toInt() })

        root.add(title("Autorisations"))
        root.add(button("Accorder Bluetooth et notifications") { ensurePermissions() })
        if (Build.VERSION.SDK_INT >= 34) {
            root.add(button("Autoriser les notifications plein écran (réveil de l'écran)") {
                startActivity(
                    Intent(AndroidSettings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT)
                        .setData(Uri.parse("package:$packageName"))
                )
            })
        }
        root.add(button("Désactiver l'optimisation de batterie pour Spoor") {
            startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })

        setContentView(ScrollView(this).apply { addView(root) })
        ensurePermissions()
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
        val lines = mutableListOf<String>()
        lines += "Service : ${if (Hub.serviceRunning) "actif" else "arrêté"}"
        lines += "Capteurs enregistrés : ${settings.sensors.size}"
        val sm = getSystemService(SensorManager::class.java)
        val wake = sm?.getDefaultSensor(Sensor.TYPE_PROXIMITY, true)
        val any = wake ?: sm?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        lines += if (any == null) {
            "Capteur de proximité : absent"
        } else {
            "Capteur de proximité : ${any.name} (${any.vendor}), portée ${any.maximumRange}, " +
                if (wake != null) "capteur de réveil" else "sans réveil (peut s'arrêter écran éteint)"
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val ok = getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
            lines += "Notifications plein écran : ${if (ok) "autorisées" else "non autorisées"}"
        }
        lines += "Bluetooth : ${if (hasPermissions()) "autorisé" else "à autoriser"}"
        status.text = lines.joinToString("\n")
    }

    private fun numberField(label: String, value: Long, save: (Long) -> Unit) = row().apply {
        add(text(label, 14f), 1f)
        add(EditText(this@MainActivity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(value.toString())
            setEms(5)
            setOnFocusChangeListener { _, focused ->
                if (!focused) text.toString().toLongOrNull()?.let { if (it > 0) save(it) }
            }
            setOnEditorActionListener { v, _, _ ->
                v.text.toString().toLongOrNull()?.let { if (it > 0) save(it) }
                false
            }
        })
    }

    private fun neededPermissions(): List<String> {
        val list = mutableListOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        return list
    }

    private fun hasPermissions() =
        neededPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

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

    private fun versionName(): String =
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
}
