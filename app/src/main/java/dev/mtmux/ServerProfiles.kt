package dev.mtmux

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.Base64

data class ServerProfile(
    val id: String = UUID.randomUUID().toString(), val name: String,
    val host: String, val port: Int, val user: String, val path: String,
    val keyAuthentication: Boolean, val enableTmuxMouse: Boolean = true, val jumps: List<JumpHost> = emptyList(),
    val enableTmux: Boolean = true, val enableOrca: Boolean = false,
    val orcaPort: Int = 0, val orcaCliPath: String = "orca-ide", val orcaDataDir: String = ""
)

class ServerProfiles(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val preferences = context.getSharedPreferences("server-profiles", Context.MODE_PRIVATE)
    private val doctorPreferences = context.getSharedPreferences("tmux-doctor", Context.MODE_PRIVATE)
    private val cipher = CredentialCipher()
    private val pins = context.getSharedPreferences("host-pins", Context.MODE_PRIVATE)
    fun all(): List<ServerProfile> = parseProfilesJson(preferences.getString("profiles", "[]") ?: "[]")

    /** Opaque revision for Orca route verification: changes on host, port, user, jump chain, or host pin changes. */
    fun sshRouteRevision(profile: ServerProfile): String {
        val fields = listOf(profile.host, profile.port.toString(), profile.user, profile.routeContext()) +
            profile.trustEndpoints().sorted().flatMap { listOf(it, pins.getString(it, null).orEmpty()) }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fields.forEach { field ->
            val bytes = field.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return Base64.getEncoder().encodeToString(digest.digest())
    }
    fun orcaTargetRevision(profile: ServerProfile): String {
        val target = listOf(sshRouteRevision(profile), profile.orcaPort.toString(),
            profile.orcaCliPath, profile.orcaDataDir).joinToString("\u0000")
        return Base64.getEncoder().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(target.toByteArray()))
    }

    internal fun forgetChat(key: ChatKey) {
        val retained = recent().filterNot { it.isChat && it.chatKey() == key }
        check(preferences.edit().putString("recent-tasks", encodeTasks(retained)).commit())
    }

    fun forgetOrca(profileId: String) {
        val retained = recent().filterNot { it.isOrca && it.profileId == profileId }
        check(preferences.edit().putString("recent-tasks", encodeTasks(retained)).commit())
    }

    fun last(): String? = preferences.getString("last", null)
    /** Opaque revision for foreground SSH reuse; includes credentials and every scoped host pin. */
    fun connectionRevision(profile: ServerProfile): String {
        val fields = listOf(encode(listOf(profile)), preferences.getString("credential:${profile.id}", null).orEmpty()) +
            profile.trustEndpoints().sorted().flatMap { listOf(it, pins.getString(it, null).orEmpty()) }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fields.forEach { field ->
            val bytes = field.toByteArray(Charsets.UTF_8)
            digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return Base64.getEncoder().encodeToString(digest.digest())
    }
    fun recent(): List<RecentTask> {
        val profiles = all()
        return runCatching {
            val array = JSONArray(preferences.getString("recent-tasks", "[]"))
            (0 until array.length()).mapNotNull { i -> runCatching { RecentTask.decode(array.getString(i)) }.getOrNull() }
                .filter { task -> profiles.any { task.matches(it) } }.sortedByDescending { it.usedAt }.take(10)
        }.getOrDefault(emptyList())
    }
    private fun encodeTasks(tasks: List<RecentTask>) = JSONArray().also { array -> tasks.forEach { array.put(it.encode()) } }.toString()
    fun rememberTask(task: RecentTask) {
        check(all().any { task.matches(it) }) { "profile changed; recent task not saved" }
        val tasks = listOf(task) + recent().filterNot {
            if (task.isOrca) {
                it.backend == task.backend && it.profileId == task.profileId &&
                    (!task.isChat || it.orcaGeneration == task.orcaGeneration && it.orcaWorkspaceId == task.orcaWorkspaceId && it.orcaAgent == task.orcaAgent) &&
                    it.orcaRuntimeId == task.orcaRuntimeId && it.orcaHandle == task.orcaHandle
            } else {
                !it.isOrca && it.profileId == task.profileId && (it.identity == task.identity ||
                    it.hostKey != task.hostKey || (it.binding != null && task.binding != null &&
                    (it.binding!!.pane == task.binding!!.pane ||
                        it.identity!!.split(':').take(2) != task.identity!!.split(':').take(2))))
            }
        }
        check(preferences.edit().putString("recent-tasks", encodeTasks(tasks.take(10))).putString("last", task.profileId).putLong("used:${task.profileId}", task.usedAt).commit()) { "recent task commit failed" }
    }
    fun credentials(profile: ServerProfile): SavedCredentials? {
        val encoded = preferences.getString("credential:${profile.id}", null) ?: return null
        val bytes = cipher.decrypt(profile, encoded)
        try {
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            fun decode(j: JSONObject) = SavedCredentials(j.getString("password"), j.optString("privateKey").takeIf { it.isNotEmpty() }
                ?.let { Base64.getDecoder().decode(it) }, j.getString("passphrase"))
            val root = decode(json)
            val hops = json.optJSONObject("jumps")
            return SavedCredentials(root.password, root.privateKey, root.passphrase,
                hops?.keys()?.asSequence()?.associateWith { decode(hops.getJSONObject(it)) } ?: emptyMap())
        } finally { bytes.fill(0) }
    }
    fun save(profile: ServerProfile, credentials: SavedCredentials? = null, verifiedPins: Map<String, String> = emptyMap()) {
        require(profile.trustEndpoints().containsAll(verifiedPins.keys))
        // Encryption must succeed before changing metadata. One commit stores both.
        val encrypted = credentials?.let {
            require(!profile.keyAuthentication || it.privateKey != null) { "private key required" }
            fun encodeCredential(key: Boolean, secret: SavedCredentials): JSONObject {
                require(!key || secret.privateKey != null) { "private key required" }
                return JSONObject().put("password", if (key) "" else secret.password)
                    .put("privateKey", if (key) Base64.getEncoder().encodeToString(secret.privateKey!!) else "")
                    .put("passphrase", if (key) secret.passphrase else "")
            }
            val hops = JSONObject()
            profile.jumps.forEach { hop -> hops.put(hop.id, encodeCredential(hop.keyAuthentication, it.jumps[hop.id] ?: error("missing jump credentials"))) }
            val bytes = JSONObject().put("jumps", hops).put("password", if (profile.keyAuthentication) "" else it.password)
                .put("privateKey", if (profile.keyAuthentication) Base64.getEncoder().encodeToString(it.privateKey!!) else "")
                .put("passphrase", if (profile.keyAuthentication) it.passphrase else "").toString().toByteArray(Charsets.UTF_8)
            try { cipher.encrypt(profile, bytes) } finally { bytes.fill(0) }
        }
        val existing = all()
        val profiles = if (existing.any { it.id == profile.id }) existing.map { if (it.id == profile.id) profile else it } else existing + profile
        val editor = preferences.edit().putString("profiles", encode(profiles)).putString("last", profile.id)
        val previous = all().firstOrNull { it.id == profile.id }
        if (previous != null) {
            val routeChanged = previous.host != profile.host || previous.port != profile.port ||
                previous.user != profile.user || previous.routeContext() != profile.routeContext()
            val tmuxChanged = routeChanged || previous.path != profile.path
            val orcaChanged = orcaTargetRevision(previous) != orcaTargetRevision(profile)
            if (tmuxChanged) editor.remove("probe:${profile.id}").remove("cache:${profile.id}")
            if (tmuxChanged || orcaChanged) editor.putString("recent-tasks", encodeTasks(recent().filterNot {
                it.profileId == profile.id && (if (it.isOrca) orcaChanged else tmuxChanged && it.binding != null)
            }))
        }
        if (encrypted != null) editor.putString("credential:${profile.id}", encrypted)
        // Local encryption and validation finish before any trust record is written.
        val added = verifiedPins.filter { (endpoint, key) ->
            val current = pins.getString(endpoint, null)
            if (current != null && current != key) throw AppError(R.string.editor_pin_changed)
            current == null
        }
        if (added.isNotEmpty()) check(pins.edit().also { e -> added.forEach { (endpoint, key) -> e.putString(endpoint, key) } }.commit()) { "pin commit failed" }
        try { check(editor.commit()) { "profile commit failed" } }
        catch (error: Exception) {
            // Roll back only keys this save introduced; never remove another operation's pin.
            pins.edit().also { e -> added.forEach { (endpoint, key) -> if (pins.getString(endpoint, null) == key) e.remove(endpoint) } }.commit()
            throw error
        }
    }
    fun delete(id: String) {
        val profiles = all()
        val unusedPins = profiles.firstOrNull { it.id == id }?.trustEndpoints().orEmpty() -
            profiles.filterNot { it.id == id }.flatMap { it.trustEndpoints() }.toSet()
        check(preferences.edit().putString("profiles", encode(profiles.filterNot { it.id == id }))
            .putString("last", last()?.takeUnless { it == id }).remove("folder-of:$id").remove("used:$id").remove("credential:$id").remove("cache:$id").remove("probe:$id").remove("collapsed:$id").putString("recent-tasks", encodeTasks(recent().filterNot { it.profileId == id })).commit()) { "profile delete failed" }
        pins.edit().also { editor -> unusedPins.forEach { editor.remove(it) } }.apply()
        doctorPreferences.edit().remove("report:$id").remove("availability:$id").remove("receipt:$id").apply()
        runCatching { OrcaAuthStore(appContext).clearLocal(id, OrcaInventoryCache(appContext)) }
    }
    private fun encode(profiles: List<ServerProfile>): String = encodeProfilesJson(profiles)

    companion object {
        internal fun parseProfilesJson(raw: String): List<ServerProfile> {
            val array = JSONArray(raw)
            return (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                ServerProfile(
                    id = item.getString("id"),
                    name = item.getString("name"),
                    host = item.getString("host"),
                    port = item.getInt("port"),
                    user = item.getString("user"),
                    path = item.getString("path"),
                    keyAuthentication = item.getBoolean("keyAuthentication"),
                    enableTmuxMouse = item.optBoolean("enableTmuxMouse", true),
                    jumps = item.optJSONArray("jumps")?.let { a -> (0 until a.length()).map { JumpHost.parse(a.getJSONObject(it)) } } ?: emptyList(),
                    enableTmux = item.optBoolean("enableTmux", true),
                    enableOrca = item.optBoolean("enableOrca", false),
                    orcaPort = item.optInt("orcaPort", 0).takeIf { it in 0..65535 } ?: 0,
                    orcaCliPath = item.optString("orcaCliPath", "orca-ide").ifBlank { "orca-ide" },
                    orcaDataDir = item.optString("orcaDataDir", "")
                )
            }
        }

        internal fun encodeProfilesJson(profiles: List<ServerProfile>): String {
            val array = JSONArray()
            profiles.forEach { profile ->
                array.put(
                    JSONObject().put("id", profile.id).put("name", profile.name)
                        .put("host", profile.host).put("port", profile.port).put("user", profile.user)
                        .put("path", profile.path).put("keyAuthentication", profile.keyAuthentication)
                        .put("enableTmuxMouse", profile.enableTmuxMouse)
                        .put("jumps", JSONArray().also { a -> profile.jumps.forEach { a.put(it.json()) } })
                        .put("enableTmux", profile.enableTmux)
                        .put("enableOrca", profile.enableOrca)
                        .put("orcaPort", profile.orcaPort)
                        .put("orcaCliPath", profile.orcaCliPath)
                        .put("orcaDataDir", profile.orcaDataDir)
                )
            }
            return array.toString()
        }
    }
}
