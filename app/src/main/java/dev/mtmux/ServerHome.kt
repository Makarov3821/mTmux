package dev.mtmux

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mtmux.core.*
import dev.mtmux.orca.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private data class HomeRow(val snapshot: ServerSnapshot? = null, val refreshing: Boolean = false,
                           val progress: UiText = uiText(R.string.home_refreshing), val error: UiText? = null, val challenge: HostKeyChallenge? = null)
private data class OrcaRow(val snapshot: InventorySnapshot? = null, val state: BackendConnectionState = BackendConnectionState.DISABLED,
                           val refreshing: Boolean = false, val error: UiText? = null, val identityConflict: Boolean = false, val canCreate: Boolean = false, val canAttach: Boolean = true,
                           val canStartChat: Boolean = false)
private fun OrcaRow.isFresh(now: Long) = state == BackendConnectionState.READY && error == null &&
    snapshot != null && !AutomaticRefreshPolicy.intervalElapsed(snapshot.updatedAt, maxOf(now, snapshot.updatedAt))

private fun InventoryItem.matchesOrcaSearch(query: String): Boolean =
    listOfNotNull(title, subtitle, ref.agent, workspace?.name, workspace?.projectName, workspace?.branch)
        .any { it.contains(query, ignoreCase = true) }

private data class PendingHomeRefresh(val profile: ServerProfile, val automatic: Boolean, val verifyFingerprint: Boolean, val forceInterval: Boolean)

private class HomeRefresh {
    val opening = java.util.concurrent.atomic.AtomicBoolean(false)
    val finished = CompletableDeferred<Unit>()
    var key: String? = null
    var handedOff: SshClient? = null // Main-thread ownership after all probe workers have drained.
    var verifyFingerprint = false
}

@Composable fun ServerHome(warmConnections: WarmConnectionPool<SshClient>, openSettings: Boolean = false, privacyDisplay: Boolean, onPrivacyDisplay: (Boolean) -> Unit, refreshOnEntry: Boolean, refreshProfileOnEntry: String? = null, onEntryHandled: () -> Unit, onOpen: (ServerProfile, RecentTask?, SshClient?) -> Unit,
                          onPreferences: (Int,Float,Boolean) -> Unit,
                          appearance: AppAppearance, onAppearance: (AppAppearance) -> Unit, palette: AppPalette, onPalette: (AppPalette) -> Unit,
                          onOrcaCleared: (String) -> Unit = {},
                          onOpenOrca: (ServerProfile, InventoryItem) -> Unit = { _, _ -> },
                          reminders: @Composable () -> Unit = {},
                          reminderSettings: @Composable (List<ServerProfile>) -> Unit = {}) {
    val context = LocalContext.current
    val privacySettings = remember { PrivacyDisplay(context) }
    val store = remember { ServerProfiles(context) }; val cache = remember { ServerCache(context) }
    val orcaAuth = remember { OrcaAuthStore(context) }; val orcaCache = remember { OrcaInventoryCache(context) }
    val backendRegistry = remember { BackendRegistry() }
    val doctorCache = remember { TmuxDoctorStore(context) }
    var doctorRevision by remember { mutableIntStateOf(0) }
    var orcaAuthRevision by remember { mutableIntStateOf(0) }
    val organization = remember { ServerOrganization(context) }
    var folders by remember { mutableStateOf(organization.folders()) }
    var query by rememberSaveable { mutableStateOf("") }
    var statusFilter by rememberSaveable { mutableStateOf("all") }
    var projectView by rememberSaveable { mutableStateOf(false) }
    var sort by remember { mutableStateOf(organization.sort()) }
    var sortMenu by remember { mutableStateOf(false) }
    var folderMenu by remember { mutableStateOf<String?>(null) }
    var folderDialog by remember { mutableStateOf(false) }
    var editingFolder by remember { mutableStateOf<ServerFolder?>(null) }
    var folderName by remember { mutableStateOf("") }
    var folderError by remember { mutableStateOf<UiText?>(null) }
    var deletingFolder by remember { mutableStateOf<ServerFolder?>(null) }
    var movingServer by remember { mutableStateOf<ServerProfile?>(null) }
    var organizationRevision by remember { mutableIntStateOf(0) }
    val folderCollapsed = remember { mutableStateMapOf<String, Boolean>() }
    fun folderEdit(folder: ServerFolder?) { editingFolder=folder;folderName=folder?.name.orEmpty();folderError=null;folderDialog=true }
    val pins = remember { context.getSharedPreferences("host-pins",0) }
    val settings = remember { context.getSharedPreferences("terminal-settings",0) }
    var profiles by remember { mutableStateOf(store.all()) }
    val rows = remember { mutableStateMapOf<String, HomeRow>() }
    val orcaRows = remember { mutableStateMapOf<String, OrcaRow>() }
    val collapsed = remember { mutableStateMapOf<String, Boolean>() }
    val expandedWindows = remember { mutableStateMapOf<String, Boolean>() }
    val scope = rememberCoroutineScope(); val limit = remember { Semaphore(2) }
    val orcaLimit = remember { Semaphore(3) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val pendingRefreshes = remember { linkedMapOf<String, PendingHomeRefresh>() }
    val clients = remember { java.util.concurrent.ConcurrentHashMap.newKeySet<SshClient>() }
    val jobs = remember { mutableMapOf<String, Job>() }
    val orcaJobs = remember { mutableMapOf<String, Job>() }
    val revisions = remember { mutableMapOf<String, Int>() }
    val orcaRevisions = remember { mutableMapOf<String, Int>() }
    val refreshes = remember { mutableMapOf<String, HomeRefresh>() }
    var opening by remember { mutableStateOf<String?>(null) }
    var openingJob by remember { mutableStateOf<Job?>(null) }
    // Keep the settings page across an in-app language switch (Activity recreation).
    // After an in-app language switch the Activity is recreated; return to Settings.
    var page by remember { mutableStateOf(if (openSettings) "settings" else "home") }
    var edit by remember { mutableStateOf<ServerProfile?>(null) }
    var menu by remember { mutableStateOf<String?>(null) }
    var delete by remember { mutableStateOf<ServerProfile?>(null) }
    var trust by remember { mutableStateOf<Pair<ServerProfile,HostKeyChallenge>?>(null) }
    var creatingTmux by remember { mutableStateOf<ServerProfile?>(null) }
    var startingChat by remember { mutableStateOf<Pair<ServerProfile, List<WorkspaceRef>>?>(null) }
    var creatingOrca by remember { mutableStateOf<Pair<ServerProfile, List<WorkspaceRef>>?>(null) }
    var doctorInvitation by remember { mutableStateOf<ServerProfile?>(null) }
    var doctorProfile by remember { mutableStateOf<ServerProfile?>(null) }
    var orcaDialogProfile by remember { mutableStateOf<ServerProfile?>(null) }
    var doctorForCreate by remember { mutableStateOf(false) }
    val currentPage by rememberUpdatedState(page)
    var message by remember { mutableStateOf<UiText?>(null) }
    var pullRefreshing by remember { mutableStateOf(false) }
    var pullJob by remember { mutableStateOf<Job?>(null) }
    var font by remember { mutableIntStateOf(settings.getInt("fontSize",14)) }
    var speed by remember { mutableFloatStateOf(savedScrollSpeed(settings)) }
    var touch by remember { mutableStateOf(settings.getBoolean("remoteTouch",true)) }
    fun preferences() { settings.edit().putInt("fontSize",font).putFloat("scrollSensitivity",speed).putBoolean("remoteTouch",touch).apply(); onPreferences(font,speed,touch) }
    fun refreshOrca(profile: ServerProfile, automatic: Boolean = false, forceInterval: Boolean = false) {
        if (!profile.enableOrca) {
            orcaJobs.remove(profile.id)?.cancel()
            backendRegistry.unregister(profile.id, BackendKind.ORCA)
            orcaRows.remove(profile.id)
            return
        }
        val routeRev = store.orcaTargetRevision(profile)
        val record = orcaAuth.record(profile.id)
        val authGen = orcaAuth.generation(profile.id)
        val cached = orcaRows[profile.id]?.snapshot
        val localConflicts = orcaAuth.conflictingProfiles(profile.id)
        if (record == null) {
            orcaRows[profile.id] = OrcaRow(state = BackendConnectionState.PAIRING_REQUIRED)
            return
        }
        if (record.revoked) {
            orcaRows[profile.id] = OrcaRow(null, BackendConnectionState.REVOKED, error = uiText(R.string.orca_revoked), identityConflict = localConflicts.isNotEmpty())
            return
        }
        if (record.verifiedRouteRevision != routeRev) {
            orcaRows[profile.id] = OrcaRow(null, BackendConnectionState.PAIRING_REQUIRED, error = uiText(R.string.orca_route_changed), identityConflict = localConflicts.isNotEmpty())
            return
        }
        if (orcaRows[profile.id]?.state == BackendConnectionState.IDLE_STOPPED && automatic && !forceInterval) return
        if (automatic && !AutomaticRefreshPolicy.allowsRefresh(
                folderCollapsed = organization.folderOf(profile.id)?.let { organization.collapsed(it) } == true,
                intervalElapsed = orcaCache.shouldRefresh(profile.id, routeRev),
                forceInterval = forceInterval
            )) return
        if (orcaRows[profile.id]?.refreshing == true) return

        val rev = (orcaRevisions[profile.id] ?: 0) + 1
        orcaRevisions[profile.id] = rev
        orcaRows[profile.id] = OrcaRow(orcaRows[profile.id]?.snapshot ?: cached, BackendConnectionState.SYNCING, refreshing = true, identityConflict = localConflicts.isNotEmpty())
        orcaJobs[profile.id] = scope.launch(Dispatchers.Main.immediate) {
            orcaLimit.withPermit {
                val connectionKey = store.connectionRevision(profile)
                val device = runCatching { withContext(Dispatchers.IO) { orcaAuth.loadDevice(profile.id, authGen) } }.getOrNull()
                if (device == null) {
                    if (orcaRevisions[profile.id] == rev) {
                        orcaRows[profile.id] = OrcaRow(state = BackendConnectionState.PAIRING_REQUIRED)
                    }
                    return@withPermit
                }
                orcaCache.markAttempt(profile.id, routeRev)
                val backend = OrcaSessionBackend(
                    profileId = profile.id,
                    registry = backendRegistry,
                    loadTarget = {
                        if (orcaAuth.generation(profile.id) != authGen) null
                        else OrcaTargetConfig(profile.id, record.port, record.runtimeId, device)
                    },
                    acquireSsh = {
                        withContext(Dispatchers.IO) {
                            val pooled = warmConnections.take(connectionKey)
                            val client = pooled ?: SshClient(object : PinStore {
                                override fun get(endpoint: String) = pins.getString(endpoint, null)
                            })
                            clients.add(client)
                            try {
                                currentCoroutineContext().ensureActive()
                                if (pooled != null) client.reportReuse()
                                else client.connect(store.login(profile))
                                client
                            } catch (err: Exception) {
                                clients.remove(client)
                                client.close()
                                throw err
                            }
                        }
                    },
                    releaseSsh = { ssh, reusable ->
                        withContext(NonCancellable + Dispatchers.IO) {
                            clients.remove(ssh)
                            if (reusable && store.all().any { it.id == profile.id && store.connectionRevision(it) == connectionKey }) {
                                warmConnections.put(connectionKey, ssh)
                            } else {
                                ssh.close()
                            }
                        }
                    }
                )
                backendRegistry.register(backend)
                val outcome = runCatching { withContext(Dispatchers.IO) { backend.refresh() } }
                if (orcaRevisions[profile.id] != rev) return@withPermit
                if (orcaAuth.generation(profile.id) != authGen) {
                    orcaRows[profile.id] = OrcaRow(state = BackendConnectionState.PAIRING_REQUIRED)
                    return@withPermit
                }
                outcome.onSuccess {
                    val snap = backend.observeInventory().let { flow ->
                        var latest: InventorySnapshot? = null
                        if (flow is kotlinx.coroutines.flow.StateFlow<InventorySnapshot?>) latest = flow.value
                        latest
                    }
                    if (snap != null) {
                        val conflict = snap.identityConflict || orcaAuth.conflictingProfiles(profile.id).isNotEmpty()
                        val prior = orcaRows[profile.id]?.snapshot
                        val stamped = snap.copy(identityConflict = conflict,
                            items = snap.items.map { it.copy(ref = it.ref.copy(authGeneration = authGen)) })
                        if (snap.complete) {
                            withContext(Dispatchers.IO) {
                                runCatching { orcaCache.writeIfCurrent(profile.id, authGen, { orcaAuth.generation(profile.id) }, stamped) }
                            }
                        }
                        if (orcaRevisions[profile.id] != rev || orcaAuth.generation(profile.id) != authGen) return@withPermit
                        val handles = stamped.items.mapTo(hashSetOf()) { it.ref.kind to (it.ref.handle ?: it.ref.stableId) }
                        val visible = if (snap.complete || prior == null) stamped else stamped.copy(
                            items = stamped.items + prior.items.filterNot { old ->
                                (old.ref.kind to (old.ref.handle ?: old.ref.stableId)) in handles
                            }.map { it.copy(state = AgentState.UNKNOWN, writable = false) }
                        )
                        orcaRows[profile.id] = OrcaRow(visible, BackendConnectionState.READY, identityConflict = conflict,
                            canStartChat = backend.capabilities.value.nativeChat && !conflict && snap.complete &&
                                snap.serverVersion in dev.mtmux.orca.OrcaInventory.VERIFIED_VERSIONS &&
                                "agent-session.create-options.v1" in backend.capabilities.value.supported,
                            canCreate = backend.capabilities.value.terminalCreate, canAttach = backend.capabilities.value.terminalAttach)
                    } else {
                        orcaRows[profile.id] = OrcaRow(cached, backend.connectionState.value, refreshing = false)
                    }
                }.onFailure { err ->
                    if (err is CancellationException || (err is CodedError && err.code == ErrorCode.CANCELLED)) return@withPermit
                    val state = backend.connectionState.value
                    if (err is OrcaAuthRejectedException) {
                        val revoked = withContext(Dispatchers.IO) {
                            orcaAuth.markRevoked(profile.id, authGen, orcaCache).also { if (it) store.forgetOrca(profile.id) }
                        }
                        if (!revoked || orcaRevisions[profile.id] != rev) return@withPermit
                        onOrcaCleared(profile.id)
                        orcaRows[profile.id] = OrcaRow(null, BackendConnectionState.REVOKED, error = uiText(R.string.orca_revoked))
                        return@withPermit
                    }
                    val errText = when (state) {
                        BackendConnectionState.INCOMPATIBLE -> uiText(R.string.orca_incompatible)
                        BackendConnectionState.IDLE_STOPPED -> uiText(R.string.orca_idle_stopped)
                        BackendConnectionState.SERVICE_UNAVAILABLE -> uiText(R.string.orca_unavailable)
                        else -> errorText(err)
                    }
                    orcaRows[profile.id] = OrcaRow(orcaRows[profile.id]?.snapshot ?: cached, state, refreshing = false, error = errText, identityConflict = localConflicts.isNotEmpty())
                }
            }
        }
    }
    fun refresh(profile: ServerProfile, automatic: Boolean = false, verifyFingerprint: Boolean = false, forceInterval: Boolean = false) {
        if (profile.enableOrca && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            refreshOrca(profile, automatic = automatic, forceInterval = forceInterval)
        } else if (!profile.enableOrca) {
            orcaJobs.remove(profile.id)?.cancel()
            backendRegistry.unregister(profile.id, BackendKind.ORCA)
            orcaRows.remove(profile.id)
        }
        if (!profile.enableTmux) {
            rows.remove(profile.id)
            return
        }
        if (automatic && (doctorInvitation?.id == profile.id || doctorProfile?.id == profile.id)) return
        if (automatic && doctorCache.blocked(profile.id,store.connectionRevision(profile),System.currentTimeMillis())) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            val previous = pendingRefreshes[profile.id]?.takeIf { it.profile == profile }
            pendingRefreshes[profile.id] = PendingHomeRefresh(profile,
                automatic && (previous?.automatic ?: true), verifyFingerprint || previous?.verifyFingerprint == true,
                forceInterval || previous?.forceInterval == true)
            return
        }
        if (automatic && !AutomaticRefreshPolicy.allowsRefresh(
                folderCollapsed = organization.folderOf(profile.id)?.let { organization.collapsed(it) } == true,
                intervalElapsed = cache.shouldRefresh(profile), forceInterval = forceInterval)) return
        if (rows[profile.id]?.refreshing == true) {
            if (verifyFingerprint) refreshes[profile.id]?.verifyFingerprint = true
            return
        }
        rows[profile.id] = HomeRow(rows[profile.id]?.snapshot ?: cache.read(profile), refreshing = true)
        val revision = (revisions[profile.id] ?: 0) + 1
        revisions[profile.id] = revision
        val traceAttempt = DebugLog.nextAttempt()
        val refresh = HomeRefresh()
        refresh.verifyFingerprint = verifyFingerprint
        refreshes[profile.id] = refresh
        jobs[profile.id] = scope.launch {
            try {
                limit.withPermit {
                    val connectionKey = store.connectionRevision(profile)
                    refresh.key = connectionKey
                    val pooled = warmConnections.take(connectionKey)
                    val connection = pooled ?: SshClient(object : PinStore { override fun get(endpoint: String) = pins.getString(endpoint,null) })
                    connection.observe { DebugLog.connectionTrace(DebugLog.Owner.REFRESH, profile.id.hashCode(), it, traceAttempt) }
                    var retain = false
                    var partial: ServerSnapshot? = rows[profile.id]?.snapshot
                    clients.add(connection)
                    try {
                        DebugLog.event(DebugLog.Event.REFRESH,profile.id.hashCode(),if(automatic) 1 else 0)
                        cache.markAttempt(profile)
                        val discovered = withContext(Dispatchers.IO) {
                            if (pooled != null) connection.reportReuse()
                            else connection.connect(store.login(profile)) { progress ->
                                DebugLog.stage(progress,profile.id.hashCode())
                                scope.launch { if (revisions[profile.id] == revision && rows[profile.id]?.refreshing == true) rows[profile.id] = rows[profile.id]!!.copy(progress=progressText(progress)) }
                            }
                            scope.launch { if (revisions[profile.id] == revision && rows[profile.id]?.refreshing == true) rows[profile.id] = rows[profile.id]!!.copy(progress=uiText(R.string.home_reading_tmux)) }
                            val hostKey = pins.getString(profile.trustEndpoint(),null) ?: throw AppError(R.string.home_verify_fingerprint)
                            val collected = linkedMapOf<String, TaskProbe.Snapshot>()
                            fun publish(progress: UiText) {
                                val tasks = collected.values.toList().recentTasks(profile, hostKey)
                                // Only completed reads replace colors; listing never renews their age.
                                val snapshot = mergeTaskSnapshot(partial, tasks, emptyMap())
                                partial = snapshot
                                scope.launch {
                                    if (revisions[profile.id] == revision && rows[profile.id]?.refreshing == true &&
                                        store.all().firstOrNull { it.id == profile.id } == profile) {
                                        rows[profile.id] = rows[profile.id]!!.copy(snapshot = snapshot, progress = progress)
                                    }
                                }
                            }
                            var completed = 0
                            val snapshots = connection.discoverTaskSnapshots(profile.path, stopRequested = { refresh.opening.get() }, onListed = { listed ->
                                DebugLog.event(DebugLog.Event.REFRESH_LIST, profile.id.hashCode(), listed.size)
                                listed.forEach { collected[it.binding.identity] = it }
                                publish(uiText(R.string.home_reading_tmux))
                            }) { batch ->
                                DebugLog.event(DebugLog.Event.REFRESH_BATCH,profile.id.hashCode(),batch.size)
                                batch.forEach { snapshot ->
                                    collected.entries.removeAll { it.key != snapshot.binding.identity && it.value.binding.target == snapshot.binding.target }
                                    collected[snapshot.binding.identity] = snapshot
                                }
                                partial = mergeTaskSnapshot(partial, collected.values.toList().recentTasks(profile, hostKey),
                                    batch.associate { it.binding.identity to it.state })
                                completed += batch.size
                                publish(UiText.Plural(R.plurals.home_read_states, completed))
                            }
                            mergeTaskSnapshot(partial, snapshots.recentTasks(profile, hostKey), emptyMap())
                        }
                        ensureActive()
                        if (revisions[profile.id] != revision) return@withPermit
                        if (store.all().firstOrNull { it.id == profile.id } == profile) {
                            DebugLog.event(DebugLog.Event.REFRESH_DONE,profile.id.hashCode(),discovered.tasks.size)
                            rows[profile.id] = HomeRow(cache.write(profile,discovered))
                            if(store.connectionRevision(profile)==connectionKey) {
                                doctorCache.save(profile.id,connectionKey,TmuxDoctorReport(mapOf("path.status" to "ok")),false)
                                doctorRevision++
                            }
                            retain = store.connectionRevision(profile) == connectionKey
                        } else { rows.remove(profile.id) }
                    } catch (error: Exception) {
                        if (error is CancellationException || (error is CodedError && error.code == ErrorCode.CANCELLED)) {
                            DebugLog.event(DebugLog.Event.REFRESH_CANCELLED, profile.id.hashCode())
                            throw CancellationException("refresh cancelled", error)
                        }
                        if (revisions[profile.id] != revision) return@withPermit
                        DebugLog.event(DebugLog.Event.REFRESH_FAILED,profile.id.hashCode(),error=error)
                        if(error is CodedError && error.code==ErrorCode.TMUX_UNAVAILABLE && store.connectionRevision(profile)==connectionKey) {
                            doctorCache.save(profile.id,connectionKey,TmuxDoctorReport(mapOf("path.status" to "failed")),false)
                            doctorRevision++
                        }
                        val challenge = (error as? HostKeyRejected)?.challenge
                        if (refresh.verifyFingerprint && challenge != null && currentPage == "home") trust = profile to challenge
                        rows[profile.id] = HomeRow(runCatching {cache.clearTaskStates(profile)}.getOrNull() ?: rows[profile.id]?.snapshot, error = when {
                            challenge != null -> uiText(if (challenge.changed) R.string.home_host_key_changed else R.string.home_needs_fingerprint)
                            else -> errorText(error)
                        }, challenge = challenge)
                    } finally {
                        val active = isActive && revisions[profile.id] == revision
                        withContext(NonCancellable) {
                            val transfer = retain && active && refresh.opening.get() && connection.isReusable()
                            if (transfer) {
                                // No suspension between deciding ownership and publishing the handoff.
                                refresh.handedOff = connection
                            } else {
                                withContext(Dispatchers.IO) {
                                    if (retain && active) warmConnections.put(connectionKey, connection)
                                    else connection.close()
                                }
                            }
                            clients.remove(connection)
                        }
                    }
                }
            } finally {
                refresh.finished.complete(Unit)
                if (!refresh.opening.get() && refreshes[profile.id] === refresh) refreshes.remove(profile.id)
            }
        }
    }
    fun pullRefresh() {
        if(pullRefreshing || page!="home") return
        pullRefreshing=true
        pullJob=scope.launch {
            try {
                val selected=store.all().filter { profile ->
                    organization.folderOf(profile.id)?.let { !organization.collapsed(it) } ?: true
                }
                val waiting=selected.mapNotNull { profile ->
                    refresh(profile,automatic=true,forceInterval=true)
                    refreshes[profile.id]?.finished
                }
                val waitingOrca = selected.mapNotNull { orcaJobs[it.id] }
                waiting.forEach { it.await() }
                waitingOrca.forEach { it.join() }
            } finally { pullRefreshing=false }
        }
    }
    LaunchedEffect(page) { if(page!="home") pullJob?.cancel() }
    fun open(profile: ServerProfile, task: RecentTask?) {
        if (opening != null) return
        val refresh = refreshes[profile.id]
        if (refresh == null) { onOpen(profile, task, null); return }
        opening = profile.id
        refresh.opening.set(true)
        DebugLog.event(DebugLog.Event.REFRESH_HANDOFF_REQUEST, profile.id.hashCode())
        // Opening transfers the connection to Activity/WebView APIs. Make this UI boundary
        // explicit even when a probe finishes on an IO worker or a test wraps the UI context.
        openingJob = scope.launch(Dispatchers.Main.immediate) {
            try {
                refresh.finished.await()
                val connection = refresh.handedOff
                if (store.all().firstOrNull { it.id == profile.id } != profile ||
                    store.connectionRevision(profile) != refresh.key) {
                    message = uiText(R.string.err_profile_changed)
                    return@launch
                }
                DebugLog.event(DebugLog.Event.REFRESH_HANDOFF, profile.id.hashCode(), if (connection == null) 0 else 1)
                refresh.handedOff = null
                onOpen(profile, task, connection)
            } finally {
                refresh.opening.set(false)
                refresh.handedOff?.close(); refresh.handedOff = null
                if (refresh.finished.isCompleted && refreshes[profile.id] === refresh) refreshes.remove(profile.id)
                opening = null
            }
        }
    }
    BackHandler(enabled = opening != null) { openingJob?.cancel() }
    DisposableEffect(Unit) { onDispose {
        orcaJobs.values.toList().forEach { it.cancel() }
        backendRegistry.close()
        clients.forEach { it.cancel() }
        refreshes.values.forEach { it.handedOff?.close(); it.handedOff = null }
    } }
    fun refreshVisibleFolders(returnedProfileId: String? = null) {
        store.all().forEach { refresh(it, automatic = true, forceInterval = it.id == returnedProfileId) }
    }
    val refreshOnResume by rememberUpdatedState({ if (currentPage == "home") {
        refreshVisibleFolders()
        val pending = pendingRefreshes.values.toList()
        pendingRefreshes.clear()
        val current = store.all()
        pending.filter { it.profile in current }.forEach { refresh(it.profile,it.automatic,it.verifyFingerprint,it.forceInterval) }
    } })
    LaunchedEffect(Unit) {
        if (refreshOnEntry) {
            refreshVisibleFolders(refreshProfileOnEntry)
        }
        onEntryHandled()
    }
    val statusClock by produceState(System.currentTimeMillis(),page,lifecycle) {
        if(page=="home") lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while(true) { value=System.currentTimeMillis(); delay(60_000) }
        }
    }
    // Expiry changes only local presentation; it never launches background SSH diagnostics.
    val doctorClock by produceState(System.currentTimeMillis(),doctorRevision,profiles,page,lifecycle) {
        if(page=="home") lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while(true) {
                val now=System.currentTimeMillis();value=now
                val next=profiles.map {doctorCache.expiresAt(it.id)}.filter {it>now}.minOrNull()
                delay((next?.minus(now) ?: 60_000L).coerceAtLeast(1))
            }
        }
    }
    fun requestNewTmux(profile: ServerProfile) {
        when(doctorCache.availability(profile.id,store.connectionRevision(profile),System.currentTimeMillis())) {
            TmuxAvailability.UNAVAILABLE -> message=uiText(R.string.doctor_blocked_help)
            TmuxAvailability.AVAILABLE -> creatingTmux=profile
            TmuxAvailability.UNKNOWN -> {doctorForCreate=true;doctorProfile=profile}
        }
    }
    DisposableEffect(lifecycle) {
        var stopped = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                stopped = true; openingJob?.cancel()
                jobs.values.toList().forEach { it.cancel() }
                orcaJobs.values.toList().forEach { it.cancel() }
                clients.forEach { it.cancel() }
                refreshes.values.forEach { it.handedOff?.close(); it.handedOff = null }
                rows.keys.toList().forEach { id -> rows[id]?.let { rows[id] = it.copy(refreshing=false) } }
                orcaRows.keys.toList().forEach { id -> orcaRows[id]?.let { orcaRows[id] = it.copy(refreshing=false) } }
            }
            if (event == Lifecycle.Event.ON_RESUME && (stopped || pendingRefreshes.isNotEmpty())) { stopped = false; refreshOnResume() }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(page) {
        if (page == "home") { profiles = store.all(); profiles.forEach { collapsed.putIfAbsent(it.id,cache.collapsed(it.id)) } }
        else openingJob?.cancel()
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when (page) {
            "edit" -> ServerEditor(store, edit, warmConnections, onClose = { page = "home" }, onSaved = { saved, outcome ->
                val newlyAdded=edit==null
                jobs.remove(saved.id)?.cancel()
                orcaJobs.remove(saved.id)?.cancel()
                revisions[saved.id] = (revisions[saved.id] ?: 0) + 1
                orcaRevisions[saved.id] = (orcaRevisions[saved.id] ?: 0) + 1
                profiles = store.all(); organizationRevision++; rows.remove(saved.id); orcaRows.remove(saved.id); message = null; page = "home"
                when (outcome) {
                    ServerSaveOutcome.VERIFIED -> if(newlyAdded && saved.enableTmux) doctorInvitation=saved else refresh(saved,automatic=true)
                    ServerSaveOutcome.LOCAL -> refresh(saved, automatic = true)
                    ServerSaveOutcome.UNVERIFIED -> {
                        if (saved.enableTmux) {
                            val snapshot = runCatching { cache.clearTaskStates(saved) }.getOrNull() ?: cache.read(saved)
                            rows[saved.id] = HomeRow(snapshot, error = uiText(R.string.home_saved_unverified))
                            runCatching { cache.markAttempt(saved) }
                        }
                    }
                }
            })
            "settings" -> {
                BackHandler { page = "home" }
                AppSettings(onBack={page="home"},pool=warmConnections,appearance=appearance,onAppearance=onAppearance,
                    palette=palette,onPalette=onPalette,privacy=privacyDisplay,onPrivacy=onPrivacyDisplay,
                    font=font,onFont={font=it;preferences()},speed=speed,onSpeed={speed=it;preferences()},
                    touch=touch,onTouch={touch=it;preferences()}, reminderSettings = {
                        reminderSettings(profiles.filter { profile ->
                            profile.enableOrca && orcaAuth.record(profile.id)?.let { record ->
                                !record.revoked && record.verifiedRouteRevision == store.orcaTargetRevision(profile) &&
                                    orcaAuth.conflictingProfiles(profile.id).isEmpty()
                            } == true
                        })
                    })
            }
            else -> Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal=12.dp)) {
                val settingsLabel=stringResource(R.string.settings_title); val addServerLabel=stringResource(R.string.home_add_server)
                val addFolderLabel=stringResource(R.string.home_new_folder); val refreshFolderLabel=stringResource(R.string.home_refresh_folder)
                val openSshLabel=stringResource(R.string.home_open_ssh); val refreshServerLabel=stringResource(R.string.home_refresh_server)
                val moreLabel=stringResource(R.string.home_more_actions); val ungroupedLabel=stringResource(R.string.home_ungrouped)
                // App bar: brand mark + name instead of a large page title.
                Row(Modifier.fillMaxWidth().height(56.dp).padding(start=4.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    BrandMark()
                    Text(stringResource(R.string.app_name),Modifier.weight(1f).testTag("home-title"),style=MaterialTheme.typography.titleLarge.copy(fontWeight=FontWeight.Bold))
                    AppIconButton(UiSymbol.SETTINGS,settingsLabel,{page="settings"},Modifier.testTag("settings"),tone=IconTone.PLAIN,iconSize=22.dp)
                    AppIconButton(UiSymbol.PLUS,addServerLabel,{edit=null;page="edit"},Modifier.testTag("add-server"),tone=IconTone.PROMINENT,size=38.dp,iconSize=20.dp)
                }
                Surface(Modifier.fillMaxWidth().padding(horizontal=4.dp),shape=RoundedCornerShape(14.dp),color=MaterialTheme.colorScheme.surface) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        TextField(query,{query=it},shape=RoundedCornerShape(14.dp),
                            leadingIcon={AppIcon(UiSymbol.SEARCH,modifier=Modifier.size(18.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)},textStyle=MaterialTheme.typography.bodyMedium,
                            placeholder={Text(stringResource(R.string.home_search),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)},singleLine=true,
                            trailingIcon={if(query.isNotEmpty()) TextButton(onClick={query=""}){Text(stringResource(R.string.common_clear))}},
                            colors=TextFieldDefaults.colors(focusedContainerColor=Color.Transparent,unfocusedContainerColor=Color.Transparent,
                                focusedIndicatorColor=Color.Transparent,unfocusedIndicatorColor=Color.Transparent),
                            modifier=Modifier.weight(1f).testTag("server-search"))
                        Box {
                            AppIconButton(UiSymbol.SORT,stringResource(R.string.home_sort),{sortMenu=true},Modifier.testTag("server-sort"),tone=IconTone.PLAIN)
                            DropdownMenu(expanded=sortMenu,onDismissRequest={sortMenu=false},shape=RoundedCornerShape(14.dp)) {
                                ServerSort.entries.forEach { option -> DropdownMenuItem(text={Text(stringResource(option.label))},trailingIcon={if(sort==option) AppIcon(UiSymbol.CHECK,modifier=Modifier.size(16.dp),tint=MaterialTheme.colorScheme.primary)},onClick={runCatching {organization.sort(option);sort=option;sortMenu=false}.onFailure {message=uiText(R.string.home_sort_failed)}},modifier=Modifier.testTag("sort-${option.name}")) }
                            }
                        }
                        Box(Modifier.size(1.dp,20.dp).background(MaterialTheme.colorScheme.outlineVariant))
                        AppIconButton(UiSymbol.FOLDER_PLUS,addFolderLabel,{folderEdit(null)},Modifier.testTag("add-folder"),tone=IconTone.PLAIN)
                    }
                }
                message?.let { NoticeStrip(it.string(),Tone.DANGER,UiSymbol.ALERT_CIRCLE,Modifier.padding(start=4.dp,end=4.dp,top=8.dp)) }
                // Counts of tasks that need the user, from the same cached snapshots as the dots.
                val hasAnyOrca = profiles.any { it.enableOrca }
                val summaryRows = profiles.map { profile -> rows[profile.id] ?: HomeRow(if (profile.enableTmux) cache.read(profile) else null) }
                LaunchedEffect(profiles, orcaAuthRevision) {
                    profiles.filter { it.enableOrca }.forEach { p ->
                        val rec = orcaAuth.record(p.id)
                        val fallback = when {
                            rec == null -> OrcaRow(state = BackendConnectionState.PAIRING_REQUIRED)
                            rec.revoked -> OrcaRow(state = BackendConnectionState.REVOKED, error = uiText(R.string.orca_revoked))
                            rec.verifiedRouteRevision != store.orcaTargetRevision(p) ->
                                OrcaRow(state = BackendConnectionState.PAIRING_REQUIRED, error = uiText(R.string.orca_route_changed))
                            else -> {
                                val snap = withContext(Dispatchers.IO) {
                                    orcaCache.read(p.id, rec.authGeneration, rec.runtimeId)
                                }
                                if (orcaAuth.generation(p.id) != rec.authGeneration) return@forEach
                                OrcaRow(snap, identityConflict = orcaAuth.conflictingProfiles(p.id).isNotEmpty())
                            }
                        }
                        val existing = orcaRows[p.id]
                        if (existing == null) orcaRows[p.id] = fallback
                        else if (existing.snapshot == null && existing.state in setOf(BackendConnectionState.SYNCING,
                                BackendConnectionState.SERVICE_UNAVAILABLE, BackendConnectionState.ERROR))
                            orcaRows[p.id] = existing.copy(snapshot = fallback.snapshot)
                    }
                }
                val summaryOrca = orcaRows.toMap()
                // Same rule as the card dots: a fresh snapshot is stamped after the last minute tick,
                // so the clock must be re-read when any snapshot changes, or new readings count as gray.
                val summaryNow = remember(statusClock, summaryRows.map { it.snapshot }) { System.currentTimeMillis() }
                val summary = summaryRows.flatMap { row ->
                    if(row.error!=null) emptyList() else row.snapshot?.let { s -> s.tasks.map { s.taskState(it,summaryNow) } }.orEmpty()
                } + summaryOrca.values.flatMap { row ->
                    if (!row.isFresh(statusClock)) emptyList() else row.snapshot?.items.orEmpty().map { it.state.toTaskState() }
                }
                val attentionCount = summary.count { it==TaskState.ATTENTION }; val runningCount = summary.count { it==TaskState.RUNNING }
                if(attentionCount+runningCount>0) Row(Modifier.padding(start=4.dp,top=10.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    if(attentionCount>0) SummaryChip(stringResource(R.string.home_summary_attention,attentionCount),StatusColors.attention(),true)
                    if(runningCount>0) SummaryChip(stringResource(R.string.home_summary_running,runningCount),StatusColors.running(),false)
                }
                if (hasAnyOrca) {
                    Row(Modifier.fillMaxWidth().padding(start=4.dp,end=4.dp,top=8.dp), horizontalArrangement=Arrangement.spacedBy(6.dp), verticalAlignment=Alignment.CenterVertically) {
                        val filters = listOf(
                            "all" to R.string.home_filter_all,
                            "attention" to R.string.home_filter_attention,
                            "running" to R.string.home_filter_running,
                            "completed" to R.string.home_filter_completed,
                            "offline" to R.string.home_filter_offline
                        )
                        Row(Modifier.weight(1f), horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                            filters.forEach { (key, labelRes) ->
                                FilterChip(
                                    selected = statusFilter == key,
                                    onClick = { statusFilter = key },
                                    label = { Text(stringResource(labelRes), style = MaterialTheme.typography.labelSmall, maxLines = 1) },
                                    modifier = Modifier.testTag("filter-$key")
                                )
                            }
                        }
                        TextButton(onClick = { projectView = !projectView }, modifier = Modifier.testTag("toggle-project-view")) {
                            Text(stringResource(if (projectView) R.string.home_view_servers else R.string.home_view_projects), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                HomePullRefresh(pullRefreshing,
                    enabled=menu==null && folderMenu==null && !sortMenu && !folderDialog && deletingFolder==null && movingServer==null && delete==null && trust==null && doctorProfile==null && doctorInvitation==null && creatingTmux==null && creatingOrca==null && startingChat==null && orcaDialogProfile==null && opening==null,
                    onRefresh={pullRefresh()},modifier=Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if(profiles.isEmpty() && folders.isEmpty()) Surface(Modifier.fillMaxWidth().padding(top=32.dp,start=4.dp,end=4.dp),shape=RoundedCornerShape(22.dp),color=MaterialTheme.colorScheme.surface) {
                    Column(Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=28.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        BrandMark(56.dp)
                        Text(stringResource(R.string.home_empty),style=MaterialTheme.typography.titleMedium.copy(fontWeight=FontWeight.Bold),textAlign=TextAlign.Center)
                        Button(onClick={edit=null;page="edit"},shape=RoundedCornerShape(14.dp),modifier=Modifier.padding(top=4.dp).height(46.dp)) { AppIcon(UiSymbol.PLUS,modifier=Modifier.size(18.dp)); Spacer(Modifier.width(6.dp));Text(stringResource(R.string.home_add_server)) }
                    }
                }
                    // Search is local and does not trigger discovery. Expanded search results
                    // never overwrite saved folder/server collapse preferences.
                    val search = query.trim()
                    reminders()
                    val recent = store.recent()
                    if (search.isEmpty() && statusFilter == "all") {
                        recent.firstOrNull { it.isChat }?.let { chat ->
                            profiles.firstOrNull { chat.matches(it) }?.let { profile ->
                                TextButton(onClick = { onOpen(profile, chat, null) },
                                    modifier = Modifier.testTag("orca-recent-chat")) {
                                    AppIcon(UiSymbol.CLOCK, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(R.string.chat_recent, privacySettings.label(profile, privacyDisplay),
                                        chat.sessionName), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    val ordered = organization.ordered(profiles,sort,recent)
                    val memberships = remember(profiles,folders,organizationRevision) { profiles.associate { it.id to organization.folderOf(it.id) } }
                    val groups = folders.map { it.id to it.name } + listOf(null to ungroupedLabel)
                    var hasResults = false
                    groups.forEach { (folderId,folderTitle) ->
                        val folderMatch = search.isNotEmpty() && folderId != null && folderTitle.contains(search,ignoreCase=true)
                        val allMembers = ordered.filter { memberships[it.id] == folderId }
                        val members = allMembers.filter { profile ->
                            val orcaRow = summaryOrca[profile.id]
                            val tmuxRow = rows[profile.id] ?: HomeRow(if (profile.enableTmux) cache.read(profile) else null)
                            val matchesText = search.isEmpty() || folderMatch || profile.matchesSearch(search) ||
                                tmuxRow.snapshot?.tasks?.any { it.matchesSearch(search) } == true ||
                                orcaRow?.snapshot?.items?.any { it.matchesOrcaSearch(search) } == true
                            val freshItems = orcaRow?.takeIf { it.isFresh(statusClock) }?.snapshot?.items.orEmpty()
                            val matchesFilter = when (statusFilter) {
                                "all" -> true
                                "offline" -> tmuxRow.error != null || orcaRow?.error != null ||
                                    orcaRow?.state in setOf(BackendConnectionState.SERVICE_UNAVAILABLE, BackendConnectionState.IDLE_STOPPED, BackendConnectionState.ERROR)
                                "attention" -> tmuxRow.snapshot?.tasks?.any { tmuxRow.snapshot.taskState(it, summaryNow) == TaskState.ATTENTION } == true ||
                                    freshItems.any { it.state.toTaskState() == TaskState.ATTENTION } == true
                                "running" -> tmuxRow.snapshot?.tasks?.any { tmuxRow.snapshot.taskState(it, summaryNow) == TaskState.RUNNING } == true ||
                                    freshItems.any { it.state.toTaskState() == TaskState.RUNNING } == true
                                "completed" -> tmuxRow.snapshot?.tasks?.any { tmuxRow.snapshot.taskState(it, summaryNow) == TaskState.COMPLETED } == true ||
                                    freshItems.any { it.state.toTaskState() == TaskState.COMPLETED } == true
                                else -> true
                            }
                            matchesText && matchesFilter
                        }
                        val showGroup = if(search.isEmpty()) folderId != null || members.isNotEmpty() else members.isNotEmpty() || folderMatch
                        if(showGroup) hasResults = true
                        if(showGroup) key(folderId ?: "ungrouped") {
                            val folderFolded = search.isEmpty() && folderId != null && (folderCollapsed[folderId] ?: organization.collapsed(folderId))
                            if(folders.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(top=6.dp),verticalAlignment=Alignment.CenterVertically) {
                                Row(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable(enabled=folderId!=null && search.isEmpty()) {
                                    folderId?.let { runCatching {organization.collapse(it,!folderFolded);folderCollapsed[it]=!folderFolded}.onFailure {message=uiText(R.string.home_collapse_failed)} }
                                }.padding(horizontal=6.dp,vertical=12.dp).testTag("folder-${folderId ?: "ungrouped"}"),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                    AppIcon(if(folderFolded) UiSymbol.NEXT else UiSymbol.DOWN,modifier=Modifier.size(14.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(folderTitle,style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                                    Surface(shape=CircleShape,color=MaterialTheme.colorScheme.surface) {Text("${members.size}",Modifier.padding(horizontal=7.dp,vertical=1.dp),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}
                                }
                                val groupRefreshing = allMembers.any { rows[it.id]?.refreshing == true }
                                AppIconButton(UiSymbol.REFRESH,refreshFolderLabel,{allMembers.forEach { refresh(it) }},Modifier.testTag("refresh-folder-${folderId ?: "ungrouped"}"),
                                    enabled=allMembers.isNotEmpty() && !groupRefreshing,tone=IconTone.PLAIN,iconSize=17.dp) {
                                    if(groupRefreshing) CircularProgressIndicator(Modifier.size(15.dp),strokeWidth=2.dp) else AppIcon(UiSymbol.REFRESH,modifier=Modifier.size(17.dp))
                                }
                                if(folderId!=null) Box {
                                    AppIconButton(UiSymbol.MORE,moreLabel,{folderMenu=folderId},Modifier.testTag("folder-menu-$folderId"),tone=IconTone.PLAIN,iconSize=17.dp)
                                    DropdownMenu(expanded=folderMenu==folderId,onDismissRequest={folderMenu=null},shape=RoundedCornerShape(14.dp)) {
                                        DropdownMenuItem(text={Text(stringResource(R.string.home_rename_folder))},leadingIcon={AppIcon(UiSymbol.EDIT,modifier=Modifier.size(18.dp))},onClick={folderMenu=null;folderEdit(folders.first {it.id==folderId})})
                                        DropdownMenuItem(text={Text(stringResource(R.string.home_delete_folder),color=MaterialTheme.colorScheme.error)},leadingIcon={AppIcon(UiSymbol.CLOSE,modifier=Modifier.size(18.dp),tint=MaterialTheme.colorScheme.error)},onClick={folderMenu=null;deletingFolder=folders.first {it.id==folderId}})
                                    }
                                }
                            } else Spacer(Modifier.height(8.dp))
                            if(!folderFolded && members.isEmpty()) Text(stringResource(R.string.home_folder_empty),Modifier.padding(horizontal=12.dp,vertical=8.dp),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            if(!folderFolded) members.forEach { profile -> key(profile.id) {

                        val state = if (profile.enableTmux) (rows[profile.id] ?: HomeRow(cache.read(profile))) else HomeRow()
                        val orcaState = if (profile.enableOrca) (summaryOrca[profile.id] ?: OrcaRow()) else OrcaRow()
                        val anyRefreshing = state.refreshing || orcaState.refreshing
                        val dualBackend = profile.enableTmux && profile.enableOrca
                        val tmuxBlocked=profile.enableTmux && doctorCache.blocked(profile.id,store.connectionRevision(profile),doctorClock)
                        // The minute tick invalidates expired colors; a new snapshot must use NOW,
                        // not the previous tick (which predates the snapshot and made it gray for up to 60s).
                        val stateNow = remember(statusClock, state.snapshot) { System.currentTimeMillis() }
                        val folded = search.isEmpty() && (collapsed[profile.id] ?: cache.collapsed(profile.id))
                        Surface(Modifier.fillMaxWidth().padding(vertical=5.dp).testTag("profile-${profile.id}"),
                            shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surface,
                            border=if(menu==profile.id) BorderStroke(2.dp,MaterialTheme.colorScheme.primary) else null) {
                        Box {
                        if(anyRefreshing) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp).align(Alignment.TopCenter),trackColor=Color.Transparent)
                        Column {
                            Row(Modifier.padding(start=18.dp,end=2.dp,top=6.dp,bottom=6.dp),verticalAlignment=Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).heightIn(min=48.dp).clickable(enabled=search.isEmpty()) { collapsed[profile.id]=!folded;cache.collapse(profile.id,!folded) },verticalArrangement=Arrangement.Center) {
                                    val title = privacySettings.label(profile, privacyDisplay)
                                    Text(title,Modifier.testTag("server-title-${profile.id}"),style=MaterialTheme.typography.titleMedium.copy(fontWeight=FontWeight.SemiBold),maxLines=1,overflow=TextOverflow.Ellipsis)
                                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                                        val muted=MaterialTheme.colorScheme.onSurfaceVariant
                                        when {
                                            state.refreshing -> {CircularProgressIndicator(Modifier.size(10.dp),strokeWidth=1.5.dp);Text(state.progress.string(),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary,maxLines=1,overflow=TextOverflow.Ellipsis)}
                                            orcaState.refreshing -> {CircularProgressIndicator(Modifier.size(10.dp),strokeWidth=1.5.dp);Text(stringResource(R.string.orca_syncing),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary,maxLines=1,overflow=TextOverflow.Ellipsis)}
                                            state.error!=null && state.challenge==null -> {AppIcon(UiSymbol.ALERT_CIRCLE,modifier=Modifier.size(12.dp),tint=StatusColors.attention());Text(state.error.string()+if(state.snapshot!=null) stringResource(R.string.home_showing_cache) else "",style=MaterialTheme.typography.labelSmall,color=StatusColors.attention(),maxLines=2,overflow=TextOverflow.Ellipsis)}
                                            tmuxBlocked -> {AppIcon(UiSymbol.ALERT,modifier=Modifier.size(12.dp),tint=StatusColors.running());Text(stringResource(R.string.doctor_unavailable_short),style=MaterialTheme.typography.labelSmall,color=StatusColors.running(),maxLines=1)}
                                            else -> {
                                                val updatedAt = listOfNotNull(state.snapshot?.updatedAt, orcaState.snapshot?.updatedAt).maxOrNull()
                                                if (updatedAt != null) {
                                                    val time=java.text.SimpleDateFormat("HH:mm",java.util.Locale.ROOT).format(java.util.Date(updatedAt))
                                                    val fullTime=java.text.SimpleDateFormat("MM-dd HH:mm",java.util.Locale.ROOT).format(java.util.Date(updatedAt))
                                                    val updatedLabel=stringResource(R.string.home_updated_at,fullTime)
                                                    Text(time,Modifier.semantics {contentDescription=updatedLabel}.testTag("server-updated-${profile.id}"),style=MaterialTheme.typography.labelSmall,color=muted)
                                                } else {
                                                    Text(stringResource(R.string.home_no_cache),style=MaterialTheme.typography.labelSmall,color=muted,maxLines=1)
                                                }
                                            }
                                        }
                                    }
                                }
                                AppIconButton(UiSymbol.TERMINAL,openSshLabel,{open(profile,null)},Modifier.testTag("ssh-${profile.id}"),tone=IconTone.ACCENT)
                                if (profile.enableOrca) {
                                    ServerCreateMenu(profile, orcaState, tmuxBlocked,
                                        onTmux = { requestNewTmux(profile) },
                                        onShell = { creatingOrca = profile to it },
                                        onChat = { startingChat = profile to it },
                                        onPair = { orcaDialogProfile = profile },
                                        onRefresh = { refreshOrca(profile, automatic = false, forceInterval = true) })
                                } else if (profile.enableTmux) {
                                    AppIconButton(UiSymbol.PLUS, stringResource(R.string.home_new_tmux), { requestNewTmux(profile) },
                                        Modifier.testTag("new-tmux-${profile.id}"), enabled = !tmuxBlocked)
                                }
                                AppIconButton(UiSymbol.REFRESH,refreshServerLabel,{refresh(profile)},Modifier.testTag("refresh-${profile.id}"),enabled=!anyRefreshing) {
                                    if(anyRefreshing) CircularProgressIndicator(Modifier.size(15.dp),strokeWidth=2.dp)
                                    else AppIcon(UiSymbol.REFRESH,modifier=Modifier.size(17.dp),tint=if((state.error!=null && state.challenge==null) || orcaState.error!=null) StatusColors.attention() else LocalContentColor.current)
                                }
                                AppIconButton(UiSymbol.MORE,moreLabel,{menu=profile.id},Modifier.testTag("more-${profile.id}"),tone=IconTone.PLAIN,size=26.dp)
                            }
                            if(tmuxBlocked) Row(Modifier.fillMaxWidth().clickable {doctorForCreate=false;doctorProfile=profile}.testTag("tmux-unavailable-${profile.id}")
                                .padding(start=16.dp,end=12.dp,top=4.dp,bottom=10.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                AppIcon(UiSymbol.SPARKLE,modifier=Modifier.size(18.dp),tint=StatusColors.running())
                                Text(stringResource(R.string.doctor_unavailable),Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                Surface(shape=RoundedCornerShape(11.dp),color=MaterialTheme.colorScheme.surfaceVariant) {Text(stringResource(R.string.doctor_title_short),Modifier.padding(horizontal=12.dp,vertical=7.dp),style=MaterialTheme.typography.labelMedium)}
                            }
                            if(opening == profile.id) NoticeStrip(stringResource(R.string.home_opening_task),Tone.ACCENT,UiSymbol.TERMINAL,Modifier.padding(start=10.dp,end=10.dp,bottom=10.dp),
                                action=DialogAction(stringResource(R.string.common_cancel),{openingJob?.cancel()}))
                            if(state.challenge!=null) NoticeStrip(state.error?.string() ?: stringResource(R.string.home_needs_fingerprint),if(state.challenge.changed) Tone.DANGER else Tone.ACCENT,
                                if(state.challenge.changed) UiSymbol.SHIELD_ALERT else UiSymbol.SHIELD,Modifier.padding(start=10.dp,end=10.dp,bottom=10.dp).clickable{trust=profile to state.challenge},
                                action=DialogAction(stringResource(R.string.home_check_fingerprint),{trust=profile to state.challenge}))
                            if(!folded) {
                                if (profile.enableTmux) {
                                    if (dualBackend) {
                                        HorizontalDivider(color=MaterialTheme.colorScheme.onSurface.copy(alpha=.06f))
                                        Text(stringResource(R.string.tmux_backend_label), Modifier.padding(horizontal=16.dp, vertical=6.dp), style=MaterialTheme.typography.labelSmall, color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    val tasks = state.snapshot?.tasks.orEmpty().filter { search.isEmpty() || folderMatch || profile.matchesSearch(search) || it.matchesSearch(search) }
                                    if(tasks.isEmpty() && state.snapshot!=null && !state.refreshing && state.error==null) {
                                        HorizontalDivider(color=MaterialTheme.colorScheme.onSurface.copy(alpha=.06f))
                                        Text(stringResource(R.string.home_no_sessions),Modifier.padding(horizontal=16.dp,vertical=14.dp),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    val last = recent.firstOrNull { it.profileId==profile.id }
                                    tasks.groupBy { it.binding!!.identity.split(':').slice(2..3).joinToString(":") }.forEach { (id, group) ->
                                        val expanded=search.isNotEmpty() || expandedWindows[profile.id+id]==true
                                        HorizontalDivider(color=MaterialTheme.colorScheme.onSurface.copy(alpha=.06f))
                                        Row(Modifier.fillMaxWidth().heightIn(min=46.dp).clickable {if(group.size==1) open(profile,group.first()) else expandedWindows[profile.id+id]=!expanded}
                                            .testTag("task-${profile.id}-${group.first().binding!!.pane}").padding(start=16.dp,end=12.dp),verticalAlignment=Alignment.CenterVertically) {
                                            TaskStatusDot(TaskStates.aggregate(group.map { if(state.error==null) state.snapshot?.taskState(it,stateNow) ?: TaskState.UNKNOWN else TaskState.UNKNOWN }),"task-status-${profile.id}-${group.first().binding!!.pane}")
                                            Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically) {
                                            Text(group.first().sessionName,Modifier.weight(1f,fill=false),color=MaterialTheme.colorScheme.onSurface,style=MaterialTheme.typography.bodyMedium.copy(fontWeight=FontWeight.Medium),maxLines=1,overflow=TextOverflow.Ellipsis)
                                            val window=group.first().windowName.removeSuffix(" · ${group.first().sessionName}").takeIf { it!=group.first().sessionName }
                                            if(window!=null) Text("  $window",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                                            if(group.any { it.identity==last?.identity }) Surface(Modifier.padding(start=8.dp),shape=RoundedCornerShape(5.dp),color=MaterialTheme.colorScheme.primary.copy(alpha=.14f)) {
                                                Text(stringResource(R.string.home_last_used),Modifier.padding(horizontal=6.dp,vertical=1.dp),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary)
                                            }
                                            }
                                            if(group.size>1) Text("${group.size}",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                            AppIcon(if(group.size>1 && expanded) UiSymbol.DOWN else UiSymbol.NEXT,modifier=Modifier.size(16.dp).testTag("task-next-${profile.id}-${group.first().binding!!.pane}"),tint=MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        val paneGuide=MaterialTheme.colorScheme.outlineVariant
                                        if(group.size>1 && expanded) Column(Modifier.padding(start=24.dp,bottom=6.dp).drawBehind { drawLine(paneGuide,Offset(0f,0f),Offset(0f,size.height),2.dp.toPx()) }) { group.forEach { task -> Row(Modifier.fillMaxWidth().heightIn(min=40.dp).clickable{open(profile,task)}.testTag("pane-${profile.id}-${task.binding!!.pane}").padding(start=14.dp,end=12.dp),verticalAlignment=Alignment.CenterVertically){TaskStatusDot(if(state.error==null) state.snapshot?.taskState(task,stateNow) ?: TaskState.UNKNOWN else TaskState.UNKNOWN,"pane-status-${profile.id}-${task.binding!!.pane}");Text(stringResource(R.string.home_pane, task.binding!!.pane),Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant);AppIcon(UiSymbol.NEXT,modifier=Modifier.size(15.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)} } }
                                    }
                                }
                                if (profile.enableOrca) {
                                    if (dualBackend) {
                                        HorizontalDivider(color=MaterialTheme.colorScheme.onSurface.copy(alpha=.06f))
                                        Text(stringResource(R.string.orca_backend_label), Modifier.padding(horizontal=16.dp, vertical=6.dp), style=MaterialTheme.typography.labelSmall, color=MaterialTheme.colorScheme.primary)
                                    }
                                    if (orcaState.identityConflict) {
                                        NoticeStrip(stringResource(R.string.orca_identity_conflict), Tone.DANGER, UiSymbol.ALERT_CIRCLE, Modifier.padding(horizontal=10.dp, vertical=4.dp))
                                    }
                                    if (orcaState.snapshot?.unverifiedVersion == true && !orcaState.snapshot.serverVersion.isNullOrBlank()) {
                                        NoticeStrip(stringResource(R.string.orca_unverified_version, orcaState.snapshot.serverVersion!!), Tone.WARNING, UiSymbol.INFO, Modifier.padding(horizontal=10.dp, vertical=4.dp))
                                    }
                                    if (orcaState.state == BackendConnectionState.PAIRING_REQUIRED || orcaState.state == BackendConnectionState.REVOKED) {
                                        NoticeStrip(
                                            orcaState.error?.string() ?: stringResource(R.string.orca_pairing_required),
                                            if (orcaState.state == BackendConnectionState.REVOKED) Tone.DANGER else Tone.ACCENT,
                                            UiSymbol.KEY,
                                            Modifier.padding(horizontal=10.dp, vertical=6.dp).clickable { orcaDialogProfile = profile },
                                            action = DialogAction(stringResource(R.string.orca_menu_auth), { orcaDialogProfile = profile })
                                        )
                                    } else if (orcaState.error != null) {
                                        NoticeStrip(orcaState.error.string(), Tone.WARNING, UiSymbol.ALERT_CIRCLE, Modifier.padding(horizontal=10.dp, vertical=4.dp))
                                    }
                                    val stale = !orcaState.isFresh(statusClock)
                                    if (orcaState.snapshot != null && (stale || !orcaState.snapshot.complete)) {
                                        Text(stringResource(if (orcaState.snapshot.complete) R.string.orca_cached else R.string.orca_partial),
                                            Modifier.padding(horizontal=16.dp), style=MaterialTheme.typography.labelSmall)
                                    }
                                    val orcaItems = orcaState.snapshot?.items.orEmpty().filter { item ->
                                        search.isEmpty() || folderMatch || profile.matchesSearch(search) ||
                                            item.matchesOrcaSearch(search)
                                    }
                                    if (orcaItems.isEmpty() && orcaState.snapshot != null && !orcaState.refreshing && orcaState.error == null) {
                                        HorizontalDivider(color=MaterialTheme.colorScheme.onSurface.copy(alpha=.06f))
                                        Text(stringResource(R.string.orca_no_sessions), Modifier.padding(horizontal=16.dp, vertical=14.dp), style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    val groupedOrca = if (projectView) orcaItems.groupBy { it.workspace?.projectId to it.ref.workspaceId } else mapOf((null to null) to orcaItems)
                                    groupedOrca.forEach { (_, items) ->
                                        val ws = items.firstOrNull()?.workspace
                                        val wsName = listOfNotNull(ws?.projectName, ws?.name, ws?.branch).distinct().joinToString(" · ")
                                        if (projectView && wsName.isNotEmpty()) {
                                            HorizontalDivider(color=MaterialTheme.colorScheme.onSurface.copy(alpha=.06f))
                                            Text(privacySettings.maskPath(wsName, privacyDisplay), Modifier.padding(horizontal=16.dp, vertical=6.dp), style=MaterialTheme.typography.labelSmall, color=MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        items.forEach { item ->
                                            val chat = item.ref.kind == SessionKind.CHAT
                                            HorizontalDivider(color=MaterialTheme.colorScheme.onSurface.copy(alpha=.06f))
                                            Row(
                                                Modifier.fillMaxWidth().heightIn(min=46.dp)
                                                    .clickable(enabled = (chat || orcaState.canAttach) && !item.orphaned && item.ref.executionHost?.isLocalServer == true) { onOpenOrca(profile, item) }
                                                    .testTag("orca-${profile.id}-${item.ref.handle ?: item.ref.stableId}")
                                                    .padding(start=16.dp, end=12.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                TaskStatusDot(if (!stale && orcaState.error == null) item.state.toTaskState() else TaskState.UNKNOWN, "orca-status-${profile.id}-${item.ref.stableId}")
                                                Column(Modifier.weight(1f)) {
                                                    Text(if (chat && privacyDisplay) item.ref.chatLabel() else item.title, color=MaterialTheme.colorScheme.onSurface, style=MaterialTheme.typography.bodyMedium.copy(fontWeight=FontWeight.Medium), maxLines=1, overflow=TextOverflow.Ellipsis)
                                                    item.subtitle?.let { sub ->
                                                        Text(privacySettings.maskPath(sub, privacyDisplay), style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.onSurfaceVariant, maxLines=1, overflow=TextOverflow.Ellipsis)
                                                    }
                                                }
                                                if (chat) {
                                                    val state = if (stale || orcaState.error != null) AgentState.UNKNOWN else item.state
                                                    Text(stringResource(R.string.chat_badge, stringResource(state.chatLabelRes())),
                                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                                }
                                                if (item.orphaned || item.ref.executionHost?.isLocalServer != true || !item.writable) {
                                                    Text(stringResource(if (item.orphaned || item.ref.executionHost?.isLocalServer != true)
                                                        R.string.orca_unavailable else R.string.orca_mode_view), style=MaterialTheme.typography.labelSmall)
                                                }
                                                AppIcon(UiSymbol.NEXT, modifier=Modifier.size(16.dp), tint=MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        }
                        }
                        if(menu==profile.id) AppSheet(onDismiss={menu=null}) {
                            val lastDoctor=doctorCache.report(profile.id,store.connectionRevision(profile))?.checkedAt
                            SheetHeader(privacySettings.label(profile, privacyDisplay),listOfNotNull(memberships[profile.id]?.let { id -> folders.firstOrNull { it.id==id }?.name } ?: ungroupedLabel,
                                if(tmuxBlocked) stringResource(R.string.doctor_unavailable_short) else null).joinToString(" · "),UiSymbol.SERVER)
                            if (profile.enableTmux) {
                                SheetAction(UiSymbol.SPARKLE,stringResource(R.string.doctor_title),{menu=null;doctorForCreate=false;doctorProfile=profile},Modifier.testTag("doctor-${profile.id}"),highlighted=true,
                                    trailing=lastDoctor?.let { stringResource(R.string.doctor_last_checked,java.text.SimpleDateFormat("HH:mm",java.util.Locale.ROOT).format(java.util.Date(it))) })
                            }
                            if (profile.enableOrca) {
                                SheetAction(UiSymbol.SERVER,stringResource(R.string.orca_menu_auth),{menu=null;orcaDialogProfile=profile},Modifier.testTag("orca-auth-${profile.id}"),highlighted=!profile.enableTmux)
                            }
                            SheetAction(UiSymbol.EDIT,stringResource(R.string.home_edit_server),{menu=null;edit=profile;page="edit"})
                            SheetAction(UiSymbol.SHIELD,stringResource(R.string.home_verify_host),{menu=null;state.challenge?.let { trust=profile to it } ?: refresh(profile,verifyFingerprint=true)},Modifier.testTag("verify-host-${profile.id}"))
                            SheetAction(UiSymbol.FOLDER,stringResource(R.string.home_move_to_folder),{menu=null;movingServer=profile},
                                trailing=memberships[profile.id]?.let { id -> folders.firstOrNull { it.id==id }?.name })
                            SheetDivider()
                            SheetAction(UiSymbol.CLOSE,stringResource(R.string.home_delete_server),{menu=null;delete=profile},danger=true)
                        }
                    } }
                        }
                    }
                    if(search.isNotEmpty() && !hasResults) Column(Modifier.fillMaxWidth().padding(vertical=40.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        AppIcon(UiSymbol.SEARCH,modifier=Modifier.size(28.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(stringResource(R.string.home_no_results),style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(24.dp))
                }
                }
            }
        }
    }
    if(folderDialog) AppDialog(onDismiss={folderDialog=false},title=stringResource(if(editingFolder==null) R.string.home_new_folder else R.string.home_rename_folder),icon=UiSymbol.FOLDER,
        confirm=DialogAction(stringResource(R.string.common_save),{runCatching {organization.saveFolder(editingFolder?.id,folderName);folders=organization.folders();folderDialog=false}.onFailure {folderError=errorText(it)}},"save-folder"),
        dismiss=DialogAction(stringResource(R.string.common_cancel),{folderDialog=false})) {
        OutlinedTextField(folderName,{folderName=it;folderError=null},label={Text(stringResource(R.string.folder_name))},singleLine=true,isError=folderError!=null,
            shape=appFieldShape,colors=appFieldColors(),modifier=Modifier.fillMaxWidth().testTag("folder-name"))
        folderError?.let { Text(it.string(),color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall) }
    }
    deletingFolder?.let { folder -> AppDialog(onDismiss={deletingFolder=null},title=stringResource(R.string.folder_delete_title, folder.name),body=stringResource(R.string.folder_delete_body),
        icon=UiSymbol.FOLDER,tone=Tone.DANGER,
        confirm=DialogAction(stringResource(R.string.home_delete_folder),{runCatching {organization.deleteFolder(folder.id);folders=organization.folders();organizationRevision++;folderCollapsed.remove(folder.id);deletingFolder=null}.onFailure {message=uiText(R.string.folder_delete_failed)}},"confirm-delete-folder",danger=true),
        dismiss=DialogAction(stringResource(R.string.common_cancel),{deletingFolder=null})) }
    movingServer?.let { profile -> AppSheet(onDismiss={movingServer=null}) {
        SheetHeader(stringResource(R.string.move_title, privacySettings.label(profile, privacyDisplay)),icon=UiSymbol.FOLDER)
        val current=organization.folderOf(profile.id)
        Column(Modifier.heightIn(max=360.dp).verticalScroll(rememberScrollState())) {
            (listOf(null to stringResource(R.string.home_ungrouped))+folders.map {it.id to it.name}).forEach { (id,name) ->
                SheetAction(UiSymbol.FOLDER,name,{runCatching {organization.move(profile.id,id);organizationRevision++;movingServer=null}.onFailure {message=uiText(R.string.move_failed)}},
                    Modifier.testTag("move-folder-${id ?: "ungrouped"}"),highlighted=current==id)
            }
        }
        SheetDivider()
        SheetAction(UiSymbol.CLOSE,stringResource(R.string.common_cancel),{movingServer=null})
    } }
    delete?.let { profile -> AppDialog(onDismiss={delete=null},title=stringResource(R.string.delete_server_title, privacySettings.label(profile, privacyDisplay)),
        icon=UiSymbol.SERVER,tone=Tone.DANGER,
        confirm=DialogAction(stringResource(R.string.common_delete),{
            runCatching {
                store.delete(profile.id)
                revisions[profile.id]=(revisions[profile.id] ?: 0)+1
                orcaRevisions[profile.id]=(orcaRevisions[profile.id] ?: 0)+1
                jobs.remove(profile.id)?.cancel()
                orcaJobs.remove(profile.id)?.cancel()
                backendRegistry.unregisterProfile(profile.id)
                onOrcaCleared(profile.id)
                profiles=store.all();rows.remove(profile.id);orcaRows.remove(profile.id);delete=null
            }.onFailure { message=uiText(R.string.delete_server_failed) }
        },danger=true),dismiss=DialogAction(stringResource(R.string.common_cancel),{delete=null})) }
    orcaDialogProfile?.let { profile ->
        key(profile.id) {
            OrcaPairingDialog(
                profile = profile,
                store = store,
                authStore = orcaAuth,
                orcaCache = orcaCache,
                warmConnections = warmConnections,
                privacyDisplay = privacyDisplay,
                onTrustRequired = { trust = profile to it },
                onChanged = {
                    onOrcaCleared(profile.id)
                    orcaJobs.remove(profile.id)?.cancel()
                    orcaRevisions[profile.id] = (orcaRevisions[profile.id] ?: 0) + 1
                    backendRegistry.unregister(profile.id, BackendKind.ORCA)
                    orcaAuthRevision++
                    orcaRows.remove(profile.id)
                    refreshOrca(profile, automatic = false, forceInterval = true)
                },
                onDismiss = { orcaDialogProfile = null }
            )
        }
    }
    doctorInvitation?.let { profile -> TmuxDoctorInvitation(
        onRun={doctorInvitation=null;doctorForCreate=false;doctorProfile=profile},
        onSkip={doctorInvitation=null;refresh(profile,automatic=true)}) }
    doctorProfile?.let { profile -> key(profile.id) {TmuxDoctorDialog(profile,warmConnections,doctorForCreate,
        remoteTouch=touch,onEnableTouch={touch=true;preferences()},
        beforeConnect={refreshes[profile.id]?.finished?.await()},onChanged={doctorRevision++},
        onDismiss={doctorProfile=null;doctorRevision++;refresh(profile,automatic=true)},
        onCreateReady={doctorProfile=null;doctorRevision++;creatingTmux=profile})} }
    creatingTmux?.let { profile -> NewTmuxDialog(profile, warmConnections, onDismiss={mayHaveChanged -> creatingTmux=null;doctorRevision++;if(mayHaveChanged) refresh(profile)},
        onTrustRequired={trust=profile to it},onCreated={task,client -> creatingTmux=null;doctorRevision++;onOpen(profile,task,client)}) }
    startingChat?.let { (profile, workspaces) ->
        OrcaNewChatDialog(profile, workspaces, store, orcaAuth, privacyDisplay,
            onCreated = { item ->
                startingChat = null
                onOpenOrca(profile, item)
            }, onRevoked = {
                startingChat = null
                onOrcaCleared(profile.id)
                refreshOrca(profile, forceInterval = true)
            }, onDismiss = { startingChat = null })
    }
    creatingOrca?.let { (profile, workspaces) ->
        OrcaNewTerminalDialog(
            profile = profile,
            workspaces = workspaces,
            store = store,
            authStore = orcaAuth,
            warmConnections = warmConnections,
            privacyDisplay = privacyDisplay,
            onTrustRequired = { trust = profile to it },
            onCreated = { createdItem ->
                creatingOrca = null
                refreshOrca(profile, automatic = false, forceInterval = true)
                onOpenOrca(profile, createdItem)
            },
            onDismiss = { creatingOrca = null }
        )
    }
    trust?.let { (profile, item) -> ProtectSensitiveContent(); HostKeyDialog(item,onDismiss={trust=null},
        onTrust={pins.edit().putString(item.endpoint,item.key).apply();trust=null;refresh(profile)}) }
}

@Composable private fun TaskStatusDot(state: TaskState, tag: String) {
    val color=when(state) {
        TaskState.ATTENTION -> StatusColors.attention()
        TaskState.RUNNING -> StatusColors.running()
        TaskState.COMPLETED -> StatusColors.ready()
        TaskState.UNKNOWN -> StatusColors.unknown()
    }
    val stateLabel=stringResource(R.string.task_state_description, stringResource(state.text()))
    TaskStateDot(color,ring=state==TaskState.ATTENTION,modifier=Modifier.semantics {contentDescription=stateLabel}.testTag(tag))
    Spacer(Modifier.width(10.dp))
}

@Composable private fun SummaryChip(text: String, color: Color, emphasized: Boolean) {
    Surface(shape=CircleShape,color=if(emphasized) color.copy(alpha=.12f) else MaterialTheme.colorScheme.surface) {
        Row(Modifier.padding(start=9.dp,end=11.dp,top=5.dp,bottom=5.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(7.dp).background(color,CircleShape))
            Text(text,style=MaterialTheme.typography.labelMedium,color=if(emphasized) color else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** First-trust and changed-key prompt shared by home, editor, terminal and Doctor. */
@Composable internal fun HostKeyDialog(item: HostKeyChallenge, onDismiss: () -> Unit, onTrust: () -> Unit, trustLabel: String? = null, subtitle: String? = null,
    headerEnd: (@Composable () -> Unit)? = null, route: List<Pair<String,RouteState>>? = null, fingerprintTag: String = "editor-fingerprint", trustTag: String = "editor-trust-key") {
    AppDialog(onDismiss=onDismiss,properties=protectedDialogProperties,headerEnd=headerEnd,
        title=stringResource(if(item.changed) R.string.trust_changed_title else R.string.trust_verify_title),
        body=subtitle,
        icon=if(item.changed) UiSymbol.SHIELD_ALERT else UiSymbol.SHIELD,tone=if(item.changed) Tone.DANGER else Tone.ACCENT,stacked=true,
        confirm=if(!item.changed) DialogAction(trustLabel ?: stringResource(R.string.host_key_trust),onTrust,trustTag) else null,
        dismiss=DialogAction(stringResource(if(item.changed) R.string.common_close else R.string.common_cancel),onDismiss)) {
        route?.let { RouteChips(it) }
        FingerprintBlock(item.endpoint.substringBefore("|via:"),item.fingerprint,valueTag=fingerprintTag)
    }
}

@Composable
private fun ServerCreateMenu(
    profile: ServerProfile, row: OrcaRow, tmuxBlocked: Boolean, onTmux: () -> Unit,
    onShell: (List<WorkspaceRef>) -> Unit, onChat: (List<WorkspaceRef>) -> Unit,
    onPair: () -> Unit, onRefresh: () -> Unit
) {
    var expanded by remember(profile.id) { mutableStateOf(false) }
    Box {
        AppIconButton(UiSymbol.PLUS, stringResource(R.string.home_new_session), { expanded = true },
            Modifier.testTag("new-session-${profile.id}"))
        DropdownMenu(expanded, { expanded = false }, shape = RoundedCornerShape(14.dp)) {
            val local = row.snapshot?.workspaces.orEmpty().filter { it.executionHost.isLocalServer }
            val ready = row.state == BackendConnectionState.READY && !row.identityConflict && local.isNotEmpty()
            if (profile.enableTmux) {
                DropdownMenuItem(text = { Text(stringResource(R.string.home_new_tmux)) },
                    leadingIcon = { AppIcon(UiSymbol.TERMINAL) }, enabled = !tmuxBlocked,
                    modifier = Modifier.testTag("new-tmux-${profile.id}"), onClick = { expanded = false; onTmux() })
                HorizontalDivider()
            }
            DropdownMenuItem(text = { Text(stringResource(R.string.chat_start_new)) },
                leadingIcon = { AppIcon(UiSymbol.SPARKLE) }, enabled = ready && row.canStartChat,
                modifier = Modifier.testTag("new-chat-${profile.id}"), onClick = { expanded = false; onChat(local) })
            DropdownMenuItem(text = { Text(stringResource(R.string.orca_new_terminal)) },
                leadingIcon = { AppIcon(UiSymbol.TERMINAL) }, enabled = ready && row.canCreate,
                modifier = Modifier.testTag("new-orca-${profile.id}"), onClick = { expanded = false; onShell(local) })
            if (!ready || !row.canStartChat || !row.canCreate) {
                val pair = row.identityConflict || row.state == BackendConnectionState.PAIRING_REQUIRED ||
                    row.state == BackendConnectionState.REVOKED
                val action = when {
                    pair -> R.string.orca_menu_auth
                    row.refreshing -> R.string.orca_syncing
                    row.state == BackendConnectionState.READY && local.isEmpty() -> R.string.orca_no_workspaces
                    else -> R.string.orca_refresh_list
                }
                DropdownMenuItem(text = { Text(stringResource(action)) }, enabled = !row.refreshing,
                    leadingIcon = { AppIcon(if (pair) UiSymbol.KEY else UiSymbol.REFRESH) },
                    onClick = { expanded = false; if (pair) onPair() else onRefresh() })
            }
        }
    }
}
