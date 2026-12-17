package dev.mtmux.orca

import dev.mtmux.core.Login
import dev.mtmux.core.PinStore
import dev.mtmux.core.SshClient
import dev.mtmux.core.Tmux
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** End-to-end live test for Phase 2 OrcaLiveTerminal (streaming, modes, ack, detach, createTerminal). */
class OrcaLiveTerminalTest {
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

    @Test fun liveAttachControlModesAckDetachAndCreate() {
        val fixturePath = System.getenv("MTMUX_ORCA_FIXTURE")
        assumeTrue(fixturePath != null)
        val root = File(fixturePath).canonicalFile
        val cfg = json(File(root, "fixture.json").readText())
        val port = cfg.getValue("port").jsonPrimitive.int
        val runtimeId = cfg.getValue("runtime").jsonPrimitive.content
        val handle = cfg.getValue("terminal").jsonPrimitive.content
        val incarnation = cfg.getValue("incarnation").jsonPrimitive.content
        val cliPath = File(root, "data/cli/bin/orca-ide").absolutePath
        val dataDir = File(root, "data").absolutePath

        connectSsh().use { adminSsh ->
            val wrongPort = if (port == 65535) 65534 else port + 1
            assertFalse(OrcaDiscovery.discover(adminSsh, cliPath, dataDir, wrongPort).canAutoPairLoopback)
            val offer = OrcaDiscovery.createMobileOffer(adminSsh, cliPath, dataDir, port)
            assertEquals(runtimeId, MobileClient.inspectInvitation(adminSsh, port, offer).first)
            val device = MobileClient(adminSsh, port, runtimeId).register(offer)
            try {
                val events = LinkedBlockingQueue<OrcaTerminalEvent>()
                connectSsh().use { liveSsh ->
                    val live = OrcaLiveTerminal.attachExisting(
                        ssh = liveSsh,
                        port = port,
                        runtimeId = runtimeId,
                        device = device,
                        handle = handle,
                        expectedIncarnationId = incarnation,
                        cols = 68,
                        rows = 26,
                        initialMode = OrcaControlMode.VIEW_ONLY,
                        onEvent = { events.offer(it) }
                    )
                    try {
                        // Wait for initial Snapshot event containing offline marker and untouched desktop geometry.
                        var snapshot: OrcaTerminalEvent.Snapshot? = null
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                        while (snapshot == null && System.nanoTime() < deadline) {
                            val ev = events.poll(1, TimeUnit.SECONDS)
                            if (ev is OrcaTerminalEvent.Snapshot) snapshot = ev
                        }
                        assertNotNull(snapshot, "Expected initial snapshot from OrcaLiveTerminal")
                        val desktopCols = snapshot!!.cols ?: 80
                        val desktopRows = snapshot!!.rows ?: 24
                        val pid = checkNotNull(Regex("G0-OFFLINE-([0-9]+)").find(snapshot!!.serialized)).groupValues[1]

                        assertEquals(incarnation, live.incarnationId)
                        val previewFile = File(root, "work/preview-$pid.txt").apply { writeText("preview") }
                        assertEquals(previewFile.absolutePath, live.resolvePath(previewFile.name))
                        // Initial VIEW_ONLY mode must refuse input locally without touching remote PTY.
                        assertEquals(OrcaWriteOutcome.REFUSED, live.writeInput("echo NOOP", enter = true).outcome)

                        if (System.getenv("MTMUX_ORCA_LONG_IDLE") == "1") {
                            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(75)
                            while (System.nanoTime() < until) {
                                val next = events.poll(1, TimeUnit.SECONDS)
                                assertFalse(next is OrcaTerminalEvent.Closed, "Silent PTY closed despite heartbeat")
                            }
                        }
                        // Switch to TAKE_INPUT first: resize is ignored, input allowed while preserving desktop geometry.
                        live.setControlMode(OrcaControlMode.TAKE_INPUT, 68, 26)
                        assertFalse(live.resize(50, 20), "TAKE_INPUT must not resize remote PTY")
                        val collected = StringBuilder()
                        val tagDesk = UUID.randomUUID().toString().take(6)
                        val expectedDesk = "DESK-$tagDesk-$desktopRows $desktopCols"
                        assertEquals(OrcaWriteOutcome.ACCEPTED, live.writeInput("echo DESK-$tagDesk-\$(stty size)", enter = true).outcome)
                        val outDeadlineDesk = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                        while (expectedDesk !in collected && System.nanoTime() < outDeadlineDesk) {
                            val ev = events.poll(500, TimeUnit.MILLISECONDS)
                            if (ev is OrcaTerminalEvent.Output) {
                                collected.append(ev.chunk)
                                live.acknowledgeParsed(ev.utf16Units)
                            }
                        }
                        assertTrue(
                            expectedDesk in collected,
                            "TAKE_INPUT mode should preserve ${desktopRows}x${desktopCols} desktop geometry; got: ${collected.toString().takeLast(300)}"
                        )

                        // Switch to PHONE_FIT: resize to 68x26, verify write + live output + batched outputAck.
                        live.setControlMode(OrcaControlMode.PHONE_FIT, 68, 26)
                        val tag = UUID.randomUUID().toString().take(6)
                        val expected = "LIVE-$tag-$pid-26 68"
                        val writeRes = live.writeInput("echo LIVE-$tag-\$MTMUX_RUN-\$(stty size)", enter = true)
                        assertEquals(OrcaWriteOutcome.ACCEPTED, writeRes.outcome)
                        val outDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                        while (expected !in collected && System.nanoTime() < outDeadline) {
                            val ev = events.poll(500, TimeUnit.MILLISECONDS)
                            if (ev is OrcaTerminalEvent.Output) {
                                collected.append(ev.chunk)
                                live.acknowledgeParsed(ev.utf16Units)
                            }
                        }
                        assertTrue(expected in collected, "Expected live echoed output with 26x68 geometry")

                        // Switch back to VIEW_ONLY: input must be refused locally and display mode returned to desktop.
                        live.setControlMode(OrcaControlMode.VIEW_ONLY, 68, 26)
                        assertEquals(OrcaWriteOutcome.REFUSED, live.writeInput("echo NOOP2", enter = true).outcome)
                        assertFalse(live.resize(50, 20), "VIEW_ONLY must not resize remote PTY")
                    } finally {
                        live.detach()
                    }
                }

                // Test creating a new ordinary terminal in existing workspace and cleanly closing it.
                val inv = MobileClient(adminSsh, port, runtimeId).connected(device) { rpc ->
                    OrcaInventory.fetch(rpc, "p1", device.server, runtimeId)
                }
                assertTrue(inv.snapshot.complete)
                val ws = inv.snapshot.workspaces.first()
                val created = OrcaLiveTerminal.createTerminal(
                    ssh = adminSsh,
                    port = port,
                    runtimeId = runtimeId,
                    device = device,
                    worktreeId = ws.id,
                    worktreePath = ws.path,
                    title = "mtmux-g2-new"
                )
                assertTrue(created.handle.isNotBlank())
                MobileClient(adminSsh, port, runtimeId).connected(device) { rpc ->
                    rpc.call("terminal.close", kotlinx.serialization.json.buildJsonObject {
                        put("terminal", kotlinx.serialization.json.JsonPrimitive(created.handle))
                    })
                }
            } finally {
                OrcaDiscovery.revokeDevice(adminSsh, cliPath, dataDir, device.id)
            }
        }
    }
}
