package de.bcc.fotos

import android.security.keystore.KeyPermanentlyInvalidatedException
import de.bcc.fotos.e2e.E2e
import de.bcc.fotos.e2e.LockedApi
import de.bcc.fotos.e2e.LockedDeviceInfo
import de.bcc.fotos.e2e.lockedRemoveBlocked
import de.bcc.fotos.e2e.LockedDevice
import de.bcc.fotos.e2e.LockedInvalidated
import de.bcc.fotos.e2e.LockedStore
import de.bcc.fotos.e2e.SpaceKey
import de.bcc.fotos.e2e.Node
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.ZoneOffset

/** Der gesperrte Ordner gegen die Vektoren des Servers (store.json, Abschnitt "locked"), wie die Website (locked.ts). */
class LockedTest {
    private val all = JSONObject(javaClass.classLoader!!.getResource("locked-vectors.json")!!.readText())
    private val v = all.getJSONObject("locked")
    private fun b(k: String) = E2e.unb64(v.getString(k))
    private val me = v.getString("person")
    private val dev = v.getString("device_id")

    @Test
    fun lockedSpaceKeyIsDerivedLikeOnTheServer() {
        val sk = SpaceKey(v.getString("space_id"), b("d"))
        assertEquals("locked:$me", sk.id)
        assertArrayEquals(b("space_kw"), sk.kw)
        assertArrayEquals(b("space_nk"), sk.nk)
        assertArrayEquals(b("space_fp_key"), sk.fpKey)
    }

    @Test
    fun deviceWrapMatchesTheVectorAndOpensWithTheDeviceKey() {
        assertEquals(v.getString("device_pub"), E2e.b64(E2e.publicFromScalar(b("device_d"))))
        // Prüfzeichen zum Vergleichen beim Freigeben: gleich wie die Website (deviceFingerprint) und der Server-Vektor
        assertEquals(v.getString("device_fp"), LockedApi.fingerprint(v.getString("device_pub")))
        val wrap = LockedApi.wrapForDevice(me, dev, b("device_pub"), b("d"), b("device_eph_d"), b("device_nonce"))
        assertEquals(v.getString("device_wrap"), wrap)
        assertArrayEquals(b("d"), LockedApi.unwrapForDevice(me, dev, E2e.privateFromScalar(b("device_d")), v.getString("device_wrap")))
        // eine zufällige Verpackung öffnet genauso
        val again = LockedApi.wrapForDevice(me, dev, b("device_pub"), b("d"))
        assertArrayEquals(b("d"), LockedApi.unwrapForDevice(me, dev, E2e.privateFromScalar(b("device_d")), again))
    }

    @Test
    fun deviceWrapIsBoundToPersonAndDevice() {
        val priv = E2e.privateFromScalar(b("device_d"))
        assertFails { LockedApi.unwrapForDevice(me, "dev-8", priv, v.getString("device_wrap")) }
        assertFails { LockedApi.unwrapForDevice("bert", dev, priv, v.getString("device_wrap")) }
        assertFails { LockedApi.unwrapForDevice(me, dev, E2e.privateFromScalar(b("device_eph_d")), v.getString("device_wrap")) }
    }

    @Test
    fun recoveryWrapMatchesTheVector() {
        assertEquals(v.getString("rc_wrap"), LockedApi.wrapRecovery(me, b("rc_key"), b("d"), b("rc_nonce")))
        assertArrayEquals(b("d"), LockedApi.unwrapRecovery(me, b("rc_key"), v.getString("rc_wrap")))
        assertFails { LockedApi.unwrapRecovery("bert", b("rc_key"), v.getString("rc_wrap")) }
    }

    @Test
    fun prefsBlobMatchesTheVector() {
        val s = all.getJSONObject("space")
        val own = SpaceKey(s.getString("id"), E2e.unb64(s.getString("d")))
        assertArrayEquals(E2e.unb64(s.getString("nk")), own.nk)
        val key = v.getString("prefs_key")
        val plain = v.getString("prefs_value_plain")
        assertEquals(v.getString("prefs_blob"), LockedApi.sealPrefs(own, key, plain, b("prefs_nonce")))
        assertEquals(plain, LockedApi.openPrefs(own, key, v.getString("prefs_blob")))
        assertFails { LockedApi.openPrefs(own, "backup-skip", v.getString("prefs_blob")) }
    }

    @Test
    fun invalidatedKeystoreKeyBecomesLockedInvalidated() {
        // Die Klasse kommt aus android.jar (nur Stubs): ohne Konstruktor anlegen, nur der Typ zählt.
        val f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val e = f.javaClass.getMethod("allocateInstance", Class::class.java).invoke(f, KeyPermanentlyInvalidatedException::class.java) as Throwable
        assertTrue(LockedDevice.mapError(e) is LockedInvalidated)
        assertTrue(LockedDevice.mapError(IOException("x", e)) is LockedInvalidated)      // auch als Ursache
        val other = IOException("anders")
        assertSame(other, LockedDevice.mapError(other))
    }

    @Test
    fun freeNameAndTargetFolderWhenTakenOut() {
        assertEquals("a.jpg", LockedStore.freeName("a.jpg", setOf("b.jpg")))
        assertEquals("a (2).jpg", LockedStore.freeName("a.jpg", setOf("a.jpg")))
        assertEquals("A (3).JPG", LockedStore.freeName("A.JPG", setOf("a.jpg", "a (2).jpg")))
        assertEquals("notiz (2)", LockedStore.freeName("notiz", setOf("notiz")))
        val n = Node("x", "locked:anna", null, false, "a.jpg", 10, 1_700_000_000, "image/jpeg", null, null, null, null, null,
            ByteArray(32), null, 1, "rk", 0, JSONObject().put("x", JSONObject().put("taken", 1_715_524_215L)))
        assertEquals("Galerie/2024/05", LockedStore.dirFor(n, ZoneOffset.UTC))
        val noData = Node("y", "locked:anna", null, false, "b.jpg", 10, 1_700_000_000, null, null, null, null, null, null,
            ByteArray(32), null, 1, "rk", 0)
        assertEquals("Galerie/2023/11", LockedStore.dirFor(noData, ZoneOffset.UTC))
    }

    @Test
    fun thumbCacheKeysAreAllKnownForANode() {
        // jede Größe, die irgendwo angefragt wird, landet auf einem der Schlüssel, die forget() löscht
        val all = ThumbKeys.all(7, 1_700_000_000)
        for (size in listOf(1, 100, 256, 300, 512, 1024, 2048, 4096)) {
            assertTrue("size $size", ThumbKeys.key(7, 1_700_000_000, size) in all)
            assertTrue("cover size $size", ThumbKeys.key(7, 0, size) in all)
            assertTrue(ThumbKeys.key(7, 1_700_000_000, size).startsWith(ThumbKeys.prefix(7)))
        }
        // 512 gibt es nur als 1024er-Datei: nicht zweimal laden und ablegen; alte Einträge gehen trotzdem mit weg
        assertEquals("nas:7:1700000000:1024", ThumbKeys.key(7, 1_700_000_000, 512))
        assertTrue("nas:7:1700000000:512" in all)
        assertEquals(8, all.size)
        // Präfix trennt ids sauber: 7 trifft nicht 77
        assertFalse(ThumbKeys.key(77, 1, 256).startsWith(ThumbKeys.prefix(7)))
    }

    @Test
    fun lastApprovedDeviceWithoutRecoveryCannotBeRemoved() {
        val a = LockedDeviceInfo("a", "Pixel", "p", "w", 0)
        val b = LockedDeviceInfo("b", "Tablet", "p", "w", 0)
        val pending = LockedDeviceInfo("c", "Neu", "p", null, 0)
        assertTrue(lockedRemoveBlocked(listOf(a, pending), "a", hasRecovery = false))
        assertFalse(lockedRemoveBlocked(listOf(a, pending), "a", hasRecovery = true))
        assertFalse(lockedRemoveBlocked(listOf(a, b), "a", hasRecovery = false))
        assertFalse(lockedRemoveBlocked(listOf(a, pending), "c", hasRecovery = false))
        assertFalse(lockedRemoveBlocked(listOf(a), "unbekannt", hasRecovery = false))
    }

    private fun assertFails(block: () -> Unit) {
        try { block() } catch (e: Exception) { return }
        throw AssertionError("hätte scheitern müssen")
    }
}
