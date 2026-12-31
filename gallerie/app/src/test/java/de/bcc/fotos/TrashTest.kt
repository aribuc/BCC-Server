package de.bcc.fotos

import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.NasTrash
import de.bcc.fotos.data.PhoneTrash
import de.bcc.fotos.data.SPACE_FAMILY
import de.bcc.fotos.data.TRASH_SECONDS
import de.bcc.fotos.data.joinTrash
import de.bcc.fotos.data.newFolderPath
import de.bcc.fotos.data.targetFolders
import de.bcc.fotos.data.unhashed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Trash of phone and NAS as one list. */
class TrashTest {
    private val now = 1_800_000_000L
    private val day = 24 * 3600L

    private fun file(id: Long, video: Boolean = false, size: Long = 1000, path: String = "DCIM/Camera/") = LocalMedia(
        id = id, name = if (video) "VID_$id.mp4" else "IMG_$id.jpg", video = video, dateTaken = (now - 100 * day) * 1000,
        modified = now - 100 * day, size = size, mime = if (video) "video/mp4" else "image/jpeg", folder = path.trimEnd('/').substringAfterLast('/'), path = path,
    )
    /** Deleted [ago] seconds ago. */
    private fun phone(id: Long, ago: Long, video: Boolean = false, ms: Long = 0) = PhoneTrash(file(id, video), now - ago + TRASH_SECONDS, ms)
    private fun nas(id: Long, sha: String?, ago: Long, space: String = "own", secs: Double? = null) =
        NasTrash("n$id", NasMedia(id = id, name = "IMG_$id.jpg", sha256 = sha, space = space, duration = secs), now - ago, now - ago + TRASH_SECONDS)
    private fun sha(vararg p: Pair<PhoneTrash, String>) = p.associate { (f, s) -> f.media.hashKey to s }
    private val nobody: (String) -> Boolean = { false }

    @Test fun same_content_is_one_entry() {
        val f = phone(1, ago = 100)
        val list = joinTrash(listOf(f), listOf(nas(7, "AA", ago = 90)), sha(f to "aa"), emptySet(), nobody)
        assertEquals(1, list.size)
        val e = list.single()
        assertEquals(listOf(f), e.phone)
        assertEquals(listOf("n7"), e.nas.map { it.id })
        assertEquals("the picture of the phone is shown, no network needed", f.media, e.photo.twin)
        assertEquals(now - 90, e.deletedAt)
        assertFalse(e.kept)
    }

    @Test fun phone_copy_of_a_hidden_original_belongs_to_the_edited_photo() {
        val f = phone(1, ago = 100); val g = phone(2, ago = 100)
        val e = joinTrash(listOf(f, g), listOf(nas(7, "bb", ago = 90).copy(behind = listOf("AA"))), sha(f to "aa", g to "cc"), emptySet(), nobody)
        assertEquals(2, e.size)
        assertEquals(listOf(f), e.first { it.nas.isNotEmpty() }.phone)
        assertEquals("the unedited picture must not stand for the edited one", null, e.first { it.nas.isNotEmpty() }.photo.twin)
    }

    @Test fun newest_deletion_first_across_both() {
        val a = phone(1, ago = 300); val b = phone(2, ago = 100)
        val list = joinTrash(listOf(a, b), listOf(nas(7, "77", ago = 200), nas(8, null, ago = 50)), emptyMap(), emptySet(), nobody)
        assertEquals(listOf(8L, 2L, 7L, 1L), list.map { it.photo.nas?.id ?: it.phone.single().media.id })
        assertEquals("keys are unique, the grid needs that", 4, list.map { it.key }.toSet().size)
    }

    @Test fun copy_whose_original_is_on_the_nas() {
        val f = phone(1, ago = 10); val other = phone(2, ago = 20)
        val (copy, only) = joinTrash(listOf(f, other), emptyList(), sha(f to "AA", other to "bb"), alive = setOf("aa"), hide = nobody)
        assertTrue(copy.kept && copy.photo.saved)
        assertFalse(only.kept || only.photo.saved)
        assertTrue("purging must not find anything of the NAS here", copy.nas.isEmpty())
    }

    @Test fun two_copies_on_the_phone_are_one_entry() {
        val a = phone(1, ago = 10); val b = phone(2, ago = 20)
        val e = joinTrash(listOf(a, b), emptyList(), sha(a to "aa", b to "aa"), emptySet(), nobody).single()
        assertEquals(setOf(1L, 2L), e.phone.map { it.media.id }.toSet())
    }

    @Test fun unknown_checksum_stays_alone() {
        val f = phone(1, ago = 10)
        assertEquals(2, joinTrash(listOf(f), listOf(nas(7, "aa", ago = 10)), emptyMap(), emptySet(), nobody).size)
        assertEquals("without checksum nothing is the same", 2, joinTrash(emptyList(), listOf(nas(7, null, 1), nas(8, null, 1)), emptyMap(), emptySet(), nobody).size)
    }

    @Test fun family_folder_stays_apart() {
        val f = phone(1, ago = 10)
        val list = joinTrash(listOf(f), listOf(nas(7, "aa", 10, SPACE_FAMILY), nas(8, "aa", 10)), sha(f to "aa"), emptySet(), nobody)
        assertEquals(2, list.size)
        assertEquals("deleting my copy must not touch the one of the family", listOf("n8"), list.single { it.phone.isNotEmpty() }.nas.map { it.id })
    }

    @Test fun locked_folder_does_not_show_up() {
        val open = phone(1, ago = 10); val locked = phone(2, ago = 10); val new = phone(3, ago = 10)
        val list = joinTrash(listOf(open, locked, new), emptyList(), sha(open to "aa", locked to "BB"), emptySet()) { it == "bb" }
        assertEquals(setOf(1L, 3L), list.map { it.phone.single().media.id }.toSet())
    }

    @Test fun days_left() {
        val e = { ago: Long -> joinTrash(listOf(phone(1, ago)), emptyList(), emptyMap(), emptySet(), nobody).single() }
        assertEquals(30, e(0).daysLeft(now))
        assertEquals(30, e(day - 1).daysLeft(now))
        assertEquals(29, e(day).daysLeft(now))
        assertEquals(1, e(30 * day - 1).daysLeft(now))
        assertEquals("overdue, Android tidies up once a day", 0, e(31 * day).daysLeft(now))
        assertEquals("the clock of the NAS is ahead", 30, e(-3600).daysLeft(now))
        val both = joinTrash(listOf(phone(1, 5 * day)), listOf(nas(7, "aa", 2 * day)), mapOf(phone(1, 0).media.hashKey to "aa"), emptySet(), nobody).single()
        assertEquals("until it is gone from the last place", 28, both.daysLeft(now))
        assertNull(joinTrash(emptyList(), listOf(NasTrash("x", NasMedia(id = 1), 0, 0)), emptyMap(), emptySet(), nobody).single().daysLeft(now))
    }

    @Test fun length_of_videos() {
        assertEquals(61_000L, joinTrash(listOf(phone(1, 0, video = true, ms = 61_000)), emptyList(), emptyMap(), emptySet(), nobody).single().duration)
        assertEquals(12_500L, joinTrash(emptyList(), listOf(nas(7, "aa", 0, secs = 12.5)), emptyMap(), emptySet(), nobody).single().duration)
        assertNull(joinTrash(listOf(phone(1, 0, video = true)), emptyList(), emptyMap(), emptySet(), nobody).single().duration)
    }

    @Test fun thousands_of_entries_are_joined_quickly() {
        val files = (1L..20_000).map { phone(it, ago = it) }
        val sha = files.associate { it.media.hashKey to "s${it.media.id}" }
        val onNas = (1L..20_000).map { nas(100_000 + it, "s${it * 2}", ago = it) }
        val t = System.nanoTime()
        val list = joinTrash(files, onNas, sha, emptySet(), nobody)
        val ms = (System.nanoTime() - t) / 1_000_000
        assertEquals(30_000, list.size)
        assertTrue("$ms ms", ms < 2000)
        assertTrue(list.zipWithNext().all { (a, b) -> a.deletedAt >= b.deletedAt })
    }

    @Test fun checksum_only_where_it_can_matter() {
        val a = file(1, size = 10); val b = file(2, size = 20); val c = file(3, size = 30); val empty = file(4, size = 0)
        assertEquals(listOf(b), unhashed(listOf(a, b, c, empty), mapOf(a.hashKey to "x"), setOf(0, 10, 20)))
    }

    @Test fun folders_to_move_to() {
        val cam = file(1); val cam2 = file(2); val trip = file(3, path = "Pictures/Urlaub/"); val chat = file(4, path = "Android/media/chat/")
        val film = file(5, video = true, path = "Movies/Filme/")
        val all = listOf(cam, cam2, trip, chat, film)
        assertEquals("not where it already is, not into folders of other apps", listOf("Pictures/Urlaub/"), targetFolders(all, listOf(cam)).map { it.first })
        assertEquals(listOf("DCIM/Camera/"), targetFolders(all, listOf(trip)).map { it.first })
        assertEquals("fullest first", listOf("DCIM/Camera/", "Pictures/Urlaub/"), targetFolders(all, listOf(cam, trip)).map { it.first })
        assertEquals("only videos may go to the films", listOf("DCIM/Camera/", "Pictures/Urlaub/"), targetFolders(all, listOf(film)).map { it.first })
        assertTrue("Movies/Filme/" in targetFolders(all, listOf(file(9, video = true))).map { it.first })
        assertFalse("Movies/Filme/" in targetFolders(all, listOf(file(9))).map { it.first })
    }

    @Test fun new_folder() {
        assertEquals("Pictures/Urlaub 2026/", newFolderPath("  Urlaub 2026 "))
        assertEquals("Pictures/ab/", newFolderPath("a/b"))
        assertEquals("never out of the folder", "Pictures/etc/", newFolderPath("../../etc"))
        assertEquals("not hidden", "Pictures/nomedia/", newFolderPath(".nomedia"))
        assertEquals(null, newFolderPath(" ./. "))
        assertEquals(60, newFolderPath("x".repeat(200))!!.removePrefix("Pictures/").trimEnd('/').length)
    }

    @Test fun wallpaper_takes_the_middle() {
        fun crop(w: Int, h: Int) = Handoff.wallpaperCrop(w, h, 1080, 2400).toList()
        assertEquals(listOf(0, 0, 1080, 2400), crop(1080, 2400))
        val (l, t, r, b) = crop(4000, 3000)
        assertEquals(0, t); assertEquals(3000, b); assertEquals(1350, r - l); assertEquals("as much left as right", l, 4000 - r)
        val tall = crop(500, 4000)
        assertEquals(500, tall[2] - tall[0]); assertEquals(1111, tall[3] - tall[1])
        assertTrue(crop(1, 1).let { it[2] > it[0] && it[3] > it[1] })
    }
}
