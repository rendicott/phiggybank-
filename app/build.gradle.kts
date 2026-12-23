plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.bitester.phiggybank"
    compileSdk = 36

    signingConfigs {
        create("release") {
            storeFile = file("../release-key.keystore")
            storePassword = "astronaut123"
            keyAlias = "astronaut-key"
            keyPassword = "astronaut123"
        }
    }

    defaultConfig {
        // Play Console package: net.bytester.phiggybank (code namespace stays com.bitester.phiggybank)
        applicationId = "net.bytester.phiggybank"
        minSdk = 26
        targetSdk = 36
        versionCode = 4
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    // Pin Compose core to 1.8.x for the public Modifier.autofill API (BOM default is 1.7.2)
    implementation("androidx.compose.ui:ui:1.8.2")
    implementation("androidx.compose.foundation:foundation:1.8.2")
    implementation("androidx.navigation:navigation-compose:2.8.3")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3:1.3.1")
}
