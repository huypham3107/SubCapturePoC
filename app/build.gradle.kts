plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.subcapture.poc"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.subcapture.poc"
        minSdk = 24
        targetSdk = 34
        versionCode = 2
        versionName = "0.2-poc"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // PoC: ký bằng debug key để cài sideload được ngay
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
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
