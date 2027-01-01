plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Numéro de build fourni par GitHub Actions, 1 en local.
val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

// Variante « Spoor Nav » (./gradlew assembleDebug -PspoorNav=true) : identifiant d'appli distinct,
// elle s'installe à côté de Spoor sans la remplacer et se met à jour depuis la release « nav ».
val navVariant = (findProperty("spoorNav") as String?) == "true"

android {
    namespace = "io.github.madef.spoor"
    compileSdk = 35

    defaultConfig {
        applicationId = if (navVariant) "io.github.madef.spoor.nav" else "io.github.madef.spoor"
        manifestPlaceholders["appLabel"] = if (navVariant) "Spoor Nav" else "Spoor"
        manifestPlaceholders["stravaScheme"] = if (navVariant) "spoornav" else "spoor"
        minSdk = 31
        targetSdk = 35
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
    }

    // Clé de test commune à tous les builds, pour pouvoir mettre l'appli à jour
    // sans la désinstaller. Ne jamais l'utiliser pour une version publique.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Moteur de cartes hors ligne (fichiers régionaux OpenStreetMap), LGPL.
    implementation("org.mapsforge:mapsforge-map-android:0.25.0")
    testImplementation("junit:junit:4.13.2")
}
