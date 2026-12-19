plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.roadchatter"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.roadchatter"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Signed with the debug key so the APK installs directly (sideloading).
            // Use a real keystore if you ever publish to the Play Store.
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
    // The only dependency: Google's Nearby Connections (device-to-device, no server).
    implementation("com.google.android.gms:play-services-nearby:19.3.0")
    // Pure-Java Opus codec (wideband voice at ~24 kbps).
    implementation("io.github.jaredmdobson:concentus:1.0.2")
}
