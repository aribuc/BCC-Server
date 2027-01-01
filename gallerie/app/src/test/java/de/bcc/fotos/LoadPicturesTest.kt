package de.bcc.fotos

import de.bcc.fotos.e2e.Cancel
import de.bcc.fotos.e2e.JsonHttp
import de.bcc.fotos.e2e.Pace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread

class LoadPicturesTest {
    private val asked = Collections.synchronizedList(ArrayList<List<Int>>())

    private fun bytes(k: Int) = byteArrayOf(k.toByte())

    @Test fun aRowOfTilesSharesOneRequest() = runBlocking {
        val q = PreviewQueue<Int>(CoroutineScope(Dispatchers.Default), workers = 6, batch = { 48 }) { ids, _ -> asked += ids; ids.map { bytes(it) } }
        val got = withTimeout(5000) { (1..40).map { async { q.get(it, 256)!![0].toInt() } }.awaitAll() }
        assertEquals((1..40).toList(), got)
        assertTrue("${asked.size} Anfragen", asked.size <= 3)
    }

    /** Scrolled away = never fetched; what came last goes first. */
    @Test fun scrolledAwayTilesAreDroppedAndTheNewestComesFirst() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val q = PreviewQueue<Int>(CoroutineScope(Dispatchers.Default), workers = 1) { ids, _ -> asked += ids; gate.await(); ids.map { bytes(it) } }
        val first = async { q.get(0, 256) }
        while (asked.isEmpty()) delay(5)
        val gone = (1..50).map { async { q.get(it, 256) } }
        delay(50)
        gone.forEach { it.cancelAndJoin() }
        val stay = (51..53).map { k -> async { q.get(k, 256) }.also { delay(10) } }
        gate.complete(Unit)
        withTimeout(5000) { first.await(); stay.awaitAll() }
        assertEquals(listOf(0, 53, 52, 51), asked.flatten())
    }

    @Test fun twoViewersOfOnePictureLoadItOnce() = runBlocking {
        val q = PreviewQueue<Int>(CoroutineScope(Dispatchers.Default)) { ids, _ -> asked += ids; delay(50); ids.map { bytes(it) } }
        withTimeout(5000) { listOf(async { q.get(7, 256) }, async { q.get(7, 256) }).awaitAll() }
        assertEquals(listOf(listOf(7)), asked.toList())
    }

    @Test fun errorsReachEveryTileAndTheQueueGoesOn() = runBlocking {
        var broken = true
        val q = PreviewQueue<Int>(CoroutineScope(Dispatchers.Default), workers = 1, batch = { 9 }) { ids, _ -> if (broken) throw IOException("weg") else ids.map { bytes(it) } }
        for (k in 1..3) try { q.get(k, 256); fail() } catch (e: IOException) { }
        broken = false
        assertArrayEquals(bytes(4), withTimeout(5000) { q.get(4, 256) })
    }

    /** Stays below the server's limit (400 at once, 40 per second). */
    @Test fun paceStaysBelowTheServerLimit() {
        var t = 0L
        val p = Pace(burst = 200.0, perSecond = 25.0) { t }
        repeat(200) { assertEquals(0, p.waitMs()); p.take() }
        assertTrue(p.waitMs() in 1..41)
        t += 1_000_000_000L
        repeat(25) { assertEquals(0, p.waitMs()); p.take() }
        assertTrue(p.waitMs() > 0)
    }

    @Test fun waitingForPaceCanBeCancelled() {
        val p = Pace(burst = 1.0, perSecond = 0.001).apply { take() }
        val c = Cancel()
        thread { Thread.sleep(50); c.cancel() }
        try { p.take(c); fail() } catch (e: IOException) { }
    }

    @Test fun manyThumbsInOneAnswer() {
        val b = byteArrayOf(0, 0, 0, 2, 5, 6, 0, 0, 0, 0, 0, 0, 0, 1, 9)
        val r = JsonHttp.parseThumbs(b, 3)
        assertArrayEquals(byteArrayOf(5, 6), r[0]); assertNull(r[1]); assertArrayEquals(byteArrayOf(9), r[2])
        try { JsonHttp.parseThumbs(b.copyOf(12), 3); fail() } catch (e: IOException) { }
    }

    @Test fun waitsAsTheServerSays() {
        assertEquals(5000, JsonHttp.waitMs("5")); assertEquals(10_000, JsonHttp.waitMs("900")); assertEquals(5000, JsonHttp.waitMs("Mon, 21 Dec"))
    }

    /** A request that hangs ends at once when nobody is looking any more. */
    @Test fun leavingAPictureEndsItsRequest() = runBlocking {
        ServerSocket(0).use { s ->
            val http = JsonHttp("http://127.0.0.1:${s.localPort}", OkHttpClient(), "t")
            var error: Throwable? = null
            val done = CompletableDeferred<Unit>()
            val job = async(Dispatchers.Default) {
                cancellable { try { http.getBytes("/x") } catch (e: Throwable) { error = e; throw e } finally { done.complete(Unit) } }
            }
            s.accept()
            job.cancelAndJoin()
            withTimeout(2000) { done.await() }
            assertTrue(error is IOException)
        }
    }

    /** 429 from the flood protection (with Retry-After): wait and try once more; do not repeat "too many failed attempts" (without). */
    @Test fun floodAnswerIsRetriedLoginLockIsNot() {
        ServerSocket(0).use { s ->
            val answers = ArrayDeque(listOf("429 X\r\nRetry-After: 1", "200 OK", "429 X"))
            var n = 0
            thread(isDaemon = true) {
                while (answers.isNotEmpty()) s.accept().use { c ->
                    val r = c.getInputStream().bufferedReader(); while (r.readLine().isNotEmpty()) { }
                    n++
                    c.getOutputStream().apply { write("HTTP/1.1 ${answers.removeFirst()}\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray()); flush() }
                }
            }
            val http = JsonHttp("http://127.0.0.1:${s.localPort}", OkHttpClient(), "t")
            http.getSync("/a"); assertEquals(2, n)
            try { http.getSync("/b"); fail() } catch (e: IOException) { }
            assertEquals(3, n)
        }
    }
}
