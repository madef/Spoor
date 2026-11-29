package io.github.madef.spoor

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Écran de test : valeurs des capteurs, gestes du capteur de proximité et verrouillage
 * du tactile. Volontairement sobre et pas en plein écran.
 *
 * Gestes :
 *  - passage simple : sort de l'éco ; sinon affiche ou masque la carte (factice) ;
 *  - double passage : sort de l'éco et affiche la carte ; sinon passe en éco ;
 *  - main posée : verrouille ou déverrouille le tactile.
 * Appui long sur volume bas : verrouille ou déverrouille aussi le tactile (secours).
 */
class RideTestActivity : Activity() {

    private lateinit var settings: Settings
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var data: TextView
    private lateinit var gestureBanner: TextView
    private lateinit var devices: TextView
    private lateinit var log: TextView
    private lateinit var mapPanel: TextView
    private lateinit var ecoOverlay: View
    private lateinit var lockBanner: TextView

    private var eco = false
    private var mapShown = false
    private var touchLocked = false
    private var ignoredTouches = 0
    private var volumeLongPress = false

    private val refresh: () -> Unit = { render() }
    private val onGesture: (Gesture) -> Unit = { g -> applyGesture(g) }
    private val ticker = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        setShowWhenLocked(true)
        setTurnScreenOn(true)

        val content = column()
        gestureBanner = content.add(text("", 20f, true).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(40, 90, 160))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }) as TextView
        data = content.add(text("", 22f, true)) as TextView
        content.add(text(
            "Passage simple : carte (ou sortie de l'éco)\n" +
                "Double passage : mode éco (ou sortie de l'éco + carte)\n" +
                "Main posée : verrouiller / déverrouiller le tactile\n" +
                "Appui long volume bas : verrouiller / déverrouiller le tactile", 14f,
        ))

        val buttons = row()
        buttons.add(button("Verrouiller le tactile") { setTouchLock(true) }, 1f)
        buttons.add(button("Mode éco") { setEco(true) }, 1f)
        content.add(buttons)
        content.add(button("Tester le réseau") { NetTest.run() })
        content.add(CheckBox(this).apply {
            text = "Garder l'écran allumé (décocher pour tester le réveil écran éteint)"
            isChecked = settings.keepScreenOn
            setOnCheckedChangeListener { _, checked ->
                settings.keepScreenOn = checked
                applyKeepScreenOn()
            }
        })

        content.add(title("Capteurs"))
        devices = content.add(text("", 14f)) as TextView
        content.add(title("Journal"))
        log = content.add(text("", 12f)) as TextView

        mapPanel = TextView(this).apply {
            text = "CARTE (factice)\n\nPassage simple pour la masquer"
            textSize = 28f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(220, 235, 220))
            visibility = View.GONE
        }
        ecoOverlay = TextView(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        lockBanner = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(170, 30, 30))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }

        val root = FrameLayout(this)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        root.addView(ScrollView(this).apply { addView(content) }, FrameLayout.LayoutParams(match, match))
        root.addView(mapPanel, FrameLayout.LayoutParams(match, dp(320), Gravity.BOTTOM))
        root.addView(lockBanner, FrameLayout.LayoutParams(match, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        root.addView(ecoOverlay, FrameLayout.LayoutParams(match, match))
        setContentView(root)

        applyKeepScreenOn()
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            if (!Hub.serviceRunning) SpoorService.start(this)
        } else {
            Hub.log("Autorisation Bluetooth manquante : accordez-la depuis l'écran d'accueil")
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        Hub.addDataListener(refresh)
        Hub.addGestureListener(onGesture)
        Hub.wakeTarget = RideTestActivity::class.java
        handler.post(ticker)
        if (SystemClock.elapsedRealtime() - Hub.wokeAt < 5000) {
            Hub.wokeAt = 0
            Hub.log("Écran rallumé par le capteur de proximité")
            setEco(false)
        }
    }

    override fun onPause() {
        Hub.removeDataListener(refresh)
        Hub.removeGestureListener(onGesture)
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun applyGesture(g: Gesture) {
        when (g) {
            Gesture.SINGLE -> if (eco) setEco(false) else setMap(!mapShown)
            Gesture.DOUBLE -> if (eco) {
                setEco(false); setMap(true)
            } else {
                setEco(true)
            }
            Gesture.HOLD -> setTouchLock(!touchLocked)
        }
    }

    private fun setEco(on: Boolean) {
        eco = on
        ecoOverlay.visibility = if (on) View.VISIBLE else View.GONE
        val lp = window.attributes
        lp.screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        Hub.log(if (on) "Éco : écran noir" else "Éco : sortie")
    }

    private fun setMap(on: Boolean) {
        mapShown = on
        mapPanel.visibility = if (on) View.VISIBLE else View.GONE
    }

    private fun setTouchLock(on: Boolean) {
        touchLocked = on
        ignoredTouches = 0
        Hub.log(if (on) "Tactile verrouillé" else "Tactile déverrouillé")
        renderLock()
    }

    private fun applyKeepScreenOn() {
        if (settings.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** Verrouillage du tactile : toutes les touches sur cet écran sont ignorées et comptées. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (touchLocked) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                ignoredTouches++
                renderLock()
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    @Deprecated("Retour système")
    override fun onBackPressed() {
        if (touchLocked) {
            Hub.log("Retour ignoré : tactile verrouillé")
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0) {
                volumeLongPress = false
                event.startTracking()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            volumeLongPress = true
            setTouchLock(!touchLocked)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            volumeLongPress = true
            Hub.log("Volume haut : appui long")
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (!volumeLongPress && !event.isCanceled) {
                Hub.log(if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) "Volume haut : appui court" else "Volume bas : appui court")
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun renderLock() {
        lockBanner.visibility = if (touchLocked) View.VISIBLE else View.GONE
        lockBanner.text = "Tactile verrouillé : main posée sur le capteur ou appui long volume bas pour déverrouiller. " +
            "Touches ignorées : $ignoredTouches"
    }

    private fun render() {
        gestureBanner.text = "Dernier geste : ${Hub.lastGesture}"
        val radarFresh = Hub.radarSummary != null && SystemClock.elapsedRealtime() - Hub.radarAt < 5000
        data.text = listOf(
            "Puissance  ${formatMetric(Hub.power, "W")}",
            "Cadence  ${formatMetric(Hub.cadence, "tr/min")}",
            "Cardio  ${formatMetric(Hub.heartRate, "bpm")}",
            "Vitesse  ${formatMetric(Hub.speed, "km/h", 1)}",
            "Radar  ${if (radarFresh) Hub.radarSummary else "—"}",
        ).joinToString("\n")

        val saved = settings.sensors
        val deviceText = if (saved.isEmpty()) {
            "Aucun capteur enregistré (écran Capteurs depuis l'accueil)."
        } else {
            saved.joinToString("\n") { "${it.name} : ${Hub.deviceStatus[it.address] ?: "en attente"}" }
        }
        devices.text = deviceText + (if (Hub.serviceRunning) "" else "\nService arrêté.")
        log.text = Hub.logText()
    }

    companion object {
        const val EXTRA_WOKEN = "woken"
    }
}
