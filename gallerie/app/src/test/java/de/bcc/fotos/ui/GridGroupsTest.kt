package de.bcc.fotos.ui

import de.bcc.fotos.data.Photo
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class GridGroupsTest {
    private fun at(y: Int, m: Int, d: Int) = Photo("k$y$m$d", LocalDate.of(y, m, d).atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond(), "a.jpg", false)
    private val photos = listOf(at(2026, 12, 5), at(2026, 12, 1), at(2026, 3, 2), at(2025, 7, 7), at(2025, 1, 1))

    private fun heads(cells: List<Any>) = cells.filterIsInstance<GridCellHeader>().map { it.day.toString() + "/" + it.level }

    @Test fun levelsByColumns() {
        assertEquals(GridLevel.DAY, gridLevel(5)); assertEquals(GridLevel.MONTH, gridLevel(7)); assertEquals(GridLevel.YEAR, gridLevel(10))
    }

    @Test fun yearLevelGroupsByYear() {
        assertEquals(listOf("2026-01-01/YEAR", "2025-01-01/YEAR"), heads(gridCells(photos, GridLevel.YEAR)))
        assertEquals(listOf("2026-12-01/MONTH", "2026-03-01/MONTH", "2025-07-01/MONTH", "2025-01-01/MONTH"), heads(gridCells(photos, GridLevel.MONTH)))
        assertEquals(5 + 5, gridCells(photos, GridLevel.DAY).size)
    }

    @Test fun gridIsKeptForTheSameList() {
        val list = photos.toList()
        assertEquals(null, GridMemo.peek(list, GridLevel.DAY, true))
        val cells = gridCells(list, GridLevel.DAY)
        GridMemo.keep(list, GridLevel.DAY, true, cells)
        // back from the photo view: same list -> the grid is there at once, so the scroll position survives
        assertEquals(true, GridMemo.peek(list, GridLevel.DAY, true) === cells)
        assertEquals(null, GridMemo.peek(list, GridLevel.MONTH, true))
        assertEquals(null, GridMemo.peek(photos.toList(), GridLevel.DAY, true))     // another list (new photos) is built anew
    }
}
