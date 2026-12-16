package dev.mtmux.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.*

class SessionBackendTest {
    @Test fun agentStateMapsToExpectedHomeTaskState() {
        assertEquals(TaskState.RUNNING, AgentState.RUNNING.toTaskState())
        assertEquals(TaskState.ATTENTION, AgentState.AWAITING_INPUT.toTaskState())
        assertEquals(TaskState.ATTENTION, AgentState.AWAITING_APPROVAL.toTaskState())
        assertEquals(TaskState.ATTENTION, AgentState.FAILED.toTaskState())
        assertEquals(TaskState.COMPLETED, AgentState.COMPLETED.toTaskState())
        assertEquals(TaskState.UNKNOWN, AgentState.IDLE.toTaskState())
        assertEquals(TaskState.UNKNOWN, AgentState.STOPPED.toTaskState())
        assertEquals(TaskState.UNKNOWN, AgentState.UNKNOWN.toTaskState())
    }

    @Test fun registryDetectsClonedOrcaServerIdentityAcrossProfiles() {
        val registry = BackendRegistry()
        val idA = ServerIdentity(publicKeyB64 = "KEY_A", runtimeId = "rt-1")
        val idB = ServerIdentity(publicKeyB64 = "KEY_B", runtimeId = "rt-2")
        val cloned = ServerIdentity(publicKeyB64 = "KEY_A", runtimeId = "rt-3")

        assertTrue(registry.recordOrcaIdentity("profile-1", idA).isEmpty())
        assertTrue(registry.recordOrcaIdentity("profile-2", idB).isEmpty())
        assertEquals(setOf("profile-1"), registry.recordOrcaIdentity("profile-3", cloned))
        assertEquals(setOf("profile-3"), registry.conflictingProfiles("profile-1"))
        assertTrue(registry.conflictingProfiles("profile-2").isEmpty())

        registry.clearOrcaIdentity("profile-3")
        assertTrue(registry.conflictingProfiles("profile-1").isEmpty())
        registry.close()
    }

    @Test fun registryClosesReplacedAndUnregisteredBackends() {
        class FakeBackend(override val profileId: String, override val kind: BackendKind) : SessionBackend {
            var closed = false
            override val capabilities: StateFlow<BackendCapabilities> = MutableStateFlow(BackendCapabilities())
            override val connectionState: StateFlow<BackendConnectionState> = MutableStateFlow(BackendConnectionState.READY)
            override fun observeInventory(): Flow<InventorySnapshot?> = MutableStateFlow(null)
            override suspend fun refresh() = Unit
            override fun close() { closed = true }
        }

        val registry = BackendRegistry()
        val first = FakeBackend("p1", BackendKind.TMUX)
        val second = FakeBackend("p1", BackendKind.TMUX)
        val orca = FakeBackend("p1", BackendKind.ORCA)

        registry.register(first)
        registry.register(orca)
        assertEquals(2, registry.all("p1").size)

        registry.register(second)
        assertTrue(first.closed)
        assertFalse(second.closed)
        assertFalse(orca.closed)

        registry.unregisterProfile("p1")
        assertTrue(second.closed)
        assertTrue(orca.closed)
        assertTrue(registry.all("p1").isEmpty())
    }

    @Test fun tmuxAdapterPreservesPaneIdentityAndState() {
        val adapter = TmuxSessionBackend(
            profileId = "srv-1",
            tmuxPath = "tmux",
            acquireClient = { error("unused") },
            releaseClient = { _, _ -> },
            clock = { 12345L }
        )
        val binding = PaneBinding.parse("$1", "100:200:$1:@2:%3:400")
        val snap = TaskProbe.Snapshot(
            binding = binding,
            sessionName = "dev",
            windowName = "codex",
            windowIndex = "1",
            command = "codex",
            title = "working",
            screen = "Thinking...\nEsc to cancel",
            readable = true
        )
        val inventory = adapter.toInventorySnapshot(listOf(snap), complete = true)
        assertEquals(BackendKind.TMUX, inventory.backend)
        assertEquals(1, inventory.items.size)
        val item = inventory.items.single()
        assertEquals(binding.identity, item.ref.stableId)
        assertEquals("$1:@2.%3", item.ref.handle)
        assertEquals("dev", item.title)
        assertEquals("1 · codex", item.subtitle)
        assertEquals(AgentState.RUNNING, item.state)
        assertEquals(12345L, inventory.updatedAt)
    }
}
