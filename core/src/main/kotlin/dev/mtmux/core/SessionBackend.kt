package dev.mtmux.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.Closeable

enum class BackendKind { TMUX, ORCA }

enum class SessionKind { TERMINAL, CHAT }

/**
 * Normalized cross-backend agent/session state.
 * Offline status is tracked separately in [BackendConnectionState].
 */
enum class AgentState {
    RUNNING,
    IDLE,
    AWAITING_INPUT,
    AWAITING_APPROVAL,
    COMPLETED,
    FAILED,
    STOPPED,
    UNKNOWN;

    /** Maps the 8-state model onto mTmux's existing 4-state home badges and filters. */
    fun toTaskState(): TaskState = when (this) {
        RUNNING -> TaskState.RUNNING
        AWAITING_INPUT, AWAITING_APPROVAL, FAILED -> TaskState.ATTENTION
        COMPLETED -> TaskState.COMPLETED
        IDLE, STOPPED, UNKNOWN -> TaskState.UNKNOWN
    }
}

fun TaskState.toAgentState(): AgentState = when (this) {
    TaskState.RUNNING -> AgentState.RUNNING
    TaskState.ATTENTION -> AgentState.AWAITING_INPUT
    TaskState.COMPLETED -> AgentState.COMPLETED
    TaskState.UNKNOWN -> AgentState.UNKNOWN
}

enum class BackendConnectionState {
    DISABLED,
    SSH_CONNECTING,
    TUNNEL_READY,
    PAIRING_REQUIRED,
    AUTHENTICATING,
    SYNCING,
    READY,
    RECONNECTING,
    SERVICE_UNAVAILABLE,
    IDLE_STOPPED,
    INCOMPATIBLE,
    REVOKED,
    ERROR
}

data class BackendCapabilities(
    val supported: Set<String> = emptySet(),
    val terminalAttach: Boolean = false,
    val terminalCreate: Boolean = false,
    val nativeChat: Boolean = false
)

data class ServerIdentity(
    val publicKeyB64: String,
    val runtimeId: String,
    val hostDescriptor: String? = null
)

data class ExecutionHostRef(
    val id: String,
    val isLocalServer: Boolean
)

data class WorkspaceRef(
    val id: String,
    val projectId: String? = null,
    val name: String,
    val path: String,
    val branch: String? = null,
    val executionHost: ExecutionHostRef,
    val projectName: String? = null
)

data class SessionRef(
    val backend: BackendKind,
    val profileId: String,
    val runtimeId: String? = null,
    val executionHost: ExecutionHostRef? = null,
    val workspaceId: String? = null,
    val kind: SessionKind = SessionKind.TERMINAL,
    val stableId: String,
    val handle: String? = null,
    val incarnationId: String? = null,
    val ptyId: String? = null,
    val tabId: String? = null,
    val leafId: String? = null,
    val agent: String? = null,
    val authGeneration: Long = 0L
)

data class InventoryItem(
    val ref: SessionRef,
    val title: String,
    val subtitle: String? = null,
    val workspace: WorkspaceRef? = null,
    val state: AgentState = AgentState.UNKNOWN,
    val rawState: String? = null,
    val updatedAt: Long = 0L,
    val writable: Boolean = true,
    val orphaned: Boolean = false
)

data class InventorySnapshot(
    val backend: BackendKind,
    val profileId: String,
    val runtimeId: String? = null,
    val serverPublicKey: String? = null,
    val serverVersion: String? = null,
    val protocolVersion: Int? = null,
    val unverifiedVersion: Boolean = false,
    val items: List<InventoryItem> = emptyList(),
    val workspaces: List<WorkspaceRef> = emptyList(),
    val updatedAt: Long = System.currentTimeMillis(),
    val complete: Boolean = true,
    val identityConflict: Boolean = false
)

interface SessionBackend : Closeable {
    val profileId: String
    val kind: BackendKind
    val capabilities: StateFlow<BackendCapabilities>
    val connectionState: StateFlow<BackendConnectionState>
    fun observeInventory(): Flow<InventorySnapshot?>
    suspend fun refresh()
    override fun close()
}

data class BackendKey(val profileId: String, val kind: BackendKind)

/**
 * Manages active per-(profile, backend) adapters and detects cloned Orca identities
 * (different SSH profiles presenting the same Curve25519 public key or runtimeId).
 */
class BackendRegistry : Closeable {
    private val lock = Any()
    private val backends = linkedMapOf<BackendKey, SessionBackend>()
    private val identities = linkedMapOf<String, ServerIdentity>()

    fun register(backend: SessionBackend): SessionBackend {
        val previous = synchronized(lock) {
            backends.put(BackendKey(backend.profileId, backend.kind), backend)
        }
        if (previous !== backend) runCatching { previous?.close() }
        return backend
    }

    fun get(profileId: String, kind: BackendKind): SessionBackend? =
        synchronized(lock) { backends[BackendKey(profileId, kind)] }

    fun all(profileId: String): List<SessionBackend> =
        synchronized(lock) { backends.values.filter { it.profileId == profileId } }

    fun unregister(profileId: String, kind: BackendKind) {
        val removed = synchronized(lock) {
            if (kind == BackendKind.ORCA) identities.remove(profileId)
            backends.remove(BackendKey(profileId, kind))
        }
        runCatching { removed?.close() }
    }

    fun unregisterProfile(profileId: String) {
        val removed = synchronized(lock) {
            identities.remove(profileId)
            val keys = backends.keys.filter { it.profileId == profileId }
            keys.mapNotNull { backends.remove(it) }
        }
        removed.forEach { runCatching { it.close() } }
    }

    /**
     * Records a verified Orca [ServerIdentity] for [profileId] and returns the set of
     * other profile IDs that claim the same server public key or runtimeId (cloned image conflict).
     */
    /** Discard a refresh that finished after its backend was removed or replaced. */
    fun recordOrcaIdentity(profileId: String, identity: ServerIdentity, owner: SessionBackend): Set<String>? =
        synchronized(lock) {
            if (backends[BackendKey(profileId, BackendKind.ORCA)] !== owner) return null
            recordOrcaIdentity(profileId, identity)
        }

    fun recordOrcaIdentity(profileId: String, identity: ServerIdentity): Set<String> = synchronized(lock) {
        identities[profileId] = identity
        identities.entries
            .filter { (otherId, other) ->
                otherId != profileId && (
                    (identity.publicKeyB64.isNotBlank() && other.publicKeyB64 == identity.publicKeyB64) ||
                    (identity.runtimeId.isNotBlank() && other.runtimeId == identity.runtimeId)
                )
            }
            .map { it.key }
            .toSet()
    }

    fun clearOrcaIdentity(profileId: String) {
        synchronized(lock) { identities.remove(profileId) }
    }

    fun conflictingProfiles(profileId: String): Set<String> = synchronized(lock) {
        val current = identities[profileId] ?: return@synchronized emptySet()
        identities.entries
            .filter { (otherId, other) ->
                otherId != profileId && (
                    (current.publicKeyB64.isNotBlank() && other.publicKeyB64 == current.publicKeyB64) ||
                    (current.runtimeId.isNotBlank() && other.runtimeId == current.runtimeId)
                )
            }
            .map { it.key }
            .toSet()
    }

    override fun close() {
        val all = synchronized(lock) {
            identities.clear()
            backends.values.toList().also { backends.clear() }
        }
        all.forEach { runCatching { it.close() } }
    }
}
