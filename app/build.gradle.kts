plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "pe.oximetro.pc60"
    compileSdk = 34

    defaultConfig {
        applicationId = "pe.oximetro.pc60"
        minSdk = 23
        targetSdk = 34
        versionCode = 6
        versionName = "1.5"
    }

    // Firma fija: así cada versión nueva se instala encima de la anterior
    signingConfigs {
        create("fija") {
            storeFile = file("oximetro.keystore")
            storePassword = "android"
            keyAlias = "oximetro"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("fija")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fija")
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

// Sin dependencias extra: solo el SDK de Android y Kotlin.
