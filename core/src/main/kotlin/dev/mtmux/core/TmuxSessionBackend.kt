package dev.mtmux.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Adapter wrapping mTmux's existing tmux discovery over [SshClient] without changing
 * any tmux command, verification, or configuration semantics.
 */
class TmuxSessionBackend(
    override val profileId: String,
    private val tmuxPath: String,
    private val acquireClient: suspend () -> SshClient,
    private val releaseClient: suspend (SshClient, Boolean) -> Unit,
    private val stopRequested: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis
) : SessionBackend {
    override val kind: BackendKind = BackendKind.TMUX

    private val _capabilities = MutableStateFlow(
        BackendCapabilities(
            supported = setOf("tmux.attach", "tmux.create"),
            terminalAttach = true,
            terminalCreate = true,
            nativeChat = false
        )
    )
    override val capabilities: StateFlow<BackendCapabilities> = _capabilities.asStateFlow()

    private val _connectionState = MutableStateFlow(BackendConnectionState.DISABLED)
    override val connectionState: StateFlow<BackendConnectionState> = _connectionState.asStateFlow()

    private val _inventory = MutableStateFlow<InventorySnapshot?>(null)
    override fun observeInventory(): Flow<InventorySnapshot?> = _inventory.asStateFlow()

    @Volatile private var closed = false

    override suspend fun refresh() {
        if (closed) return
        _connectionState.value = BackendConnectionState.SSH_CONNECTING
        val client = try {
            acquireClient()
        } catch (error: Exception) {
            _connectionState.value = BackendConnectionState.ERROR
            throw error
        }
        var ok = false
        try {
            _connectionState.value = BackendConnectionState.SYNCING
            val collected = linkedMapOf<String, TaskProbe.Snapshot>()
            val finalSnapshots = client.discoverTaskSnapshots(
                path = tmuxPath,
                stopRequested = { closed || stopRequested() },
                onListed = { listed ->
                    listed.forEach { collected[it.binding.identity] = it }
                    _inventory.value = toInventorySnapshot(collected.values.toList(), complete = false)
                },
                onBatch = { batch ->
                    batch.forEach { snapshot ->
                        collected.entries.removeAll {
                            it.key != snapshot.binding.identity && it.value.binding.target == snapshot.binding.target
                        }
                        collected[snapshot.binding.identity] = snapshot
                    }
                    _inventory.value = toInventorySnapshot(collected.values.toList(), complete = false)
                }
            )
            _inventory.value = toInventorySnapshot(finalSnapshots, complete = !stopRequested())
            _connectionState.value = BackendConnectionState.READY
            ok = true
        } catch (error: Exception) {
            _connectionState.value = if (error is CodedError && error.code == ErrorCode.TMUX_UNAVAILABLE) {
                BackendConnectionState.SERVICE_UNAVAILABLE
            } else {
                BackendConnectionState.ERROR
            }
            throw error
        } finally {
            releaseClient(client, ok && !closed)
        }
    }

    internal fun toInventorySnapshot(
        snapshots: List<TaskProbe.Snapshot>,
        complete: Boolean
    ): InventorySnapshot {
        val now = clock()
        return InventorySnapshot(
            backend = BackendKind.TMUX,
            profileId = profileId,
            items = snapshots.map { snap ->
                InventoryItem(
                    ref = SessionRef(
                        backend = BackendKind.TMUX,
                        profileId = profileId,
                        kind = SessionKind.TERMINAL,
                        stableId = snap.binding.identity,
                        handle = snap.binding.target
                    ),
                    title = snap.sessionName,
                    subtitle = "${snap.windowIndex} · ${snap.windowName}",
                    state = snap.state.toAgentState(),
                    rawState = snap.state.name.lowercase(),
                    updatedAt = now,
                    writable = true
                )
            },
            updatedAt = now,
            complete = complete
        )
    }

    override fun close() {
        closed = true
        _connectionState.value = BackendConnectionState.DISABLED
    }
}
