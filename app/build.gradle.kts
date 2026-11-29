plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Numéro de build fourni par GitHub Actions, 1 en local.
val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

android {
    namespace = "io.github.madef.spoor"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.madef.spoor"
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
