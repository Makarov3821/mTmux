package dev.mtmux

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.mtmux.core.*
import kotlinx.coroutines.*

internal fun RecentTask.linkOrigin() = SessionRef(BackendKind.ORCA, profileId, orcaRuntimeId,
    workspaceId = orcaWorkspaceId, kind = if (isChat) SessionKind.CHAT else SessionKind.TERMINAL,
    stableId = orcaHandle, handle = orcaHandle, incarnationId = orcaIncarnationId, agent = orcaAgent,
    authGeneration = orcaGeneration)

internal fun RecentTask.linkDestination(item: InventoryItem): RecentTask {
    val chat = item.ref.kind == SessionKind.CHAT
    require(item.ref.profileId == profileId && item.ref.runtimeId == orcaRuntimeId &&
        item.ref.workspaceId == orcaWorkspaceId && chat != isChat && item.ref.executionHost?.isLocalServer == true)
    return copy(backend = if (chat) "orca-chat" else "orca",
        sessionName = if (chat) item.ref.chatLabel() else item.title,
        windowName = item.subtitle ?: item.workspace?.name.orEmpty(),
        orcaAgent = item.ref.agent.orEmpty(), orcaHandle = item.ref.handle ?: item.ref.stableId,
        orcaIncarnationId = item.ref.incarnationId.orEmpty(),
        orcaWorktreePath = item.workspace?.path.orEmpty())
}

@Composable
internal fun ChatLinkButton(origin: RecentTask, token: String, resolve: () -> InventoryItem?,
                            onOpen: (RecentTask) -> Unit) {
    if (token.isEmpty() || origin.orcaWorkspaceId.isBlank()) return
    key(origin, token) { BoundLinkButton(origin, resolve, onOpen) }
}

@Composable
private fun BoundLinkButton(origin: RecentTask, resolve: () -> InventoryItem?, onOpen: (RecentTask) -> Unit) {
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf<RecentTask?>(null) }
    var busy by remember { mutableStateOf(false) }
    var stale by remember { mutableStateOf(false) }
    suspend fun lookup() = withContext(Dispatchers.IO) {
        runCatching { resolve()?.let(origin::linkDestination) }.getOrNull()
    }
    LaunchedEffect(Unit) { target = lookup() }
    val expected = target ?: return
    val label = stringResource(if (origin.isChat) R.string.chat_linked_terminal else R.string.chat_linked_chat)
    val action = {
        busy = true
        scope.launch {
            val fresh = lookup()
            busy = false
            if (fresh != null && fresh.linkOrigin() == expected.linkOrigin()) onOpen(fresh)
            else stale = true
        }
        Unit
    }
    if (stale) Text(stringResource(R.string.chat_link_changed), color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.labelSmall)
    else if (origin.isChat) AppIconButton(UiSymbol.TERMINAL, label, action,
        Modifier.testTag("linked-terminal"), enabled = !busy)
    else TextButton(action, Modifier.testTag("linked-chat"), enabled = !busy) {
        Text("$label · ${expected.sessionName}")
    }
}
