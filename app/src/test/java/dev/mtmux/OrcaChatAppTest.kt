package dev.mtmux

import dev.mtmux.orca.Delivery
import org.junit.Assert.*
import org.junit.Test

class OrcaChatAppTest {
    @Test fun unknownKeepsDraftAndLateQueueEvidenceCannotUndoDelivery() {
        val draft = ChatDraft()
        draft.operation = "op"
        draft.pending = "op"
        draft.text = "keep"
        draft.reconcile("op", Delivery.UNKNOWN)
        assertEquals("keep", draft.text)
        draft.reconcile("old", Delivery.RECORDED)
        assertEquals("op", draft.pending)
        draft.reconcile("op", Delivery.QUEUED)
        assertNull(draft.pending)
        draft.text = "next"
        draft.reconcile("op", Delivery.RECORDED)
        draft.reconcile("op", Delivery.QUEUED)
        assertEquals(Delivery.RECORDED, draft.delivery)
        assertEquals("next", draft.text)
    }

    @Test fun draftKeyTracksAllPartsOfTargetAndIgnoresDisplayTitle() {
        val task = RecentTask("p", "host", 22, "u", "tmux", "pin", null, "same", "work",
            backend = "orca-chat", orcaGeneration = 1, orcaRuntimeId = "runtime", orcaHandle = "session1",
            orcaAgent = "codex", orcaWorkspaceId = "ws")
        assertTrue(task.isOrca && task.isChat)
        assertNull(task.binding)
        assertEquals(task.chatKey(), task.copy(sessionName = "renamed").chatKey())
        for (other in listOf(task.copy(profileId = "other"), task.copy(orcaGeneration = 2),
            task.copy(orcaRuntimeId = "other"), task.copy(orcaWorkspaceId = "other"),
            task.copy(orcaAgent = "opencode"), task.copy(orcaHandle = "session2"))) {
            assertNotEquals(task.chatKey(), other.chatKey())
        }
    }

    @Test fun recentTargetsSurviveOnlyMatchingProcessRestarts() {
        val chat = RecentTask("p", "host", 22, "u", "tmux", "pin", null, "same", "work",
            backend = "orca-chat", orcaGeneration = 1, orcaRuntimeId = "old", orcaHandle = "session1",
            orcaAgent = "codex", orcaWorkspaceId = "ws")
        val next = chat.copy(orcaRuntimeId = "new")
        assertTrue(chat.sameOrcaTarget(next))
        assertFalse(chat.sameOrcaTarget(next.copy(orcaGeneration = 2)))
        assertFalse(chat.sameOrcaTarget(next.copy(orcaWorkspaceId = "another")))
        assertFalse(chat.sameOrcaTarget(next.copy(orcaAgent = "opencode")))
        val terminal = chat.copy(backend = "orca", orcaIncarnationId = "first")
        assertTrue(terminal.sameOrcaTarget(terminal.copy(orcaRuntimeId = "new")))
        assertFalse(terminal.sameOrcaTarget(terminal.copy(orcaRuntimeId = "new", orcaIncarnationId = "second")))
    }

    @Test fun delayedReceiptNeverClearsANewerDraft() {
        val draft = ChatDraft()
        draft.text = "next"
        draft.pending = "b"
        draft.acknowledge("a")
        assertEquals("next", draft.text)
        assertEquals("b", draft.pending)
        draft.acknowledge("b")
        assertEquals("", draft.text)
        assertNull(draft.pending)
    }

    @Test fun markdownKeepsCodeLiteralDuringStreaming() {
        val prefix = "# Intro\n- **bold** and `inline`\n```kotlin\n  val s = \"**literal**\""
        val blocks = chatBlocks(prefix)
        assertEquals(2, blocks.size)
        assertEquals("Intro\n• bold and inline", chatMarkdown(blocks.first().text).text)
        assertEquals(ChatBlock("  val s = \"**literal**\"", true, "kotlin"), blocks.last())
        assertEquals(blocks.last(), chatBlocks("$prefix\n```\nend")[1])
    }
}
