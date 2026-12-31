plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "de.bcc.fotos"
    compileSdk = 36
    // Fest auf die installierten Build-Tools, damit Gradle nichts in /opt/android-sdk nachinstalliert.
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "de.bccfamilie.fotos"
        minSdk = 29
        targetSdk = 36
        // = "code" der Veröffentlichung auf dem BCC-Server (erste 1, jede weitere +1), sonst stimmt der Update-Vergleich nicht
        versionCode = 44
        versionName = "1.0.43"
    }

    buildTypes {
        release {
            // wie die BCC-App: nur benutzter Code/Ressourcen, optimiert (Compose läuft im Release deutlich flüssiger)
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Nur 64-Bit-ARM: x86 braucht nur Emulatoren, 32-Bit-ARM hat in der Familie niemand (spart 26 MB onnxruntime)
            ndk { abiFilters += listOf("arm64-v8a") }
            // Server baut unsigniert und signiert getrennt; lokal zum Testen: -PlocalTest (Debug-Schlüssel)
            signingConfig = if (project.hasProperty("localTest")) signingConfigs.getByName("debug") else null
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // Die eigenen Decoder (src/main/native) laufen in den Tests direkt auf dem PC mit
    testOptions.unitTests.all { it.systemProperty("java.library.path", "$projectDir/src/main/jniLibs/x86_64") }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.06.01")
    implementation(composeBom)
    // Versionen so gewählt, dass compileSdk 36 reicht (neuere verlangen 37). 1.5-alpha: MotionScheme.expressive, LoadingIndicator, Wavy.
    implementation("androidx.compose.material3:material3:1.5.0-alpha18")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    // installiert die mitgelieferten Baseline-Profile (Compose, Coil …) auch bei APKs außerhalb des Play Stores
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    // QR-Code zum Koppeln dieses Handys (BCC-Schlüssel)
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.squareup.okhttp3:okhttp:5.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("io.coil-kt.coil3:coil-compose:3.5.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.5.0")
    implementation("io.coil-kt.coil3:coil-video:3.5.0")
    implementation("io.coil-kt.coil3:coil-gif:3.5.0")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    // Video bearbeiten (Stufe 3): Kürzen, Drehen, Zuschnitt, Tempo → H.264/AAC
    implementation("androidx.media3:media3-transformer:1.11.1")
    implementation("androidx.media3:media3-effect:1.11.1")
    // KI im Editor (Stufe 4): MI-GAN (Wegradieren) und MODNet (Hintergrund unscharf), Modelle vom eigenen NAS
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.4.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.4.0")
}
