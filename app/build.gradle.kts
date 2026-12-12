plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "local.ptbridge.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "local.ptbridge.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 13
        versionName = "1.4.2"
        // No abiFilters: the app is pure Kotlin with no native libraries,
        // so one universal APK installs on arm64 and 32-bit phones alike.
    }

    // Committed keystore (see README): consistent signature so updates
    // install over the top. It protects nothing sensitive.
    signingConfigs {
        create("ptbridge") {
            storeFile = file("../keystore/ptbridge.p12")
            storePassword = "ptbridge"
            keyAlias = "ptbridge"
            keyPassword = "ptbridge"
            storeType = "PKCS12"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("ptbridge")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("ptbridge")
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

// No third-party runtime dependencies: platform APIs only
// (HttpURLConnection, org.json, java.net.ServerSocket). JUnit and
// the reference org.json are test-only, for settings round-trips.
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
