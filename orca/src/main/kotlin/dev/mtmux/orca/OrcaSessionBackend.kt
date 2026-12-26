package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

data class OrcaTargetConfig(
    val profileId: String,
    val port: Int,
    val runtimeId: String,
    val device: MobileDevice
)

/**
 * Per-host Orca Server [SessionBackend] implementing the Phase 1 connection state machine,
 * versioned inventory fetch, and cross-profile cloned-identity conflict detection.
 */
class OrcaSessionBackend(
    override val profileId: String,
    private val registry: BackendRegistry,
    private val loadTarget: () -> OrcaTargetConfig?,
    private val acquireSsh: suspend () -> SshClient,
    private val releaseSsh: suspend (SshClient, Boolean) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis
) : SessionBackend {
    override val kind: BackendKind = BackendKind.ORCA

    private val _capabilities = MutableStateFlow(BackendCapabilities())
    override val capabilities: StateFlow<BackendCapabilities> = _capabilities.asStateFlow()

    private val _connectionState = MutableStateFlow(BackendConnectionState.DISABLED)
    override val connectionState: StateFlow<BackendConnectionState> = _connectionState.asStateFlow()

    private val _inventory = MutableStateFlow<InventorySnapshot?>(null)
    override fun observeInventory(): StateFlow<InventorySnapshot?> = _inventory.asStateFlow()

    @Volatile private var closed = false

    override suspend fun refresh() {
        if (closed) return
        val target = loadTarget()
        if (target == null) {
            _connectionState.value = BackendConnectionState.PAIRING_REQUIRED
            return
        }
        _connectionState.value = BackendConnectionState.SSH_CONNECTING
        val ssh = try {
            acquireSsh()
        } catch (error: Exception) {
            _connectionState.value = BackendConnectionState.ERROR
            throw error
        }
        var ok = false
        try {
            _connectionState.value = BackendConnectionState.AUTHENTICATING
            fun inventory(runtime: String) = MobileClient(ssh, target.port, runtime)
                .connected(target.device, OrcaChat.readCapabilities) { rpc ->
                    _connectionState.value = BackendConnectionState.SYNCING
                    OrcaInventory.fetch(
                        rpc = rpc,
                        profileId = profileId,
                        serverPublicKey = target.device.server,
                        runtimeId = runtime,
                        now = clock()
                    )
                }
            val result = try {
                inventory(target.runtimeId)
            } catch (changed: OrcaRuntimeChangedException) {
                // Restart the read-only inventory once, on a new authenticated socket.
                if (closed) return
                inventory(changed.runtimeId)
            }
            if (closed) return
            val conflicts = registry.recordOrcaIdentity(profileId, result.serverIdentity, this) ?: return
            val snapshot = result.snapshot.copy(identityConflict = conflicts.isNotEmpty())
            _capabilities.value = result.capabilities
            _inventory.value = snapshot
            _connectionState.value = BackendConnectionState.READY
            ok = true
        } catch (error: OrcaAuthRejectedException) {
            _connectionState.value = BackendConnectionState.REVOKED
            throw error
        } catch (error: OrcaIncompatibleVersionException) {
            _connectionState.value = BackendConnectionState.INCOMPATIBLE
            throw error
        } catch (error: OrcaSocketClosedException) {
            _connectionState.value = if (error.isIdleStopped) {
                BackendConnectionState.IDLE_STOPPED
            } else {
                BackendConnectionState.SERVICE_UNAVAILABLE
            }
            throw error
        } catch (error: RpcRejectedException) {
            _connectionState.value = if (error.code == "runtime_idle_stopped")
                BackendConnectionState.IDLE_STOPPED else BackendConnectionState.ERROR
            throw error
        } catch (error: IOException) {
            _connectionState.value = BackendConnectionState.SERVICE_UNAVAILABLE
            throw error
        } catch (error: Exception) {
            val msg = error.message.orEmpty()
            _connectionState.value = if (
                error.javaClass.name == "com.jcraft.jsch.JSchException" &&
                (msg.contains("channel is not opened", ignoreCase = true) ||
                    msg.contains("open failed", ignoreCase = true) ||
                    msg.contains("connect failed", ignoreCase = true))
            ) {
                BackendConnectionState.SERVICE_UNAVAILABLE
            } else {
                BackendConnectionState.ERROR
            }
            throw error
        } finally {
            if (closed) _connectionState.value = BackendConnectionState.DISABLED
            releaseSsh(ssh, ok && !closed && ssh.isReusable())
        }
    }

    override fun close() {
        closed = true
        _connectionState.value = BackendConnectionState.DISABLED
    }
}
