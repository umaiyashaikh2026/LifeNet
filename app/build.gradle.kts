plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lifenet.mesh"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.lifenet.mesh"
        minSdk = 24          // Android 7.0+ — required for Nearby Connections reliability
        targetSdk = 34
        versionCode = 1
        versionName = "0.4-design"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // Google Nearby Connections API — wraps Bluetooth/BLE/Wi-Fi Direct
    // discovery+connection so we don't have to manage raw Bluetooth/Wi-Fi
    // Direct APIs directly.
    implementation("com.google.android.gms:play-services-nearby:19.0.0")
}
