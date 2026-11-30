package io.github.madef.spoor

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * Komoot : connexion (e-mail + mot de passe, une fois), puis liste des tours prévus,
 * vignette du tracé, appui = détail du tour (TourPreviewActivity) avant import.
 */
class KomootActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var komoot: Komoot

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        komoot = Komoot(this)
        if (komoot.connected) showTours() else showLogin()
    }

    private fun showLogin() {
        val root = column()
        root.add(title("Connecter Komoot"))
        root.add(text("Spoor lit tes tours prévus avec l'API interne des applis Komoot. Elle n'est pas publique : " +
            "Komoot peut la changer à tout moment et cette connexion cessera alors de marcher.", 14f).apply { alpha = 0.7f })
        val email = EditText(this).apply {
            hint = "E-mail du compte Komoot"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val password = EditText(this).apply {
            hint = "Mot de passe Komoot"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.add(email)
        root.add(password)
        root.add(text("Le mot de passe sert une seule fois et n'est pas gardé : Komoot renvoie un jeton, " +
            "conservé chiffré sur ton téléphone.", 13f).apply { alpha = 0.6f })
        val status = text("", 15f)
        root.add(primaryButton("Se connecter") {
            val e = email.text.toString().trim()
            val p = password.text.toString()
            if (e.isEmpty() || p.isEmpty()) { status.text = "Saisis l'e-mail et le mot de passe."; return@primaryButton }
            status.text = "Connexion…"
            thread(name = "komoot-login") {
                val result = runCatching { komoot.login(e, p) }
                main.post {
                    if (isDestroyed) return@post
                    result.onSuccess { showTours() }
                    result.onFailure { status.text = "Connexion impossible : ${it.message}" }
                }
            }
        })
        root.add(status)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun showTours() {
        val routes = Routes(this)
        val root = column()
        root.add(text("Compte : ${komoot.displayName.ifEmpty { komoot.userId }}", 14f).apply { alpha = 0.7f })
        val status = root.add(text("Chargement de tes tours prévus…", 15f)) as TextView
        val list = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        root.add(button("Se déconnecter de Komoot") {
            komoot.disconnect()
            showLogin()
        })
        setContentView(ScrollView(this).apply { addView(root) })

        thread(name = "komoot-tours") {
            val result = runCatching { komoot.plannedTours() }
            main.post {
                if (isDestroyed) return@post
                result.onFailure { status.text = "Lecture impossible : ${it.message}" }
                result.onSuccess { items ->
                    status.text = if (items.isEmpty()) "Aucun tour prévu dans ton compte Komoot." else "${items.size} tour(s) prévu(s). Un appui pour voir le détail."
                    val known = routes.list().map { it.id }.toSet()
                    val thumbs = mutableListOf<Pair<Komoot.TourSummary, ImageView>>()
                    items.forEach { t ->
                        val summary = listOfNotNull(
                            Fmt.km(t.distanceM),
                            if (t.gainM > 0) "D+ ${t.gainM.toInt()} m" else null,
                            Komoot.sportLabel(t.sport).ifEmpty { null },
                            t.date.ifEmpty { null },
                            if ("komoot-${t.id}" in known) "déjà importé" else null,
                        ).joinToString(" · ")
                        val item = listItem(t.name, summary) {
                            startActivity(Intent(this, TourPreviewActivity::class.java)
                                .putExtra(TourPreviewActivity.EXTRA_ID, t.id).putExtra(TourPreviewActivity.EXTRA_NAME, t.name))
                        }
                        val r = row().apply { gravity = Gravity.CENTER_VERTICAL }
                        val thumb = ImageView(this).apply { setBackgroundColor(Color.BLACK) }
                        r.addView(thumb, LinearLayout.LayoutParams(dp(96), dp(72)).apply { setMargins(0, 0, dp(12), 0) })
                        r.add(item, 1f)
                        r.setOnClickListener { item.performClick() }
                        list.add(r)
                        thumbs += t to thumb
                    }
                    loadThumbnails(thumbs)
                }
            }
        }
    }

    /** Vignettes une par une : le tracé de chaque tour est demandé à Komoot une fois, puis gardé en cache. */
    private fun loadThumbnails(thumbs: List<Pair<Komoot.TourSummary, ImageView>>) {
        val w = dp(96); val h = dp(72)
        thread(name = "komoot-vignettes") {
            for ((t, v) in thumbs) {
                if (isDestroyed) break
                val key = "komoot-${t.id}-${t.changedAt.filter { it.isLetterOrDigit() }}"
                val bmp = runCatching {
                    RideTrack.cachedThumbnail(this, key, w, h) {
                        GpxReader.parse(komoot.gpxFor(t)).let { RideTrack.fromPoints(it.lat, it.lon, it.ele) }
                    }
                }.getOrNull() ?: continue
                main.post { if (!isDestroyed) v.setImageBitmap(bmp) }
            }
        }
    }
}
