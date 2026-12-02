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
    private companion object {
        @Volatile var cache: Pair<String, List<Profile>>? = null
    }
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

    /** Vitesse moyenne prévue (km/h) pour la météo du parcours. */
    var weatherSpeedKmh: Int
        get() = prefs.getInt("weatherSpeedKmh", 22)
        set(v) = prefs.edit().putInt("weatherSpeedKmh", v).apply()

    /** Gestes du capteur de proximité coupés pendant la sortie (sauf en mode pluie, où ils restent la seule commande). */
    var proximityOff: Boolean
        get() = prefs.getBoolean("proximityOff", false)
        set(v) = prefs.edit().putBoolean("proximityOff", v).apply()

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

    /** Pendant une sortie, revenir à l'écran de sortie N secondes après l'avoir quitté (0 = jamais). */
    var returnToRideS: Long
        get() = prefs.getLong("returnToRideS", 30)
        set(v) = prefs.edit().putLong("returnToRideS", v).apply()

    /** Après un réveil depuis l'éco, retour automatique en éco au bout de N secondes (0 = jamais). */
    var ecoReturnS: Long
        get() = prefs.getLong("ecoReturnS", 10)
        set(v) = prefs.edit().putLong("ecoReturnS", v).apply()

    /** Champs du profil actif (ordre et visibilité). */
    var fields: List<FieldSetting>
        get() = activeProfile.fields
        set(v) { activeProfile.let { saveProfile(it.copy(fields = v)) } }

    /** Anciens champs (avant les profils), repris dans le premier profil. */
    private fun legacyFields(): List<FieldSetting> {
        val raw = prefs.getString("fields", null) ?: return FieldDefaults.list
        return parseFields(raw)
    }

    private fun parseFields(raw: String): List<FieldSetting> {
        val parsed = raw.split(",").mapNotNull { item ->
            val parts = item.split(":")
            val f = Field.entries.firstOrNull { it.name == parts.getOrNull(0) } ?: return@mapNotNull null
            val v = Visibility.entries.firstOrNull { it.name == parts.getOrNull(1) } ?: Visibility.ALWAYS
            FieldSetting(f, v)
        }.distinctBy { it.field }
        // Ajoute les champs apparus dans une version plus récente.
        val missing = FieldDefaults.list.filter { d -> parsed.none { it.field == d.field } }.map { it.copy(visibility = Visibility.HIDDEN) }
        return parsed + missing
    }

    private fun fieldsString(l: List<FieldSetting>) = l.joinToString(",") { "${it.field.name}:${it.visibility.name}" }

    /** Profils d'écran. */
    var profiles: List<Profile>
        get() {
            val raw = prefs.getString("profiles", null)
            if (raw == null) return ProfileDefaults.all(legacyFields())
            cache?.let { if (it.first == raw) return it.second }
            val arr = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return ProfileDefaults.all(legacyFields())
            val l = (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
                Profile(o.getString("id"), o.getString("name"), parseFields(o.getString("fields")),
                    PowerMode.entries.firstOrNull { it.name == o.optString("power") } ?: PowerMode.ALWAYS_ESTIMATED)
            }.ifEmpty { ProfileDefaults.all(legacyFields()) }
            cache = raw to l
            return l
        }
        set(v) {
            val arr = org.json.JSONArray()
            v.forEach { arr.put(org.json.JSONObject().put("id", it.id).put("name", it.name).put("fields", fieldsString(it.fields)).put("power", it.power.name)) }
            prefs.edit().putString("profiles", arr.toString()).apply()
        }

    var activeProfileId: String
        get() = prefs.getString("activeProfile", null) ?: "p1"
        set(v) = prefs.edit().putString("activeProfile", v).apply()

    val activeProfile: Profile
        get() = profiles.let { l -> l.firstOrNull { it.id == activeProfileId } ?: l.first() }

    fun saveProfile(p: Profile) {
        val l = profiles
        profiles = if (l.any { it.id == p.id }) l.map { if (it.id == p.id) p else it } else l + p
    }

    fun deleteProfile(id: String) {
        val l = profiles.filter { it.id != id }
        if (l.isEmpty()) return
        profiles = l
        if (activeProfileId == id) activeProfileId = l.first().id
    }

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

    /** Vélo pris quand aucun capteur associé n'émet (identifiant, ou null = choix automatique). */
    var defaultBikeId: String?
        get() = prefs.getString("defaultBikeId", null)
        set(v) = prefs.edit().putString("defaultBikeId", v).apply()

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

    /** Le Varia enregistré expose la commande de lumière en Bluetooth (le RTL515 ne le fait pas). */
    var variaHasLight: Boolean
        get() = prefs.getBoolean("variaHasLight", false)
        set(v) = prefs.edit().putBoolean("variaHasLight", v).apply()

    /** Lumière Varia au départ d'une sortie : type de mode (voir LightMode), Éteinte par défaut. */
    var lightAtStart: String
        get() = prefs.getString("lightAtStart", LightMode.OFF.name)!!
        set(v) = prefs.edit().putString("lightAtStart", v).apply()

    /** Mode utilisé quand on rallume la lumière. */
    var lightOnMode: String
        get() = prefs.getString("lightOnMode", LightMode.SOLID.name)!!
        set(v) = prefs.edit().putString("lightOnMode", v).apply()

    /** Proposer les modes clignotants dans le menu rapide. */
    var lightFlashModes: Boolean
        get() = prefs.getBoolean("lightFlashModes", false)
        set(v) = prefs.edit().putBoolean("lightFlashModes", v).apply()

    /** Radar : bip à l'arrivée d'un véhicule (double bip s'il arrive vite). */
    var radarBeep: Boolean
        get() = prefs.getBoolean("radarBeep", true)
        set(v) = prefs.edit().putBoolean("radarBeep", v).apply()

    /** Radar : vibration à l'arrivée d'un véhicule. */
    var radarVibrate: Boolean
        get() = prefs.getBoolean("radarVibrate", false)
        set(v) = prefs.edit().putBoolean("radarVibrate", v).apply()

    /** Radar : rallumer l'écran (éco ou éteint) quand un véhicule arrive vite. */
    var radarWake: Boolean
        get() = prefs.getBoolean("radarWake", true)
        set(v) = prefs.edit().putBoolean("radarWake", v).apply()

    /** Radar : vitesse d'approche (km/h, relative au vélo) à partir de laquelle la bande passe au rouge. */
    var radarFastKmh: Int
        get() = prefs.getInt("radarFastKmh", 30)
        set(v) = prefs.edit().putInt("radarFastKmh", v).apply()
}
