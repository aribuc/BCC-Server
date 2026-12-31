package de.bccfamilie.kalender

import android.content.Context
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

fun toast(c: Context, s: String) = Toast.makeText(c, s, Toast.LENGTH_SHORT).show()
fun cap(s: String) = s.replaceFirstChar { it.uppercase() }

/** Text color that is readable on a calendar color. */
fun onColor(c: Color) = if (c.luminance() > 0.5f) Color(0xFF1F1F1F) else Color.White

/** Press feedback like Google's apps: sinks a little and springs back. */
fun Modifier.pressScale(source: InteractionSource, pressed: Float = 0.96f): Modifier = composed {
    val down by source.collectIsPressedAsState()
    val s by animateFloatAsState(if (down) pressed else 1f, spring(dampingRatio = 0.5f, stiffness = 700f), label = "press")
    graphicsLayer { scaleX = s; scaleY = s }
}

@Composable
fun Avatar(name: String, size: Int = 32) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
        Text(name.take(1).uppercase(), color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.SemiBold, fontSize = (size * 0.42).sp)
    }
}

/** One row of a grouped list (Android 16 style): big corners at the ends of a group, small ones between. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Segment(index: Int, count: Int, modifier: Modifier = Modifier, selected: Boolean = false, onClick: (() -> Unit)? = null,
            onLongClick: (() -> Unit)? = null, color: Color = MaterialTheme.colorScheme.surfaceContainer,
            padding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 12.dp), content: @Composable RowScope.() -> Unit) {
    val spec = spring<Dp>(dampingRatio = 0.6f, stiffness = 500f)
    val top by animateDpAsState(if (selected || index == 0) 24.dp else 6.dp, spec, label = "top")
    val bottom by animateDpAsState(if (selected || index == count - 1) 24.dp else 6.dp, spec, label = "bottom")
    val bg by animateColorAsState(if (selected) MaterialTheme.colorScheme.secondaryContainer else color, label = "bg")
    val source = remember { MutableInteractionSource() }
    val click = if (onClick != null) Modifier.combinedClickable(interactionSource = source, indication = LocalIndication.current,
        onLongClick = onLongClick, onClick = onClick) else Modifier
    Row(modifier.fillMaxWidth().pressScale(source, 0.98f).clip(RoundedCornerShape(top, top, bottom, bottom)).background(bg).then(click).padding(padding),
        verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
fun SettingRow(index: Int, count: Int, icon: ImageVector, title: String, sub: String? = null, onClick: (() -> Unit)? = null,
               trailing: @Composable (() -> Unit)? = null) {
    Segment(index, count, onClick = onClick) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            sub?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        trailing?.let { Spacer(Modifier.width(8.dp)); it() }
    }
}

@Composable
fun GroupTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(text) },
        confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(confirm, color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } })
}

/** Text input dialog; onConfirm may throw - its message is shown. */
@Composable
fun TextDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, password: Boolean = false, label: String? = null,
               note: String? = null, onConfirm: suspend (String) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var submit by remember { mutableStateOf(false) }
    LaunchedEffect(submit) {
        if (!submit) return@LaunchedEffect
        busy = true
        try { onConfirm(value.trim()); onDismiss() } catch (e: Exception) { error = e.message ?: "Fehler" }
        busy = false; submit = false
    }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text(title) },
        text = {
            Column {
                note?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 10.dp)) }
                OutlinedTextField(value, { value = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), isError = error != null,
                    shape = RoundedCornerShape(16.dp), label = label?.let { { Text(it) } },
                    visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = if (password) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp)) }
            }
        },
        confirmButton = { TextButton(onClick = { submit = true }, enabled = !busy && value.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Abbrechen") } })
}

/** The 11 Google colors as round dots; the chosen one has a check mark. */
@Composable
fun ColorPicker(selected: Int?, modifier: Modifier = Modifier, onPick: (Int) -> Unit) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for ((name, c) in PALETTE) {
            val col = Color(c)
            Box(Modifier.size(40.dp).clip(CircleShape).background(col).clickable { onPick(c) }
                .then(if (selected == c) Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier),
                contentAlignment = Alignment.Center) {
                if (selected == c) Icon(Icons.Filled.Check, name, tint = onColor(col))
            }
        }
    }
}

@Composable
fun Dot(color: Int, size: Dp = 12.dp) {
    Box(Modifier.size(size).clip(CircleShape).background(Color(color)))
}
