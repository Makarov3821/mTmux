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
    var attachment by mutableStateOf<ChatAttachment?>(null)
    var pending by mutableStateOf<String?>(null)

    var operation: String? = null
    var delivery by mutableStateOf<Delivery?>(null)
    val answers = mutableStateMapOf<ChatRequest, String>()
    var uncertainAnswer by mutableStateOf<ChatRequest?>(null)
    var anchor: Pair<String, Int>? = null

    fun reconcile(id: String, evidence: Delivery) {
        if (id != operation || delivery == Delivery.FAILED ||
            delivery == Delivery.RECORDED && evidence == Delivery.QUEUED) return
        if (evidence == Delivery.UNKNOWN && delivery in listOf(Delivery.QUEUED, Delivery.RECORDED, Delivery.FAILED)) return
        delivery = evidence
        when (evidence) {
            Delivery.QUEUED, Delivery.RECORDED -> acknowledge(id)
            Delivery.FAILED -> pending = null
            else -> Unit
        }
    }

    fun acknowledge(operation: String) {
        if (pending == operation) {
            pending = null
            text = ""
            attachment = null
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
    private var rememberedRuntime: String? = null
    var activeTask by mutableStateOf(task)
        private set
    var history by mutableStateOf<ChatHistory?>(null)
        private set
    var chat by mutableStateOf<OrcaChat?>(null)
        private set
    var problem by mutableStateOf<Int?>(null)
        private set
    var writing by mutableStateOf(false)
        private set
    var uploaded by mutableLongStateOf(0)
        private set
    private var managing = false
    var paging by mutableStateOf(false)
        private set

    private fun current(token: Long) = token == attempt && auth.generation(key.profileId) == key.generation

    val connectionToken get() = if (chat != null && current(attempt)) "$attempt" else ""

    fun active(token: String, prompt: ChatRequest?): Boolean =
        token.isNotEmpty() && token == connectionToken && !writing &&
            (if (prompt == null) draft.pending == null else prompt in history?.requests.orEmpty())

    fun leave() {
        invalidate()
        job?.cancel()
    }

    private fun open(connection: SshClient, token: Long, previous: ChatHistory?, record: OrcaAuthRecord): OrcaChat {
        if (!current(token) || !task.matches(profile) || profile !in profiles.all()) throw ChatTargetLost()
        val login = profiles.login(profile)
        if (task.hostKey.isBlank() || pins.getString(login.trustEndpoint, null) != task.hostKey)
            throw AppError(R.string.err_trust_changed)
        if (record.revoked) throw AppError(R.string.orca_revoked)
        if (record.authGeneration != key.generation) throw ChatTargetLost()
        if (record.verifiedRouteRevision != profiles.orcaTargetRevision(profile)) throw AppError(R.string.orca_route_changed)
        val device = auth.loadDevice(profile.id, key.generation) ?: throw ChatTargetLost()
        connection.connect(login)
        // watch() checks workspace, agent and session again before publishing history.
        return OrcaChat(MobileClient(connection, record.port, record.runtimeId), device, key.target,
            previous) { current(token) && auth.record(profile.id) == record }
    }

    fun start() {
        leave()
        problem = null
        job = scope.launch {
            for (retry in 0..4) {
                if (retry > 0) delay(500L shl (retry - 1))
                val token = ++attempt
                val previous = history
                val previousRuntime = activeTask.orcaRuntimeId
                val pending = draft.operation
                val connection = SshClient(object : PinStore {
                    override fun get(endpoint: String) = pins.getString(endpoint, null)
                })
                ssh = connection
                try {
                    withContext(Dispatchers.IO) {
                        connection.use {
                            val record = auth.record(key.profileId) ?: throw ChatTargetLost()
                            val live = open(it, token, previous.takeIf { previousRuntime == record.runtimeId }, record)
                            val target = task.copy(orcaRuntimeId = record.runtimeId)
                            var first = true
                            try {
                                live.watch { snapshot ->
                                    val initial = first
                                    first = false
                                    val receipt = if (initial && pending != null && live.writable)
                                        live.delivery(pending) else null
                                    val saved = initial && rememberedRuntime != record.runtimeId && current(token) && runCatching {
                                        profiles.rememberTask(target.copy(usedAt = System.currentTimeMillis()))
                                    }.isSuccess
                                    scope.launch {
                                        if (!current(token)) return@launch
                                        if (receipt != null) draft.reconcile(checkNotNull(pending), receipt)
                                        draft.operation?.let { id ->
                                            snapshot.deliveries[id]?.let { draft.reconcile(id, it) }
                                        }
                                        draft.answers.keys.toList().filter { it !in snapshot.requests }
                                            .forEach { draft.answers.remove(it) }
                                        if (draft.uncertainAnswer !in snapshot.requests) draft.uncertainAnswer = null
                                        if (saved) {
                                            rememberedRuntime = record.runtimeId
                                            onConnected()
                                        }
                                        activeTask = target
                                        history = snapshot
                                        chat = live
                                        if (initial) problem = if (rememberedRuntime == record.runtimeId) null else R.string.status_recent_not_saved
                                    }
                                }
                            } catch (changed: OrcaRuntimeChangedException) {
                                // Reconnect only the read subscription. Never replay a pending send or approval.
                                if (first && current(token)) auth.confirmRuntime(record, changed.runtimeId, changed.appVersion)
                                throw changed
                            }
                        }
                    }
                } catch (error: Exception) {
                    if (token != attempt || managing || error is CancellationException) return@launch
                    invalidate()
                    when (error) {
                        is OrcaAuthRejectedException -> { revoke(); return@launch }
                        is AppError -> { problem = error.res; return@launch }
                        is OrcaIncompatibleVersionException -> { problem = R.string.orca_incompatible; return@launch }
                        is ChatTargetLost, is RpcRejectedException -> {
                            problem = R.string.chat_lost
                            return@launch
                        }
                    }
                }
                if (managing) return@launch
                if (token == attempt) invalidate()
                problem = R.string.chat_offline
            }
        }
    }

    private fun invalidate() {
        attempt++
        if (draft.pending != null) draft.delivery = Delivery.UNKNOWN
        chat = null
        writing = false
        managing = false
        uploaded = 0
        paging = false
        ssh?.cancel()
    }

    private fun revoke() {
        problem = R.string.orca_revoked
        history = null
        draft.text = ""
        draft.attachment = null
        draft.pending = null
        draft.answers.clear()
        draft.uncertainAnswer = null
        if (auth.markRevoked(profile.id, key.generation, cache)) {
            profiles.forgetOrca(profile.id)
            onRevoked()
        }
    }

    // Subscription batches need not include the queue. Only check while our own entry is pending.
    suspend fun followQueue(live: OrcaChat, operation: String) {
        val token = attempt
        while (current(token) && draft.operation == operation && draft.delivery == Delivery.QUEUED) {
            delay(2500)
            try {
                val receipt = withContext(Dispatchers.IO) { live.delivery(operation) }
                if (current(token)) draft.reconcile(operation, receipt)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (current(token)) {
                    if (error is OrcaAuthRejectedException) { leave(); revoke() } else start()
                }
                return
            }
        }
    }

    fun older() = execute(paginate = true) { it.loadOlder() }

    fun send(queue: Boolean = false) {
        val text = draft.text
        val allowed = if (queue) history?.canQueue == true && chat?.supportsQueue == true else history?.canSend == true
        val file = draft.attachment
        if (!allowed || (text.isBlank() && file == null) || draft.pending != null || queue && file != null) return
        val operation = OrcaChat.operationId()
        val token = attempt
        uploaded = 0
        execute(operation = operation) { live ->
            live.send(text, operation, queue, file) { count ->
                scope.launch { if (current(token) && draft.pending == operation) uploaded = count }
            }
        }
    }

    fun manage(name: String?, onSuccess: () -> Unit) {
        val live = chat ?: return
        val token = attempt
        if (writing || !live.writable || history?.canSend != true || draft.pending != null) return
        writing = true
        managing = true
        problem = null
        scope.launch(Dispatchers.Main) {
            try {
                withContext(Dispatchers.IO) {
                    if (name == null) live.delete() else live.rename(name)
                    if (auth.generation(profile.id) == key.generation) {
                        cache.clear(profile.id)
                        if (name == null) profiles.forgetChat(key)
                    }
                }
                if (current(token)) {
                    if (name == null) leave() else start()
                    onSuccess()
                }
            } catch (e: Exception) {
                if (!current(token) || e is CancellationException) return@launch
                if (e is OrcaAuthRejectedException) { leave(); revoke() }
                else {
                    start()
                    problem = R.string.chat_manage_error
                }
            }
        }
    }

    fun answer(prompt: ChatRequest, option: String? = null) {
        if (prompt !in history?.requests.orEmpty() || prompt == draft.uncertainAnswer) return
        val text = if (option == null) draft.answers[prompt]?.takeIf(String::isNotBlank) ?: return else null
        execute(prompt = prompt) { it.respond(prompt, option, text) }
    }

    fun stop(turn: String) = execute { it.stop(turn) }

    private fun execute(paginate: Boolean = false, operation: String? = null, prompt: ChatRequest? = null,
                        action: (OrcaChat) -> Unit) {
        val live = chat ?: return
        if (paginate) {
            if (paging) return
            paging = true
        } else {
            if (writing || !live.writable) return
            writing = true
            problem = null
            if (prompt != null) draft.uncertainAnswer = prompt
            if (operation != null) {
                draft.operation = operation
                draft.pending = operation
                draft.delivery = Delivery.SENDING
            }
        }
        val token = attempt
        scope.launch {
            var submitted = false
            try {
                withContext(Dispatchers.IO) { action(live) }
                submitted = true
                if (current(token) && operation != null) {
                    val delivery = withContext(Dispatchers.IO) { live.delivery(operation) }
                    if (current(token)) draft.reconcile(operation, delivery)
                }
            } catch (error: Exception) {
                if (token != attempt || error is CancellationException) return@launch
                if (error is ChatUploadFailed) {
                    if (operation != null && draft.pending == operation) draft.reconcile(operation, Delivery.FAILED)
                    problem = R.string.chat_upload_error
                } else if (error is ChatRequestExpired || prompt != null && (error is RpcRejectedException || error is ChatRefused)) {
                    start()
                    problem = R.string.chat_expired
                } else if (!submitted && (error is ChatRefused || error is RpcRejectedException)) {
                    if (operation != null && draft.pending == operation) draft.reconcile(operation, Delivery.FAILED)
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
