plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The release key lives outside the repo and the cloud: ~/.secrets/navette-android.jks, its
// password in navette-android.pass. Without them, release builds come out unsigned.
val secrets = File(System.getProperty("user.home"), ".secrets")
val releaseKey = File(secrets, "navette-android.jks")
val releasePassword = File(secrets, "navette-android.pass")

android {
    namespace = "local.navette.android"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "local.navette.android"
        minSdk = 34
        targetSdk = 36
        versionCode = 11
        versionName = "0.5.0"
    }
    signingConfigs {
        if (releaseKey.exists() && releasePassword.exists()) {
            create("release") {
                storeFile = releaseKey
                storePassword = releasePassword.readText().trim()
                keyAlias = "navette"
                keyPassword = storePassword
            }
        }
    }
    buildTypes {
        debug {
            // Installs beside the release from ObtainX, never over it.
            applicationIdSuffix = ".debug"
            resValue("string", "app_name", "Navette debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release")
            resValue("string", "app_name", "Navette")
        }
    }
    buildFeatures {
        compose = true
        resValues = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    testImplementation(kotlin("test-junit"))
    testImplementation("org.json:json:20260814")
}
