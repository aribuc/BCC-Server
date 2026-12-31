package de.bccfamilie.kalender

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp

/** The fonts of the views; the colour is only chosen when drawing. */
internal enum class Font { WEEKDAY, WEEKDAY_WIDE, DATE, SMALL, SMALL_WIDE, MORE, DAY, DAY_OUTSIDE, BAR, CHIP, EVENT, EVENT_TIME, ROW, ROW_TIME }

/**
 * Measured texts, kept for all pages. A calendar page is full of small texts, and measuring them is most of the work of showing
 * it - but they are the same ones again and again. Also for background threads: the texts of the next pages can be measured
 * before they come into view.
 */
@Stable
internal class Texts(t: Typography, base: TextStyle, val density: Density, private val fonts: FontFamily.Resolver) {
    private data class Key(val text: String, val font: Font, val size: Constraints, val lines: Int, val dots: Boolean)

    private val styles = Font.entries.associateWith {
        when (it) {
            Font.WEEKDAY -> t.labelMedium
            Font.WEEKDAY_WIDE -> t.labelMedium.copy(textAlign = TextAlign.Center)
            Font.DATE, Font.ROW -> t.titleMedium
            Font.SMALL -> base.copy(fontSize = 10.sp)
            Font.SMALL_WIDE -> base.copy(fontSize = 10.sp, textAlign = TextAlign.Center)
            Font.MORE -> base.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium)
            Font.DAY -> base.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Font.DAY_OUTSIDE -> base.copy(fontSize = 12.sp, fontWeight = FontWeight.Normal)
            Font.BAR -> base.copy(fontSize = 10.sp, lineHeight = 12.sp)
            Font.CHIP -> base.copy(fontSize = 12.sp, lineHeight = 14.sp)
            Font.EVENT -> base.copy(fontSize = 12.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium)
            Font.EVENT_TIME -> base.copy(fontSize = 11.sp, lineHeight = 13.sp)
            Font.ROW_TIME -> t.bodyMedium
        }
    }
    private val measurer = TextMeasurer(fonts, density, LayoutDirection.Ltr, cacheSize = 0)
    private val kept = object : LinkedHashMap<Key, TextLayoutResult>(256, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, TextLayoutResult>?) = size > 800
    }

    /** Laid out like a Text() with these limits in px ([exact]: as wide as [width], for centered texts). */
    fun get(text: String, font: Font, width: Int, height: Int = Constraints.Infinity, lines: Int = Int.MAX_VALUE, dots: Boolean = false, exact: Boolean = false): TextLayoutResult {
        val w = width.coerceAtLeast(0)
        val key = Key(text, font, Constraints(if (exact) w else 0, w, 0, if (height == Constraints.Infinity) height else height.coerceAtLeast(0)), lines, dots)
        synchronized(kept) { kept[key] }?.let { if (!it.multiParagraph.intrinsics.hasStaleResolvedFonts) return it }
        return measurer.measure(text, styles.getValue(font), if (dots) TextOverflow.Ellipsis else TextOverflow.Clip,
            softWrap = lines > 1 || dots, maxLines = lines, constraints = key.size)
            .also { synchronized(kept) { kept[key] = it } }
    }

    /** Size of the pages on this screen in px (0 before the first one), to measure the texts of the next ones in advance. */
    @Volatile var pageW = 0
    @Volatile var pageH = 0
}

@Composable
internal fun rememberTexts(): Texts {
    val t = MaterialTheme.typography
    val base = LocalTextStyle.current
    val density = LocalDensity.current
    val fonts = LocalFontFamilyResolver.current
    return remember(t, base, density, fonts) { Texts(t, base, density, fonts) }
}
