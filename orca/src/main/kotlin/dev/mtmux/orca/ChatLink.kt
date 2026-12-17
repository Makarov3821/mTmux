package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.serialization.json.*

/** A workspace or a label alone never proves that a PTY belongs to an agent session. */
data class ChatLink(val workspace: String, val session: String, val handle: String, val incarnation: String) {
    companion object {
        internal fun bindings(listing: JsonObject): List<ChatLink> {
            if (listing["truncated"] == JsonPrimitive(true)) return emptyList()
            val results = mutableListOf<ChatLink>()
            for (frame in (listing["snapshots"] as? JsonArray).orEmpty()) {
                val snapshot = frame as? JsonObject ?: continue
                val work = snapshot.text("worktree")?.takeIf(String::isNotBlank) ?: continue
                val tabs = (snapshot["tabs"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                val registry = snapshot["agentSenderAssociations"] as? JsonObject ?: continue
                val associations = (registry["associations"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                    .filter { it.text("worktreeId") == work && !it.text("paneKey").isNullOrBlank() }
                for (group in associations.groupBy { it.text("paneKey") }.values) {
                    val session = group.mapNotNull { it.text("sessionId") }.distinct().singleOrNull() ?: continue
                    if (tabs.count { it.text("type") == "agent-session" && it.text("sessionId") == session } != 1) continue
                    val terminal = tabs.singleOrNull { tab ->
                        tab.text("type") == "terminal" && !tab.text("terminal").isNullOrBlank() &&
                            group.any { it.text("identity") == tab.text("terminal") }
                    } ?: continue
                    val incarnation = terminal.text("incarnationId")?.takeIf(String::isNotBlank) ?: continue
                    results.add(ChatLink(work, session, terminal.text("terminal")!!, incarnation))
                }
            }
            return results.filter { link ->
                results.count { it.session == link.session || it.handle == link.handle } == 1
            }
        }

        fun resolve(client: MobileClient, device: MobileDevice, origin: SessionRef): InventoryItem? =
            client.connected(device, OrcaChat.readCapabilities) { rpc ->
                val listing = rpc.call("session.tabs.listAll").jsonObject
                val binding = bindings(listing).singleOrNull { link ->
                    link.workspace == origin.workspaceId && when (origin.kind) {
                        SessionKind.CHAT -> link.session == origin.stableId
                        SessionKind.TERMINAL -> link.handle == origin.handle && link.incarnation == origin.incarnationId
                    }
                } ?: return@connected null
                val result = OrcaInventory.fetch(rpc, origin.profileId, device.server, checkNotNull(origin.runtimeId))
                if (!result.snapshot.complete || binding !in result.links) return@connected null
                val items = result.snapshot.items.filter {
                    it.ref.workspaceId == binding.workspace && it.ref.executionHost?.isLocalServer == true && !it.orphaned
                }
                val chat = items.singleOrNull { it.ref.kind == SessionKind.CHAT && it.ref.stableId == binding.session }
                    ?: return@connected null
                val terminal = items.singleOrNull { it.ref.kind == SessionKind.TERMINAL &&
                    it.ref.handle == binding.handle && it.ref.incarnationId == binding.incarnation } ?: return@connected null
                if (origin.kind == SessionKind.TERMINAL) chat
                else terminal.takeIf { chat.ref.agent == origin.agent && result.capabilities.terminalAttach }
            }
    }
}
