// Kopie aus bcc-platform/android (net.bcc.app/SrpTest.kt) - dort ändern und mit tools/port-e2e.py übernehmen.
package de.bcc.fotos.e2e

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.math.BigInteger

class SrpTest {
    private val v = JSONObject(File("../../../bcc-platform/server/tests/vectors/srp.json").readText())

    @Test fun groupMatchesServer() {
        assertEquals(v.getString("N"), Srp.N.toString(16))
        assertEquals(v.getInt("g"), Srp.G.toInt())
    }

    @Test fun allCasesMatchServer() {
        val cases = v.getJSONArray("cases")
        assertEquals(3, cases.length())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name"); val pin = c.getString("pin"); val iter = c.getInt("iter")
            val salt = E2e.unb64(c.getString("salt"))
            assertEquals(c.getString("k"), Srp.k.toString(16))
            assertEquals(c.getString("x"), Srp.x(name, pin, salt, iter).toString(16))
            assertEquals(c.getString("v"), Srp.verifier(name, pin, salt, iter).toString(16))
            val p = Srp.proof(name, pin, salt, iter, BigInteger(c.getString("B"), 16), BigInteger(c.getString("a"), 16))
            assertEquals(c.getString("A"), p.A.toString(16))
            assertEquals(c.getString("K"), E2e.b64(p.key))
            assertEquals(c.getString("M1"), E2e.b64(p.m1))
            assertEquals(c.getString("M2"), E2e.b64(p.expectedM2()))
        }
    }
}
