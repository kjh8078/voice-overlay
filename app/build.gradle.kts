plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.kjh8078.voiceoverlay"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.kjh8078.voiceoverlay"
        // minSdk 26 (Android 8.0) guarantees TYPE_APPLICATION_OVERLAY and NotificationChannel support.
        minSdk = 26
        targetSdk = 35
        versionCode = 9
        versionName = "0.4.1-icon-unify"

        // Do NOT hardcode API keys or secrets in buildConfigField or gradle.properties.
        // Users enter endpoint URL and API key at runtime in MainActivity settings.
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    // No AndroidX: framework APIs only (manual-build crash fix 2026-12-27)
}
