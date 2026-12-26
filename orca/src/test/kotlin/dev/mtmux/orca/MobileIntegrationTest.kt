package dev.mtmux.orca

import dev.mtmux.core.BackendRegistry
import dev.mtmux.core.BackendConnectionState
import dev.mtmux.core.Login
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import dev.mtmux.core.PinStore
import dev.mtmux.core.SshClient
import dev.mtmux.core.Tmux
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.*

class MobileIntegrationTest {
    @Test fun realSshPairAndReconnect() {
        assumeTrue(System.getenv("MTMUX_ORCA_TEST_ID") != null)
        val cli = Tmux.quote(checkNotNull(System.getenv("MTMUX_ORCA_TEST_CLI")))
        val port = System.getenv("MTMUX_ORCA_TEST_PORT").toInt()
        val runtime = JsonPrimitive(System.getenv("MTMUX_ORCA_TEST_ID"))
        val login = Login("127.0.0.1", System.getenv("MTMUX_TEST_PORT").toInt(),
            System.getenv("MTMUX_TEST_USER"), "", File(System.getenv("MTMUX_TEST_KEY")).readBytes())
        val pins = object : PinStore {
            override fun get(endpoint: String) = System.getenv("MTMUX_TEST_HOST_KEY")
        }
        SshClient(pins).use { ssh ->
            ssh.connect(login)
            val status = ssh.exec("$cli status --environment local --json")
            assertEquals(0, status.status)
            val target = Json.parseToJsonElement(status.output).jsonObject.getValue("result")
                .jsonObject.getValue("runtime").jsonObject
            assertEquals(runtime, target["runtimeId"])
            val pair = ssh.exec("$cli pair --environment local --mobile --address 127.0.0.1 --json")
            assertEquals(0, pair.status)
            val client = MobileClient(ssh, port, runtime.content)
            val device = client.register(MobileOffer.fromCli(pair.output, port))
            assertTrue(ssh.isReusable())
            try {
                // A saved 0.10.0 pairing keeps the server and device keys across
                // restarts, but its process ID is stale. Only a new inventory may adopt it.
                BackendRegistry().use { registry ->
                    val backend = OrcaSessionBackend("test", registry,
                        loadTarget = { OrcaTargetConfig("test", port, "previous-process", device) },
                        acquireSsh = { ssh }, releaseSsh = { _, _ -> })
                    registry.register(backend)
                    val snapshot = runBlocking {
                        backend.refresh()
                        assertEquals(BackendConnectionState.READY, backend.connectionState.value)
                        checkNotNull(backend.observeInventory().first())
                    }
                    assertEquals(runtime.content, snapshot.runtimeId)
                    assertEquals(device.server, snapshot.serverPublicKey)
                    assertTrue(OrcaInventory.supportsVersion(snapshot.serverVersion))
                    assertTrue(snapshot.items.all { it.ref.runtimeId == runtime.content })
                }
                repeat(2) {
                    client.connected(device) { rpc ->
                        assertFalse(ssh.isReusable())
                        val info = rpc.call("status.get").jsonObject
                        assertEquals(target["appVersion"], info["appVersion"])
                        assertTrue(info.getValue("protocolVersion").jsonPrimitive.int >= 2)
                        assertIs<JsonArray>(rpc.call("terminal.list").jsonObject["terminals"])
                        assertIs<JsonObject>(rpc.call("project.list"))
                    }
                    assertTrue(ssh.isReusable())
                }
                SshClient(pins).use { via ->
                    via.connect(Login(login.host, login.port, login.user, "", login.privateKey,
                        jumps = listOf(login, login)))
                    MobileClient(via, port, runtime.content).connected(device) { rpc ->
                        val terminals = rpc.call("terminal.list").jsonObject.getValue("terminals").jsonArray
                        System.getenv("MTMUX_ORCA_TEST_TERMINAL")?.let { handle ->
                            val terminal = terminals.single { it.jsonObject["handle"] == JsonPrimitive(handle) }.jsonObject
                            assertEquals(JsonPrimitive("mtmux-g0"), terminal["title"])
                            verifyTerminal(rpc, handle)
                        }
                    }
                }
                assertEquals("ok", ssh.exec("printf ok").output)
            } finally {
                val revoke = ssh.exec("$cli pair revoke ${Tmux.quote(device.id)} --environment local --json")
                assertEquals(0, revoke.status)
            }
            val refused = assertFailsWith<OrcaAuthRejectedException> {
                client.connected(device) { error("Revoked device connected") }
            }
            assertEquals("Orca device authentication rejected", refused.message)
            assertTrue(ssh.isReusable())
        }
    }

    private fun verifyTerminal(rpc: MobileClient.Rpc, handle: String) {
        val terminal = rpc.attach(handle, 80, 24)
        val snapshot = generateSequence { terminal.nextEvent() }.take(20)
            .first { it["type"] == JsonPrimitive("scrollback") }
        val initial = snapshot.getValue("serialized").jsonPrimitive.content
        val pid = checkNotNull(Regex("G0-OFFLINE-([0-9]+)").find(initial)).groupValues[1]
        terminal.setPhoneFit(true)
        try {
            verifySizes(terminal, pid)
        } finally {
            terminal.setPhoneFit(false)
        }
    }

    private fun verifySizes(terminal: MobileClient.Terminal, pid: String) {
        for ((cols, rows) in listOf(60 to 32, 104 to 20, 80 to 24)) {
            terminal.resize(cols, rows)
            val marker = java.util.UUID.randomUUID().toString().take(8)
            terminal.send("echo 验证-$marker-\$MTMUX_RUN-\$\$-\$(stty size)", enter = true)
            val output = StringBuilder()
            val expected = "验证-$marker-$pid-$pid-$rows $cols"
            for (index in 1..50) {
                val event = terminal.nextEvent()
                if (event["type"] == JsonPrimitive("data")) output.append(event.getValue("chunk").jsonPrimitive.content)
                if (expected in output) break
            }
            assertTrue(expected in output, "Missing terminal output or incorrect PTY dimensions")
        }
    }
}
