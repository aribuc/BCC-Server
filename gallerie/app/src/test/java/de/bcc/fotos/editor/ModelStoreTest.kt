package de.bcc.fotos.editor

import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.MessageDigest

/** Stage 4: AI models only come from one's own server and are only used with a matching checksum. */
class ModelStoreTest {
    private val server = MockWebServer()
    private val dir: File = Files.createTempDirectory("models").toFile()
    private val model = ByteArray(300_000) { (it * 31).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(model).joinToString("") { "%02x".format(it) }
    private var listSha = sha
    private var modelCalls = 0
    private var name = "migan"

    private fun start(): ModelStore {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/updates/models.json" -> MockResponse.Builder()
                    .body("""{"$name":{"file":"$name-${sha.take(8)}.onnx","sha256":"$listSha","size":${model.size}}}""").build()
                "/updates/models/$name-${sha.take(8)}.onnx" -> { modelCalls++; MockResponse.Builder().body(Buffer().write(model)).build() }
                else -> MockResponse.Builder().code(404).build()
            }
        }
        return ModelStore(dir, OkHttpClient(), server.url("/").toString().trimEnd('/'))
    }

    @After fun stop() { server.close(); dir.deleteRecursively() }

    @Test fun downloadsAndChecks() = runBlocking {
        val store = start()
        val seen = mutableListOf<Float>()
        val f = store.get("migan") { seen.add(it) }
        assertEquals(File(dir, "migan-${sha.take(8)}.onnx"), f)
        assertArrayEquals(model, f.readBytes())
        assertEquals(1f, seen.last(), 0f)
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test fun badShaDeletes() = runBlocking {
        listSha = "0".repeat(64)
        val store = start()
        try { store.get("migan") {}; fail("no error") } catch (e: Exception) { assertEquals("The model is damaged", e.message) }
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    @Test fun usesCachedFile() = runBlocking {
        val store = start()
        val a = store.get("migan") {}
        val b = ModelStore(dir, OkHttpClient(), server.url("/").toString().trimEnd('/')).get("migan") {}
        assertEquals(a, b)
        assertEquals(1, modelCalls)
    }

    @Test fun offlineUsesTheFileFromBefore() = runBlocking {
        val a = start().get("migan") {}
        server.close()
        val b = ModelStore(dir, OkHttpClient(), "http://127.0.0.1:9").get("migan") {}
        assertEquals(a, b)
    }

    @Test fun offlineWithoutFileFails() = runBlocking {
        try { ModelStore(dir, OkHttpClient(), "http://127.0.0.1:9").get("migan") {}; fail("no error") }
        catch (e: java.io.IOException) { assertEquals("The AI model needs a connection to the server once.", e.message) }
    }

    @Test fun unknownModelFails() = runBlocking {
        val store = start()
        try { store.get("modnet") {}; fail("no error") } catch (e: Exception) { assertEquals("The AI model is missing on the server.", e.message) }
    }

    /** What the person sees, or the model's file name when the phone erases. */
    private fun whoErases(e: java.io.IOException, store: ModelStore, load: Boolean = false): String = runBlocking {
        try { phoneModel(e, store, load) {}.name } catch (x: NeedModel) { "ask" } catch (x: java.io.IOException) { x.message!! }
    }
    private val cannot = EraseRefused("The eraser is not there right now.", cannot = true)
    private val busy = EraseRefused("The eraser is busy right now.", cannot = false)
    private val offline = java.io.IOException("timeout")

    @Test fun phoneErasesWhenTheServerCannot() {
        name = "lama"
        val store = start(); val file = "lama-${sha.take(8)}.onnx"
        assertEquals("The eraser is busy right now.", whoErases(busy, store))
        assertEquals(NEED_NAS, whoErases(offline, store, load = true))
        assertEquals("ask", whoErases(cannot, store))
        assertEquals("nothing is loaded without a yes", 0, modelCalls)
        assertEquals(file, whoErases(cannot, store, load = true))
        // from now on without a question and without the server
        assertEquals(file, whoErases(cannot, store)); assertEquals(file, whoErases(offline, store))
        assertEquals("The eraser is busy right now.", whoErases(busy, store))
        assertEquals(1, modelCalls)
        File(dir, file).appendText("x")
        assertEquals("a broken file is not used", NEED_NAS, whoErases(offline, store))
    }

    @Test fun serverWithoutTheModelIsNotOffered() = assertEquals("The eraser is not there right now.", whoErases(cannot, start()))
}
