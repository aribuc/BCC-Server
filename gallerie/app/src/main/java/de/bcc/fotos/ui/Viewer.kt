package de.bcc.fotos.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.launch
import android.app.Activity
import android.content.Intent
import android.content.Context
import android.util.Log
import android.view.LayoutInflater
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.runtime.produceState
import androidx.core.net.toUri
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Slideshow
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.outlined.Wallpaper
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import de.bcc.fotos.data.ratio
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.ui.PlayerView
import de.bcc.fotos.avi.AviFormatException
import de.bcc.fotos.avi.videoPlayer
import de.bcc.fotos.App
import de.bcc.fotos.R
import de.bcc.fotos.ThumbKeys
import de.bcc.fotos.data.Photo
import de.bcc.fotos.e2e.PhotoData
import java.io.EOFException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.withContext
import androidx.compose.animation.SplineBasedFloatDecayAnimationSpec
import androidx.compose.animation.core.animateDecay
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange

private val FULL_DATE = DateTimeFormatter.ofPattern("EEEE, d. MMMM yyyy, HH:mm", Locale.GERMAN)
private const val SLIDE_MS = 4000L

/**
 * Vollbild wie in Google Fotos: oben Zurück, Datum, Stern und ⋮; unten Teilen, Bearbeiten (andere App),
 * Details und Löschen. Nach oben wischen = Details, nach unten wischen = schließen. Tippen blendet alles aus.
 */
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewerScreen(
    photos: List<Photo>,
    start: Int,
    thumbUrl: (Long, Int) -> String,
    fileUrl: (Long) -> String,
    actions: PhotoActions,
    onBack: () -> Unit,
    archiveMode: Boolean = false,
    placeOf: (Photo) -> de.bcc.fotos.data.Place? = { null },
    /** Town for a place that only the file on the phone knows (not called on the main thread). */
    placeAt: (Double, Double) -> de.bcc.fotos.data.Place? = { _, _ -> null },
    /** Ich (für „Geteilt von …“ in geteilten Alben). */
    me: String? = null,
    /** The pictures lie in the trash: bring back or delete for good, nothing else. */
    trash: TrashActions? = null,
    /** Only look: no buttons at all besides "back" (camera on the lock screen). */
    only: Boolean = false,
    /** Go to this photo as soon as it is in the list, then [onRevealed]. */
    reveal: Photo? = null,
    onRevealed: () -> Unit = {},
) {
    if (photos.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val pager = rememberPagerState(initialPage = start.coerceIn(0, photos.lastIndex)) { photos.size }
    var chrome by remember { mutableStateOf(true) }
    var zoomed by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }
    var infoEdit by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var slideshow by remember { mutableStateOf(false) }
    // Beim Runterwischen wird der schwarze Hintergrund durchsichtig (man sieht schon das Raster).
    var dim by remember { mutableFloatStateOf(0f) }
    val current = photos.getOrNull(pager.currentPage.coerceIn(0, photos.lastIndex))
    // The list changes while it is open (a photo turns out to be on the NAS too, others come in): stay with the same picture.
    var seen by remember { mutableStateOf<Photo?>(null) }
    LaunchedEffect(photos) {
        val was = seen ?: return@LaunchedEffect
        if (photos.any { it.key == was.key }) return@LaunchedEffect      // the pager follows the key by itself
        val file = was.onPhone?.id ?: return@LaunchedEffect
        val i = photos.indexOfFirst { it.onPhone?.id == file }
        if (i >= 0 && i != pager.currentPage) pager.scrollToPage(i)
    }
    LaunchedEffect(pager.settledPage, photos) { seen = photos.getOrNull(pager.settledPage) }
    LaunchedEffect(photos, reveal) {
        val p = reveal ?: return@LaunchedEffect
        val i = photos.indexOfFirst { it.key == p.key || p.onPhone != null && it.onPhone?.id == p.onPhone?.id }
        if (i >= 0) { pager.animateScrollToPage(i); onRevealed() }
    }
    // Foto, dessen Original schon hier liegt – erst daraus lässt sich lesen, ob es ein Bewegungsfoto ist.
    var original by remember { mutableStateOf<String?>(null) }
    val motion = rememberMotion(current?.takeIf { it.nas == null || it.key == original })
    /** Laufendes Video der sichtbaren Seite. */
    var video by remember { mutableStateOf<VideoState?>(null) }
    var moving by remember(current?.key) { mutableStateOf(false) }
    val inShared = current?.nas != null && !de.bcc.fotos.data.photoTools(current.nas)
    /** Handed over by another app, not from the phone's own library. */
    val foreign = current?.local?.link != null

    // Diashow: alle 4 s weiter, am Ende stoppen. Bildschirm bleibt so lange an.
    val view = LocalView.current
    val awake = slideshow || video?.playing == true
    DisposableEffect(awake) {
        view.keepScreenOn = awake
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(slideshow, pager.currentPage) {
        if (!slideshow) return@LaunchedEffect
        delay(SLIDE_MS)
        if (pager.currentPage < photos.lastIndex) pager.animateScrollToPage(pager.currentPage + 1) else slideshow = false
    }
    // Uhr und Akku hell: hier ist der Hintergrund immer dunkel
    DisposableEffect(view) {
        val bars = (view.context as? android.app.Activity)?.window?.let { androidx.core.view.WindowCompat.getInsetsController(it, view) }
        val before = bars?.isAppearanceLightStatusBars
        bars?.isAppearanceLightStatusBars = false
        onDispose { if (before != null) bars.isAppearanceLightStatusBars = before }
    }
    val showChrome = chrome && !slideshow
    /** The usual buttons: not in the trash and not when it is only for looking. */
    val tools = trash == null && !only
    // Beim Abspielen verschwindet die Bedienung von selbst; danach (oder beim Weiterwischen) ist sie wieder da.
    val busy = video?.let { it.playing && it.drag == null } == true
    LaunchedEffect(busy, chrome, video?.speed) { if (busy && chrome) { delay(3000); chrome = false } }
    LaunchedEffect(video == null) { if (video == null) chrome = true }
    // Das sichtbare Foto trägt beim Schließen die Flugbahn zurück zu seiner Kachel
    val flight = LocalFlight.current
    LaunchedEffect(current?.key) { flight.key = current?.key }
    PreloadNeighbours(photos, pager, thumbUrl)
    val onTap = { if (slideshow) slideshow = false else chrome = !chrome }

    // Hintergrund im dunklen Ton des Fotos, weicher Übergang beim Blättern
    val appC = androidx.compose.ui.platform.LocalContext.current.applicationContext as de.bcc.fotos.App
    val learnedVer by appC.colors.version.collectAsState()       // neu gelernte Farbe → neu zeichnen
    val bg by androidx.compose.animation.animateColorAsState(
        viewerBackground(current?.let { it.nas?.color ?: appC.colors.get(it.key).also { learnedVer } }), androidx.compose.animation.core.tween(400), label = "viewer-bg",
    )
    Box(Modifier.fillMaxSize().background(bg.copy(alpha = 1f - dim))) {
        // Nachbarn schon mit der 1024er-Vorschau bereithalten: beim Wischen ist das nächste Foto sofort da
        HorizontalPager(pager, userScrollEnabled = !zoomed, beyondViewportPageCount = 1, key = { photos[it].key }) { page ->
            val photo = photos[page]
            if (photo.video) {
                VideoPage(photo, thumbUrl, fileUrl, active = page == pager.currentPage, chrome = showChrome, onTap = onTap) { video = it }
            } else {
                ZoomImage(
                    photo, thumbUrl,
                    // Nur das sichtbare Foto fliegt zurück ins Raster (sonst fliegen die Nachbarn mit).
                    shared = page == pager.currentPage,
                    active = page == pager.settledPage,
                    // Ist das sichtbare Foto scharf, holt das Nachbarfoto seine scharfe Fassung: beim Wischen ist sie schon da.
                    near = page != pager.settledPage && original != null && original == photos.getOrNull(pager.settledPage)?.key,
                    onOriginal = { original = photo.key },
                    onZoom = { zoomed = it }, onTap = onTap, onSwipeUp = { if (!only) info = true },
                    onDrag = { dim = it },
                    onSwipeDown = onBack,
                )
            }
        }
        if (moving && motion != null) MotionPlayer(motion) { moving = false }
        AnimatedVisibility(showChrome && dim == 0f, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopCenter)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.55f), Color.Transparent)))
                    .statusBarsPadding()
                    .padding(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = Color.White) }
                Column(Modifier.weight(1f)) {
                    Text(
                        current?.let { if (undated(it)) it.name else dayLabel(it.day()) }.orEmpty(), color = Color.White,
                        style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    if (trash != null && current != null) Text(trash.state(current), color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodySmall)
                }
                if (motion != null) IconButton(onClick = { moving = !moving }) {
                    Icon(Icons.Filled.PlayCircle, stringResource(R.string.motion_play), tint = Color.White)
                }
                val nas = current?.nas
                if (nas != null && tools) {
                    val fav = nas.favorite
                    // Favorisieren: Stern hüpft kurz (nur beim Einschalten)
                    val hop = rememberHop(current.key, fav)
                    IconButton(onClick = { actions.favorite(listOf(current), !fav) }) {
                        Icon(
                            if (fav) Icons.Filled.Star else Icons.Outlined.StarBorder,
                            stringResource(if (fav) R.string.remove_favorite else R.string.add_favorite),
                            tint = Color.White,
                            modifier = Modifier.graphicsLayer { scaleX = hop; scaleY = hop },
                        )
                    }
                }
                if (tools) Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.more), tint = Color.White) }
                    DropdownMenu(menu, { menu = false }, shape = MaterialTheme.shapes.large) {
                        if (current != null && nas != null && !inShared) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.add_to_album)) },
                                leadingIcon = { Icon(Icons.Outlined.LibraryAdd, null) },
                                onClick = { menu = false; actions.addToAlbum(listOf(current)) {} },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(if (archiveMode) R.string.unarchive else R.string.archive)) },
                                leadingIcon = { Icon(if (archiveMode) Icons.Outlined.Unarchive else Icons.Outlined.Archive, null) },
                                onClick = { menu = false; actions.archive(listOf(current), !archiveMode) },
                            )
                        }
                        val revert = actions.revert
                        if (current != null && !inShared && current.nas?.canRevert == true && revert != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.revert_edit)) },
                                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Undo, null) },
                                onClick = { menu = false; revert(current) },
                            )
                        }
                        val copyEdit = actions.copyEdit
                        if (current != null && !inShared && !current.video && current.nas?.edit != null && copyEdit != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.copy_edit)) },
                                leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                                onClick = { menu = false; copyEdit(current) },
                            )
                        }
                        val external = actions.editExternal
                        if (current != null && !inShared && !current.video && external != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.edit_other_app)) },
                                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null) },
                                onClick = { menu = false; external(current) },
                            )
                        }
                        val wallpaper = actions.wallpaper
                        if (current != null && !inShared && !current.video && wallpaper != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.wallpaper)) },
                                leadingIcon = { Icon(Icons.Outlined.Wallpaper, null) },
                                onClick = { menu = false; wallpaper(current) },
                            )
                        }
                        val folder = actions.moveFolder
                        if (current?.onPhone != null && !foreign && folder != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.move_folder)) },
                                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.DriveFileMove, null) },
                                onClick = { menu = false; folder(listOf(current)) {} },
                            )
                        }
                        if (photos.size > 1) DropdownMenuItem(
                            text = { Text(stringResource(R.string.slideshow)) },
                            leadingIcon = { Icon(Icons.Outlined.Slideshow, null) },
                            onClick = { menu = false; slideshow = true },
                        )
                        if (current != null && foreign) DropdownMenuItem(
                            text = { Text(stringResource(R.string.save_to_device)) },
                            leadingIcon = { Icon(Icons.Outlined.Download, null) },
                            onClick = { menu = false; actions.saveToDevice(current) },
                        )
                        if (current != null && nas != null && current.onPhone == null && !inShared) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.save_to_device)) },
                                leadingIcon = { Icon(Icons.Outlined.Download, null) },
                                onClick = { menu = false; actions.saveToDevice(current) },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.move_to_phone)) },
                                leadingIcon = { Icon(Icons.Outlined.PhoneAndroid, null) },
                                onClick = { menu = false; actions.moveToDevice(listOf(current)) {} },
                            )
                        }
                    }
                }
            }
        }
        AnimatedVisibility(showChrome && dim == 0f, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.BottomCenter)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))))
                    .navigationBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                video?.let { VideoBar(it) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                if (current != null && trash != null) {
                    BarButton(Modifier.weight(1f), Icons.Outlined.Restore, stringResource(R.string.restore), !trash.busy) { trash.restore(current) }
                    BarButton(Modifier.weight(1f), Icons.Outlined.Info, stringResource(R.string.info)) { info = true }
                    BarButton(Modifier.weight(1f), Icons.Outlined.DeleteForever, stringResource(R.string.delete_forever), !trash.busy) { trash.purge(current) }
                } else if (current != null && tools) {
                    BarButton(Modifier.weight(1f), Icons.Outlined.Share, stringResource(R.string.share)) { actions.share(listOf(current)) }
                    // Fotos im geteilten Album: herausnehmen geht über die Auswahl im Album, nicht hier
                    if (!inShared) BarButton(Modifier.weight(1f), Icons.Outlined.Edit, stringResource(R.string.edit)) { actions.edit(current) }
                    BarButton(Modifier.weight(1f), Icons.Outlined.Info, stringResource(R.string.info)) { info = true }
                    if (!inShared && !foreign) BarButton(Modifier.weight(1f), Icons.Outlined.Delete, stringResource(R.string.delete)) { actions.delete(listOf(current)) {} }
                }
                }
            }
        }
    }

    if (info && current != null) {
        ModalBottomSheet(onDismissRequest = { info = false }) {
            InfoSheet(
                current, placeOf(current), placeAt, me, storage = trash?.state?.invoke(current),
                onEdit = actions.editInfo?.takeIf { trash == null && !inShared && current.nas != null }?.let { { infoEdit = true } },
            )
        }
    }
    if (infoEdit && current != null) {
        InfoEditDialog(current, onDismiss = { infoEdit = false }) { t, pl, de -> actions.editInfo?.invoke(current, t, pl, de) }
    }
}

/** Handed over by another app and without any date: better none than 1 January 1970. */
private fun undated(p: Photo) = p.time <= 0 && p.local?.link != null

/** What can be done with a picture in the trash. */
class TrashActions(
    /** "noch 30 Tage · Handy und NAS" */
    val state: @Composable (Photo) -> String,
    /** Something is being restored or deleted right now. */
    val busy: Boolean,
    val restore: (Photo) -> Unit,
    val purge: (Photo) -> Unit,
)

/** Room for the row of buttons at the bottom; messages appear above it. */
val VIEWER_BAR = 80.dp

/** Knopf der unteren Leiste: Symbol mit kleiner Beschriftung darunter. */
@Composable
private fun BarButton(modifier: Modifier, icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    // Symbol und Wort sind zusammen ein Knopf
    val tint = if (enabled) Color.White else Color.White.copy(alpha = 0.4f)
    Column(
        modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, tint = tint)
        FitText(label, MaterialTheme.typography.labelSmall, color = tint, calm = true)
    }
}

/** Where the picture lies in the page before any zoom (like Modifier.aspectRatio; 0 = not known yet, fills the page). */
internal fun picture(page: IntSize, ratio: Float): Rect {
    val w = if (ratio > 0f) minOf(page.width.toFloat(), page.height * ratio) else page.width.toFloat()
    val h = if (ratio > 0f) w / ratio else page.height.toFloat()
    return Rect(Offset((page.width - w) / 2, (page.height - h) / 2), Size(w, h))
}

/**
 * Bild mit Zoom (zwei Finger, Doppeltippen). Ohne Zoom: senkrechtes Wischen nach oben öffnet die Details,
 * nach unten schließt; waagerechtes Wischen bleibt beim Pager (blättern).
 */
@Composable
private fun ZoomImage(
    photo: Photo,
    thumbUrl: (Long, Int) -> String,
    shared: Boolean,
    /** Die Seite, auf der das Wischen zur Ruhe kam. */
    active: Boolean,
    /** Nachbarseite, die schon vorladen darf. */
    near: Boolean,
    onOriginal: () -> Unit,
    onZoom: (Boolean) -> Unit,
    onTap: () -> Unit,
    onSwipeUp: () -> Unit,
    onDrag: (Float) -> Unit,
    onSwipeDown: () -> Unit,
) {
    var view by remember { mutableStateOf(ZoomView()) }
    // Bild-Rahmen = echtes Seitenverhältnis → beim Öffnen/Schließen verwandelt sich der Rahmen sauber ins Quadrat des Rasters.
    var ratio by remember(photo.key) { mutableFloatStateOf(photo.ratio ?: 0f) }
    val scope = rememberCoroutineScope()
    val glide = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    val roll = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }      // Ausrollen nach dem Anschieben
    var drag by remember { mutableFloatStateOf(0f) }
    val slop = LocalViewConfiguration.current.touchSlop
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(photo.key) {
                detectTapGestures(
                    onTap = { onTap() },
                    // Weich dorthin, wo getippt wurde, und wieder zurück
                    onDoubleTap = { p ->
                        val from = view
                        val to = if (from.s > 1f) ZoomView() else picture(size, ratio).let { ZoomView().zoomAt(2.5f, p.x - it.left, p.y - it.top, it.width, it.height) }
                        glide[0]?.cancel()
                        glide[0] = scope.launch {
                            animate(0f, 1f, animationSpec = spring(stiffness = Spring.StiffnessMediumLow)) { t, _ -> view = from.towards(to, t) }
                        }
                        onZoom(to.s > 1f)
                    },
                )
            }
            .pointerInput(photo.key) {
                val dismiss = 120.dp.toPx()
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    roll[0]?.cancel()
                    val speed = VelocityTracker()
                    var total = Offset.Zero
                    var vertical = false
                    var transform = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2 || view.s > 1f) {
                            // Zoomen bzw. im gezoomten Bild verschieben.
                            transform = true
                            if (pressed.size == 1) speed.addPointerInputChange(pressed[0]) else speed.resetTracking()
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            if (zoom != 1f || pan != Offset.Zero) {
                                glide[0]?.cancel()
                                val box = picture(size, ratio)
                                val at = event.calculateCentroid(useCurrent = false)
                                view = view.zoomAt(zoom, at.x - box.left, at.y - box.top, box.width, box.height).pan(pan.x, pan.y, box.width, box.height)
                                onZoom(view.s > 1f)
                            }
                            event.changes.forEach { if (it.positionChange() != Offset.Zero) it.consume() }
                            continue
                        }
                        if (transform) continue
                        val pan = event.calculatePan()
                        total += pan
                        if (!vertical && abs(total.y) > slop && abs(total.y) > abs(total.x) * 1.5f) vertical = true
                        if (!vertical && abs(total.x) > slop) break // gehört dem Pager
                        if (vertical) {
                            drag = total.y.coerceAtLeast(0f)
                            onDrag((drag / size.height * 2.5f).coerceIn(0f, 1f))
                            event.changes.forEach { it.consume() }
                        }
                    }
                    if (transform && view.s > 1f) {
                        val v = speed.calculateVelocity()
                        val len = kotlin.math.hypot(v.x, v.y)
                        val box = picture(size, ratio)
                        var last = 0f
                        if (len > 0f) roll[0] = scope.launch {
                            animateDecay(0f, len, SplineBasedFloatDecayAnimationSpec(this@pointerInput)) { way, _ ->
                                view = view.pan(v.x / len * (way - last), v.y / len * (way - last), box.width, box.height)
                                last = way
                            }
                        }
                    }
                    if (vertical && total.y > dismiss) {
                        // Position behalten: das Foto fliegt von hier zurück ins Raster.
                        onSwipeDown()
                    } else {
                        if (vertical && total.y < -dismiss / 2) onSwipeUp()
                        drag = 0f
                        onDrag(0f)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val frame = Modifier
            .graphicsLayer {
                // ZoomView rechnet von der Ecke des Bildes aus, die Ebene von seiner Mitte
                scaleX = view.s * (1f - (drag / size.height).coerceIn(0f, 0.3f))
                scaleY = scaleX
                translationX = view.x + size.width * (view.s - 1f) / 2
                translationY = view.y + size.height * (view.s - 1f) / 2 + drag
            }
            .then(if (shared) Modifier.sharedPhoto(photo.key) else Modifier)
            .then(if (ratio > 0f) Modifier.aspectRatio(ratio) else Modifier.fillMaxSize())
        val context = LocalContext.current
        // Stufen: 256 aus dem Raster (sofort) → 1024 → Original, für den Bildschirm passend entpackt. 1024 Punkte sind auf
        // heutigen Handys sichtbar unscharf: das Foto, bei dem man stehen bleibt, wird deshalb immer aus dem Original gezeigt.
        val zoomed by remember { derivedStateOf { view.s > 1.01f } }
        var twin by remember(photo.key, photo.twin) { mutableStateOf(photo.twin != null) }
        val shot = if (twin || photo.twin == null) photo else photo.copy(twin = null)
        var full by remember(photo.key) { mutableStateOf(false) }
        var shown by remember(photo.key) { mutableStateOf(false) }
        LaunchedEffect(photo.key, active, near, zoomed, twin) {
            when (val w = originalWanted(shot, active, near, zoomed, metered = { metered(context) })) {
                null -> {}
                else -> { delay(w); full = true }
            }
        }
        // Liegt die Datei auf dem Handy, ist die erste Stufe schon die scharfe
        LaunchedEffect(photo.key, active, twin) { if (active && shot.nas != null && shot.onPhone != null) onOriginal() }
        val scaling = if (ratio > 0f) ContentScale.Crop else ContentScale.Fit
        val size = { sz: androidx.compose.ui.geometry.Size -> if (sz.width > 0f && sz.height > 0f) ratio = sz.width / sz.height }
        var missing by remember(photo.key, twin) { mutableStateOf(false) }
        if (missing && !shown) NoPreview(photo, Color.White, if (photo.nas == null) stringResource(R.string.picture_broken) else null)
        Box(frame) {
            if (!shown) Thumb(photo, 1024, thumbUrl, Modifier.fillMaxSize(), contentScale = scaling, onSize = size, onTwinGone = { twin = false }, onMissing = { missing = it })
            if (full) FullPicture(shot, thumbUrl, false, Modifier.fillMaxSize(), scaling, active || near) { size(it); shown = true }
            if (shown && active) LaunchedEffect(photo.key) { onOriginal() }
            // Beim Zoomen noch einmal feiner entpackt (liegt dann schon auf dem Handy)
            if (zoomed && (shown || shot.onPhone != null)) FullPicture(shot, thumbUrl, true, Modifier.fillMaxSize(), scaling, active) { }
        }
    }
}

/**
 * So viele ms bleibt ein Foto stehen, bevor sein Original geholt wird; null = gar nicht. Beim schnellen Blättern wird so
 * nichts umsonst geladen. Unterwegs (begrenztes Datenvolumen) etwas länger, und Nachbarn werden dann nicht vorgeladen.
 */
internal fun originalWanted(photo: Photo, active: Boolean, near: Boolean, zoomed: Boolean, metered: () -> Boolean): Long? = when {
    // Fotos auf dem Handy zeigt schon die erste Stufe aus der Datei selbst
    photo.nas == null || photo.onPhone != null -> null
    active && (zoomed || moves(photo)) -> 0
    active -> if (metered()) 500 else 120
    near && photo.nas.size <= NEAR_MAX && !metered() -> 0
    else -> null
}

/** Größere Originale werden nicht auf Verdacht vorgeladen. */
private const val NEAR_MAX = 15L * 1024 * 1024

/** GIF und WebP können sich bewegen; die Vorschau ist ein Standbild. */
private fun moves(p: Photo) = p.nas?.mime in setOf("image/gif", "image/webp") || p.name.substringAfterLast('.', "").lowercase() in setOf("gif", "webp")

internal fun metered(c: Context) = c.getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered != false

/** Das Original, passend zum Bildschirm oder ([zoom]) bis 4096 Punkte fein. Klappt es nicht, wird es weiter versucht, solange man hinschaut ([retry]). */
@Composable
internal fun FullPicture(
    photo: Photo, thumbUrl: (Long, Int) -> String, zoom: Boolean, modifier: Modifier, scale: ContentScale, retry: Boolean,
    onReady: (androidx.compose.ui.geometry.Size) -> Unit,
) {
    val context = LocalContext.current
    var tries by remember(photo.key, zoom) { androidx.compose.runtime.mutableIntStateOf(0) }
    var failed by remember(photo.key, zoom) { mutableStateOf<PreviewRetry?>(null) }
    if (retry) failed?.let { f -> LaunchedEffect(f) { delay(f.waitMs); failed = null; tries++ } }
    val request = remember(photo.key, photo.nas?.mtime, photo.twin, zoom) {
        val nas = photo.nas
        coil3.request.ImageRequest.Builder(context).apply {
            if (nas != null && photo.twin == null) {
                val key = ThumbKeys.key(nas.id, nas.mtime, ThumbKeys.FULL)
                data(thumbUrl(nas.id, ThumbKeys.FULL)).diskCacheKey(key).memoryCacheKey(key)
            } else data(photo.onPhone?.uri)
            // so groß, dass es im Speicher alle Kacheln verdrängen würde
            if (zoom) size(4096).memoryCachePolicy(coil3.request.CachePolicy.DISABLED)
        }.build()
    }
    androidx.compose.runtime.key(tries) {
        coil3.compose.AsyncImage(
            request, photo.name, modifier, contentScale = scale,
            onError = { failed = previewRetry(tries, PreviewRetry.Source.PREVIEW, local = false, missing = it.result.throwable !is java.io.IOException) },
            onSuccess = { onReady(it.painter.intrinsicSize) },
        )
    }
}

/** Zwei Fotos weiter in beide Richtungen schon auf die Platte holen (nur Vorschauen, nur ohne begrenztes Datenvolumen). */
@Composable
private fun PreloadNeighbours(photos: List<Photo>, pager: androidx.compose.foundation.pager.PagerState, thumbUrl: (Long, Int) -> String) {
    val context = LocalContext.current
    val list by androidx.compose.runtime.rememberUpdatedState(photos)
    LaunchedEffect(pager) {
        androidx.compose.runtime.snapshotFlow { pager.settledPage }.collectLatest { page ->
            delay(250)
            if (metered(context)) return@collectLatest
            val loader = coil3.SingletonImageLoader.get(context)
            for (i in listOf(page + 2, page - 2, page + 3)) {
                val p = list.getOrNull(i)?.takeIf { it.nas != null && it.twin == null } ?: continue
                loader.execute(previewRequest(context, p, 1024, thumbUrl).size(1).memoryCachePolicy(coil3.request.CachePolicy.DISABLED).build())
            }
        }
    }
}

/** Video-Ansicht mit TextureView (siehe video_player.xml). */
@OptIn(UnstableApi::class)
internal fun videoView(c: Context): PlayerView = (LayoutInflater.from(c).inflate(R.layout.video_player, FrameLayout(c), false) as PlayerView).apply {
    // Media3 lässt für Meldungen nur Platz für eine Zeile, und der Knopf in der Mitte läge darauf
    findViewById<TextView>(androidx.media3.ui.R.id.exo_error_message)?.run {
        val dp = resources.displayMetrics.density
        layoutParams = (layoutParams as FrameLayout.LayoutParams).apply {
            height = FrameLayout.LayoutParams.WRAP_CONTENT
            setMargins((24 * dp).toInt(), 0, (24 * dp).toInt(), (136 * dp).toInt())
        }
        setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
    }
}

/** Was der Person hilft: Netz (2xxx), kaputte Datei, nicht abspielbares Format (3xxx Datei, 4xxx Decoder) oder sonst etwas. */
internal fun videoError(code: Int): Int = when (code) {
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> R.string.video_error_broken
    in 2000..2999 -> R.string.video_error_net
    in 3000..4999 -> R.string.video_error_format
    else -> R.string.video_error
}

/** Dasselbe als Text; bei AVI-Dateien ist bekannt, welches Format darin steckt. */
@OptIn(UnstableApi::class)
internal fun videoError(c: Context, e: PlaybackException): String {
    val why = generateSequence<Throwable>(e) { it.cause }.take(20).toList()
    why.firstNotNullOfOrNull { it as? AviFormatException }?.let { return c.getString(R.string.video_error_codec, it.format) }
    // Die Datei hört mittendrin auf: das meldet der Player wie einen Netzfehler. Bei einem echten steht noch eine DataSourceException dabei
    if (why.any { it is EOFException } && why.none { it is DataSourceException }) return c.getString(R.string.video_error_broken)
    return c.getString(videoError(e.errorCode))
}

/** Beim Drehen des Handys entsteht die Ansicht neu. So lange steht hier, welches Video wo war, damit es dort weitergeht. */
private class TurnedVideo(val key: String, val at: Long, val plays: Boolean)
private var turnedVideo: TurnedVideo? = null

@OptIn(UnstableApi::class)
@Composable
private fun VideoPage(
    photo: Photo,
    thumbUrl: (Long, Int) -> String,
    fileUrl: (Long) -> String,
    active: Boolean,
    chrome: Boolean,
    onTap: () -> Unit,
    /** Das laufende Video (null = beendet); seine Bedienung steckt in der Leiste der Ansicht. */
    onVideo: (VideoState?) -> Unit,
) {
    val turned = remember(photo.key) { turnedVideo?.takeIf { it.key == photo.key }?.also { turnedVideo = null } }
    var playing by remember(photo.key) { mutableStateOf(turned != null) }
    var start by remember(photo.key) { mutableStateOf(turned) }
    if (!active) playing = false
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (!playing) {
            Thumb(photo, 1024, thumbUrl, Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onTap() } }, ContentScale.Fit)
            IconButton(onClick = { start = null; playing = true }, modifier = Modifier.size(96.dp)) {
                Icon(Icons.Filled.PlayCircle, stringResource(R.string.play), Modifier.size(72.dp), tint = Color.White)
            }
        } else {
            val context = LocalContext.current
            val player = remember(photo.key) {
                val app = context.applicationContext as App
                // Liegt es auch auf dem Handy, von dort (geht ohne Netz); klappt das nicht, vom NAS.
                val sources = listOfNotNull(photo.onPhone?.uri?.toString(), photo.nas?.let { fileUrl(it.id) })
                // OkHttp mit BCC-CA und Token (nur für das eigene NAS); content:// geht über DefaultDataSource.
                val data = DefaultDataSource.Factory(context, OkHttpDataSource.Factory(app.authed))
                videoPlayer(context, data).apply {
                    var at = 0; val from = start?.at ?: 0L
                    addListener(object : Player.Listener {
                        override fun onPlayerError(error: PlaybackException) {
                            Log.w("BccVideo", "Quelle ${at + 1} von ${sources.size}: ${error.errorCodeName}", error)
                            if (at < sources.lastIndex) { setMediaItem(MediaItem.fromUri(sources[++at]), from); prepare() }
                        }
                    })
                    sources.firstOrNull()?.let { setMediaItem(MediaItem.fromUri(it), from) }
                    prepare()
                    playWhenReady = start?.plays != false
                }
            }
            val state = rememberVideoState(player)
            DisposableEffect(player) {
                onVideo(state)
                onDispose {
                    onVideo(null)
                    if ((context as? Activity)?.isChangingConfigurations == true && player.playerError == null) turnedVideo = TurnedVideo(photo.key, player.currentPosition, player.playWhenReady)
                    player.release()
                }
            }
            // App verlassen: anhalten, sonst liefe der Ton im Hintergrund weiter. Beim Drehen geht es gleich danach weiter
            LifecycleEventEffect(Lifecycle.Event.ON_STOP) { if ((context as? Activity)?.isChangingConfigurations != true) player.pause() }
            AndroidView({ c ->
                videoView(c).apply {
                    useController = false
                    this.player = player
                    setErrorMessageProvider { e -> android.util.Pair(e.errorCode, videoError(c, e)) }
                    // Der Ton läuft, aber das Bild kann hier niemand zeigen: das sagen, statt schwarz zu bleiben
                    player.addListener(object : Player.Listener {
                        override fun onTracksChanged(tracks: Tracks) = setCustomErrorMessage(
                            if (tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) c.getString(R.string.video_error_format) else null,
                        )
                    })
                }
            }, Modifier.fillMaxSize())
            // Tippen blendet die Bedienung ein und aus, doppelt links/rechts springt 10 s
            Box(Modifier.fillMaxSize().pointerInput(player) {
                detectTapGestures(onTap = { onTap() }, onDoubleTap = { state.skip(if (it.x < size.width / 2) -10_000 else 10_000) })
            })
            AnimatedVisibility(chrome || state.failed, enter = fadeIn(), exit = fadeOut()) { VideoButton(state) }
        }
    }
}

private class PhotoFacts(val camera: String, val at: Pair<Double, Double>?, val place: de.bcc.fotos.data.Place?)

@Composable
private fun InfoSheet(
    photo: Photo, place: de.bcc.fotos.data.Place?, placeAt: (Double, Double) -> de.bcc.fotos.data.Place?, me: String?,
    /** Instead of where it is stored. */
    storage: String? = null, onEdit: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val nas = photo.nas
    val file = photo.onPhone
    // a photo that is not on the NAS: the file itself says which camera it was and where
    val own by produceState<PhotoFacts?>(null, photo.key) {
        if (nas == null && file != null) value = withContext(Dispatchers.IO) {
            val x = PhotoData.header(context, file.uri, file.video) ?: return@withContext null
            val at = PhotoData.place(x)
            PhotoFacts(x.optString("cam"), at, at?.let { placeAt(it.first, it.second) })
        }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
        if (!undated(photo)) SettingRow(
            stringResource(R.string.info_date),
            FULL_DATE.format(Instant.ofEpochSecond(photo.time).atZone(ZoneId.systemDefault())),
            Icons.Outlined.CalendarToday,
        )
        val details = buildList {
            add(photo.name)
            if (nas?.width != null && nas.height != null) add("${nas.width} × ${nas.height}")
            else if (file != null && file.width > 0 && file.height > 0) add(if (file.orientation % 180 == 90) "${file.height} × ${file.width}" else "${file.width} × ${file.height}")
            val size = nas?.size ?: photo.local?.size
            if (size != null && size > 0) add(android.text.format.Formatter.formatShortFileSize(context, size))
        }
        SettingRow(stringResource(R.string.info_file), details.joinToString(" · "), Icons.Outlined.Image)
        nas?.by?.takeIf { it != me }?.let {
            SettingRow(stringResource(R.string.shared_from, it), null, Icons.Outlined.Person)
        }
        (nas?.camera ?: own?.camera)?.takeIf { it.isNotBlank() }?.let { SettingRow(stringResource(R.string.info_camera), it, Icons.Outlined.CameraAlt) }
        nas?.place?.let { SettingRow(stringResource(R.string.info_place), it, Icons.Outlined.Place) }
        nas?.desc?.let { SettingRow(stringResource(R.string.info_desc), it, Icons.Outlined.Info) }
        val at = if (nas?.lat != null && nas.lon != null) nas.lat to nas.lon else own?.at
        if (at != null) {
            val (lat, lon) = at
            SettingRow(
                stringResource(R.string.info_place),
                ((place ?: own?.place)?.label?.plus("\n") ?: "") + "%.5f, %.5f".format(Locale.US, lat, lon),
                Icons.Outlined.Place,
                onClick = {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, "geo:$lat,$lon?q=$lat,$lon".toUri())) }
                },
            )
        }
        if (nas != null && nas.path.contains('/')) {
            SettingRow(stringResource(R.string.info_folder), nas.path.substringBeforeLast('/', ""), Icons.Outlined.Folder)
        } else if (!file?.path.isNullOrEmpty()) {
            SettingRow(stringResource(R.string.info_folder), file.path.trimEnd('/'), Icons.Outlined.Folder)
        }
        if (LocalNas.current || storage != null || file?.link != null) SettingRow(
            stringResource(R.string.info_storage),
            storage ?: stringResource(
                when {
                    file?.link != null -> R.string.info_extern
                    nas != null && file != null || nas == null && photo.saved -> R.string.info_on_both
                    nas != null -> R.string.info_on_nas
                    else -> R.string.only_on_phone
                },
            ),
            if (nas != null || photo.saved) Icons.Outlined.Cloud else Icons.Outlined.Smartphone,
        )
        if (onEdit != null) SettingRow(stringResource(R.string.info_edit), null, Icons.Outlined.Edit, onClick = onEdit)
    }
}
