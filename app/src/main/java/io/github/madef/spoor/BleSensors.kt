package io.github.madef.spoor

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.UUID

/** Opération GATT en attente. */
sealed class GattOp {
    class Subscribe(val d: BluetoothGattDescriptor, val value: ByteArray) : GattOp()
    class Write(val c: BluetoothGattCharacteristic, val bytes: ByteArray) : GattOp()
}

/** UUID des services et caractéristiques reconnus. */
object Uuids {
    private fun std(short: Int): UUID =
        UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", short))

    val HEART_SERVICE: UUID = std(0x180D)
    val HEART_MEASUREMENT: UUID = std(0x2A37)
    val POWER_SERVICE: UUID = std(0x1818)
    val POWER_MEASUREMENT: UUID = std(0x2A63)
    val CSC_SERVICE: UUID = std(0x1816)
    val CSC_MEASUREMENT: UUID = std(0x2A5B)
    val CCCD: UUID = std(0x2902)

    // Service radar Garmin Varia (propriétaire, rétro-ingénié par des projets libres).
    val RADAR_SERVICE: UUID = UUID.fromString("6a4e3200-667b-11e3-949a-0800200c9a66")
    val RADAR_MEASUREMENT: UUID = UUID.fromString("6a4e3203-667b-11e3-949a-0800200c9a66")
    // Service de commande Varia : écriture des modes de lumière (2f11) et état du mode (2f14).
    val CONTROL_SERVICE: UUID = UUID.fromString("6a4e2f00-667b-11e3-949a-0800200c9a66")
    val CONTROL_POINT: UUID = UUID.fromString("6a4e2f11-667b-11e3-949a-0800200c9a66")
    val CONTROL_STATE: UUID = UUID.fromString("6a4e2f14-667b-11e3-949a-0800200c9a66")

    fun kindOf(services: Collection<UUID>): String = when {
        POWER_SERVICE in services -> Kinds.POWER
        HEART_SERVICE in services -> Kinds.HEART
        RADAR_SERVICE in services -> Kinds.RADAR
        CSC_SERVICE in services -> Kinds.CSC
        else -> Kinds.UNKNOWN
    }
}

private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
private fun u16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)
private fun s16(b: ByteArray, i: Int) = u16(b, i).toShort().toInt()
private fun u32(b: ByteArray, i: Int) = u16(b, i).toLong() or (u16(b, i + 2).toLong() shl 16)

/** Calcule une cadence (tr/min) à partir des compteurs de tours de pédalier. */
private class CrankCounter {
    private var lastRevs = -1
    private var lastTime = -1
    private var lastChange = 0L

    fun update(revs: Int, time1024: Int): Double? {
        val now = SystemClock.elapsedRealtime()
        if (lastRevs < 0) {
            lastRevs = revs; lastTime = time1024; lastChange = now
            return null
        }
        val dRevs = (revs - lastRevs) and 0xFFFF
        val dt = (time1024 - lastTime) and 0xFFFF
        if (dRevs == 0 || dt == 0) {
            // Plus de tour depuis 3 s : on considère qu'on ne pédale plus.
            return if (now - lastChange > 3000) 0.0 else null
        }
        lastRevs = revs; lastTime = time1024; lastChange = now
        val rpm = dRevs * 60.0 * 1024.0 / dt
        return if (rpm in 0.0..250.0) rpm else null
    }
}

/** Calcule une vitesse (km/h) à partir des compteurs de tours de roue. */
private class WheelCounter(private val wheelMm: () -> Int) {
    private var lastRevs = -1L
    private var lastTime = -1
    private var lastChange = 0L

    fun update(revs: Long, time1024: Int): Double? {
        val now = SystemClock.elapsedRealtime()
        if (lastRevs < 0) {
            lastRevs = revs; lastTime = time1024; lastChange = now
            return null
        }
        val dRevs = revs - lastRevs
        val dt = (time1024 - lastTime) and 0xFFFF
        if (dRevs <= 0 || dt == 0) {
            return if (now - lastChange > 3000) 0.0 else null
        }
        lastRevs = revs; lastTime = time1024; lastChange = now
        val metersPerSecond = dRevs * wheelMm() / 1000.0 / (dt / 1024.0)
        val kmh = metersPerSecond * 3.6
        return if (kmh in 0.0..120.0) kmh else null
    }
}

/**
 * Connexion aux capteurs enregistrés. Une connexion GATT par capteur, abonnement à toutes les
 * mesures reconnues trouvées sur le capteur.
 *
 * Un capteur absent (éteint au départ, endormi, hors de portée) est cherché par une recherche
 * Bluetooth filtrée sur son adresse, qui tourne tant qu'il manque un capteur : dès qu'il émet,
 * on s'y connecte avec l'appareil vu par la recherche. Une connexion directe par l'adresse seule
 * échoue souvent après un redémarrage du Bluetooth (Android ne connaît plus le type d'adresse).
 */
@SuppressLint("MissingPermission")
class BleSensors(private val context: Context, private val settings: Settings) {
    private val handler = Handler(Looper.getMainLooper())
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val connections = HashMap<String, Connection>()

    // ---------- Recherche des capteurs absents ----------
    private var scanning: Set<String> = emptySet()
    private var lastScanStart = 0L
    private var scanQueued = false

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            handler.post { connections[device.address]?.onFound(device) }
        }

        override fun onScanFailed(errorCode: Int) {
            Hub.log("Recherche des capteurs impossible (code $errorCode)")
            handler.post {
                scanning = emptySet()
                handler.postDelayed({ updateScan() }, 10_000)
            }
        }
    }

    /** Lance, arrête ou relance la recherche selon les capteurs qui manquent. */
    private fun updateScan() {
        val missing = connections.values.filter { it.searching }.map { it.sensor.address }.toSet()
        if (missing == scanning) return
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanning.isNotEmpty()) {
            runCatching { scanner?.stopScan(scanCallback) }
            scanning = emptySet()
        }
        if (missing.isEmpty() || scanner == null) return
        // Android bloque une appli qui lance plus de 5 recherches en 30 s.
        val wait = lastScanStart + 7000 - SystemClock.elapsedRealtime()
        if (wait > 0) {
            if (!scanQueued) {
                scanQueued = true
                handler.postDelayed({ scanQueued = false; updateScan() }, wait)
            }
            return
        }
        val filters = missing.map { ScanFilter.Builder().setDeviceAddress(it).build() }
        val mode = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
        try {
            scanner.startScan(filters, mode, scanCallback)
            scanning = missing
            lastScanStart = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            Hub.log("Recherche des capteurs impossible : ${e.message}")
        }
    }

    private fun stopScan() {
        if (scanning.isEmpty()) return
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        scanning = emptySet()
    }

    /** Connecte les capteurs enregistrés, déconnecte ceux qui ont été retirés. */
    fun sync() {
        val wanted = settings.sensors.associateBy { it.address }
        (connections.keys - wanted.keys).forEach { address ->
            connections.remove(address)?.close()
            Hub.deviceStatus.remove(address)
            Hub.sensorConnected.remove(address)
        }
        wanted.values.forEach { sensor ->
            if (!connections.containsKey(sensor.address)) {
                val c = Connection(sensor)
                connections[sensor.address] = c
                c.connect()
            }
        }
        updateScan()
        Hub.notifyData()
    }

    fun closeAll() {
        stopScan()
        connections.values.forEach { it.close() }
        connections.clear()
        Hub.deviceStatus.clear()
        Hub.sensorConnected.clear()
        Hub.notifyData()
    }

    private inner class Connection(val sensor: SavedSensor) : BluetoothGattCallback() {
        /** Propre à ce capteur : close() n'annule ainsi que ses propres tâches. */
        private val handler = Handler(Looper.getMainLooper())
        private var gatt: BluetoothGatt? = null
        private var closed = false
        private var needsBond = false
        /** Pas de connexion : le capteur est cherché par la recherche Bluetooth. */
        var searching = false
            private set
        private var connected = false
        private var connectingSince = 0L
        private var everConnected = false
        private var hasRadar = false
        private var lastVehicles = 0
        /** Opérations GATT en file : Android n'en accepte qu'une à la fois. */
        private val pending = ArrayDeque<GattOp>()
        private var busy = false
        private var control: BluetoothGattCharacteristic? = null
        private val subscribed = mutableListOf<String>()
        private val powerCrank = CrankCounter()
        private val cscCrank = CrankCounter()
        private val cscWheel = WheelCounter { Bikes.active(settings)?.wheelMm ?: settings.wheelMm }

        private fun setStatus(text: String) {
            Hub.deviceStatus[sensor.address] = text
            Hub.notifyData()
        }

        fun connect() {
            if (closed) return
            val a = adapter
            if (a == null || !a.isEnabled) {
                setStatus("Bluetooth désactivé, nouvel essai dans 5 s")
                handler.postDelayed({ connect() }, 5000)
                return
            }
            try {
                val device = a.getRemoteDevice(sensor.address)
                // Le radar Varia (et certains capteurs) exige un appairage Bluetooth avant de livrer ses données.
                if ((needsBond || sensor.kind == Kinds.RADAR) && device.bondState == BluetoothDevice.BOND_NONE) {
                    setStatus("appairage… (accepter la demande d'Android si elle apparaît)")
                    Hub.log("${sensor.name} : demande d'appairage")
                    device.createBond()
                    handler.postDelayed({ connect() }, 10_000)
                    return
                }
                if (device.bondState == BluetoothDevice.BOND_BONDING) {
                    setStatus("appairage en cours…")
                    handler.postDelayed({ connect() }, 3000)
                    return
                }
                open(device, fromScan = false)
            } catch (e: Exception) {
                setStatus("erreur : ${e.message}")
                handler.postDelayed({ connect() }, 5000)
            }
        }

        private fun open(device: BluetoothDevice, fromScan: Boolean) {
            // Connexion directe : la recherche continue en parallèle et la remplace si elle trouve le capteur.
            searching = !fromScan
            setStatus(if (device.bondState == BluetoothDevice.BOND_BONDED) "connexion (appairé)…" else "connexion…")
            connectingSince = SystemClock.elapsedRealtime()
            gatt = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) search() else updateScan()
        }

        /** Plus de connexion : on cherche le capteur, et on retente aussi l'adresse seule toutes les 30 s. */
        private fun search() {
            if (closed) return
            searching = true
            setStatus("recherche… (allume le capteur ou pédale pour le réveiller)")
            handler.removeCallbacks(retryDirect)
            handler.postDelayed(retryDirect, 30_000)
            updateScan()
        }

        private val retryDirect = Runnable { if (searching && !closed) connect() }

        /** Vu par la recherche : connexion avec l'appareil trouvé (son type d'adresse est connu). */
        fun onFound(device: BluetoothDevice) {
            if (closed || connected) return
            val g = gatt
            if (g != null) {
                // Connexion directe en cours depuis plus de 3 s : sans doute vaine, on la remplace.
                if (SystemClock.elapsedRealtime() - connectingSince < 3000) return
                runCatching { g.disconnect(); g.close() }
                gatt = null
            }
            handler.removeCallbacks(retryDirect)
            Hub.log("${sensor.name} : trouvé par la recherche, connexion")
            if ((needsBond || sensor.kind == Kinds.RADAR) && device.bondState == BluetoothDevice.BOND_NONE) {
                searching = false
                updateScan()
                connect()
                return
            }
            open(device, fromScan = true)
        }

        fun close() {
            closed = true
            searching = false
            connected = false
            handler.removeCallbacksAndMessages(null)
            try {
                gatt?.disconnect()
                gatt?.close()
            } catch (_: Exception) {
            }
            gatt = null
        }

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== g) {
                // Ancienne connexion remplacée : on l'ignore.
                if (newState == BluetoothProfile.STATE_DISCONNECTED) runCatching { g.close() }
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected = true
                searching = false
                handler.removeCallbacks(retryDirect)
                handler.post { updateScan() }
                setStatus("connecté, lecture des services…")
                Hub.log("${sensor.name} : connecté")
                handler.post { g.discoverServices() }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                g.close()
                gatt = null
                connected = false
                Hub.sensorConnected.remove(sensor.address)
                pending.clear()
                busy = false
                subscribed.clear()
                control = null
                if (hasRadar) {
                    hasRadar = false
                    Hub.radarConnected = false
                    Hub.radarDistances = emptyList()
                    Varia.lightWriter = null
                    Varia.onConnected(false)
                }
                // 5 / 15 : authentification insuffisante ; 19 : coupé par le capteur (souvent faute d'appairage).
                if (status == 5 || status == 15 || (status == 19 && sensor.kind == Kinds.RADAR)) needsBond = true
                if (!closed) {
                    Hub.log("${sensor.name} : ${if (everConnected) "déconnecté" else "pas de connexion"} (code $status), recherche")
                    if (needsBond && sensor.kind == Kinds.RADAR) handler.postDelayed({ connect() }, 5000) else handler.post { search() }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val targets = listOf(
                Uuids.HEART_SERVICE to Uuids.HEART_MEASUREMENT,
                Uuids.POWER_SERVICE to Uuids.POWER_MEASUREMENT,
                Uuids.CSC_SERVICE to Uuids.CSC_MEASUREMENT,
                Uuids.RADAR_SERVICE to Uuids.RADAR_MEASUREMENT,
            )
            pending.clear()
            busy = false
            ready = false
            control = null
            subscribed.clear()
            Hub.log("${sensor.name} : services ${g.services.joinToString { it.uuid.toString().substring(0, 8) }}")
            for ((serviceId, charId) in targets) {
                val c = g.getService(serviceId)?.getCharacteristic(charId) ?: continue
                g.setCharacteristicNotification(c, true)
                val d = c.getDescriptor(Uuids.CCCD) ?: continue
                pending.add(GattOp.Subscribe(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE))
                subscribed.add(labelFor(charId))
            }
            // Radar Varia : commande de la lumière, si le service existe.
            if (g.getService(Uuids.RADAR_SERVICE) != null) {
                val svc = g.getService(Uuids.CONTROL_SERVICE)
                svc?.getCharacteristic(Uuids.CONTROL_STATE)?.let { c ->
                    g.setCharacteristicNotification(c, true)
                    c.getDescriptor(Uuids.CCCD)?.let { pending.add(GattOp.Subscribe(it, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) }
                }
                svc?.getCharacteristic(Uuids.CONTROL_POINT)?.let { c ->
                    control = c
                    if (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
                        g.setCharacteristicNotification(c, true)
                        c.getDescriptor(Uuids.CCCD)?.let { pending.add(GattOp.Subscribe(it, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)) }
                    }
                }
                settings.variaHasLight = control != null
                Hub.log("${sensor.name} : commande de lumière ${if (control != null) "trouvée" else "absente"}" +
                    (svc?.characteristics?.joinToString(prefix = " (", postfix = ")") { it.uuid.toString().substring(4, 8) } ?: " (service 2f00 absent)"))
            }
            if (pending.isEmpty()) {
                val found = g.services.joinToString { it.uuid.toString().substring(0, 8) }
                setStatus("connecté, aucun service reconnu ($found)")
                Hub.log("${sensor.name} : aucun service reconnu. Services : $found")
                return
            }
            writeNext(g)
        }

        private var ready = false

        private fun writeNext(g: BluetoothGatt) {
            val op = pending.removeFirstOrNull()
            if (op == null) {
                busy = false
                if (!ready) {
                    ready = true
                    onReady(g)
                }
                return
            }
            busy = true
            val ok = when (op) {
                is GattOp.Subscribe -> if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(op.d, op.value) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    op.d.value = op.value
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(op.d)
                }
                is GattOp.Write -> if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(op.c, op.bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    op.c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    op.c.value = op.bytes
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(op.c)
                }
            }
            if (!ok) {
                Hub.log("${sensor.name} : opération Bluetooth refusée par Android")
                handler.postDelayed({ writeNext(g) }, 200)
            }
        }

        /** Abonnements terminés. */
        private fun onReady(g: BluetoothGatt) {
            everConnected = true
            Hub.sensorConnected.add(sensor.address)
            Hub.log("${sensor.name} : prêt (${subscribed.joinToString()})")
            if ("radar" in subscribed) {
                hasRadar = true
                Hub.radarConnected = true
                Varia.onConnected(true)
                val c = control
                if (c != null) {
                    Varia.lightWriter = { bytes ->
                        handler.post {
                            if (gatt === g) {
                                pending.add(GattOp.Write(c, bytes))
                                if (!busy) writeNext(g)
                            }
                        }
                    }
                    Varia.send()
                }
            }
            setStatus("reçoit : ${subscribed.joinToString()}" + if (control != null) ", lumière" else "")
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            Hub.log("${sensor.name} : commande ${if (status == BluetoothGatt.GATT_SUCCESS) "acceptée" else "refusée (code $status)"}")
            if (status == 5 || status == 15) needsBond = true
            writeNext(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Hub.log("${sensor.name} : abonnement refusé (code $status)")
                if (status == 5 || status == 15) needsBond = true
            } else {
                Hub.log("${sensor.name} : abonné à ${descriptor.characteristic.uuid.toString().substring(4, 8)}")
            }
            writeNext(g)
        }

        // Android 13 et plus.
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            handle(c.uuid, value)
        }

        // Android 12.
        @Deprecated("Remplacée par la version avec value à partir d'Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                handle(c.uuid, c.value ?: return)
            }
        }

        private fun handle(uuid: UUID, v: ByteArray) {
            Hub.sensorSeenAt[sensor.address] = SystemClock.elapsedRealtime()
            try {
                when (uuid) {
                    Uuids.HEART_MEASUREMENT -> parseHeart(v)
                    Uuids.POWER_MEASUREMENT -> parsePower(v)
                    Uuids.CSC_MEASUREMENT -> parseCsc(v)
                    Uuids.RADAR_MEASUREMENT -> parseRadar(v)
                    Uuids.CONTROL_STATE -> Varia.onModeState(v)
                    Uuids.CONTROL_POINT -> Hub.log("${sensor.name} : réponse lumière ${hex(v)}")
                }
                Hub.notifyData()
            } catch (e: IndexOutOfBoundsException) {
                Hub.log("${sensor.name} : trame trop courte ${hex(v)}")
            }
        }

        private fun parseHeart(v: ByteArray) {
            val flags = u8(v, 0)
            val bpm = if (flags and 0x01 != 0) u16(v, 1) else u8(v, 1)
            if (bpm > 0) Hub.heartRate.update(bpm.toDouble())
        }

        private fun parsePower(v: ByteArray) {
            val flags = u16(v, 0)
            Hub.power.update(s16(v, 2).toDouble())
            var off = 4
            if (flags and 0x01 != 0) off += 1 // équilibre gauche/droite
            if (flags and 0x04 != 0) off += 2 // couple cumulé
            if (flags and 0x10 != 0) off += 6 // tours de roue
            if (flags and 0x20 != 0 && v.size >= off + 4) {
                powerCrank.update(u16(v, off), u16(v, off + 2))?.let { Hub.cadence.update(it) }
            }
        }

        private fun parseCsc(v: ByteArray) {
            val flags = u8(v, 0)
            var off = 1
            if (flags and 0x01 != 0) {
                cscWheel.update(u32(v, off), u16(v, off + 4))?.let { Hub.speed.update(it) }
                off += 6
            }
            if (flags and 0x02 != 0) {
                cscCrank.update(u16(v, off), u16(v, off + 2))?.let { Hub.cadence.update(it) }
            }
        }

        /** Flux V1 du radar Varia, décodé par [Varia]. */
        private fun parseRadar(v: ByteArray) {
            Varia.onV1(v)
            val list = Varia.vehicles()
            val count = list.size
            Hub.radarSummary = if (count == 0) "aucun véhicule  [${hex(v)}]"
            else "$count véhicule(s), plus proche ${list.first().distanceM} m, approche ${list.first().closingKmh.toInt()} km/h  [${hex(v)}]"
            Hub.radarAt = SystemClock.elapsedRealtime()
            Hub.radarVehicles = count
            Hub.radarDistances = list.map { it.distanceM }
            if (count != lastVehicles) {
                Hub.log(if (count > lastVehicles) "RADAR : $count véhicule(s), plus proche ${list.first().distanceM} m" else "RADAR : $count véhicule(s)")
                lastVehicles = count
            }
        }

        private fun labelFor(charId: UUID) = when (charId) {
            Uuids.HEART_MEASUREMENT -> "cardio"
            Uuids.POWER_MEASUREMENT -> "puissance"
            Uuids.CSC_MEASUREMENT -> "vitesse/cadence"
            Uuids.RADAR_MEASUREMENT -> "radar"
            else -> charId.toString()
        }
    }

    companion object {
        fun hex(v: ByteArray) = v.joinToString(" ") { String.format("%02X", it) }
    }
}
