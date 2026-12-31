package de.bcc.fotos

import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.deviceFolders
import de.bcc.fotos.data.mergeTimeline
import de.bcc.fotos.data.renewed
import de.bcc.fotos.data.savedAs
import de.bcc.fotos.data.toPhoto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The large view stays open while the backup runs and other photos come in. */
class ViewerListTest {
    private fun file(id: Long) = LocalMedia(id, "IMG_$id.jpg", false, 1_000_000L + id * 1000, 1, 10, "image/jpeg", folder = "Camera", path = "DCIM/Camera/")
    private fun nas(id: Long, sha: String) = NasMedia(id = id, name = "IMG_$id.jpg", sha256 = sha)
    private fun sha(vararg p: Pair<LocalMedia, String>) = p.associate { (f, s) -> f.hashKey to s }

    @Test fun saved_meanwhile_is_the_photo_on_the_nas() {
        val a = file(1); val b = file(2)
        val before = mergeTimeline(emptyList(), listOf(a, b), emptyMap())
        val after = mergeTimeline(listOf(nas(7, "aa")), listOf(a, b), sha(a to "aa", b to "bb"))
        val list = renewed(before, after)
        assertEquals(listOf(2L, 1L), list.map { it.onPhone!!.id })
        assertNull("still only on the phone", list[0].nas)
        assertEquals("deleting it has to delete the copy on the NAS as well", 7L, list[1].nas!!.id)
    }

    /** The timeline shows a photo twice until its checksum is known: then the large view must not hold the same key twice. */
    @Test fun both_copies_become_one() {
        val a = file(1); val n = nas(7, "aa")
        val before = mergeTimeline(listOf(n), listOf(a), emptyMap())
        assertEquals(2, before.size)
        val list = renewed(before, mergeTimeline(listOf(n), listOf(a), sha(a to "aa")))
        assertEquals(listOf(7L), list.map { it.nas?.id })
    }

    @Test fun in_a_folder_of_the_phone_the_file_stays_the_entry() {
        val a = file(1)
        val folder = deviceFolders(listOf(a)).single().second.map { it.toPhoto() }
        val now = folder.map { it.copy(saved = true) }
        assertEquals(listOf(a), renewed(folder, now).map { it.local })
        assertEquals(true, renewed(folder, now).single().saved)
    }

    @Test fun what_is_gone_from_the_lists_stays_as_it_is() {
        val shared = nas(9, "cc").toPhoto()     // e.g. from an album somebody else shared: it is in no other list
        assertEquals(listOf(shared), renewed(listOf(shared), emptyList()))
    }

    @Test fun large_lists_are_quick() {
        val files = (1L..20_000).map(::file)
        val hashes = files.associate { it.hashKey to "s${it.id}" }
        val before = mergeTimeline(emptyList(), files, emptyMap())
        val after = mergeTimeline(files.map { nas(it.id, "s${it.id}") }, files, hashes)
        val t = System.nanoTime()
        assertEquals(20_000, renewed(before, after).count { it.nas != null })
        assert((System.nanoTime() - t) / 1_000_000 < 1000)
    }

    // ---- photos that older versions saved without their place

    @Test fun known_with_or_without_its_place() {
        val known = setOf("without", "whole")
        assertEquals("whole", savedAs("whole", "without", known::contains))
        assertEquals("the copy on the NAS has no place", "without", savedAs("new", "without", known::contains))
        assertNull("really new", savedAs("new", "other", known::contains))
        assertNull("this Android can't tell", savedAs("new", null, known::contains))
        assertNull("unreadable", savedAs(null, null, known::contains))
    }
}
