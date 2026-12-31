// Kopie aus bcc-platform/android (net.bcc.app/E2eTest.kt) - dort ändern und mit tools/port-e2e.py übernehmen.
package de.bcc.fotos.e2e

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

/** Checks the Kotlin code against the Python reference (server/tests/vectors/store.json). */
class E2eTest {
    private val v = JSONObject(File("../../../bcc-platform/server/tests/vectors/store.json").readText())
    private fun o(k: String) = v.getJSONObject(k)
    private fun b(o: JSONObject, k: String) = E2e.unb64(o.getString(k))

    private fun content(size: Int): ByteArray {
        val pat = "BCC-E2E-".toByteArray()
        return ByteArray(size) { pat[it % 8] }
    }

    @Test fun personKeyAndScalar() {
        val p = o("person")
        val priv = E2e.privateFromPkcs8(b(p, "pkcs8"))
        assertArrayEquals(b(p, "d"), E2e.scalar(priv))
        assertArrayEquals(b(p, "pub"), E2e.publicFromScalar(b(p, "d")))
    }

    @Test fun spaceUnwrapAndDerivations() {
        val p = o("person"); val s = o("space")
        val sk = SpaceKey.unwrap(s.getString("id"), s.getString("wrap"), E2e.privateFromPkcs8(b(p, "pkcs8")))
        assertArrayEquals(b(s, "d"), sk.d)
        assertArrayEquals(b(s, "kw"), sk.kw)
        assertArrayEquals(b(s, "nk"), sk.nk)
        assertArrayEquals(b(s, "fp_key"), sk.fpKey)
        assertArrayEquals(b(s, "pub"), E2e.publicFromScalar(sk.d))
        // bound to the space id
        assertThrows(Exception::class.java) { SpaceKey.unwrap("family", s.getString("wrap"), E2e.privateFromPkcs8(b(p, "pkcs8"))) }
    }

    @Test fun nodeKeysMetaFpThumb() {
        val s = o("space"); val n = o("node")
        val sk = SpaceKey(s.getString("id"), b(s, "d"))
        val id = n.getString("id")
        assertArrayEquals(b(n, "fk"), sk.unwrapFk(id, n.getString("fkwrap_rk"), "rk"))
        assertArrayEquals(b(n, "fk"), sk.unwrapFk(id, n.getString("fkwrap_pub"), "pub"))
        assertThrows(Exception::class.java) { sk.unwrapFk("other", n.getString("fkwrap_rk"), "rk") }
        val fk = b(n, "fk")
        assertEquals(n.getString("meta_plain"), String(E2e.open(fk, n.getString("meta"), "meta:$id")))
        val size = n.getInt("size")
        val data = content(size)
        assertEquals(n.getString("sha256"), E2e.hex(E2e.sha256(data)))
        assertEquals(n.getString("fp"), E2e.fp(sk.fpKey, E2e.sha256(data)))
        assertEquals(n.getInt("chunks"), E2e.chunksFor(size.toLong()))
        assertEquals(n.getLong("size_rounded"), E2e.roundSize(size.toLong()))
        assertEquals("ÿØthumbÿÙ", String(E2e.open(fk, n.getString("thumb"), "thumb:$id:256"), Charsets.ISO_8859_1))
    }

    @Test fun chunksMatchReference() {
        val n = o("node")
        val id = n.getString("id"); val fk = b(n, "fk"); val prefix = b(n, "prefix")
        val data = content(n.getInt("size"))
        val c0 = E2e.chunkSeal(fk, prefix, id, 0, false, data.copyOfRange(0, E2e.CHUNK))
        assertEquals(n.getString("chunk0_sha256"), E2e.hex(E2e.sha256(c0)))
        val c2 = b(n, "chunk2")
        assertArrayEquals(data.copyOfRange(2 * E2e.CHUNK, data.size), E2e.chunkOpen(fk, prefix, id, 2, true, c2))
        // cut off: the "last" flag is bound -> a truncated file is noticed
        assertThrows(Exception::class.java) { E2e.chunkOpen(fk, prefix, id, 2, false, c2) }
        assertThrows(Exception::class.java) { E2e.chunkOpen(fk, prefix, id, 1, true, c2) }
    }

    @Test fun chunkCountsAtEdges() {
        assertEquals(0, E2e.chunksFor(0))
        assertEquals(1, E2e.chunksFor(1))
        assertEquals(1, E2e.chunksFor(E2e.CHUNK.toLong()))
        assertEquals(2, E2e.chunksFor(E2e.CHUNK + 1L))
        assertEquals(0L, E2e.roundSize(0)); assertEquals(4096L, E2e.roundSize(1)); assertEquals(4096L, E2e.roundSize(4096))
    }

    @Test fun pairAndAlbum() {
        val p = o("pair")
        val dev = E2e.privateFromScalar(b(p, "device_d"))
        assertArrayEquals(b(p, "mk"), E2e.eciesUnwrap(dev, p.getString("wrap"), E2e.INFO_PAIR, "pair:" + p.getString("code")))
        val s = o("space"); val a = o("album")
        val sk = SpaceKey(s.getString("id"), b(s, "d"))
        assertEquals(a.getString("name"), String(E2e.open(sk.nk, a.getString("meta"), "album:" + a.getString("id"))))
    }

    @Test fun roundTrips() {
        val (sk, pub) = SpaceKey.create("family")
        assertArrayEquals(E2e.unb64(pub), E2e.publicFromScalar(sk.d))
        val person = E2e.newKeyPair()
        assertArrayEquals(sk.d, SpaceKey.unwrap("family", sk.wrapFor(person.public), person.private).d)
        val fk = E2e.newKey()
        assertArrayEquals(fk, sk.unwrapFk("x", sk.wrapFk("x", fk), "rk"))
        val code = E2e.newRecoveryCode()
        assertEquals(code, E2e.normalizeCode(E2e.formatCode(code).lowercase()))
    }
}
