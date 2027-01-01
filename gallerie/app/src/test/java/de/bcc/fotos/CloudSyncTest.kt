package de.bcc.fotos

import de.bcc.fotos.cloud.CloudSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Android's photo picker: only what is new/changed since the last request, deleted photos as "gone". */
class CloudSyncTest {
    @Test fun firstListGetsGenerationOne() {
        val s = CloudSync().update(mapOf("a" to 10L, "b" to 20L))
        assertEquals(1L, s.gen)
        assertEquals(setOf("a", "b"), s.changedSince(0).toSet())
        assertTrue(s.changedSince(1).isEmpty())
    }

    @Test fun sameListKeepsGeneration() {
        val s = CloudSync().update(mapOf("a" to 10L)).update(mapOf("a" to 10L))
        assertEquals(1L, s.gen)
    }

    @Test fun newAndChangedItemsCountAsChanged() {
        val s = CloudSync().update(mapOf("a" to 10L, "b" to 20L)).update(mapOf("a" to 11L, "b" to 20L, "c" to 5L))
        assertEquals(2L, s.gen)
        assertEquals(setOf("a", "c"), s.changedSince(1).toSet())
    }

    @Test fun removedItemsAreDeletedSinceTheirGeneration() {
        val s = CloudSync().update(mapOf("a" to 10L, "b" to 20L)).update(mapOf("a" to 10L))
        assertEquals(listOf("b"), s.deletedSince(1))
        assertTrue(s.deletedSince(2).isEmpty())
        assertTrue(s.changedSince(1).isEmpty())
    }

    @Test fun itemThatComesBackIsNoLongerDeleted() {
        val s = CloudSync().update(mapOf("a" to 1L)).update(emptyMap()).update(mapOf("a" to 1L))
        assertTrue(s.deletedSince(0).isEmpty())
        assertEquals(listOf("a"), s.changedSince(2))
    }

    @Test fun survivesSaveAndLoad() {
        val s = CloudSync().update(mapOf("a" to 1L, "b" to 2L)).update(mapOf("a" to 1L))
        val back = CloudSync.fromJson(s.toJson())
        assertEquals(s.gen, back.gen)
        assertEquals(s.deletedSince(0), back.deletedSince(0))
        assertEquals(s.changedSince(0).toSet(), back.changedSince(0).toSet())
    }

    @Test fun brokenSaveStartsFresh() {
        assertEquals(0L, CloudSync.fromJson("kaputt").gen)
    }
}
