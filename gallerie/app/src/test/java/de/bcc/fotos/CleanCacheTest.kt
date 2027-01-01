package de.bcc.fotos

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Leftovers that would otherwise stay on the phone for ever. */
class CleanCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun onlyOldLeftoversGo() {
        val cache = tmp.newFolder("cache"); val files = tmp.newFolder("files")
        val all = listOf("share/7/alt.jpg", "share/8/neu.jpg", "share/edit/5/alt.jpg", "share/edit/6/neu.jpg", "cloudmedia/alt.tmp", "cloudmedia/neu.tmp", "motion/alt.mp4", "motion/neu.mp4").map { File(cache, it) } +
            listOf("models/lama-alt.onnx.part", "models/sky-neu.onnx.part", "models/modnet-alt.onnx").map { File(files, it) }
        all.forEach { it.parentFile!!.mkdirs(); it.writeText("x") }
        // the folder counts, for loose files the file itself
        all.filter { "alt" in it.name }.forEach { (if (it.parentFile!!.name in setOf("5", "7")) it.parentFile!! else it).setLastModified(1_000_000) }

        Handoff.cleanOld(cache, files, limit = 2_000_000)

        assertEquals(listOf("modnet-alt.onnx", "neu.jpg", "neu.jpg", "neu.mp4", "neu.tmp", "sky-neu.onnx.part"), all.filter { it.exists() }.map { it.name }.sorted())
    }
}
