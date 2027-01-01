package de.bccfamilie.kalender

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

// Same tokens as the BCC app and the websites ("Schmetterling", docs/design.md). Only here fixed values - UI code uses MaterialTheme.colorScheme.
internal val Light = lightColorScheme(
    primary = Color(0xFF6231DD), onPrimary = Color.White, primaryContainer = Color(0xFFE8DFFF), onPrimaryContainer = Color(0xFF220A5E),
    secondary = Color(0xFF5D5474), onSecondary = Color.White, secondaryContainer = Color(0xFFE4D9FF), onSecondaryContainer = Color(0xFF220A5E),
    tertiary = Color(0xFF146C2E), onTertiary = Color.White, tertiaryContainer = Color(0xFFC4EED0), onTertiaryContainer = Color(0xFF072711),
    background = Color(0xFFF8F7FD), onBackground = Color(0xFF22202B), surface = Color(0xFFF8F7FD), onSurface = Color(0xFF22202B),
    surfaceVariant = Color(0xFFE6E3EF), onSurfaceVariant = Color(0xFF484653), outline = Color(0xFF767482), outlineVariant = Color(0xFFBEBBCB),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF4F2FA), surfaceContainer = Color(0xFFF0EEF6),
    surfaceContainerHigh = Color(0xFFE6E3EF), surfaceContainerHighest = Color(0xFFDCD8E8), surfaceBright = Color(0xFFF8F7FD), surfaceDim = Color(0xFFDAD8E4),
    error = Color(0xFFB3261E), onError = Color.White, errorContainer = Color(0xFFF9DEDC), onErrorContainer = Color(0xFF410E0B),
    inverseSurface = Color(0xFF302D3B), inverseOnSurface = Color(0xFFF3F0FA), inversePrimary = Color(0xFFCDBBFF), surfaceTint = Color(0xFF6231DD),
)
internal val Dark = darkColorScheme(
    primary = Color(0xFFCDBBFF), onPrimary = Color(0xFF2B0D77), primaryContainer = Color(0xFF47279F), onPrimaryContainer = Color(0xFFEBE2FF),
    secondary = Color(0xFFCBC2E4), onSecondary = Color(0xFF332B49), secondaryContainer = Color(0xFF43278F), onSecondaryContainer = Color(0xFFEBE2FF),
    tertiary = Color(0xFF6DD58C), onTertiary = Color(0xFF0A3818), tertiaryContainer = Color(0xFF0F5223), onTertiaryContainer = Color(0xFFC4EED0),
    background = Color(0xFF16131E), onBackground = Color(0xFFEAE9EE), surface = Color(0xFF16131E), onSurface = Color(0xFFEAE9EE),
    surfaceVariant = Color(0xFF484555), onSurfaceVariant = Color(0xFFC4C3CB), outline = Color(0xFF9693A2), outlineVariant = Color(0xFF484555),
    surfaceContainerLowest = Color(0xFF0F0C17), surfaceContainerLow = Color(0xFF1B1825), surfaceContainer = Color(0xFF211E2B),
    surfaceContainerHigh = Color(0xFF2D2A39), surfaceContainerHighest = Color(0xFF383545), surfaceBright = Color(0xFF3B3848), surfaceDim = Color(0xFF16131E),
    error = Color(0xFFF2B8B5), onError = Color(0xFF601410), errorContainer = Color(0xFF8C1D18), onErrorContainer = Color(0xFFF9DEDC),
    inverseSurface = Color(0xFFEAE9EE), inverseOnSurface = Color(0xFF302D3B), inversePrimary = Color(0xFF6231DD), surfaceTint = Color(0xFFCDBBFF),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp), small = RoundedCornerShape(12.dp), medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp), extraLarge = RoundedCornerShape(32.dp),
)

/** Fixed BCC violet on every phone, no wallpaper colors (Material You) on purpose. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BccTheme(content: @Composable () -> Unit) {
    val colors = if (ThemeMode.isDark()) Dark else Light
    MaterialExpressiveTheme(colorScheme = colors, motionScheme = MotionScheme.expressive(), shapes = AppShapes, content = content)
}

/** Light / dark / follow the system, chosen in the settings (prefs "theme"). */
object ThemeMode {
    val mode = androidx.compose.runtime.mutableStateOf("system")
    val LABELS = listOf("system" to "Like the system", "light" to "Light", "dark" to "Dark")
    fun load(p: android.content.SharedPreferences) { mode.value = p.getString("theme", "system") ?: "system" }
    fun set(p: android.content.SharedPreferences, v: String) { p.edit().putString("theme", v).apply(); mode.value = v }
    @Composable fun isDark(): Boolean = when (mode.value) { "light" -> false; "dark" -> true; else -> isSystemInDarkTheme() }
}
