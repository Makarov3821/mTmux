package dev.mtmux.orca

import dev.mtmux.core.Login
import dev.mtmux.core.PinStore
import dev.mtmux.core.SshClient
import dev.mtmux.core.Tmux
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Covers G0-03, G0-04, G0-07, G0-08, G0-09 and G0-11 against a disposable Orca fixture. */
class G0ProtocolVerificationTest {
    private fun login() = Login(
        "127.0.0.1",
        System.getenv("MTMUX_TEST_PORT").toInt(),
        System.getenv("MTMUX_TEST_USER"),
        "",
        File(System.getenv("MTMUX_TEST_KEY")).readBytes()
    )

    private fun pins() = object : PinStore {
        override fun get(endpoint: String) = System.getenv("MTMUX_TEST_HOST_KEY")
    }

    private fun connectSsh() = SshClient(pins()).apply { connect(login()) }

    @Test fun verifyG0MatrixAndEdgeCases() {
        val fixturePath = System.getenv("MTMUX_ORCA_FIXTURE")
        assumeTrue(fixturePath != null)
        val root = File(fixturePath).canonicalFile
        val config = json(File(root, "fixture.json").readText())
        val version = config.getValue("version").jsonPrimitive.content
        val runtime = config.getValue("runtime").jsonPrimitive.content
        val port = config.getValue("port").jsonPrimitive.int
        val handle = config.getValue("terminal").jsonPrimitive.content
        val cli = Tmux.quote(File(root, "data/cli/bin/orca-ide").absolutePath)
        val workDir = File(root, "work")
        val worktreeTarget = "path:${workDir.absolutePath}"

        connectSsh().use { ssh ->
            // G0-03: forwarding refused on a closed loopback port must fail cleanly and leave SSH reusable.
            val closedPort = ServerSocket(0).use { it.localPort }
            assertFailsWith<Exception> { ssh.openLoopback(closedPort).close() }
            assertTrue(ssh.isReusable(), "SSH must remain reusable after refused direct-tcpip")
            assertEquals("ok", ssh.exec("printf ok").output)

            // R-07: observe offer token before and after mobile device registration.
            val offerBefore = ssh.exec("$cli pair --environment local --mobile --address 127.0.0.1 --json")
            assertEquals(0, offerBefore.status)
            val parsedBefore = MobileOffer.fromCli(offerBefore.output, port)
            val client = MobileClient(ssh, port, runtime)
            val device = client.register(parsedBefore)
            val offerAfter = ssh.exec("$cli pair --environment local --mobile --address 127.0.0.1 --json")
            assertEquals(0, offerAfter.status)
            val parsedAfter = MobileOffer.fromCli(offerAfter.output, port)
            val device2 = client.register(parsedAfter)
            println("G0-R07[$version] offerRotatedAfterRegister=${parsedBefore.token != parsedAfter.token}")

            try {
                // G0-03: cancelling SSH while Orca socket is active aborts promptly without hanging.
                connectSsh().use { ephemeral ->
                    val cancellable = MobileClient(ephemeral, port, runtime)
                    val cancelled = CompletableFuture.supplyAsync {
                        runCatching {
                            cancellable.connected(device) { rpc ->
                                val term = rpc.attach(handle, 80, 24, intent = null)
                                waitForScrollback(term)
                                ephemeral.close()
                                repeat(16) { term.nextEvent() }
                            }
                        }
                    }.get(15, TimeUnit.SECONDS)
                    assertTrue(cancelled.isFailure, "Closing SSH must abort active Orca stream promptly")
                }

                // G0-04 + G0-11: mobile permission boundary & live RPC capability/method matrix.
                val chatCaps = listOf(
                    "agent-session.structured.v1",
                    "agent-session.current-requests.v1",
                    "agent-session.turn-item.v1",
                    "agent-session.registered-agents.v1",
                    "agent-launch.v1"
                )
                client.connected(device, extraCapabilities = chatCaps) { rpc ->
                    val matrix = linkedMapOf<String, String>()
                    fun probe(name: String, params: JsonObject = JsonObject(emptyMap())): JsonElement? {
                        return try {
                            val res = rpc.call(name, params)
                            matrix[name] = "ok"
                            res
                        } catch (e: RpcRejectedException) {
                            matrix[name] = "rejected:${e.code}(${e.reason.take(80)})"
                            null
                        }
                    }

                    val status = probe("status.get")!!.jsonObject
                    val caps = (status["capabilities"] as? JsonArray)
                        ?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
                    println("G0-CAPS[$version] protocol=${status["protocolVersion"]} totalCaps=${caps.size} " +
                        "sendRecorded=${"agent-session.send-recorded.v1" in caps} " +
                        "binaryChannels=${"rpc.binary-channels.v1" in caps} " +
                        "e2eeAesGcm=${"pairing.e2ee-v2-aes256gcm.v1" in caps} " +
                        "diskPrecondition=${"files.mobile-write-if-unchanged.v1" in caps}")

                    // Owner-only & desktop-only methods must be refused without killing the socket.
                    assertNull(probe("pairing.revokeDevice", buildJsonObject { put("deviceId", device.id) }))
                    assertNull(probe("pairing.listDevices"))
                    assertNull(probe("orchestration.dispatch", buildJsonObject { put("prompt", "noop") }))
                    assertNotNull(rpc.call("status.get"))

                    // Inventory methods
                    probe("project.list")
                    probe("worktree.list")
                    probe("worktree.ps")
                    probe("session.tabs.listAll")
                    val terminals = probe("terminal.list")!!.jsonObject.getValue("terminals").jsonArray
                    val termMeta = terminals.single { it.jsonObject["handle"] == JsonPrimitive(handle) }.jsonObject
                    val worktreeId = (termMeta["worktreeId"] as? JsonPrimitive)?.contentOrNull ?: worktreeTarget
                    probe("agent.list")

                    // Terminal methods
                    probe("terminal.inspectProcess", buildJsonObject { put("terminal", handle) })
                    val created = probe("session.tabs.createTerminal", buildJsonObject {
                        put("worktree", worktreeId)
                        put("title", "mtmux-g0-temp")
                    })
                    val createdHandle = (created as? JsonObject)?.let { obj ->
                        (obj["terminal"] as? JsonObject)?.get("handle")?.jsonPrimitive?.contentOrNull
                            ?: obj["handle"]?.jsonPrimitive?.contentOrNull
                            ?: (obj["tab"] as? JsonObject)?.get("terminal")?.jsonPrimitive?.contentOrNull
                    }
                    if (createdHandle != null) {
                        probe("terminal.close", buildJsonObject { put("terminal", createdHandle) })
                    }

                    // Chat & Agent methods (with structured client capabilities advertised!)
                    val agents = probe("agentSession.agents")
                    probe("agentSession.createSupport", buildJsonObject {
                        put("agent", "codex")
                        put("worktree", worktreeId)
                    })
                    probe("agentSession.history", buildJsonObject {
                        put("sessionId", "nonexistent-g0-probe")
                        put("direction", "tail")
                    })
                    probe("nativeChat.readSession", buildJsonObject {
                        put("agent", "codex")
                        put("sessionId", "nonexistent-g0-probe")
                    })
                    println("G0-AGENTS[$version] agents=${agents?.toString()?.take(240)}")

                    // Orchestration mobile-allowlisted read method
                    probe("orchestration.workerDockRead", buildJsonObject {
                        putJsonObject("party") { put("kind", "session"); put("sessionId", "nonexistent-g0") }
                    })

                    // Files & Git in isolated fixture work directory
                    val sampleFile = File(workDir, "g0-probe.txt")
                    sampleFile.writeText("line1\n")
                    val gitInit = ssh.exec("cd ${Tmux.quote(workDir.absolutePath)} && git init -q && git config user.email g0@test && git config user.name g0 && git add g0-probe.txt && git commit -q -m init && printf 'line2\\n' >> g0-probe.txt")
                    assertEquals(0, gitInit.status)
                    try {
                        probe("files.readDir", buildJsonObject {
                            put("worktree", worktreeId)
                            put("relativePath", "")
                        })
                        probe("files.resolveTerminalPath", buildJsonObject {
                            put("worktree", worktreeId)
                            put("pathText", "g0-probe.txt")
                            put("terminal", handle)
                        })
                        probe("files.readPreview", buildJsonObject {
                            put("worktree", worktreeId)
                            put("relativePath", "g0-probe.txt")
                        })
                        val stat = probe("files.stat", buildJsonObject {
                            put("worktree", worktreeId)
                            put("relativePath", "g0-probe.txt")
                        })
                        probe("files.readDocPreview", buildJsonObject {
                            put("worktree", worktreeId)
                            put("relativePath", "g0-probe.txt")
                            put("entryRelativePath", "g0-probe.txt")
                        })
                        probe("git.status", buildJsonObject { put("worktree", worktreeId) })
                        probe("git.diff", buildJsonObject {
                            put("worktree", worktreeId)
                            put("filePath", "g0-probe.txt")
                            put("staged", false)
                        })
                        println("G0-STAT[$version] stat=$stat")
                    } finally {
                        sampleFile.delete()
                        File(workDir, ".git").deleteRecursively()
                    }

                    println("G0-MATRIX[$version] " + matrix.entries.joinToString(" | ") { "${it.key}=${it.value}" })
                    assertEquals("ok", matrix["status.get"])
                    assertEquals("ok", matrix["terminal.list"])
                    assertEquals("ok", matrix["project.list"])
                    assertTrue(matrix["pairing.revokeDevice"]!!.startsWith("rejected:forbidden"))
                    assertTrue(matrix["orchestration.dispatch"]!!.startsWith("rejected:forbidden"))
                }

                // G0-07: inputSequence deduplication (re-sending same seq must not execute twice).
                val seqFile = File(root, "g0-seq-${UUID.randomUUID().toString().take(6)}.log")
                try {
                    client.connected(device) { rpc ->
                        val term = rpc.attach(handle, 80, 24)
                        waitForScrollback(term)
                        val tag = UUID.randomUUID().toString().take(8)
                        val cmd = "echo HIT >> ${Tmux.quote(seqFile.absolutePath)}; echo SEQ-DONE-$tag"
                        val firstReply = term.sendSequenced(cmd, enter = true, seq = 1L)
                        waitForOutput(term, "SEQ-DONE-$tag")
                        val dupReply = term.sendSequenced(cmd, enter = true, seq = 1L)
                        Thread.sleep(400)
                        val hits = if (seqFile.exists()) seqFile.readLines().count { it == "HIT" } else 0
                        println("G0-07[$version] first=$firstReply duplicate=$dupReply hits=$hits")
                        assertEquals(1, hits, "Duplicate inputSequence must not execute command twice")
                    }
                } finally {
                    seqFile.delete()
                }

                // G0-08: two distinct paired devices concurrent + abrupt mobile disconnect -> observe desktop restore.
                connectSsh().use { viewerSsh ->
                    val viewerClient = MobileClient(viewerSsh, port, runtime)
                    viewerClient.connected(device2) { viewerRpc ->
                        val viewer = viewerRpc.attach(handle, 120, 40, intent = null)
                        waitForScrollback(viewer)

                        // Separate SSH & distinct device enters phone-fit mode and then severs abruptly.
                        val phoneSsh = connectSsh()
                        val phoneClient = MobileClient(phoneSsh, port, runtime)
                        CompletableFuture.runAsync {
                            runCatching {
                                phoneClient.connected(device) { phoneRpc ->
                                    val phone = phoneRpc.attach(handle, 64, 28, intent = "user")
                                    waitForScrollback(phone)
                                    phone.setPhoneFit(true)
                                    phone.resize(64, 28)
                                    val m1 = UUID.randomUUID().toString().take(6)
                                    phone.send("echo FIT-$m1-\$(stty size)", enter = true)
                                    waitForOutput(phone, "FIT-$m1-28 64")
                                    phoneSsh.close()
                                }
                            }
                        }.get(20, TimeUnit.SECONDS)

                        // Inspect server-side PTY geometry via CLI after abrupt mobile disconnect.
                        Thread.sleep(1500)
                        val m2 = UUID.randomUUID().toString().take(6)
                        val cliSend = ssh.exec("$cli terminal send --environment local --terminal ${Tmux.quote(handle)} --text ${Tmux.quote("echo AFTER-KILL-$m2-\$(stty size)")} --enter --json")
                        assertEquals(0, cliSend.status)
                        val out = collectOutput(viewer, "AFTER-KILL-$m2-")
                        val sizeMatch = Regex("AFTER-KILL-$m2-(\\d+ \\d+)").find(out)?.groupValues?.get(1)
                        println("G0-08[$version] sizeAfterAbruptMobileDisconnect=$sizeMatch")
                        assertNotNull(sizeMatch, "Second client must stay live after abrupt mobile disconnect")
                        viewer.setPhoneFit(false)
                    }
                }

                // G0-09: nested isolated tmux inside Orca PTY (resize propagation + SGR wheel copy-mode).
                val tmuxSocket = "mtmux-g0-nested-${UUID.randomUUID().toString().take(6)}"
                client.connected(device) { rpc ->
                    val term = rpc.attach(handle, 80, 24)
                    waitForScrollback(term)
                    term.setPhoneFit(true)
                    try {
                        term.resize(70, 22)
                        val readyTag = UUID.randomUUID().toString().take(6)
                        term.send(
                            "tmux -L $tmuxSocket -f /dev/null new-session -d -s inner -x 70 -y 22 && " +
                                "tmux -L $tmuxSocket set -g mouse on && " +
                                "tmux -L $tmuxSocket send-keys -t inner 'seq -f NESTED-%03g 1 60; echo READY-$readyTag' C-m && " +
                                "tmux -L $tmuxSocket attach -t inner",
                            enter = true
                        )
                        waitForOutput(term, "READY-$readyTag")
                        term.resize(62, 20)
                        Thread.sleep(400)
                        val dim = ssh.exec("tmux -L $tmuxSocket display-message -t inner -p '#{pane_width}x#{pane_height}'")
                        assertEquals(0, dim.status)
                        val paneDim = dim.output.trim()
                        // SGR WheelUp (button 64 at col 5, row 5) triggers tmux copy-mode.
                        term.send("\u001b[<64;5;5M", enter = false)
                        Thread.sleep(400)
                        val mode = ssh.exec("tmux -L $tmuxSocket display-message -t inner -p '#{pane_in_mode}'")
                        assertEquals(0, mode.status)
                        val inCopyMode = mode.output.trim()
                        println("G0-09[$version] nestedTmuxDim=$paneDim inCopyModeAfterWheel=$inCopyMode")
                        assertEquals("62x19", paneDim, "Nested tmux should inherit resized Orca PTY geometry")
                        assertEquals("1", inCopyMode, "SGR mouse wheel up should enter nested tmux copy-mode")
                    } finally {
                        ssh.exec("tmux -L $tmuxSocket kill-server >/dev/null 2>&1 || true")
                        term.setPhoneFit(false)
                    }
                }
            } finally {
                ssh.exec("$cli pair revoke ${Tmux.quote(device.id)} --environment local --json")
                ssh.exec("$cli pair revoke ${Tmux.quote(device2.id)} --environment local --json")
            }
        }
    }

    private fun waitForScrollback(term: MobileClient.Terminal): String {
        val snap = generateSequence { term.nextEvent() }.take(30)
            .first { it["type"] == JsonPrimitive("scrollback") }
        return snap.getValue("serialized").jsonPrimitive.content
    }

    private fun waitForOutput(term: MobileClient.Terminal, expected: String) {
        val buf = StringBuilder()
        repeat(80) {
            val ev = term.nextEvent()
            if (ev["type"] == JsonPrimitive("data")) buf.append(ev.getValue("chunk").jsonPrimitive.content)
            if (expected in buf) return
        }
        fail("Missing expected output: $expected")
    }

    private fun collectOutput(term: MobileClient.Terminal, prefix: String): String {
        val buf = StringBuilder()
        repeat(80) {
            val ev = term.nextEvent()
            if (ev["type"] == JsonPrimitive("data")) buf.append(ev.getValue("chunk").jsonPrimitive.content)
            val idx = buf.indexOf(prefix)
            if (idx >= 0 && buf.indexOf('\n', idx) >= 0) return buf.toString()
        }
        fail("Missing expected line prefix: $prefix")
    }
}
