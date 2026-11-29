package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * Cartes hors ligne : celles déjà sur le téléphone, les téléchargements en cours, et le
 * catalogue des régions (continent → pays → région) de download.mapsforge.org.
 */
class MapsActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var installedBox: LinearLayout
    private lateinit var catalogBox: LinearLayout
    private lateinit var catalogTitle: TextView
    private lateinit var wifiOnly: CheckBox
    private var path = ""
    private val refresher = object : Runnable {
        override fun run() { renderInstalled(); main.postDelayed(this, 3000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OfflineMaps.Tiles.init(this)
        val root = column()
        root.add(text("Les cartes sont téléchargées une fois sur le téléphone, puis servent sans réseau pour tous " +
            "tes itinéraires. Données © les contributeurs d'OpenStreetMap, fichiers Mapsforge.", 14f).apply { alpha = 0.7f })
        root.add(section("SUR LE TÉLÉPHONE"))
        installedBox = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        root.add(section("AJOUTER UNE RÉGION"))
        wifiOnly = root.add(CheckBox(this).apply { text = "Télécharger en Wi-Fi uniquement"; isChecked = true }) as CheckBox
        catalogTitle = root.add(text("", 15f, true)) as TextView
        catalogBox = root.add(column().apply { setPadding(0, 0, 0, 0) }) as LinearLayout
        setContentView(ScrollView(this).apply { addView(root) })
        openCatalog("europe/")
    }

    override fun onResume() {
        super.onResume()
        main.post(refresher)
    }

    override fun onPause() {
        main.removeCallbacks(refresher)
        super.onPause()
    }

    private fun renderInstalled() {
        installedBox.removeAllViews()
        val maps = OfflineMaps.installed(this)
        val pending = OfflineMaps.pending(this)
        if (maps.isEmpty() && pending.isEmpty()) installedBox.add(text("Aucune carte pour l'instant.", 15f))
        maps.forEach { m ->
            installedBox.add(listItem(m.name.replaceFirstChar { it.uppercase() }, "${m.sizeMb} Mo · appui pour supprimer") {
                AlertDialog.Builder(this).setTitle("Supprimer la carte « ${m.name} » ?")
                    .setMessage("Il faudra la retélécharger pour l'utiliser.")
                    .setPositiveButton("Supprimer") { _, _ -> OfflineMaps.delete(this, m); renderInstalled() }
                    .setNegativeButton("Annuler", null).show()
            })
        }
        pending.forEach { p -> installedBox.add(text("${p.name} : ${p.status}, ${p.percent} %", 15f)) }
    }

    private fun openCatalog(p: String) {
        path = p
        catalogTitle.text = if (p.isEmpty()) "Continents" else p.trimEnd('/').split('/').joinToString(" › ") { it.replaceFirstChar { c -> c.uppercase() } }
        catalogBox.removeAllViews()
        catalogBox.add(text("Chargement du catalogue…", 14f))
        thread(name = "catalogue-cartes") {
            val result = runCatching { OfflineMaps.catalog(p) }
            main.post {
                if (isDestroyed || path != p) return@post
                catalogBox.removeAllViews()
                if (p.isNotEmpty()) catalogBox.add(listItem("← Retour") {
                    openCatalog(p.trimEnd('/').substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" })
                })
                result.onFailure { catalogBox.add(text("Catalogue indisponible : ${it.message}", 14f)) }
                result.onSuccess { items ->
                    // Les sous-régions d'abord (dossiers), puis les fichiers de carte.
                    items.sortedWith(compareBy({ !it.isDir }, { it.name })).forEach { item ->
                        if (item.isDir) {
                            catalogBox.add(listItem(item.name + "  ›", "Voir les régions") { openCatalog(item.path) })
                        } else {
                            catalogBox.add(listItem(item.name, "Carte entière" + if (item.info.isNotEmpty()) " · ${item.info}" else "") { confirm(item) })
                        }
                    }
                }
            }
        }
    }

    private fun confirm(item: OfflineMaps.CatalogItem) {
        thread(name = "taille-carte") {
            val size = runCatching { OfflineMaps.sizeMb(item.path) }.getOrNull()
            main.post {
                if (isDestroyed) return@post
                AlertDialog.Builder(this).setTitle("Télécharger « ${item.name} » ?")
                    .setMessage((if (size != null) "$size Mo. " else "") +
                        (if (wifiOnly.isChecked) "Le téléchargement attendra le Wi-Fi. " else "") +
                        "Tu peux quitter l'appli : Android continue en arrière-plan.")
                    .setPositiveButton("Télécharger") { _, _ ->
                        OfflineMaps.download(this, item, wifiOnly.isChecked)
                        renderInstalled()
                    }
                    .setNegativeButton("Annuler", null).show()
            }
        }
    }
}
