package dev.mtmux

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mtmux.orca.*

@Composable
internal fun ChatToolView(tool: ChatTool) {
    val caption = listOfNotNull(tool.state, tool.exitCode?.let { stringResource(R.string.chat_exit, it) })
    if (caption.isNotEmpty()) Text(caption.joinToString(" · "), style = MaterialTheme.typography.labelMedium)
    listOfNotNull(tool.input, tool.output).forEach { value ->
        SelectionContainer {
            Text(value, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant,
                MaterialTheme.shapes.small).padding(8.dp), fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall)
        }
    }
    if (tool.truncated) Text(stringResource(R.string.chat_truncated), style = MaterialTheme.typography.labelSmall)
}

@Composable
internal fun ChatDraftTools(controller: OrcaChatController, request: ChatRequest? = null, onEdit: (String) -> Unit) {
    val token = controller.connectionToken
    val draft = controller.draft
    val target = remember(request) { OrcaChat.operationId() }
    val keyboard = LocalSoftwareKeyboardController.current
    val enabled = controller.active(token, request)
    var quick by remember(token, request) { mutableStateOf(false) }
    fun value() = if (request == null) draft.text else draft.answers[request].orEmpty()
    fun insert(captured: String, key: String, text: String, append: Boolean): Boolean {
        if (!controller.active(captured, request)) return false
        val result = commitVoiceDraft(captured, key, token, target, value(), text, append)
        if (!result.accepted || result.draft.length > 65536) return false
        onEdit(result.draft)
        return true
    }
    AppIconButton(UiSymbol.REPLY, stringResource(R.string.terminal_quick_replies),
        { quick = true }, Modifier.testTag("chat-replies"), enabled = enabled, tone = IconTone.PLAIN)
    if (quick && enabled) QuickReplySheet(onDismiss = { quick = false }, onPick = {
        insert(token, target, it, true)
        quick = false
    })
    key(token, target) {
        VoiceInputControl(Modifier, enabled, token, target, { keyboard?.hide() },
            onOfferDraft = { captured, key, text ->
                val offer = decideVoiceDraftOffer(captured, key, token, target, value(), text)
                when {
                    !controller.active(captured, request) -> VoiceDraftOffer.TARGET_CHANGED
                    offer == VoiceDraftOffer.INSERTED && !insert(captured, key, text, true) -> VoiceDraftOffer.TARGET_CHANGED
                    else -> offer
                }
            }, onCommitDraft = ::insert, onStatus = {})
    }
}

@Composable
internal fun ChatRequests(controller: OrcaChatController, server: String, workspace: String) {
    val history = controller.history ?: return
    val requests = history.requests
    val token = controller.connectionToken
    val draft = controller.draft
    var opened by remember(token) { mutableStateOf<ChatRequest?>(null) }
    val current = opened
    if (current != null && current !in requests) {
        LaunchedEffect(current) { opened = null }
        return
    }
    if (requests.isEmpty() || controller.chat?.writable != true || controller.chat?.supportsRequests != true) {
        Text(stringResource(R.string.chat_desktop), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall)
        return
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        requests.forEachIndexed { index, prompt ->
            FilledTonalButton({ opened = prompt }, enabled = !controller.writing,
                modifier = Modifier.widthIn(max = 300.dp).testTag("chat-request-$index")) {
                Text(stringResource(if (prompt.approval) R.string.chat_request else R.string.chat_question) +
                    " · " + prompt.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (current == null) return
    val uncertain = draft.uncertainAnswer == current
    val text = draft.answers[current].orEmpty()
    var chosen by remember(current) { mutableStateOf<ChatOption?>(null) }
    val persistent = chosen?.intent == "allow_always" || chosen?.id == "always"
    val canAnswer = controller.active(token, current) &&
        (chosen != null || !current.freeTextId.isNullOrBlank() && text.isNotBlank())
    val tool = history.toolFor(current)
    AppDialog(onDismiss = { opened = null }, properties = protectedDialogProperties,
        title = stringResource(if (current.approval) R.string.chat_request else R.string.chat_question),
        dismiss = DialogAction(stringResource(R.string.common_cancel), { opened = null }),
        confirm = if (uncertain) DialogAction(stringResource(R.string.chat_review), {
            draft.uncertainAnswer = null
        }) else DialogAction(stringResource(if (persistent) R.string.chat_always else R.string.chat_submit), {
            if (controller.active(token, current)) {
                controller.answer(current, chosen?.id)
                opened = null
            }
        }, "chat-confirm", enabled = canAnswer, danger = persistent)
    ) {
        Text(server, style = MaterialTheme.typography.titleSmall)
        Text(tool?.cwd ?: workspace, style = MaterialTheme.typography.bodySmall)
        SelectionContainer { Text(current.title, style = MaterialTheme.typography.titleMedium) }
        current.detail?.let { SelectionContainer { Text(it, fontFamily = FontFamily.Monospace) } }
        if (tool != null) ChatToolView(tool)
        if (uncertain) Text(stringResource(R.string.chat_answer_unknown), color = MaterialTheme.colorScheme.error)
        current.options.forEach { option ->
            val selected = chosen == option
            Surface(Modifier.fillMaxWidth().testTag("chat-option-${option.id}")
                .clickable(enabled = !uncertain) { chosen = if (selected) null else option },
                shape = MaterialTheme.shapes.medium,
                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected, onClick = null)
                    Column(Modifier.padding(start = 10.dp)) {
                        Text(option.label)
                        option.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (current.approval) Text(when (option.intent) {
                            "allow_once" -> stringResource(R.string.chat_once)
                            "allow_always" -> stringResource(R.string.chat_permanent)
                            "reject_once" -> stringResource(R.string.chat_reject)
                            else -> option.id
                        }, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        if (persistent) Text(stringResource(R.string.chat_permanent), color = MaterialTheme.colorScheme.error)
        if (!current.freeTextId.isNullOrBlank()) {
            val edit: (String) -> Unit = {
                if (it.length <= 65536) { chosen = null; draft.answers[current] = it }
            }
            OutlinedTextField(text, edit, Modifier.fillMaxWidth().testTag("chat-answer"),
                readOnly = uncertain, maxLines = 5, placeholder = { Text(stringResource(R.string.chat_answer)) })
            if (!uncertain) Row { ChatDraftTools(controller, current, edit) }
        } else if (current.options.isEmpty()) Text(stringResource(R.string.chat_desktop))
    }
}
