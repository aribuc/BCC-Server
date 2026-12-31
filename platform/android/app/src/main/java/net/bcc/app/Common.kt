@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package net.bcc.app

import android.content.ActivityNotFoundException
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.toShape
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderShared
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import coil.compose.SubcomposeAsyncImage
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.StreamResetException
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

// ------------------------------------------------------------------ theme (Material 3 Expressive, like Google's own apps)
// Fixed BCC colors ("Schmetterling", docs/design.md), the same as the websites and the Gallerie. No wallpaper colors (Material You) on purpose.
internal val BccLight = lightColorScheme(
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
internal val BccDark = darkColorScheme(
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

/** Rounder than the Material defaults: soft corners everywhere (dialogs 32 dp, cards 24 dp). */
private val BccShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp), small = RoundedCornerShape(12.dp), medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp), extraLarge = RoundedCornerShape(32.dp),
)

@Composable
fun BccTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) BccDark else BccLight
    // expressive motion = spring physics: things overshoot a tiny bit and settle, like in Google's apps
    MaterialExpressiveTheme(colorScheme = scheme, motionScheme = MotionScheme.expressive(), shapes = BccShapes, content = content)
}

// ------------------------------------------------------------------ motion helpers
/** Press feedback like Google's apps: the element sinks a little and springs back when released. */
fun Modifier.pressScale(source: InteractionSource, pressed: Float = 0.96f): Modifier = composed {
    val down by source.collectIsPressedAsState()
    val s by animateFloatAsState(if (down) pressed else 1f, spring(dampingRatio = 0.5f, stiffness = 700f), label = "press")
    graphicsLayer { scaleX = s; scaleY = s }
}

/** Pops its content in once (fade + springy scale), e.g. empty states, the login logo, a picture. */
@Composable
fun Appear(modifier: Modifier = Modifier, from: Float = 0.85f, content: @Composable () -> Unit) {
    val state = remember { MutableTransitionState(false).apply { targetState = true } }
    AnimatedVisibility(visibleState = state, modifier = modifier,
        enter = fadeIn(tween(220)) + scaleIn(spring(dampingRatio = 0.6f, stiffness = 380f), initialScale = from), exit = fadeOut()) { content() }
}

/** A little hop (scale) when [on] switches on for the same [key]; none at the first showing and none with animations turned off. */
@Composable
fun rememberHop(key: Any?, on: Boolean): Float {
    val scale = remember(key) { Animatable(1f) }
    val before = remember(key) { booleanArrayOf(on) }
    LaunchedEffect(key, on) {
        val hop = on && !before[0] && currentCoroutineContext()[MotionDurationScale]?.scaleFactor != 0f
        before[0] = on
        if (!hop) return@LaunchedEffect
        scale.animateTo(1.3f, tween(120))
        scale.animateTo(1f, spring(dampingRatio = 0.4f, stiffness = 400f))
    }
    return scale.value
}

/** Google's expressive loading indicator (morphing shapes) instead of a spinner or "Lade ...". */
@Composable
fun Loading(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(vertical = 56.dp), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(64.dp)) }
}

// ------------------------------------------------------------------ grouped, rounded lists (Android 16 style)
/**
 * One row of a grouped list: big round corners at both ends of the group, small ones between rows,
 * 2 dp gaps (set by the list). A selected row morphs into a fully rounded pill.
 */
@Composable
fun Segment(index: Int, count: Int, modifier: Modifier = Modifier, selected: Boolean = false, onClick: (() -> Unit)? = null,
            onLongClick: (() -> Unit)? = null, color: Color = MaterialTheme.colorScheme.surfaceContainer,
            padding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 12.dp), content: @Composable RowScope.() -> Unit) {
    val big = 24.dp
    val small = 6.dp
    val spec = spring<Dp>(dampingRatio = 0.6f, stiffness = 500f)
    val top by animateDpAsState(if (selected || index == 0) big else small, spec, label = "top")
    val bottom by animateDpAsState(if (selected || index == count - 1) big else small, spec, label = "bottom")
    val bg by animateColorAsState(if (selected) MaterialTheme.colorScheme.secondaryContainer else color, label = "bg")
    val source = remember { MutableInteractionSource() }
    val click = if (onClick != null) Modifier.combinedClickable(interactionSource = source, indication = LocalIndication.current,
        onLongClick = onLongClick, onClick = onClick) else Modifier
    Row(modifier.fillMaxWidth().pressScale(source, 0.98f).clip(RoundedCornerShape(top.coerceAtLeast(0.dp), top.coerceAtLeast(0.dp), bottom.coerceAtLeast(0.dp), bottom.coerceAtLeast(0.dp))).background(bg).then(click).padding(padding),
        verticalAlignment = Alignment.CenterVertically, content = content)
}

/** Settings row inside a group: tinted round icon, title, optional text and trailing element. */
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

/** Small heading above a group (Google settings style). */
@Composable
fun GroupTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp), style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary)
}

// ------------------------------------------------------------------ formatting
fun bytes(n: Long): String {
    if (n < 1024) return "$n B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = n / 1024.0
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return String.format(java.util.Locale.GERMANY, "%.1f %s", v, units[i])
}

fun relTime(sec: Long): String {
    val d = System.currentTimeMillis() / 1000 - sec
    return when {
        d < 60 -> "gerade eben"
        d < 3600 -> "vor ${d / 60} Min"
        d < 86400 -> "vor ${d / 3600} Std"
        d < 86400 * 7 -> "vor ${d / 86400} ${if (d / 86400 == 1L) "Tag" else "Tagen"}"
        else -> DateFormat.getDateInstance(DateFormat.MEDIUM, java.util.Locale.GERMANY).format(Date(sec * 1000))
    }
}

fun joinPath(dir: String, name: String) = if (dir.isEmpty()) name else "$dir/$name"
fun parentPath(p: String) = p.substringBeforeLast('/', "")

// ------------------------------------------------------------------ file kinds + icons
enum class Kind { FOLDER, IMAGE, VIDEO, AUDIO, PDF, OFFICE, TABLE, TEXT, ARCHIVE, FILE }

fun kindOf(i: Item): Kind {
    if (i.dir) return Kind.FOLDER
    val m = i.mime ?: ""
    val n = i.name.lowercase()
    return when {
        m.startsWith("image/") || Regex("\\.(heic|heif|hif|avif|tiff?|webp)$").containsMatchIn(n) -> Kind.IMAGE
        m.startsWith("video/") || Regex("\\.(mkv|mts|m2ts|3gp)$").containsMatchIn(n) -> Kind.VIDEO
        m.startsWith("audio/") -> Kind.AUDIO
        m == "application/pdf" -> Kind.PDF
        Regex("\\.(csv|tsv)$").containsMatchIn(n) -> Kind.TABLE
        Regex("\\.(docx?|odt|rtf|xlsx?|ods|pptx?|odp)$").containsMatchIn(n) -> Kind.OFFICE
        m.startsWith("text/") || Regex("\\.(md|json|log|txt|ini|conf|yml|yaml)$").containsMatchIn(n) -> Kind.TEXT
        Regex("zip|tar|rar|7z|gzip").containsMatchIn(m) -> Kind.ARCHIVE
        else -> Kind.FILE
    }
}

private fun kindIcon(k: Kind): Pair<ImageVector, Color?> = when (k) {
    Kind.FOLDER -> Icons.Filled.Folder to null
    Kind.IMAGE -> Icons.Filled.Image to Color(0xFFD93025)
    Kind.VIDEO -> Icons.Filled.Movie to Color(0xFFD93025)
    Kind.AUDIO -> Icons.Filled.AudioFile to Color(0xFFA142F4)
    Kind.PDF -> Icons.Filled.PictureAsPdf to Color(0xFFD93025)
    Kind.OFFICE -> Icons.Filled.Description to Color(0xFF1A73E8)
    Kind.TABLE -> Icons.Filled.TableChart to Color(0xFF188038)
    Kind.TEXT -> Icons.Filled.Description to Color(0xFF1A73E8)
    Kind.ARCHIVE -> Icons.Filled.Archive to null
    Kind.FILE -> Icons.AutoMirrored.Filled.InsertDriveFile to null
}

@Composable
fun KindIcon(item: Item, size: Int = 26, family: Boolean = false) {
    val (icon, tint) = if (family) Icons.Filled.FolderShared to MaterialTheme.colorScheme.primary else kindIcon(kindOf(item))
    Icon(icon, null, Modifier.size(size.dp), tint = tint ?: MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Leading picture of a row: thumbnail for images (small JPEG from the server), icon otherwise. */
@Composable
fun FileThumb(api: NasApi, item: Item, path: String, box: Int = 40) {
    Box(Modifier.size(box.dp).clip(RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
        if (kindOf(item) == Kind.IMAGE || kindOf(item) == Kind.VIDEO) {
            SubcomposeAsyncImage(
                model = api.thumbUrl(path, 128), contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(), error = { KindIcon(item) }, loading = { KindIcon(item) })
        } else KindIcon(item)
    }
}

/** Account picture without a photo, the same as in the Gallerie: a circle with the first letter. */
@Composable
fun Avatar(name: String, size: Int = 32) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
        Text(name.trim().take(1).uppercase().ifEmpty { "?" }, color = MaterialTheme.colorScheme.onPrimary,
            style = if (size >= 40) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge)
    }
}

// ------------------------------------------------------------------ dialogs
@Composable
fun TextDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, password: Boolean = false, note: String? = null,
               onConfirm: suspend (String) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var submit by remember { mutableStateOf(false) }
    LaunchedEffect(submit) {
        if (!submit) return@LaunchedEffect
        busy = true
        try { onConfirm(value.trim()); onDismiss() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { error = errorText(e) }
        busy = false; submit = false
    }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                note?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 10.dp)) }
                OutlinedTextField(value, { value = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), isError = error != null, shape = RoundedCornerShape(16.dp),
                    visualTransformation = if (password) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                    keyboardOptions = if (password) androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password)
                        else androidx.compose.foundation.text.KeyboardOptions.Default,
                    label = if (password) ({ Text("Admin-Passwort") }) else null)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp)) }
            }
        },
        confirmButton = { TextButton(onClick = { submit = true }, enabled = !busy && value.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Abbrechen") } })
}

/** Folder picker for "Verschieben". */
@Composable
fun MoveDialog(api: NasApi, count: Int, exclude: List<String>, onDismiss: () -> Unit, onMove: suspend (String) -> Unit) {
    var dir by remember { mutableStateOf("") }
    var dirs by remember { mutableStateOf<List<Item>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var go by remember { mutableStateOf(false) }
    LaunchedEffect(dir) { dirs = null; dirs = try { api.list(dir).filter { it.dir } } catch (e: Exception) { emptyList() } }
    LaunchedEffect(go) {
        if (!go) return@LaunchedEffect
        busy = true
        try { onMove(dir); onDismiss() } catch (_: Exception) {}
        busy = false; go = false
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("$count ${if (count == 1) "Element" else "Elemente"} verschieben") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (dir.isNotEmpty()) IconButton(onClick = { dir = parentPath(dir) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") }
                    Text(if (dir.isEmpty()) "Meine Dateien" else dir, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    val list = dirs
                    if (list == null) item { Loading() }
                    else if (list.isEmpty()) item { Text("Keine Unterordner.", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    else items(list, key = { it.name }) { d ->
                        val p = joinPath(dir, d.name)
                        val disabled = p in exclude
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(enabled = !disabled) { dir = p }.padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            KindIcon(d, 22, family = p == "Familie")
                            Spacer(Modifier.width(12.dp))
                            Text(d.name, color = if (disabled) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { go = true }, enabled = !busy) { Text("Hierher verschieben") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } })
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(text) },
        confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(confirm, color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } })
}

/** Empty state: icon in a slowly turning "cookie" shape (Material 3 Expressive), pops in. */
@Composable
fun EmptyState(icon: ImageVector, title: String, text: String? = null) {
    val turn = rememberInfiniteTransition(label = "empty")
    val angle by turn.animateFloat(0f, 360f, infiniteRepeatable(tween(30_000, easing = LinearEasing)), label = "angle")
    Appear(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(vertical = 56.dp, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(112.dp).graphicsLayer { rotationZ = angle }.clip(MaterialShapes.Cookie9Sided.toShape())
                .background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(44.dp).graphicsLayer { rotationZ = -angle }, tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Spacer(Modifier.size(8.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            text?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center) }
        }
    }
}

// ------------------------------------------------------------------ actions
private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

/**
 * Something the user started (empty the trash, delete, download ...). It goes on when they leave the page meanwhile: in the
 * page's own scope it stopped half way and showed "rememberCoroutineScope left the composition".
 */
fun action(c: Context, failed: String = "", block: suspend () -> Unit): Job = actionScope.launch {
    try { block() } catch (e: Exception) { toastError(c, e, failed) }
}

/** Shows what went wrong; a cancelled job (page left) is no error. */
fun toastError(c: Context, e: Exception, before: String = "") { if (e !is CancellationException) toast(c.applicationContext, before + errorText(e)) }

const val NO_CONNECTION = "Keine Verbindung zum NAS. Bist du im Heim-WLAN oder ist das VPN an?"

/** Words a person understands instead of "unexpected end of stream" or "Fehler 502". */
fun errorText(e: Exception): String = when {
    e is ApiException && e.code >= 500 && e.message == "Fehler ${e.code}" -> "Der Server ist gerade beschäftigt oder startet neu. Bitte gleich noch einmal versuchen."
    e is ApiException -> e.message ?: "Fehler ${e.code}"
    e is SocketException || e is SocketTimeoutException || e is UnknownHostException || e is SSLException || e is EOFException || e is StreamResetException ||
        e is ConnectionShutdownException || e.message?.startsWith("unexpected end of stream") == true ->
        NO_CONNECTION
    else -> e.message ?: "Fehler"
}

/** Why a page is empty: no connection, or something else the server or the key has to say. */
@Composable
fun ErrorState(error: String?) = if (error == null || error.startsWith("Keine Verbindung zum NAS."))
    EmptyState(Icons.Filled.CloudOff, "Keine Verbindung zum NAS", error?.removePrefix("Keine Verbindung zum NAS. "))
    else EmptyState(Icons.Filled.CloudOff, "Gerade nicht möglich", error)

// ------------------------------------------------------------------ open files in other apps
fun toast(c: Context, text: String) = Toast.makeText(c, text, if (text.length > 40) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

fun openWithApp(c: Context, file: java.io.File, mime: String?) {
    val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", file)
    val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime ?: "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try { c.startActivity(i) } catch (e: ActivityNotFoundException) { toast(c, "Keine App zum Öffnen gefunden – Datei über „Herunterladen“ speichern.") }
}

fun shareFile(c: Context, file: java.io.File, mime: String?) {
    val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", file)
    val i = Intent(Intent.ACTION_SEND).setType(mime ?: "*/*").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    c.startActivity(Intent.createChooser(i, "Teilen"))
}

@Suppress("unused")
private fun near(a: Long, b: Long) = abs(a - b) < 2
