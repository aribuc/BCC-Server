import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "net.bcc.app"
    compileSdk = 37                // Compose 1.12 / Material 3 Expressive; SDK + build tools 36 are in the builder image

    defaultConfig {
        // registered with Google (developer verification); the old net.bcc.app hands everything over, see Migration.kt
        applicationId = "de.bccfamilie.app"
        minSdk = 29
        // 34: no forced edge-to-edge, the website keeps its own layout
        targetSdk = 34
        versionCode = (System.getenv("BCC_VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("BCC_VERSION_NAME") ?: "1.0"
        // phones only (the VPN library brings native code for every CPU type)
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        create("release") {
            storeFile = System.getenv("BCC_KEYSTORE")?.let { file(it) }
            storePassword = System.getenv("BCC_KEYSTORE_PASSWORD")
            keyAlias = "bcc"
            keyPassword = System.getenv("BCC_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            // shrink: only the code/icons the app really uses end up in the APK
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // signed only when a keystore is given; the server builds unsigned and signs separately (key never reaches the build)
            signingConfig = if (System.getenv("BCC_KEYSTORE") != null) signingConfigs.getByName("release") else null
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    // programs for rooted phones (GPL 2), the app only uses libwg-go
    packaging { jniLibs.excludes += setOf("**/libwg.so", "**/libwg-quick.so") }
    // lint's release check knows Play-Store rules (target SDK deadlines) that don't apply to this family app
    lint { checkReleaseBuilds = false }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    // Material 3 Expressive (Google's current design: spring motion, new shapes, button groups, loading indicator)
    implementation("androidx.compose.material3:material3:1.5.0-rc01")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.core:core-ktx:1.15.0")
    // Start booster: installs the bundled startup profiles even without the Play Store
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    // video/audio streamed from the NAS (same trusted connection)
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.4.1")
    // travel VPN: the official WireGuard tunnel library (same as the WireGuard app) + Google's QR scanner (no camera permission)
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    // QR code shown when pairing a new device (encoder only, no camera)
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}

kotlin {
    compilerOptions { jvmTarget = JvmTarget.JVM_17 }
}
