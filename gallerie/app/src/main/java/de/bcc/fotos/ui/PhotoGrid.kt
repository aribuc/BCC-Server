package de.bcc.fotos.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.unit.center
import androidx.compose.ui.unit.toOffset
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Star
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.layout.onSizeChanged
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import androidx.compose.ui.graphics.Color
import coil3.request.crossfade
import coil3.request.allowHardware
import coil3.request.ImageRequest
import de.bcc.fotos.ThumbKeys
import de.bcc.fotos.R
import de.bcc.fotos.data.Photo
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** Is there a NAS at all? Without an account every photo is only on the phone, a sign on each tile would say nothing. */
val LocalNas = androidx.compose.runtime.staticCompositionLocalOf { true }

private val DAY_FORMAT = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.ENGLISH)
private val DAY_YEAR_FORMAT = DateTimeFormatter.ofPattern("EEE, d MMM yyyy", Locale.ENGLISH)
private val MONTH_FORMAT = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH)

/** Spreading this far (or pinching, 1/x) changes to the next step. */
private const val PINCH_STEP = 1.3f

/** Grid steps as in Google Photos: spreading = larger, pinching = more per row (from 7: months, from 10: years). */
private val COLUMN_STEPS = listOf(2, 3, 4, 5, 7, 10)
private const val MONTH_VIEW = 7
private const val YEAR_VIEW = 10

internal enum class GridLevel { DAY, MONTH, YEAR }

internal fun gridLevel(columns: Int) = when {
    columns >= YEAR_VIEW -> GridLevel.YEAR
    columns >= MONTH_VIEW -> GridLevel.MONTH
    else -> GridLevel.DAY
}

@Composable
fun dayLabel(day: LocalDate): String {
    val today = LocalDate.now()
    return when (day) {
        today -> stringResource(R.string.today)
        today.minusDays(1) -> stringResource(R.string.yesterday)
        else -> (if (day.year == today.year) DAY_FORMAT else DAY_YEAR_FORMAT).format(day)
    }
}

internal sealed interface Cell
/** Heading: day, month (1st of the month) or year (1 January). */
internal data class GridCellHeader(val day: LocalDate, val level: GridLevel = GridLevel.DAY) : Cell
internal data class GridCellItem(val photo: Photo, val index: Int) : Cell

/** From this many photos on the grid is built in the background. */
private const val BIG_GRID = 3000

/**
 * The last built grids, by the very same photo list. Coming back from the photo view the grid page is built anew: with
 * a big library its cells used to start empty, and an empty grid throws the saved scroll position away (back to top).
 */
internal object GridMemo {
    private class Entry(val photos: List<Photo>, val level: GridLevel, val dates: Boolean, val cells: List<Cell>)
    private val kept = ArrayDeque<Entry>()

    @Synchronized fun peek(photos: List<Photo>, level: GridLevel, dates: Boolean): List<Cell>? =
        kept.firstOrNull { it.photos === photos && it.level == level && it.dates == dates }?.cells

    @Synchronized fun keep(photos: List<Photo>, level: GridLevel, dates: Boolean, cells: List<Cell>) {
        kept.removeAll { it.photos === photos && it.level == level && it.dates == dates }
        kept.addFirst(Entry(photos, level, dates, cells))
        while (kept.size > 4) kept.removeLast()
    }

    /** A list that does not come back (earlier search results): it should not push out the timeline. */
    @Synchronized fun forget(photos: List<Photo>) { kept.removeAll { it.photos === photos } }
    @Synchronized fun clear() = kept.clear()
}

/** Divides a new list up in the background before the grid gets it: the change then costs the main thread nothing. */
internal fun prepareGrid(photos: List<Photo>, columns: Int) = gridLevel(columns).let { GridMemo.keep(photos, it, true, gridCells(photos, it, true)) }

internal fun gridCells(photos: List<Photo>, level: GridLevel, dates: Boolean = true): List<Cell> {
    val out = ArrayList<Cell>(photos.size + photos.size / 4)
    var last: LocalDate? = null
    photos.forEachIndexed { i, p ->
        val day = p.day().let {
            when (level) { GridLevel.YEAR -> it.withDayOfYear(1); GridLevel.MONTH -> it.withDayOfMonth(1); GridLevel.DAY -> it }
        }
        if (dates && day != last) {
            out += GridCellHeader(day, level)
            last = day
        }
        out += GridCellItem(p, i)
    }
    return out
}

@Composable
private fun headerLabel(h: GridCellHeader): String = when (h.level) {
    GridLevel.YEAR -> h.day.year.toString()
    GridLevel.MONTH -> MONTH_FORMAT.format(h.day).replaceFirstChar { it.uppercase() }
    GridLevel.DAY -> dayLabel(h.day)
}

/**
 * Preview ([wanted] ≤ 256 or 1024 pixels): fetched encrypted from the NAS, for photos on the phone Android's finished small
 * version. Only the large view ([FullPicture]) shows the original.
 */
@Composable
fun Thumb(
    photo: Photo,
    wanted: Int,
    thumbUrl: (Long, Int) -> String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    onSize: ((androidx.compose.ui.geometry.Size) -> Unit)? = null,
    /** Remember the photo colour from the preview if the photo has none stored (grid). */
    learn: Boolean = false,
    /** Tile in full sharpness: width in pixels (0 = the small preview is enough). */
    tile: Int = 0,
    /** The file on the phone no longer exists: from now on the version from the NAS. */
    onTwinGone: (() -> Unit)? = null,
    /** true = there is no preview and there will be none, false = it is here. */
    onMissing: ((Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current
    // If the same file also is on the phone, the picture comes from there; if it is gone by now, from the NAS.
    var twin by remember(photo.key, photo.twin) { mutableStateOf(photo.twin != null) }
    val shown = if (twin || photo.twin == null) photo else photo.copy(twin = null)
    // If a picture fails, try again instead of leaving the tile empty.
    var tries by remember(photo.key, wanted) { mutableIntStateOf(0) }
    var next by remember(photo.key, wanted) { mutableStateOf<PreviewRetry?>(null) }
    var source by remember(photo.key, wanted) { mutableStateOf(PreviewRetry.Source.PREVIEW) }
    next?.let { n ->
        LaunchedEffect(n) {
            kotlinx.coroutines.delay(n.waitMs)
            source = n.source
            next = null
            tries++
        }
    }
    val request = remember(photo.key, photo.nas?.mtime, wanted, source, tries, twin, tile) {
        previewRequest(context, shown, wanted, thumbUrl, file = source == PreviewRetry.Source.FILE, tile = tile).build()
    }
    var loaded by remember(photo.key) { mutableStateOf(false) }
    // only remember if the colour really is missing: otherwise every tile is built a second time
    val teach = learn && photo.nas?.color == null
    if (teach && loaded) LearnColor(photo.key, request)
    // key: otherwise Coil does not start again with the same address
    key(tries) { AsyncImage(
        model = request,
        contentDescription = photo.name,
        modifier = modifier,
        contentScale = contentScale,
        onState = { st ->
            if (st is coil3.compose.AsyncImagePainter.State.Error && twin && photo.nas != null) {
                twin = false
                onTwinGone?.invoke()
            } else if (st is coil3.compose.AsyncImagePainter.State.Error) {
                next = previewRetry(tries, source, photo.local != null, missing = photo.nas == null || st.result.throwable !is java.io.IOException)
                if (next == null) onMissing?.invoke(true)
            }
            if (st is coil3.compose.AsyncImagePainter.State.Success) {
                onMissing?.invoke(false)
                if (teach) loaded = true
                onSize?.invoke(st.painter.intrinsicSize)
            }
        },
    ) }
}

/** In place of a preview that does not exist: what kind of file it is. */
@Composable
internal fun NoPreview(photo: Photo, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, text: String? = null) {
    Column(
        Modifier.fillMaxSize().padding(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(if (photo.video) Icons.Outlined.Videocam else Icons.Outlined.Image, stringResource(R.string.no_preview), tint = tint)
        val type = photo.name.substringAfterLast('.', "").uppercase().takeIf { it.length in 2..5 }
        (text ?: type)?.let { Text(it, color = tint, style = if (text != null) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.labelSmall, maxLines = if (text != null) 3 else 1) }
    }
}

/** Request for a preview. [file] = the file on the phone itself (fallback). */
internal fun previewRequest(
    context: android.content.Context, photo: Photo, wanted: Int, thumbUrl: (Long, Int) -> String, file: Boolean = false, tile: Int = 0,
): ImageRequest.Builder {
    val nas = photo.nas
    val local = photo.onPhone
    if (nas == null || photo.twin != null || (file && local != null)) {
        val small = local != null && wanted <= 512 && !file
        return ImageRequest.Builder(context).data(if (small) de.bcc.fotos.PhoneThumb(local.uri, local.modified) else local?.uri)
            .apply { if (!small && local != null) placeholderMemoryCacheKey("phone:${local.uri}:${local.modified}") }
    }
    // Keys only through ThumbKeys, so that all of them can be removed again when locking.
    val key = ThumbKeys.key(nas.id, nas.mtime, wanted)
    // Until the picture is there, show the smaller version that the grid already has in memory.
    val memory = coil3.SingletonImageLoader.get(context).memoryCache
    if (tile > 0) {
        // The 256 preview has only 192 pixels or fewer on its short side: blurry on the tile. The 1024 one, suitably small.
        val small = ThumbKeys.key(nas.id, nas.mtime, 256)
        return ImageRequest.Builder(context).data(thumbUrl(nas.id, 1024)).diskCacheKey(ThumbKeys.key(nas.id, nas.mtime, 1024))
            .memoryCacheKey(ThumbKeys.tile(nas.id, nas.mtime)).placeholderMemoryCacheKey(small).size(tile).scale(coil3.size.Scale.FILL).crossfade(0)
            .error { keptImage(context, small) }
    }
    val have = ThumbKeys.SIZES.lastOrNull { it < ThumbKeys.FULL && memory?.get(coil3.memory.MemoryCache.Key(ThumbKeys.key(nas.id, nas.mtime, it))) != null }
    return ImageRequest.Builder(context).data(thumbUrl(nas.id, ThumbKeys.size(wanted))).diskCacheKey(key).memoryCacheKey(key)
        .apply { have?.let { h -> ThumbKeys.key(nas.id, nas.mtime, h).let { k -> placeholderMemoryCacheKey(k).error { keptImage(context, k) } } } }
        .crossfade(thumbCrossfade(ThumbKeys.size(wanted), have != null, motionOn(context)))
}

/** If the larger version fails (no network), the smaller one stays instead of an empty area. */
private fun keptImage(context: android.content.Context, key: String): coil3.Image? =
    coil3.SingletonImageLoader.get(context).memoryCache?.get(coil3.memory.MemoryCache.Key(key))?.image

/** Learns the colour only when the tile stays for a moment: nothing is unpacked twice when scrolling fast. */
@Composable
private fun LearnColor(key: String, request: ImageRequest) {
    val context = LocalContext.current
    LaunchedEffect(key) {
        kotlinx.coroutines.delay(600)
        val colors = (context.applicationContext as de.bcc.fotos.App).colors
        if (colors.get(key) != null || !learning.claim(key)) return@LaunchedEffect
        // a tiny version of its own from the disk cache, as a software bitmap, on Coil's background thread
        val small = request.newBuilder().size(32).allowHardware(false).crossfade(false)
            .memoryCachePolicy(coil3.request.CachePolicy.DISABLED).placeholderMemoryCacheKey(null as String?).build()
        learnScope.launch {
            try {
                val r = coil3.SingletonImageLoader.get(context).execute(small)
                ((r as? coil3.request.SuccessResult)?.image as? coil3.BitmapImage)?.bitmap?.let { learnColor(colors, key, it) }
            } finally { learning.done(key) }
        }
    }
}

/** Next try for a picture that did not load. */
internal data class PreviewRetry(val source: Source, val waitMs: Long, val nr: Int) {
    enum class Source { PREVIEW, /** the file on the phone */ FILE }
}

/**
 * Network error: once more after 1, 2, 4, 8 and then every 15 s as long as the tile is visible (the NAS sleeps at night, the
 * Wi-Fi changes). [missing] (does not exist or cannot be read) or no network twice: the file on the phone, if there is
 * one. null = give up.
 */
internal fun previewRetry(tries: Int, source: PreviewRetry.Source, local: Boolean, missing: Boolean): PreviewRetry? = when {
    source == PreviewRetry.Source.FILE -> null
    local && (missing || tries >= 2) -> PreviewRetry(PreviewRetry.Source.FILE, 0, tries)
    missing -> null
    else -> PreviewRetry(source, (1000L shl tries.coerceAtMost(4)).coerceAtMost(15_000), tries)
}

/** Soft fade-in only for previews without a smaller version below them; the large view (animated GIF) without. */
internal fun thumbCrossfade(size: Int, smaller: Boolean, motion: Boolean) = if (motion && size <= 1024 && !smaller) 180 else 0

/** The grid fills this many rows one after the other after new matches; more can never be seen at once. */
private const val STAGGERED = 24

/** Is it this tile's turn yet? Once filled it stays so: photos that stay while typing on do not blink. */
@Composable
private fun filledCell(filled: androidx.compose.runtime.IntState, i: Int): Boolean {
    val done = remember { booleanArrayOf(false) }
    if (!done[0]) done[0] = remember(filled, i) { derivedStateOf { i < filled.intValue } }.value
    return done[0]
}

private val learning = LearnQueue()

/** Compute photo colours in the background, never on the main thread (scrolling stays smooth). */
private val learnScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default.limitedParallelism(1))

/**
 * Photo grid like Google Photos: 2dp gaps, slightly round corners, grouped by day (pinched: by month),
 * date heading that runs along, fast scrolling by year at the right edge.
 * Selecting: a long press (and dragging marks everything in between), after that tapping = select/deselect.
 * Spreading or pinching with two fingers changes the size of the previews.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun PhotoGrid(
    photos: List<Photo>,
    thumbUrl: (Long, Int) -> String,
    onOpen: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** Free at the bottom for the floating bar: the photos run through below it. */
    contentPadding: PaddingValues = PaddingValues(bottom = LocalBottomSpace.current),
    // Loads previews one screen height ahead, so that no empty tiles come when scrolling.
    state: LazyGridState = rememberLazyGridState(cacheWindow = androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow(ahead = 800.dp, behind = 300.dp)),
    selected: Set<String> = emptySet(),
    onSelect: ((Set<String>) -> Unit)? = null,
    header: (@Composable () -> Unit)? = null,
    /** false = without day/month headings (order as passed in). */
    dates: Boolean = true,
    columnsState: androidx.compose.runtime.MutableIntState = rememberSaveable { mutableIntStateOf(4) },
    /** New matches of the search: fill tiles row by row over several frames. All in one frame would hold up the keyboard. */
    staggered: Boolean = false,
    /** Tapping picks and does not open, also while nothing is chosen yet. */
    selecting: Boolean = selected.isNotEmpty(),
    /** Own signs on the tiles in place of the usual ones (trash). */
    marks: (@Composable BoxScope.(Photo) -> Unit)? = null,
) {
    var columns by columnsState
    val pick = de.bcc.fotos.LocalPick.current
    val level = gridLevel(columns)
    // Divide large lists (100,000 photos) up in the background: on the main thread it would hold up the scrolling.
    // Small lists and ones already divided up are there in the same frame in which they come.
    val ready = remember(photos, level, dates) {
        GridMemo.peek(photos, level, dates) ?: if (photos.size < BIG_GRID) gridCells(photos, level, dates).also { GridMemo.keep(photos, level, dates, it) } else null
    }
    val built by androidx.compose.runtime.produceState(ready ?: emptyList(), photos, level, dates) {
        value = ready ?: kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { gridCells(photos, level, dates) }
            .also { GridMemo.keep(photos, level, dates, it) }
    }
    val cells = ready ?: built
    val filled = remember(cells) { mutableIntStateOf(if (staggered) 0 else Int.MAX_VALUE) }
    if (staggered) LaunchedEffect(filled) {
        while (filled.intValue < columns * STAGGERED) { androidx.compose.runtime.withFrameNanos { }; filled.intValue += columns * 2 }
        filled.intValue = Int.MAX_VALUE
    }
    val off = if (header != null) 1 else 0
    val scrolled by remember(off) { derivedStateOf { state.firstVisibleItemIndex > off } }
    val headerIndex by remember(cells, off) {
        derivedStateOf { ((state.firstVisibleItemIndex - off) downTo 0).firstOrNull { cells.getOrNull(it) is GridCellHeader } }
    }
    val haptics = LocalHapticFeedback.current
    val motionCtx = LocalContext.current
    val motion = remember { motionOn(motionCtx) }
    val open = rememberCoroutineScope()
    // Tiles only glide if something is about to change (selection): when merely scrolling this slows down every frame.
    var glide by remember { mutableStateOf(false) }
    LaunchedEffect(selecting) {
        if (selecting) glide = true
        if (!selecting && glide) { kotlinx.coroutines.delay(4000); glide = false }
    }
    val zoom = remember(state) { GridZoom(open, state) }
    // The photo between the fingers should stay there: its key and where at the top it starts after the change
    val pin = remember { arrayOfNulls<Pair<String, Int>>(1) }
    androidx.compose.runtime.SideEffect {
        val (key, y) = pin[0] ?: return@SideEffect
        pin[0] = null
        val i = cells.indexOfFirst { it is GridCellItem && it.photo.key == key }
        if (i >= 0) state.requestScrollToItem(i + off, -y)
    }
    // The grid is at rest: only then do the visible tiles fetch their sharp version.
    val quiet = remember(state) { derivedStateOf { !state.isScrollInProgress } }
    val tilePx = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width / columns
    val flight = LocalFlight.current
    val currentSelected by rememberUpdatedState(selected)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentCells by rememberUpdatedState(cells)
    val currentOff by rememberUpdatedState(off)
    // After a long press the tile's normal click still fires when letting go; it must not toggle the selection again right away.
    // [0] = long press active, [1] = let go at (uptime ms, -1 = still pressed).
    val longPress = remember { longArrayOf(0, -1) }
    fun change(to: Int) {
        val y = zoom.pivot.y - state.layoutInfo.beforeContentPadding
        state.layoutInfo.visibleItemsInfo.filter { currentCells.getOrNull(it.index - currentOff) is GridCellItem }
            .minByOrNull { ((it.offset + it.size.center).toOffset() - Offset(zoom.pivot.x, y)).getDistanceSquared() }
            ?.let { pin[0] = it.key as String to (y - (y - it.offset.y) * columns / to).roundToInt() }
        zoom.change(to / columns.toFloat(), motion)
        columns = to
    }
    Box(modifier.clipToBounds()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = state,
            contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier
                .fillMaxSize()
                // Two fingers: change the size of the grid (catch it before scrolling does).
                .pointerInput(Unit) {
                    awaitEachGesture {
                        var pinching = false
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.changes.count { it.pressed } >= 2) {
                                if (!pinching) { pinching = true; zoom.pivot = event.calculateCentroid() }
                                zoom.pull = (zoom.pull * event.calculateZoom()).coerceIn(0.6f, 1.6f)
                                val step = COLUMN_STEPS.indexOf(columns).coerceAtLeast(0)
                                if (zoom.pull > PINCH_STEP && step > 0) change(COLUMN_STEPS[step - 1])
                                else if (zoom.pull < 1f / PINCH_STEP && step < COLUMN_STEPS.lastIndex) change(COLUMN_STEPS[step + 1])
                                event.changes.forEach { it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                        if (pinching) zoom.settle(motion)
                    }
                }
                // only after the gesture, otherwise it would measure in the grid that is already enlarged
                .graphicsLayer {
                    if (motion) { scaleX = zoom.scale; scaleY = scaleX }
                    if (size.minDimension > 0f) transformOrigin = TransformOrigin(zoom.pivot.x / size.width, zoom.pivot.y / size.height)
                }
                // Long press + drag: select a range.
                // Do not tie it to cells/off: a restart in the middle of the press (e.g. the header changes) breaks off the gesture.
                .pointerInput(onSelect != null) {
                    if (onSelect == null) return@pointerInput
                    fun itemAt(pos: Offset): Int? = state.layoutInfo.visibleItemsInfo.firstOrNull {
                        pos.x >= it.offset.x && pos.x < it.offset.x + it.size.width &&
                            pos.y >= it.offset.y && pos.y < it.offset.y + it.size.height
                    }?.index?.minus(currentOff)?.takeIf { currentCells.getOrNull(it) is GridCellItem }
                    var anchor = -1
                    var base = emptySet<String>()
                    fun range(to: Int) {
                        val lo = minOf(anchor, to)
                        val hi = maxOf(anchor, to)
                        val keys = (lo..hi).mapNotNull { (currentCells[it] as? GridCellItem)?.photo?.key }
                        currentOnSelect?.invoke(base + keys)
                    }
                    detectDragGesturesAfterLongPress(
                        onDragStart = { pos ->
                            val i = itemAt(pos)
                            if (i != null) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                longPress[0] = 1; longPress[1] = -1
                                anchor = i
                                base = currentSelected
                                range(i)
                            }
                        },
                        onDragEnd = { anchor = -1; longPress[1] = android.os.SystemClock.uptimeMillis() },
                        onDragCancel = { anchor = -1; longPress[1] = android.os.SystemClock.uptimeMillis() },
                    ) { change, _ ->
                        if (anchor >= 0) itemAt(change.position)?.let { range(it) }
                    }
                },
        ) {
            if (header != null) item(key = "header", span = { GridItemSpan(maxLineSpan) }, contentType = "header") { header() }
            items(
                count = cells.size,
                key = { i -> when (val c = cells[i]) { is GridCellHeader -> "d${c.day}${c.level}"; is GridCellItem -> c.photo.key } },
                span = { i -> if (cells[i] is GridCellHeader) GridItemSpan(maxLineSpan) else GridItemSpan(1) },
                contentType = { i -> cells[i]::class },
            ) { i ->
                when (val c = cells[i]) {
                    is GridCellHeader -> Text(
                        headerLabel(c),
                        style = if (c.level != GridLevel.DAY) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                        modifier = (if (zoom.moving) Modifier.graphicsLayer { zoom.run { place("d${c.day}${c.level}", false) } } else Modifier).padding(start = 16.dp, top = 20.dp, bottom = 8.dp),
                    )
                    is GridCellItem -> if (!filledCell(filled, i)) Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) else GridCell(
                        c.photo,
                        thumbUrl,
                        tilePx = tilePx,
                        quiet = quiet,
                        selecting = selecting,
                        isSelected = c.photo.key in selected,
                        moving = glide,
                        marks = marks,
                        modifier = when {
                            zoom.moving -> Modifier.graphicsLayer { zoom.run { place(c.photo.key, true) } }
                            motion && glide -> Modifier.animateItem()
                            else -> Modifier
                        },
                    ) {
                        val wasLong = longPress[0] == 1L && (longPress[1] < 0 || android.os.SystemClock.uptimeMillis() - longPress[1] < 500)
                        longPress[0] = 0
                        if (wasLong) return@GridCell
                        val select = onSelect
                        val key = c.photo.key
                        // another app wants a photo: tapping chooses it
                        if (pick != null && !pick.multiple && select != null) select(if (key in selected) emptySet() else setOf(key))
                        else if ((selecting || pick != null) && select != null) {
                            select(if (key in selected) selected - key else selected + key)
                        } else {
                            // first let this one tile "fly", open in the next frame
                            flight.key = c.photo.key
                            open.launch { androidx.compose.runtime.withFrameNanos { }; onOpen(c.index) }
                        }
                    }
                }
            }
        }
        // Sticky date heading: shows the day of the topmost visible row as soon as one has scrolled.
        val sticky = headerIndex?.let { cells[it] as GridCellHeader }
        AnimatedVisibility(
            visible = sticky != null && scrolled && !selecting,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopStart).padding(contentPadding).padding(8.dp),
        ) {
            Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceContainerHigh, shadowElevation = 2.dp) {
                Text(
                    sticky?.let { headerLabel(it) }.orEmpty(),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
        if (cells.size > 60) FastScroller(state, cells, off, dates, Modifier.matchParentSize().padding(contentPadding))
    }
}

/**
 * Pinching the grid. It gives way to the fingers ([pull]); at a change of columns every tile starts where and as big as it was
 * and glides to its new place. All of it is only read while drawing, nothing is built anew. (animateItem cannot do this: it
 * does not know sizes, and it stops when the grid scrolls to keep the photo between the fingers.)
 */
private class GridZoom(private val scope: kotlinx.coroutines.CoroutineScope, private val grid: LazyGridState) {
    /** Where the fingers are; that point stays. */
    var pivot by mutableStateOf(Offset.Zero)
    /** How far they went since the last change of columns. */
    var pull by mutableFloatStateOf(1f)
    /** Tiles are on the way. */
    var moving by mutableStateOf(false)
        private set
    private var rest by mutableFloatStateOf(1f)
    private var way by mutableFloatStateOf(1f)
    private var before = emptyMap<Any, Offset>()
    private var tile = 1f
    private var settling: kotlinx.coroutines.Job? = null
    private var gliding: kotlinx.coroutines.Job? = null

    /** The grid as a whole: follows only half-heartedly, like a rubber band. */
    val scale get() = kotlin.math.sqrt(pull) * rest

    fun settle(motion: Boolean) {
        rest = if (motion) scale else 1f
        pull = 1f
        settling?.cancel()
        settling = scope.launch { animate(rest, 1f, animationSpec = SOFT) { v, _ -> rest = v } }
    }

    /** [ratio] = size of a tile before / after */
    fun change(ratio: Float, motion: Boolean) {
        settle(motion)
        if (!motion) return
        before = grid.layoutInfo.visibleItemsInfo.associate { it.key to shown(it.key, it.offset.toOffset()) }
        tile = shownSize * ratio
        way = 0f
        moving = true
        gliding?.cancel()
        gliding = scope.launch { animate(0f, 1f, animationSpec = SOFT) { v, _ -> way = v }; tile = 1f; moving = false }
    }

    private val shownSize get() = tile + (1f - tile) * way
    private fun shown(key: Any, now: Offset) = before[key]?.takeIf { moving }?.let { it + (now - it) * way } ?: now

    fun androidx.compose.ui.graphics.GraphicsLayerScope.place(key: Any, photo: Boolean) {
        val items = grid.layoutInfo.visibleItemsInfo
        val item = items.firstOrNull { it.key == key } ?: return
        transformOrigin = TransformOrigin(0f, 0f)
        if (photo) { scaleX = shownSize; scaleY = scaleX }
        // new on the screen: comes in together with its neighbour
        val new = key !in before
        val known = if (new) items.lastOrNull { it.index < item.index && it.key in before } ?: items.firstOrNull { it.key in before } ?: return else item
        val now = known.offset.toOffset()
        val d = shown(known.key, now) - now
        if (new) { alpha = way.coerceIn(0f, 1f); translationY = d.y; return }
        translationX = d.x; translationY = d.y
    }

    private companion object { val SOFT = spring<Float>(stiffness = Spring.StiffnessMediumLow) }
}

@Composable
private fun GridCell(
    photo: Photo,
    thumbUrl: (Long, Int) -> String,
    tilePx: Int,
    quiet: androidx.compose.runtime.State<Boolean>,
    selecting: Boolean,
    isSelected: Boolean,
    /** A selection is running or has just ended: only then is the shrinking animated. */
    moving: Boolean,
    marks: (@Composable BoxScope.(Photo) -> Unit)?,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    // Selected: the picture shrinks a little, check mark at the top left (like Google Photos). The spring overshoots → limit the value.
    val inset = if (selecting || moving) animateFloatAsState(
        if (isSelected) 0.86f else 1f,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "select",
    ) else null
    val sharp = sharpTile(photo, tilePx, quiet)
    val flight = LocalFlight.current
    val flies by remember(photo.key, flight) { derivedStateOf { flight.key == photo.key } }
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(
        modifier
            .aspectRatio(1f)
            .background(if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
            .clickable(interactionSource = press, indication = androidx.compose.material3.ripple(), onClick = onClick)
            .pressScale(press, 0.94f),
    ) {
        // Signs lie on the photo, not on an area: always white on a half-dark dot, in dark mode too
        val tint = Color.White
        val badge = Modifier.padding(4.dp).size(20.dp).background(Color.Black.copy(alpha = 0.4f), CircleShape)
        val colors = (LocalContext.current.applicationContext as de.bcc.fotos.App).colors
        Box(
            Modifier
                .fillMaxSize()
                .then(if (flies) Modifier.sharedPhoto(photo.key) else Modifier)
                .then(if (inset == null) Modifier else Modifier.graphicsLayer {
                    val f = inset.value.coerceIn(0.5f, 1f)
                    scaleX = f
                    scaleY = f
                })
                .clip(RoundedCornerShape(if (isSelected) 12.dp else 4.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .background(tileColor(photo.nas, colors.get(photo.key), Color.Transparent)),
        ) {
            var missing by remember(photo.key, photo.twin) { mutableStateOf(false) }
            Thumb(photo, 256, thumbUrl, Modifier.fillMaxSize(), learn = true, tile = if (sharp) tilePx else 0, onMissing = { missing = it })
            if (missing) NoPreview(photo)
            if (marks != null) {
                marks(photo)
                return@Box
            }
            if (photo.video) {
                Icon(Icons.Filled.PlayCircle, stringResource(R.string.video), Modifier.align(Alignment.TopEnd).then(badge), tint = tint)
            }
            if (photo.nas?.favorite == true) {
                Icon(Icons.Filled.Star, stringResource(R.string.favorite), Modifier.align(Alignment.BottomStart).then(badge).padding(3.dp), tint = tint)
            }
            if (!photo.saved && LocalNas.current) {
                Icon(Icons.Outlined.CloudOff, stringResource(R.string.only_on_phone), Modifier.align(Alignment.BottomEnd).then(badge).padding(3.dp), tint = tint)
            }
        }
        if (selecting) {
            if (isSelected) {
                Icon(
                    Icons.Filled.CheckCircle,
                    stringResource(R.string.item_selected),
                    Modifier.align(Alignment.TopStart).padding(4.dp).size(24.dp).background(MaterialTheme.colorScheme.surface, CircleShape),
                    tint = MaterialTheme.colorScheme.primary,
                )
            } else {
                Box(Modifier.align(Alignment.TopStart).padding(6.dp).size(20.dp).border(2.dp, tint, CircleShape))
            }
        }
    }
}

/**
 * Does the tile show its sharp version? At once if it already is in memory, otherwise as soon as the grid comes to rest
 * (when scrolling past the small one is enough). Small tiles (month and year view) do not need it.
 */
@Composable
private fun sharpTile(photo: Photo, tilePx: Int, quiet: androidx.compose.runtime.State<Boolean>): Boolean {
    val nas = photo.nas
    if (nas == null || photo.twin != null || tilePx <= SMALL_TILE) return false
    val context = LocalContext.current
    var sharp by remember(nas.id, nas.mtime) {
        val memory = coil3.SingletonImageLoader.get(context).memoryCache
        mutableStateOf(memory?.get(coil3.memory.MemoryCache.Key(ThumbKeys.tile(nas.id, nas.mtime))) != null)
    }
    if (!sharp) LaunchedEffect(nas.id, nas.mtime) {
        val wait = if (metered(context)) 700L else 150L
        val small = coil3.memory.MemoryCache.Key(ThumbKeys.key(nas.id, nas.mtime, 256))
        androidx.compose.runtime.snapshotFlow { quiet.value }.collectLatest {
            if (!it) return@collectLatest
            kotlinx.coroutines.delay(wait)
            // first the small one must be there, otherwise the tile would stay empty for longer with a slow network
            while (coil3.SingletonImageLoader.get(context).memoryCache?.get(small) == null) kotlinx.coroutines.delay(250)
            sharp = true
        }
    }
    return sharp
}

/** Up to this width the 256 preview looks sharp on the tile. */
private const val SMALL_TILE = 200

/** Handle at the right edge: dragging jumps through the timeline and shows the year. */
@Composable
private fun FastScroller(state: LazyGridState, cells: List<Cell>, off: Int, /** Sorted by date: show the year. */ years: Boolean, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    var fraction by remember { mutableFloatStateOf(0f) }
    // Target row; it jumps at most once per frame and only if the row changes (before: one jump per finger movement → stutter).
    var target by remember { mutableIntStateOf(-1) }
    LaunchedEffect(state, off) {
        androidx.compose.runtime.snapshotFlow { target }
            .filter { it >= 0 }
            .distinctUntilChanged()
            .collectLatest { state.scrollToItem(it + off) }
    }
    val visible by remember(state) { derivedStateOf { dragging || state.isScrollInProgress } }
    // Only read when placing: the handle moves along without anything being built anew while scrolling
    fun current() = if (dragging) fraction else (state.firstVisibleItemIndex - off).coerceAtLeast(0).toFloat() / (cells.size - 1).coerceAtLeast(1)
    var track by remember { mutableFloatStateOf(0f) }
    Box(modifier.onSizeChanged { track = it.height.toFloat() }) {
        val thumbHeight = with(LocalDensity.current) { 48.dp.toPx() }
        fun y() = ((track - thumbHeight) * current().coerceIn(0f, 1f)).roundToInt()
        AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.matchParentSize()) {
            Box(Modifier.fillMaxSize()) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.align(Alignment.TopEnd).offset { IntOffset(0, y()) }.padding(end = 4.dp).size(width = 8.dp, height = 48.dp),
                ) {}
                if (dragging && years) {
                    val year = when (val c = cells[(fraction * (cells.size - 1)).roundToInt().coerceIn(0, cells.size - 1)]) {
                        is GridCellHeader -> c.day.year
                        is GridCellItem -> c.photo.day().year
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.align(Alignment.TopEnd).offset { IntOffset(0, y()) }.padding(end = 56.dp),
                    ) {
                        Text(
                            "$year",
                            color = MaterialTheme.colorScheme.onPrimary,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
        // Touch area 48dp wide at the right edge.
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .fillMaxHeight()
                .width(48.dp)
                .pointerInput(cells.size, track) {
                    fun jump(pos: Float) {
                        fraction = (pos / track).coerceIn(0f, 1f)
                        target = (fraction * (cells.size - 1)).roundToInt()
                    }
                    detectVerticalDragGestures(
                        onDragStart = { dragging = true; jump(it.y) },
                        onDragEnd = { dragging = false; target = -1 },
                        onDragCancel = { dragging = false },
                    ) { change, _ -> jump(change.position.y) }
                },
        )
    }
}
