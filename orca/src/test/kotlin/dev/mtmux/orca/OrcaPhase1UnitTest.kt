package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import java.security.SecureRandom
import java.util.Base64
import kotlin.test.*

class OrcaPhase1UnitTest {
    @Test fun compatibleMajorStillRequiresKnownProtocol() {
        fun status(version: String?, protocol: Int) = buildJsonObject {
            if (version != null) put("appVersion", version)
            put("protocolVersion", protocol)
        }
        for (version in listOf("1.4.300", "1.4.309", "1.4.321", "1.18.0", "1.99.13-beta.2+build")) {
            for (protocol in 2..3) OrcaInventory.checkProtocol(status(version, protocol))
        }
        for (version in listOf(null, "", "1", "1.", "1.x", "10.4.321", "2.0.0", "0.99.0", "1.4.321oops"))
            assertFailsWith<OrcaIncompatibleVersionException> { OrcaInventory.checkProtocol(status(version, 3)) }
        for (protocol in listOf(0, 1, 4))
            assertFailsWith<OrcaIncompatibleVersionException> { OrcaInventory.checkProtocol(status("1.4.321", protocol)) }
    }

    @Test fun onlySuccessfulMatchingStatusCanReportARestart() {
        val reply = json("""{"id":"a","ok":true,"_meta":{"runtimeId":"next"},"result":{"appVersion":"1.4.321","protocolVersion":3}}""")
        fun parse(r: JsonObject) = rpcResult("old", r, "a", "status.get")
        assertEquals("next", assertFailsWith<OrcaRuntimeChangedException> { parse(reply) }.runtimeId)
        assertFailsWith<RpcRejectedException> { parse(JsonObject(reply + ("ok" to JsonPrimitive(false)))) }
        for (invalid in listOf(
            { rpcResult("old", reply, "b", "status.get") },
            { rpcResult("old", reply, "a", "terminal.send") },
            { parse(JsonObject(reply + ("_meta" to json("""{"runtimeId":""}""")))) },
            { parse(JsonObject(reply + ("_meta" to json("""{"runtimeId":null}""")))) },
            { parse(JsonObject(reply + ("result" to json("""{"appVersion":"2.0.0","protocolVersion":3}""")))) },
            { parse(JsonObject(reply + ("result" to json("""{"appVersion":"1.4.321","protocolVersion":3,"runtimeId":"other"}""")))) }
        )) assertFalse(assertFails { invalid() } is OrcaRuntimeChangedException)
    }

    @Test fun truncatedListExpandsAndIncompleteResponsesAreNotAuthoritative() {
        val requested = mutableListOf<Int>()
        val response = OrcaInventory.listAll("terminals") { limit ->
            requested += limit
            buildJsonObject {
                put("totalCount", 201)
                put("truncated", limit < 201)
                putJsonArray("terminals") { repeat(minOf(limit, 201)) { add(it) } }
            }
        }
        assertEquals(listOf(200, 400), requested)
        assertEquals(201, response.getValue("terminals").jsonArray.size)
        assertTrue(OrcaInventory.complete(response, "terminals"))
        assertFalse(OrcaInventory.complete(null, "agents"))
        assertFalse(OrcaInventory.complete(json("""{"agents":[],"totalCount":10}"""), "agents"))
        assertFalse(OrcaInventory.complete(json("""{"agents":[],"hostScope":{"omittedHostIds":["other"]}}"""), "agents"))
        val limited = OrcaInventory.listAll("agents") { json("""{"agents":[],"truncated":true}""") }
        assertFalse(OrcaInventory.complete(limited, "agents"))
    }

    @Test fun workspaceProjectMembershipFollowsRepoIdEvenForDuplicateNames() {
        val worktrees = json("""{"worktrees":[
            {"id":"ws1","repoId":"repo1","displayName":"main"},
            {"id":"ws2","repoId":"repo2","displayName":"main"}]}""")
        val projects = json("""{"projects":[
            {"id":"p1","displayName":"alpha","sourceRepoIds":["repo1"]},
            {"id":"p2","displayName":"beta","sourceRepoIds":["repo2"]}]}""")
        val result = OrcaInventory.parseWorkspaces(worktrees, projects, json("{}"), "rt")
        assertEquals(listOf("p1" to "alpha", "p2" to "beta"), result.map { it.projectId to it.projectName })
    }

    @Test fun onlyUnambiguousAgentPaneKeysBindToTerminals() {
        val agents = json("""{"agents":[{"paneKey":"tab:one","state":"running"},{"paneKey":"tab:two","status":"needs_approval"}]}""")
        val terminals = buildJsonArray {
            add(json("""{"tabId":"tab","leafId":"one","handle":"a"}"""))
            add(json("""{"tabId":"tab","leafId":"two","handle":"b"}"""))
            add(json("""{"tabId":"tab","leafId":"two","handle":"c"}"""))
        }
        val states = OrcaInventory.parseStates(null, agents, terminals)
        assertEquals(setOf("a"), states.keys)
        assertEquals(AgentState.RUNNING, states.getValue("a").first)
    }

    @Test fun terminalAgentUsesReportedIdentityAndOnlyUnambiguousRootPanes() {
        val terminals = json("""{"terminals":[
            {"handle":"a","tabId":"t","leafId":"1","agentIdentity":"codex"},
            {"handle":"b","tabId":"t","leafId":"2"},
            {"handle":"c","tabId":"t","leafId":"3"},
            {"handle":"d","tabId":"t","leafId":"4"},
            {"handle":"e","tabId":"t","leafId":"4"},
            {"handle":"f","tabId":"t","leafId":"5"},
            {"handle":"g","tabId":"t","leafId":"6"}]}""").getValue("terminals").jsonArray
        val ps = json("""{"worktrees":[{"agents":[
            {"paneKey":"t:1","agentType":"claude"},{"paneKey":"t:2","agentType":"opencode"},
            {"paneKey":"t:2","parentPaneKey":"t:1","agentType":"codex"},
            {"paneKey":"t:4","agentType":"codex"},{"paneKey":"t:5","agentType":"claude"}]}]}""")
        val agents = json("""{"agents":[{"paneKey":"t:3","agent":"kiro","kind":"terminal"},
            {"paneKey":"t:5","agent":"codex"},{"paneKey":"t:6","kind":"chat","agent":"claude"}]}""")
        assertEquals(mapOf("a" to "codex", "b" to "opencode", "c" to "kiro"),
            OrcaInventory.terminalAgents(terminals, ps, agents))
    }

    @Test fun repoNameFillsMissingProjectWithoutChangingTheWorkspaceBinding() {
        val work = json("""{"worktrees":[{"id":"w","path":"/repo/review","displayName":"review"}]}""")
        val ps = json("""{"worktrees":[{"worktreeId":"w","repoId":"r","repo":"atlas","branch":"refs/heads/fix"}]}""")
        val result = OrcaInventory.parseWorkspaces(work, null, json("{}"), "rt", ps).single()
        assertEquals("atlas", result.projectName)
        assertEquals("refs/heads/fix", result.branch)
        assertEquals("/repo/review", result.path)
    }

    @Test fun parseRuntimeTransportsDistinguishesLoopbackFromWideBind() {
        val loopbackJson = """{"transports":[{"kind":"unix","endpoint":"/tmp/a.sock"},{"kind":"websocket","endpoint":"ws://127.0.0.1:27851"}]}"""
        assertEquals(27851 to true, OrcaDiscovery.parseRuntimeTransports(loopbackJson))

        val wideJson = """{"transports":[{"kind":"websocket","endpoint":"ws://0.0.0.0:6768"}]}"""
        assertEquals(6768 to false, OrcaDiscovery.parseRuntimeTransports(wideJson))

        val noWsJson = """{"transports":[{"kind":"unix","endpoint":"/tmp/a.sock"}]}"""
        assertEquals(null to null, OrcaDiscovery.parseRuntimeTransports(noWsJson))
    }

    @Test fun cliCommandSetsNonInteractivePathAndOptionalDataDir() {
        val cmdDefault = OrcaDiscovery.cliCommand("orca-ide", "", "status")
        assertTrue(cmdDefault.contains("PATH=\"\$HOME/.orca/cli/bin:\$PATH\""))
        assertTrue(cmdDefault.contains("ORCA_ENVIRONMENT=local"))
        assertTrue(cmdDefault.endsWith("'orca-ide' status --environment local --json"))
        assertFalse(cmdDefault.contains("ORCA_USER_DATA_PATH="))

        val cmdCustom = OrcaDiscovery.cliCommand("/opt/orca/orca-ide", "/srv/orca data", "pair --mobile --address 127.0.0.1")
        assertTrue(cmdCustom.contains("ORCA_USER_DATA_PATH='/srv/orca data'"))
        assertTrue(cmdCustom.contains("'/opt/orca/orca-ide' pair --mobile --address 127.0.0.1 --environment local --json"))
    }

    @Test fun manualOfferImportValidatesScopeAndParsesSuggestedPort() {
        val pubKey = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        val payload = """{"v":2,"scope":"mobile","endpoint":"ws://192.168.1.5:6768","publicKeyB64":"$pubKey","deviceToken":"tok-abc"}"""
        val url = "orca://pair?code=" + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())

        val imported = MobileOffer.fromPairingUrl(url)
        assertEquals(pubKey, imported.serverPublicKey)
        assertEquals(6768, imported.suggestedPort)

        // When pinned loopback port is required, LAN endpoint must be rejected.
        assertFailsWith<IllegalArgumentException> { MobileOffer.fromPairingUrl(url, requireLoopbackPort = 6768) }

        // Runtime scope offer must be rejected.
        val runtimePayload = """{"v":2,"scope":"runtime","endpoint":"ws://127.0.0.1:6768","publicKeyB64":"$pubKey","deviceToken":"tok-abc"}"""
        val runtimeUrl = "orca://pair?code=" + Base64.getUrlEncoder().withoutPadding().encodeToString(runtimePayload.toByteArray())
        assertFailsWith<IllegalArgumentException> { MobileOffer.fromPairingUrl(runtimeUrl) }
    }

    @Test fun storedDeviceRoundTripPreservesKeyAndIdentity() {
        val pubKey = Base64.getEncoder().encodeToString(ByteArray(32) { 9 })
        val priv = Ed25519PrivateKeyParameters(SecureRandom()).encoded
        val device = MobileDevice.fromStored(pubKey, "dev-123", 4, priv)
        assertEquals(pubKey, device.server)
        assertEquals("dev-123", device.id)
        assertEquals(4, device.revision)
        assertContentEquals(priv, device.exportPrivateKey())
    }

    @Test fun idleStoppedCloseCodesClassifiedCorrectly() {
        assertTrue(OrcaSocketClosedException(4410, "").isIdleStopped)
        assertTrue(OrcaSocketClosedException(1012, "orcad stopping").isIdleStopped)
        assertFalse(OrcaSocketClosedException(1012, "service restart").isIdleStopped)
        assertFalse(OrcaSocketClosedException(1006, "").isIdleStopped)
    }

    @Test fun agentStateNormalizationCoversAllEightStates() {
        assertEquals(AgentState.RUNNING, OrcaInventory.normalizeAgentState("running"))
        assertEquals(AgentState.RUNNING, OrcaInventory.normalizeAgentState("working"))
        assertEquals(AgentState.AWAITING_APPROVAL, OrcaInventory.normalizeAgentState("awaiting_approval"))
        assertEquals(AgentState.AWAITING_INPUT, OrcaInventory.normalizeAgentState("waiting"))
        assertEquals(AgentState.COMPLETED, OrcaInventory.normalizeAgentState("completed"))
        assertEquals(AgentState.FAILED, OrcaInventory.normalizeAgentState("error"))
        assertEquals(AgentState.STOPPED, OrcaInventory.normalizeAgentState("exited"))
        assertEquals(AgentState.IDLE, OrcaInventory.normalizeAgentState("idle"))
        assertEquals(AgentState.UNKNOWN, OrcaInventory.normalizeAgentState("something_new"))
    }

    @Test fun sessionBackendReportsPairingRequiredWhenUnpaired() = runBlocking {
        val registry = BackendRegistry()
        val backend = OrcaSessionBackend(
            profileId = "p1",
            registry = registry,
            loadTarget = { null },
            acquireSsh = { error("must not connect ssh when unpaired") },
            releaseSsh = { _, _ -> }
        )
        backend.refresh()
        assertEquals(BackendConnectionState.PAIRING_REQUIRED, backend.connectionState.value)
        backend.close()
        assertEquals(BackendConnectionState.DISABLED, backend.connectionState.value)
    }
}
