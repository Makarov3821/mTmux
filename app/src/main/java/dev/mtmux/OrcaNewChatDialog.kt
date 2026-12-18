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
    var agent by remember { mutableStateOf("codex") }
    var choices by remember(work, agent) { mutableStateOf<LaunchChoices?>(null) }
    var model by remember(work, agent) { mutableStateOf("") }
    var effort by remember(work, agent, model) { mutableStateOf("") }
    var full by remember(work, agent) { mutableStateOf(false) }
    var confirmed by remember(work, agent, full) { mutableStateOf(false) }
    var prompt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var checkForget by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var active by remember { mutableStateOf(false) }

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

    fun failed(error: Exception) {
        if (error is CancellationException) throw error
        if (error is OrcaAuthRejectedException && auth.markRevoked(profile.id, record.authGeneration, OrcaInventoryCache(context))) {
            store.forgetOrca(profile.id)
            onRevoked()
        } else problem = if (error is ChatRefused && pending == null) R.string.chat_unsupported else R.string.chat_start_error
    }

    LaunchedEffect(active, work, agent, refresh, pending) {
        if (!active || pending != null || busy) return@LaunchedEffect
        val selected = work
        val provider = agent
        choices = null
        problem = null
        try {
            val result = connect { it.choices(selected, provider) }
            if (valid() && work == selected && agent == provider) choices = result
        } catch (error: Exception) { failed(error) }
    }

    fun submit() {
        if (busy || !valid()) return
        val prior = pending
        val target = if (prior == null) work else workspaces.singleOrNull { PendingLaunch.digest(it) == prior.workspace }
        if (target == null) { problem = R.string.chat_start_error; return }
        val text = prompt
        val options = LaunchOptions(model.ifEmpty { null }, effort.ifEmpty { null }, full)
        val receipt = prior ?: PendingLaunch(agent, PendingLaunch.digest(target), LaunchId.fresh(text.isNotBlank()))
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
                failed(error)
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
            LaunchMenu("Agent", agent, listOf("codex" to "Codex", "opencode" to "OpenCode"), !busy, "chat-agent") { agent = it }
            val available = choices
            if (available == null && problem == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.chat_checking))
            }
            if (available != null) {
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
            Text(stringResource(it), color = MaterialTheme.colorScheme.error)
            if (previous == null) TextButton({ refresh++ }, enabled = !busy) { Text(stringResource(R.string.terminal_retry)) }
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
