package de.bcc.fotos.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.bcc.fotos.R
import de.bcc.fotos.data.Photo
import de.bcc.fotos.data.Place
import de.bcc.fotos.data.SearchIndex
import de.bcc.fotos.data.SearchSuggestions
import de.bcc.fotos.data.TIME_WORDS
import de.bcc.fotos.data.searchSuggestions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/** Was gesucht wird: getippter Text, gewählte Vorschläge (je Zeile einer) und die drei Filter. */
internal data class SearchAsk(val query: String, val picked: String, val favorites: Boolean, val videos: Boolean, val place: Boolean) {
    val active get() = query.isNotBlank() || favorites || videos || place || picked.isNotBlank()
    fun findIn(index: SearchIndex) = index.find(picked.replace('\n', ' ') + " " + query, favorites, videos, place)
}

/** Verzeichnis und Vorschläge für genau diese Bibliothek. */
internal class SearchReady(private val photos: List<Photo>, private val places: Map<Long, Place>) {
    val index = SearchIndex(photos, { p -> p.nas?.id?.let(places::get) })
    val suggestions: SearchSuggestions = searchSuggestions(index, photos, places.values)
    fun fits(p: List<Photo>, w: Map<Long, Place>) = photos === p && places === w
}

internal class SearchFound(val ask: SearchAsk, val ready: SearchReady, val photos: List<Photo>)

/**
 * Verzeichnis und letzte Antwort, gehalten vom ViewModel: zurück aus der Fotoansicht steht beides sofort wieder da.
 * Vorher wurde das Verzeichnis nach jedem Foto neu gebaut.
 */
class SearchMemo {
    internal var ready: SearchReady? = null
    internal var found: SearchFound? = null
    fun clear() { ready = null; found = null }
}

/** So lange muss das Tippen ruhen, bis sich die Fotos darunter ändern: zwischen zwei Buchstaben arbeitet dann nur die Tastatur. */
private const val TYPING_MS = 280L

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SearchScreen(
    photos: List<Photo>,
    places: Map<Long, Place>,
    thumbUrl: (Long, Int) -> String,
    onOpen: (List<Photo>, Int) -> Unit,
    memo: SearchMemo = remember { SearchMemo() },
) {
    val query = rememberSaveable { mutableStateOf("") }
    val favorites = rememberSaveable { mutableStateOf(false) }
    val videos = rememberSaveable { mutableStateOf(false) }
    val place = rememberSaveable { mutableStateOf(false) }
    // Gewählte Vorschläge (Ort, Jahr, Zeit, Kamera) als Filter; Zeilen getrennt gespeichert.
    val picked = rememberSaveable { mutableStateOf("") }
    val columns = rememberSaveable { mutableIntStateOf(4) }
    val grid = rememberLazyGridState(cacheWindow = LazyLayoutCacheWindow(ahead = 800.dp, behind = 300.dp))
    val ask = remember { { SearchAsk(query.value, picked.value, favorites.value, videos.value, place.value) } }

    // Alles Rechnen läuft im Hintergrund. Bis das neue Verzeichnis steht (neue Fotos kamen dazu), gilt das bisherige.
    val ready by produceState(memo.ready, photos, places) {
        value = memo.ready?.takeIf { it.fits(photos, places) }
            ?: withContext(Dispatchers.Default) { SearchReady(photos, places) }.also { memo.ready = it }
    }
    val before = remember { memo.found?.takeIf { it.ask == ask() } }
    var found by remember { mutableStateOf(before) }
    LaunchedEffect(ready) {
        val now = ready ?: return@LaunchedEffect
        snapshotFlow(ask).collectLatest { a ->
            val last = found
            if (a.active && last?.ask == a && last.ready === now) return@collectLatest
            if (a.active && last?.ask?.query.orEmpty() != a.query) delay(TYPING_MS)
            found = if (!a.active) {
                if (last != null) grid.requestScrollToItem(0) // die nächste Suche beginnt oben
                null
            } else {
                val list = withContext(Dispatchers.Default) {
                    a.findIn(now.index).let { l -> if (l == last?.photos) last.photos else l.also { prepareGrid(it, columns.intValue) } }
                }
                // neue Suche: von oben; kamen nur Fotos dazu, bleibt die Stelle
                if (last != null && last.ask != a && list !== last.photos) grid.requestScrollToItem(0)
                SearchFound(a, now, list)
            }
            if (last != null && last.photos !== found?.photos) GridMemo.forget(last.photos)
            memo.found = found
        }
    }

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        contentWindowInsets = pageInsets(),
        topBar = { LargeTopAppBar(title = { Text(stringResource(R.string.tab_search)) }, scrollBehavior = scroll) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            SearchField(query)
            SearchFilters(picked, favorites, videos, place)
            SearchBody(found?.photos, found !== before, ready?.suggestions, grid, columns, thumbUrl, onOpen) { v -> picked.value = toggled(picked.value, v) }
        }
    }
}

private fun lines(raw: String) = raw.split('\n').filter(String::isNotBlank)
private fun toggled(raw: String, v: String) = lines(raw).let { if (v in it) it - v else it + v }.joinToString("\n")

/** Das Suchfeld für sich: beim Tippen wird nur dieses Feld neu gezeichnet. */
@Composable
private fun SearchField(query: MutableState<String>) {
    OutlinedTextField(
        value = query.value,
        onValueChange = { query.value = it },
        placeholder = { Text(stringResource(R.string.search_hint)) },
        leadingIcon = { Icon(Icons.Outlined.Search, null) },
        singleLine = true,
        shape = MaterialTheme.shapes.extraLarge,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    )
}

@Composable
private fun SearchFilters(picked: MutableState<String>, favorites: MutableState<Boolean>, videos: MutableState<Boolean>, place: MutableState<Boolean>) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        lines(picked.value).forEach { v -> BccFilter(true, v) { picked.value = toggled(picked.value, v) } }
        BccFilter(favorites.value, stringResource(R.string.filter_favorites)) { favorites.value = !favorites.value }
        BccFilter(videos.value, stringResource(R.string.filter_videos)) { videos.value = !videos.value }
        BccFilter(place.value, stringResource(R.string.filter_place)) { place.value = !place.value }
    }
}

/** [results] = null: noch nichts gesucht, dann die Vorschläge. [fresh] = gerade gefunden, nicht nur wieder gezeigt. */
@Composable
private fun SearchBody(
    results: List<Photo>?,
    fresh: Boolean,
    suggestions: SearchSuggestions?,
    grid: LazyGridState,
    columns: MutableIntState,
    thumbUrl: (Long, Int) -> String,
    onOpen: (List<Photo>, Int) -> Unit,
    onPick: (String) -> Unit,
) {
    when {
        results == null -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = LocalBottomSpace.current)) {
            if (suggestions != null) {
                ChipGroup(stringResource(R.string.search_places), suggestions.cities, onPick)
                ChipGroup(stringResource(R.string.search_years), remember(suggestions) { suggestions.years.map(Int::toString) }, onPick)
                ChipGroup(stringResource(R.string.search_times), TIME_WORDS, onPick)
                ChipGroup(stringResource(R.string.search_cameras), suggestions.cameras, onPick)
            }
        }
        results.isEmpty() -> EmptyState(Icons.Outlined.SearchOff, stringResource(R.string.search_none_title), stringResource(R.string.search_none_text))
        else -> PhotoGrid(results, thumbUrl, { onOpen(results, it) }, Modifier.fillMaxSize(), state = grid, columnsState = columns, staggered = fresh)
    }
}

/** Eine Zeile Vorschläge; nur die sichtbaren Chips werden gebaut. */
@Composable
private fun ChipGroup(title: String, values: List<String>, onPick: (String) -> Unit) {
    if (values.isEmpty()) return
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 20.dp, bottom = 8.dp),
    )
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(values, key = { it }) { v -> BccFilter(false, v) { onPick(v) } }
    }
}

/** Filter-Chip wie in der BCC-App: abgerundet (12 dp), gewählt mit Haken. */
@Composable
private fun BccFilter(selected: Boolean, label: String, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        shape = RoundedCornerShape(12.dp),
        leadingIcon = if (selected) ({ Icon(Icons.Filled.Check, null, Modifier.size(16.dp)) }) else null,
    )
}
