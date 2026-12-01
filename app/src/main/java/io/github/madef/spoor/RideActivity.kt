package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout

/**
 * Écran de sortie, noir et orange, une seule page.
 *
 * Gestes du capteur de proximité :
 *  - passage simple : sort de l'éco ; sinon affiche ou masque la zone carte ;
 *  - double passage : passe en éco (écran noir puis éteint) ; en éco, réveille avec la carte ;
 *  - main posée : ouvre le menu rapide.
 * Appui long volume bas : ouvre aussi le menu rapide.
 * Le tactile est actif par défaut ; le mode pluie (menu) le bloque jusqu'à ce qu'on le débloque dans le menu.
 */
class RideActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var view: RideView
    private val handler = Handler(Looper.getMainLooper())
    private var volumeLongPress = false
    // Double appui volume : ouvre le menu rapide. Le premier appui agit tout de suite (zoom),
    // le second, s'il arrive vite, annule ce zoom et ouvre le menu.
    private var lastVolumeAt = 0L
    private var lastVolumeZoom = 0
    // Menu ouvert : un appui volume déplace la sélection, un double appui la valide.
    private var lastMenuKeyAt = 0L
    private var lastMenuMove = 0
    // Double tape sur l'écran (tactile actif) : ouvre le menu rapide.
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private lateinit var quickMenu: QuickMenuView
    private lateinit var fullMenu: FullMenuView

    private val refresh: () -> Unit = { view.invalidate() }
    private val onGesture: (Gesture) -> Unit = { g -> applyGesture(g) }
    /** Virage proche ou hors tracé : on sort de l'éco pour montrer le bandeau. */
    private val onNavAlert: (NavAlert) -> Unit = { a ->
        if ((a == NavAlert.APPROACH || a == NavAlert.OFF_ROUTE) && view.eco && settings.navWake) wakeFromEco(withMap = false)
        view.invalidate()
    }
    /** Véhicule rapide : on sort de l'éco pour montrer le radar. */
    private val onRadar: (RadarEvent) -> Unit = { e ->
        handler.post {
            if (e == RadarEvent.FAST && view.eco && settings.radarWake) wakeFromEco(withMap = false)
            view.invalidate()
        }
    }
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
        val root = FrameLayout(this)
        root.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        quickMenu = QuickMenuView(this, quickActions)
        fullMenu = FullMenuView(this)
        root.addView(fullMenu, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(quickMenu, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        setLocked(Hub.serviceRunning && rainLock)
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
        Varia.addListener(onRadar)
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
        Varia.removeListener(onRadar)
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

    /**
     * Mode pluie : tactile bloqué (les gouttes ne déclenchent rien), seul le menu rapide
     * (main posée, double appui ou appui long volume) le débloque.
     */
    private fun setLocked(locked: Boolean) {
        rainLock = locked
        view.touchLocked = locked
        Hub.log(if (locked) "Mode pluie : tactile bloqué" else "Tactile débloqué")
    }

    /** Menu rapide : ouvert par la main posée ou l'appui long volume bas, le tactile reste verrouillé. */
    private fun openMenu() {
        if (view.eco) setEco(false)
        handler.removeCallbacks(backToEco)
        fullMenu.close()
        lastMenuKeyAt = 0
        quickMenu.open()
    }

    private val quickActions = object : QuickMenuView.Actions {
        override fun touchLocked() = view.touchLocked
        override fun setRain(on: Boolean) = setLocked(on)
        override fun eco() = setEco(true)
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
            FullMenuView.Tile(R.drawable.ic_rain, "Pluie", "Bloquer le tactile") { fullMenu.close(); setLocked(true) },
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

    /** Zoom par les boutons volume (carte visible) : 300 m, 600 m, 1,2 km, 2,5 km. Vrai si l'échelle a changé. */
    private fun zoom(dir: Int): Boolean {
        val before = view.mapSpanM
        val i = (ZOOMS.indexOfFirst { it >= view.mapSpanM - 1 }.takeIf { it >= 0 } ?: ZOOMS.size - 1) + dir
        view.mapSpanM = ZOOMS[i.coerceIn(0, ZOOMS.size - 1)]
        return view.mapSpanM != before
    }

    /** Menu ouvert, appui court volume : déplace la sélection ; un second appui rapide l'annule et valide. */
    private fun menuKey(dir: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastMenuKeyAt < DOUBLE_VOLUME_MS) {
            lastMenuKeyAt = 0
            if (lastMenuMove > 0) quickMenu.previous() else if (lastMenuMove < 0) quickMenu.next()
            lastMenuMove = 0
            quickMenu.validate()
            return
        }
        lastMenuKeyAt = now
        lastMenuMove = dir
        if (dir > 0) quickMenu.next() else quickMenu.previous()
    }

    /**
     * Appui court sur un bouton volume, menu fermé. Si le précédent date de moins de 400 ms,
     * annule le zoom qu'il a fait, ouvre le menu rapide et rend vrai. Marche aussi en mode pluie et en éco.
     */
    private fun volumeDouble(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastVolumeAt < DOUBLE_VOLUME_MS) {
            lastVolumeAt = 0
            if (lastVolumeZoom != 0) zoom(-lastVolumeZoom)
            lastVolumeZoom = 0
            volumeLongPress = true // le relâché de cette touche ne doit pas bouger la sélection
            openMenu()
            return true
        }
        lastVolumeAt = now
        lastVolumeZoom = 0
        return false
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
        // Mode pluie : aucune touche n'agit, on débloque par le menu rapide.
        if (view.touchLocked) return true
        if (!quickMenu.isOpen && !fullMenu.isOpen && ev.actionMasked == MotionEvent.ACTION_UP) {
            val now = SystemClock.elapsedRealtime()
            val near = Math.hypot((ev.x - lastTapX).toDouble(), (ev.y - lastTapY).toDouble()) < dp(80)
            if (now - lastTapAt < DOUBLE_TAP_MS && near) {
                lastTapAt = 0
                openMenu()
                return true
            }
            lastTapAt = now; lastTapX = ev.x; lastTapY = ev.y
            if (view.eco) { wakeFromEco(withMap = false); return true }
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
        // Menu ouvert, volume haut : précédent au relâché, appui long : valider.
        if (quickMenu.isOpen && keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0) { volumeLongPress = false; event.startTracking() }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && event.repeatCount == 0 && volumeDouble()) return true
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && !view.eco && view.mapVisible()) {
            if (event.repeatCount == 0) lastVolumeZoom = if (zoom(-1)) -1 else 0
            return true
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
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && quickMenu.isOpen) {
            volumeLongPress = true
            quickMenu.validate()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            volumeLongPress = true
            if (quickMenu.isOpen) quickMenu.validate() else openMenu()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    companion object {
        const val EXTRA_SIMULATE = "simulate"
        /** Mode pluie gardé si l'écran de sortie est recréé pendant la sortie. */
        private var rainLock = false
        private const val DOUBLE_VOLUME_MS = 400L
        private const val DOUBLE_TAP_MS = 350L
        private val ZOOMS = doubleArrayOf(300.0, 600.0, 1200.0, 2500.0)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (volumeLongPress) return true
            if (quickMenu.isOpen) menuKey(+1)
            else if (!volumeDouble() && !view.eco && view.mapVisible()) lastVolumeZoom = if (zoom(+1)) 1 else 0
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && quickMenu.isOpen) {
            if (!volumeLongPress) menuKey(-1)
            volumeLongPress = false
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && (volumeLongPress || (!view.eco && view.mapVisible()))) { volumeLongPress = false; return true }
        return super.onKeyUp(keyCode, event)
    }
}
