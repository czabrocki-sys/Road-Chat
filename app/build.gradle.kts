plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI provides a stable signing key through these variables (see .github/workflows/build.yml).
// Without them (a local build) the debug key is used.
val keystorePath: String? = System.getenv("KEYSTORE_PATH")

android {
    namespace = "app.roadchatter"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.roadchatter"
        minSdk = 26
        targetSdk = 34
        // Android only installs an update if versionCode goes up, so CI numbers it by build.
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = "0.4"
    }

    signingConfigs {
        if (keystorePath != null) {
            create("ci") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "roadchatter"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Sideloaded APK: signed with the CI key when present, otherwise the debug key.
            signingConfig = if (keystorePath != null) {
                signingConfigs.getByName("ci")
            } else {
                signingConfigs.getByName("debug")
            }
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
    // Google's Nearby Connections (device-to-device, no server).
    implementation("com.google.android.gms:play-services-nearby:19.3.0")
    // Pure-Java Opus codec (wideband voice at ~24 kbps).
    implementation("io.github.jaredmdobson:concentus:1.0.2")
}
