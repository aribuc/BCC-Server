package de.bccfamilie.kalender

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sign

val DE: Locale = Locale.GERMAN

object Fmt {
    val time: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", DE)
    val dayLong: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, d. MMMM yyyy", DE)
    val dayShort: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE, d. MMM", DE)
    val month: DateTimeFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", DE)
    val zone: ZoneId get() = ZoneId.systemDefault()

    fun ms(d: LocalDate): Long = d.atStartOfDay(zone).toInstant().toEpochMilli()
    fun day(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    fun t(ms: Long): String = Instant.ofEpochMilli(ms).atZone(zone).let { two(it.hour) + ":" + two(it.minute) }
    private fun two(n: Int) = if (n < 10) "0$n" else "$n"
    private val weekdays = DayOfWeek.entries.map { it.getDisplayName(TextStyle.SHORT, DE).trimEnd('.') }
    fun weekday(d: DayOfWeek) = weekdays[d.ordinal]

    private val dayYear = DateTimeFormatter.ofPattern("EEE, d. MMM yyyy", DE)

    /** "Heute", "Morgen", "Mo., 24. Nov." */
    fun relDay(d: LocalDate, today: LocalDate = LocalDate.now()): String = when (d) {
        today -> "Heute"
        today.plusDays(1) -> "Morgen"
        today.minusDays(1) -> "Gestern"
        else -> d.format(if (d.year == today.year) dayShort else dayYear)
    }

    /** When an instance is, in words (for the detail sheet and lists). */
    fun span(i: Inst): String {
        val sd = i.startDay()
        val ed = i.endDay()
        return if (i.allDay) {
            if (sd == ed) sd.format(dayLong) + " · ganztägig" else sd.format(dayShort) + " – " + ed.format(dayShort) + " · ganztägig"
        } else if (sd == ed) sd.format(dayLong) + "\n" + t(i.start) + " – " + t(i.end)
        else sd.format(dayShort) + ", " + t(i.start) + " – " + ed.format(dayShort) + ", " + t(i.end)
    }

    fun title(view: String, d: LocalDate): String = when (view) {
        "week" -> {
            val a = d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            val b = a.plusDays(6)
            if (a.month == b.month) a.format(month)
            else a.format(DateTimeFormatter.ofPattern(if (a.year == b.year) "MMM" else "MMM yyyy", DE)) + " – " + b.format(DateTimeFormatter.ofPattern("MMM yyyy", DE))
        }
        else -> d.format(month)
    }.replaceFirstChar { it.uppercase() }
}

private fun weekNo(d: LocalDate) = d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
private val Ev.name get() = title.ifBlank { "(Ohne Titel)" }

// The month, week and day pages are drawn in one go instead of being built from hundreds of small elements: a page has to be
// there within a few milliseconds while a finger is swiping. Only what can be tapped is an element of its own.

/** [total] px in [n] equal parts, whole px like Row and Column make them with weight(1f). */
internal fun shares(total: Int, n: Int): IntArray {
    val part = (total / n.toFloat()).roundToInt()
    var rest = total - part * n
    return IntArray(n) { val one = rest.sign; rest -= one; maxOf(0, part + one) }
}

/** Where each of these parts begins. */
private fun starts(from: Int, parts: IntArray): IntArray {
    val out = IntArray(parts.size)
    var x = from
    for (k in parts.indices) { out[k] = x; x += parts[k] }
    return out
}

/** Where something of the size [inner] begins, centered in [outer]. */
private fun centered(outer: Int, inner: Int): Int = ((outer - inner) / 2f).roundToInt()

// ---------------------------------------------------------------- month
/** A bar of the month view in px. */
private class Bar(val seg: Seg, val x: Float, val y: Float, val w: Float, val h: Float, val text: TextLayoutResult) {
    /** Round only at the end where the event really begins or ends. */
    fun shape(r: Float): Path {
        val a = if (seg.contLeft) CornerRadius.Zero else CornerRadius(r)
        val b = if (seg.contRight) CornerRadius.Zero else CornerRadius(r)
        return Path().apply { addRoundRect(RoundRect(x, y, x + w, y + h, a, b, b, a)) }
    }
}

/** "+3" */
private class More(val x: Float, val y: Float, val text: TextLayoutResult)

/** Where the days of a month page are: the weeks share the height, the days of the week the width. */
private class MonthGrid(private val texts: Texts, private val width: Int, height: Int, rows: Int, private val cols: Int, weekNumbers: Boolean) : Density by texts.density {
    private val sideDp = if (weekNumbers) 22.dp else 0.dp
    val side = sideDp.roundToPx()
    val colW = shares(width - side, cols)
    val colX = starts(side, colW)
    val names = List(cols) { texts.get(Fmt.weekday(DayOfWeek.of(it + 1)), Font.WEEKDAY_WIDE, colW[it], exact = true) }
    val namesH = names[0].size.height + 2 * 4.dp.roundToPx()
    val top = namesH + 1.dp.roundToPx()
    val rowH = shares(height - top, rows)
    val rowY = starts(top, rowH)

    /** The bars of a week and what has no room ("+n"). */
    fun bars(row: Int, segs: List<Seg>): Pair<List<Bar>, List<More>> {
        val dayW = (width.toDp() - sideDp) / cols
        val lane = 17.dp
        val first = 27.dp
        val room = ((rowH[row].toDp() - first - 2.dp) / lane).toInt().coerceAtLeast(0)
        val (shown, hidden) = MonthLayout.fit(segs, cols, room)
        val h = (lane - 2.dp).roundToPx()
        val bars = shown.map { s ->
            val left = if (s.contLeft) 0.dp else 2.dp
            val right = if (s.contRight) 0.dp else 3.dp
            val w = (dayW * (s.to - s.from + 1) - left - right).roundToPx().coerceIn(0, width)
            Bar(s, (sideDp + dayW * s.from + left).roundToPx().toFloat(), rowY[row] + (first + lane * s.lane).roundToPx().toFloat(), w.toFloat(), h.toFloat(),
                texts.get((if (s.contLeft) "‹ " else "") + s.i.ev.name, Font.BAR, w - 2 * 3.dp.roundToPx(), h, lines = 1))
        }
        val y = rowY[row] + (first + lane * (room - 1).coerceAtLeast(0)).roundToPx().toFloat()
        val more = hidden.indices.filter { hidden[it] > 0 }.map {
            More((sideDp + dayW * it + 4.dp).roundToPx().toFloat(), y, texts.get("+${hidden[it]}", Font.MORE, width, rowH[row]))
        }
        return bars to more
    }
}

/** Works out a month page and measures its texts in advance, on a background thread. */
internal fun prepareMonth(d: Shown, month: YearMonth, weekNumbers: Boolean, hideWeekend: Boolean, texts: Texts) {
    val m = d.month(month, hideWeekend)
    if (texts.pageW <= 0) return
    val g = MonthGrid(texts, texts.pageW, texts.pageH, m.weeks, if (hideWeekend) 5 else 7, weekNumbers)
    m.segs.forEachIndexed { r, segs -> g.bars(r, segs) }
}

/** [selected] is only read while drawing: marking another day doesn't rebuild the page. [still] = nobody is swiping and this page is in view. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MonthView(d: Shown, month: YearMonth, today: LocalDate, selected: () -> LocalDate, weekNumbers: Boolean, hideWeekend: Boolean,
                       onDay: (LocalDate) -> Unit, onNew: (LocalDate) -> Unit, texts: Texts = rememberTexts(), still: () -> Boolean = { true }) {
    val m = remember(d, month, hideWeekend) { d.month(month, hideWeekend) }
    val cols = if (hideWeekend) 5 else 7
    val cs = MaterialTheme.colorScheme
    val latest by rememberUpdatedState(m)
    // one empty field per day: for fingers, keyboard and screen readers
    val fields = remember(m.first, m.weeks, cols, onDay, onNew) {
        List(m.weeks * cols) { k ->
            val day = m.first.plusDays(k / cols * 7L + k % cols)
            Modifier.semantics {
                text = AnnotatedString("${day.dayOfMonth}")
                val names = latest.segs.getOrNull(k / cols).orEmpty().filter { k % cols in it.from..it.to }.map { it.i.ev.name }
                contentDescription = (listOf(day.format(Fmt.dayLong)) + names).joinToString(", ")
            }.combinedClickable(onLongClick = { onNew(day) }, onClick = { onDay(day) })
        }
    }
    // all fields at once take longer than a frame lasts and nobody sees them: they follow week by week when the page stands still
    var touchable by remember(fields) { mutableIntStateOf(0) }
    LaunchedEffect(fields) {
        while (touchable < fields.size) { snapshotFlow { still() }.first { it }; withFrameNanos {}; touchable += cols }
    }
    Box(Modifier.fillMaxSize().drawWithCache {
        val g = MonthGrid(texts, size.width.toInt(), size.height.toInt(), m.weeks, cols, weekNumbers)
        val rows = m.segs.mapIndexed { r, segs -> g.bars(r, segs) }
        val r = 4.dp.toPx()
        val shapes = rows.flatMap { it.first }.filter { it.seg.contLeft != it.seg.contRight }.associateWith { it.shape(r) }
        val days = List(m.weeks * cols) { m.first.plusDays(it / cols * 7L + it % cols) }
        val round = 22.dp.roundToPx()
        val numbers = days.map { texts.get("${it.dayOfMonth}", if (it == today || it.month == month.month) Font.DAY else Font.DAY_OUTSIDE, round, round) }
        val weekY = 7.dp.roundToPx()
        val weekNos = if (weekNumbers) List(m.weeks) { texts.get("${weekNo(m.first.plusDays(it * 7L))}", Font.SMALL_WIDE, g.side, g.rowH[it] - weekY, exact = true) } else emptyList()
        val line = 1.dp.toPx()
        onDrawWithContent {
            val sel = selected()
            g.names.forEachIndexed { c, t -> drawText(t, cs.onSurfaceVariant, Offset(g.colX[c].toFloat(), 4.dp.roundToPx().toFloat())) }
            drawLine(cs.outlineVariant, Offset(0f, g.namesH + line / 2), Offset(size.width, g.namesH + line / 2), line)
            // the days
            drawRect(cs.surface, Offset(g.side.toFloat(), g.top.toFloat()), Size(size.width - g.side, size.height - g.top))
            days.forEachIndexed { k, day ->
                val color = if (day == sel) cs.secondaryContainer.copy(alpha = .55f) else if (day.month != month.month) cs.surfaceContainerHigh else return@forEachIndexed
                drawRect(color, Offset(g.colX[k % cols].toFloat(), g.rowY[k / cols].toFloat()), Size(g.colW[k % cols].toFloat(), g.rowH[k / cols].toFloat()))
            }
            for (w in 0 until m.weeks) {
                val y = g.rowY[w] + g.rowH[w] - line / 2
                drawLine(cs.outlineVariant, Offset(g.side.toFloat(), y), Offset(size.width, y), line)
            }
            for (c in 0 until cols - 1) {
                val x = g.colX[c] + g.colW[c] - line / 2
                drawLine(cs.outlineVariant, Offset(x, g.top.toFloat()), Offset(x, size.height), line)
            }
            weekNos.forEachIndexed { w, t -> drawText(t, cs.outline, Offset(0f, (g.rowY[w] + weekY).toFloat())) }
            days.forEachIndexed { k, day ->
                val x = g.colX[k % cols] + centered(g.colW[k % cols], round)
                val y = g.rowY[k / cols] + 3.dp.roundToPx()
                if (day == today) drawCircle(cs.primary, round / 2f, Offset(x + round / 2f, y + round / 2f))
                val t = numbers[k]
                drawText(t, if (day == today) cs.onPrimary else if (day.month != month.month) cs.outline else cs.onSurface,
                    Offset((x + centered(round, t.size.width)).toFloat(), (y + centered(round, t.size.height)).toFloat()))
            }
            drawContent()       // a touched day lights up below the bars
            rows.forEachIndexed { w, (bars, more) ->
                clipRect(0f, g.rowY[w].toFloat(), size.width, (g.rowY[w] + g.rowH[w]).toFloat()) {
                    for (b in bars) {
                        val s = b.seg
                        val col = Color(d.colorOf(s.i.ev))
                        val timed = !s.i.allDay && s.to == s.from && !s.contLeft && !s.contRight
                        val fill = if (timed) col.copy(alpha = .22f) else col
                        val shape = shapes[b]
                        if (shape != null) drawPath(shape, fill)
                        else drawRoundRect(fill, Offset(b.x, b.y), Size(b.w, b.h), if (s.contLeft) CornerRadius.Zero else CornerRadius(r))
                        drawText(b.text, if (timed) cs.onSurface else onColor(col), Offset(b.x + 3.dp.roundToPx(), b.y + centered(b.h.toInt(), b.text.size.height)))
                    }
                    for (n in more) drawText(n.text, cs.onSurfaceVariant, Offset(n.x, n.y))
                }
            }
        }
    }) {
        // on a layer of their own: neither new fields nor a lit up one draw the month again
        Layout({ for (k in 0 until touchable) Spacer(fields[k]) }, Modifier.fillMaxSize().graphicsLayer {}) { parts, c ->
            texts.pageW = c.maxWidth
            texts.pageH = c.maxHeight
            val g = MonthGrid(texts, c.maxWidth, c.maxHeight, m.weeks, cols, weekNumbers)
            val placed = parts.mapIndexed { k, p -> p.measure(Constraints.fixed(g.colW[k % cols], g.rowH[k / cols])) }
            layout(c.maxWidth, c.maxHeight) { placed.forEachIndexed { k, p -> p.place(g.colX[k % cols], g.rowY[k / cols]) } }
        }
    }
}

// ---------------------------------------------------------------- week / day
private val HOUR: Dp = 52.dp
private val GUTTER = 44.dp
private val CHIP = RoundedCornerShape(4.dp)
private val BLOCK = RoundedCornerShape(6.dp)
private val ROW = RoundedCornerShape(16.dp)

/** How high an event is in the day column. */
private fun heightOf(s: Slot, day: DayData): Dp = (HOUR * ((minOf(s.i.end, day.end) - maxOf(s.i.start, day.start)) / 3_600_000f)).coerceAtLeast(18.dp)

/** Title and, with enough room, time and place of an event in a day column; [width] x [height] px are inside its border. */
private fun blockTexts(s: Slot, day: DayData, width: Int, height: Int, texts: Texts): Pair<TextLayoutResult, TextLayoutResult?> = with(texts.density) {
    val h = heightOf(s, day)
    val w = width - 2 * 4.dp.roundToPx()
    val room = height - 2 * 2.dp.roundToPx()
    val title = texts.get(s.i.ev.name, Font.EVENT, w, room, if (h > 40.dp) 2 else 1, dots = true)
    title to if (h <= 34.dp) null else texts.get(Fmt.t(s.i.start) + " – " + Fmt.t(s.i.end) + (if (s.i.ev.loc.isNotBlank()) ", " + s.i.ev.loc else ""),
        Font.EVENT_TIME, w, room - title.size.height, 1, dots = true)
}

/** Works out a week or day page and measures its texts in advance, on a background thread. */
internal fun prepareDays(d: Shown, first: LocalDate, n: Int, texts: Texts) {
    val days = d.days(first, n)
    if (texts.pageW <= 0) return
    with(texts.density) {
        val colW = shares(texts.pageW - GUTTER.roundToPx(), n)
        for ((k, day) in days.withIndex()) for (s in day.timed)
            blockTexts(s, day, (colW[k].toDp() / s.cols).roundToPx() - 1.dp.roundToPx() - 2.dp.roundToPx(), heightOf(s, day).roundToPx() - 1.dp.roundToPx(), texts)
    }
}

/** [n] days side by side, from [first] on. [now] is only read while drawing (the red line moves on by itself). */
@Composable
internal fun TimeGrid(d: Shown, first: LocalDate, n: Int, today: LocalDate, now: () -> Long, scroll: ScrollState, weekNumbers: Boolean,
                      onHeader: (LocalDate) -> Unit, onSlot: (LocalDate, Int) -> Unit, onInst: (Inst) -> Unit, texts: Texts = rememberTexts()) {
    val days = remember(d, first, n) { d.days(first, n) }
    Column(Modifier.fillMaxSize()) {
        DayNames(days, today, weekNumbers, texts, onHeader)
        // all-day and multi-day events
        if (days.any { it.long.isNotEmpty() }) {
            Row(Modifier.fillMaxWidth().heightIn(max = 96.dp).verticalScroll(rememberScrollState())) {
                Spacer(Modifier.width(GUTTER))
                for (x in days) Column(Modifier.weight(1f).padding(horizontal = 1.dp)) {
                    for (i in x.long) Chip(i, Color(d.colorOf(i.ev)), if (n > 1) Font.BAR else Font.CHIP, texts) { onInst(i) }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.fillMaxSize().verticalScroll(scroll)) { Hours(d, days, today, now, texts, onSlot, onInst) }
    }
}

/** Weekday and date above each column. */
@Composable
private fun DayNames(days: List<DayData>, today: LocalDate, weekNumbers: Boolean, texts: Texts, onHeader: (LocalDate) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Layout({
        for (x in days) Spacer(Modifier.semantics { text = AnnotatedString("${x.day.dayOfMonth}"); contentDescription = x.day.format(Fmt.dayLong) }.clickable { onHeader(x.day) })
    }, Modifier.fillMaxWidth().padding(vertical = 4.dp).drawWithCache {
        val gutter = GUTTER.roundToPx()
        val colW = shares(size.width.toInt() - gutter, days.size)
        val colX = starts(gutter, colW)
        val round = 30.dp.roundToPx()
        val names = days.mapIndexed { k, x -> texts.get(Fmt.weekday(x.day.dayOfWeek), Font.WEEKDAY, colW[k]) }
        val dates = days.map { texts.get("${it.day.dayOfMonth}", Font.DATE, round, round) }
        val week = if (weekNumbers) texts.get("KW ${weekNo(days.first().day)}", Font.SMALL, gutter) else null
        onDrawWithContent {
            week?.let { drawText(it, cs.outline, Offset(centered(gutter, it.size.width).toFloat(), 0f)) }
            days.forEachIndexed { k, x ->
                val mark = x.day == today
                val name = names[k]
                val date = dates[k]
                drawText(name, if (mark) cs.primary else cs.onSurfaceVariant, Offset((colX[k] + centered(colW[k], name.size.width)).toFloat(), 0f))
                val left = colX[k] + centered(colW[k], round)
                if (mark) drawCircle(cs.primary, round / 2f, Offset(left + round / 2f, name.size.height + round / 2f))
                drawText(date, if (mark) cs.onPrimary else cs.onSurface,
                    Offset((left + centered(round, date.size.width)).toFloat(), (name.size.height + centered(round, date.size.height)).toFloat()))
            }
            drawContent()
        }
    }) { parts, c ->
        texts.pageW = c.maxWidth
        val gutter = GUTTER.roundToPx()
        val colW = shares(c.maxWidth - gutter, days.size)
        val colX = starts(gutter, colW)
        val h = texts.get(Fmt.weekday(DayOfWeek.MONDAY), Font.WEEKDAY, colW[0]).size.height + 30.dp.roundToPx()
        val placed = parts.mapIndexed { k, p -> p.measure(Constraints.fixed(colW[k], h)) }
        layout(c.maxWidth, h) { placed.forEachIndexed { k, p -> p.place(colX[k], 0) } }
    }
}

/** An all-day event above the day columns. */
@Composable
private fun Chip(i: Inst, color: Color, font: Font, texts: Texts, onClick: () -> Unit) {
    Layout(Modifier.semantics { text = AnnotatedString(i.ev.name) }.clickable(onClick = onClick).padding(vertical = 1.dp).clip(CHIP).background(color).drawBehind {
        val x = 3.dp.roundToPx()
        drawText(texts.get(i.ev.name, font, size.width.toInt() - 2 * x, lines = 1), onColor(color), Offset(x.toFloat(), 1.dp.roundToPx().toFloat()))
    }) { _, c -> layout(c.maxWidth, texts.get(i.ev.name, font, c.maxWidth - 2 * 3.dp.roundToPx(), lines = 1).size.height + 2 * 1.dp.roundToPx()) {} }
}

/** The day columns from midnight to midnight; a tap on a free hour makes a new event. */
@Composable
private fun Hours(d: Shown, days: List<DayData>, today: LocalDate, now: () -> Long, texts: Texts, onSlot: (LocalDate, Int) -> Unit, onInst: (Inst) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val slots = remember(days) { days.flatMapIndexed { k, x -> x.timed.map { k to it } } }
    Layout({ for ((k, s) in slots) Block(s, days[k], Color(d.colorOf(s.i.ev)), texts, onInst) }, Modifier.fillMaxWidth().pointerInput(days, onSlot) {
        detectTapGestures { o ->
            val gutter = GUTTER.roundToPx()
            val k = starts(gutter, shares(size.width - gutter, days.size)).indexOfLast { it <= o.x }
            if (k >= 0) onSlot(days[k].day, (o.y / HOUR.toPx()).toInt().coerceIn(0, 23))
        }
    }.drawWithCache {
        val gutter = GUTTER.roundToPx()
        val colW = shares(size.width.toInt() - gutter, days.size)
        val colX = starts(gutter, colW)
        val names = List(24) { texts.get(if (it < 10) "0$it:00" else "$it:00", Font.SMALL, gutter - 6.dp.roundToPx()) }
        val soft = cs.outlineVariant.copy(alpha = .6f)
        val line = 1.dp.toPx()
        val k = days.indexOfFirst { it.day == today }
        onDrawWithContent {
            for (h in 1 until 24) {
                val t = names[h]
                drawText(t, cs.onSurfaceVariant, Offset((gutter - 6.dp.roundToPx() - t.size.width).toFloat(), (h * HOUR.roundToPx() + (-7).dp.roundToPx()).toFloat()))
                val y = (HOUR * h).roundToPx() + line / 2
                drawLine(soft, Offset(gutter.toFloat(), y), Offset(size.width, y), line)
            }
            for (x in colX) drawRect(soft, Offset(x.toFloat(), 0f), Size(1.dp.roundToPx().toFloat(), (HOUR * 24).roundToPx().toFloat()))
            drawContent()
            if (k >= 0) {
                val y = HOUR * ((now() - days[k].start) / 3_600_000f)
                drawRect(cs.error, Offset(colX[k].toFloat(), (y - 1.dp).roundToPx().toFloat()), Size(colW[k].toFloat(), 2.dp.roundToPx().toFloat()))
                val round = 10.dp.roundToPx() / 2f
                drawCircle(cs.error, round, Offset(colX[k] + (-4).dp.roundToPx() + round, (y - 5.dp).roundToPx() + round))
            }
        }
    }) { parts, c ->
        val gutter = GUTTER.roundToPx()
        val colW = shares(c.maxWidth - gutter, days.size)
        val colX = starts(gutter, colW)
        val placed = parts.mapIndexed { p, part ->
            val (k, s) = slots[p]
            part.measure(Constraints.fixed((colW[k].toDp() / s.cols).roundToPx(), heightOf(s, days[k]).roundToPx()))
        }
        layout(c.maxWidth, maxOf(c.minHeight, 24 * HOUR.roundToPx())) {
            placed.forEachIndexed { p, part ->
                val (k, s) = slots[p]
                part.place(colX[k] + (colW[k].toDp() / s.cols * s.col).roundToPx(), (HOUR * ((maxOf(s.i.start, days[k].start) - days[k].start) / 3_600_000f)).roundToPx())
            }
        }
    }
}

/** An event in a day column. */
@Composable
private fun Block(s: Slot, day: DayData, color: Color, texts: Texts, onInst: (Inst) -> Unit) {
    val i = s.i
    Spacer(Modifier.padding(start = 1.dp, end = 2.dp, bottom = 1.dp).clip(BLOCK).background(color).border(0.5.dp, MaterialTheme.colorScheme.surface, BLOCK)
        .semantics { text = AnnotatedString("${i.ev.name}, ${Fmt.t(i.start)} – ${Fmt.t(i.end)}" + if (i.ev.loc.isNotBlank()) ", ${i.ev.loc}" else "") }
        .clickable { onInst(i) }.drawWithCache {
            val (title, time) = blockTexts(s, day, size.width.toInt(), size.height.toInt(), texts)
            val x = 4.dp.roundToPx().toFloat()
            val y = 2.dp.roundToPx().toFloat()
            onDrawBehind {
                drawText(title, onColor(color), Offset(x, y))
                time?.let { drawText(it, onColor(color), Offset(x, y + title.size.height)) }
            }
        })
}

// ---------------------------------------------------------------- agenda / search results
/** An event in a list: calendar colour, title, time and place. */
@Composable
private fun InstRow(d: Shown, i: Inst, texts: Texts, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val col = Color(d.colorOf(i.ev))
    val ink = LocalContentColor.current
    val soft = MaterialTheme.colorScheme.onSurfaceVariant
    val sub = remember(i) { listOf(if (i.allDay) "Ganztägig" else Fmt.t(i.start) + " – " + Fmt.t(i.end), i.ev.loc).filter { it.isNotBlank() }.joinToString(" · ") }
    fun title(width: Int) = texts.get(i.ev.name, Font.ROW, width, lines = 1, dots = true)
    fun time(width: Int) = texts.get(sub, Font.ROW_TIME, width, lines = 1, dots = true)
    Layout(modifier.fillMaxWidth().clip(ROW).semantics { text = AnnotatedString("${i.ev.name}, $sub") }.clickable(onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 10.dp).drawBehind {
            val x = 4.dp.roundToPx() + 12.dp.roundToPx()
            val a = title(size.width.toInt() - x)
            val b = time(size.width.toInt() - x)
            val h = size.height.toInt()
            drawRoundRect(col, Offset(0f, centered(h, 36.dp.roundToPx()).toFloat()), Size(4.dp.roundToPx().toFloat(), 36.dp.roundToPx().toFloat()), CornerRadius(2.dp.toPx()))
            val y = centered(h, a.size.height + b.size.height)
            drawText(a, ink, Offset(x.toFloat(), y.toFloat()))
            drawText(b, soft, Offset(x.toFloat(), (y + a.size.height).toFloat()))
        }) { _, c ->
        val w = c.maxWidth - 4.dp.roundToPx() - 12.dp.roundToPx()
        layout(c.maxWidth, maxOf(36.dp.roundToPx(), title(w).size.height + time(w).size.height)) {}
    }
}

/** Days with their events, from `from` on. */
@Composable
internal fun AgendaView(d: Shown, from: LocalDate, today: LocalDate, texts: Texts = rememberTexts(), onInst: (Inst) -> Unit) {
    var days by remember(from) { mutableIntStateOf(90) }
    val list = remember(d, from, days) { d.list(from, days) }
    val scope = rememberCoroutineScope()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 96.dp)) {
        if (list.isEmpty()) item {
            Text("Keine Termine", Modifier.fillMaxWidth().padding(48.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (x in list) {
            item(key = "h${x.day}", contentType = "day") {
                Text(Fmt.relDay(x.day, today).let { if (it == "Heute" || it == "Morgen") it + " · " + x.day.format(Fmt.dayShort) else it },
                    Modifier.padding(start = 12.dp, top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall,
                    color = if (x.day == today) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(x.events, key = { "${x.day}/${it.key}" }, contentType = { "event" }) { i -> InstRow(d, i, texts, Modifier.animateItem()) { onInst(i) } }
        }
        item(key = "more") {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                TextButton(onClick = {
                    val more = days + 180
                    scope.launch { withContext(Dispatchers.Default) { d.list(from, more) }; days = more }
                }) { Text("Weitere ${if (days < 365) "Monate" else "Termine"} laden") }
            }
        }
    }
}

/** Search across all calendars (one year back, two ahead), in the background and after a short pause: typing never waits for it. */
@Composable
internal fun SearchResults(d: Shown, query: () -> String, today: LocalDate, texts: Texts = rememberTexts(), onInst: (Inst) -> Unit) {
    var found by remember { mutableStateOf("" to emptyList<Inst>()) }      // the words, and what was found for them
    LaunchedEffect(d, today) {
        launch(Dispatchers.Default) { d.prepareSearch(today) }
        snapshotFlow { query().trim() }.collectLatest { q ->
            if (q.isNotEmpty() && found.first.isNotEmpty()) delay(120)
            found = q to withContext(Dispatchers.Default) { d.search(q, today) }
        }
    }
    val (words, list) = found
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(8.dp)) {
        if (words.isNotEmpty() && list.isEmpty()) item {
            Text("Nichts gefunden", Modifier.fillMaxWidth().padding(48.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(list, key = { it.key }) { i ->
            Column(Modifier.animateItem()) {
                Text(Fmt.relDay(i.startDay(d.zone), today), Modifier.padding(start = 12.dp, top = 8.dp), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                InstRow(d, i, texts) { onInst(i) }
            }
        }
    }
}
