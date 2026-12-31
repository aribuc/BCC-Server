package de.bcc.fotos

import de.bcc.fotos.data.MemPhoto
import de.bcc.fotos.data.Memory
import de.bcc.fotos.data.memories
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.time.LocalDate

/** Rückblicke: the same cases as the website (bcc-platform web/apps/nas/src/photos/memories-vectors.json). */
class MemoriesTest {
    @Test fun vectors() {
        val all = JSONArray(File("../../../bcc-platform/web/apps/nas/src/photos/memories-vectors.json").readText())
        val bad = ArrayList<String>()
        for (i in 0 until all.length()) {
            val v = all.getJSONObject(i)
            val ps = v.getJSONArray("photos")
            val photos = (0 until ps.length()).map { k ->
                val p = ps.getJSONObject(k)
                MemPhoto(p.getString("id"), LocalDate.parse(p.getString("day")),
                    if (p.has("lat")) p.getDouble("lat") else null, if (p.has("lon")) p.getDouble("lon") else null, p.getBoolean("fav"))
            }
            val es = v.getJSONArray("expect")
            val want = (0 until es.length()).map { k ->
                val e = es.getJSONObject(k)
                val ids = e.getJSONArray("ids")
                Memory(e.getString("kind"), e.getString("title"), (0 until ids.length()).map { ids.getString(it) }, e.getString("cover"))
            }
            val got = memories(photos, LocalDate.parse(v.getString("today")))
            if (got != want) bad += "${v.getString("name")}:\n  got  $got\n  want $want"
        }
        assertEquals("", bad.joinToString("\n"))
    }
}
