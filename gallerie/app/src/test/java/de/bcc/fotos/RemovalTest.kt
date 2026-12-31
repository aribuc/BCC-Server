package de.bcc.fotos

import de.bcc.fotos.data.FilePlace
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.NasMedia
import de.bcc.fotos.data.NasTrash
import de.bcc.fotos.data.PhoneTrash
import de.bcc.fotos.data.Store
import de.bcc.fotos.data.TrashEntry
import de.bcc.fotos.data.fullBase
import de.bcc.fotos.data.toPhoto
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** Deleting on phone and NAS together, with a person who may say no and a NAS that may be gone. */
class RemovalTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A phone as it behaves with Android's question: [says] decides per request (block of 2,000). */
    private class Phone(val files: MutableSet<Long>, val trash: MutableSet<Long> = HashSet(), val says: (Int) -> Boolean = { true }) : PhoneBin {
        var asked = 0
        override val keeps = true
        private fun each(l: List<LocalMedia>, change: (Long) -> Unit): Set<Long> {
            val done = HashSet<Long>()
            for (part in l.chunked(PHONE_BLOCK)) { if (!says(asked++)) break; part.forEach { change(it.id); done += it.id } }
            return done
        }
        override suspend fun remove(files: List<LocalMedia>) = each(files) { check(this.files.remove(it)); trash += it }
        override suspend fun bringBack(files: List<LocalMedia>) = each(files) { check(trash.remove(it)); this.files += it }
        override suspend fun purge(files: List<LocalMedia>) = each(files) { check(trash.remove(it)) }
    }

    /** [down] = calls (from 0) that fail. */
    private class Nas(val live: MutableSet<Long>, val trash: MutableSet<Long> = HashSet(), val down: (Int) -> Boolean = { false }) : NasBin {
        var calls = 0; var largest = 0
        private fun call(n: Int, block: () -> Unit) { largest = maxOf(largest, n); if (down(calls++)) throw IOException("gone"); block() }
        override suspend fun remove(items: List<NasMedia>) = call(items.size) { items.forEach { check(live.remove(it.id)); trash += it.id } }
        override suspend fun bringBack(items: List<NasMedia>) = call(items.size) { items.forEach { if (trash.remove(it.id)) live += it.id } }
        override suspend fun restore(ids: List<String>) = call(ids.size) { ids.forEach { if (trash.remove(it.toLong())) live += it.toLong() } }
        override suspend fun purge(ids: List<String>) = call(ids.size) { ids.forEach { check(trash.remove(it.toLong())) } }
    }

    private fun file(id: Long) = LocalMedia(id, "IMG_$id.jpg", false, null, 1, 10, "image/jpeg")
    /** [n] on the NAS, [p] = its copies on the phone. */
    private fun photo(n: Long?, vararg p: Long): Doomed {
        val nas = n?.let { NasMedia(id = it) }
        val files = p.map(::file)
        return Doomed(nas?.toPhoto() ?: files.first().toPhoto(), nas, files)
    }
    private fun entry(n: Long?, vararg p: Long) = TrashEntry(
        n?.let { NasMedia(id = it).toPhoto() } ?: file(p.first()).toPhoto(), p.map { PhoneTrash(file(it), 0) }, listOfNotNull(n?.let { NasTrash("$it", NasMedia(id = it), 0, 0) }), false,
    )

    /** The page is closed while Android still asks: the NAS part must not stay deleted alone. */
    @Test fun closed_while_android_asks() = runBlocking {
        val nas = Nas(mutableSetOf(10, 20))
        val phone = object : PhoneBin {
            override val keeps = true
            override suspend fun remove(files: List<LocalMedia>): Set<Long> = kotlinx.coroutines.awaitCancellation()
            override suspend fun bringBack(files: List<LocalMedia>) = emptySet<Long>()
            override suspend fun purge(files: List<LocalMedia>) = emptySet<Long>()
        }
        val job = launch { removePhotos(listOf(photo(10, 1), photo(20)), phone, nas) }
        while (nas.trash.size < 2) kotlinx.coroutines.yield()
        job.cancelAndJoin()
        assertEquals(setOf(10L, 20L), nas.live)
        assertTrue(nas.trash.isEmpty())
    }

    @Test fun same_shot_without_its_place() {
        val m = file(1).copy(size = 500)
        fun nas(name: String, size: Long, taken: Long) = NasMedia(id = 1, name = name, size = size, taken = taken, sha256 = "ab")
        assertEquals("ab", FilePlace.sameShot(m, 77, listOf(nas("IMG_1.jpg", 500, 77))))
        assertNull(FilePlace.sameShot(m, 78, listOf(nas("IMG_1.jpg", 500, 77))))
        assertNull(FilePlace.sameShot(m, 77, listOf(nas("IMG_2.jpg", 500, 77), nas("IMG_1.jpg", 501, 77))))
        assertNull(FilePlace.sameShot(m, 0, listOf(nas("IMG_1.jpg", 500, 0))))
    }

    @Test fun typed_server_address() {
        assertEquals("https://192.168.1.20:8443", fullBase(" 192.168.1.20 "))
        assertEquals("https://bcc.local:9000", fullBase("bcc.local:9000"))
        assertEquals("https://192.168.1.20:8443", fullBase("https://192.168.1.20:8443/"))
        assertEquals("http://bcc", fullBase("http://bcc"))
        assertEquals("", fullBase(" "))
    }

    @Test fun delete_and_undo_on_both_sides() = runBlocking {
        val phone = Phone(mutableSetOf(1, 2, 3)); val nas = Nas(mutableSetOf(10, 20))
        val list = listOf(photo(10, 1), photo(20), photo(null, 2), photo(null, 3))
        val r = removePhotos(list, phone, nas)
        assertEquals(4, r.done.size)
        assertEquals("one question for everything", 1, phone.asked)
        assertTrue(phone.files.isEmpty() && nas.live.isEmpty())
        val back = undoRemoval(r.done, phone, nas)
        assertEquals(4, back.done); assertEquals(0, back.refused + back.half + back.failed)
        assertEquals(setOf(1L, 2L, 3L), phone.files); assertEquals(setOf(10L, 20L), nas.live)
    }

    @Test fun saying_no_leaves_nothing_half_deleted() = runBlocking {
        val phone = Phone(mutableSetOf(1, 2)) { false }; val nas = Nas(mutableSetOf(10, 20))
        val r = removePhotos(listOf(photo(10, 1), photo(20), photo(null, 2)), phone, nas)
        assertEquals("only the one that is not on the phone", listOf(20L), r.done.map { it.nas?.id })
        assertEquals(2, r.refused.size); assertEquals(0, r.stuck); assertNull(r.error)
        assertEquals(setOf(1L, 2L), phone.files); assertEquals(setOf(10L), nas.live)
    }

    @Test fun no_nas_no_deletion() = runBlocking {
        val phone = Phone(mutableSetOf(1, 2)); val nas = Nas(mutableSetOf(10)) { true }
        val r = removePhotos(listOf(photo(10, 1), photo(null, 2)), phone, nas)
        assertNotNull(r.error); assertTrue(r.done.isEmpty())
        assertEquals("the phone is not even asked", 0, phone.asked)
        assertEquals(setOf(1L, 2L), phone.files)
        // photos that are only on the phone do not need the NAS
        assertEquals(1, removePhotos(listOf(photo(null, 2)), phone, nas).done.size)
    }

    @Test fun refused_and_then_the_nas_is_gone() = runBlocking {
        val phone = Phone(mutableSetOf(1)) { false }; val nas = Nas(mutableSetOf(10)) { it > 0 }
        val r = removePhotos(listOf(photo(10, 1)), phone, nas)
        assertTrue(r.done.isEmpty()); assertEquals("that has to be told", 1, r.stuck)
    }

    @Test fun nas_fails_in_the_second_block() = runBlocking {
        val ids = (1L..2500).toList()
        val nas = Nas(ids.toMutableSet()) { it == 1 }
        val r = removePhotos(ids.map { photo(it) }, Phone(HashSet()), nas)
        assertNotNull(r.error); assertEquals(0, r.stuck)
        assertEquals("the first block came back", 2500, nas.live.size)
    }

    @Test fun many_go_in_blocks() = runBlocking {
        val ids = (1L..4500).toList()
        val phone = Phone(ids.toMutableSet()); val nas = Nas(ids.mapTo(HashSet()) { it + 10_000 })
        val r = removePhotos(ids.map { photo(it + 10_000, it) }, phone, nas)
        assertEquals(4500, r.done.size); assertEquals(3, phone.asked); assertEquals(1000, nas.largest)
        assertEquals(4500, undoRemoval(r.done, phone, nas).done)
        assertEquals(4500, phone.files.size); assertEquals(4500, nas.live.size)
    }

    @Test fun no_at_the_second_of_three_questions() = runBlocking {
        val ids = (1L..4500).toList()
        val phone = Phone(ids.toMutableSet()) { it != 1 }; val nas = Nas(ids.mapTo(HashSet()) { it + 10_000 })
        val r = removePhotos(ids.map { photo(it + 10_000, it) }, phone, nas)
        assertEquals("not asked a third time", 2, phone.asked)
        assertEquals(2000, r.done.size); assertEquals(2500, r.refused.size)
        assertEquals(2500, phone.files.size); assertEquals("both sides are the same", 2500, nas.live.size)
        assertEquals(phone.files.map { it + 10_000 }.toSet(), nas.live)
    }

    @Test fun restore_and_purge() = runBlocking {
        val phone = Phone(HashSet(), mutableSetOf(1, 2, 3)); val nas = Nas(HashSet(), mutableSetOf(10, 20, 30))
        val r = restoreEntries(listOf(entry(10, 1), entry(20)), phone, nas)
        assertEquals(2, r.done); assertEquals(setOf(1L), phone.files); assertEquals(setOf(10L, 20L), nas.live)
        val p = purgeEntries(listOf(entry(30, 2), entry(null, 3)), phone, nas)
        assertEquals(2, p.done); assertTrue(phone.trash.isEmpty() && nas.trash.isEmpty())
        assertEquals("what is not in the trash stays", setOf(10L, 20L), nas.live)
    }

    @Test fun no_to_android_keeps_the_nas_part_as_well() = runBlocking {
        val phone = Phone(HashSet(), mutableSetOf(1)) { false }; val nas = Nas(HashSet(), mutableSetOf(10, 20))
        val r = purgeEntries(listOf(entry(10, 1), entry(20)), phone, nas)
        assertEquals(0, r.done); assertEquals(2, r.refused); assertEquals(0, nas.calls)
        assertEquals(setOf(10L, 20L), nas.trash)
    }

    @Test fun nas_gone_while_restoring() = runBlocking {
        val phone = Phone(HashSet(), mutableSetOf(1, 2)); val nas = Nas(HashSet(), mutableSetOf(10, 20)) { true }
        val r = restoreEntries(listOf(entry(10, 1), entry(20), entry(null, 2)), phone, nas)
        assertEquals("only on the phone", 1, r.done)
        assertEquals("back on the phone, still in the trash of the NAS", 1, r.half)
        assertEquals("nothing happened", 1, r.failed); assertNotNull(r.error)
        assertEquals(setOf(1L, 2L), phone.files)
    }

    @Test fun undo_with_the_nas_gone() = runBlocking {
        val phone = Phone(mutableSetOf(1, 2)); val nas = Nas(mutableSetOf(10, 20)) { it > 0 }
        val r = removePhotos(listOf(photo(10, 1), photo(20), photo(null, 2)), phone, nas)
        val u = undoRemoval(r.done, phone, nas)
        assertEquals(listOf(1, 1, 1), listOf(u.done, u.half, u.failed)); assertNotNull(u.error)
        assertEquals("the phone does its part anyway", setOf(1L, 2L), phone.files)
    }

    @Test fun undo_refused() = runBlocking {
        var yes = true
        val phone = Phone(mutableSetOf(1)) { yes }; val nas = Nas(mutableSetOf(10, 20))
        val r = removePhotos(listOf(photo(10, 1), photo(20)), phone, nas)
        yes = false
        val u = undoRemoval(r.done, phone, nas)
        assertEquals(1, u.done); assertEquals(1, u.refused)
        assertEquals("the NAS copy is back in any case, nothing is lost", setOf(10L, 20L), nas.live)
    }

    @Test fun checksums_from_several_places() {
        val store = Store(tmp.root)
        store.addHashes(mapOf("1:1:1" to "a", "2:2:2" to "b"))
        store.addHashes(mapOf("3:3:3" to "c"))
        assertEquals(setOf("a", "b", "c"), store.loadHashes().sha.values.toSet())
        store.dropHashes(setOf("2:2:2", "9:9:9"))
        assertEquals(setOf("a", "c"), store.loadHashes().sha.values.toSet())
        // the backup knows the photos and the trash; what is in neither drops out, what somebody else added meanwhile stays
        store.tidyHashes(mapOf("4:4:4" to "d"), keys = setOf("3:3:3", "4:4:4"))
        assertEquals(mapOf("3:3:3" to "c", "4:4:4" to "d"), store.loadHashes().sha)
        val threads = (1..8).map { n -> Thread { repeat(50) { store.addHashes(mapOf("$n:$it:0" to "x")) } }.apply { start() } }
        threads.forEach { it.join() }
        assertEquals("nobody overwrites the others", 402, store.loadHashes().sha.size)
    }
}
