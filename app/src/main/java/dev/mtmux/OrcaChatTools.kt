package dev.mtmux

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mtmux.orca.ChatAttachment
import kotlinx.coroutines.*

internal fun pickedAttachment(resolver: ContentResolver, uri: Uri): ChatAttachment {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val mime = resolver.getType(uri)
    val image = mime in setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    return checkNotNull(resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
        null, null, null)).use { cursor ->
        check(cursor.moveToFirst())
        val name = checkNotNull(cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
        val size = cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE))
        ChatAttachment(name, size, image) { checkNotNull(resolver.openInputStream(uri)) }
    }
}

@Composable
internal fun ChatAttachmentButton(controller: OrcaChatController) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val draft = controller.draft
    var loading by remember { mutableStateOf(false) }
    var invalid by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch(Dispatchers.Main) {
            loading = true
            val file = withContext(Dispatchers.IO) { runCatching { pickedAttachment(resolver, uri) }.getOrNull() }
            if (controller.problem != R.string.orca_revoked && draft.pending == null) {
                invalid = file == null
                if (file != null) draft.attachment = file
            }
            loading = false
        }
    }
    if (controller.chat?.supportsAttachments == true && controller.chat?.writable == true) {
        AppIconButton(UiSymbol.PLUS, stringResource(R.string.chat_attach), {
            try { picker.launch(arrayOf("*/*")) } catch (_: android.content.ActivityNotFoundException) { invalid = true }
        }, Modifier.testTag("chat-attach"), enabled = draft.pending == null && !controller.writing &&
            draft.attachment == null && !loading, tone = IconTone.PLAIN)
    }
    if (invalid) AppDialog({ invalid = false }, stringResource(R.string.chat_attach),
        body = stringResource(R.string.chat_file_error),
        dismiss = DialogAction(stringResource(R.string.common_close), { invalid = false }))
}

@Composable
internal fun ChatAttachmentRow(controller: OrcaChatController) {
    val draft = controller.draft
    val file = draft.attachment ?: return
    Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        AppIcon(UiSymbol.FILE, modifier = Modifier.size(16.dp))
        Text(file.name, Modifier.weight(1f).padding(horizontal = 8.dp).testTag("chat-picked"),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(android.text.format.Formatter.formatShortFileSize(LocalContext.current, file.size),
            style = MaterialTheme.typography.labelMedium)
        AppIconButton(UiSymbol.CLOSE, stringResource(R.string.chat_remove_attachment), { draft.attachment = null },
            Modifier.testTag("chat-remove-attachment"), enabled = draft.pending == null && !controller.writing)
    }
    if (draft.pending != null && controller.writing) LinearProgressIndicator(
        progress = { controller.uploaded.toFloat() / file.size }, modifier = Modifier.fillMaxWidth())
}

@Composable
internal fun ChatManagement(controller: OrcaChatController, server: String, task: RecentTask, onDeleted: () -> Unit) {
    val live = controller.chat ?: return
    if (!live.writable || (!live.supportsRename && !live.supportsDelete)) return
    val context = LocalContext.current
    var show by remember(live) { mutableStateOf(false) }
    var name by remember(live) { mutableStateOf("") }
    var removing by remember(live) { mutableStateOf(false) }
    val idle = !controller.writing && controller.draft.pending == null && controller.history?.canSend == true
    AppIconButton(UiSymbol.MORE, stringResource(R.string.chat_manage), {
        name = ""
        removing = false
        show = true
    }, Modifier.testTag("chat-manage"), enabled = idle, tone = IconTone.PLAIN)
    if (!show) return
    val cancel = DialogAction(stringResource(R.string.common_cancel), { show = false })
    val target = "$server · ${task.sessionName}\n${task.windowName.substringAfterLast('/')}"
    if (removing) {
        AppDialog({ show = false }, stringResource(R.string.chat_delete),
            body = target + "\n\n" + stringResource(R.string.chat_delete_warn),
            tone = Tone.DANGER, properties = protectedDialogProperties,
            confirm = DialogAction(stringResource(R.string.chat_delete), {
                show = false
                controller.manage(null, onDeleted)
            }, "chat-delete-confirm", enabled = idle, danger = true), dismiss = cancel)
    } else {
        AppDialog({ show = false }, stringResource(R.string.chat_manage), body = target,
            properties = protectedDialogProperties, stacked = true,
            confirm = if (live.supportsRename) DialogAction(stringResource(R.string.chat_rename), {
                show = false
                controller.manage(name.trim()) { Toast.makeText(context, R.string.chat_renamed, Toast.LENGTH_SHORT).show() }
            }, "chat-rename", enabled = idle && name.isNotBlank()) else null,
            extra = if (live.supportsDelete) DialogAction(stringResource(R.string.chat_delete),
                { removing = true }, "chat-delete", enabled = idle, danger = true) else null, dismiss = cancel) {
            if (live.supportsRename) OutlinedTextField(name, {
                if (it.length <= 160 && it.none(Char::isISOControl)) name = it
            }, Modifier.testTag("chat-new-name"), label = { Text(stringResource(R.string.chat_new_name)) }, singleLine = true)
        }
    }
}
