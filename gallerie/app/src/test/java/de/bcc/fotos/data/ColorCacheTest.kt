package de.bcc.fotos.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class ColorCacheTest {
    private fun tmp() = File.createTempFile("colors", ".cache").apply { delete(); deleteOnExit() }

    @Test fun roundTrip() = runBlocking {
        val f = tmp()
        val a = ColorCache(f)
        a.put("n1", 0x336699); a.put("n2", 0x000000); a.put("n3", 0xFFFFFF)
        a.save()
        val b = ColorCache(f)
        b.load()
        assertEquals(0x336699, b.get("n1")); assertEquals(0x000000, b.get("n2")); assertEquals(0xFFFFFF, b.get("n3"))
        assertNull(b.get("n4"))
    }

    @Test fun dropsOldestOverMax() {
        val c = ColorCache(tmp(), max = 2)
        c.put("a", 1); c.put("b", 2); c.put("c", 3)
        assertNull(c.get("a")); assertEquals(2, c.get("b")); assertEquals(3, c.get("c"))
    }

    @Test fun missingFileLoadsEmpty() = runBlocking {
        val c = ColorCache(tmp())
        c.load()
        assertNull(c.get("x"))
    }

    @Test fun getDoesNotWaitForSave() = runBlocking {
        val c = ColorCache(tmp())
        repeat(200_000) { c.put("node-id-number-$it", it) }
        val t = Thread { runBlocking { c.save() } }
        t.start()
        Thread.sleep(5)
        var worst = 0L
        repeat(2000) {
            val a = System.nanoTime(); c.get("node-id-number-$it"); worst = maxOf(worst, System.nanoTime() - a)
        }
        t.join()
        org.junit.Assert.assertTrue("get waited ${worst / 1_000_000} ms", worst < 20_000_000L)
    }

    @Test fun versionRisesOnNewColour() {
        val c = ColorCache(tmp())
        val v0 = c.version.value
        c.put("a", 1)
        org.junit.Assert.assertTrue(c.version.value > v0)
        val v1 = c.version.value
        c.put("a", 1)
        assertEquals(v1, c.version.value)
    }

    @Test fun clearRemovesFileAndColours() = runBlocking {
        val f = tmp()
        val c = ColorCache(f)
        c.put("a", 1); c.save()
        c.clear()
        assertNull(c.get("a"))
        org.junit.Assert.assertFalse(f.exists())
    }
}
