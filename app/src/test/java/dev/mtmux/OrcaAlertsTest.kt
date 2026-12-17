package dev.mtmux

import dev.mtmux.core.*
import dev.mtmux.orca.SessionActivity
import org.junit.Assert.*
import org.junit.Test

class OrcaAlertsTest {
    private val profile = ServerProfile("a", "same", "host", 22, "user", "tmux", true)
    private val ref = SessionRef(BackendKind.ORCA, "a", "rt", workspaceId = "path:/w",
        kind = SessionKind.CHAT, stableId = "00000001", agent = "codex")
    private fun alert(origin: SessionRef = ref, generation: Long = 1, approval: Boolean = false,
                      id: String = "event", title: String = "same"): OrcaAlert {
        val item = InventoryItem(origin, title)
        return SessionActivity(item, if (approval) listOf(id) else emptyList(), id.takeUnless { approval })
            .alerts(profile.copy(id = origin.profileId), generation).single()
    }

    @Test fun titleIsIgnoredAndIdentityIsScopedToHostAuthorizationAndTurn() {
        val first = alert()
        assertEquals(first.token, alert(title = "renamed").token)
        assertTrue(first.token.matches(Regex("[a-f0-9]{64}")))
        val events = listOf(first, alert(ref.copy(profileId = "b")), alert(ref.copy(runtimeId = "rt2")),
            alert(generation = 2), alert(ref.copy(workspaceId = "path:/other")), alert(ref.copy(agent = "opencode")),
            alert(ref.copy(stableId = "00000002")), alert(approval = true), alert(id = "next"))
        assertEquals(events.size, events.distinctBy { it.token }.size)
    }

    @Test fun seedOnlyPendingThenReconcileRemoteResolutionReconnectAndAcknowledgement() {
        val approval = alert(approval = true)
        val done = alert(id = "old")
        val first = AlertState().reconcile(listOf(approval, done), initial = true)
        assertEquals(setOf(approval.token), first.unread)
        val next = alert(id = "new")
        val resolved = first.reconcile(listOf(next), initial = false)
        assertEquals(setOf(next.token), resolved.unread)
        assertEquals(resolved, resolved.reconcile(listOf(next), initial = false))
        val acknowledged = resolved.copy(unread = emptySet())
        assertTrue(acknowledged.reconcile(listOf(next), initial = false).unread.isEmpty())
        assertTrue(resolved.reconcile(emptyList(), initial = false).unread.isEmpty())
    }
}
