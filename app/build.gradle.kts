plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lev.expressive"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lev.expressive"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        // только процессоры телефонов (ARM) — без этого APK в разы тяжелее
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // переводчик прямо на телефоне (Google ML Kit); языки скачиваются один раз
    implementation("com.google.mlkit:translate:17.0.3")
}
