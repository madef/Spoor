package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import java.util.UUID

/** Vélos et cycliste : profils choisis automatiquement selon les capteurs, puissance estimée. */
class BikesActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var list: LinearLayout
    private lateinit var defaultRow: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val root = column()
        root.add(section("CYCLISTE"))
        root.add(row().apply {
            add(text("Poids équipé (kg)", 16f), 1f)
            add(EditText(this@BikesActivity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(settings.riderKg.toString())
                setEms(4)
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: android.text.Editable?) {
                        s?.toString()?.toLongOrNull()?.let { if (it in 30..200) settings.riderKg = it }
                    }
                })
            })
        })
        root.add(section("VÉLOS"))
        root.add(text("Spoor prend le vélo dont un capteur émet. Sinon, il prend le vélo par défaut, " +
            "choisi ci-dessous. Le type règle l'aérodynamisme et le roulement pour la puissance estimée.", 14f)
            .apply { alpha = 0.7f })
        defaultRow = root.add(listItem("Vélo par défaut", "") { chooseDefault() }) as LinearLayout
        list = root.add(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }) as LinearLayout
        root.add(button("Ajouter un vélo") { edit(null) })
        setContentView(ScrollView(this).apply { addView(root) })
        render()
    }

    private fun render() {
        list.removeAllViews()
        val bikes = settings.bikes
        if (bikes.isEmpty()) list.add(text("Aucun vélo. Sans vélo, la puissance estimée suppose un gravel de 10 kg.", 15f))
        val names = settings.sensors.associate { it.address to it.name }
        val def = Bikes.default(settings, bikes)
        defaultRow.visibility = if (bikes.size > 1) android.view.View.VISIBLE else android.view.View.GONE
        setSummary(defaultRow, (def?.name ?: "") + "\nPris pour les sorties quand aucun capteur de vélo n'émet. Toucher pour changer.")
        for (b in bikes) {
            val sensors = if (b.sensors.isEmpty()) "aucun capteur associé"
            else b.sensors.joinToString { names[it] ?: it }
            val mark = if (b.id == def?.id) " · par défaut" else ""
            list.add(listItem(b.name, "${b.type.label} · ${fmtKg(b.weightKg)} kg$mark\n$sensors") { edit(b) })
        }
    }

    /** Remplace le résumé (deuxième texte) d'une ligne créée par listItem. */
    private fun setSummary(item: LinearLayout, value: String) {
        (0 until item.childCount).map { item.getChildAt(it) }
            .filterIsInstance<android.widget.TextView>().getOrNull(1)?.text = value
    }

    private fun chooseDefault() {
        val bikes = settings.bikes
        val current = bikes.indexOfFirst { it.id == Bikes.default(settings, bikes)?.id }
        AlertDialog.Builder(this)
            .setTitle("Vélo par défaut")
            .setSingleChoiceItems(bikes.map { it.name }.toTypedArray(), current) { d, which ->
                settings.defaultBikeId = bikes[which].id
                d.dismiss()
                render()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun fmtKg(v: Double) = if (v % 1.0 == 0.0) v.toInt().toString() else v.toString()

    private fun edit(existing: Bike?) {
        val form = column()
        val name = EditText(this).apply { hint = "Nom (ex. Gravel)"; setText(existing?.name ?: "") }
        val designation = EditText(this).apply {
            hint = "ex. vélo trekking (laisser vide : type et moment)"
            setText(existing?.designation ?: "")
        }
        val type = Spinner(this).apply {
            adapter = ArrayAdapter(this@BikesActivity, android.R.layout.simple_spinner_dropdown_item, BikeType.entries.map { it.label })
            setSelection((existing?.type ?: BikeType.GRAVEL).ordinal)
        }
        val weight = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(fmtKg(existing?.weightKg ?: 10.0))
        }
        // Taille de pneu : utile seulement avec un capteur de vitesse sur le moyeu.
        val hasSpeedSensor = settings.sensors.any { it.kind == Kinds.CSC }
        val tyres = Tyres.list
        val wheel = Spinner(this).apply {
            adapter = ArrayAdapter(this@BikesActivity, android.R.layout.simple_spinner_dropdown_item, tyres.map { it.first })
            setSelection(Tyres.indexFor(existing?.wheelMm ?: 2150))
        }
        form.add(name)
        form.add(text("Désignation pour le nom des sorties", 14f)); form.add(designation)
        form.add(text("Type", 14f)); form.add(type)
        form.add(text("Poids du vélo (kg)", 14f)); form.add(weight)
        if (hasSpeedSensor) {
            form.add(text("Taille des pneus (pour le capteur de vitesse)", 14f)); form.add(wheel)
        }
        form.add(text("Capteurs montés sur ce vélo", 14f))
        val checks = settings.sensors.map { s ->
            CheckBox(this).apply {
                text = "${s.name} (${s.kind})"
                isChecked = existing?.sensors?.contains(s.address) == true
                tag = s.address
            }.also { form.add(it) }
        }
        val b = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Nouveau vélo" else existing.name)
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Enregistrer") { _, _ ->
                val bike = Bike(
                    existing?.id ?: UUID.randomUUID().toString(),
                    name.text.toString().ifBlank { "Vélo" },
                    BikeType.entries[type.selectedItemPosition],
                    weight.text.toString().replace(',', '.').toDoubleOrNull() ?: 10.0,
                    if (hasSpeedSensor) tyres[wheel.selectedItemPosition].second else existing?.wheelMm ?: 2150,
                    checks.filter { it.isChecked }.map { it.tag as String }.toSet(),
                    designation.text.toString().trim(),
                )
                val bikes = settings.bikes.toMutableList()
                val i = bikes.indexOfFirst { it.id == bike.id }
                if (i >= 0) bikes[i] = bike else bikes += bike
                settings.bikes = bikes
                render()
            }
            .setNegativeButton("Annuler", null)
        if (existing != null) {
            b.setNeutralButton("Supprimer") { _, _ ->
                settings.bikes = settings.bikes.filter { it.id != existing.id }
                render()
            }
        }
        b.show()
    }
}

/** Tailles de pneus courantes et circonférence correspondante (mm). */
object Tyres {
    val list = listOf(
        "700 × 25 (route)" to 2105,
        "700 × 28 (route)" to 2136,
        "700 × 32" to 2155,
        "700 × 35" to 2168,
        "700 × 40 (gravel)" to 2200,
        "700 × 45 (gravel)" to 2220,
        "650 × 47 (gravel)" to 2090,
        "27,5 × 2,2 (VTT)" to 2180,
        "29 × 2,2 (VTT)" to 2290,
        "29 × 2,4 (VTT)" to 2320,
    )

    fun indexFor(mm: Int): Int = list.indices.minByOrNull { kotlin.math.abs(list[it].second - mm) } ?: 0
}
