// Kopie aus bcc-platform/android (net.bcc.app/ShareTest.kt) - dort ändern und mit tools/port-e2e.py übernehmen.
package de.bcc.fotos.e2e

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shared albums: a shared entry carries its own meta and file key under the album key (same as share.ts on the website). */
class ShareTest {
    @Test fun linkMetaStripsEditChain() {
        val m = JSONObject("""{"n":"a.jpg","x":{"orig":"o","hiddenBy":"h","taken":5}}""")
        val out = Share.linkMeta(m)
        assertEquals("a.jpg", out.getString("n"))
        assertEquals(setOf("taken"), out.getJSONObject("x").keys().asSequence().toSet())
        assertEquals(5, out.getJSONObject("x").getInt("taken"))
        assertTrue(m.getJSONObject("x").has("orig"))                                  // input unchanged
        assertTrue(!Share.linkMeta(JSONObject("""{"n":"b.jpg","x":{"orig":"o"}}""")).has("x"))
    }

    @Test fun linkBodyRoundTrip() {
        val b = SpaceKey.create("album:AAAAAAAAAAAAAAAAAAAAAA").first
        val fk = E2e.newKey()
        val sha = "ab".repeat(32)
        val meta = JSONObject().put("n", "a.jpg").put("h", sha).put("x", JSONObject().put("orig", "o").put("taken", 9))
        val n = Node("orig1", "own:anna", null, false, "a.jpg", 10, 1, "image/jpeg", sha, null, null, "anna", null, fk, null, 1, "rk", 1, meta)
        val body = Share.linkBody(n, b, "new1")
        assertArrayEquals(fk, b.unwrapFk("new1", body.getString("fkwrap"), "rk"))
        val m = JSONObject(String(E2e.open(fk, body.getString("meta"), "meta:new1"), Charsets.UTF_8))
        assertEquals("a.jpg", m.getString("n"))
        assertTrue(!m.getJSONObject("x").has("orig"))
        assertEquals("orig1", body.getString("src"))
        assertEquals(b.id, body.getString("space"))
        val shaBytes = ByteArray(32) { 0xab.toByte() }
        assertEquals(E2e.fp(b.fpKey, shaBytes), body.getString("fp"))
    }

    @Test fun partnerTodoPicksOwnNewMedia() {
        fun ph(id: String, w: Long, space: String = "own:anna", archived: Boolean = false, sha: String? = "s$id", media: Boolean = true) =
            Share.PartnerPhoto(id, w, space, archived, sha, media)
        val list = listOf(ph("new", 300), ph("old", 100), ph("mid", 200), ph("lk", 250, space = "locked:anna"), ph("fam", 260, space = "family"),
            ph("arc", 270, archived = true), ph("nosha", 280, sha = null), ph("doc", 290, media = false), ph("done", 295))
        assertEquals(listOf("mid", "new"), Share.partnerTodo(list, "own:anna", 150, setOf("done")))
        assertEquals(listOf("old"), Share.partnerTodo(list, "own:anna", 0, emptySet(), 1))
    }

    @Test fun albumMetaWithPartnerDate() {
        assertEquals("Urlaub" to null, Share.parseAlbumMeta("""{"n":"Urlaub"}"""))
        assertEquals("Partnerfreigabe mit ben" to 1700000000L, Share.parseAlbumMeta("""{"n":"Partnerfreigabe mit ben","a":1700000000}"""))
        assertEquals("Alter Name" to null, Share.parseAlbumMeta("Alter Name"))
        assertEquals("x" to null, Share.parseAlbumMeta("""{"n":"x","a":"bad"}"""))
    }
}
