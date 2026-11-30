package io.github.madef.spoor

import android.content.Context

/** Un capteur enregistré par l'utilisateur. */
data class SavedSensor(val address: String, val name: String, val kind: String)

/** Types de capteurs connus (pour l'affichage ; la connexion lit tous les services reconnus). */
object Kinds {
    const val POWER = "Puissance"
    const val HEART = "Cardio"
    const val CSC = "Vitesse / cadence"
    const val RADAR = "Radar Varia"
    const val UNKNOWN = "Inconnu"
}

/** Réglages et capteurs, stockés dans les SharedPreferences. */
class Settings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("spoor", Context.MODE_PRIVATE)

    var sensors: List<SavedSensor>
        get() = prefs.getStringSet("sensors", emptySet())!!.mapNotNull { line ->
            val parts = line.split("|", limit = 3)
            if (parts.size == 3) SavedSensor(parts[0], parts[2], parts[1]) else null
        }.sortedBy { it.name }
        set(value) {
            prefs.edit().putStringSet("sensors", value.map { "${it.address}|${it.kind}|${it.name}" }.toSet()).apply()
        }

    fun addSensor(s: SavedSensor) {
        sensors = sensors.filter { it.address != s.address } + s
    }

    fun removeSensor(address: String) {
        sensors = sensors.filter { it.address != address }
    }

    /** Durée main posée qui déclenche l'action « main posée ». */
    var holdMs: Long
        get() = prefs.getLong("holdMs", 1200)
        set(v) = prefs.edit().putLong("holdMs", v).apply()

    /** Délai d'attente d'un second passage après le premier. */
    var doubleWindowMs: Long
        get() = prefs.getLong("doubleWindowMs", 700)
        set(v) = prefs.edit().putLong("doubleWindowMs", v).apply()

    /** Durée maximale d'un passage simple (au-delà, ce n'est plus un passage). */
    var maxPassMs: Long
        get() = prefs.getLong("maxPassMs", 800)
        set(v) = prefs.edit().putLong("maxPassMs", v).apply()

    /** Rallumer l'écran sur un geste quand il est éteint. */
    var wakeOnGesture: Boolean
        get() = prefs.getBoolean("wakeOnGesture", true)
        set(v) = prefs.edit().putBoolean("wakeOnGesture", v).apply()

    /** Garder l'écran allumé sur l'écran de test. */
    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keepScreenOn", true)
        set(v) = prefs.edit().putBoolean("keepScreenOn", v).apply()

    /** Circonférence de roue pour un capteur de vitesse, en mm. */
    var wheelMm: Int
        get() = prefs.getInt("wheelMm", 2150)
        set(v) = prefs.edit().putInt("wheelMm", v).apply()

    /** Écran de sortie en plein écran (barres système masquées). */
    var fullscreen: Boolean
        get() = prefs.getBoolean("fullscreen", true)
        set(v) = prefs.edit().putBoolean("fullscreen", v).apply()

    /** Tactile verrouillé au démarrage et reverrouillé après 30 s sans toucher. */
    var lockAtStart: Boolean
        get() = prefs.getBoolean("lockAtStart", true)
        set(v) = prefs.edit().putBoolean("lockAtStart", v).apply()

    /** Après un réveil depuis l'éco, retour automatique en éco au bout de N secondes (0 = jamais). */
    var ecoReturnS: Long
        get() = prefs.getLong("ecoReturnS", 10)
        set(v) = prefs.edit().putLong("ecoReturnS", v).apply()

    /** Ordre et visibilité des champs de l'écran de sortie. */
    var fields: List<FieldSetting>
        get() {
            val raw = prefs.getString("fields", null) ?: return FieldDefaults.list
            val parsed = raw.split(",").mapNotNull { item ->
                val parts = item.split(":")
                val f = Field.entries.firstOrNull { it.name == parts.getOrNull(0) } ?: return@mapNotNull null
                val v = Visibility.entries.firstOrNull { it.name == parts.getOrNull(1) } ?: Visibility.ALWAYS
                FieldSetting(f, v)
            }
            // Ajoute les champs apparus dans une version plus récente.
            val missing = FieldDefaults.list.filter { d -> parsed.none { it.field == d.field } }
            return parsed + missing
        }
        set(v) = prefs.edit().putString("fields", v.joinToString(",") { "${it.field.name}:${it.visibility.name}" }).apply()

    /** Pause automatique quand on s'arrête. */
    var autoPause: Boolean
        get() = prefs.getBoolean("autoPause", true)
        set(v) = prefs.edit().putBoolean("autoPause", v).apply()

    var bikes: List<Bike>
        get() = try {
            val arr = org.json.JSONArray(prefs.getString("bikes", "[]"))
            (0 until arr.length()).map { Bike.fromJson(arr.getJSONObject(it)) }
        } catch (e: Exception) {
            emptyList()
        }
        set(v) = prefs.edit().putString("bikes", org.json.JSONArray(v.map { it.toJson() }).toString()).apply()

    /** Poids du cycliste équipé (kg), pour la puissance estimée. */
    var riderKg: Long
        get() = prefs.getLong("riderKg", 75)
        set(v) = prefs.edit().putLong("riderKg", v).apply()

    /** Rallumer l'écran à l'approche d'un virage ou hors tracé. */
    var navWake: Boolean
        get() = prefs.getBoolean("navWake", true)
        set(v) = prefs.edit().putBoolean("navWake", v).apply()

    /** Carte affichée seule avant un virage (navigation), distance en mètres. */
    var autoMapTurns: Boolean
        get() = prefs.getBoolean("autoMapTurns", true)
        set(v) = prefs.edit().putBoolean("autoMapTurns", v).apply()
    var autoMapTurnM: Int
        get() = prefs.getInt("autoMapTurnM", 200)
        set(v) = prefs.edit().putInt("autoMapTurnM", v).apply()

    /** Carte affichée seule dans les montées, à partir de cette pente (%). */
    var autoMapClimbs: Boolean
        get() = prefs.getBoolean("autoMapClimbs", true)
        set(v) = prefs.edit().putBoolean("autoMapClimbs", v).apply()
    var autoMapClimbPct: Int
        get() = prefs.getInt("autoMapClimbPct", 3)
        set(v) = prefs.edit().putInt("autoMapClimbPct", v).apply()

    /** Hauteur de carte visible (m), réglée par les boutons volume. */
    var mapSpanM: Int
        get() = prefs.getInt("mapSpanM", 600)
        set(v) = prefs.edit().putInt("mapSpanM", v).apply()
}
