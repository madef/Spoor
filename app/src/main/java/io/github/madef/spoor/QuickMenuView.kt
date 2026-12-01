package io.github.madef.spoor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View

/**
 * Menu rapide de la sortie, piloté sans toucher l'écran :
 *  - main posée : valider le bouton entouré ;
 *  - passage court : bouton suivant ; double passage : fermer ;
 *  - volume bas : suivant, appui long : valider ; volume haut : précédent.
 * Il se ferme seul après 15 s sans geste. Si le tactile est déverrouillé, un appui valide aussi.
 */
class QuickMenuView(context: Context, private val actions: Actions) : View(context) {

    interface Actions {
        fun touchLocked(): Boolean
        fun setRain(on: Boolean)
        fun eco()
        fun chooseRoute(id: String?)
        fun endRide()
        fun fullMenu()
        fun closed()
    }

    private enum class Page { MAIN, ROUTES, CONFIRM, LIGHT }

    private class Item(val title: String, val sub: String? = null, val danger: Boolean = false, val routeId: String? = null, val icon: Int? = null, val action: () -> Unit)

    private val main = Handler(Looper.getMainLooper())
    private val timeout = Runnable { close() }
    private var page = Page.MAIN
    private var items: List<Item> = emptyList()
    private var focus = 0
    private val loaded = HashMap<String, Route?>()

    private val amber = Color.rgb(0xFF, 0x8A, 0x1F)
    private val amberDim = Color.rgb(0x9A, 0x52, 0x0F)
    private val amberFaint = Color.rgb(0x4A, 0x28, 0x08)
    private val alert = Color.rgb(0xFF, 0x3B, 0x1F)
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private val condensed: Typeface = Typeface.create(Typeface.create("sans-serif-condensed", Typeface.NORMAL), 600, false)
    private val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = condensed; color = amber }
    private val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif", Typeface.NORMAL); color = amberDim }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val nav = NavPainter(d, amber, amberDim, amberFaint, alert, condensed, Typeface.create("sans-serif", Typeface.NORMAL))

    val isOpen get() = visibility == VISIBLE

    init {
        setBackgroundColor(Color.BLACK)
        visibility = GONE
    }

    fun open() {
        visibility = VISIBLE
        showMain()
    }

    fun close() {
        main.removeCallbacks(timeout)
        if (!isOpen) return
        visibility = GONE
        loaded.clear()
        actions.closed()
    }

    private fun touchTimer() {
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, TIMEOUT_MS)
        invalidate()
    }

    private fun showMain() {
        page = Page.MAIN
        val active = Navigator.route
        val light = mutableListOf<Item>()
        if (Varia.lightAvailable) {
            val settings = Settings(context)
            val onMode = LightMode.of(settings.lightOnMode)?.takeIf { it != LightMode.OFF } ?: LightMode.SOLID
            light += if (Varia.isOn) {
                Item("Éteindre la lumière", "Allumée : ${Varia.desired.label}") { Varia.setLight(LightMode.OFF); showMain() }
            } else {
                Item("Allumer la lumière", "Mode ${onMode.label}") { Varia.setLight(onMode); showMain() }
            }
            light += Item("Mode de la lumière", if (Varia.isOn) Varia.desired.label else "Éteinte") { showLight() }
        }
        items = light + listOf(
            if (actions.touchLocked()) Item("Débloquer le tactile", "Fin du mode pluie", icon = R.drawable.ic_rain) { close(); actions.setRain(false) }
            else Item("Mode pluie", "Bloque le tactile", icon = R.drawable.ic_rain) { close(); actions.setRain(true) },
            Item("Éco", "Écran noir", icon = R.drawable.ic_eye) { close(); actions.eco() },
            Item("Choisir un itinéraire", active?.name ?: "Aucun itinéraire suivi") { showRoutes() },
            Item("Terminer la sortie", "Enregistre la trace", danger = true) { showConfirm() },
            Item("Menu complet", if (actions.touchLocked()) "Débloque le tactile" else "Au toucher") { close(); actions.fullMenu() },
            Item("Fermer") { close() },
        )
        focus = 0
        touchTimer()
    }

    private fun showRoutes() {
        page = Page.ROUTES
        val repo = Routes(context)
        val activeId = Navigator.route?.id
        // Trié par distance au départ, depuis la position actuelle.
        val entries = repo.list().map { e ->
            val r = loaded.getOrPut(e.id) { repo.load(e.id) }
            val dist = if (r != null && r.size > 0 && Navigator.hasFix) Geo.distance(Navigator.posLat, Navigator.posLon, r.lat[0], r.lon[0]) else null
            Triple(e, r, dist)
        }.sortedBy { it.third ?: Double.MAX_VALUE }
        val list = mutableListOf<Item>()
        entries.forEach { (e, _, dist) ->
            val parts = mutableListOf("%.0f km".format(e.lengthM / 1000), "${e.gainM.toInt()} m D+")
            if (dist != null) parts += "départ à " + (if (dist < 1000) "${dist.toInt()} m" else "%.1f km".format(dist / 1000))
            if (e.id == activeId) parts += "suivi"
            list += Item(e.name, parts.joinToString(" · "), routeId = e.id) { close(); actions.chooseRoute(e.id) }
        }
        list += Item("Sans itinéraire", "Arrête le guidage") { close(); actions.chooseRoute(null) }
        list += Item("Retour") { showMain() }
        items = list
        focus = entries.indexOfFirst { it.first.id == activeId }.coerceAtLeast(0)
        touchTimer()
    }

    /** Modes de la lumière : fixes seulement, clignotants si activés dans les réglages. */
    private fun showLight() {
        page = Page.LIGHT
        val settings = Settings(context)
        val modes = LightMode.entries.filter { it != LightMode.OFF && (!it.flash || settings.lightFlashModes) }
        items = modes.map { m ->
            val on = Varia.desired == m
            Item(m.label, if (on) "allumée dans ce mode" else m.sub) {
                settings.lightOnMode = m.name
                Varia.setLight(m)
                showMain()
            }
        } + Item("Retour") { showMain() }
        focus = modes.indexOf(Varia.desired).coerceAtLeast(0)
        touchTimer()
    }

    private fun showConfirm() {
        page = Page.CONFIRM
        items = listOf(
            Item("Oui, terminer", "Main posée pour confirmer", danger = true) { close(); actions.endRide() },
            Item("Non, continuer", "Passage puis main posée") { showMain() },
        )
        focus = 0
        touchTimer()
    }

    fun next() { if (items.isNotEmpty()) focus = (focus + 1) % items.size; touchTimer() }
    fun previous() { if (items.isNotEmpty()) focus = (focus - 1 + items.size) % items.size; touchTimer() }
    fun validate() { items.getOrNull(focus)?.action?.invoke(); if (isOpen) touchTimer() }

    fun onGesture(g: Gesture) {
        when (g) {
            Gesture.SINGLE -> next()
            Gesture.HOLD -> validate()
            Gesture.DOUBLE -> close()
        }
    }

    // Position et hauteur de chaque bouton, pour l'appui tactile.
    private val hit = ArrayList<RectF>()

    override fun onDraw(c: Canvas) {
        hit.clear()
        val pad = dp(16f)
        var y = pad + dp(6f)
        title.textSize = dp(15f); title.letterSpacing = 0.14f; title.color = amberDim
        val header = when (page) { Page.MAIN -> "MENU"; Page.ROUTES -> "ITINÉRAIRE"; Page.CONFIRM -> "TERMINER LA SORTIE ?"; Page.LIGHT -> "LUMIÈRE VARIA" }
        c.drawText(header, pad, y + dp(14f), title)
        title.letterSpacing = 0f
        y += dp(30f)

        val gap = dp(10f)
        val bottomHint = dp(30f)
        val avail = height - y - pad - bottomHint
        val previewH = if (page == Page.ROUTES) (avail * 0.42f).coerceAtMost(dp(260f)) else 0f
        // Hauteur des boutons : assez grands pour être lus en roulant, liste qui défile sinon.
        val rowH = if (page == Page.ROUTES) dp(64f) else ((avail - gap * (items.size - 1)) / items.size).coerceIn(dp(56f), dp(96f))
        val rows = items.mapIndexed { i, it -> if (i == focus && it.routeId != null) rowH + previewH else rowH }
        // Défilement : le bouton entouré reste visible.
        var offset = 0f
        val focusTop = rows.take(focus).sum() + gap * focus
        val focusBottom = focusTop + rows[focus.coerceIn(0, rows.size - 1)]
        if (focusBottom > avail) offset = focusBottom - avail
        c.save()
        c.clipRect(0f, y, width.toFloat(), y + avail)
        var top = y - offset
        items.forEachIndexed { i, it ->
            val h = rows[i]
            val r = RectF(pad, top, width - pad, top + h)
            hit += r
            val on = i == focus
            val col = if (it.danger) alert else amber
            frame.color = if (on) col else amberFaint
            frame.strokeWidth = dp(if (on) 3.5f else 1.5f)
            c.drawRoundRect(r, dp(12f), dp(12f), frame)
            title.color = if (on) col else amberDim
            title.textSize = dp(if (page == Page.ROUTES) 24f else 30f)
            val ty = r.top + (if (it.routeId != null && on) dp(36f) else (rowH / 2 + (if (it.sub != null) -dp(2f) else dp(10f))))
            var tx = r.left + dp(16f)
            if (it.icon != null) {
                val s = dp(32f).toInt()
                context.getDrawable(it.icon)?.mutate()?.let { dr ->
                    dr.setTint(if (on) col else amberDim)
                    val iy = (r.top + rowH / 2 - s / 2).toInt()
                    dr.setBounds(tx.toInt(), iy, tx.toInt() + s, iy + s)
                    dr.draw(c)
                }
                tx += s + dp(14f)
            }
            c.drawText(ellipsize(it.title, title, r.right - dp(12f) - tx), tx, ty, title)
            if (it.sub != null) {
                sub.textSize = dp(14f)
                c.drawText(ellipsize(it.sub, sub, r.right - dp(12f) - tx), tx, ty + dp(20f), sub)
            }
            if (on && it.routeId != null) {
                loaded[it.routeId]?.let { route ->
                    val pr = RectF(r.left + dp(8f), r.top + rowH, r.right - dp(8f), r.bottom - dp(8f))
                    nav.drawRoutePreview(c, pr, route)
                }
            }
            top += h + gap
        }
        c.restore()

        sub.textSize = dp(13f); sub.textAlign = Paint.Align.CENTER
        val hint = if (page == Page.CONFIRM) "main posée : choisir · passage : changer"
        else "main posée ou appui long volume : valider · passage ou volume : suivant"
        c.drawText(hint, width / 2f, height - pad, sub)
        sub.textAlign = Paint.Align.LEFT
    }

    private fun ellipsize(s: String, p: Paint, w: Float): String {
        if (p.measureText(s) <= w) return s
        var n = s.length
        while (n > 1 && p.measureText(s.substring(0, n) + "…") > w) n--
        return s.substring(0, n) + "…"
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            val i = hit.indexOfFirst { it.contains(e.x, e.y) }
            if (i >= 0) { focus = i; validate() }
        }
        return true
    }

    override fun onDetachedFromWindow() {
        main.removeCallbacks(timeout)
        super.onDetachedFromWindow()
    }

    companion object { private const val TIMEOUT_MS = 15_000L }
}
