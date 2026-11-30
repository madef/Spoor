package io.github.madef.spoor

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView

/** Réglages, en style Android classique. */
class SettingsActivity : Activity() {

    private lateinit var settings: Settings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val root = column()

        root.add(section("ÉCRAN DE SORTIE"))
        root.add(check("Plein écran (masquer les barres système)", settings.fullscreen) { settings.fullscreen = it })
        root.add(check("Verrouiller le tactile au démarrage et après 30 s sans toucher (appui long sur l'écran pour déverrouiller)", settings.lockAtStart) { settings.lockAtStart = it })
        root.add(check("Pause automatique à l'arrêt (moyennes et temps en mouvement hors pauses)", settings.autoPause) { settings.autoPause = it })
        root.add(numberField("Retour en éco après un réveil (s, 0 = jamais)", settings.ecoReturnS, allowZero = true) {
            settings.ecoReturnS = it
        })
        root.add(numberField("Revenir à l'écran de sortie quand une autre appli le recouvre, après (s, 0 = jamais)", settings.returnToRideS, allowZero = true) {
            settings.returnToRideS = it
        })
        overlayItem = root.add(listItem("Autoriser le retour à l'écran de sortie", "") {
            startActivity(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION).setData(Uri.parse("package:$packageName")))
        }) as LinearLayout

        root.add(section("NAVIGATION"))
        root.add(check("Rallumer l'écran à 150 m d'un virage et hors tracé", settings.navWake) { settings.navWake = it })

        root.add(section("CARTE AUTOMATIQUE"))
        root.add(text("La carte s'affiche seule quand elle sert, puis disparaît. Un passage de main la garde affichée.", 14f))
        root.add(check("Avant chaque virage (navigation)", settings.autoMapTurns) { settings.autoMapTurns = it })
        root.add(numberField("Distance avant le virage (m)", settings.autoMapTurnM.toLong()) { settings.autoMapTurnM = it.toInt() })
        root.add(check("Dans les montées, avec ou sans itinéraire", settings.autoMapClimbs) { settings.autoMapClimbs = it })
        root.add(numberField("À partir de quelle pente (%)", settings.autoMapClimbPct.toLong()) { settings.autoMapClimbPct = it.toInt() })

        root.add(section("GESTES DU CAPTEUR DE PROXIMITÉ"))
        root.add(text("Passage simple : la main passe devant le capteur moins longtemps que la durée max d'un passage. " +
            "Double passage : un second passage dans le délai. Main posée : la main reste devant au moins la durée indiquée.", 14f))
        root.add(numberField("Durée max d'un passage (ms)", settings.maxPassMs) { settings.maxPassMs = it })
        root.add(numberField("Délai du second passage (ms)", settings.doubleWindowMs) { settings.doubleWindowMs = it })
        root.add(numberField("Durée main posée (ms)", settings.holdMs) { settings.holdMs = it })
        root.add(check("Rallumer l'écran sur un geste quand il est éteint", settings.wakeOnGesture) { settings.wakeOnGesture = it })


        root.add(section("AUTORISATIONS ANDROID"))
        if (Build.VERSION.SDK_INT >= 34) {
            root.add(listItem("Notifications plein écran (réveil de l'écran)") {
                startActivity(Intent(AndroidSettings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).setData(Uri.parse("package:$packageName")))
            })
        }
        root.add(listItem("Optimisation de batterie") {
            startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })
        root.add(listItem("Réglages Android de l'appli") {
            startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:$packageName")))
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private lateinit var overlayItem: LinearLayout

    override fun onResume() {
        super.onResume()
        val ok = ReturnToRide.allowed(this)
        (0 until overlayItem.childCount).map { overlayItem.getChildAt(it) }
            .filterIsInstance<android.widget.TextView>().getOrNull(1)?.text =
            if (ok) "Autorisé (« Afficher par-dessus les autres applis »)"
            else "Non autorisé : touche ici puis active « Afficher par-dessus les autres applis ». Sans cela, Android bloque le retour."
    }

    private fun check(label: String, value: Boolean, save: (Boolean) -> Unit) = CheckBox(this).apply {
        text = label
        textSize = 16f
        isChecked = value
        setOnCheckedChangeListener { _, checked -> save(checked) }
    }

    private fun numberField(label: String, value: Long, allowZero: Boolean = false, save: (Long) -> Unit): LinearLayout = row().apply {
        val min = if (allowZero) 0L else 1L
        add(text(label, 15f), 1f)
        add(EditText(this@SettingsActivity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(value.toString())
            setEms(4)
            setOnFocusChangeListener { _, focused ->
                if (!focused) text.toString().toLongOrNull()?.let { if (it >= min) save(it) }
            }
            setOnEditorActionListener { v, _, _ ->
                v.text.toString().toLongOrNull()?.let { if (it >= min) save(it) }
                false
            }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    s?.toString()?.toLongOrNull()?.let { if (it >= min) save(it) }
                }
            })
        })
    }
}
