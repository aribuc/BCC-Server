package de.bccfamilie.store

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Installer.cleanup(this)
        setContent { BccTheme { StoreScreen() } }
    }

    override fun onResume() {
        super.onResume()
        Installer.visible = true
        Installer.bump()        // back from Android's installer / settings: read again what is installed
    }

    override fun onPause() {
        Installer.visible = false
        super.onPause()
    }
}
