package dev.mtmux.orca

import dev.mtmux.core.Login
import dev.mtmux.core.PinStore
import dev.mtmux.core.SshClient
import dev.mtmux.core.Tmux
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ServerIsolationTest {
    private class Fixture(path: String) {
        private val root = File(path).canonicalFile
        private val config = json(File(root, "fixture.json").readText())
        private fun value(field: String) = config.getValue(field).jsonPrimitive.content
        val runtime = value("runtime")
        val port = value("port").toInt()
        val handle = value("terminal")
        private val cli = Tmux.quote(File(root, "data/cli/bin/orca-ide").absolutePath)

        fun connect() = SshClient(object : PinStore {
            override fun get(endpoint: String) = System.getenv("MTMUX_TEST_HOST_KEY")
        }).apply {
            connect(Login("127.0.0.1", System.getenv("MTMUX_TEST_PORT").toInt(),
                System.getenv("MTMUX_TEST_USER"), "", File(System.getenv("MTMUX_TEST_KEY")).readBytes()))
        }

        fun register(ssh: SshClient): MobileDevice {
            val status = ssh.exec("ORCA_ENVIRONMENT=missing $cli status --environment local --json")
            assertEquals(0, status.status)
            val info = json(status.output).getValue("result").jsonObject.getValue("runtime").jsonObject
            assertEquals(JsonPrimitive(runtime), info["runtimeId"])
            val endpoint = JsonPrimitive("ws://127.0.0.1:$port")
            fun listeners() = json(File(root, "data/orca-runtime.json").readText()).getValue("transports").jsonArray
            val before = listeners()
            assertTrue(before.any { it.jsonObject["endpoint"] == endpoint })
            fun invite(): MobileOffer {
                val result = ssh.exec("$cli pair --environment local --mobile --address 127.0.0.1 --json")
                assertEquals(0, result.status)
                return MobileOffer.fromCli(result.output, port)
            }
            val offer = invite()
            assertTrue(offer.token == invite().token)
            assertTrue(before == listeners())
            val client = MobileClient(ssh, port, runtime)
            assertFailsWith<IllegalArgumentException> { MobileHandshake(offer.server).finish(JsonObject(emptyMap())) }
            return client.register(offer)
        }

        fun revoke(ssh: SshClient, device: MobileDevice) {
            assertEquals(0, ssh.exec("$cli pair revoke ${Tmux.quote(device.id)} --environment local --json").status)
        }

        fun verify(rpc: MobileClient.Rpc) {
            val list = rpc.call("terminal.list").jsonObject.getValue("terminals").jsonArray
            val terminal = list.single { it.jsonObject["handle"] == JsonPrimitive(handle) }.jsonObject
            assertEquals(config["incarnation"], terminal["incarnationId"])
            assertEquals(JsonPrimitive("mtmux-g0"), terminal["title"])
        }
    }

    @Test fun concurrentDeviceRevocationAndOutput() {
        assumeTrue(System.getenv("MTMUX_ORCA_SECOND") != null)
        val a = Fixture(System.getenv("MTMUX_ORCA_FIXTURE"))
        val b = Fixture(System.getenv("MTMUX_ORCA_SECOND"))
        assertNotEquals(a.runtime, b.runtime)
        a.connect().use { left ->
            b.connect().use { right ->
                val first = a.register(left)
                val second = b.register(right)
                val ca = MobileClient(left, a.port, a.runtime)
                val cb = MobileClient(right, b.port, b.runtime)
                var revoked = false
                try {
                    assertNotEquals(first.server, second.server)
                    assertFailsWith<IllegalArgumentException> { cb.connected(first) { fail("Wrong server") } }
                    cb.connected(second) { live ->
                        val peer = CompletableFuture.runAsync {
                            ca.connected(first) { a.verify(it) }
                        }
                        b.verify(live)
                        peer.get(20, TimeUnit.SECONDS)
                        a.revoke(left, first)
                        revoked = true
                        assertFailsWith<IllegalStateException> { ca.connected(first) { fail("Revoked") } }
                        b.verify(live)
                        burst(live, b.handle)
                        b.verify(live)
                    }
                    assertTrue(left.isReusable() && right.isReusable())
                } finally {
                    if (!revoked) a.revoke(left, first)
                    b.revoke(right, second)
                }
            }
        }
    }

    private fun burst(rpc: MobileClient.Rpc, handle: String) {
        val terminal = rpc.attach(handle, 80, 24)
        val initial = generateSequence { terminal.nextEvent() }.take(20)
            .first { it["type"] == JsonPrimitive("scrollback") }
        assertTrue("G0-OFFLINE-" in initial.getValue("serialized").jsonPrimitive.content)
        val label = UUID.randomUUID().toString().take(8)
        val line = "负载😀-$label"
        val started = System.nanoTime()
        val rx = rpc.inboundBytes
        val tx = rpc.outboundBytes
        val pong = rpc.pongs
        assertFailsWith<IllegalArgumentException> {
            rpc.call("status.get", buildJsonObject { put("probe", "x".repeat(800 * 1024)) })
        }
        terminal.send("printf '\\033[?1049h\\033[32m'; yes '$line' | head -n 40000; printf '\\033[0m\\033[?1049l'; echo DONE-$label-\$\$", true)
        val output = StringBuilder()
        var owed = 0
        var queried = false
        while (!output.contains("DONE-$label-") || !queried ||
            !output.contains("\u001b[?1049l")) {
            val event = terminal.nextEvent()
            if (event["type"] != JsonPrimitive("data")) continue
            val chunk = event.getValue("chunk").jsonPrimitive.content
            output.append(chunk)
            owed += chunk.length
            if (owed >= 32768) {
                terminal.acknowledge(owed)
                owed = 0
                if (!queried) {
                    rpc.call("terminal.list")
                    queried = true
                }
            }
            check(output.length < 1500000)
        }
        if (owed > 0) terminal.acknowledge(owed)
        assertTrue("\u001b[?1049h" in output && "\u001b[32m" in output)
        assertEquals(40000, output.lineSequence().count { it.endsWith(line) })
        val idleRx = rpc.inboundBytes
        val idleTx = rpc.outboundBytes
        Thread.sleep(12000)
        assertTrue(rpc.pongs > pong)
        println("stream units=${output.length} rx=${idleRx-rx} tx=${idleTx-tx} compressed=${rpc.compressedFrames} " +
            "idle12s rx=${rpc.inboundBytes-idleRx} tx=${rpc.outboundBytes-idleTx} pongs=${rpc.pongs-pong} " +
            "elapsedMs=${(System.nanoTime()-started)/1000000}")
    }
}
