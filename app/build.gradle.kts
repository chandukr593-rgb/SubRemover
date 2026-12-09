plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.subremover.app"
    compileSdk = 34

    val keystoreFile = file("subremover.jks")
    val hasCustomKeystore = keystoreFile.exists()

    signingConfigs {
        if (hasCustomKeystore) {
            create("custom") {
                storeFile = keystoreFile
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: "subremover123"
                keyAlias = System.getenv("KEY_ALIAS") ?: "subremover"
                keyPassword = System.getenv("KEY_PASSWORD") ?: "subremover123"
            }
        }
    }

    val ciRun = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
    val autoVersionCode = (System.currentTimeMillis() / 60_000L).toInt()

    defaultConfig {
        applicationId = "com.subremover.app"
        minSdk = 26
        targetSdk = 34
        versionCode = autoVersionCode
        versionName = "1.${ciRun ?: 2}"
    }

    buildTypes {
        debug {
            if (hasCustomKeystore) {
                signingConfig = signingConfigs.getByName("custom")
            }
        }
        release {
            isMinifyEnabled = false
            if (hasCustomKeystore) {
                signingConfig = signingConfigs.getByName("custom")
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

    buildFeatures {
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")

    implementation("androidx.media3:media3-transformer:1.4.1")
    implementation("androidx.media3:media3-effect:1.4.1")
    implementation("androidx.media3:media3-common:1.4.1")

    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1")
}