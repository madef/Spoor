package io.github.madef.spoor

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner

/** Ordre et visibilité des champs de l'écran de sortie. */
class FieldsActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val root = column()
        root.add(text("Les champs s'affichent dans cet ordre, deux par ligne, tous de la même taille. " +
            "« Si le capteur émet » : le champ disparaît quand sa source n'a rien envoyé depuis 60 s.", 14f))
        list = root.add(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }) as LinearLayout
        root.add(button("Revenir aux réglages par défaut") {
            settings.fields = FieldDefaults.list
            render()
        })
        setContentView(ScrollView(this).apply { addView(root) })
        render()
    }

    private fun render() {
        list.removeAllViews()
        val fields = settings.fields
        fields.forEachIndexed { index, fs ->
            list.add(section("${index + 1}. ${fs.field.label.uppercase()}"))
            val r = row()
            r.add(Spinner(this).apply {
                adapter = ArrayAdapter(this@FieldsActivity, android.R.layout.simple_spinner_dropdown_item,
                    Visibility.entries.map { it.label })
                setSelection(fs.visibility.ordinal)
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        val v = Visibility.entries[position]
                        if (v != fs.visibility) update(index, fs.copy(visibility = v))
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            }, 1f)
            r.add(Button(this).apply {
                text = "▲"
                isEnabled = index > 0
                setOnClickListener { move(index, -1) }
            })
            r.add(Button(this).apply {
                text = "▼"
                isEnabled = index < fields.size - 1
                setOnClickListener { move(index, 1) }
            })
            list.add(r)
            list.add(text("Source : ${fs.field.source}", 13f).apply { alpha = 0.6f })
        }
    }

    private fun update(index: Int, fs: FieldSetting) {
        settings.fields = settings.fields.toMutableList().also { it[index] = fs }
        render()
    }

    private fun move(index: Int, delta: Int) {
        val l = settings.fields.toMutableList()
        val target = index + delta
        if (target !in l.indices) return
        val tmp = l[index]; l[index] = l[target]; l[target] = tmp
        settings.fields = l
        render()
    }
}
