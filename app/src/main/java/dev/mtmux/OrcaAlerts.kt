package dev.mtmux

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.*
import androidx.core.content.edit
import dev.mtmux.core.*
import dev.mtmux.orca.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

internal const val ALERT_ACTION = "dev.mtmux.ORCA_ALERT."

internal data class OrcaAlert(val profile: ServerProfile, val item: InventoryItem, val approval: Boolean, val token: String)

internal fun SessionActivity.alerts(profile: ServerProfile, generation: Long): List<OrcaAlert> {
    val ref = item.ref.copy(authGeneration = generation)
    require(ref.profileId == profile.id && ref.kind == SessionKind.CHAT)
    fun alert(approval: Boolean, id: String): OrcaAlert {
        val fields = listOf(profile.id, generation.toString(), requireNotNull(ref.runtimeId), requireNotNull(ref.workspaceId),
            requireNotNull(ref.agent), ref.stableId, approval.toString(), id)
        val hash = MessageDigest.getInstance("SHA-256")
        for (field in fields) hash.update("${field.length}:$field".encodeToByteArray())
        val token = hash.digest().joinToString("") { "%02x".format(it) }
        return OrcaAlert(profile, item.copy(ref = ref), approval, token)
    }
    return approvals.map { alert(true, it) } + listOfNotNull(completed?.let { alert(false, it) })
}

// A full read on first enable establishes a baseline. Reconnects retain only unread, still valid events.
internal data class AlertState(val seen: Set<String> = emptySet(), val unread: Set<String> = emptySet()) {
    fun reconcile(current: List<OrcaAlert>, initial: Boolean): AlertState {
        val visible = current.filter { it.token in unread || (it.token !in seen && (it.approval || !initial)) }
        val active = current.map { it.token }.toSet()
        return AlertState(active + (seen - active).take(4096), visible.map { it.token }.toSet())
    }
}

/** All mutation is confined to Main. An enabled host owns a separate SSH transport only while started. */
internal class OrcaAlerts(
    private val context: Context, private val scope: CoroutineScope, private val revoked: (String) -> Unit
) {
    private val profiles = ServerProfiles(context)
    private val organization = ServerOrganization(context)
    private val auth = OrcaAuthStore(context)
    private val prefs = context.getSharedPreferences("orca-alerts", Context.MODE_PRIVATE)
    private val pins = context.getSharedPreferences("host-pins", Context.MODE_PRIVATE)
    private val observed = listOf(pins, context.getSharedPreferences("server-profiles", Context.MODE_PRIVATE),
        context.getSharedPreferences("orca-auth", Context.MODE_PRIVATE))
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val enabled = mutableStateMapOf<String, Long>()
    private val hosts = mutableMapOf<String, Host>()
    private var started = false
    val inbox = mutableStateListOf<OrcaAlert>()
    val offline = mutableStateMapOf<String, Boolean>()
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { source, key ->
        if (source != observed[1] || key == null || key == "profiles" || key.startsWith("folder") ||
            key.startsWith("credential:")) scope.launch { if (started) sync() }
    }

    fun start() {
        started = true
        observed.forEach { it.registerOnSharedPreferenceChangeListener(listener) }
        sync()
    }

    fun stop() {
        started = false
        observed.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) }
        hosts.values.forEach { it.close() }
        hosts.clear()
    }

    fun enabled(id: String) = id in enabled
    fun enable(id: String, value: Boolean) {
        if (value) prefs.edit { putLong("enabled:$id", auth.generation(id)) } else forget(id)
        if (started) sync()
    }

    private fun forget(id: String) {
        prefs.getStringSet("unread:$id", null)?.forEach { manager.cancel(it, 1) }
        prefs.edit {
            remove("enabled:$id")
            remove("seen:$id")
            remove("unread:$id")
        }
        enabled.remove(id)
    }

    private fun sync() {
        val all = profiles.all().associateBy { it.id }
        for (id in prefs.all.keys.filter { it.startsWith("enabled:") }.map { it.substringAfter(':') }) {
            val p = all[id]
            val record = auth.record(id)
            if (p?.enableOrca != true || record == null || record.revoked ||
                record.authGeneration != prefs.getLong("enabled:$id", -1) ||
                record.verifiedRouteRevision != profiles.orcaTargetRevision(p) || auth.conflictingProfiles(id).isNotEmpty()) {
                forget(id)
            } else enabled[id] = record.authGeneration
        }
        for ((id, host) in hosts.toMap()) {
            if (!host.valid()) {
                host.close()
                hosts.remove(id)
            }
        }
        for (id in enabled.keys) {
            if (id in hosts || collapsed(id)) continue
            val profile = all[id] ?: continue
            val record = auth.record(id) ?: continue
            val host = Host(profile, record, profiles.connectionRevision(profile))
            hosts[id] = host
            host.job = scope.launch { host.run() }
        }
    }

    private fun collapsed(id: String) = organization.folderOf(id)?.let(organization::collapsed) == true

    suspend fun resolve(token: String): OrcaAlert? {
        // A cold notification tap may arrive before the initial full read.
        val id = enabled.keys.singleOrNull { token in prefs.getStringSet("unread:$it", null).orEmpty() } ?: return null
        val host = hosts[id] ?: return null
        val alert = withTimeoutOrNull(15000) {
            while (host.valid() && !host.ready && offline[id] != true) delay(100)
            val prior = inbox.singleOrNull { it.token == token } ?: return@withTimeoutOrNull null
            try {
                host.refresh(setOf(prior.item.ref.stableId))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e is OrcaAuthRejectedException) host.revoke()
                return@withTimeoutOrNull null
            }
            inbox.singleOrNull { host.valid() && it.token == token }
        } ?: return null
        manager.cancel(token, 1)
        if (!alert.approval) {
            val unread = prefs.getStringSet("unread:$id", null).orEmpty() - token
            prefs.edit { putStringSet("unread:$id", unread) }
            inbox.remove(alert)
        }
        return alert
    }

    private inner class Host(val profile: ServerProfile, val record: OrcaAuthRecord, val revision: String) {
        val id = profile.id
        var job: Job? = null
        var ready = false
        private var ssh: SshClient? = null
        private var feed: OrcaActivityFeed? = null
        private val lock = Mutex()
        private val current = mutableMapOf<String, List<OrcaAlert>>()

        fun valid() = started && hosts[id] === this && enabled[id] == record.authGeneration &&
            auth.record(id) == record && !collapsed(id) && profile in profiles.all() &&
            profiles.connectionRevision(profile) == revision && profiles.orcaTargetRevision(profile) == record.verifiedRouteRevision

        fun close() {
            job?.cancel()
            ssh?.cancel()
            inbox.removeAll { it.profile.id == id }
            offline.remove(id)
        }

        suspend fun refresh(only: Set<String>?) = lock.withLock {
            val live = checkNotNull(feed)
            val activities = withContext(Dispatchers.IO) { live.read(only) }
            check(valid() && feed === live)
            if (only == null) current.clear() else only.forEach(current::remove)
            for (activity in activities) current[activity.item.ref.stableId] = activity.alerts(profile, record.authGeneration)
            val candidates = current.values.flatten()
            val old = AlertState(prefs.getStringSet("seen:$id", null).orEmpty(), prefs.getStringSet("unread:$id", null).orEmpty())
            val next = old.reconcile(candidates, !prefs.contains("seen:$id"))
            if (old != next || !prefs.contains("seen:$id")) prefs.edit {
                putStringSet("seen:$id", next.seen)
                putStringSet("unread:$id", next.unread)
            }
            (old.unread - next.unread).forEach { manager.cancel(it, 1) }
            inbox.removeAll { it.profile.id == id }
            inbox.addAll(candidates.filter { it.token in next.unread })
            candidates.filter { it.token in next.unread && it.token !in old.seen }.forEach { post(it) }
            ready = true
            offline.remove(id)
        }

        fun revoke() {
            if (valid() && auth.markRevoked(id, record.authGeneration, OrcaInventoryCache(context))) {
                profiles.forgetOrca(id)
                revoked(id)
            }
        }

        suspend fun run() {
            var retry = 1000L
            while (valid()) {
                val connection = SshClient(object : PinStore {
                    override fun get(endpoint: String) = pins.getString(endpoint, null)
                })
                ssh = connection
                try {
                    val live = withContext(Dispatchers.IO) {
                        val device = checkNotNull(auth.loadDevice(id, record.authGeneration))
                        connection.connect(profiles.login(profile))
                        OrcaActivityFeed(MobileClient(connection, record.port, record.runtimeId), device, id, record.runtimeId)
                    }
                    check(valid())
                    feed = live
                    coroutineScope {
                        val events = Channel<String>(64)
                        val full = java.util.concurrent.atomic.AtomicBoolean(true)
                        launch(Dispatchers.IO) {
                            live.watch { session ->
                                if (session == null) full.set(true)
                                if (!events.trySend(session.orEmpty()).isSuccess) full.set(true)
                            }
                            error("Orca status stream closed")
                        }
                        try {
                            while (isActive && valid()) {
                                val first = withTimeoutOrNull(60_000) { events.receive() }
                                val ids = mutableSetOf<String>()
                                if (first != null) ids.add(first)
                                delay(350)
                                while (true) ids.add(events.tryReceive().getOrNull() ?: break)
                                refresh(if (full.getAndSet(false) || first == null || "" in ids) null else ids)
                                retry = 1000L
                            }
                        } finally {
                            connection.cancel()
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException || !valid()) return
                    if (e is OrcaAuthRejectedException) {
                        revoke()
                        return
                    }
                    if (e is OrcaRuntimeChangedException) {
                        // The preference listener replaces this subscription after a successful rebind.
                        withContext(Dispatchers.IO) {
                            runCatching { auth.confirmRuntime(record, e.runtimeId, e.appVersion) }
                        }
                    }
                    if (valid()) offline[id] = true
                } finally {
                    connection.cancel()
                    feed = null
                    ready = false
                    if (hosts[id] === this) inbox.removeAll { it.profile.id == id }
                    withContext(NonCancellable + Dispatchers.IO) { connection.close() }
                }
                delay(retry)
                retry = (retry * 2).coerceAtMost(60_000)
            }
        }
    }

    private fun post(alert: OrcaAlert) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!manager.areNotificationsEnabled()) return
        val channel = "orca-activity"
        manager.createNotificationChannel(NotificationChannel(channel, context.getString(R.string.orca4_alerts),
            NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java).setAction(ALERT_ACTION + alert.token)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, channel)
            .setContentTitle(context.getString(if (alert.approval) R.string.orca4_approval else R.string.orca4_done))
            .setContentText(context.getString(R.string.orca4_open))
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setVisibility(Notification.VISIBILITY_SECRET).setOnlyAlertOnce(true).setAutoCancel(true)
            .setContentIntent(open).build()
        try { manager.notify(alert.token, 1, notification) } catch (_: SecurityException) { /* Permission changed. */ }
    }
}
