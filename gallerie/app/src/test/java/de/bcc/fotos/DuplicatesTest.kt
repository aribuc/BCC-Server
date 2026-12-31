package de.bcc.fotos

import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.extraCopies
import de.bcc.fotos.data.sameNameGroups
import org.junit.Assert.assertEquals
import org.junit.Test

class DuplicatesTest {
    @Test
    fun keepsOnePerGroupAndPrefersFavorite() {
        val a = NasMedia(id = 1, path = "Fotos/a.jpg", sha256 = "x", added = 1)
        val b = NasMedia(id = 2, path = "Fotos/2020/a.jpg", sha256 = "x", added = 2, favorite = true)
        val c = NasMedia(id = 3, path = "Fotos/c.jpg", sha256 = "x", added = 3)
        val single = NasMedia(id = 4, path = "Fotos/d.jpg", sha256 = "y")
        val noSha = NasMedia(id = 5, path = "Fotos/e.jpg")
        assertEquals(listOf(1L, 3L), extraCopies(listOf(a, b, c, single, noSha, noSha.copy(id = 6))).map { it.id })
    }

    @Test
    fun familyCopiesAreNotDuplicates() {
        val mine = NasMedia(id = 1, path = "Fotos/a.jpg", space = "home", sha256 = "x")
        val family = NasMedia(id = 2, path = "Familie/a.jpg", space = "family", sha256 = "x")
        assertEquals(emptyList<NasMedia>(), extraCopies(listOf(mine, family)))
    }

    @Test
    fun sameNameDifferentContentPerSpace() {
        val a = NasMedia(id = 1, path = "Galerie/2024/IMG_1.jpg", space = "own", sha256 = "x", mtime = 1)
        val b = NasMedia(id = 2, path = "Handy-Backup/IMG_1.jpg", space = "own", sha256 = "y", mtime = 2)
        val sameContent = NasMedia(id = 3, path = "Galerie/IMG_2.jpg", space = "own", sha256 = "z")
        val sameContent2 = NasMedia(id = 4, path = "Alt/IMG_2.jpg", space = "own", sha256 = "z")
        val otherSpace = NasMedia(id = 5, path = "Familie/IMG_1.jpg", space = "family", sha256 = "q")
        val caseDiff = NasMedia(id = 6, path = "Galerie/img_1.jpg", space = "own", sha256 = "w")
        assertEquals(listOf(listOf(2L, 1L)), sameNameGroups(listOf(a, b, sameContent, sameContent2, otherSpace, caseDiff)).map { g -> g.map { it.id } })
    }
}
