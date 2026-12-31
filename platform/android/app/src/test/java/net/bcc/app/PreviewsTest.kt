package net.bcc.app

import android.content.ContextWrapper
import coil.annotation.ExperimentalCoilApi
import coil.disk.DiskCache
import coil.intercept.Interceptor
import coil.request.CachePolicy
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.size.Size
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoilApi::class)
class PreviewsTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Head of a JPEG of this size; here the last byte says how bright it is. */
    private fun jpeg(w: Int, h: Int, light: Int, bytes: Int = 1200): ByteArray {
        val head = byteArrayOf(-1, 0xD8.toByte(), -1, 0xE0.toByte(), 0, 4, 1, 2, -1, 0xC4.toByte(), 0, 3, 9,
            -1, 0xC0.toByte(), 0, 17, 8, (h shr 8).toByte(), h.toByte(), (w shr 8).toByte(), w.toByte(), 3, 1, 2, 3)
        return head.copyOf(maxOf(head.size + 1, bytes)).also { it[it.size - 1] = light.toByte() }
    }
    private val disk by lazy { DiskCache.Builder().directory(tmp.newFolder()).maxSizeBytes(10L * 1024 * 1024).build() }
    private fun keep(url: String, jpeg: ByteArray) = disk.openEditor(url)!!.run { metadata.toFile().writeText("x"); data.toFile().writeBytes(jpeg); commit() }
    private fun kept(url: String) = disk.openSnapshot(url)?.use { it.data.toFile().readBytes() }

    private val looked = ArrayList<String>()
    private val previews = FreshPreviews({ url -> looked += url; "foto" !in url }, { disk }) { it.last().toInt() == 0 }
    private val small = StoreWeb.thumbUrl("video1", 128)
    private val large = StoreWeb.thumbUrl("video1", 512)

    /** What the loader is asked for: may the picture come from the memory? */
    private fun fromMemory(url: String): Boolean = runBlocking {
        val req = ImageRequest.Builder(ContextWrapper(null)).data(url).build()
        var policy: CachePolicy? = null
        previews.intercept(object : Interceptor.Chain {
            override val request = req
            override val size = Size.ORIGINAL
            override fun withRequest(request: ImageRequest) = this
            override fun withSize(size: Size) = this
            override suspend fun proceed(request: ImageRequest): ImageResult {
                assertEquals(url, request.data); assertTrue(request.memoryCachePolicy.writeEnabled)
                policy = request.memoryCachePolicy
                return ErrorResult(null, request, Exception("no network"))
            }
        })
        policy!!.readEnabled
    }

    @Test fun placesToLookFor() {                                       // the same as on the website (still.ts) and in the Gallerie
        assertEquals(listOf(1.0, 2.5, 6.25, 12.5), Still.places(25.0))
        assertEquals(listOf(1.0, 6.0, 15.0, 30.0), Still.places(60.0))
        assertEquals(listOf(0.1), Still.places(0.3).map { Math.round(it * 100) / 100.0 })
        assertEquals(listOf(0.0), Still.places(null)); assertEquals(listOf(0.0), Still.places(0.0))
    }

    @Test fun sizeFromTheHead() {
        assertEquals(1024 to 576, Still.size(jpeg(1024, 576, 0)))
        assertTrue(Still.onePixel(jpeg(1, 1, 0, 0))); assertFalse(Still.onePixel(jpeg(1, 2, 0)))
        assertNull(Still.size(ByteArray(0))); assertNull(Still.size("no picture, only text".toByteArray())); assertNull(Still.size(jpeg(9, 9, 0).copyOf(15)))
    }

    @Test fun blackCopyOfAVideoIsAskedForAgain() {
        keep(small, jpeg(256, 144, 0)); keep(large, jpeg(1, 1, 0, 631))
        assertFalse(fromMemory(small)); assertFalse(fromMemory(large))
        assertNull(kept(small)); assertNull(kept(large))
        // the NAS still has the black one: again next time. Then it has a good one: from then on that one stays
        keep(small, jpeg(256, 144, 0)); assertFalse(fromMemory(small))
        keep(small, jpeg(256, 144, 200)); assertTrue(fromMemory(small)); assertNotNull(kept(small))
    }

    @Test fun goodCopyIsLookedAtOnce() {
        keep(small, jpeg(256, 144, 200)); keep(large, jpeg(1024, 576, 0, 30_000))        // so large: not a black one
        repeat(3) { assertTrue(fromMemory(small)); assertTrue(fromMemory(large)) }
        assertEquals(listOf(small, large), looked); assertNotNull(kept(small)); assertNotNull(kept(large))
    }

    @Test fun photosStayAsTheyAre() {
        val photo = StoreWeb.thumbUrl("foto1", 128); keep(photo, jpeg(256, 144, 0))
        repeat(2) { assertTrue(fromMemory(photo)) }
        assertNotNull(kept(photo)); assertEquals(1, looked.size)
        assertTrue(fromMemory("https://example.org/x.jpg")); assertEquals(1, looked.size)
    }

    @Test fun nothingKeptYet() {
        assertTrue(fromMemory(small))
        keep(small, jpeg(256, 144, 0)); assertFalse(fromMemory(small))  // what came was black: looked at next time
        val none = FreshPreviews({ true }, { null }) { true }; assertFalse(none.dropped(small))
        val broken = FreshPreviews({ error("not open") }, { disk }) { true }; assertFalse(broken.dropped(small))
    }
}
