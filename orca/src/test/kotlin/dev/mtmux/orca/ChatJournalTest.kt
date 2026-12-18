package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.serialization.json.*
import kotlin.test.*

class ChatJournalTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun row(id: String, seq: Int, revision: Int = 0, text: String = id) =
        """{"itemId":"$id","revision":$revision,"sequence":$seq,"body":{"kind":"message","role":"assistant","blocks":[{"type":"text","text":"$text"}]}}"""
    private fun page(seq: Int, rows: String, extra: String = "", epoch: String = "e") = obj(
        """{"sessionId":"test","epoch":"$epoch","liveCursor":{"epoch":"$epoch","sequence":$seq},"items":[$rows],"fence":3$extra}""")
    private fun event(seq: Int, rows: String, removed: String = "", meta: String = "") = obj(
        """{"sessionId":"test","type":"batch","batch":{"cursor":{"epoch":"e","sequence":$seq},"items":[$rows],"removedItemIds":[$removed]}$meta}""")

    @Test fun equalCursorUpdatesAndTombstonesSurvivePaging() {
        val journal = ChatJournal("test")
        journal.replace(page(10, row("a", 9), ""","hasOlder":true,"window":{"nextCursor":{"epoch":"e","sequence":8}}"""))
        val before = journal.current!!.before!!
        journal.batch(event(11, row("a", 10, 1, "new")))
        journal.batch(event(11, row("b", 11)))
        journal.batch(event(11, row("a", 10, 0)))
        journal.batch(event(10, row("b", 9, 2, "late")))
        assertEquals(listOf("new", "b"), journal.current!!.items.map { it.content })
        journal.batch(event(12, "", "\"b\""))
        journal.batch(event(12, row("b", 11)))
        journal.older(page(10, listOf(row("b", 1), row("c", 2), row("a", 4)).joinToString()), before)
        assertEquals(listOf("c", "new"), journal.current!!.items.map { it.content })
        assertEquals(12L, journal.current!!.sequence)
        assertFalse(journal.current!!.hasOlder)
        assertFailsWith<ChatTargetLost> { journal.older(page(10, ""), before) }
    }

    @Test fun neverMergeDifferentSessionsOrIncompleteCatchUp() {
        val journal = ChatJournal("test")
        journal.replace(page(2, row("x", 1)))
        assertFalse(journal.after(page(3, row("y", 3), ""","hasNewer":true""")))
        assertFalse(journal.after(page(3, "", epoch = "other")))
        assertFalse(journal.after(page(1, "")))
        assertFailsWith<ChatTargetLost> { journal.batch(obj("""{"sessionId":"other"}""")) }
        assertEquals("x", journal.current!!.items.single().id)
        journal.replace(page(1, row("z", 1), epoch = "other"), gap = true)
        assertTrue(journal.current!!.gap)
        assertEquals("z", journal.current!!.items.single().id)
    }

    @Test fun controlsFollowActiveTurnAndPromptChanges() {
        val journal = ChatJournal("test")
        journal.replace(page(1, "", ""","working":true,"latestTurn":{"turn":{"turnId":"t","state":"running"}}"""))
        assertEquals("t", journal.current!!.turnId)
        assertFalse(journal.current!!.canSend)
        val approval = """{"itemId":"p","revision":0,"sequence":2,"body":{"kind":"approval","title":"allow"}}"""
        journal.batch(event(2, approval, meta = ""","actionablePromptIds":["p"]"""))
        assertEquals(AgentState.AWAITING_APPROVAL, journal.current!!.state)
        journal.batch(event(3, "", meta = ""","actionablePromptIds":["q"]"""))
        assertEquals(AgentState.AWAITING_INPUT, journal.current!!.state)
        journal.batch(event(4, "", meta = ""","working":false,"actionablePromptIds":[],"latestTurn":{"turn":{"state":"completed","outcome":"failed"}}"""))
        assertEquals(AgentState.FAILED, journal.current!!.state)
        assertNull(journal.current!!.turnId)
        assertTrue(journal.current!!.canSend)
    }

    @Test fun inventoryRequiresUnambiguousIdentityEvenWithSameTitle() {
        val ws = WorkspaceRef("work", name = "repo", path = "/repo", executionHost = ExecutionHostRef("local", true))
        fun tab(id: String, agent: String = "codex") =
            """{"sessionId":"$id","type":"agent-session","agent":"$agent","title":"same","chatStatus":{"state":"blocked"}}"""
        val tabs = listOf(tab("session1"), tab("session2", "opencode"), tab("session3"), tab("session3"),
            tab("bad"), tab("session4", "unknown"), tab("session5", "claude")).joinToString()
        val result = OrcaInventory.chatItems(obj("""{"snapshots":[{"worktree":"work","tabs":[$tabs]}]}"""),
            "profile", "runtime", mapOf("work" to ws), 1, listOf("codex", "opencode", "claude"))
        assertEquals(listOf("session1", "session2", "session5"), result.map { it.ref.stableId })
        assertTrue(result.all { it.ref.kind == SessionKind.CHAT && it.state == AgentState.AWAITING_APPROVAL })
    }
}
