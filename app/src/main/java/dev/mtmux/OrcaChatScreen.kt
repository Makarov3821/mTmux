package dev.mtmux

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.content.ClipData
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mtmux.core.*
import dev.mtmux.orca.*
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

internal fun SessionRef.chatLabel() = "$agent · ${stableId.takeLast(8)}"

internal fun AgentState.chatLabelRes() = when (this) {
    AgentState.RUNNING -> R.string.chat_running
    AgentState.IDLE -> R.string.chat_idle
    AgentState.AWAITING_INPUT -> R.string.chat_input
    AgentState.AWAITING_APPROVAL -> R.string.chat_approval
    AgentState.COMPLETED -> R.string.chat_completed
    AgentState.FAILED -> R.string.chat_failed
    AgentState.STOPPED -> R.string.chat_stopped
    AgentState.UNKNOWN -> R.string.chat_unknown
}

@Composable
internal fun OrcaChatScreen(
    profile: ServerProfile, task: RecentTask, profiles: ServerProfiles, auth: OrcaAuthStore,
    draft: ChatDraft, server: String, workspace: String,
    onBack: () -> Unit, onConnected: () -> Unit, onRevoked: () -> Unit, onDeleted: () -> Unit,
    onTerminal: ((RecentTask) -> Unit)? = null
) {
    ProtectSensitiveContent()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val controller = remember {
        OrcaChatController(context, scope, profile, task, profiles, auth, draft, onConnected, onRevoked)
    }
    DisposableEffect(lifecycle, controller) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> controller.start()
                Lifecycle.Event.ON_STOP -> controller.leave()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); controller.leave() }
    }

    val history = controller.history
    val live = controller.chat
    val activeTask = controller.activeTask
    val colors = MaterialTheme.colorScheme
    val list = rememberLazyListState()
    val operation = draft.operation
    LaunchedEffect(live, operation, draft.delivery) {
        if (live != null && operation != null) controller.followQueue(live, operation)
    }
    LaunchedEffect(live) {
        val anchor = draft.anchor ?: return@LaunchedEffect
        if (live != null) {
            val index = history?.items?.asReversed()?.indexOfFirst { it.id == anchor.first } ?: -1
            if (index >= 0) list.scrollToItem(index, anchor.second)
            draft.anchor = null
        }
    }
    DisposableEffect(list) {
        onDispose {
            val index = list.firstVisibleItemIndex
            val offset = list.firstVisibleItemScrollOffset
            val id = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.key as? String
            draft.anchor = if (id != null && (index > 0 || offset > 0)) id to offset else null
        }
    }
    val reading by remember { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 } }
    // Pin the newest row only while already at the bottom. Stable keys anchor readers above it.
    val newest = history?.items?.lastOrNull()?.id
    val last = remember { mutableStateOf<String?>(null) }
    if (newest != last.value) {
        val follow = !reading && draft.anchor == null
        SideEffect {
            last.value = newest
            if (follow && newest != null) list.requestScrollToItem(0)
        }
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            AppIconButton(UiSymbol.BACK, stringResource(R.string.common_back), {
                controller.leave()
                onBack()
            }, Modifier.testTag("chat-back"), tone = IconTone.PLAIN)
            Column(Modifier.weight(1f)) {
                Text("$server · ${task.sessionName}", style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(workspace, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            ChatManagement(controller, server, task, onDeleted)
            if (live != null) ReviewButton(live) { live.review(activeTask.linkOrigin()) }
            if (onTerminal != null && live != null && !controller.writing) {
                ChatLinkButton(activeTask, controller.connectionToken, { live.linkedTerminal(activeTask.linkOrigin()) }) {
                    controller.leave()
                    onTerminal(it)
                }
            }
            if (live == null || controller.problem != null) {
                AppIconButton(UiSymbol.REFRESH, stringResource(R.string.terminal_retry), controller::start,
                    Modifier.testTag("chat-retry"), tone = IconTone.PLAIN)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource((history?.state ?: AgentState.UNKNOWN).chatLabelRes()), Modifier.testTag("chat-state"),
                style = MaterialTheme.typography.labelMedium, color = colors.primary)
            if (history != null) {
                val time = remember(history.syncedAt) {
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(history.syncedAt))
                }
                Text(stringResource(R.string.chat_synced, time), style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant)
            }
        }
        val info = controller.problem ?: when {
            live == null -> R.string.chat_connecting
            !live.writable -> R.string.chat_readonly
            history?.gap == true -> R.string.chat_gap
            else -> null
        }
        if (info != null) Text(stringResource(info), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = if (controller.problem != null) colors.error else colors.onSurfaceVariant)
        HorizontalDivider()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize().testTag("chat-list"), state = list, reverseLayout = true,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)) {
                items(history?.items.orEmpty().asReversed(), key = { it.id }) { row ->
                    ChatMessage(row, task.orcaAgent)
                }
                if (history?.hasOlder == true) item {
                    TextButton(controller::older, Modifier.fillMaxWidth().testTag("chat-older"),
                        enabled = !controller.paging && live != null) { Text(stringResource(R.string.chat_older)) }
                }
            }
            if (reading) AppIconButton(UiSymbol.LATEST, stringResource(R.string.terminal_latest),
                { scope.launch { list.scrollToItem(0) } }, Modifier.align(Alignment.BottomEnd).padding(8.dp),
                tone = IconTone.ACCENT)
        }
        HorizontalDivider()
        if (draft.pending != null && !controller.writing) {
            Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.chat_uncertain), Modifier.weight(1f), color = colors.error,
                    style = MaterialTheme.typography.bodySmall)
                TextButton({ draft.pending = null; draft.delivery = null; draft.operation = null }, enabled = live != null) { Text(stringResource(R.string.chat_review)) }
            }
        } else draft.delivery?.let { state ->
            Text(stringResource(when (state) {
                Delivery.SENDING -> if (draft.attachment != null) R.string.chat_uploading else R.string.chat_sending
                Delivery.QUEUED -> R.string.chat_queued
                Delivery.RECORDED -> R.string.chat_recorded
                Delivery.FAILED -> R.string.chat_delivery_failed
                Delivery.UNKNOWN -> R.string.chat_uncertain
            }), Modifier.testTag("chat-delivery").padding(horizontal = 12.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelSmall,
                color = if (state == Delivery.FAILED) colors.error else colors.onSurfaceVariant)
        }
        if (live != null && history?.state in setOf(AgentState.AWAITING_APPROVAL, AgentState.AWAITING_INPUT)) {
            ChatRequests(controller, server, task.orcaWorktreePath.ifBlank { workspace })
        }
        ChatAttachmentRow(controller)
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            ChatAttachmentButton(controller)
            ChatDraftTools(controller) { draft.text = it }
            OutlinedTextField(draft.text, { if (it.length <= 65536) draft.text = it },
                Modifier.weight(1f).testTag("chat-draft"), maxLines = 5,
                readOnly = draft.pending != null || controller.problem == R.string.orca_revoked,
                placeholder = { Text(stringResource(R.string.chat_message)) })
            Spacer(Modifier.width(6.dp))
            val turn = history?.turnId
            val enabled = live?.writable == true && !controller.writing
            if (turn != null) AppIconButton(UiSymbol.STOP, stringResource(R.string.chat_stop),
                { controller.stop(turn) }, Modifier.testTag("chat-stop"), enabled = enabled, tone = IconTone.DANGER)
            if (history?.canQueue == true && live?.supportsQueue == true && draft.attachment == null && draft.text.isNotBlank()) {
                TextButton({ controller.send(queue = true) }, Modifier.testTag("chat-queue"),
                    enabled = enabled && draft.pending == null) { Text(stringResource(R.string.chat_queue)) }
            } else if (turn == null) AppIconButton(UiSymbol.SEND, stringResource(R.string.chat_send), { controller.send() },
                Modifier.testTag("chat-send"), enabled = enabled && history?.canSend == true &&
                    (draft.text.isNotBlank() || draft.attachment != null) && draft.pending == null, tone = IconTone.PROMINENT)
        }
    }
}

@Composable
private fun ChatCopy(text: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    AppIconButton(UiSymbol.COPY, stringResource(R.string.chat_copy), {
        scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, text))) }
    },
        tone = IconTone.PLAIN, size = 28.dp, iconSize = 15.dp)
}

@Composable
private fun ChatMessage(row: ChatItem, agent: String) {
    val colors = MaterialTheme.colorScheme
    val title = when (row.role) {
        ChatRole.USER -> stringResource(R.string.chat_you)
        ChatRole.ASSISTANT -> agent
        ChatRole.QUESTION -> stringResource(R.string.chat_question)
        ChatRole.APPROVAL -> stringResource(R.string.chat_request)
        ChatRole.TOOL -> stringResource(R.string.chat_tool)
        ChatRole.NOTICE -> stringResource(R.string.chat_notice)
    }
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = colors.primary, style = MaterialTheme.typography.labelLarge)
            if (row.content.isNotEmpty()) ChatCopy(row.content)
        }
        for (file in row.attachments) Text(stringResource(R.string.chat_attachment) + " · " + file,
            Modifier.testTag("chat-attachment"), style = MaterialTheme.typography.labelMedium)
        row.tool?.let { ChatToolView(it) }
        row.request?.let { prompt ->
            prompt.detail?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } }
            if (prompt.state != "pending") Text(prompt.chosen ?: prompt.state.orEmpty(),
                style = MaterialTheme.typography.labelMedium, color = colors.primary)
        }
        if (row.role == ChatRole.ASSISTANT) {
            for (block in remember(row.content) { chatBlocks(row.content) }) {
                if (block.code) {
                    Surface(color = colors.surfaceVariant, shape = MaterialTheme.shapes.small) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(block.language, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                                ChatCopy(block.text)
                            }
                            SelectionContainer {
                                Text(block.text, Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 10.dp),
                                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                } else SelectionContainer {
                    Text(remember(block.text) { chatMarkdown(block.text) }, Modifier.padding(vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        } else if (row.content.isNotEmpty()) SelectionContainer {
            Text(row.content, if (row.role == ChatRole.USER) Modifier.background(colors.primaryContainer,
                MaterialTheme.shapes.medium).padding(12.dp) else Modifier,
                color = if (row.role == ChatRole.USER) colors.onPrimaryContainer else colors.onSurface,
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}

internal data class ChatBlock(val text: String, val code: Boolean, val language: String)

/** Render untrusted Markdown locally. Never load remote images or launch links automatically. */
internal fun chatBlocks(text: String): List<ChatBlock> = buildList {
    var fence: String? = null
    var language = ""
    val lines = mutableListOf<String>()
    fun flush() {
        if (lines.isNotEmpty()) add(ChatBlock(lines.joinToString("\n"), fence != null, language))
        lines.clear()
    }
    for (line in text.lineSequence()) {
        val trimmed = line.trimStart()
        if (fence == null && (trimmed.startsWith("```") || trimmed.startsWith("~~~"))) {
            flush()
            fence = trimmed.takeWhile { it == trimmed.first() }
            language = trimmed.drop(fence.length).trim()
        } else if (fence != null && trimmed.trimEnd() == fence) {
            flush()
            fence = null
            language = ""
        } else lines.add(line)
    }
    flush()
}

private val chatInline = Regex("""`([^`]+)`|\*\*([^*]+)\*\*|\*([^*]+)\*""")

internal fun chatMarkdown(text: String) = buildAnnotatedString {
    text.lineSequence().forEachIndexed { i, raw ->
        if (i > 0) append('\n')
        val marks = raw.takeWhile { it == '#' }
        val heading = marks.length in 1..6 && raw.startsWith("$marks ")
        val line = when {
            heading -> raw.drop(marks.length + 1)
            raw.startsWith("- ") || raw.startsWith("* ") -> "• " + raw.drop(2)
            else -> raw
        }
        if (heading) pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
        var position = 0
        for (match in chatInline.findAll(line)) {
            append(line.substring(position, match.range.first))
            when {
                match.groups[1] != null -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(match.groupValues[1]) }
                match.groups[2] != null -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(match.groupValues[2]) }
                else -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(match.groupValues[3]) }
            }
            position = match.range.last + 1
        }
        append(line.substring(position))
        if (heading) pop()
    }
}
