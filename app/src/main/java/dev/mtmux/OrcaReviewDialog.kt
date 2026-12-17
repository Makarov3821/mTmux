package dev.mtmux

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.mtmux.orca.*
import kotlinx.coroutines.*

@Composable
internal fun ReviewButton(connection: Any, labeled: Boolean = false, review: () -> OrcaReview) {
    var visible by remember(connection) { mutableStateOf(false) }
    val label = stringResource(R.string.orca4_review)
    val tag = Modifier.testTag("orca-review")
    if (labeled) TextButton({ visible = true }, tag) { Text(label) }
    else AppIconButton(UiSymbol.FILE, label, { visible = true }, tag, tone = IconTone.PLAIN)
    if (visible) ReviewDialog(review) { visible = false }
}

@Composable
private fun ReviewDialog(review: () -> OrcaReview, close: () -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    var list by remember { mutableStateOf<WorkspaceChanges?>(null) }
    var selected by remember { mutableStateOf<ChangedFile?>(null) }
    val file = selected
    var result by remember(file, revision) { mutableStateOf<FileChanges?>(null) }
    var problem by remember(file, revision) { mutableStateOf<Int?>(null) }
    var preview by remember(file, revision) { mutableStateOf(false) }
    LaunchedEffect(file, revision) {
        try {
            if (file == null) {
                if (list == null) list = withContext(Dispatchers.IO) { review().changes() }
            } else {
                val snapshot = checkNotNull(list)
                result = withContext(Dispatchers.IO) { review().diff(snapshot, file) }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            problem = if (e is ChangesExpired) R.string.orca4_changed else R.string.orca4_error
        }
    }
    ProtectSensitiveContent()
    val back = { if (file == null) close() else selected = null }
    Dialog(back, properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppIconButton(UiSymbol.BACK, stringResource(R.string.common_back), back, Modifier.testTag("review-back"))
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(file?.path ?: stringResource(R.string.orca4_review), style = MaterialTheme.typography.titleMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val subtitle = if (file != null) stringResource(file.area.label()) else list?.branch
                        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.labelMedium)
                    }
                    AppIconButton(UiSymbol.REFRESH, stringResource(R.string.terminal_retry), {
                        selected = null
                        list = null
                        revision++
                    }, Modifier.testTag("review-refresh"))
                }
                HorizontalDivider()
                val snapshot = list
                val diff = result
                val message = when {
                    problem != null -> problem
                    diff?.limited == true -> R.string.orca4_limited
                    diff?.binary == true -> R.string.orca4_binary
                    diff != null && diff.lines.none { it.kind != LineKind.CONTEXT } -> R.string.orca4_no_text
                    else -> null
                }
                when {
                    message != null -> Text(stringResource(message), Modifier.padding(16.dp))
                    snapshot != null && file == null -> ChangeList(snapshot) { selected = it }
                    file != null && diff != null -> {
                        val deleted = file.status == "deleted"
                        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton({ preview = false }, enabled = preview) { Text(stringResource(R.string.orca4_diff)) }
                            TextButton({ preview = true }, Modifier.testTag("review-preview"), enabled = !preview) {
                                Text(stringResource(if (deleted) R.string.orca4_deleted else R.string.orca4_preview))
                            }
                        }
                        key(preview) { DiffText(diff, preview, deleted) }
                    }
                    else -> LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

private fun ChangeArea.label() = when (this) {
    ChangeArea.STAGED -> R.string.orca4_staged
    ChangeArea.UNSTAGED -> R.string.orca4_unstaged
    ChangeArea.UNTRACKED -> R.string.orca4_untracked
    ChangeArea.CONFLICT -> R.string.orca4_conflict
}

@Composable
private fun ChangeList(snapshot: WorkspaceChanges, onClick: (ChangedFile) -> Unit) {
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize()) {
        if (snapshot.partial) item { Text(stringResource(R.string.orca4_partial), Modifier.padding(16.dp), color = colors.error) }
        else if (snapshot.files.isEmpty()) item { Text(stringResource(R.string.orca4_empty), Modifier.padding(16.dp)) }
        for ((area, files) in snapshot.files.groupBy { it.area }.toSortedMap()) {
            item {
                Text(stringResource(area.label()) + " · ${files.size}", Modifier.fillMaxWidth()
                    .background(colors.surfaceVariant).padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelLarge)
            }
            items(files) { file ->
                Row(Modifier.fillMaxWidth().clickable { onClick(file) }.testTag("review-$area")
                    .padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(listOfNotNull(file.oldPath, file.path).joinToString(" → "), fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodyMedium)
                        Text(stringResource(when (file.status) {
                            "deleted" -> R.string.orca4_removed
                            "added", "untracked" -> R.string.orca4_add
                            "renamed" -> R.string.orca4_rename
                            else -> R.string.orca4_modify
                        }), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                    }
                    file.added?.let { Text(" +$it", color = colors.primary) }
                    file.removed?.let { Text(" −$it", color = colors.error) }
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun DiffText(diff: FileChanges, preview: Boolean, deleted: Boolean) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    val lines = remember(diff, preview) {
        if (!preview) diff.lines else diff.lines.filter { if (deleted) it.before != null else it.after != null }
    }
    val firstEdit = if (preview) 0 else lines.indexOfFirst { it.kind != LineKind.CONTEXT }
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (firstEdit - 3).coerceAtLeast(0))
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize().testTag("review-text").horizontalScroll(scroll), state = state) {
            items(lines) { row ->
                val tone = when {
                    preview || row.kind == LineKind.CONTEXT -> colors.onSurface
                    row.kind == LineKind.REMOVE -> colors.error
                    else -> colors.primary
                }
                val marker = when {
                    preview -> ""
                    row.kind == LineKind.REMOVE -> "−"
                    row.kind == LineKind.ADD -> "+"
                    else -> " "
                }
                val number = if (preview && deleted) row.before else row.after ?: row.before
                Row(Modifier.background(tone.copy(alpha = if (marker.isBlank()) 0f else .1f)).padding(horizontal = 8.dp)) {
                    Text("${number.toString().padStart(5)}  $marker ", color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    Text(row.text, color = tone, softWrap = false, style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace)
                    if (!preview && !row.newline) Text(stringResource(R.string.orca4_eof),
                        style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}
