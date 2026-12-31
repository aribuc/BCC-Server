plugins {
    // AGP 9: Kotlin is built in (no separate kotlin-android plugin); the Compose compiler matches AGP's Kotlin (2.2.10)
    id("com.android.application") version "9.5.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}
