package io.github.madef.spoor

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.text.Normalizer
import java.util.Locale

/** Recherche texte + distance « de … à … km » (champs libres), commune aux sorties et aux itinéraires. */
class ListFilter(val query: String = "", val minKm: Double? = null, val maxKm: Double? = null) {
    val active: Boolean get() = query.isNotBlank() || minKm != null || maxKm != null
    private val words = norm(query).split(' ').filter { it.isNotEmpty() }

    /** Vrai si tous les mots cherchés sont dans [texts] et la distance dans les bornes. */
    fun matches(distanceM: Double, texts: List<String?>): Boolean {
        val km = distanceM / 1000
        if (minKm != null && km < minKm) return false
        if (maxKm != null && km > maxKm) return false
        if (words.isEmpty()) return true
        val hay = norm(texts.filterNotNull().joinToString(" "))
        return words.all { hay.contains(it) }
    }

    /** Résumé court pour les titres de section : « « vexin » · 80 km et plus ». */
    fun label(): String = listOfNotNull(
        query.trim().takeIf { it.isNotEmpty() }?.let { "« $it »" },
        when {
            minKm != null && maxKm != null -> "${fmt(minKm)} à ${fmt(maxKm)} km"
            minKm != null -> "${fmt(minKm)} km et plus"
            maxKm != null -> "jusqu'à ${fmt(maxKm)} km"
            else -> null
        },
    ).joinToString(" · ")

    companion object {
        fun norm(s: String): String = Normalizer.normalize(s.lowercase(Locale.FRANCE), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]+"), " ").trim()

        private fun fmt(v: Double) = if (v == Math.floor(v)) v.toLong().toString() else String.format(Locale.FRANCE, "%.1f", v)
    }
}

/** Barre de recherche et de filtre de distance ; [onChange] est appelé 300 ms après la dernière frappe. */
fun Context.filterBar(hint: String, onChange: (ListFilter) -> Unit): LinearLayout {
    val box = column().apply { setPadding(0, 0, 0, 0) }
    val handler = Handler(Looper.getMainLooper())
    val search = EditText(this).apply {
        this.hint = hint
        inputType = InputType.TYPE_CLASS_TEXT
        isSingleLine = true
        textSize = 16f
    }
    fun numField(h: String) = EditText(this).apply {
        this.hint = h
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        isSingleLine = true
        gravity = Gravity.CENTER
        textSize = 16f
    }
    val min = numField("—")
    val max = numField("—")
    fun num(e: EditText) = e.text.toString().replace(',', '.').trim().toDoubleOrNull()
    val fire = Runnable { onChange(ListFilter(search.text.toString(), num(min), num(max))) }
    val watcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) { handler.removeCallbacks(fire); handler.postDelayed(fire, 300) }
    }
    search.addTextChangedListener(watcher); min.addTextChangedListener(watcher); max.addTextChangedListener(watcher)
    box.add(search)
    val r = row().apply { gravity = Gravity.CENTER_VERTICAL }
    r.add(text("Distance", 15f).apply { alpha = 0.7f; setPadding(0, 0, dp(8), 0) })
    r.addView(min, LinearLayout.LayoutParams(dp(72), LinearLayout.LayoutParams.WRAP_CONTENT))
    r.add(text("à", 15f).apply { setPadding(dp(6), 0, dp(6), 0) })
    r.addView(max, LinearLayout.LayoutParams(dp(72), LinearLayout.LayoutParams.WRAP_CONTENT))
    r.add(text("km", 15f).apply { setPadding(dp(6), 0, 0, 0) }, 1f)
    r.add(TextView(this).apply {
        text = "Effacer"
        textSize = 14f
        setTextColor(SPOOR_ORANGE)
        setPadding(dp(8), dp(10), 0, dp(10))
        setOnClickListener { search.setText(""); min.setText(""); max.setText("") }
    })
    box.add(r)
    return box
}
