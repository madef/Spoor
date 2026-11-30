package io.github.madef.spoor

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * Komoot : connexion (e-mail + mot de passe, une fois), puis liste des tours prévus,
 * import en un appui comme pour Strava.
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
                    status.text = if (items.isEmpty()) "Aucun tour prévu dans ton compte Komoot." else "${items.size} tour(s) prévu(s). Un appui pour importer."
                    val known = routes.list().map { it.id }.toSet()
                    items.forEach { t ->
                        val id = "komoot-${t.id}"
                        val summary = listOfNotNull(
                            Fmt.km(t.distanceM),
                            if (t.gainM > 0) "D+ ${t.gainM.toInt()} m" else null,
                            Komoot.sportLabel(t.sport).ifEmpty { null },
                            t.date.ifEmpty { null },
                            if (id in known) "déjà importé" else null,
                        ).joinToString(" · ")
                        list.add(listItem(t.name, summary) { importTour(routes, t, id, status) })
                    }
                }
            }
        }
    }

    private fun importTour(routes: Routes, t: Komoot.TourSummary, id: String, status: TextView) {
        status.text = "Import de « ${t.name} »…"
        thread(name = "komoot-import") {
            val result = runCatching { routes.importGpx(komoot.tourGpx(t.id, t.name), t.name, "Komoot", id) }
            main.post {
                if (isDestroyed) return@post
                result.onSuccess {
                    startActivity(Intent(this, RouteActivity::class.java).putExtra(RouteActivity.EXTRA_ID, it.id))
                    finish()
                }
                result.onFailure { status.text = "Import impossible : ${it.message}" }
            }
        }
    }
}
