package dev.mtmux.orca

import kotlinx.serialization.json.*
import kotlin.test.*

class ChatInteractionTest {
    private val options = """[{"id":"yes","label":"Yes"},{"id":"no","label":"No"}]"""
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun prompt(state: String = "pending") = json("""{
        "itemId":"one","revision":2,"body":{"kind":"question","question":"中文 😀",
        "options":$options,"freeTextQuestionId":"color","resolution":{"state":"$state"}}}""")

    @Test fun currentRequestChunksRestartWithoutMixingVersions() {
        val document = " [${prompt()},${prompt("resolved")}]"
        var n = 0
        val rows = readRequests("s") { version, cursor ->
            val i = n++
            val expected = listOf(0, 0, 4, 0, 12)
            assertEquals(expected[i], cursor)
            val restart = i == 0 || i == 2
            val fresh = if (i <= 1) "one" else "two"
            if (!restart) assertEquals(fresh, version)
            buildJsonObject {
                putJsonObject("marker") { put("sessionId", "s"); put("version", fresh) }
                put("restart", restart)
                put("json", when (i) { 1 -> "junk"; 3 -> document.take(12); 4 -> document.drop(12); else -> "" })
                put("nextCursor", when (i) { 1 -> JsonPrimitive(4); 3 -> JsonPrimitive(12); else -> JsonNull })
            }
        }
        val row = rows.single()
        assertEquals("中文 😀", row.title)
        assertEquals(2L, row.fields("yes", null)["expectedRevision"]!!.jsonPrimitive.long)
        assertTrue("answers" in row.fields(null, "Green"))
        assertFailsWith<IllegalArgumentException> { row.fields("invented", null) }
        assertFailsWith<IllegalArgumentException> { row.fields("yes", "also text") }
        assertFailsWith<IllegalArgumentException> { row.copy(approval = true).fields(null, "free") }
        assertFailsWith<IllegalArgumentException> { row.copy(state = "resolved").fields("yes", null) }
    }

    @Test fun staleOrWrongMarkersNeverMeanNoRequests() {
        assertFailsWith<ChatTargetLost> {
            readRequests("s") { _, _ -> json("""{"marker":{"sessionId":"other"}}""") }
        }
        assertFailsWith<ChatRequestExpired> {
            readRequests("s") { _, _ -> json("""{"marker":{"sessionId":"s","version":"v"},"restart":true}""") }
        }
    }

    @Test fun queueWinsUntilTheCanonicalUserRowArrives() {
        val journal = ChatJournal("s")
        journal.replace(json("""{"sessionId":"s","epoch":"e","liveCursor":{"epoch":"e","sequence":2},"items":[],
            "submissions":[{"clientMessageId":"id","dispatchState":"pending"}],
            "queuedMessages":[{"messageId":"id"}]}"""))
        assertEquals(Delivery.QUEUED, journal.current!!.deliveries["id"])
        journal.batch(json("""{"sessionId":"s","batch":{"cursor":{"epoch":"e","sequence":3},
            "items":[{"itemId":"orca:id","revision":0,"sequence":3,
            "body":{"kind":"message","role":"user","blocks":[]}}]}}"""))
        assertEquals(Delivery.RECORDED, journal.current!!.deliveries["id"])
    }

    @Test fun linkRequiresSamePublishedPaneAndExactTerminalInstance() {
        val fixture = """{"snapshots":[{"worktree":"w","tabs":[
            {"type":"terminal","terminal":"term_1","title":"same","incarnationId":"instance"},
            {"type":"agent-session","sessionId":"session1","title":"same"}],
            "agentSenderAssociations":{"associations":[
            {"identity":"term_1","paneKey":"p","worktreeId":"w"},
            {"identity":"orca_session_id:session1","paneKey":"p","worktreeId":"w","sessionId":"session1"}]}}]}"""
        assertEquals(ChatLink("w", "session1", "term_1", "instance"), ChatLink.bindings(json(fixture)).single())
        for (bad in listOf(fixture.replaceFirst("\"p\"", "\"other\""),
            fixture.replaceFirst("\"worktreeId\":\"w\"", "\"worktreeId\":\"x\""),
            fixture.replace("instance", ""), fixture.replaceFirst("term_1", "term_2"),
            fixture.replaceFirst("{", "{\"truncated\":true,"))) {
            assertTrue(ChatLink.bindings(json(bad)).isEmpty())
        }
    }
}
