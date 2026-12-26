package dev.mtmux

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mtmux.core.*
import dev.mtmux.orca.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

// Keep the identifiers needed for read-only recovery, never the initial prompt or the path.
internal data class PendingLaunch(val agent: String, val workspace: String, val id: LaunchId) {
    fun encode() = buildJsonObject {
        put("agent", agent)
        put("workspace", workspace)
        put("session", id.session)
        id.message?.let { put("message", it) }
    }.toString()

    companion object {
        fun digest(work: WorkspaceRef) = MessageDigest.getInstance("SHA-256")
            .digest(work.id.encodeToByteArray()).joinToString("") { "%02x".format(it) }

        fun decode(text: String): PendingLaunch {
            val data = Json.parseToJsonElement(text).jsonObject
            return PendingLaunch(data.getValue("agent").jsonPrimitive.content, data.getValue("workspace").jsonPrimitive.content,
                LaunchId(data.getValue("session").jsonPrimitive.content, data["message"]?.jsonPrimitive?.content))
        }
    }
}

@Composable
private fun LaunchMenu(label: String, selected: String, entries: List<Pair<String, String>>, enabled: Boolean,
                       tag: String, choose: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            OutlinedButton({ open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth().testTag(tag)) {
                Text(entries.firstOrNull { it.first == selected }?.second.orEmpty(), Modifier.weight(1f), maxLines = 2)
                AppIcon(UiSymbol.DOWN, modifier = Modifier.size(16.dp))
            }
            DropdownMenu(open, { open = false }) {
                entries.forEach { (id, title) ->
                    DropdownMenuItem(text = { Text(title) }, onClick = { open = false; choose(id) },
                        modifier = Modifier.testTag("$tag-$id"))
                }
            }
        }
    }
}

@Composable
internal fun OrcaNewChatDialog(
    profile: ServerProfile, workspaces: List<WorkspaceRef>, store: ServerProfiles, auth: OrcaAuthStore,
    privateMode: Boolean, onCreated: (InventoryItem) -> Unit, onRevoked: () -> Unit, onDismiss: () -> Unit
) {
    ProtectSensitiveContent()
    val context = LocalContext.current
    val pins = remember { context.getSharedPreferences("host-pins", Context.MODE_PRIVATE) }
    val privacy = remember { PrivacyDisplay(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val record = remember { auth.record(profile.id) }
    if (record == null || record.revoked) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    val revision = remember { store.connectionRevision(profile) }
    val alive = remember { AtomicBoolean(false) }
    var ssh by remember { mutableStateOf<SshClient?>(null) }
    var pending by remember { mutableStateOf(auth.pendingLaunch(profile.id)) }
    var work by remember { mutableStateOf(workspaces.first()) }
    var preferred by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var active by remember { mutableStateOf(false) }
    var form by remember(active, work, preferred, refresh) { mutableStateOf<LaunchForm?>(null) }
    var problem by remember(active, work, preferred, refresh) { mutableStateOf<UiText?>(null) }
    var loadingModels by remember(active, work, preferred, refresh) { mutableStateOf(false) }
    var preflight by remember { mutableStateOf<Job?>(null) }
    val agent = form?.agent ?: preferred
    val choices = form?.choices
    var model by remember(active, work, agent, refresh) { mutableStateOf("") }
    var effort by remember(active, work, agent, refresh, model) { mutableStateOf("") }
    var full by remember(active, work, agent, refresh) { mutableStateOf(false) }
    var confirmed by remember(work, agent, full) { mutableStateOf(false) }
    var prompt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var checkForget by remember { mutableStateOf(false) }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                alive.set(true)
                active = true
                pending = auth.pendingLaunch(profile.id)
            } else if (event == Lifecycle.Event.ON_STOP) {
                alive.set(false)
                ssh?.cancel()
                active = false
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            alive.set(false)
            ssh?.cancel()
            lifecycle.removeObserver(observer)
        }
    }

    fun valid() = alive.get() && profile.enableOrca && profile in store.all() && auth.record(profile.id) == record &&
        auth.conflictingProfiles(profile.id).isEmpty() && store.connectionRevision(profile) == revision &&
        record.verifiedRouteRevision == store.orcaTargetRevision(profile)

    suspend fun <T> connect(block: (OrcaChatLauncher) -> T): T {
        val connection = SshClient(object : PinStore {
            override fun get(endpoint: String) = pins.getString(endpoint, null)
        })
        ssh = connection
        try {
            return withContext(Dispatchers.IO) {
                connection.use {
                    if (!valid()) throw ChatTargetLost()
                    val device = auth.loadDevice(profile.id, record.authGeneration) ?: throw ChatTargetLost()
                    connection.connect(store.login(profile))
                    val job = currentCoroutineContext().job
                    block(OrcaChatLauncher(MobileClient(connection, record.port, record.runtimeId), device,
                        profile.id, record.runtimeId, record.authGeneration) { job.isActive && valid() })
                }
            }
        } finally {
            if (ssh === connection) ssh = null
        }
    }

    fun failed(error: Exception, event: DebugLog.Event) {
        if (error is CancellationException) throw error
        DebugLog.event(event, error = error)
        if (error is OrcaAuthRejectedException && auth.markRevoked(profile.id, record.authGeneration, OrcaInventoryCache(context))) {
            store.forgetOrca(profile.id)
            onRevoked()
        } else problem = when {
            pending != null -> uiText(R.string.chat_start_unconfirmed)
            error is LaunchAgentUnavailable -> uiText(if (error.signInRequired) R.string.chat_sign_in else R.string.chat_cli_missing)
            error is LaunchWorkspaceChanged -> uiText(R.string.chat_workspace_changed)
            error is OrcaIncompatibleVersionException -> uiText(R.string.orca_incompatible)
            error is OrcaRuntimeChangedException -> uiText(R.string.orca_restarted)
            error is ChatTargetLost -> uiText(R.string.orca_route_changed)
            error is ChatRefused && busy && model.isNotEmpty() -> uiText(R.string.chat_option_changed)
            error is ChatRefused -> uiText(R.string.chat_unsupported)
            error is RpcRejectedException -> uiText(when (error.method) {
                "worktree.list" -> R.string.chat_workspace_changed
                "agentSession.agents" -> R.string.chat_agents_error
                "agentSession.createSupport" -> R.string.chat_unsupported
                else -> R.string.chat_start_error
            })
            error is IOException -> uiText(R.string.chat_connect_error)
            error is ConnectionFailure || error is CodedError || error is AppError -> errorText(error)
            else -> uiText(R.string.chat_start_error)
        }
    }

    DisposableEffect(work, preferred, refresh) {
        onDispose { ssh?.cancel() }
    }

    LaunchedEffect(active, work, preferred, refresh, pending) {
        if (!active || pending != null || busy) return@LaunchedEffect
        val selected = work
        val provider = preferred
        val reader = this
        preflight = coroutineContext.job
        suspend fun load() = connect { launcher ->
            launcher.options(selected, provider) { progress ->
                reader.launch(Dispatchers.Main.immediate) {
                    if (form?.choices == null && problem == null && valid()) {
                        form = progress
                        loadingModels = progress.choices != null
                    }
                }
            }
        }
        try {
            // Only retry the read-only preflight. A create without a receipt must be reconciled.
            val result = try { load() } catch (_: IOException) {
                delay(350)
                load()
            }
            ensureActive()
            if (!valid()) throw ChatTargetLost()
            loadingModels = false
            form = result
            problem = if (result.choices == null) uiText(R.string.chat_unsupported) else null
        } catch (error: Exception) {
            ensureActive()
            loadingModels = false
            form = form?.copy(choices = null)
            failed(error, DebugLog.Event.ORCA_OPTIONS_FAILED)
        }
    }

    fun submit() {
        if (busy || pending == null && (form?.choices == null || full && !confirmed)) return
        if (!valid()) { problem = uiText(R.string.orca_route_changed); return }
        val prior = pending
        val target = if (prior == null) work else workspaces.singleOrNull { PendingLaunch.digest(it) == prior.workspace }
        if (target == null) { problem = uiText(R.string.chat_workspace_changed); return }
        val text = prompt
        val options = LaunchOptions(model.ifEmpty { null }, effort.ifEmpty { null }, full)
        val receipt = prior ?: PendingLaunch(form?.agent ?: return, PendingLaunch.digest(target), LaunchId.fresh(text.isNotBlank()))
        preflight?.cancel()
        ssh?.cancel()
        loadingModels = false
        busy = true
        problem = null
        scope.launch(Dispatchers.Main) {
            try {
                val item = connect { launcher ->
                    if (prior != null) launcher.recover(target, prior.agent, prior.id)
                    else launcher.create(target, receipt.agent, receipt.id, options, text) {
                        auth.updateLaunch(record, null, receipt)
                    }
                }
                if (valid()) {
                    auth.updateLaunch(record, receipt, null)
                    onCreated(item)
                }
            } catch (error: Exception) {
                pending = auth.pendingLaunch(profile.id)
                failed(error, if (prior == null) DebugLog.Event.ORCA_LAUNCH_FAILED else DebugLog.Event.ORCA_RECOVERY_FAILED)
            } finally {
                busy = false
                if (!alive.get()) pending = auth.pendingLaunch(profile.id)
            }
        }
    }

    val previous = pending
    val ready = active && !busy && (previous != null || choices != null && (!full || confirmed))
    val submitLabel = when {
        busy -> R.string.chat_launching
        previous != null -> R.string.chat_check_start
        prompt.isNotBlank() -> R.string.chat_start_send
        else -> R.string.chat_start
    }
    AppDialog(onDismiss = { if (!busy) onDismiss() }, title = stringResource(R.string.chat_start_new),
        properties = protectedDialogProperties,
        confirm = DialogAction(stringResource(submitLabel), ::submit, "chat-create", ready),
        dismiss = DialogAction(stringResource(R.string.common_cancel), onDismiss, enabled = !busy)) {
        Text(privacy.label(profile, privateMode), style = MaterialTheme.typography.titleSmall)
        if (previous != null) {
            Text("${previous.agent} · ${previous.id.session.takeLast(8)}")
            Text(stringResource(R.string.chat_pending_start))
            TextButton({ checkForget = true }, enabled = !busy) { Text(stringResource(R.string.chat_forget_start)) }
        } else {
            LaunchMenu(stringResource(R.string.orca_new_terminal_workspace), work.id, workspaces.map {
                it.id to listOfNotNull(it.projectName, privacy.maskPath(it.name, privateMode), it.branch,
                    it.id.takeLast(6)).joinToString(" · ")
            }, !busy, "chat-workspace") { id -> work = workspaces.single { it.id == id } }
            form?.let { loaded ->
                LaunchMenu(stringResource(R.string.chat_agent), loaded.agent, loaded.agents.map { id ->
                    id to when (id) {
                        "codex" -> "Codex"
                        "opencode" -> "OpenCode"
                        "claude" -> "Claude Code"
                        "kiro" -> "Kiro"
                        else -> id
                    }
                }, !busy, "chat-agent") { if (it != loaded.agent) preferred = it }
            }
            val available = choices
            if (available == null && problem == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.chat_checking))
            }
            if (available != null) {
                if (loadingModels) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().testTag("chat-model-loading"))
                    Text(stringResource(R.string.chat_models_loading), style = MaterialTheme.typography.bodySmall)
                } else if (available.catalogUnavailable || available.models.isEmpty()) {
                    Text(stringResource(R.string.chat_models_unavailable), Modifier.testTag("chat-model-default"),
                        style = MaterialTheme.typography.bodySmall)
                    TextButton({ model = ""; refresh++ }, enabled = !busy) { Text(stringResource(R.string.terminal_retry)) }
                }
                val default = "" to stringResource(R.string.chat_server_default)
                if (available.models.isNotEmpty()) LaunchMenu(stringResource(R.string.chat_model), model,
                    listOf(default) + available.models.map { it.id to it.label }, !busy, "chat-model") { model = it }
                val levels = available.models.singleOrNull { it.id == model }?.efforts.orEmpty()
                if (levels.isNotEmpty()) LaunchMenu(stringResource(R.string.chat_effort), effort,
                    listOf(default) + levels.toList(), !busy, "chat-effort") { effort = it }
                if (available.fullAccess) {
                    LaunchMenu(stringResource(R.string.chat_permission), if (full) "full" else "ask",
                        listOf("ask" to stringResource(R.string.chat_ask), "full" to stringResource(R.string.chat_full)),
                        !busy, "chat-permission") { full = it == "full" }
                    if (full) Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(confirmed, { confirmed = it }, enabled = !busy)
                        Text(stringResource(R.string.chat_full_warning), color = MaterialTheme.colorScheme.error)
                    }
                } else Text(stringResource(R.string.chat_ask))
                OutlinedTextField(prompt, { if (it.length <= 65536) prompt = it },
                    Modifier.fillMaxWidth().testTag("chat-first"), enabled = !busy, maxLines = 5,
                    label = { Text(stringResource(R.string.chat_first)) })
            }
        }
        problem?.let {
            Text(it.string(), Modifier.testTag("chat-start-error"), color = MaterialTheme.colorScheme.error)
            if (previous == null) TextButton({ model = ""; refresh++ }, enabled = !busy) { Text(stringResource(R.string.terminal_retry)) }
        }
    }
    if (checkForget && previous != null) AppDialog(onDismiss = { checkForget = false },
        title = stringResource(R.string.chat_forget_start), body = stringResource(R.string.chat_forget_warn),
        confirm = DialogAction(stringResource(R.string.chat_forget_start), {
            if (valid()) {
                auth.updateLaunch(record, previous, null)
                onDismiss()
            }
        }, danger = true), dismiss = DialogAction(stringResource(R.string.common_cancel), { checkForget = false }))
}
