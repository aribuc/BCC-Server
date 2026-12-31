package net.bcc.app

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

// Same as in the Gallerie (de/bcc/fotos/ui/PillBar.kt): change both.

/** Freier Platz am unteren Rand einer Seite (Gestenleiste und, auf den drei Hauptseiten, die schwebende Leiste). Listen laufen darunter durch. */
val LocalBottomSpace = compositionLocalOf { 0.dp }

/** So viel Platz braucht die schwebende Leiste über der Gestenleiste. */
val PILL_SPACE = 88.dp

class PillItem(val label: String, val icon: ImageVector, val selectedIcon: ImageVector)

/** Schwebende Leiste: eine lange Pille über dem Inhalt; die Markierung gleitet zum gewählten Eintrag. [selected] -1 = keiner. */
@Composable
fun PillBar(items: List<PillItem>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.fillMaxWidth().navigationBarsPadding().padding(start = 20.dp, end = 20.dp, bottom = 12.dp), contentAlignment = Alignment.Center) {
        Surface(
            shape = CircleShape,
            color = colors.surfaceContainerHigh,
            shadowElevation = 8.dp,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth().height(64.dp),
        ) {
            Box(Modifier.padding(5.dp)) {
                val at by animateFloatAsState(selected.coerceAtLeast(0).toFloat(), MaterialTheme.motionScheme.defaultSpatialSpec(), label = "pille")
                if (selected >= 0) Box(
                    Modifier.fillMaxHeight().fillMaxWidth(1f / items.size)
                        .graphicsLayer { translationX = at * size.width }
                        .background(colors.secondaryContainer, CircleShape),
                )
                Row(Modifier.fillMaxSize().selectableGroup()) {
                    items.forEachIndexed { i, item ->
                        val on = i == selected
                        val tint = if (on) colors.onSecondaryContainer else colors.onSurfaceVariant
                        Column(
                            Modifier.weight(1f).fillMaxHeight().clip(CircleShape)
                                .selectable(selected = on, role = Role.Tab, onClick = { onSelect(i) })
                                .padding(horizontal = if (items.size > 3) 2.dp else 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(if (on) item.selectedIcon else item.icon, null, tint = tint)
                            Text(item.label, color = tint, style = if (items.size > 3) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
