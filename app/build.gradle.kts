plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "de.onur.aquarea"
    compileSdk = 36

    defaultConfig {
        applicationId = "de.onur.aquarea.widget"
        minSdk = 26
        targetSdk = 36
        // Jede GitHub-Version bekommt eine eigene, steigende Versionsnummer. Sonst halten manche
        // Launcher (z.B. HyperOS) alte Widget-Daten im Cache und blenden das Widget aus.
        val build = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionCode = build
        versionName = "1.$build"
    }

    // Zwei Varianten derselben App:
    // - full: per Sideload (GitHub-APK), im Auto alle Funktionen inkl. Sollwerte
    // - play: für den Play Store, eigene feste Paket-ID aus der Play Console. Auf Onurs Wunsch
    //   ebenfalls mit allen Funktionen im Auto (Risiko: Google kann die Auto-Freigabe ablehnen,
    //   dann CAR_FULL_CONTROL hier auf false setzen).
    flavorDimensions += "dist"
    productFlavors {
        create("full") {
            dimension = "dist"
            buildConfigField("boolean", "CAR_FULL_CONTROL", "true")
            buildConfigField("boolean", "STRICT_CAR_HOSTS", "false")
        }
        create("play") {
            dimension = "dist"
            applicationId = "com.lwp.meineapp"
            // Play-Versionsnummer = 1000 + GitHub-Lauf: steigt mit jedem Build und liegt sicher über
            // allen bisherigen Uploads (die erste Play-Version war 31).
            versionCode = 1000 + (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1)
            buildConfigField("boolean", "CAR_FULL_CONTROL", "true")
            buildConfigField("boolean", "STRICT_CAR_HOSTS", "true")
        }
    }
    buildFeatures { buildConfig = true }

    // Fester Schlüssel aus den Repo-Secrets: dann lässt sich jede neue Version einfach drüberinstallieren.
    // Ohne Secrets (z.B. lokal) wird mit dem Debug-Schlüssel signiert.
    val keystoreFile = System.getenv("SIGNING_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (keystoreFile != null) {
            create("fixed") {
                storeFile = keystoreFile
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = "lwp"
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("fixed") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/**", "META-INF/LICENSE*", "META-INF/NOTICE*") }
}

dependencies {
    implementation(project(":api"))
    // Android Auto (Car App Library)
    implementation("androidx.car.app:app:1.4.0")
    implementation("androidx.core:core:1.13.1")
}
