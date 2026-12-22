package net.sisyphos.app.data

import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.MessageDto
import net.sisyphos.app.net.api.SourceDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MappersTest {
    private val source = SourceDto(n = 1, title = "t", url = "https://x.example/", domain = "x.example")

    private fun local(status: String, text: String, sources: List<SourceDto> = emptyList()) = MessageEntity(
        "a1", "c1", "assistant", text, status, "m", sourcesJson = encodeSources(sources), runId = "r1",
        createdAt = "2026-12-22T10:00:00Z", finishReason = "stop",
    )

    private fun remote(status: String, text: String, sources: List<SourceDto> = emptyList()) = MessageDto(
        id = "a1", role = "assistant", text = text, status = status, runId = "r1",
        createdAt = "2026-12-22T10:00:00Z", sources = sources,
    )

    @Test
    fun aStaleSnapshotNeverTurnsAFinishedAnswerBackIntoPending() {
        for (terminal in listOf("done", "error", "cancelled")) {
            val existing = local(terminal, "tam metin", listOf(source))
            val merged = remote("pending", "tam", emptyList()).toEntity("c1", existing)
            assertEquals(existing, merged)
        }
    }

    @Test
    fun theGatewaysTaintIsStoredAndNotMistakenForTheExternalFlag() {
        val tainted = remote("done", "x").copy(tainted = true).toEntity("c1", null)
        assertTrue(tainted.tainted)
        assertEquals(false, tainted.external)
        assertEquals(false, remote("done", "x").toEntity("c1", null).tainted) // an older gateway sends nothing
        // a later snapshot never clears a taint that was seen
        assertTrue(remote("done", "x").toEntity("c1", tainted).tainted)
    }

    @Test
    fun aFinishedSnapshotStillOverwritesAPendingAnswer() {
        val merged = remote("done", "son", listOf(source)).toEntity("c1", local("pending", "so"))
        assertEquals("done", merged.status)
        assertEquals("son", merged.text)
        assertEquals(1, decodeSources(merged.sourcesJson).size)
    }

    @Test
    fun whilePendingTheLongerTextAndNonEmptySourcesWin() {
        val merged = remote("pending", "kı", emptyList()).toEntity("c1", local("pending", "kısmi metin", listOf(source)))
        assertEquals("kısmi metin", merged.text)
        assertEquals(listOf(source), decodeSources(merged.sourcesJson))
        // newer remote sources do replace
        val other = source.copy(title = "new")
        val replaced = remote("pending", "kısmi metin uzun", listOf(other)).toEntity("c1", local("pending", "kısmi"))
        assertEquals("kısmi metin uzun", replaced.text)
        assertTrue(decodeSources(replaced.sourcesJson).single().title == "new")
    }

    @Test
    fun theDoctorsReportIsStoredAndAnOlderSnapshotDoesNotShortenIt() {
        val one = HealthDto(at = "2026-12-22 21:04:00", checks = listOf("ağ"))
        val two = one.copy(checks = listOf("ağ", "bellek"))
        val stored = remote("pending", "x").copy(health = two).toEntity("c1", null)
        assertEquals(two, decodeHealth(stored.healthJson))
        assertEquals(two, decodeHealth(remote("pending", "xy").copy(health = one).toEntity("c1", stored).healthJson))
        assertEquals(two, decodeHealth(remote("done", "xyz").toEntity("c1", stored).healthJson)) // nothing sent: nothing lost
        assertEquals(one, decodeHealth(remote("done", "xyz").copy(health = one).toEntity("c1", stored).healthJson))
        assertEquals(null, remote("done", "x").toEntity("c1", null).healthJson)
        assertEquals(null, decodeHealth("not json"))
    }
}
