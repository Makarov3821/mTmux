package dev.mtmux

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mtmux.core.*

private val projectTones = listOf(
    0xFF265CB2 to 0xFF92BAFF, 0xFF057362 to 0xFF62DDC3, 0xFF8241A0 to 0xFFD7A1FA,
    0xFF9A5014 to 0xFFFFBA7C, 0xFFAB365F to 0xFFFF9DBC, 0xFF486E1F to 0xFFB5D986
)

@Composable
private fun ProjectBadge(line: OrcaHomeLine, modifier: Modifier = Modifier) {
    val colors = projectTones[line.colorIndex]
    val dark = isDarkScheme()
    val color = Color(if (dark) colors.second else colors.first)
    Text(line.project, modifier.background(color.copy(alpha = if (dark) .16f else .10f), RoundedCornerShape(6.dp))
        .padding(horizontal = 7.dp, vertical = 3.dp), color = color,
        style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
        maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
}

@Composable
internal fun OrcaHomeList(
    lines: List<OrcaHomeLine>, projectView: Boolean, fresh: Boolean, canAttach: Boolean,
    privateMode: Boolean, open: (InventoryItem) -> Unit
) {
    val divider = MaterialTheme.colorScheme.onSurface.copy(alpha = .07f)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val details = stringResource(R.string.orca_session_details)
    var inspecting by remember { mutableStateOf<SessionRef?>(null) }
    for ((index, line) in lines.withIndex()) {
        val item = line.item
        val ref = item.ref
        val chat = ref.kind == SessionKind.CHAT
        val state = if (fresh) item.state else AgentState.UNKNOWN
        val status = stringResource(state.chatLabelRes())
        val accessible = (chat || canAttach) && !item.orphaned && ref.executionHost?.isLocalServer == true
        val icon = if (chat) UiSymbol.CHAT else UiSymbol.TERMINAL
        val kind = stringResource(if (chat) R.string.orca_chat_kind else R.string.orca_terminal_kind)
        val start = lines.getOrNull(index - 1)?.projectKey != line.projectKey
        if (start) {
            HorizontalDivider(color = divider)
            if (projectView) Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, top = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                ProjectBadge(line)
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .combinedClickable(onClick = { if (accessible) open(item) else inspecting = ref },
                onLongClickLabel = details, onLongClick = { inspecting = ref })
            .testTag("orca-${ref.profileId}-${ref.handle ?: ref.stableId}")
            .semantics { stateDescription = status }
            .padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!projectView) Box(Modifier.weight(.29f).padding(end = 8.dp)) { ProjectBadge(line) }
            Text(if (projectView) line.tree else line.compactTree, Modifier.weight(if (projectView) .60f else .40f).padding(end = 6.dp),
                style = MaterialTheme.typography.bodyMedium, color = if (accessible) MaterialTheme.colorScheme.onSurface else muted,
                maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Row(Modifier.weight(if (projectView) .40f else .31f), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                AppIcon(icon, label = kind, modifier = Modifier.size(15.dp),
                    tint = if (chat) MaterialTheme.colorScheme.primary else muted)
                Text(line.agent, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                line.number?.let { Text("· $it", style = MaterialTheme.typography.labelSmall, color = muted, maxLines = 1) }
            }
            if (!accessible) AppIcon(UiSymbol.UNPLUG, stringResource(R.string.orca_unavailable), Modifier.size(15.dp), muted)
            else if (!item.writable) AppIcon(UiSymbol.EYE, stringResource(R.string.orca_mode_view), Modifier.size(15.dp), muted)
            Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                TaskStatusDot(state.toTaskState(), "orca-status-${ref.profileId}-${ref.stableId}", spaceAfter = false)
            }
        }
        if (inspecting == ref) {
            val close = { inspecting = null }
            AppDialog(onDismiss = close, title = details, properties = protectedDialogProperties,
                dismiss = DialogAction(stringResource(R.string.common_close), close)) {
                Text(listOf(line.project, line.tree).distinct().joinToString(" · "), style = MaterialTheme.typography.titleMedium)
                item.workspace?.branch.orcaBranch()?.takeUnless { it == line.tree }?.let { Text(it) }
                Text(listOf(kind, line.agent, status).distinct().joinToString(" · "))
                if (!accessible) Text(stringResource(R.string.orca_unavailable))
                else if (!item.writable) Text(stringResource(R.string.orca_mode_view))
                when {
                    chat && privateMode -> Text(ref.chatLabel())
                    item.title != ref.handle -> Text(if (privateMode) item.title.substringAfterLast('/').substringAfterLast('\\') else item.title)
                }
            }
        }
    }
}
