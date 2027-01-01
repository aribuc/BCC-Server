package de.bcc.fotos.editor

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/** Stage 3b: for measuring the video is read in pieces, never as a whole. */
class RangeReaderTest {
    private val server = MockWebServer()
    private val data = ByteArray(1000) { (it * 7).toByte() }
    private var ranged = true
    private var calls = 0

    private fun start(): String {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls++
                val m = Regex("bytes=(\\d+)-(\\d+)").find(request.headers["Range"] ?: "")
                if (!ranged || m == null) return MockResponse.Builder().code(200).body(Buffer().write(data)).build()
                val a = m.groupValues[1].toInt()
                val b = minOf(m.groupValues[2].toInt(), data.size - 1)
                return MockResponse.Builder().code(206).addHeader("Content-Range", "bytes $a-$b/${data.size}")
                    .body(Buffer().write(data.copyOfRange(a, b + 1))).build()
            }
        }
        return server.url("/n/x").toString()
    }

    @After fun stop() = server.close()

    @Test fun readsInChunksAndKeepsOne() {
        val r = RangeReader(OkHttpClient(), start(), chunk = 300)
        assertEquals(1000L, r.size())
        val out = ByteArray(50)
        assertEquals(50, r.readAt(10, out, 0, 50))
        assertArrayEquals(data.copyOfRange(10, 60), out)
        val before = calls
        r.readAt(100, out, 0, 50) // in the same piece
        assertEquals(before, calls)
        assertEquals(40, r.readAt(960, out, 0, 50)) // at the end only the rest
        assertArrayEquals(data.copyOfRange(960, 1000), out.copyOfRange(0, 40))
        assertEquals(-1, r.readAt(1000, out, 0, 50))
    }

    @Test fun withoutRangeItFails() {
        ranged = false
        val r = RangeReader(OkHttpClient(), start(), chunk = 300)
        val e = runCatching { r.readAt(0, ByteArray(10), 0, 10) }.exceptionOrNull()
        assertTrue(e is java.io.IOException)
    }
}
