// Kopie aus bcc-platform/android (net.bcc.app/StoreTest.kt) - dort ändern und mit tools/port-e2e.py übernehmen.
package de.bcc.fotos.e2e

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** In-memory /api/store (nodes, chunks, thumbs, feed, trash) with the server's checks. */
class FakeStore(private val feedLimit: Int = 3) : StoreHttp {
    val nodes = LinkedHashMap<String, JSONObject>()
    val chunks = HashMap<String, ByteArray>()
    var seq = 0L
    var purged = 0L
    val flags = LinkedHashMap<String, JSONObject>()
    val albums = LinkedHashMap<String, JSONObject>()
    var failChunkAfter = -1           // throw on the n-th chunk upload (simulated network loss)
    var chunkPuts = 0
    var failRewrap = false            // the tidy-up after the changeover did not get through (yet)
    val paths = mutableListOf<String>()
    var refuse = false
    val posts = mutableListOf<Pair<String, Int>>()          // path, number of ids

    private fun bump(n: JSONObject) { n.put("seq", ++seq) }

    override suspend fun get(path: String): JSONObject {
        paths += path
        if (path.startsWith("/api/store/changes")) {
            val since = path.substringAfter("since=").substringBefore("&").toLong()
            val list = (nodes.values.filter { it.getBoolean("complete") }.map { "nodes" to it } + flags.values.map { "flags" to it } +
                albums.values.map { "albums" to it }).filter { it.second.getLong("seq") > since }.sortedBy { it.second.getLong("seq") }
            val page = list.take(feedLimit)
            val out = JSONObject().put("nodes", JSONArray()).put("flags", JSONArray()).put("albums", JSONArray())
            page.forEach { (k, v) -> out.getJSONArray(k).put(JSONObject(v.toString()).apply { remove("seq") }) }
            return out.put("seq", if (list.size > feedLimit) page.last().second.getLong("seq") else maxOf(seq, since)).put("more", list.size > feedLimit).put("purged", purged)
        }
        val id = path.removePrefix("/api/store/nodes/")
        val n = nodes[id] ?: throw E2eException(404, "x")
        val out = JSONObject(n.toString())
        if (!n.getBoolean("complete")) out.put("missing", JSONArray((0 until n.getInt("chunks")).filter { "$id/c$it" !in chunks }))
        return out
    }

    override suspend fun post(path: String, body: JSONObject): JSONObject {
        val ids = body.optJSONArray("ids")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
        posts += path to ids.size
        if (refuse) throw E2eException(409, "Geht nicht.")
        // like the real server: refused as a whole
        if (path == "/api/store/restore" && ids.any { it !in nodes }) throw E2eException(404, "Nicht gefunden.")
        if (path == "/api/store/purge" && ids.any { it in nodes && nodes[it]!!.isNull("deleted_at") }) throw E2eException(409, "Nur Dateien im Papierkorb.")
        fun subtree(id: String): List<String> = listOf(id) + nodes.values.filter { it.optString("parent") == id }.flatMap { subtree(it.getString("id")) }
        when (path) {
            "/api/store/delete" -> ids.flatMap { subtree(it) }.forEach { nodes[it]!!.apply { if (isNull("deleted_at")) { put("deleted_at", 1000L); bump(this) } } }
            "/api/store/restore" -> ids.flatMap { subtree(it) }.forEach { nodes[it]!!.apply { put("deleted_at", JSONObject.NULL); bump(this) } }
            "/api/store/purge" -> { ids.filter { it in nodes }.flatMap { subtree(it) }.forEach { nodes.remove(it) }; purged = ++seq }      // a new number, like the server
            "/api/store/exists" -> {
                val a = body.getJSONArray("fps"); val fps = (0 until a.length()).map { a.getString(it) }.toSet()
                return JSONObject().put("have", JSONArray(nodes.values.filter { !it.isNull("fp") && it.getString("fp") in fps && it.isNull("deleted_at") }.map { it.getString("fp") }))
            }
            "/api/store/flags" -> {
                val old = flags[body.getString("id")]
                flags[body.getString("id")] = JSONObject().put("node", body.getString("id"))
                    .put("favorite", if (body.has("favorite")) body.getBoolean("favorite") else old?.optBoolean("favorite") ?: false)
                    .put("archived", if (body.has("archived")) body.getBoolean("archived") else old?.optBoolean("archived") ?: false).put("seq", ++seq)
            }
            "/api/store/rewrap" -> {
                if (failRewrap) throw java.io.IOException("offline")
                rewraps++
                val a = body.getJSONArray("items")
                for (i in 0 until a.length()) a.getJSONObject(i).let { it2 ->
                    val n = nodes[it2.getString("id")]!!
                    if (n.getString("fkwrap_kind") == "pub") {
                        n.put("fkwrap", it2.getString("fkwrap")).put("fkwrap_kind", "rk")
                        if (it2.has("fp")) n.put("fp", it2.getString("fp"))
                        bump(n)
                    }
                }
            }
            else -> error(path)
        }
        return JSONObject()
    }
    var rewraps = 0

    override suspend fun put(path: String, body: JSONObject): JSONObject {
        if (path.startsWith("/api/store/albums/")) {
            val parts = path.removePrefix("/api/store/albums/").split("/")
            if (parts.size == 2) {
                val a = albums[parts[0]]!!
                val items = (0 until a.getJSONArray("items").length()).map { a.getJSONArray("items").getString(it) }.toMutableList()
                body.optJSONArray("add")?.let { x -> (0 until x.length()).map { x.getString(it) }.forEach { if (it !in items) items += it } }
                body.optJSONArray("remove")?.let { x -> (0 until x.length()).map { x.getString(it) }.forEach { items.remove(it) } }
                a.put("items", JSONArray(items)).put("seq", ++seq)
            } else {
                val a = albums[parts[0]] ?: JSONObject().put("id", parts[0]).put("owner", "anna").put("items", JSONArray())
                a.put("space", body.getString("space")).put("meta", body.getString("meta")).put("shared", body.optBoolean("shared"))
                    .put("cover", body.opt("cover") ?: JSONObject.NULL).put("deleted", false).put("seq", ++seq)
                albums[parts[0]] = a
            }
            return JSONObject()
        }
        val id = path.removePrefix("/api/store/nodes/")
        val old = nodes[id]
        if (body.getString("kind") == "file") {
            require(body.getLong("size") % 4096 == 0L) { "size" }
            require(body.getInt("chunks") == E2e.chunksFor(body.getLong("size"))) { "chunks" }
        }
        if (old != null && old.getString("space") != body.getString("space") && old.getString("kind") == "dir") throw E2eException(400, "dir space")
        val n = old ?: JSONObject().put("id", id).put("complete", body.getString("kind") == "dir" || body.getInt("chunks") == 0).put("deleted_at", JSONObject.NULL).put("by", "anna")
        for (k in listOf("space", "parent", "kind", "meta", "fkwrap", "fkwrap_kind", "size", "chunks")) n.put(k, body.get(k))
        if (body.has("fp")) n.put("fp", body.getString("fp")) else if (!n.has("fp")) n.put("fp", JSONObject.NULL)
        n.put("updated_at", 1000L + seq)
        bump(n); nodes[id] = n
        return JSONObject()
    }

    override suspend fun delete(path: String): JSONObject {
        albums[path.removePrefix("/api/store/albums/")]!!.put("deleted", true).put("items", JSONArray()).put("seq", ++seq)
        return JSONObject()
    }

    override fun putBytes(path: String, data: ByteArray, len: Int) {
        val parts = path.removePrefix("/api/store/nodes/").split("/")
        val n = nodes[parts[0]]!!
        if (parts[1] == "thumbs") { chunks["${parts[0]}/t${parts[2]}"] = data.copyOf(len); return }
        if (failChunkAfter >= 0 && chunkPuts >= failChunkAfter) throw java.io.IOException("Netz weg")
        chunkPuts++
        val i = parts[2].toInt()
        val last = i == n.getInt("chunks") - 1
        require(len > 16 && (last || len == E2e.CHUNK + 16)) { "chunk size" }
        chunks["${parts[0]}/c$i"] = data.copyOf(len)
        if ((0 until n.getInt("chunks")).all { "${parts[0]}/c$it" in chunks } && !n.getBoolean("complete")) { n.put("complete", true); bump(n) }
    }

    override fun getBytes(path: String): ByteArray {
        val parts = path.removePrefix("/api/store/nodes/").split("/")
        val k = if (parts[1] == "thumbs") "${parts[0]}/t${parts[2]}" else "${parts[0]}/c${parts[2]}"
        return chunks[k] ?: throw E2eException(404, "x")
    }
}

class MemIndex : IndexStore {
    val rows = LinkedHashMap<String, JSONObject>(); var seq = 0L; var purged = 0L; var clears = 0
    override fun load() = Triple(seq, purged, rows.values.toList())
    override fun save(rows: List<JSONObject>, seq: Long, purged: Long) { rows.forEach { this.rows[it.getString("id")] = it }; this.seq = seq; this.purged = purged }
    override fun clear() { rows.clear(); seq = 0; purged = 0; clears++ }
}

class MemCache : NodeCache {
    var data: ByteArray? = null; var saves = 0
    override fun load() = data
    override fun save(data: ByteArray) { this.data = data; saves++ }
    override fun clear() { data = null }
}

class MemPending : PendingStore {
    val m = HashMap<String, JSONObject>()
    override fun get(key: String) = m[key]
    override fun put(key: String, value: JSONObject?) { if (value == null) m.remove(key) else m[key] = value }
}

class StoreTest {
    private val own = SpaceKey.create("own:anna").first
    private val fam = SpaceKey.create("family").first
    private val srv = FakeStore()
    private val idx = MemIndex()
    private val pend = MemPending()
    private val fs = StoreFs(srv, { mapOf(own.id to own, fam.id to fam) }, "anna", idx, pend) { _, _, mime ->
        if (mime == "image/jpeg") mapOf(256 to "small".toByteArray()) else emptyMap()
    }

    private fun data(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }
    private fun readAll(path: String): ByteArray {
        val n = fs.find(path)!!
        val out = ByteArrayOutputStream()
        if (n.size > 0) fs.read(n, 0, n.size - 1) { b, o, l -> out.write(b, o, l) }
        return out.toByteArray()
    }

    @Test fun uploadAndReadBackAtChunkEdges() = runBlocking {
        for (size in listOf(0, 1, E2e.CHUNK, E2e.CHUNK + 1, 2 * E2e.CHUNK + 100)) {
            val d = data(size)
            fs.upload("Ordner", "f$size.bin", 1700000000, null, "k$size", { ByteArrayInputStream(d) })
            assertArrayEquals("size $size", d, readAll("Ordner/f$size.bin"))
            assertEquals(size.toLong(), fs.find("Ordner/f$size.bin")!!.size)
        }
        assertEquals(5, fs.list("Ordner").size)
        assertTrue(pend.m.isEmpty())
    }

    @Test fun rangeAcrossChunkBoundary() = runBlocking {
        val d = data(2 * E2e.CHUNK + 10)
        fs.upload("", "v.mp4", 1, "video/mp4", "v", { ByteArrayInputStream(d) })
        val n = fs.find("v.mp4")!!
        val out = ByteArrayOutputStream()
        fs.read(n, E2e.CHUNK - 5L, E2e.CHUNK + 4L) { b, o, l -> out.write(b, o, l) }
        assertArrayEquals(d.copyOfRange(E2e.CHUNK - 5, E2e.CHUNK + 5), out.toByteArray())
        val tail = ByteArrayOutputStream()
        fs.read(n, d.size - 3L, d.size - 1L) { b, o, l -> tail.write(b, o, l) }
        assertArrayEquals(d.copyOfRange(d.size - 3, d.size), tail.toByteArray())
    }

    @Test fun resumeAfterNetworkLoss() = runBlocking {
        val d = data(2 * E2e.CHUNK + 5)
        srv.failChunkAfter = 1
        try { fs.upload("", "big.bin", 1, null, "src1", { ByteArrayInputStream(d) }); error("should fail") } catch (e: java.io.IOException) { }
        assertNull(fs.find("big.bin"))                // not visible while incomplete
        srv.failChunkAfter = -1
        val before = srv.chunkPuts
        fs.upload("", "big.bin", 1, null, "src1", { ByteArrayInputStream(d) })
        assertEquals(2, srv.chunkPuts - before)       // only the two missing chunks
        assertEquals(1, srv.nodes.values.count { it.getString("kind") == "file" })
        assertArrayEquals(d, readAll("big.bin"))
    }

    @Test fun thumbsMetaAndNamesStayEncrypted() = runBlocking {
        fs.upload("", "Urlaub.jpg", 1, "image/jpeg", "p", { ByteArrayInputStream(data(5000)) })
        val n = fs.find("Urlaub.jpg")!!
        assertEquals("small", String(fs.thumb(n, 256)!!))
        assertNull(fs.thumb(n, 1024))
        val rawNode = srv.nodes[n.id]!!.toString()
        assertTrue(!rawNode.contains("Urlaub") && !rawNode.contains("image/jpeg"))
        assertEquals(8192L, srv.nodes[n.id]!!.getLong("size"))
    }

    @Test fun foldersRenameMoveDeleteRestore() = runBlocking {
        fs.mkdirs("A/B")
        fs.upload("A/B", "x.txt", 1, "text/plain", "x", { ByteArrayInputStream("hallo".toByteArray()) })
        fs.rename("A/B/x.txt", "y.txt")
        assertNotNull(fs.find("A/B/y.txt"))
        fs.move(listOf("A/B/y.txt"), "A")
        assertEquals(listOf("B", "y.txt"), fs.list("A").map { it.name }.sorted())
        fs.delete(listOf("A"))
        assertEquals(listOf("Familie"), fs.list("").map { it.name })
        assertEquals(listOf("A"), fs.trash().map { it.name })
        fs.restore(fs.trash().single().id)
        assertEquals(listOf("A", "Familie"), fs.list("").map { it.name })
        assertEquals("A/B", fs.search("b").single { it.dir }.path)
    }

    @Test fun moveFolderIntoFamilyRewrapsContent() = runBlocking {
        fs.mkdirs("Privat/Unter")
        fs.upload("Privat/Unter", "a.txt", 1, null, "a", { ByteArrayInputStream("A".toByteArray()) })
        fs.mkdirs(StoreFs.FAMILY)   // family top exists implicitly
        fs.move(listOf("Privat"), StoreFs.FAMILY)
        assertArrayEquals("A".toByteArray(), readAll("Familie/Privat/Unter/a.txt"))
        val moved = fs.find("Familie/Privat/Unter/a.txt")!!
        assertEquals("family", moved.space)
        assertEquals(fs.fpOf("family", E2e.sha256("A".toByteArray())), srv.nodes[moved.id]!!.getString("fp"))
        assertNull(fs.find("Privat"))
    }

    @Test fun sameNameReplacesAndFingerprintFindsDuplicates() = runBlocking {
        fs.upload("", "n.txt", 1, null, "1", { ByteArrayInputStream("eins".toByteArray()) })
        fs.upload("", "n.txt", 2, null, "2", { ByteArrayInputStream("zwei".toByteArray()) })
        assertArrayEquals("zwei".toByteArray(), readAll("n.txt"))
        assertEquals(1, fs.trash().size)
        val fp = fs.fpOf("own:anna", E2e.sha256("zwei".toByteArray()))
        assertEquals(setOf(fp), fs.existing("own:anna", listOf(fp, fs.fpOf("own:anna", E2e.sha256("drei".toByteArray())))))
    }

    @Test fun feedResetRebuildsCopy() = runBlocking {
        for (i in 1..5) fs.upload("", "f$i", 1, null, "f$i", { ByteArrayInputStream(byteArrayOf(i.toByte())) })
        fs.delete(listOf("f1")); fs.purge(fs.trash().single().id)
        // a second device that was offline for long: its saved position is before the purge
        val idx2 = MemIndex().apply { seq = 1 }
        val fs2 = StoreFs(srv, { mapOf(own.id to own) }, "anna", idx2, MemPending()) { _, _, _ -> emptyMap() }
        fs2.sync()
        assertEquals(1, idx2.clears)
        assertEquals(listOf("f2", "f3", "f4", "f5"), fs2.list("").map { it.name }.sorted())
    }

    @Test fun purgeAllRebuildsTheCopyOnlyOnce() = runBlocking {
        for (i in 1..4) fs.upload("", "f$i", 1, null, "f$i", { ByteArrayInputStream(byteArrayOf(i.toByte())) })
        fs.delete(listOf("f1", "f2", "f3"))
        val before = idx.clears
        fs.purgeAll(fs.trash().map { it.id })
        assertTrue(fs.trash().isEmpty())
        assertEquals(listOf("f4"), fs.list("").filter { !it.dir }.map { it.name })
        assertEquals(1, idx.clears - before)          // one rebuild for all, not one per photo
    }

    /** f1..fn uploaded and in the trash; returns their ids. */
    // ---- edited photos: the version and the original hidden behind it are one photo
    private suspend fun x(id: String, vararg p: Pair<String, String>) =
        fs.updateMeta(fs.node(id)!!, JSONObject().put("x", JSONObject().apply { p.forEach { (k, v) -> put(k, v) } }))
    /** Original and [times] versions; the older ones lie in the trash, like after saving again and again. */
    private suspend fun edited(name: String, times: Int): Pair<String, List<String>> {
        suspend fun up(n: String) = fs.upload("Galerie/2026/12", n, 5, "image/jpeg", n, { data(n.hashCode() and 0xfff).inputStream() })
        val o = up("$name.jpg")
        val v = (1..times).map { up("${name}_bearbeitet_$it.jpg").also { id -> x(id, "orig" to o) } }
        x(o, "hiddenBy" to v.last())
        if (times > 1) fs.deleteIds(v.dropLast(1))
        return o to v
    }
    private fun there() = fs.files().map { it.id }.toSet()

    @Test fun editedPhotoIsDeletedAndBroughtBackWithItsOriginal() = runBlocking {
        val (o, v) = edited("a", 1)
        val (other, _) = edited("b", 1)
        fs.deletePhotos(v)
        assertTrue("the original must not turn up again", o !in there() && v[0] !in there())
        assertEquals("one entry", v, fs.trash().map { it.id })
        fs.restorePhotos(v)
        assertTrue(there().containsAll(v + o))
        assertEquals("hidden again", v[0], fs.node(o)!!.meta.getJSONObject("x").getString("hiddenBy"))
        fs.deletePhotos(v)
        fs.purgePhotos(v)
        assertTrue(o !in srv.nodes && v[0] !in srv.nodes)
        assertTrue("other photos stay", other in there())
        assertEquals(emptyList<Any>(), fs.trash())
    }

    @Test fun emptyTrashTakesTheHiddenOriginalAlong() = runBlocking {
        val (o, v) = edited("a", 2)
        fs.deletePhotos(v.takeLast(1))
        assertEquals("the older version was in the trash before", v.toSet(), fs.trash().map { it.id }.toSet())
        fs.emptyTrash()
        assertTrue((v + o).none { it in srv.nodes })
    }

    @Test fun originalStaysWhereAnotherVisiblePhotoNeedsItOrItIsNotMine() = runBlocking {
        val (o, v) = edited("a", 2)
        fs.restoreAll(v.take(1))
        fs.deletePhotos(v.takeLast(1))
        assertTrue(o in there() && v[0] in there())
        val (o2, v2) = edited("b", 1)
        fs.mkdirs("Familie/x"); fs.move(listOf(fs.pathOf(fs.node(v2[0])!!)), "Familie/x")
        fs.deletePhotos(v2)
        assertTrue("another space", o2 in there())
    }

    @Test fun deletedEarlierOrByAnOldAppStaysAsItIs() = runBlocking {
        val (o, v) = edited("a", 1)
        fs.deleteIds(v)                                             // old app: only the version
        assertTrue(o in there())
        assertEquals(v, fs.trash().map { it.id })
        fs.purgePhotos(v)                                           // the original is visible: it is not touched
        assertTrue(o in there())
    }

    @Test fun lockingTakesOriginalAndOlderVersionsAlongAlsoFromTheTrash() = runBlocking {
        val (o, v) = edited("a", 3)
        val (o2, v2) = edited("b", 1)
        val list = fs.wholePhotos(listOf(fs.node(v[2])!!)).map { it.id }
        assertEquals("the chosen one last", v[2], list.last())
        assertEquals((v + o).toSet(), list.toSet())
        // an edit that was thrown away: the original is chosen, its version lies in the trash
        x(o2); fs.deleteIds(v2)
        assertEquals(v2 + o2, fs.wholePhotos(listOf(fs.node(o2)!!)).map { it.id })
    }

    @Test fun editedPhotoGoesIntoTheLockedFolderAndBackAsAWhole() = runBlocking {
        val (o, v) = edited("a", 3)
        val prefs = object : StoreHttp by srv {
            var skip: String? = null
            override suspend fun get(path: String): JSONObject = if (!path.endsWith("/prefs")) srv.get(path)
                else JSONObject().put("prefs", JSONObject().apply { skip?.let { put("backup-skip", it) } }).put("seqs", JSONObject())
            override suspend fun put(path: String, body: JSONObject): JSONObject =
                if ("/prefs/" in path) JSONObject().also { skip = body.getString("blob") } else srv.put(path, body)
        }
        val key = SpaceKey.create("locked:anna").first
        val s = LockedSession(key)
        val store = LockedStore(prefs, "anna")
        store.moveIn(s, own, fs.wholePhotos(listOf(fs.node(v[2])!!)))
        fs.sync(tidy = false)
        assertTrue("nothing of it is left outside", (v + o).all { srv.nodes[it]!!.getString("space") == "locked:anna" && fs.node(it) == null })
        assertEquals("older versions stay deleted in there", setOf(o, v[2]), s.files().map { it.id }.toSet())
        assertEquals("one photo is to be seen there", listOf(v[2]), withoutOriginals(s.files()).map { it.id })
        assertEquals("nothing of it is backed up again", 4, LockedApi(prefs, "anna").backupSkip(own).size)
        store.moveOut(s, own, listOf(v[2]), fs)
        assertEquals(setOf(o, v[2]), there())
        assertEquals(v[2], fs.node(o)!!.meta.getJSONObject("x").getString("hiddenBy"))
        assertEquals("only the older versions are still locked", 2, LockedApi(prefs, "anna").backupSkip(own).size)
    }

    private suspend fun inTrash(n: Int): List<String> {
        for (i in 1..n) fs.upload("", "f$i", 1, null, "f$i", { ByteArrayInputStream(byteArrayOf(i.toByte())) })
        fs.delete((1..n).map { "f$it" })
        srv.posts.clear(); srv.paths.clear()
        return fs.trash().map { it.id }
    }

    @Test fun manyTrashItemsGoInOneRequest() = runBlocking {
        val ids = inTrash(6)
        val before = idx.clears
        assertEquals(4, fs.purgeAll(ids.take(4)))
        assertEquals(listOf("/api/store/purge" to 4), srv.posts.toList())
        assertEquals(1, idx.clears - before)
        assertEquals(2, fs.restoreAll(ids.drop(4)))
        assertEquals(listOf("/api/store/purge" to 4, "/api/store/restore" to 2), srv.posts.toList())
        assertTrue(fs.trash().isEmpty())
        assertEquals(2, fs.list("").count { !it.dir })
        assertEquals(0, fs.purgeAll(emptyList()))
        assertEquals(2, srv.posts.size)
    }

    @Test fun moreThanAThousandAreSplit() = runBlocking {
        val ids = inTrash(3) + (1..1500).map { "weg$it" }      // the server skips what is already gone
        fs.purgeAll(ids)
        assertEquals(listOf(1000, 503), srv.posts.map { it.second })
        assertTrue(fs.trash().isEmpty())
    }

    @Test fun trashGoesOnWhenAnotherDeviceWasFaster() = runBlocking {
        val ids = inTrash(5)
        // the other device removes one for good and restores another one
        val other = StoreFs(srv, { mapOf(own.id to own, fam.id to fam) }, "anna", MemIndex(), MemPending()) { _, _, _ -> emptyMap() }
        other.sync(); other.purge(ids[0]); other.restore(ids[1])
        assertEquals(1, fs.restoreAll(listOf(ids[0], ids[2])))           // 404 -> the rest
        // this device has the news now; a third one with an old copy meets the restored item
        val ids2 = ids.drop(3)
        assertEquals(2, fs.purgeAll(listOf(ids[1]) + ids2))              // 409 -> the rest, the restored one stays
        assertTrue(fs.trash().isEmpty())
        assertEquals(setOf(ids[1], ids[2]), srv.nodes.values.filter { it.getString("kind") == "file" }.map { it.getString("id") }.toSet())
    }

    @Test fun realRefusalIsReported() = runBlocking {
        val ids = inTrash(2)
        srv.refuse = true
        try { fs.purgeAll(ids); fail("409 erwartet") } catch (e: E2eException) { assertEquals(409, e.code) }
        assertEquals(1, srv.posts.size)                                   // not again and again
        assertEquals(2, fs.trash().size)
    }

    @Test fun photoCheckOnlyCountsCopiesInTheBackupFolder() = runBlocking {
        val fp = fs.fpOf("own:anna", E2e.sha256("foto".toByteArray()))
        fs.mkdirs("Urlaub")
        fs.upload("Urlaub", "a.jpg", 1, null, "u", { ByteArrayInputStream("foto".toByteArray()) })
        assertNull(fs.findByFp("own:anna", fp, under = StoreFs.BACKUP))       // a copy elsewhere is no backup
        fs.mkdirs("Handy-Backup/P/Fotos")
        fs.upload("Handy-Backup/P/Fotos", "a.jpg", 1, null, "b", { ByteArrayInputStream("foto".toByteArray()) })
        assertEquals("Handy-Backup/P/Fotos/a.jpg", fs.pathOf(fs.findByFp("own:anna", fp, under = StoreFs.BACKUP)!!))
        fs.delete(listOf("Handy-Backup/P"))
        assertNull(fs.findByFp("own:anna", fp, under = StoreFs.BACKUP))       // in the trash: back it up again
    }

    @Test fun photoDataSurvivesRenameMoveAndCanBeAdded() = runBlocking {
        val x = JSONObject().put("lat", 48.1).put("cam", "Pixel")
        fs.upload("Galerie/2026/11", "a.jpg", 1, "image/jpeg", "a", { ByteArrayInputStream(data(10)) }, extra = JSONObject().put("x", x))
        fs.rename("Galerie/2026/11/a.jpg", "b.jpg")
        fs.move(listOf("Galerie/2026/11/b.jpg"), StoreFs.FAMILY)
        val n = fs.find("Familie/b.jpg")!!
        assertEquals("Pixel", n.meta.getJSONObject("x").getString("cam"))
        fs.updateMeta(n, JSONObject().put("x", JSONObject(x.toString()).put("w", 4000)))
        assertEquals(4000, fs.node(n.id)!!.meta.getJSONObject("x").getInt("w"))
        assertEquals("b.jpg", fs.node(n.id)!!.name)
        assertArrayEquals(data(10), fs.openStream(fs.node(n.id)!!).readBytes())
    }

    @Test fun favoritesAndAlbumsComeFromTheFeed() = runBlocking {
        fs.upload("Galerie", "a.jpg", 1, "image/jpeg", "a", { ByteArrayInputStream(data(10)) })
        fs.upload("Galerie", "b.jpg", 1, "image/jpeg", "b", { ByteArrayInputStream(data(11)) })
        val a = fs.find("Galerie/a.jpg")!!.id; val b = fs.find("Galerie/b.jpg")!!.id
        fs.setFlags(listOf(a), favorite = true)
        fs.setFlags(listOf(a), archived = true)
        assertEquals(true to true, fs.flags(a)); assertNull(fs.flags(b))
        val al = fs.putAlbum(null, "own:anna", "Urlaub", shared = false)
        fs.albumItems(al, add = listOf(a, b))
        fs.albumItems(al, remove = listOf(a))
        assertEquals(listOf("Urlaub"), fs.albums().map { it.name })
        assertEquals(listOf(b), fs.albums().single().items)
        assertTrue(!srv.albums[al]!!.toString().contains("Urlaub"))
        // a fresh start reads them from the saved copy, the next device from the feed
        val again = StoreFs(srv, { mapOf(own.id to own) }, "anna", idx, MemPending()) { _, _, _ -> emptyMap() }
        again.sync()
        assertEquals(true to true, again.flags(a)); assertEquals("Urlaub", again.albums().single().name)
        fs.deleteAlbum(al)
        assertTrue(fs.albums().isEmpty())
    }

    @Test fun galleryFolderHiddenInOwnTop() = runBlocking {
        fs.mkdirs("Galerie/2026/11")
        assertEquals(listOf("Familie"), fs.list("").map { it.name })
    }

    @Test fun filesLeaveOutTrashAndFilesInDeletedFolders() = runBlocking {
        fs.upload("Galerie/2026/11", "a.jpg", 1, "image/jpeg", "a", { ByteArrayInputStream("A".toByteArray()) })
        fs.upload("Alt", "b.jpg", 1, "image/jpeg", "b", { ByteArrayInputStream("B".toByteArray()) })
        fs.upload("", "c.jpg", 1, "image/jpeg", "c", { ByteArrayInputStream("C".toByteArray()) })
        fs.delete(listOf("Alt", "c.jpg"))
        assertEquals(listOf("a.jpg"), fs.files().map { it.name })
        assertEquals("Galerie/2026/11/a.jpg", fs.pathOf(fs.files().single()))
        assertTrue(fs.allIds().size > fs.files().size)
    }

    @Test fun backupFolderHiddenInOwnTop() = runBlocking {
        fs.mkdirs("Handy-Backup/Pixel/Fotos")
        fs.mkdirs("Dokumente")
        assertEquals(listOf("Dokumente", "Familie"), fs.list("").map { it.name })
        assertTrue(fs.list("").single { it.name == "Familie" }.dir)
        assertEquals(listOf("Pixel"), fs.list("Handy-Backup").map { it.name })
    }

    /** What the server's changeover (bcc.migrate) writes: key wrapped with the PUBLIC space key, album name sealed for the space. */
    private fun serverNode(sk: SpaceKey, parent: String?, name: String, content: ByteArray?, created: Long = 1L): String {
        val id = E2e.newId(); val fk = E2e.newKey(); val pub = E2e.publicFromRaw(E2e.publicFromScalar(sk.d))
        val prefix = ByteArray(8) { 1 }
        val meta = JSONObject().put("n", name).put("m", 1700000000L)
        if (content != null) meta.put("s", content.size).put("np", E2e.b64(prefix))
            .put("h", java.security.MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) })
        val chunks = if (content == null) 0 else E2e.chunksFor(content.size.toLong())
        srv.nodes[id] = JSONObject().put("id", id).put("space", sk.id).put("parent", parent ?: JSONObject.NULL)
            .put("kind", if (content == null) "dir" else "file").put("meta", E2e.seal(fk, meta.toString().toByteArray(), "meta:$id"))
            .put("fkwrap", E2e.eciesWrap(pub, fk, E2e.INFO_FK_PUB, "node:$id")).put("fkwrap_kind", "pub")
            .put("size", if (content == null) 0 else (content.size + 4095) / 4096 * 4096).put("chunks", chunks).put("fp", JSONObject.NULL)
            .put("complete", true).put("deleted_at", JSONObject.NULL).put("by", "anna").put("created_at", created).put("updated_at", 1L).put("seq", ++srv.seq)
        return id
    }

    @Test fun tidiesUpAfterTheServerChangeover() = runBlocking {
        fs.mkdir("", "Handy-Backup")                                     // the app was faster than the changeover
        fs.upload("Handy-Backup", "neu.jpg", 1, "image/jpeg", "n", { ByteArrayInputStream(data(10)) })
        val old = serverNode(own, null, "Handy-Backup", null)
        serverNode(own, old, "alt.txt", ByteArray(0))
        val pub = E2e.publicFromRaw(E2e.publicFromScalar(own.d))
        val aid = E2e.newId()
        srv.albums[aid] = JSONObject().put("id", aid).put("owner", "anna").put("space", own.id).put("shared", false).put("cover", JSONObject.NULL)
            .put("items", JSONArray()).put("deleted", false).put("seq", ++srv.seq)
            .put("meta", "p." + E2e.eciesWrap(pub, JSONObject().put("n", "Ferien").toString().toByteArray(), E2e.INFO_FK_PUB, "album:$aid"))
        assertEquals("Ferien", run { fs.sync(); fs.albums().single().name })
        assertTrue(srv.nodes.values.none { it.getString("fkwrap_kind") == "pub" })
        assertEquals(E2e.fp(own.fpKey, java.security.MessageDigest.getInstance("SHA-256").digest(ByteArray(0))),
            srv.nodes.values.single { it.getString("kind") == "file" && fs.node(it.getString("id"))!!.name == "alt.txt" }.getString("fp"))
        assertTrue(!srv.albums[aid]!!.getString("meta").startsWith("p."))
        assertEquals("Ferien", fs.albums().single().name)
        assertEquals(1, fs.children(own.id, null).count { it.dir && it.name == "Handy-Backup" })     // merged into one folder
        assertEquals(setOf("neu.jpg", "alt.txt"), fs.list("Handy-Backup").map { it.name }.toSet())
        val n = srv.rewraps
        fs.sync()
        assertEquals(n, srv.rewraps)                                       // nothing left to do
    }

    @Test fun backupKnowsPhotosOfTheChangeoverBeforeTheyAreTidied() = runBlocking {
        fun hex(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        val old = serverNode(own, null, "Handy-Backup", null)
        serverNode(own, old, "alt.jpg", "alt".toByteArray())                 // moved in by the server: no fingerprint yet
        srv.failRewrap = true
        fs.upload("Galerie/2026/11", "neu.jpg", 1, "image/jpeg", "n", { ByteArrayInputStream("neu".toByteArray()) })
        val other = StoreFs(srv, { mapOf(own.id to own, fam.id to fam) }, "anna", MemIndex(), MemPending()) { _, _, _ -> emptyMap() }
        assertEquals(setOf(hex("alt".toByteArray()), hex("neu".toByteArray())),
            other.known(listOf(own.id, fam.id), listOf(hex("alt".toByteArray()), hex("neu".toByteArray()), hex("nie".toByteArray()))))
    }

    @Test fun lockedPhotoTombstoneIsDroppedNotUnreadable() = runBlocking {
        fs.upload("Galerie/2026/11", "geheim.jpg", 1, "image/jpeg", "g", { ByteArrayInputStream(data(5)) })
        val id = fs.files().single { it.name == "geheim.jpg" }.id
        // the photo moved into locked:anna: without locked=1 the server sends an empty deleted row in the own space
        srv.nodes[id]!!.put("space", own.id).put("parent", JSONObject.NULL).put("meta", "").put("fkwrap", "").put("fp", JSONObject.NULL)
            .put("size", 0).put("chunks", 0).put("deleted_at", 2000L).put("seq", ++srv.seq)
        fs.sync()
        assertNull(fs.node(id))
        assertEquals(0, fs.unreadable)
        assertTrue(fs.trash().none { it.id == id })
        val again = StoreFs(srv, { mapOf(own.id to own, fam.id to fam) }, "anna", idx, MemPending()) { _, _, _ -> emptyMap() }
        again.sync()                                                       // from the local copy: still gone
        assertNull(again.node(id))
        assertEquals(0, again.unreadable)
    }

    @Test fun chunkAadUsesSrc() = runBlocking {
        fs.upload("Galerie", "a.jpg", 1, "image/jpeg", "a", { ByteArrayInputStream(data(10)) })
        val o = fs.find("Galerie/a.jpg")!!
        // a shared entry: own meta + file key, the original's encrypted content (sealed with the original's id)
        val lid = E2e.newId()
        srv.nodes[lid] = JSONObject(srv.nodes[o.id].toString()).put("id", lid).put("src", o.id)
            .put("meta", E2e.seal(o.fk, o.meta.toString().toByteArray(), "meta:$lid")).put("fkwrap", own.wrapFk(lid, o.fk)).put("seq", ++srv.seq)
        srv.chunks["$lid/c0"] = srv.chunks["${o.id}/c0"]!!
        srv.chunks["$lid/t256"] = srv.chunks["${o.id}/t256"]!!
        fs.sync()
        val l = fs.node(lid)!!
        assertEquals(o.id, l.src)
        assertEquals(o.id, l.contentId())
        assertArrayEquals(data(10), fs.chunk(l, 0).copyOf(10))
        assertArrayEquals("small".toByteArray(), fs.thumb(l, 256))
    }

    @Test fun sendsV2OnlyWithAlbums() = runBlocking {
        fs.sync()
        assertTrue(srv.paths.filter { it.startsWith("/api/store/changes") }.none { "v=2" in it })
        val f2 = StoreFs(srv, { mapOf(own.id to own) }, "anna", MemIndex(), MemPending()) { _, _, _ -> emptyMap() }.apply { sharedAlbums = true }
        f2.sync()
        assertTrue(srv.paths.last { it.startsWith("/api/store/changes") }.endsWith("&v=2"))
    }

    @Test fun dropsVanishedAlbumSpace() = runBlocking {
        val alb = SpaceKey.create("album:x").first
        val ks = java.util.concurrent.ConcurrentHashMap(mapOf(own.id to own, alb.id to alb))
        val list = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { add(alb.id) }
        val f2 = StoreFs(srv, { HashMap(ks) }, "anna", idx, MemPending()) { _, _, _ -> emptyMap() }.apply { sharedAlbums = true; albumList = { AlbumList(list.toSet(), System.nanoTime()) } }
        val nid = serverNode(alb, null, "s.jpg", data(5))
        srv.albums["x"] = JSONObject().put("id", "x").put("owner", "ben").put("space", alb.id)
            .put("meta", E2e.seal(alb.nk, JSONObject().put("n", "Urlaub").toString().toByteArray(), "album:x"))
            .put("shared", true).put("cover", JSONObject.NULL).put("deleted", false).put("items", JSONArray(listOf(nid))).put("seq", ++srv.seq)
        f2.sync(tidy = false)
        assertNotNull(f2.node(nid))
        assertEquals(listOf("Urlaub"), f2.albums().map { it.name })
        ks.remove(alb.id); list.remove(alb.id)                       // left the album / it was deleted
        f2.sync(tidy = false)
        assertNull(f2.node(nid))
        assertTrue(f2.albums().isEmpty())
        assertTrue(f2.files().none { it.space == alb.id })
        assertEquals(0, f2.unreadable)
        val again = StoreFs(srv, { HashMap(ks) }, "anna", idx, MemPending()) { _, _, _ -> emptyMap() }.apply { sharedAlbums = true; albumList = { AlbumList(list.toSet(), System.nanoTime()) } }
        again.sync(tidy = false)                                     // the saved copy no longer has them either
        assertNull(again.node(nid))
        assertTrue(again.albums().isEmpty())
        assertEquals(0, again.unreadable)
    }

    @Test fun keepsAlbumRowsThatArriveBeforeTheirKey() = runBlocking {
        val alb = SpaceKey.create("album:y").first
        val ks = java.util.concurrent.ConcurrentHashMap(mapOf(own.id to own))
        var list: AlbumList? = null                                  // server album list not loaded yet
        val f2 = StoreFs(srv, { HashMap(ks) }, "anna", MemIndex(), MemPending()) { _, _, _ -> emptyMap() }.apply { sharedAlbums = true; albumList = { list } }
        val stale = AlbumList(emptySet(), System.nanoTime())         // asked for before the album was shared with me
        val nid = serverNode(alb, null, "s.jpg", data(5))
        f2.sync(tidy = false)                                        // rows of a just shared album come before its key
        assertNull(f2.node(nid))
        list = stale
        f2.sync(tidy = false)                                        // an old list does not know the album yet: keep
        assertNull(f2.node(nid))
        list = AlbumList(setOf(alb.id), System.nanoTime())
        f2.sync(tidy = false)                                        // new list knows it, key still missing: keep
        ks[alb.id] = alb
        f2.redecrypt()                                               // key arrived: the rows open now
        assertNotNull(f2.node(nid))
    }

    @Test fun redecryptDoesNothingWhileTheKeysStayTheSame() = runBlocking {
        val f2 = StoreFs(srv, { mapOf(own.id to own, fam.id to fam) }, "anna", MemIndex(), MemPending()) { _, _, _ -> emptyMap() }
        repeat(3) { serverNode(own, null, "o$it.jpg", data(5)) }
        f2.sync(tidy = false)
        val before = f2.decrypted
        f2.redecrypt()                                               // called on every refresh: same keys -> no work
        assertEquals(before, f2.decrypted)
    }

    @Test fun redecryptOnlyOpensRowsOfSpacesWhoseKeyChanged() = runBlocking {
        val alb = SpaceKey.create("album:w").first
        val ks = java.util.concurrent.ConcurrentHashMap(mapOf(own.id to own))
        val f2 = StoreFs(srv, { HashMap(ks) }, "anna", MemIndex(), MemPending()) { _, _, _ -> emptyMap() }.apply { sharedAlbums = true }
        repeat(4) { serverNode(own, null, "o$it.jpg", data(5)) }
        val nid = serverNode(alb, null, "s.jpg", data(5))
        f2.sync(tidy = false)
        assertNull(f2.node(nid))
        val before = f2.decrypted
        ks[alb.id] = alb
        f2.redecrypt()
        assertNotNull(f2.node(nid))
        assertEquals(before + 1, f2.decrypted)                       // only the album row, not the own photos again
        ks.remove(alb.id)
        f2.redecrypt()                                               // key gone (album left): its entry leaves too
        assertNull(f2.node(nid))
    }

    @Test fun startsFromTheSnapshotWithoutDecryptingAgain() = runBlocking {
        val idx2 = MemIndex(); val cache = MemCache()
        val keys = { mapOf(own.id to own, fam.id to fam) }
        val f1 = StoreFs(srv, keys, "anna", idx2, MemPending(), cache = cache) { _, _, _ -> emptyMap() }
        val a = serverNode(own, null, "a.jpg", data(5)); serverNode(fam, null, "b.jpg", data(5))
        f1.sync(tidy = false)
        f1.flushCache()
        assertNotNull(cache.data)
        val f2 = StoreFs(srv, keys, "anna", idx2, MemPending(), cache = cache) { _, _, _ -> emptyMap() }
        f2.sync(tidy = false)
        assertEquals(0L, f2.decrypted)                               // opened from the snapshot, nothing decrypted
        assertEquals(f1.files().map { it.name }.sorted(), f2.files().map { it.name }.sorted())
        assertEquals(f1.node(a)!!.metaText, f2.node(a)!!.metaText)
        assertArrayEquals(f1.node(a)!!.fk, f2.node(a)!!.fk)
        assertEquals(f1.pathOf(f1.node(a)!!), f2.pathOf(f2.node(a)!!))
    }

    @Test fun staleOrForeignSnapshotIsIgnored() = runBlocking {
        val idx2 = MemIndex(); val cache = MemCache()
        val keys = { mapOf(own.id to own) }
        val f1 = StoreFs(srv, keys, "anna", idx2, MemPending(), cache = cache) { _, _, _ -> emptyMap() }
        serverNode(own, null, "a.jpg", data(5))
        f1.sync(tidy = false); f1.flushCache()
        idx2.seq += 1                                                // the copy moved on after the snapshot (app was killed)
        val f2 = StoreFs(srv, keys, "anna", idx2, MemPending(), cache = cache) { _, _, _ -> emptyMap() }
        f2.sync(tidy = false)
        assertEquals(1L, f2.decrypted)                               // built again from the saved rows
        val f3 = StoreFs(srv, keys, "bert", idx2, MemPending(), cache = MemCache().apply { data = cache.data }) { _, _, _ -> emptyMap() }
        f3.sync(tidy = false)                                        // someone else's snapshot: never used
        assertEquals(1L, f3.decrypted)
    }

    @Test fun snapshotThenOpensRowsOfANewKey() = runBlocking {
        val alb = SpaceKey.create("album:v").first
        val ks = java.util.concurrent.ConcurrentHashMap(mapOf(own.id to own))
        val idx2 = MemIndex(); val cache = MemCache()
        val f1 = StoreFs(srv, { HashMap(ks) }, "anna", idx2, MemPending(), cache = cache) { _, _, _ -> emptyMap() }.apply { sharedAlbums = true }
        serverNode(own, null, "a.jpg", data(5)); val nid = serverNode(alb, null, "s.jpg", data(5))
        f1.sync(tidy = false); f1.flushCache()
        assertEquals(1, f1.unreadable)
        ks[alb.id] = alb
        val f2 = StoreFs(srv, { HashMap(ks) }, "anna", idx2, MemPending(), cache = cache) { _, _, _ -> emptyMap() }.apply { sharedAlbums = true }
        f2.sync(tidy = false)
        assertNotNull(f2.node(nid))
        assertEquals(1L, f2.decrypted)                               // only the album row
        assertEquals(0, f2.unreadable)
    }

    @Test fun reportsAlbumEntriesThatLeaveTheDevice() = runBlocking {
        val alb = SpaceKey.create("album:z").first
        val ks = java.util.concurrent.ConcurrentHashMap(mapOf(own.id to own, alb.id to alb))
        val list = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { add(alb.id) }
        val gone = ArrayList<Node>()
        val f2 = StoreFs(srv, { HashMap(ks) }, "anna", MemIndex(), MemPending()) { _, _, _ -> emptyMap() }
            .apply { sharedAlbums = true; albumList = { AlbumList(list.toSet(), System.nanoTime()) }; onGone = { gone += it } }
        val a = serverNode(alb, null, "a.jpg", data(5))
        val b = serverNode(alb, null, "b.jpg", data(5))
        val mine = serverNode(own, null, "c.jpg", data(5))
        f2.sync(tidy = false)
        assertTrue(gone.isEmpty())
        // entry removed / original locked: the server sends an empty deleted row
        srv.nodes[a] = JSONObject(srv.nodes[a].toString()).put("meta", "").put("fkwrap", "").put("deleted_at", 5L).put("seq", ++srv.seq)
        f2.sync(tidy = false)
        assertEquals(listOf(a), gone.map { it.id })
        assertEquals(1700000000L, gone.single().mtime)
        gone.clear()
        list.remove(alb.id); ks.remove(alb.id)                       // left the album
        f2.sync(tidy = false)
        assertEquals(listOf(b), gone.map { it.id })
        assertNotNull(f2.node(mine))
    }

    @Test fun readingStaysPossibleWhileTheFeedIsDecrypted() = runBlocking {
        fs.upload("", "a.txt", 1, null, "a", { ByteArrayInputStream(data(3)) })
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val block = java.util.concurrent.atomic.AtomicBoolean(true)
        // a second device copy whose key lookup is slow (like thousands of rows during the changeover)
        val slow = StoreFs(srv, {
            if (block.compareAndSet(true, false)) { entered.countDown(); release.await() }
            mapOf(own.id to own, fam.id to fam)
        }, "anna", MemIndex(), MemPending()) { _, _, _ -> emptyMap() }
        val t = Thread { runBlocking { slow.sync() } }.apply { start() }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val reader = java.util.concurrent.Executors.newSingleThreadExecutor().submit<Int> { slow.children(own.id, null).size }
        val ok = try { reader.get(2, java.util.concurrent.TimeUnit.SECONDS); true } catch (e: java.util.concurrent.TimeoutException) { false }
        release.countDown(); t.join(5000)
        assertTrue("the file list must not wait for the decryption", ok)
        assertTrue(slow.list("").any { it.name == "a.txt" })
    }
}

/** /api/store/prefs with the server's version check (seq; 409 on a mismatch). [race] runs before a write once. */
class FakePrefs : Http {
    val blobs = HashMap<String, Pair<String, Long>>()
    var seq = 10L
    var race: (() -> Unit)? = null
    var puts = 0
    override suspend fun get(path: String): JSONObject {
        check(path == "/api/store/prefs")
        val p = JSONObject(); val s = JSONObject()
        blobs.forEach { (k, v) -> p.put(k, v.first); s.put(k, v.second) }
        return JSONObject().put("prefs", p).put("seqs", s)
    }
    override suspend fun put(path: String, body: JSONObject): JSONObject {
        puts++
        race?.also { race = null }?.invoke()
        val k = path.removePrefix("/api/store/prefs/")
        if (body.has("seq") && (blobs[k]?.second ?: 0L) != body.getLong("seq")) throw E2eException(409, "geändert")
        blobs[k] = body.getString("blob") to ++seq
        return JSONObject().put("ok", true).put("seq", seq)
    }
    override suspend fun post(path: String, body: JSONObject): JSONObject = throw UnsupportedOperationException()
    override suspend fun delete(path: String): JSONObject = throw UnsupportedOperationException()
}

class PrefsTest {
    private val own = SpaceKey("own:anna", ByteArray(32) { 7 })

    @Test fun backupSkipReadsTheSealedListLowerCase() = runBlocking {
        val srv = FakePrefs()
        assertEquals(emptySet<String>(), StorePrefs.backupSkip(srv, own))
        srv.blobs[StorePrefs.BACKUP_SKIP] = StorePrefs.seal(own, StorePrefs.BACKUP_SKIP, "[\"AB12\",\"cd34\"]") to 3L
        assertEquals(setOf("ab12", "cd34"), StorePrefs.backupSkip(srv, own))
        // sealed for another key name: not readable -> throws (callers fail closed)
        srv.blobs[StorePrefs.BACKUP_SKIP] = StorePrefs.seal(own, "other", "[]") to 4L
        assertTrue(runCatching { StorePrefs.backupSkip(srv, own) }.isFailure)
    }

    @Test fun updateMergesWhenAnotherDeviceWroteMeanwhile() = runBlocking {
        val srv = FakePrefs()
        srv.blobs["cleanup-kept"] = StorePrefs.seal(own, "cleanup-kept", "[\"a\"]") to 5L
        srv.race = { srv.blobs["cleanup-kept"] = StorePrefs.seal(own, "cleanup-kept", "[\"a\",\"x\"]") to 6L }
        val union = { add: String -> { cur: String? ->
            val have = StorePrefs.parseShas(cur)
            if (add in have) null else JSONArray((have + add).toList()).toString() } }
        assertEquals("[\"a\",\"x\",\"b\"]", StorePrefs.update(srv, own, "cleanup-kept", union("b")))
        assertEquals(2, srv.puts)
        assertEquals(setOf("a", "x", "b"), StorePrefs.parseShas(StorePrefs.read(srv, own, "cleanup-kept").first))
        // nothing to change: no write
        StorePrefs.update(srv, own, "cleanup-kept", union("x"))
        assertEquals(2, srv.puts)
        // first write of a new key sends seq 0
        StorePrefs.update(srv, own, "neu", { "[]" })
        assertEquals("[]", StorePrefs.read(srv, own, "neu").first)
    }

    @Test fun updateGivesUpAfterThreeConflicts() = runBlocking {
        var writes = 0
        val r = runCatching { StorePrefs.cas<String>({ "v" to 1L }, { _, _ -> writes++; false }, { "w" }) }
        assertEquals(409, (r.exceptionOrNull() as E2eException).code)
        assertEquals(3, writes)
    }
}
