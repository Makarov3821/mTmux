package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.ServerSocket
import kotlin.test.*

/**
 * Phase 1 (G1) multi-server integration test: connects 3 independent live Orca Servers
 * via BackendRegistry + OrcaSessionBackend, verifies duplicate terminal titles,
 * partial failure isolation, OrcaDiscovery/diagnose, and cloned identity conflict flagging.
 */
class ThreeServerG1Test {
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

    private data class ServerSlot(
        val profileId: String,
        val root: File,
        val cliPath: String,
        val dataDir: String,
        val port: Int,
        val runtimeId: String,
        val handle: String
    )

    private fun loadSlot(profileId: String, path: String): ServerSlot {
        val root = File(path).canonicalFile
        val cfg = json(File(root, "fixture.json").readText())
        return ServerSlot(
            profileId = profileId,
            root = root,
            cliPath = File(root, "data/cli/bin/orca-ide").absolutePath,
            dataDir = File(root, "data").absolutePath,
            port = cfg.getValue("port").jsonPrimitive.int,
            runtimeId = cfg.getValue("runtime").jsonPrimitive.content,
            handle = cfg.getValue("terminal").jsonPrimitive.content
        )
    }

    @Test fun threeIndependentServersInventoryAndPartialFailureIsolation() = runBlocking {
        val paths = System.getenv("MTMUX_ORCA_G1_SERVERS")
        assumeTrue(paths != null)
        val slots = paths!!.split(',').mapIndexed { i, p -> loadSlot("srv-${i + 1}", p.trim()) }
        assertTrue(slots.size >= 3, "G1 requires at least 3 independent Orca servers")

        val registry = BackendRegistry()
        val registered = mutableListOf<Pair<ServerSlot, MobileDevice>>()
        try {
            // Pair all 3 servers via OrcaDiscovery + MobileClient and run read-only diagnostics.
            for (slot in slots) {
                connectSsh().use { ssh ->
                    val diag = OrcaDiscovery.diagnose(ssh, slot.cliPath, slot.dataDir, slot.port)
                    assertNotNull(diag.discovery)
                    assertTrue(diag.discovery!!.canAutoPairLoopback, "Expected pinned loopback on ${slot.profileId}")
                    assertEquals(slot.runtimeId, diag.discovery!!.runtimeId)
                    assertTrue(diag.checks.any { it.key == "cli" && it.status == "ok" })
                    assertTrue(diag.checks.any { it.key == "bind" && it.status == "ok" })

                    val offer = OrcaDiscovery.createMobileOffer(ssh, slot.cliPath, slot.dataDir, slot.port)
                    val device = MobileClient(ssh, slot.port, slot.runtimeId).register(offer)
                    registered += slot to device
                }
            }

            // Refresh all 3 OrcaSessionBackends concurrently via BackendRegistry.
            val started = java.util.concurrent.CountDownLatch(3)
            val backends = registered.map { (slot, device) ->
                OrcaSessionBackend(
                    profileId = slot.profileId,
                    registry = registry,
                    loadTarget = { OrcaTargetConfig(slot.profileId, slot.port, slot.runtimeId, device) },
                    acquireSsh = {
                        started.countDown()
                        check(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        connectSsh()
                    },
                    releaseSsh = { ssh, _ -> ssh.close() }
                ).also { registry.register(it) }
            }

            backends.map { backend -> async(Dispatchers.IO) { backend.refresh() } }.awaitAll()

            val snapshots = backends.map { backend ->
                assertEquals(BackendConnectionState.READY, backend.connectionState.value)
                @Suppress("UNCHECKED_CAST")
                checkNotNull((backend.observeInventory() as StateFlow<InventorySnapshot?>).value)
            }
            assertEquals(3, snapshots.map { it.runtimeId }.toSet().size)
            snapshots.forEachIndexed { idx, snap ->
                assertFalse(snap.identityConflict)
                assertTrue(snap.items.any { it.ref.handle == slots[idx].handle && it.title == "mtmux-g0" })
                assertTrue(snap.workspaces.isNotEmpty())
            }

            // Partial failure: a 4th profile pointing to an unreachable port fails independently without affecting the 3 live servers.
            val closedPort = ServerSocket(0).use { it.localPort }
            val failingBackend = OrcaSessionBackend(
                profileId = "srv-offline",
                registry = registry,
                loadTarget = { OrcaTargetConfig("srv-offline", closedPort, slots[0].runtimeId, registered[0].second) },
                acquireSsh = { connectSsh() },
                releaseSsh = { ssh, _ -> ssh.close() }
            ).also { registry.register(it) }
            val begin = System.nanoTime()
            val failure = async(Dispatchers.IO) { runCatching { failingBackend.refresh() } }
            backends.map { async(Dispatchers.IO) { it.refresh() } }.awaitAll()
            assertTrue(failure.await().isFailure)
            assertTrue(System.nanoTime() - begin < java.util.concurrent.TimeUnit.SECONDS.toNanos(25))
            assertEquals(BackendConnectionState.SERVICE_UNAVAILABLE, failingBackend.connectionState.value)
            // All 3 live servers remain READY and refreshable.
            backends[0].refresh()
            assertEquals(BackendConnectionState.READY, backends[0].connectionState.value)

            // Cloned identity conflict: a separate profile presenting the same server identity flags identityConflict.
            val cloneBackend = OrcaSessionBackend(
                profileId = "srv-clone",
                registry = registry,
                loadTarget = { OrcaTargetConfig("srv-clone", slots[0].port, slots[0].runtimeId, registered[0].second) },
                acquireSsh = { connectSsh() },
                releaseSsh = { ssh, _ -> ssh.close() }
            ).also { registry.register(it) }
            cloneBackend.refresh()
            @Suppress("UNCHECKED_CAST")
            val cloneSnap = checkNotNull((cloneBackend.observeInventory() as StateFlow<InventorySnapshot?>).value)
            assertTrue(cloneSnap.identityConflict, "Cloned server identity across distinct SSH profiles must flag conflict")
        } finally {
            registry.close()
            connectSsh().use { ssh ->
                registered.forEach { (slot, device) ->
                    val outcome = OrcaDiscovery.revokeDevice(ssh, slot.cliPath, slot.dataDir, device.id)
                    assertEquals(OrcaRevokeOutcome.REVOKED, outcome)
                }
            }
        }
    }
}
