package io.github.madef.spoor

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/** Connexion à Strava : identifiants de l'application API, connexion, vélos, envoi des sorties. */
class StravaActivity : Activity() {

    private lateinit var strava: Strava
    private lateinit var settings: Settings
    private lateinit var status: TextView
    private lateinit var connected: LinearLayout
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        strava = Strava(this)
        settings = Settings(this)
        val root = column()

        status = root.add(text("", 16f)) as TextView

        root.add(section("1. CRÉER TON APPLICATION API STRAVA (UNE FOIS)"))
        root.add(text("Sur strava.com, ouvre Paramètres → Mon application API (lien ci-dessous). " +
            "Remplis : nom « Spoor », catégorie « Training », site « https://github.com/madef/Spoor », " +
            "et surtout « Domaine du rappel d'autorisation » : localhost. " +
            "Strava te donne alors un « ID client » et un « Secret client » : copie-les ici.", 14f))
        root.add(listItem("Ouvrir strava.com/settings/api") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.strava.com/settings/api")))
        })
        val id = EditText(this).apply {
            hint = "ID client (nombre)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(strava.clientId)
        }
        val secret = EditText(this).apply {
            hint = "Secret client"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(strava.clientSecret)
        }
        root.add(id)
        root.add(secret)
        root.add(text("Ces identifiants restent sur ton téléphone.", 13f).apply { alpha = 0.6f })

        root.add(section("2. SE CONNECTER"))
        root.add(button("Se connecter à Strava") {
            strava.clientId = id.text.toString()
            strava.clientSecret = secret.text.toString()
            if (strava.clientId.isEmpty() || strava.clientSecret.isEmpty()) {
                status.text = "Renseigne l'ID client et le secret d'abord."
            } else {
                startActivity(Intent(Intent.ACTION_VIEW, strava.authorizeUri()))
            }
        })

        connected = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        connected.add(section("3. UTILISER"))
        connected.add(button("Importer mes vélos et mon poids") { syncBikes() })
        connected.add(CheckBox(this).apply {
            text = "Envoyer automatiquement chaque sortie à Strava"
            isChecked = strava.autoUpload
            setOnCheckedChangeListener { _, c -> strava.autoUpload = c }
        })
        connected.add(text("Pour éviter les sorties lancées par erreur, l'envoi automatique ne se fait que si la sortie dépasse ces seuils (0 = pas de seuil). Les autres restent dans Mes sorties, d'où tu peux les envoyer à la main.", 14f).apply { alpha = 0.7f })
        connected.add(numberField("Distance minimale (m)", strava.minDistanceM) { strava.minDistanceM = it })
        connected.add(numberField("Temps en mouvement minimal (min)", strava.minMovingMin) { strava.minMovingMin = it })
        connected.add(button("Se déconnecter") {
            strava.disconnect()
            render()
        })

        setContentView(ScrollView(this).apply { addView(root) })
        handleRedirect(intent)
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleRedirect(intent)
    }

    private fun render() {
        if (strava.connected) {
            status.text = "Connecté à Strava" + if (strava.athleteName.isNotEmpty()) " : ${strava.athleteName}" else ""
            connected.visibility = android.view.View.VISIBLE
        } else {
            status.text = "Non connecté à Strava"
            connected.visibility = android.view.View.GONE
        }
    }

    /** Retour de Strava : spoor://localhost/strava?code=…&scope=… */
    private fun handleRedirect(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != Uri.parse(strava.redirect).scheme) return
        val error = data.getQueryParameter("error")
        val code = data.getQueryParameter("code")
        if (error != null || code == null) {
            status.text = "Connexion refusée : ${error ?: "pas de code"}"
            return
        }
        status.text = "Connexion en cours…"
        thread(name = "strava-connexion") {
            val result = runCatching {
                strava.exchangeCode(code)
                strava.syncBikes(settings)
            }
            main.post {
                render()
                result.onSuccess { status.text = status.text.toString() + "\n" + it }
                result.onFailure { status.text = "Échec : ${it.message}" }
            }
        }
    }

    private fun syncBikes() {
        status.text = "Import en cours…"
        thread(name = "strava-velos") {
            val result = runCatching { strava.syncBikes(settings) }
            main.post {
                render()
                status.text = status.text.toString() + "\n" + (result.getOrNull() ?: "Échec : ${result.exceptionOrNull()?.message}")
            }
        }
    }

    /** Ligne « libellé + champ numérique » ; vide = 0 (pas de seuil). */
    private fun numberField(label: String, current: Int, onChange: (Int) -> Unit): LinearLayout {
        val r = row()
        r.add(text(label, 16f), 1f)
        r.add(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(current.toString())
            setEms(4)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    onChange(s?.toString()?.toIntOrNull()?.coerceAtLeast(0) ?: 0)
                }
            })
        })
        return r
    }
}
