package io.github.madef.spoor

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.VibratorManager

/**
 * Service au premier plan : garde les capteurs BLE connectés et écoute le capteur de
 * proximité, y compris écran éteint, pour pouvoir rallumer l'écran sur un geste.
 */
class SpoorService : Service(), SensorEventListener {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var settings: Settings
    private lateinit var ble: BleSensors
    private lateinit var gps: GpsTracker
    private lateinit var recorder: GpxRecorder
    private var battery: BatteryLogger? = null
    private lateinit var estimator: PowerEstimator
    private var lastMovingAt = 0L

    /** Pause automatique : vérifiée chaque seconde à partir de la vitesse (GPS ou capteur). */
    private val pauseTicker = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.elapsedRealtime()
            val speed = Hub.currentSpeed()
            if (speed != null && speed >= 3.0) lastMovingAt = now
            Hub.activeBikeName = Bikes.active(settings)?.name
            val shouldPause = settings.autoPause && now - lastMovingAt > 5000
            if (shouldPause != Hub.paused) {
                Hub.paused = shouldPause
                Hub.log(if (shouldPause) "Pause automatique" else "Reprise")
                Hub.notifyData()
            }
            handler.postDelayed(this, 1000)
        }
    }
    private lateinit var gestures: ProximityGestures
    private var sensorManager: SensorManager? = null
    private var proximity: Sensor? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var lastNear = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        createChannels()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                if (hasLocation()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                startForeground(NOTIF_ID, buildNotification(), type)
            } else {
                startForeground(NOTIF_ID, buildNotification())
            }
        } catch (e: Exception) {
            Hub.log("Impossible de démarrer le service : ${e.message}")
            stopSelf()
            return
        }
        Hub.serviceRunning = true
        Hub.resetSession()
        Hub.log("Service démarré")

        // Garde le processeur éveillé pour que le capteur de proximité reste lu écran éteint.
        // Coûteux en batterie : acceptable pour une version de test.
        val pm = getSystemService(PowerManager::class.java)
        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "spoor:capteurs").apply {
            setReferenceCounted(false)
            acquire()
        }

        gestures = ProximityGestures(handler, settings) { g, detail -> onGesture(g, detail) }
        sensorManager = getSystemService(SensorManager::class.java)
        val sm = sensorManager
        proximity = sm?.getDefaultSensor(Sensor.TYPE_PROXIMITY, true)
            ?: sm?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        val p = proximity
        if (sm != null && p != null) {
            sm.registerListener(this, p, SensorManager.SENSOR_DELAY_FASTEST)
            Hub.log("Proximité : ${p.name} (${if (p.isWakeUpSensor) "réveil" else "sans réveil"}, portée ${p.maximumRange})")
        } else {
            Hub.log("Aucun capteur de proximité trouvé")
        }

        // Température ambiante : rare sur les téléphones, utilisée si présente.
        // Baromètre : altitude bien plus stable que le GPS, pour la pente et le D+.
        val baro = sm?.getDefaultSensor(Sensor.TYPE_PRESSURE)
        if (sm != null && baro != null) {
            sm.registerListener(this, baro, SensorManager.SENSOR_DELAY_NORMAL)
            Hub.log("Baromètre : ${baro.name}")
        }
        val temp = sm?.getDefaultSensor(Sensor.TYPE_AMBIENT_TEMPERATURE)
        if (sm != null && temp != null) temp.let { t ->
            sm.registerListener(this, t, SensorManager.SENSOR_DELAY_NORMAL)
            Hub.log("Capteur de température : ${t.name}")
        }

        // Radar et lumière Varia : mode de départ choisi dans les réglages (éteinte par défaut).
        Varia.reset()
        Varia.fastKmh = settings.radarFastKmh
        Varia.desired = LightMode.of(settings.lightAtStart) ?: LightMode.OFF
        Varia.reported = null
        Varia.addListener(onRadar)
        handler.post(radarTicker)

        ble = BleSensors(this, settings)
        ble.sync()

        recorder = GpxRecorder(this).also { r ->
            try { r.start() } catch (e: Exception) { Hub.log("Enregistrement GPX impossible : ${e.message}") }
        }
        estimator = PowerEstimator(settings)
        battery = BatteryLogger(this).also {
            try { it.start() } catch (e: Exception) { Hub.log("Relevé batterie impossible : ${e.message}") }
        }
        handler.post(pauseTicker)

        Wind.plannedFor = applicationContext to System.currentTimeMillis()
        gps = GpsTracker(this) { loc ->
            try { recorder.add(loc) } catch (_: Exception) {}
            Wind.onLocation(loc)
            estimator.onFix(loc)
            Navigator.onLocation(loc.latitude, loc.longitude,
                if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 1.5f) loc.bearing.toDouble() else null)
        }
        // Itinéraire choisi avant la sortie.
        Routes(this).activeId?.let { id ->
            if (Navigator.route?.id != id) Routes(this).load(id)?.let { Navigator.start(it) }
        }
        Navigator.addAlertListener(onNavAlert)
        if (hasLocation()) gps.start() else Hub.log("Localisation non autorisée : pas de GPS")
    }

    /** Vérifie l'état du radar deux fois par seconde (fin de passage d'un véhicule). */
    private val radarTicker = object : Runnable {
        override fun run() {
            if (Varia.connected) {
                Varia.tick()
                Hub.notifyData()
            }
            handler.postDelayed(this, 500)
        }
    }

    private var tone: android.media.ToneGenerator? = null

    /** Alertes du radar : bip, vibration, réveil de l'écran pour un véhicule rapide. */
    private val onRadar: (RadarEvent) -> Unit = { e ->
        handler.post {
            val beep = settings.radarBeep
            when (e) {
                RadarEvent.VEHICLE -> {
                    if (beep) beep(1)
                    if (settings.radarVibrate) vibrate(longArrayOf(0, 150))
                }
                RadarEvent.FAST -> {
                    if (beep) beep(2)
                    if (settings.radarVibrate) vibrate(longArrayOf(0, 150, 100, 150))
                    val screenOn = getSystemService(PowerManager::class.java).isInteractive
                    if (!screenOn && settings.radarWake) wakeScreen()
                }
                RadarEvent.CLEAR -> {}
                RadarEvent.LOST -> {
                    Hub.log("Radar perdu")
                    if (settings.radarVibrate) vibrate(longArrayOf(0, 400))
                    if (beep) beep(3)
                }
            }
            Hub.notifyData()
        }
    }

    /** Bip sur le flux « alarme » : il sonne même téléphone en silencieux ou en vibreur. */
    private fun beep(n: Int) {
        try {
            val t = tone ?: android.media.ToneGenerator(android.media.AudioManager.STREAM_ALARM, 100).also { tone = it }
            val kind = when (n) {
                1 -> android.media.ToneGenerator.TONE_PROP_BEEP
                2 -> android.media.ToneGenerator.TONE_PROP_BEEP2
                else -> android.media.ToneGenerator.TONE_SUP_ERROR
            }
            t.startTone(kind, if (n == 3) 400 else 200)
            val am = getSystemService(android.media.AudioManager::class.java)
            val vol = am?.getStreamVolume(android.media.AudioManager.STREAM_ALARM) ?: -1
            Hub.log("RADAR : bip ×$n" + if (vol == 0) " (volume des alarmes à zéro : le monter dans les réglages Android)" else "")
        } catch (e: Exception) {
            Hub.log("Bip impossible : ${e.message}")
        }
    }

    private fun vibrate(pattern: LongArray) {
        getSystemService(VibratorManager::class.java)?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    /** Annonces de navigation : vibration, et réveil de l'écran s'il est éteint. */
    private val onNavAlert: (NavAlert) -> Unit = { a ->
        val vm = getSystemService(VibratorManager::class.java)
        val effect = when (a) {
            NavAlert.APPROACH -> VibrationEffect.createWaveform(longArrayOf(0, 120, 120, 120), -1)
            NavAlert.OFF_ROUTE -> VibrationEffect.createWaveform(longArrayOf(0, 500, 200, 500), -1)
            NavAlert.BACK_ON_ROUTE -> VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE)
            NavAlert.ARRIVED -> VibrationEffect.createWaveform(longArrayOf(0, 80, 80, 80, 80, 300), -1)
        }
        vm?.defaultVibrator?.vibrate(effect)
        val screenOn = getSystemService(PowerManager::class.java).isInteractive
        if (!screenOn && settings.navWake && (a == NavAlert.APPROACH || a == NavAlert.OFF_ROUTE)) wakeScreen()
    }

    /** Envoi automatique à Strava, en arrière-plan, si le connecteur est actif. */
    private fun uploadToStrava(bike: String?) {
        val strava = Strava(this)
        val file = recorder.lastFile ?: return
        if (!strava.connected || !strava.autoUpload || recorder.points < 30) return
        if (Hub.simulationUsed) {
            Hub.log("Simulation de navigation pendant la sortie : pas d'envoi à Strava")
            return
        }
        // Copie : en-cours.gpx sera écrasé par la sortie suivante.
        val copy = java.io.File(cacheDir, recorder.lastName ?: "sortie.gpx")
        file.copyTo(copy, overwrite = true)
        val settings = Settings(this)
        Thread {
            val summary = runCatching { Rides.parse(copy, bike) }.getOrNull()
            val name = summary?.let { RideNames.of(settings, it) } ?: "Sortie"
            val skip = summary?.let { runCatching { strava.skipReason(it) }.getOrNull() }
            val msg = if (skip != null) {
                "Pas d'envoi automatique à Strava : $skip. Tu peux l'envoyer depuis Mes sorties."
            } else {
                val result = runCatching { strava.uploadGpx(copy, name) }
                result.fold({ "Sortie envoyée à Strava (traitement en cours chez Strava)" }, { "Envoi Strava impossible : ${it.message}" })
            }
            Hub.lastRide = (Hub.lastRide ?: "") + "\n" + msg
            Hub.log(msg)
        }.start()
    }

    private fun hasLocation() =
        checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> if (::ble.isInitialized) ble.sync()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        // Vélo de la sortie, lu avant la fin du service (il est retenu pendant la sortie seulement).
        val rideBike = if (::settings.isInitialized) Bikes.active(settings)?.name else null
        Hub.serviceRunning = false
        ReturnToRide.cancel()
        Navigator.removeAlertListener(onNavAlert)
        Varia.removeListener(onRadar)
        handler.removeCallbacks(radarTicker)
        tone?.release()
        tone = null
        sensorManager?.unregisterListener(this)
        if (::gestures.isInitialized) gestures.cancel()
        if (::ble.isInitialized) ble.closeAll()
        if (::gps.isInitialized) gps.stop()
        handler.removeCallbacks(pauseTicker)
        val batterySummary = try { battery?.finish() } catch (e: Exception) { "relevé batterie impossible : ${e.message}" }
        if (::recorder.isInitialized) {
            Hub.lastRide = try {
                recorder.finish(rideBike)?.let { "Sortie enregistrée : $it (${recorder.points} points)" }
                    ?: "Sortie terminée, aucun point GPS enregistré"
            } catch (e: Exception) {
                "Sortie terminée, enregistrement impossible : ${e.message}"
            }
            if (batterySummary != null) Hub.lastRide = Hub.lastRide + "\n" + batterySummary
            uploadToStrava(rideBike)
            Hub.log(Hub.lastRide ?: "")
        }
        Navigator.stop()
        Hub.simulationUsed = false
        cpuLock?.let { if (it.isHeld) it.release() }
        Hub.log("Service arrêté")
        super.onDestroy()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_PRESSURE) {
            Hub.baroAltitude = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, event.values[0]).toDouble()
            return
        }
        if (event.sensor.type == Sensor.TYPE_AMBIENT_TEMPERATURE) {
            Wind.sensorTemperatureC = event.values[0].toDouble()
            return
        }
        val p = proximity ?: return
        val value = event.values[0]
        val isNear = value < p.maximumRange
        val changed = isNear != lastNear
        lastNear = isNear
        val duration = gestures.onSample(isNear) ?: run {
            if (isNear && changed) Hub.log("proche ($value)")
            return
        }
        Hub.log("loin ($value) après $duration ms")
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun onGesture(g: Gesture, detail: String) {
        // Gestes coupés depuis le menu de sortie, sauf en mode pluie (le tactile est alors bloqué).
        if (settings.proximityOff && !RideActivity.rainLock) { Hub.log("Geste ignoré (proximité coupée) : ${g.label}"); return }
        vibrate(g)
        Hub.lastGesture = "${g.label} à ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.FRANCE).format(java.util.Date())}"
        Hub.notifyData()
        val pm = getSystemService(PowerManager::class.java)
        val screenOn = pm.isInteractive
        Hub.log("GESTE : ${g.label} ($detail)${if (screenOn) "" else ", écran éteint"}")
        if (!screenOn && settings.wakeOnGesture) {
            wakeScreen()
        } else {
            Hub.gesture(g)
        }
    }

    /** Rallume l'écran et affiche l'écran de test par-dessus le verrouillage. */
    @SuppressLint("WakelockTimeout")
    private fun wakeScreen() {
        Hub.wokeAt = android.os.SystemClock.elapsedRealtime()
        val pm = getSystemService(PowerManager::class.java)
        @Suppress("DEPRECATION")
        val screenLock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "spoor:reveil",
        )
        screenLock.acquire(3000)

        val intent = Intent(this, Hub.wakeTarget)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(RideTestActivity.EXTRA_WOKEN, true)
        val pi = PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val nm = getSystemService(NotificationManager::class.java)
        val canFullScreen = Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()
        val wake = Notification.Builder(this, CHANNEL_WAKE)
            .setSmallIcon(R.drawable.ic_spoor)
            .setContentTitle("Spoor")
            .setContentText("Réveil par le capteur de proximité")
            .setCategory(Notification.CATEGORY_ALARM)
            .setFullScreenIntent(pi, true)
            .setAutoCancel(true)
            .setTimeoutAfter(5000)
            .build()
        nm.notify(WAKE_NOTIF_ID, wake)
        if (!canFullScreen) Hub.log("Notifications plein écran non autorisées : l'écran s'allume peut-être sans afficher Spoor")
        try {
            startActivity(intent)
        } catch (_: Exception) {
            // Android bloque souvent ce lancement depuis l'arrière-plan : la notification prend le relais.
        }
    }

    private fun vibrate(g: Gesture) {
        val vm = getSystemService(VibratorManager::class.java) ?: return
        val effect = when (g) {
            Gesture.SINGLE -> VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE)
            Gesture.DOUBLE -> VibrationEffect.createWaveform(longArrayOf(0, 40, 80, 40), -1)
            Gesture.HOLD -> VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE)
        }
        vm.defaultVibrator.vibrate(effect)
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_RUN, "Session en cours", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_WAKE, "Réveil de l'écran", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, RideActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 2, Intent(this, SpoorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_RUN)
            .setSmallIcon(R.drawable.ic_spoor)
            .setContentTitle("Spoor actif")
            .setContentText("Sortie en cours : GPS, capteurs et gestes actifs")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Arrêter", stop).build())
            .build()
    }

    companion object {
        const val ACTION_STOP = "io.github.madef.spoor.STOP"
        const val ACTION_RELOAD = "io.github.madef.spoor.RELOAD"
        private const val CHANNEL_RUN = "run"
        private const val CHANNEL_WAKE = "wake"
        private const val NOTIF_ID = 1
        private const val WAKE_NOTIF_ID = 2

        fun start(context: Context) {
            context.startForegroundService(Intent(context, SpoorService::class.java))
        }

        fun reload(context: Context) {
            if (Hub.serviceRunning) {
                context.startService(Intent(context, SpoorService::class.java).setAction(ACTION_RELOAD))
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SpoorService::class.java))
        }
    }
}
