package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner

/** Liste des profils d'écran : appui = modifier, et choix du profil utilisé en sortie. */
class ProfilesActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val root = column()
        root.add(text("Un profil décide quelles tuiles s'affichent pendant la sortie, dans quel ordre et à quelle condition.", 14f).apply { alpha = 0.7f })
        list = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        root.add(button("Nouveau profil (copie du profil utilisé)") {
            val base = settings.activeProfile
            val p = base.copy(id = "p" + System.currentTimeMillis(), name = base.name + " (copie)")
            settings.saveProfile(p)
            startActivity(Intent(this, ProfileActivity::class.java).putExtra(ProfileActivity.EXTRA_ID, p.id))
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        list.removeAllViews()
        val active = settings.activeProfileId
        list.add(section("PROFIL UTILISÉ EN SORTIE"))
        val profiles = settings.profiles
        list.add(Spinner(this).apply {
            adapter = ArrayAdapter(this@ProfilesActivity, android.R.layout.simple_spinner_dropdown_item, profiles.map { it.name })
            setSelection(profiles.indexOfFirst { it.id == settings.activeProfile.id }.coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val p = profiles[position]
                    if (p.id != settings.activeProfileId) { settings.activeProfileId = p.id; Hub.notifyData(); render() }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        })
        list.add(section("PROFILS"))
        profiles.forEach { p ->
            val shown = p.fields.filter { it.visibility != Visibility.HIDDEN && it.field != Field.POWER }.size +
                (if (p.fields.any { it.field == Field.POWER } && p.power != PowerMode.HIDDEN) 1 else 0)
            list.add(listItem(p.name + if (p.id == active) "  ·  utilisé" else "", "$shown tuiles · puissance : ${p.power.label.lowercase()}") {
                startActivity(Intent(this, ProfileActivity::class.java).putExtra(ProfileActivity.EXTRA_ID, p.id))
            })
        }
    }
}

/** Modification d'un profil : nom, mode de la puissance, ordre et visibilité des tuiles. */
class ProfileActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var list: LinearLayout
    private lateinit var id: String

    private val profile: Profile get() = settings.profiles.firstOrNull { it.id == id } ?: settings.activeProfile

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        id = intent.getStringExtra(EXTRA_ID) ?: settings.activeProfileId
        val root = column()
        root.add(section("NOM"))
        val name = root.add(EditText(this).apply { setText(profile.name); setSingleLine() }) as EditText
        name.setOnFocusChangeListener { _, has -> if (!has) saveName(name) }
        root.add(primaryButton("Utiliser ce profil en sortie") {
            saveName(name); settings.activeProfileId = id; Hub.notifyData(); finish()
        })
        root.add(text("Les tuiles s'affichent dans cet ordre, deux par ligne, toutes de la même taille. " +
            "« Si le capteur émet » : la tuile disparaît quand sa source n'a rien envoyé depuis 60 s.", 14f).apply { alpha = 0.7f })
        list = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        root.add(button("Revenir aux tuiles par défaut") { save(profile.copy(fields = FieldDefaults.list)) })
        root.add(button("Supprimer ce profil") {
            if (settings.profiles.size < 2) return@button
            AlertDialog.Builder(this).setTitle("Supprimer « ${profile.name} » ?")
                .setPositiveButton("Supprimer") { _, _ -> settings.deleteProfile(id); finish() }
                .setNegativeButton("Annuler", null).show()
        })
        setContentView(ScrollView(this).apply { addView(root) })
        render()
    }

    override fun onPause() {
        super.onPause()
        Hub.notifyData()
    }

    private fun saveName(e: EditText) {
        val n = e.text.toString().trim()
        if (n.isNotEmpty() && n != profile.name) settings.saveProfile(profile.copy(name = n))
    }

    private fun save(p: Profile) { settings.saveProfile(p); render() }

    private fun spinner(labels: List<String>, selected: Int, onPick: (Int) -> Unit) = Spinner(this).apply {
        adapter = ArrayAdapter(this@ProfileActivity, android.R.layout.simple_spinner_dropdown_item, labels)
        setSelection(selected)
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { if (position != selected) onPick(position) }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun render() {
        list.removeAllViews()
        val p = profile
        val fields = p.fields
        fields.forEachIndexed { index, fs ->
            list.add(section("${index + 1}. ${fs.field.label.uppercase()}"))
            val r = row()
            if (fs.field == Field.POWER) {
                r.add(spinner(PowerMode.entries.map { it.label }, p.power.ordinal) { save(profile.copy(power = PowerMode.entries[it])) }, 1f)
            } else {
                r.add(spinner(Visibility.entries.map { it.label }, fs.visibility.ordinal) { v ->
                    save(profile.copy(fields = profile.fields.toMutableList().also { it[index] = fs.copy(visibility = Visibility.entries[v]) }))
                }, 1f)
            }
            r.add(button("▲") { move(index, -1) }.apply { isEnabled = index > 0; alpha = if (isEnabled) 1f else 0.3f })
            r.add(button("▼") { move(index, 1) }.apply { isEnabled = index < fields.size - 1; alpha = if (isEnabled) 1f else 0.3f })
            list.add(r)
            list.add(text("Source : ${fs.field.source}", 13f).apply { alpha = 0.6f })
        }
    }

    private fun move(index: Int, delta: Int) {
        val l = profile.fields.toMutableList()
        val target = index + delta
        if (target !in l.indices) return
        val tmp = l[index]; l[index] = l[target]; l[target] = tmp
        save(profile.copy(fields = l))
    }

    companion object { const val EXTRA_ID = "profile" }
}
