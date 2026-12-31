package de.bccfamilie.kalender

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters
import kotlin.math.abs

private const val MID = 5000

private fun pageDate(view: String, start: LocalDate, page: Int): LocalDate = when (view) {
    "month" -> start.plusMonths((page - MID).toLong())
    "week" -> start.plusWeeks((page - MID).toLong())
    else -> start.plusDays((page - MID).toLong())
}

private fun monday(d: LocalDate) = d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** Works out the page of [day] in the background, with all its texts. */
internal fun preparePage(view: String, day: LocalDate, d: Shown, weekNumbers: Boolean, hideWeekend: Boolean, texts: Texts) = when (view) {
    "month" -> prepareMonth(d, YearMonth.from(day), weekNumbers, hideWeekend, texts)
    "week" -> prepareDays(d, monday(day), if (hideWeekend) 5 else 7, texts)
    else -> prepareDays(d, day, 1, texts)
}

/** Back from [day] to its month: marked is what was marked there before ([was]), not the day somebody only had a look at. */
internal fun monthDay(day: LocalDate, was: LocalDate, today: LocalDate): LocalDate {
    val ym = YearMonth.from(day)
    return listOf(was, today).firstOrNull { YearMonth.from(it) == ym } ?: ym.atDay(1)
}

/**
 * Months, weeks or days to swipe through, beginning at [start]. Only the page in view is built at once; its neighbours follow
 * one per frame as soon as nothing moves any more ([calm] = the view has faded in). So neither opening a view nor swiping has
 * to build several pages in one frame. [selected] and [now] are only read while drawing.
 */
@Composable
internal fun Pages(view: String, start: LocalDate, d: Shown, today: LocalDate, now: () -> Long, selected: () -> LocalDate, onSelected: (LocalDate) -> Unit,
                   weekNumbers: Boolean, hideWeekend: Boolean, scroll: ScrollState, calm: () -> Boolean, texts: Texts,
                   onDay: (LocalDate) -> Unit, onNew: (LocalDate) -> Unit, onSlot: (LocalDate, Int) -> Unit, onInst: (Inst) -> Unit) {
    val pager = rememberPagerState(initialPage = MID) { MID * 2 }
    LaunchedEffect(pager) {
        // currentPage (not settledPage): title and selection follow the swipe without waiting for it to end
        snapshotFlow { pager.currentPage }.collect { pg ->
            val day = pageDate(view, start, pg)
            if (pg != MID || selected() != start) onSelected(if (view == "month" && YearMonth.from(day) != YearMonth.now()) day.withDayOfMonth(1) else day)
        }
    }
    LaunchedEffect(pager, d, weekNumbers, hideWeekend, texts) {
        withFrameNanos {}       // the size of the pages is known after the first one was drawn
        withFrameNanos {}
        snapshotFlow { pager.currentPage }.collectLatest { pg ->
            withContext(Dispatchers.Default) {
                for (k in intArrayOf(1, -1, 2, -2, 3)) { ensureActive(); preparePage(view, pageDate(view, start, pg + k), d, weekNumbers, hideWeekend, texts) }
            }
        }
    }
    // neighbours that may be built: 1 = the page before, 2 = also the next one. In this order, because the hours share one scroll
    // state and the page measured last says how far it goes
    var ready by remember { mutableIntStateOf(0) }
    LaunchedEffect(pager) {
        snapshotFlow { calm() && !pager.isScrollInProgress }.collectLatest { still ->
            ready = 0
            if (still) { withFrameNanos {}; ready = 1; withFrameNanos {}; ready = 2 }
        }
    }
    HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1, key = { it }) { pg ->
        val built = remember { booleanArrayOf(false) }
        if (!built[0]) built[0] = remember {
            // as soon as it comes into view - or before, while nothing moves. Only the direct neighbours: the page after next would
            // otherwise be built and drawn in the first frame of a swipe
            derivedStateOf { abs(pg - pager.currentPage - pager.currentPageOffsetFraction) < 1f && (pg == pager.currentPage || pager.isScrollInProgress) ||
                abs(pg - pager.currentPage) <= 1 && ready >= if (pg < pager.currentPage) 1 else 2 }
        }.value
        // clip each page: bars running to the edge must not bleed into the neighbouring page
        Box(Modifier.fillMaxSize().clipToBounds()) {
            if (built[0]) {
                val day = remember { pageDate(view, start, pg) }
                when (view) {
                    "month" -> {
                        val ym = remember { YearMonth.from(day) }
                        // each page knows its own highlighted day, so nothing jumps in after the swipe; and only the page where it changes is drawn again
                        val marked = remember(today) {
                            derivedStateOf { selected().takeIf { YearMonth.from(it) == ym } ?: if (YearMonth.from(today) == ym) today else ym.atDay(1) }
                        }
                        MonthView(d, ym, today, { marked.value }, weekNumbers, hideWeekend, onDay, onNew, texts,
                            still = { pg == pager.currentPage && calm() && !pager.isScrollInProgress })
                    }
                    "week" -> TimeGrid(d, remember { monday(day) }, if (hideWeekend) 5 else 7, today, now, scroll, weekNumbers, onDay, onSlot, onInst, texts)
                    else -> TimeGrid(d, day, 1, today, now, scroll, weekNumbers, {}, onSlot, onInst, texts)
                }
            }
        }
    }
}
