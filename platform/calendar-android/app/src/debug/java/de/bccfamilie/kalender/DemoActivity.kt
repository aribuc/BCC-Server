package de.bccfamilie.kalender

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import java.time.LocalDate
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.time.YearMonth
import java.time.ZoneId

/** Debug-only preview: month view with sample events (adb: am start -n de.bccfamilie.kalender/.DemoActivity --es theme dark). */
class DemoActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Store.init(this)
        ThemeMode.mode.value = intent.getStringExtra("theme") ?: "system"
        val z = ZoneId.systemDefault()
        val m = YearMonth.now()
        fun day(d: Int) = m.atDay(d)
        fun ms(d: LocalDate, h: Int) = d.atTime(h, 0).atZone(z).toInstant().toEpochMilli()
        fun allDay(id: String, cal: String, t: String, from: Int, days: Int) =
            Ev(id = id, calendar = cal, title = t, allDay = true, start = day(from).toEpochDay(), end = day(from).toEpochDay() + days)
        fun timed(id: String, cal: String, t: String, d: Int, h: Int) = Ev(id = id, calendar = cal, title = t, start = ms(day(d), h), end = ms(day(d), h + 1))
        val cals = listOf(
            Cal("me", "ich", "owner", "Private", PALETTE[0].second, false, emptyList(), ByteArray(0)),
            Cal("fam", "ich", "owner", "Familie", PALETTE[4].second, true, emptyList(), ByteArray(0)),
        )
        val evs = listOf(
            allDay("u", "fam", "Holiday at the sea", 3, 9), allDay("k", "me", "Conference", 17, 3), allDay("g", "fam", "Grandma's birthday", 10, 1),
            timed("z", "me", "Dentist", 4, 9), timed("t", "fam", "Gymnastics", 4, 17), timed("e", "me", "Parents' evening", 4, 19),
            timed("f", "me", "Hairdresser", 12, 10), timed("s", "fam", "Swimming", 20, 15), timed("a", "me", "Doctor", 26, 8),
            Ev(id = "w", calendar = "fam", title = "Weekend at Grandma's", start = ms(day(13), 18), end = ms(day(15), 12)),
            Ev(id = "x", calendar = "me", title = "Skiing holiday", allDay = true, start = m.atEndOfMonth().minusDays(3).toEpochDay(), end = m.atEndOfMonth().plusDays(5).toEpochDay()),
        )
        val rec = Ev(id = "r", calendar = "me", title = "Theory lesson", start = ms(day(2), 18), end = ms(day(2), 19), rrule = "FREQ=WEEKLY;COUNT=4")
        val ovr = rec.copy(id = "r2", title = "Theory lesson (moved)", rrule = null, parent = "r", orig = ms(day(9), 18), start = ms(day(10), 18), end = ms(day(10), 19))
        val s = State(loaded = true, cals = cals, events = evs + rec + ovr)
        if (intent.getBooleanExtra("syscal", false)) {
            // try the Android calendar mirror without an account: state lives in memory only
            if (Store.state.value.cals.isEmpty()) Store.state.value = s
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                SystemCal.mirror(this@DemoActivity) { ch ->
                    Store.state.value = Store.state.value.let { st ->
                        var e = st.events
                        for (x in ch) e = when (x) {
                            is Change.Put -> e.filter { it.id != x.ev.id } + x.ev
                            is Change.Del -> e.filter { it.id != x.ev.id }
                        }
                        State(loaded = true, cals = st.cals, events = e)
                    }
                }
                android.util.Log.i("SystemCal", "state: " + Store.state.value.events.joinToString { "${it.title}@${it.calendar}" })
            }
        }
        setContent {
            BccTheme {
                Surface(Modifier.fillMaxSize().statusBarsPadding(), color = MaterialTheme.colorScheme.surface) {
                    val weeks = intent.getBooleanExtra("weeks", false)
                    if (intent.getBooleanExtra("full", false)) {
                        // the real calendar screen with the sample data (state in memory only, nothing is saved)
                        Store.prefs().edit().putBoolean("weekNumbers", weeks).putBoolean("askedNotify", true).apply()
                        if (Store.state.value.cals.isEmpty()) Store.state.value = s
                        CalendarScreen(kotlinx.coroutines.flow.MutableStateFlow(null)) {}
                        return@Surface
                    }
                    if (intent.getBooleanExtra("pager", false)) {
                        // like the app: swipe months; "sheet" also opens the settings sheet (back closes it)
                        var sheet by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(intent.getBooleanExtra("sheet", false)) }
                        val pager = androidx.compose.foundation.pager.rememberPagerState(initialPage = 50) { 100 }
                        androidx.compose.foundation.pager.HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1, key = { it }) { pg ->
                            val ym = m.plusMonths((pg - 50).toLong())
                            MonthView(s.shown, ym, LocalDate.now(), { if (ym == m) LocalDate.now() else ym.atDay(1) }, weeks, false, onDay = {}, onNew = {})
                        }
                        if (sheet) SettingsSheet({ sheet = false }, {}, {}, {})
                    } else
                    MonthView(s.shown, m.plusMonths(intent.getIntExtra("plus", 0).toLong()), LocalDate.now(), { LocalDate.now() }, weekNumbers = weeks, hideWeekend = false, onDay = {}, onNew = {})
                }
            }
        }
    }
}
