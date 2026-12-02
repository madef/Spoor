package io.github.madef.spoor

import org.json.JSONArray
import org.json.JSONObject

/** Type de vélo : valeurs par défaut d'aérodynamisme (CdA, m²) et de roulement (Crr). */
enum class BikeType(val label: String, val cda: Double, val crr: Double, val ride: String) {
    ROAD("Route", 0.32, 0.0045, "route"),
    GRAVEL("Gravel", 0.38, 0.0070, "gravel"),
    MTB("VTT", 0.45, 0.0110, "VTT"),
    CITY("Ville", 0.55, 0.0080, "en ville"),
}

/** Un vélo : ses caractéristiques et les capteurs qui le désignent. */
data class Bike(
    val id: String,
    val name: String,
    val type: BikeType,
    val weightKg: Double,
    val wheelMm: Int,
    val sensors: Set<String>, // adresses des capteurs montés sur ce vélo
    val designation: String = "", // pour le nom des sorties (« vélo trekking » → « Sortie vélo trekking »)
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("type", type.name)
        .put("weightKg", weightKg).put("wheelMm", wheelMm)
        .put("sensors", JSONArray(sensors.toList()))
        .put("designation", designation)

    companion object {
        fun fromJson(o: JSONObject): Bike {
            val arr = o.optJSONArray("sensors") ?: JSONArray()
            return Bike(
                o.getString("id"), o.getString("name"),
                BikeType.entries.firstOrNull { it.name == o.optString("type") } ?: BikeType.ROAD,
                o.optDouble("weightKg", 9.0), o.optInt("wheelMm", 2150),
                (0 until arr.length()).map { arr.getString(it) }.toSet(),
                o.optString("designation"),
            )
        }
    }
}

object Bikes {
    /**
     * Vélo actif : le premier dont un capteur associé a émis récemment ; sinon, pendant une
     * sortie, le dernier vélo reconnu par un capteur (un capteur qui s'endort à l'arrêt ne fait
     * pas changer de vélo) ; sinon le vélo par défaut.
     */
    fun active(settings: Settings): Bike? {
        val bikes = settings.bikes
        if (bikes.isEmpty()) return null
        val activeSensors = Hub.activeSensors()
        val bySensor = bikes.firstOrNull { b -> b.sensors.any { it in activeSensors } }
        if (Hub.serviceRunning) {
            if (bySensor != null) {
                if (Hub.rideBikeId != bySensor.id) Hub.log("Vélo de la sortie : ${bySensor.name} (capteur reconnu)")
                Hub.rideBikeId = bySensor.id
                return bySensor
            }
            bikes.firstOrNull { it.id == Hub.rideBikeId }?.let { return it }
        }
        return bySensor ?: default(settings, bikes)
    }

    /**
     * Vélo par défaut : celui choisi dans l'écran Vélos ; sinon le premier vélo sans capteur
     * associé ; sinon le premier de la liste.
     */
    fun default(settings: Settings, bikes: List<Bike> = settings.bikes): Bike? {
        if (bikes.isEmpty()) return null
        return bikes.firstOrNull { it.id == settings.defaultBikeId }
            ?: bikes.firstOrNull { it.sensors.isEmpty() }
            ?: bikes.first()
    }
}
