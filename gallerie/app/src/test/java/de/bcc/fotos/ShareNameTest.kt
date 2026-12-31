package de.bcc.fotos

import de.bcc.fotos.data.shareName
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

/** Name suggestion for a new shared album: the same cases as the website (gallery.test.ts "share name"). */
class ShareNameTest {
    private fun d(y: Int, m: Int, day: Int) = LocalDate.of(y, m, day)

    @Test fun oneDay() = assertEquals("2. Dezember 2026", shareName(listOf(d(2026, 12, 2), d(2026, 12, 2))))
    @Test fun daysInAMonth() = assertEquals("1.–3. Dezember 2026", shareName(listOf(d(2026, 12, 3), d(2026, 12, 1))))
    @Test fun acrossMonths() = assertEquals("30. November – 2. Dezember 2026", shareName(listOf(d(2026, 11, 30), d(2026, 12, 2))))
    @Test fun acrossYears() = assertEquals("31. Dezember 2025 – 1. Januar 2026", shareName(listOf(d(2025, 12, 31), d(2026, 1, 1))))
    @Test fun empty() = assertEquals("Geteiltes Album", shareName(emptyList()))
}
