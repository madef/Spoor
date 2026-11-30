package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout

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
    private lateinit var controls: LinearLayout
    private lateinit var quickMenu: QuickMenuView
    private lateinit var fullMenu: FullMenuView

    private val refresh: () -> Unit = { view.invalidate() }
    private val onGesture: (Gesture) -> Unit = { g -> applyGesture(g) }
    /** Virage proche ou hors tracé : on sort de l'éco pour montrer le bandeau. */
    private val onNavAlert: (NavAlert) -> Unit = { a ->
        if ((a == NavAlert.APPROACH || a == NavAlert.OFF_ROUTE) && view.eco && settings.navWake) wakeFromEco(withMap = false)
        view.invalidate()
    }
    private val ticker = object : Runnable {
        override fun run() {
            if (!view.eco) view.invalidate()
            handler.postDelayed(this, 1000)
        }
    }
    private val backToEco = Runnable { setEco(true) }
    private val autoLock = Runnable { if (!view.touchLocked) setLocked(true) }
    private var downX = 0f
    private var downY = 0f
    private val longPressUnlock = Runnable {
        vibrate()
        setLocked(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        view = RideView(this, settings)
        controls = buildControls()
        val root = FrameLayout(this)
        root.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(controls, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(72), Gravity.BOTTOM))
        quickMenu = QuickMenuView(this, quickActions)
        fullMenu = FullMenuView(this)
        root.addView(fullMenu, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(quickMenu, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        setLocked(settings.lockAtStart)
        handleSimulate(intent)
        if (!Hub.serviceRunning) SpoorService.start(this)
        applyKeepScreenOn()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSimulate(intent)
    }

    /** Simulation demandée depuis le détail d'un itinéraire. */
    private fun handleSimulate(intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_SIMULATE) ?: return
        intent.removeExtra(EXTRA_SIMULATE)
        val r = Routes(this).load(id) ?: return
        Routes(this).activeId = id
        Navigator.start(r)
        Navigator.startSimulation()
        setLocked(false)
    }

    override fun onResume() {
        super.onResume()
        Hub.wakeTarget = RideActivity::class.java
        Hub.addDataListener(refresh)
        Hub.addGestureListener(onGesture)
        Navigator.addAlertListener(onNavAlert)
        handler.post(ticker)
        applyFullscreen()
        if (SystemClock.elapsedRealtime() - Hub.wokeAt < 5000) {
            Hub.wokeAt = 0
            wakeFromEco(withMap = false)
        }
    }

    override fun onStart() {
        super.onStart()
        ReturnToRide.onRideShown()
    }

    override fun onStop() {
        if (!isFinishing) ReturnToRide.onRideHidden(this) else ReturnToRide.cancel()
        super.onStop()
    }

    override fun onPause() {
        Hub.removeDataListener(refresh)
        Hub.removeGestureListener(onGesture)
        Navigator.removeAlertListener(onNavAlert)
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
        if (quickMenu.isOpen) { quickMenu.onGesture(g); return }
        if (fullMenu.isOpen) { if (g == Gesture.DOUBLE) fullMenu.close() else if (g == Gesture.HOLD) openMenu(); return }
        when (g) {
            Gesture.SINGLE -> if (view.eco) wakeFromEco(withMap = false) else passOverMap()
            Gesture.DOUBLE -> if (view.eco) wakeFromEco(withMap = true) else setEco(true)
            Gesture.HOLD -> openMenu()
        }
    }

    /** Tactile verrouillé : seul un appui long déverrouille. Déverrouillé : la barre de boutons apparaît. */
    private fun setLocked(locked: Boolean) {
        view.touchLocked = locked
        controls.visibility = if (locked) View.GONE else View.VISIBLE
        view.bottomInset = if (locked) 0f else dp(72).toFloat()
        handler.removeCallbacks(autoLock)
        if (!locked) scheduleAutoLock()
        Hub.log(if (locked) "Tactile verrouillé" else "Tactile déverrouillé")
    }

    private fun scheduleAutoLock() {
        handler.removeCallbacks(autoLock)
        if (settings.lockAtStart) handler.postDelayed(autoLock, AUTO_LOCK_MS)
    }

    /** Menu rapide : ouvert par la main posée ou l'appui long volume bas, le tactile reste verrouillé. */
    private fun openMenu() {
        if (view.eco) setEco(false)
        handler.removeCallbacks(backToEco)
        fullMenu.close()
        quickMenu.open()
    }

    private val quickActions = object : QuickMenuView.Actions {
        override fun unlockTouch() = setLocked(false)
        override fun chooseRoute(id: String?) {
            val routes = Routes(this@RideActivity)
            if (id == null) { Navigator.stop(); routes.activeId = null }
            else routes.load(id)?.let { routes.activeId = id; Navigator.start(it) }
            view.invalidate()
        }
        override fun endRide() = finishRide()
        override fun fullMenu() = openFullMenu()
        override fun closed() = view.invalidate()
    }

    /** Menu complet : grandes tuiles au toucher. */
    private fun openFullMenu() {
        quickMenu.close()
        if (view.eco) setEco(false)
        if (view.touchLocked) setLocked(false)
        fun go(c: Class<*>) { fullMenu.close(); startActivity(Intent(this, c)) }
        val t = mutableListOf(
            FullMenuView.Tile(R.drawable.ic_route, "Itinéraires", Navigator.route?.name ?: "Aucun suivi") { go(RoutesActivity::class.java) },
            FullMenuView.Tile(R.drawable.ic_map, "Carte", if (view.mapShown) "Épinglée" else "Automatique") { setMap(!view.mapShown); fullMenu.close() },
            FullMenuView.Tile(R.drawable.ic_offline, "Cartes hors ligne", "Régions et relief") { go(MapsActivity::class.java) },
            FullMenuView.Tile(R.drawable.ic_tiles, "Profil : " + settings.activeProfile.name, "Appui : profil suivant") {
                val l = settings.profiles
                val i = l.indexOfFirst { it.id == settings.activeProfile.id }
                settings.activeProfileId = l[(i + 1) % l.size].id
                openFullMenu(); view.invalidate()
            },
            FullMenuView.Tile(R.drawable.ic_sensor, "Capteurs") { go(SensorsActivity::class.java) },
            FullMenuView.Tile(R.drawable.ic_gear, "Réglages") { go(SettingsActivity::class.java) },
            FullMenuView.Tile(R.drawable.ic_eye, "Éco", "Écran noir") { fullMenu.close(); setEco(true) },
            FullMenuView.Tile(R.drawable.ic_hand, "Verrouiller", "Tactile bloqué") { fullMenu.close(); setLocked(true) },
        )
        if (Navigator.active) t += FullMenuView.Tile(R.drawable.ic_nav_off, "Arrêter le guidage") {
            Navigator.stop(); Routes(this).activeId = null; fullMenu.close(); view.invalidate()
        }
        if (Navigator.simulating) {
            t += FullMenuView.Tile(R.drawable.ic_play, "Simulation", "Avancer de 1 km") { Navigator.simulationSkip(1000.0) }
            t += FullMenuView.Tile(R.drawable.ic_stop, "Arrêter", "la simulation") { Navigator.stopSimulation(); fullMenu.close() }
        }
        t += FullMenuView.Tile(R.drawable.ic_home, "Accueil", "La sortie continue") {
            fullMenu.close()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        t += FullMenuView.Tile(R.drawable.ic_stop, "Terminer la sortie", danger = true) { confirmEnd() }
        t += FullMenuView.Tile(R.drawable.ic_close, "Fermer") { fullMenu.close() }
        fullMenu.open(t)
    }

    private fun finishRide() {
        SpoorService.stop(this)
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    private fun buildControls(): LinearLayout {
        val amber = Color.rgb(0xFF, 0x8A, 0x1F)
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        fun add(label: String, color: Int, action: () -> Unit) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 16f
                setTextColor(color)
                background = GradientDrawable().apply {
                    setColor(Color.BLACK)
                    setStroke(dp(2), color)
                    cornerRadius = dp(10).toFloat()
                }
                setOnClickListener { action() }
            }
            bar.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(dp(4), 0, dp(4), 0)
            })
        }
        add("Verrouiller", amber) { setLocked(true) }
        add("Carte", amber) { setMap(!view.mapShown) }
        add("Éco", amber) { setEco(true) }
        add("Menu", amber) { openFullMenu() }
        return bar
    }

    private fun confirmEnd() {
        AlertDialog.Builder(this)
            .setTitle("Terminer la sortie ?")
            .setMessage("La trace est enregistrée en GPX dans Téléchargements/Spoor.")
            .setPositiveButton("Terminer") { _, _ -> finishRide() }
            .setNegativeButton("Continuer", null)
            .show()
    }

    private fun wakeFromEco(withMap: Boolean) {
        setEco(false)
        if (withMap) setMap(true)
        val s = settings.ecoReturnS
        if (s > 0) handler.postDelayed(backToEco, s * 1000)
    }

    private fun setMap(on: Boolean) {
        view.mapShown = on
        if (!on) view.autoDismissed = true
    }

    /** Passage de main : épingle la carte automatique, ou range la carte affichée. */
    private fun passOverMap() {
        when {
            view.mapShown -> setMap(false)
            view.mapVisible() -> view.mapShown = true
            else -> setMap(true)
        }
    }

    /** Zoom par les boutons volume (carte visible) : 300 m, 600 m, 1,2 km, 2,5 km. */
    private fun zoom(dir: Int) {
        val i = (ZOOMS.indexOfFirst { it >= view.mapSpanM - 1 }.takeIf { it >= 0 } ?: ZOOMS.size - 1) + dir
        view.mapSpanM = ZOOMS[i.coerceIn(0, ZOOMS.size - 1)]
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
        if (view.touchLocked) {
            // Verrouillé : seul un appui long immobile d'un doigt déverrouille.
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x; downY = ev.y
                    handler.postDelayed(longPressUnlock, UNLOCK_MS)
                }
                MotionEvent.ACTION_MOVE -> if (Math.hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble()) > dp(40)) {
                    handler.removeCallbacks(longPressUnlock)
                }
                else -> handler.removeCallbacks(longPressUnlock)
            }
            return true
        }
        scheduleAutoLock()
        if (ev.actionMasked == MotionEvent.ACTION_UP && view.eco) {
            wakeFromEco(withMap = false)
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    @Deprecated("Retour système")
    override fun onBackPressed() {
        if (quickMenu.isOpen) { quickMenu.close(); return }
        if (fullMenu.isOpen) { fullMenu.close(); return }
        if (view.touchLocked) return
        confirmEnd()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (quickMenu.isOpen && keyCode == KeyEvent.KEYCODE_VOLUME_UP) { if (event.repeatCount == 0) quickMenu.previous(); return true }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && !view.eco && view.mapVisible()) {
            zoom(-1); return true
        }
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
            if (quickMenu.isOpen) quickMenu.validate() else openMenu()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    private fun vibrate() {
        val vm = getSystemService(android.os.VibratorManager::class.java) ?: return
        vm.defaultVibrator.vibrate(android.os.VibrationEffect.createOneShot(60, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
    }

    companion object {
        const val EXTRA_SIMULATE = "simulate"
        private const val UNLOCK_MS = 1500L
        private const val AUTO_LOCK_MS = 30_000L
        private val ZOOMS = doubleArrayOf(300.0, 600.0, 1200.0, 2500.0)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (!volumeLongPress && quickMenu.isOpen) quickMenu.next()
            else if (!volumeLongPress && !view.eco && view.mapVisible()) zoom(+1)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && (quickMenu.isOpen || (!view.eco && view.mapVisible()))) return true
        return super.onKeyUp(keyCode, event)
    }
}
