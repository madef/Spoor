package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

/**
 * Écran de sortie, noir et orange, une seule page.
 *
 * Gestes du capteur de proximité :
 *  - passage simple : sort de l'éco ; sinon affiche ou masque la zone carte ;
 *  - double passage : passe en éco (écran noir puis éteint) ; en éco, réveille avec la carte ;
 *  - main posée : verrouille ou déverrouille le tactile.
 * Appui long volume bas : verrouille ou déverrouille aussi le tactile.
 */
class RideActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var view: RideView
    private val handler = Handler(Looper.getMainLooper())
    private var volumeLongPress = false

    private val refresh: () -> Unit = { view.invalidate() }
    private val onGesture: (Gesture) -> Unit = { g -> applyGesture(g) }
    private val ticker = object : Runnable {
        override fun run() {
            if (!view.eco) view.invalidate()
            handler.postDelayed(this, 1000)
        }
    }
    private val backToEco = Runnable { setEco(true) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        view = RideView(this, settings)
        setContentView(view)
        view.touchLocked = settings.lockAtStart
        if (!Hub.serviceRunning) SpoorService.start(this)
        applyKeepScreenOn()
    }

    override fun onResume() {
        super.onResume()
        Hub.wakeTarget = RideActivity::class.java
        Hub.addDataListener(refresh)
        Hub.addGestureListener(onGesture)
        handler.post(ticker)
        applyFullscreen()
        if (SystemClock.elapsedRealtime() - Hub.wokeAt < 5000) {
            Hub.wokeAt = 0
            wakeFromEco(withMap = false)
        }
    }

    override fun onPause() {
        Hub.removeDataListener(refresh)
        Hub.removeGestureListener(onGesture)
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun applyFullscreen() {
        val c = window.insetsController ?: return
        if (settings.fullscreen) {
            c.hide(WindowInsets.Type.systemBars())
            c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            c.show(WindowInsets.Type.systemBars())
        }
    }

    private fun applyGesture(g: Gesture) {
        when (g) {
            Gesture.SINGLE -> if (view.eco) wakeFromEco(withMap = false) else setMap(!view.mapShown)
            Gesture.DOUBLE -> if (view.eco) wakeFromEco(withMap = true) else setEco(true)
            Gesture.HOLD -> {
                view.touchLocked = !view.touchLocked
                Hub.log(if (view.touchLocked) "Tactile verrouillé" else "Tactile déverrouillé")
            }
        }
    }

    private fun wakeFromEco(withMap: Boolean) {
        setEco(false)
        if (withMap) setMap(true)
        val s = settings.ecoReturnS
        if (s > 0) handler.postDelayed(backToEco, s * 1000)
    }

    private fun setMap(on: Boolean) {
        view.mapShown = on
    }

    /** Éco : écran noir, puis la mise en veille d'Android éteint l'écran. */
    private fun setEco(on: Boolean) {
        handler.removeCallbacks(backToEco)
        view.eco = on
        val lp = window.attributes
        lp.screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        applyKeepScreenOn()
    }

    private fun applyKeepScreenOn() {
        if (view.eco) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (view.touchLocked) return true
        if (ev.actionMasked == MotionEvent.ACTION_UP && view.eco) {
            wakeFromEco(withMap = false)
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    @Deprecated("Retour système")
    override fun onBackPressed() {
        if (view.touchLocked) return
        AlertDialog.Builder(this)
            .setTitle("Sortie en cours")
            .setItems(arrayOf("Continuer la sortie", "Revenir à l'accueil (la sortie continue)", "Terminer la sortie")) { _, which ->
                when (which) {
                    1 -> finish()
                    2 -> {
                        SpoorService.stop(this)
                        finish()
                    }
                }
            }
            .show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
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
            applyGesture(Gesture.HOLD)
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return true
        return super.onKeyUp(keyCode, event)
    }
}
