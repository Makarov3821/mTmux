package dev.mtmux

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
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

@Composable
internal fun OrcaAlertSettings(alerts: OrcaAlerts, hosts: List<ServerProfile>, privateMode: Boolean) {
    if (hosts.isEmpty()) return
    val context = LocalContext.current
    val privacy = remember(context) { PrivacyDisplay(context) }
    BentoCard(title = stringResource(R.string.orca4_alerts)) {
        Text(stringResource(R.string.orca4_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        hosts.forEach { profile -> key(profile.id) {
            val enabled = alerts.enabled(profile.id)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(privacy.label(profile, privateMode), style = MaterialTheme.typography.titleSmall)
                    if (enabled && alerts.offline[profile.id] == true) Text(stringResource(R.string.orca4_retrying),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(enabled, { alerts.enable(profile.id, it) }, Modifier.testTag("orca-alert-switch-${profile.id}"))
            }
        } }
        if (hosts.any { alerts.enabled(it.id) } && Build.VERSION.SDK_INT >= 33) {
            val permission = Manifest.permission.POST_NOTIFICATIONS
            var granted by remember { mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) }
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
            if (!granted) TextButton({ launcher.launch(permission) }) { Text(stringResource(R.string.orca4_notify)) }
        }
    }
}

@Composable
internal fun OrcaInbox(alerts: OrcaAlerts, privateMode: Boolean, open: (String) -> Unit) {
    val context = LocalContext.current
    val privacy = remember(context) { PrivacyDisplay(context) }
    for (alert in alerts.inbox.sortedByDescending { it.approval }) key(alert.token) {
        val label = stringResource(if (alert.approval) R.string.orca4_approval else R.string.orca4_done)
        val chat = if (privateMode) alert.item.ref.chatLabel() else alert.item.title
        val detail = " · ${privacy.label(alert.profile, privateMode)} · $chat"
        val type = if (alert.approval) "approval" else "completed"
        TextButton({ open(alert.token) }, Modifier.testTag("orca-$type-${alert.item.ref.stableId}")) {
            Text(label + detail, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
