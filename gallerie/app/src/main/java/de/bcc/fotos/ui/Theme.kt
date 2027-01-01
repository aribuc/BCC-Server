package de.bcc.fotos.ui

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

// Fixed BCC colours (docs/design.md, "Schmetterling"): cool white, violet grey at night, violet as the accent.
// Fixed values only here – UI code uses MaterialTheme.colorScheme. Material You (wallpaper colours) is off on purpose.
internal val BccLight = lightColorScheme(
    primary = Color(0xFF6231DD),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE8DFFF),
    onPrimaryContainer = Color(0xFF220A5E),
    secondary = Color(0xFF5D5474),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE4D9FF),
    onSecondaryContainer = Color(0xFF220A5E),
    tertiary = Color(0xFF146C2E),
    background = Color(0xFFF8F7FD),
    onBackground = Color(0xFF22202B),
    surface = Color(0xFFF8F7FD),
    onSurface = Color(0xFF22202B),
    surfaceVariant = Color(0xFFE6E3EF),
    onSurfaceVariant = Color(0xFF484653),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F7FD),
    surfaceContainer = Color(0xFFF0EEF6),
    surfaceContainerHigh = Color(0xFFE6E3EF),
    surfaceContainerHighest = Color(0xFFDCD8E8),
    outline = Color(0xFF767482),
    outlineVariant = Color(0xFFBEBBCB),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    tertiaryContainer = Color(0xFFC4EED0),
    onTertiaryContainer = Color(0xFF072711),
    inverseSurface = Color(0xFF302D3B),
    inverseOnSurface = Color(0xFFF3F0FA),
    inversePrimary = Color(0xFFCDBBFF),
    surfaceTint = Color(0xFF6231DD),
    scrim = Color(0xFF000000),
)

internal val BccDark = darkColorScheme(
    primary = Color(0xFFCDBBFF),
    onPrimary = Color(0xFF2B0D77),
    primaryContainer = Color(0xFF47279F),
    onPrimaryContainer = Color(0xFFEBE2FF),
    secondary = Color(0xFFCBC2E4),
    onSecondary = Color(0xFF332B49),
    secondaryContainer = Color(0xFF43278F),
    onSecondaryContainer = Color(0xFFEBE2FF),
    tertiary = Color(0xFF6DD58C),
    background = Color(0xFF16131E),
    onBackground = Color(0xFFEAE9EE),
    surface = Color(0xFF16131E),
    onSurface = Color(0xFFEAE9EE),
    surfaceVariant = Color(0xFF484555),
    onSurfaceVariant = Color(0xFFC4C3CB),
    surfaceContainerLowest = Color(0xFF0F0C17),
    surfaceContainerLow = Color(0xFF1B1825),
    surfaceContainer = Color(0xFF211E2B),
    surfaceContainerHigh = Color(0xFF2D2A39),
    surfaceContainerHighest = Color(0xFF383545),
    outline = Color(0xFF9693A2),
    outlineVariant = Color(0xFF484555),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFF9DEDC),
    tertiaryContainer = Color(0xFF0F5223),
    onTertiaryContainer = Color(0xFFC4EED0),
    inverseSurface = Color(0xFFEAE9EE),
    inverseOnSurface = Color(0xFF302D3B),
    inversePrimary = Color(0xFF6231DD),
    surfaceTint = Color(0xFFCDBBFF),
    scrim = Color(0xFF000000),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(36.dp),
)

/** Fixed BCC colours (design.md); light/dark follows the system. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BccTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) BccDark else BccLight
    MaterialExpressiveTheme(
        colorScheme = colors,
        motionScheme = MotionScheme.expressive(),
        shapes = AppShapes,
        content = content,
    )
}
