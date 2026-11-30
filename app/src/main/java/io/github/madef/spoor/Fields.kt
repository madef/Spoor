package io.github.madef.spoor

/** Champs affichables sur l'écran de sortie. */
enum class Field(val label: String, val source: String) {
    POWER("Puissance 3 s (et moyenne)", "capteur de puissance, sinon estimée"),
    SPEED("Vitesse (et moyenne)", "GPS ou capteur de vitesse"),
    CADENCE("Cadence (et moyenne)", "capteur de puissance ou de cadence"),
    HEART("Cardio (et moyenne)", "ceinture cardio"),
    ELEVATION("Dénivelé positif", "GPS"),
    DURATION("Temps en mouvement (et durée totale)", "toujours disponible"),
    DISTANCE("Distance", "GPS"),
    CLOCK("Heure", "toujours disponible"),
    WIND("Vent (sens par rapport à toi, réel et ressenti)", "Open-Meteo, réseau nécessaire"),
    TEMPERATURE("Température extérieure", "capteur du téléphone s'il existe, sinon Open-Meteo");

    /** Vrai si la source du champ a émis récemment (60 s). */
    fun active(): Boolean = when (this) {
        POWER -> Hub.power.activeWithin(60_000) || Hub.powerEst.activeWithin(60_000)
        SPEED -> Hub.speed.activeWithin(60_000) || Hub.gpsSpeed.activeWithin(60_000)
        CADENCE -> Hub.cadence.activeWithin(60_000) || Hub.power.activeWithin(60_000)
        HEART -> Hub.heartRate.activeWithin(60_000)
        ELEVATION, DISTANCE -> Hub.gpsSpeed.activeWithin(60_000)
        DURATION, CLOCK -> true
        WIND -> Wind.speedKmh != null
        TEMPERATURE -> Wind.sensorTemperatureC != null || Wind.temperatureC != null
    }
}

enum class Visibility(val label: String) {
    ALWAYS("Toujours"),
    WHEN_ACTIVE("Si le capteur émet"),
    HIDDEN("Masqué"),
}

data class FieldSetting(val field: Field, val visibility: Visibility)

/** Affichage de la puissance : la tuile peut montrer une estimation quand il n'y a pas de capteur. */
enum class PowerMode(val label: String) {
    HIDDEN("Masquée"),
    ALWAYS_ESTIMATED("Toujours, estimée sans capteur"),
    ALWAYS_SENSOR("Toujours, capteur seulement (— sans capteur)"),
    WHEN_SENSOR("Seulement si le capteur émet"),
}

/** Profil d'écran : tuiles, ordre, visibilité de chacune et mode de la puissance. */
data class Profile(val id: String, val name: String, val fields: List<FieldSetting>, val power: PowerMode)

object ProfileDefaults {
    fun all(current: List<FieldSetting>) = listOf(
        Profile("p1", "Complet", current, PowerMode.ALWAYS_ESTIMATED),
        Profile("p2", "Essentiel", listOf(
            FieldSetting(Field.SPEED, Visibility.ALWAYS),
            FieldSetting(Field.DURATION, Visibility.ALWAYS),
            FieldSetting(Field.DISTANCE, Visibility.ALWAYS),
            FieldSetting(Field.CLOCK, Visibility.ALWAYS),
            FieldSetting(Field.POWER, Visibility.WHEN_ACTIVE),
            FieldSetting(Field.HEART, Visibility.WHEN_ACTIVE),
            FieldSetting(Field.CADENCE, Visibility.HIDDEN),
            FieldSetting(Field.ELEVATION, Visibility.HIDDEN),
            FieldSetting(Field.WIND, Visibility.HIDDEN),
            FieldSetting(Field.TEMPERATURE, Visibility.HIDDEN),
        ), PowerMode.WHEN_SENSOR),
    )
}

object FieldDefaults {
    val list = listOf(
        FieldSetting(Field.POWER, Visibility.WHEN_ACTIVE),
        FieldSetting(Field.SPEED, Visibility.ALWAYS),
        FieldSetting(Field.CADENCE, Visibility.WHEN_ACTIVE),
        FieldSetting(Field.HEART, Visibility.WHEN_ACTIVE),
        FieldSetting(Field.ELEVATION, Visibility.ALWAYS),
        FieldSetting(Field.DURATION, Visibility.ALWAYS),
        FieldSetting(Field.DISTANCE, Visibility.ALWAYS),
        FieldSetting(Field.WIND, Visibility.WHEN_ACTIVE),
        FieldSetting(Field.TEMPERATURE, Visibility.WHEN_ACTIVE),
        FieldSetting(Field.CLOCK, Visibility.HIDDEN),
    )
}

/** Champs à afficher maintenant, dans l'ordre choisi (profil actif). */
fun visibleFields(settings: Settings): List<Field> {
    val p = settings.activeProfile
    return p.fields.filter {
        if (it.field == Field.POWER) when (p.power) {
            PowerMode.HIDDEN -> false
            PowerMode.ALWAYS_ESTIMATED, PowerMode.ALWAYS_SENSOR -> true
            PowerMode.WHEN_SENSOR -> Hub.power.activeWithin(60_000)
        } else when (it.visibility) {
            Visibility.ALWAYS -> true
            Visibility.WHEN_ACTIVE -> it.field.active()
            Visibility.HIDDEN -> false
        }
    }.map { it.field }
}

object Fields {
    fun needsWeather(settings: Settings) = settings.fields.any {
        (it.field == Field.WIND || it.field == Field.TEMPERATURE) && it.visibility != Visibility.HIDDEN
    }
}
