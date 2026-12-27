package io.github.madef.spoor

/**
 * Le sport d'une sortie. Spoor n'enregistre que du vélo, mais reprend toutes les activités de
 * Strava et tous les tours réalisés de Komoot : la liste des sorties se filtre par sport, et
 * chaque sortie porte l'icône du sien.
 */
enum class Sport(val label: String, val icon: String) {
    BIKE("Vélo", "🚲"),
    RUN("Course à pied", "🏃"),
    WALK("Marche", "🚶"),
    HIKE("Randonnée", "🥾"),
    SWIM("Natation", "🏊"),
    SNOW("Ski et neige", "⛷️"),
    WATER("Sports d'eau", "🚣"),
    GYM("Renforcement", "🏋️"),
    OTHER("Autre", "🏅");

    /** À pied : l'allure (min/km) parle plus que la vitesse. */
    val onFoot: Boolean get() = this == RUN || this == WALK || this == HIKE

    companion object {
        fun of(name: String?): Sport = entries.firstOrNull { it.name == name } ?: BIKE

        /** Type d'activité Strava (`sport_type`, sinon `type`). */
        fun fromStrava(type: String): Sport = when {
            type.contains("Ride") || type == "Velomobile" || type == "Handcycle" -> BIKE
            type.contains("Run") -> RUN
            type == "Walk" -> WALK
            type == "Hike" -> HIKE
            type == "Swim" -> SWIM
            type.contains("Ski") || type == "Snowboard" || type == "Snowshoe" || type == "IceSkate" -> SNOW
            type in setOf("Rowing", "VirtualRow", "Kayaking", "Canoeing", "StandUpPaddling", "Surfing", "Kitesurf", "Windsurf", "Sail") -> WATER
            type in setOf("WeightTraining", "Workout", "Crossfit", "Yoga", "Pilates", "HighIntensityIntervalTraining", "Elliptical", "StairStepper") -> GYM
            else -> OTHER
        }

        /** Sport d'un tour Komoot (`touringbicycle`, `hike`, `jogging`…). */
        fun fromKomoot(sport: String): Sport = when {
            Komoot.isBike(sport) -> BIKE
            sport == "jogging" || sport.contains("run") -> RUN
            sport == "hike" || sport == "mountaineering" || sport.contains("hik") -> HIKE
            sport.contains("walk") -> WALK
            sport.contains("ski") || sport.contains("snow") || sport.contains("sled") -> SNOW
            sport.contains("swim") -> SWIM
            sport.contains("kayak") || sport.contains("canoe") || sport.contains("row") || sport.contains("paddle") -> WATER
            else -> OTHER
        }
    }
}
