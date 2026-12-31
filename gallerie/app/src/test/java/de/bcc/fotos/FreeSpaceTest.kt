package de.bcc.fotos

import de.bcc.fotos.data.DAY_MS
import de.bcc.fotos.data.LocalMedia
import de.bcc.fotos.data.ProofNode
import de.bcc.fotos.data.computeFreeProof
import de.bcc.fotos.data.freeable
import de.bcc.fotos.data.lowStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

class FreeSpaceTest {
    private val now = 1_800_000_000_000L

    private fun media(id: Long, ageMs: Long = 100 * DAY_MS, taken: Boolean = true) = LocalMedia(
        id = id, name = "IMG_$id.jpg", video = false,
        dateTaken = if (taken) now - ageMs else null,
        modified = (now - ageMs) / 1000, size = 1000, mime = "image/jpeg",
    )

    private fun sha(m: LocalMedia) = "AB%02x".format(m.id).lowercase()

    private fun run(
        local: List<LocalMedia>, known: Set<String> = local.map(::sha).toSet(), complete: Set<String> = known,
        fav: Set<String> = emptySet(), days: Int? = 30,
    ) = freeable(local, { it in known }, { it in complete }, fav, days, now, ::sha)

    @Test fun freeable_only_known() {
        val a = media(1); val b = media(2)
        assertEquals(listOf(a), run(listOf(a, b), known = setOf(sha(a)), complete = setOf(sha(a), sha(b))))
    }

    @Test fun freeable_excludes_incomplete() {
        val a = media(1); val b = media(2)
        // b ist dem Speicher bekannt, aber der Upload ist nicht abgeschlossen -> nie anbieten
        assertEquals(listOf(a), run(listOf(a, b), known = setOf(sha(a), sha(b)), complete = setOf(sha(a))))
        assertTrue(run(listOf(a), known = setOf(sha(a)), complete = emptySet()).isEmpty())
    }

    @Test fun freeable_excludes_favorites() {
        val a = media(1); val b = media(2)
        assertEquals(listOf(b), run(listOf(a, b), fav = setOf(sha(a).uppercase())))
    }

    @Test fun freeable_respects_age() {
        val exactly = media(1, 30 * DAY_MS)
        val justYounger = media(2, 30 * DAY_MS - 1000)
        val older = media(3, 31 * DAY_MS)
        assertEquals(listOf(exactly, older), run(listOf(exactly, justYounger, older), days = 30))
        // ohne Altersgrenze kommt alles mit
        assertEquals(3, run(listOf(exactly, justYounger, older), days = null).size)
    }

    @Test fun freeable_uses_modified_when_edited_recently() {
        // aufgenommen vor 100 Tagen, aber gestern bearbeitet -> noch nicht alt
        val edited = media(1).copy(modified = (now - DAY_MS) / 1000)
        assertTrue(run(listOf(edited), days = 30).isEmpty())
    }

    @Test fun freeable_without_sha_never() {
        val a = media(1)
        assertTrue(freeable(listOf(a), { true }, { true }, emptySet(), null, now) { null }.isEmpty())
    }

    @Test fun low_storage_below_ten_percent() {
        assertTrue(lowStorage(9, 100))
        assertFalse(lowStorage(10, 100))
        assertFalse(lowStorage(0, 0))
    }

    // ---- computeFreeProof: Vollständigkeit, Fingerabdruck-Pfad, Favoriten ohne SHA
    private val own = "own:anna"
    private val chunk = de.bcc.fotos.e2e.E2e.CHUNK.toLong()
    private fun fpOf(space: String, sha: String) = "fp:$space:$sha"
    private fun proof(want: Set<String>, nodes: List<ProofNode>, known: Set<String> = want, server: Set<String> = emptySet(),
                      fp: (String, String) -> String? = ::fpOf) = runBlocking {
        computeFreeProof(want, known, nodes, own, fp) { fps -> fps.filterTo(HashSet()) { it in server } }
    }

    @Test fun proof_chunk_count_decides_completeness() {
        val ok = ProofNode(own, "a1", null, chunk + 5, 2, false)
        val shortOne = ProofNode(own, "b2", null, chunk + 5, 1, false)      // zu wenige Teile
        val p = proof(setOf("a1", "b2"), listOf(ok, shortOne))
        assertEquals(setOf("a1"), p.complete)
    }

    @Test fun proof_family_or_empty_node_is_no_proof() {
        val fam = ProofNode("family", "a1", null, 10, 1, false)
        val empty = ProofNode(own, "b2", null, 0, 0, false)
        assertTrue(proof(setOf("a1", "b2"), listOf(fam, empty)).complete.isEmpty())
    }

    @Test fun proof_fingerprint_path_needs_server_hit() {
        val noSha = ProofNode(own, null, "x", 10, 1, false)
        assertEquals(setOf("a1"), proof(setOf("a1"), listOf(noSha), server = setOf(fpOf(own, "a1"))).complete)
        assertTrue(proof(setOf("a1"), listOf(noSha), server = emptySet()).complete.isEmpty())
        // unbekannt für den Speicher: nie per Fingerabdruck
        assertTrue(proof(setOf("a1"), listOf(noSha), known = emptySet(), server = setOf(fpOf(own, "a1"))).complete.isEmpty())
    }

    @Test fun proof_favorite_without_sha_is_found_by_fingerprint() {
        val fav = ProofNode(own, null, fpOf(own, "a1"), 10, 1, true)
        val p = proof(setOf("a1", "b2"), listOf(fav), server = setOf(fpOf(own, "a1"), fpOf(own, "b2")))
        assertEquals(setOf("a1", "b2"), p.complete)
        assertEquals(setOf("a1"), p.favorites)
        // und freeable bietet es dann nicht an
        val a = media(1); val b = media(2)
        val shaOf = { m: LocalMedia -> if (m.id == 1L) "a1" else "b2" }
        val out = freeable(listOf(a, b), { it in p.known }, { it in p.complete }, p.favorites, null, now, shaOf)
        assertEquals(listOf(b), out)
    }

    @Test fun proof_favorite_fails_closed_when_not_matchable() {
        val noKey = ProofNode("family", null, "zz", 10, 1, true)
        assertEquals(setOf("a1", "b2"), proof(setOf("a1", "b2"), listOf(noKey), fp = { s, h -> if (s == own) fpOf(s, h) else null }).favorites)
        val noFp = ProofNode(own, null, null, 10, 1, true)
        assertEquals(setOf("a1"), proof(setOf("a1"), listOf(noFp)).favorites)
    }

    @Test fun proof_favorite_with_sha() {
        val fav = ProofNode(own, "a1", null, 10, 1, true)
        assertEquals(setOf("a1"), proof(setOf("a1", "b2"), listOf(fav)).favorites)
    }
}
