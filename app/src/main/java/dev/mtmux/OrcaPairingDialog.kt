package dev.mtmux

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.mtmux.core.*
import dev.mtmux.orca.*
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun OrcaPairingDialog(
    profile: ServerProfile,
    store: ServerProfiles,
    authStore: OrcaAuthStore,
    orcaCache: OrcaInventoryCache,
    warmConnections: WarmConnectionPool<SshClient>,
    privacyDisplay: Boolean,
    onTrustRequired: (HostKeyChallenge) -> Unit,
    onChanged: () -> Unit,
    onDismiss: () -> Unit
) {
    ProtectSensitiveContent()
    val context = LocalContext.current
    val privacy = remember { PrivacyDisplay(context) }
    val pins = remember { context.getSharedPreferences("host-pins", 0) }
    val scope = rememberCoroutineScope()

    var record by remember(profile.id) { mutableStateOf(authStore.record(profile.id)) }
    val routeRev = remember(profile) { store.orcaTargetRevision(profile) }
    val conflicts = remember(profile.id, record) { authStore.conflictingProfiles(profile.id) }

    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<UiText?>(null) }
    var statusError by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<OrcaDiagnosticReport?>(null) }
    var showImport by remember { mutableStateOf(false) }
    var offerUrl by remember { mutableStateOf("") }
    var confirmRevoke by remember { mutableStateOf(false) }
    var activeClient by remember { mutableStateOf<SshClient?>(null) }

    DisposableEffect(Unit) {
        onDispose { activeClient?.cancel() }
    }

    suspend fun <T> withSsh(block: (SshClient) -> T): T {
        val key = store.connectionRevision(profile)
        val pooled = warmConnections.take(key)
        val client = pooled ?: SshClient(object : PinStore {
            override fun get(endpoint: String) = pins.getString(endpoint, null)
        })
        activeClient = client
        var ok = false
        try {
            val result = withContext(Dispatchers.IO) {
                if (pooled != null) client.reportReuse() else client.connect(store.login(profile))
                block(client)
            }
            ok = true
            return result
        } finally {
            activeClient = null
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                if (ok && client.isReusable() && store.connectionRevision(profile) == key) {
                    warmConnections.put(key, client)
                } else {
                    client.close()
                }
            }
        }
    }

    fun register(ssh: SshClient, port: Int, runtime: String, version: String, offer: MobileOffer): OrcaAuthRecord {
        val client = MobileClient(ssh, port, runtime)
        val device = client.register(offer)
        val saved = try {
            authStore.save(profile.id, runtime, port, version, device, "")
        } catch (err: Exception) {
            // Roll back only the just-registered fixture/device, never an unrelated pairing.
            runCatching { OrcaDiscovery.revokeDevice(ssh, profile.orcaCliPath, profile.orcaDataDir, device.id, runtime) }
            throw err
        }
        orcaCache.clear(profile.id)
        store.forgetOrca(profile.id)
        val stored = checkNotNull(authStore.loadDevice(profile.id, saved.authGeneration))
        val authenticatedVersion = client.connected(stored) {
            it.call("status.get").jsonObject.getValue("appVersion").jsonPrimitive.content
        }
        return authStore.confirmRoute(saved, port, routeRev, runtime, authenticatedVersion)
    }

    fun verifyRoute(current: OrcaAuthRecord) {
        if (busy) return
        busy = true
        statusText = null
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                withSsh { ssh ->
                    val discovered = if (profile.orcaPort in 1..65535) null
                        else OrcaDiscovery.discover(ssh, profile.orcaCliPath, profile.orcaDataDir)
                    val port = if (discovered == null) profile.orcaPort else checkNotNull(discovered.port)
                    val device = checkNotNull(authStore.loadDevice(profile.id, current.authGeneration))
                    val runtime = discovered?.runtimeId ?: current.runtimeId
                    val (actual, version) = try {
                        MobileClient(ssh, port, runtime).connected(device) {
                            runtime to it.call("status.get").jsonObject.getValue("appVersion").jsonPrimitive.content
                        }
                    } catch (changed: OrcaRuntimeChangedException) {
                        // With discovery the advertised and authenticated IDs must agree.
                        if (discovered != null) throw changed
                        changed.runtimeId to changed.appVersion
                    }
                    val confirmed = authStore.confirmRoute(current, port, routeRev, actual, version)
                    orcaCache.clear(profile.id)
                    store.forgetOrca(profile.id)
                    confirmed
                }
            }.onSuccess {
                record = it
                statusText = uiText(R.string.orca_auth_paired_ok)
                statusError = false
                onChanged()
            }.onFailure {
                if (it is HostKeyRejected) {
                    onDismiss()
                    onTrustRequired(it.challenge)
                } else {
                    record = authStore.record(profile.id)
                    statusError = true
                    statusText = errorText(it)
                }
            }
            busy = false
        }
    }

    fun runPairAuto() {
        if (busy) return
        busy = true; statusText = null; statusError = false
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                withSsh { ssh ->
                    val discovered = OrcaDiscovery.discover(
                        ssh = ssh,
                        cliPath = profile.orcaCliPath,
                        dataDir = profile.orcaDataDir,
                        configuredPort = profile.orcaPort
                    )
                    if (!discovered.canAutoPairLoopback) {
                        throw IllegalStateException("NOT_LOOPBACK")
                    }
                    val port = checkNotNull(discovered.port)
                    val offer = OrcaDiscovery.createMobileOffer(
                        ssh = ssh,
                        cliPath = profile.orcaCliPath,
                        dataDir = profile.orcaDataDir,
                        expectedPort = port,
                        expectedRuntime = discovered.runtimeId
                    )
                    register(ssh, port, discovered.runtimeId, discovered.appVersion, offer)
                }
            }.onSuccess { saved ->
                record = saved
                statusText = uiText(R.string.orca_auth_paired_ok)
                statusError = false
                onChanged()
            }.onFailure { err ->
                record = authStore.record(profile.id)
                if (err is HostKeyRejected) {
                    onDismiss()
                    onTrustRequired(err.challenge)
                } else {
                    statusError = true
                    statusText = if (err.message == "NOT_LOOPBACK") {
                        uiText(R.string.orca_auth_not_loopback)
                    } else {
                        errorText(err)
                    }
                }
            }
            busy = false
        }
    }

    fun runImportOffer() {
        if (busy || offerUrl.isBlank()) return
        busy = true; statusText = null; statusError = false
        val pasted = offerUrl.trim()
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                val offer = MobileOffer.fromPairingUrl(pasted)
                withSsh { ssh ->
                    val port = profile.orcaPort.takeIf { it in 1..65535 }
                        ?: checkNotNull(OrcaDiscovery.discover(ssh, profile.orcaCliPath, profile.orcaDataDir).port)
                    val (runtime, version) = MobileClient.inspectInvitation(ssh, port, offer)
                    register(ssh, port, runtime, version, offer)
                }
            }.onSuccess { saved ->
                record = saved
                offerUrl = ""
                showImport = false
                statusText = uiText(R.string.orca_auth_paired_ok)
                statusError = false
                onChanged()
            }.onFailure { err ->
                record = authStore.record(profile.id)
                if (err is HostKeyRejected) {
                    onDismiss()
                    onTrustRequired(err.challenge)
                } else {
                    statusError = true
                    statusText = errorText(err)
                }
            }
            busy = false
        }
    }

    fun runDiagnostics() {
        if (busy) return
        busy = true; statusText = uiText(R.string.orca_diag_running); statusError = false
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                withSsh { ssh ->
                    OrcaDiscovery.diagnose(ssh, profile.orcaCliPath, profile.orcaDataDir, profile.orcaPort)
                }
            }.onSuccess { diag ->
                report = diag
                statusText = null
            }.onFailure { err ->
                record = authStore.record(profile.id)
                if (err is HostKeyRejected) {
                    onDismiss()
                    onTrustRequired(err.challenge)
                } else {
                    statusError = true
                    statusText = errorText(err)
                }
            }
            busy = false
        }
    }

    suspend fun clearAuthorization(expected: OrcaAuthRecord) {
        withContext(Dispatchers.IO) {
            authStore.clearLocal(profile.id, orcaCache, expected.authGeneration)
            store.forgetOrca(profile.id)
        }
        record = null
        onChanged()
    }

    fun runRevokeOnServer() {
        val current = record ?: return
        if (busy) return
        busy = true; confirmRevoke = false; statusText = null; statusError = false
        scope.launch(Dispatchers.Main.immediate) {
            val outcome = runCatching {
                withSsh { ssh ->
                    check(current.verifiedRouteRevision == routeRev)
                    OrcaDiscovery.revokeDevice(ssh, profile.orcaCliPath, profile.orcaDataDir,
                        current.deviceId, current.runtimeId)
                }
            }.getOrElse { err ->
                record = authStore.record(profile.id)
                if (err is HostKeyRejected) {
                    onDismiss()
                    onTrustRequired(err.challenge)
                    busy = false
                    return@launch
                }
                OrcaRevokeOutcome.FAILED
            }
            statusError = outcome != OrcaRevokeOutcome.REVOKED
            if (statusError) {
                statusText = uiText(R.string.orca_revoke_unconfirmed)
            } else {
                runCatching { clearAuthorization(current) }
                    .onSuccess { statusText = uiText(R.string.orca_auth_revoked_both) }
                    .onFailure {
                        statusError = true
                        statusText = errorText(it)
                    }
            }
            busy = false
        }
    }

    AppDialog(
        onDismiss = { if (!busy) onDismiss() },
        properties = protectedDialogProperties,
        title = "${stringResource(R.string.orca_auth_title)} · ${privacy.label(profile, privacyDisplay)}",
        icon = UiSymbol.SERVER,
        tone = Tone.ACCENT,
        dismiss = DialogAction(stringResource(R.string.common_close), onDismiss, enabled = !busy)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val rec = record
            if (rec != null) {
                val summary = "${rec.appVersion.ifEmpty { "v?" }} · ${privacy.maskEndpoint(rec.port, privacyDisplay)} · ${rec.deviceId.take(8)}"
                NoticeStrip(stringResource(R.string.orca_auth_paired, summary), Tone.ACCENT, UiSymbol.SHIELD)
                if (!rec.revoked && rec.verifiedRouteRevision != routeRev) {
                    NoticeStrip(stringResource(R.string.orca_route_changed), Tone.WARNING, UiSymbol.ALERT)
                    FilledTonalButton(onClick = { verifyRoute(rec) }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().testTag("orca-verify-route")) {
                        Text(stringResource(R.string.orca_verify_route))
                    }
                }
                if (rec.revoked) {
                    NoticeStrip(stringResource(R.string.orca_revoked), Tone.DANGER, UiSymbol.SHIELD_ALERT)
                }
                if (conflicts.isNotEmpty()) {
                    NoticeStrip(stringResource(R.string.orca_identity_conflict), Tone.DANGER, UiSymbol.ALERT_CIRCLE)
                }
            } else {
                NoticeStrip(stringResource(R.string.orca_auth_unpaired), Tone.NEUTRAL, UiSymbol.INFO)
            }

            statusText?.let {
                NoticeStrip(it.string(), if (statusError) Tone.DANGER else Tone.ACCENT, if (statusError) UiSymbol.ALERT_CIRCLE else UiSymbol.CHECK)
            }

            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }

            Button(
                onClick = { runPairAuto() },
                enabled = !busy && (rec == null || rec.revoked),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("orca-pair-auto")
            ) {
                Text(stringResource(R.string.orca_auth_pair_auto))
            }

            FilledTonalButton(
                onClick = { showImport = !showImport },
                enabled = !busy && (rec == null || rec.revoked),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("orca-import-toggle")
            ) {
                Text(stringResource(R.string.orca_auth_import_offer))
            }

            if (showImport && (rec == null || rec.revoked)) {
                OutlinedTextField(
                    value = offerUrl,
                    onValueChange = { offerUrl = it },
                    placeholder = { Text(stringResource(R.string.orca_auth_offer_hint)) },
                    singleLine = true,
                    shape = appFieldShape,
                    colors = appFieldColors(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().testTag("orca-offer-input")
                )
                Button(
                    onClick = { runImportOffer() },
                    enabled = !busy && offerUrl.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().testTag("orca-import-submit")
                ) {
                    Text(stringResource(R.string.common_save))
                }
            }

            FilledTonalButton(
                onClick = { runDiagnostics() },
                enabled = !busy,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().testTag("orca-run-diag")
            ) {
                Text(stringResource(R.string.orca_diag_run))
            }

            report?.let { diag ->
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        diag.checks.forEach { check ->
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(check.key, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold))
                                Text(
                                    "${check.status} · ${check.detail}",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    color = when (check.status) {
                                        "ok" -> StatusColors.ready()
                                        "warn" -> StatusColors.running()
                                        "failed" -> StatusColors.attention()
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }
                    }
                }
            }

            if (rec != null) {
                HorizontalDivider()
                TextButton(
                    onClick = {
                        busy = true
                        scope.launch(Dispatchers.Main.immediate) {
                            runCatching { clearAuthorization(rec) }.onFailure {
                                statusError = true
                                statusText = errorText(it)
                            }.onSuccess { statusText = null }
                            busy = false
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("orca-remove-local")
                ) {
                    Text(stringResource(R.string.orca_auth_remove_local))
                }
                TextButton(
                    onClick = { confirmRevoke = true },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("orca-revoke-server")
                ) {
                    Text(stringResource(R.string.orca_auth_revoke_server), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }

    if (confirmRevoke) {
        AppDialog(
            onDismiss = { confirmRevoke = false },
            properties = protectedDialogProperties,
            title = stringResource(R.string.orca_auth_revoke_server),
            body = stringResource(R.string.orca_auth_revoke_confirm),
            icon = UiSymbol.SHIELD_ALERT,
            tone = Tone.DANGER,
            confirm = DialogAction(stringResource(R.string.orca_auth_revoke_server), { runRevokeOnServer() }, tag = "orca-confirm-revoke", danger = true),
            dismiss = DialogAction(stringResource(R.string.common_cancel), { confirmRevoke = false })
        )
    }
}
