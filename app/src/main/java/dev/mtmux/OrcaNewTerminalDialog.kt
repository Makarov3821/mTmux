package dev.mtmux

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mtmux.core.*
import dev.mtmux.orca.OrcaCreatedTerminal
import dev.mtmux.orca.OrcaLiveTerminal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun OrcaNewTerminalDialog(
    profile: ServerProfile,
    workspaces: List<WorkspaceRef>,
    store: ServerProfiles,
    authStore: OrcaAuthStore,
    warmConnections: WarmConnectionPool<SshClient>,
    privacyDisplay: Boolean,
    onTrustRequired: (HostKeyChallenge) -> Unit,
    onCreated: (InventoryItem) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val privacySettings = remember { PrivacyDisplay(context) }
    val pins = remember { context.getSharedPreferences("host-pins", 0) }
    val scope = rememberCoroutineScope()
    val localWorkspaces = remember(workspaces) { workspaces.filter { it.executionHost.isLocalServer } }
    var selectedId by remember(localWorkspaces) { mutableStateOf(localWorkspaces.firstOrNull()?.id.orEmpty()) }
    var title by remember { mutableStateOf("Terminal") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<UiText?>(null) }

    val selectedWorkspace = localWorkspaces.firstOrNull { it.id == selectedId } ?: localWorkspaces.firstOrNull()

    fun create() {
        val ws = selectedWorkspace ?: return
        val trimmed = title.trim()
        if (trimmed.isEmpty() || busy) return
        busy = true
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val record = authStore.record(profile.id)
                        ?: throw IllegalStateException("Orca not paired")
                    check(profile.enableOrca && !record.revoked &&
                        record.verifiedRouteRevision == store.orcaTargetRevision(profile))
                    val device = authStore.loadDevice(profile.id, record.authGeneration)
                        ?: throw IllegalStateException("Orca key missing")
                    val connKey = store.connectionRevision(profile)
                    val pooled = warmConnections.take(connKey)
                    val ssh = pooled ?: SshClient(object : PinStore {
                        override fun get(endpoint: String) = pins.getString(endpoint, null)
                    })
                    var created: OrcaCreatedTerminal? = null
                    var keep = false
                    try {
                        if (pooled != null) ssh.reportReuse()
                        else ssh.connect(store.login(profile))
                        check(authStore.generation(profile.id) == record.authGeneration)
                        created = OrcaLiveTerminal.createTerminal(
                            ssh = ssh,
                            port = record.port,
                            runtimeId = record.runtimeId,
                            device = device,
                            worktreeId = ws.id,
                            worktreePath = ws.path,
                            title = trimmed
                        )
                        keep = ssh.isReusable() && store.connectionRevision(profile) == connKey
                        created to record
                    } finally {
                        if (keep) warmConnections.put(connKey, ssh) else ssh.close()
                    }
                }
            }
            busy = false
            result.onSuccess { (created, record) ->
                if (authStore.generation(profile.id) != record.authGeneration) return@onSuccess
                val runtimeId = record.runtimeId
                val item = InventoryItem(
                    ref = SessionRef(
                        backend = BackendKind.ORCA,
                        profileId = profile.id,
                        runtimeId = runtimeId,
                        executionHost = ws.executionHost,
                        workspaceId = ws.id,
                        kind = SessionKind.TERMINAL,
                        stableId = created.handle,
                        handle = created.handle,
                        incarnationId = created.incarnationId
                    ),
                    title = created.title,
                    subtitle = ws.branch?.let { "${ws.name} · $it" } ?: ws.name,
                    workspace = ws,
                    state = AgentState.IDLE,
                    updatedAt = System.currentTimeMillis()
                )
                onCreated(item)
            }.onFailure { err ->
                if (err is HostKeyRejected) {
                    onDismiss()
                    onTrustRequired(err.challenge)
                } else {
                    error = uiText(R.string.orca_new_terminal_failed)
                }
            }
        }
    }

    AppDialog(
        onDismiss = { if (!busy) onDismiss() },
        title = stringResource(R.string.orca_new_terminal),
        icon = UiSymbol.TERMINAL,
        confirm = if (selectedWorkspace != null) DialogAction(
            text = stringResource(if (busy) R.string.orca_new_terminal_creating else R.string.orca_new_terminal_create),
            onClick = { create() },
            tag = "create-orca-terminal",
            enabled = !busy && title.trim().isNotEmpty()
        ) else null,
        dismiss = DialogAction(stringResource(R.string.common_cancel), { if (!busy) onDismiss() })
    ) {
        if (localWorkspaces.isEmpty()) {
            Text(
                stringResource(R.string.orca_no_workspaces),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Text(
                stringResource(R.string.orca_new_terminal_workspace),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                localWorkspaces.forEach { ws ->
                    val chosen = ws.id == selectedWorkspace?.id
                    Surface(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = !busy) { selectedId = ws.id }
                            .testTag("orca-ws-${ws.id}"),
                        shape = RoundedCornerShape(10.dp),
                        color = if (chosen) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    privacySettings.maskPath(ws.name, privacyDisplay),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                ws.branch?.takeIf { it.isNotBlank() }?.let { branch ->
                                    Text(
                                        branch,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (chosen) {
                                AppIcon(UiSymbol.CHECK, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
            OutlinedTextField(
                value = title,
                onValueChange = { title = it; error = null },
                enabled = !busy,
                singleLine = true,
                label = { Text(stringResource(R.string.orca_new_terminal_title)) },
                shape = appFieldShape,
                colors = appFieldColors(),
                modifier = Modifier.fillMaxWidth().testTag("orca-terminal-title")
            )
            error?.let {
                Text(it.string(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
