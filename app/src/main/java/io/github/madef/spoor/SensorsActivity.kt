package io.github.madef.spoor

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.UUID

/** Écran de configuration des capteurs : recherche BLE, ajout, retrait. */
@SuppressLint("MissingPermission")
class SensorsActivity : Activity() {

    private class Found(val address: String, var name: String, var kind: String, var rssi: Int, val services: MutableSet<UUID>)

    private lateinit var settings: Settings
    private lateinit var savedList: LinearLayout
    private lateinit var foundList: LinearLayout
    private lateinit var scanButton: Button
    private lateinit var showAll: CheckBox
    private val handler = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, Found>()
    /** Lignes affichées (adresse → texte), pour mettre à jour sans recréer les boutons. */
    private val shownRows = LinkedHashMap<String, TextView>()
    private var shownEmptyText: String? = null
    private var renderPending = false
    private var scanning = false
    private val refresh: () -> Unit = { renderSaved() }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val address = result.device.address
            val record = result.scanRecord
            val uuids = record?.serviceUuids?.map { it.uuid } ?: emptyList()
            val name = record?.deviceName ?: result.device.name
            val f = found.getOrPut(address) { Found(address, name ?: "", Kinds.UNKNOWN, result.rssi, mutableSetOf()) }
            if (!name.isNullOrBlank()) f.name = name
            f.rssi = result.rssi
            f.services.addAll(uuids)
            f.kind = Uuids.kindOf(f.services)
            scheduleRender()
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                scanning = false
                scanButton.text = "Rechercher les capteurs (échec, code $errorCode)"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val root = column()
        root.add(text("Réveillez le capteur (pédalez, mouillez la ceinture, allumez le radar) puis lancez la recherche. " +
            "Un capteur ne peut souvent être connecté qu'à un seul appareil : déconnectez-le du Karoo si besoin.", 14f))

        root.add(section("CAPTEURS ENREGISTRÉS"))
        savedList = root.add(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }) as LinearLayout

        root.add(section("RECHERCHE"))
        scanButton = root.add(button("Rechercher les capteurs") { toggleScan() }) as Button
        showAll = root.add(CheckBox(this).apply {
            text = "Afficher aussi les appareils non reconnus"
            setOnCheckedChangeListener { _, _ -> renderFound() }
        }) as CheckBox
        foundList = root.add(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }) as LinearLayout

        setContentView(ScrollView(this).apply { addView(root) })
        renderSaved()
    }

    override fun onResume() {
        super.onResume()
        Hub.addDataListener(refresh)
        renderSaved()
    }

    override fun onPause() {
        Hub.removeDataListener(refresh)
        stopScan()
        super.onPause()
    }

    private fun toggleScan() = if (scanning) stopScan() else startScan()

    private fun startScan() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            scanButton.text = "Bluetooth désactivé : activez-le puis réessayez"
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: return
        val scanSettings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(null, scanSettings, scanCallback)
        } catch (e: SecurityException) {
            scanButton.text = "Autorisation Bluetooth manquante (voir l'écran d'accueil)"
            return
        }
        scanning = true
        scanButton.text = "Arrêter la recherche"
        handler.postDelayed({ stopScan() }, 30_000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        handler.removeCallbacksAndMessages(null)
        try {
            getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        scanButton.text = "Rechercher les capteurs"
        renderPending = false
        renderFound()
    }

    private fun renderSaved() {
        savedList.removeAllViews()
        val sensors = settings.sensors
        if (sensors.isEmpty()) savedList.add(text("Aucun capteur pour l'instant.", 14f))
        for (s in sensors) {
            val r = row()
            val state = Hub.deviceStatus[s.address]
                ?: if (Hub.serviceRunning) "en attente" else "service arrêté (ouvrez l'écran de test)"
            r.add(text("${s.name}\n${s.kind} · ${s.address}\n$state", 14f), 1f)
            r.add(button("Retirer") {
                settings.removeSensor(s.address)
                SpoorService.reload(this)
                renderSaved()
            })
            savedList.add(r)
        }
    }

    /**
     * Les annonces BLE arrivent des dizaines de fois par seconde : on regroupe l'affichage
     * (au plus 2 fois par seconde) pour ne pas redessiner la liste en continu.
     */
    private fun scheduleRender() {
        if (renderPending) return
        renderPending = true
        handler.postDelayed({
            renderPending = false
            renderFound()
        }, 500)
    }

    private fun foundLabel(f: Found) =
        "${f.name.ifBlank { "(sans nom)" }}\n${f.kind} · ${f.address} · ${f.rssi} dBm"

    /**
     * Ne recrée les lignes (et leurs boutons « Ajouter ») que si la liste des appareils change.
     * Sinon on met seulement le texte à jour : un bouton remplacé entre l'appui et le relâchement
     * du doigt perdait le clic, d'où un « Ajouter » qui ne réagissait plus pendant la recherche.
     */
    private fun renderFound() {
        val saved = settings.sensors.map { it.address }.toSet()
        val visible = found.values
            .filter { it.address !in saved }
            .filter { showAll.isChecked || it.kind != Kinds.UNKNOWN }
        val emptyText = if (visible.isNotEmpty()) null
            else if (scanning) "Recherche en cours…" else "Rien de trouvé pour l'instant."
        if (visible.map { it.address }.toSet() == shownRows.keys && emptyText == shownEmptyText) {
            for (f in visible) shownRows[f.address]?.text = foundLabel(f)
            return
        }
        foundList.removeAllViews()
        shownRows.clear()
        shownEmptyText = emptyText
        if (emptyText != null) foundList.add(text(emptyText, 14f))
        for (f in visible.sortedByDescending { it.rssi }) {
            val r = row()
            shownRows[f.address] = r.add(text(foundLabel(f), 14f), 1f) as TextView
            r.add(button("Ajouter") { addFound(f) })
            foundList.add(r)
        }
    }

    private fun addFound(f: Found) {
        val name = f.name.ifBlank { f.address }
        if (f.kind != Kinds.UNKNOWN) {
            save(SavedSensor(f.address, name, f.kind))
            return
        }
        val kinds = arrayOf(Kinds.POWER, Kinds.HEART, Kinds.CSC, Kinds.RADAR, Kinds.UNKNOWN)
        AlertDialog.Builder(this)
            .setTitle("Type de « $name »")
            .setItems(kinds) { _, which -> save(SavedSensor(f.address, name, kinds[which])) }
            .show()
    }

    private fun save(s: SavedSensor) {
        settings.addSensor(s)
        Toast.makeText(this, "« ${s.name} » ajouté, connexion en cours…", Toast.LENGTH_SHORT).show()
        if (Hub.serviceRunning) {
            SpoorService.reload(this)
        } else {
            SpoorService.start(this)
        }
        renderSaved()
        renderFound()
    }
}
