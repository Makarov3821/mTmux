package dev.mtmux

import android.content.Context
import androidx.compose.runtime.*
import dev.mtmux.core.*
import dev.mtmux.orca.*
import kotlinx.coroutines.*

internal data class ChatKey(
    val profileId: String, val generation: Long, val runtime: String, val target: ChatTarget
)

internal fun RecentTask.chatKey() = ChatKey(profileId, orcaGeneration, orcaRuntimeId,
    ChatTarget(orcaWorkspaceId, orcaAgent, orcaHandle))

/** Never persisted. A lost acknowledgement keeps the draft locked until reconciliation or explicit review. */
internal class ChatDraft {
    var text by mutableStateOf("")
    var pending by mutableStateOf<String?>(null)

    fun acknowledge(operation: String) {
        if (pending == operation) {
            pending = null
            text = ""
        }
    }
}

internal class OrcaChatController(
    context: Context,
    private val scope: CoroutineScope,
    private val profile: ServerProfile,
    private val task: RecentTask,
    private val profiles: ServerProfiles,
    private val auth: OrcaAuthStore,
    val draft: ChatDraft,
    private val onConnected: () -> Unit,
    private val onRevoked: () -> Unit
) {
    private val pins = context.getSharedPreferences("host-pins", Context.MODE_PRIVATE)
    private val cache = OrcaInventoryCache(context)
    private val key = task.chatKey()
    private var job: Job? = null
    private var ssh: SshClient? = null
    @Volatile private var attempt = 0L
    private var remembered = false
    var history by mutableStateOf<ChatHistory?>(null)
        private set
    var chat by mutableStateOf<OrcaChat?>(null)
        private set
    var problem by mutableStateOf<Int?>(null)
        private set
    var writing by mutableStateOf(false)
        private set
    var paging by mutableStateOf(false)
        private set

    private fun current(token: Long) = token == attempt && auth.generation(key.profileId) == key.generation

    fun leave() {
        attempt++
        job?.cancel()
        ssh?.cancel()
        chat = null
        writing = false
        paging = false
    }

    private fun open(connection: SshClient, token: Long, previous: ChatHistory?): OrcaChat {
        if (!current(token) || !task.matches(profile) || profile !in profiles.all()) throw ChatTargetLost()
        val login = profiles.login(profile)
        if (task.hostKey.isBlank() || pins.getString(login.trustEndpoint, null) != task.hostKey)
            throw AppError(R.string.err_trust_changed)
        val record = auth.record(key.profileId) ?: throw ChatTargetLost()
        if (record.revoked) throw AppError(R.string.orca_revoked)
        if (record.runtimeId != key.runtime || record.authGeneration != key.generation) throw ChatTargetLost()
        if (record.verifiedRouteRevision != profiles.orcaTargetRevision(profile)) throw AppError(R.string.orca_route_changed)
        val device = auth.loadDevice(profile.id, key.generation) ?: throw ChatTargetLost()
        connection.connect(login)
        return OrcaChat(MobileClient(connection, record.port, key.runtime), device, key.target, previous) { current(token) }
    }

    fun start() {
        leave()
        problem = null
        job = scope.launch {
            for (retry in 0..4) {
                if (retry > 0) delay(500L shl (retry - 1))
                val token = ++attempt
                val previous = history
                val pending = draft.pending
                val connection = SshClient(object : PinStore {
                    override fun get(endpoint: String) = pins.getString(endpoint, null)
                })
                ssh = connection
                try {
                    withContext(Dispatchers.IO) {
                        connection.use {
                            val live = open(it, token, previous)
                            var first = true
                            live.watch { snapshot ->
                                val initial = first
                                first = false
                                val recorded = initial && pending != null && live.writable && live.recorded(pending)
                                val saved = initial && !remembered && current(token) && runCatching {
                                    profiles.rememberTask(task.copy(usedAt = System.currentTimeMillis()))
                                }.isSuccess
                                scope.launch {
                                    if (!current(token)) return@launch
                                    if (recorded) draft.acknowledge(checkNotNull(pending))
                                    if (saved) {
                                        remembered = true
                                        onConnected()
                                    }
                                    history = snapshot
                                    chat = live
                                    if (initial) problem = if (remembered) null else R.string.status_recent_not_saved
                                }
                            }
                        }
                    }
                } catch (error: Exception) {
                    if (token != attempt || error is CancellationException) return@launch
                    invalidate()
                    when (error) {
                        is OrcaAuthRejectedException -> { revoke(); return@launch }
                        is AppError -> { problem = error.res; return@launch }
                        is ChatTargetLost, is OrcaIncompatibleVersionException, is RpcRejectedException -> {
                            problem = R.string.chat_lost
                            return@launch
                        }
                    }
                }
                if (token == attempt) invalidate()
                problem = R.string.chat_offline
            }
        }
    }

    private fun invalidate() {
        attempt++
        chat = null
        writing = false
        paging = false
        ssh?.cancel()
    }

    private fun revoke() {
        problem = R.string.orca_revoked
        history = null
        draft.text = ""
        draft.pending = null
        if (auth.markRevoked(profile.id, key.generation, cache)) {
            profiles.forgetOrca(profile.id)
            onRevoked()
        }
    }

    fun older() = execute(paginate = true) { it.loadOlder() }

    fun send() {
        val text = draft.text
        if (text.isBlank() || draft.pending != null || history?.canSend != true) return
        val operation = OrcaChat.operationId()
        execute(operation = operation) { it.send(text, operation) }
    }

    fun stop(turn: String) = execute { it.stop(turn) }

    private fun execute(paginate: Boolean = false, operation: String? = null, action: (OrcaChat) -> Unit) {
        val live = chat ?: return
        if (paginate) {
            if (paging) return
            paging = true
        } else {
            if (writing || !live.writable) return
            writing = true
            if (operation != null) draft.pending = operation
        }
        val token = attempt
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action(live) }
                if (current(token) && operation != null) draft.acknowledge(operation)
            } catch (error: Exception) {
                if (token != attempt || error is CancellationException) return@launch
                if (error is ChatRefused || error is RpcRejectedException) {
                    if (operation != null) draft.pending = null
                    problem = R.string.chat_refused
                } else if (error is OrcaAuthRejectedException) {
                    leave()
                    revoke()
                } else {
                    // Never replay a command. The new subscription checks sendRecorded by operation ID.
                    start()
                }
            } finally {
                if (token == attempt) {
                    if (paginate) paging = false else writing = false
                }
            }
        }
    }
}
