plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "de.bcc.fotos"
    compileSdk = 36
    // Fixed to the installed build tools, so that Gradle does not install anything into /opt/android-sdk.
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "de.bccfamilie.fotos"
        minSdk = 29
        targetSdk = 36
        // = "code" of the release on the BCC server (the first is 1, every further one +1), otherwise comparing for updates goes wrong
        versionCode = 44
        versionName = "1.0.43"
    }

    buildTypes {
        release {
            // like the BCC app: only code/resources in use, optimised (Compose runs much more smoothly in the release build)
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Only 64-bit ARM: only emulators need x86, and nobody in the family has 32-bit ARM (saves 26 MB of onnxruntime)
            ndk { abiFilters += listOf("arm64-v8a") }
            // The server builds unsigned and signs separately; for testing locally: -PlocalTest (debug key)
            signingConfig = if (project.hasProperty("localTest")) signingConfigs.getByName("debug") else null
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // Our own decoders (src/main/native) run directly on the PC in the tests
    testOptions.unitTests.all { it.systemProperty("java.library.path", "$projectDir/src/main/jniLibs/x86_64") }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.06.01")
    implementation(composeBom)
    // Versions chosen so that compileSdk 36 is enough (newer ones demand 37). 1.5-alpha: MotionScheme.expressive, LoadingIndicator, Wavy.
    implementation("androidx.compose.material3:material3:1.5.0-alpha18")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    // installs the bundled baseline profiles (Compose, Coil …) even for APKs from outside the Play Store
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    // QR code for pairing this phone (BCC key)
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
    // Video editing (stage 3): trimming, turning, cropping, speed → H.264/AAC
    implementation("androidx.media3:media3-transformer:1.11.1")
    implementation("androidx.media3:media3-effect:1.11.1")
    // AI in the editor (stage 4): MI-GAN (erasing) and MODNet (blurred background), models from the own NAS
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.4.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.4.0")
}
