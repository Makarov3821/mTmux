package dev.mtmux

import android.content.SharedPreferences
import dev.mtmux.core.*
import dev.mtmux.orca.MobileDevice
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

class OrcaPhase1AppTest {
    private class MemoryPrefs : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = linkedMapOf<String, Any?>()
            private val removals = linkedSetOf<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                map.putAll(updates)
                return true
            }
            override fun apply() { commit() }
        }
    }

    private class JvmAesBox : OrcaSecretBox {
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        override fun encrypt(aad: ByteArray, plaintext: ByteArray): String {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad)
            val iv = Base64.getEncoder().encodeToString(cipher.iv)
            val ct = Base64.getEncoder().encodeToString(cipher.doFinal(plaintext))
            return "$iv:$ct"
        }
        override fun decrypt(aad: ByteArray, encoded: String): ByteArray {
            val (ivB64, ctB64) = encoded.split(':')
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.getDecoder().decode(ivB64)))
            cipher.updateAAD(aad)
            return cipher.doFinal(Base64.getDecoder().decode(ctB64))
        }
    }

    @Test fun restartOnlyUpdatesMetadataForTheCurrentVerifiedPairing() {
        val prefs = MemoryPrefs()
        val box = JvmAesBox()
        val first = OrcaAuthStore(prefs, box)
        val second = OrcaAuthStore(prefs, box)
        val pub = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        val device = MobileDevice.fromStored(pub, "device", 1, ByteArray(32) { 2 })
        val old = first.save("p", "first", 6800, "1.4.309", device, "route")
        val restored = first.confirmRuntime(old, "second", "1.4.321")
        assertEquals(old.copy(runtimeId = "second", appVersion = "1.4.321"), restored)
        assertArrayEquals(device.exportPrivateKey(), second.loadDevice("p", old.authGeneration)!!.exportPrivateKey())
        assertEquals(restored, second.confirmRuntime(old, "second", "1.4.321"))
        assertTrue(runCatching { second.confirmRuntime(old, "third", "1.5.0") }.isFailure)
        assertTrue(runCatching { second.confirmRuntime(restored, "third", "2.0.0") }.isFailure)
        assertTrue(runCatching { second.confirmRuntime(restored, "", "1.5.0") }.isFailure)
        assertEquals(restored, first.record("p"))
        val rerouted = first.confirmRoute(restored, 6801, "route2", "third", "1.5.0")
        assertTrue(runCatching { second.confirmRuntime(restored, "fourth", "1.6.0") }.isFailure)
        assertEquals(rerouted, second.record("p"))
    }

    @Test fun staleCallbacksCannotRevokeOrRebindANewPairingAcrossStores() {
        val prefs = MemoryPrefs()
        val box = JvmAesBox()
        val first = OrcaAuthStore(prefs, box)
        val second = OrcaAuthStore(prefs, box)
        val dir = kotlin.io.path.createTempDirectory("orca-auth").toFile()
        try {
            val cache = OrcaInventoryCache(dir, MemoryPrefs())
            val pub = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
            val device = MobileDevice.fromStored(pub, "device", 1, ByteArray(32) { 2 })
            val old = first.save("p", "rt", 6789, "1.4.309", device, "")
            val verified = second.confirmRoute(old, 6790, "route")
            assertNull(first.loadDevice("p", old.authGeneration))
            assertFalse(first.markRevoked("p", old.authGeneration, cache))
            assertTrue(runCatching { first.confirmRoute(old, 6789, "obsolete") }.isFailure)
            assertNotNull(first.loadDevice("p", verified.authGeneration))
            assertTrue(first.markRevoked("p", verified.authGeneration, cache))
            assertFalse(prefs.contains("secret:p"))
            assertNull(second.loadDevice("p"))
            val fresh = second.save("p", "rt", 6790, "1.4.309", device, "route")
            assertFalse(first.markRevoked("p", verified.authGeneration, cache))
            assertTrue(runCatching { first.clearLocal("p", cache, verified.authGeneration) }.isFailure)
            assertEquals(fresh, first.record("p"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun pendingLaunchIsExclusiveAndBoundToAuthorization() {
        val prefs = MemoryPrefs()
        val box = JvmAesBox()
        val auth = OrcaAuthStore(prefs, box)
        val device = MobileDevice.fromStored(Base64.getEncoder().encodeToString(ByteArray(32) { 1 }),
            "device", 1, ByteArray(32) { 2 })
        val record = auth.save("p", "r", 1234, "1.4.309", device, "route")
        val work = WorkspaceRef("path:/private", name = "private", path = "/private",
            executionHost = ExecutionHostRef("local", true))
        val pending = PendingLaunch("codex", PendingLaunch.digest(work), dev.mtmux.orca.LaunchId.fresh(true))
        auth.updateLaunch(record, null, pending)
        val restored = OrcaAuthStore(prefs, box)
        assertEquals(pending, restored.pendingLaunch("p"))
        assertFalse(prefs.getString("launch:p", "")!!.contains("/private"))
        assertTrue(runCatching { restored.updateLaunch(record, null, pending) }.isFailure)
        auth.updateLaunch(record, pending, null)
        assertNull(restored.pendingLaunch("p"))
        auth.updateLaunch(record, null, pending)
        restored.clearLocal("p")
        assertNull(auth.pendingLaunch("p"))
        assertTrue(runCatching { auth.updateLaunch(record, null, pending) }.isFailure)
    }

    @Test fun disabledBackendIsNotAReconnectTarget() {
        val p = ServerProfile(name = "local", host = "host", port = 22, user = "me", path = "tmux",
            keyAuthentication = false, enableOrca = true)
        val task = RecentTask(p.id, p.host, 22, "me", "tmux", "pin", null, "task", "ws",
            route = p.routeContext(), backend = "orca", orcaHandle = "term")
        assertTrue(task.matches(p.copy(path = "another", enableTmux = false)))
        assertFalse(task.matches(p.copy(enableOrca = false)))
        assertFalse(TaskConnection(p, task).matches(p.copy(enableOrca = false)))
    }

    @Test fun orcaAuthSurvivesSshAuthMethodAndTmuxPathChangesAndBlocksLateCacheWrites() {
        val prefs = MemoryPrefs()
        val refreshPrefs = MemoryPrefs()
        val dir = kotlin.io.path.createTempDirectory("orca-cache-test").toFile()
        try {
            val store = OrcaAuthStore(prefs, JvmAesBox())
            val cache = OrcaInventoryCache(dir, refreshPrefs)
            val pubA = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
            val privA = ByteArray(32) { 2 }
            val deviceA = MobileDevice.fromStored(pubA, "dev-a", 1, privA)

            val saved = store.save("p1", "rt-1", 6768, "1.4.309", deviceA, routeRevision = "route-v1")
            assertEquals(1L, saved.authGeneration)

            // Switching SSH auth method or tmux path does not change Orca AAD -> device still decrypts!
            val reloaded = store.loadDevice("p1")!!
            assertEquals("dev-a", reloaded.id)
            assertArrayEquals(privA, reloaded.exportPrivateKey())

            // Write inventory cache under generation 1.
            val snap = InventorySnapshot(
                backend = BackendKind.ORCA,
                profileId = "p1",
                runtimeId = "rt-1",
                serverPublicKey = pubA,
                serverVersion = "1.4.309",
                protocolVersion = 3,
                items = listOf(
                    InventoryItem(
                        ref = SessionRef(BackendKind.ORCA, "p1", "rt-1", ExecutionHostRef("local", true), "ws-1", SessionKind.TERMINAL, "inc-1", "term_1", "inc-1"),
                        title = "codex",
                        subtitle = "repo · main",
                        state = AgentState.AWAITING_APPROVAL
                    )
                ),
                workspaces = listOf(WorkspaceRef("ws-1", "proj-1", "repo", "/home/u/repo", "main", ExecutionHostRef("local", true))),
                updatedAt = 999L
            )
            assertTrue(cache.writeIfCurrent("p1", saved.authGeneration, { store.generation("p1") }, snap))
            val readBack = cache.read("p1", saved.authGeneration, "rt-1")
            assertNotNull(readBack)
            assertEquals(1, readBack!!.items.size)
            assertEquals(AgentState.AWAITING_APPROVAL, readBack.items.single().state)
            val terminal = snap.items.single()
            val chat = terminal.copy(title = "PRIVATE_PROMPT", ref = terminal.ref.copy(
                kind = SessionKind.CHAT, agent = "codex", stableId = "session1", handle = null, incarnationId = null))
            assertTrue(cache.writeIfCurrent("p1", saved.authGeneration, { store.generation("p1") }, snap.copy(items = listOf(chat))))
            val restored = cache.read("p1", saved.authGeneration, "rt-1")!!.items.single()
            assertEquals("codex · session1", restored.title)
            assertEquals(saved.authGeneration, restored.ref.authGeneration)
            assertTrue(dir.walk().filter { it.isFile }.none { it.readText().contains("PRIVATE_PROMPT") })

            // Cloned identity detection across two profiles sharing pubA.
            store.save("p2", "rt-2", 6768, "1.4.309", MobileDevice.fromStored(pubA, "dev-b", 1, ByteArray(32) { 3 }), "route-v2")
            assertEquals(setOf("p2"), store.conflictingProfiles("p1"))

            // Clearing local auth bumps generation, purges cache, and blocks late stale writes.
            val staleGen = saved.authGeneration
            assertFalse(cache.writeIfCurrent("p1", staleGen, { store.generation("p1") }, snap.copy(complete = false)))
            val other = OrcaAuthStore(prefs, JvmAesBox())
            val anotherCache = OrcaInventoryCache(dir, refreshPrefs)
            val race = java.util.concurrent.CompletableFuture.supplyAsync {
                var checks = 0
                cache.writeIfCurrent("p1", staleGen, {
                    val gen = store.generation("p1")
                    if (++checks == 1) {
                        java.util.concurrent.CompletableFuture.runAsync {
                            other.clearLocal("p1", anotherCache)
                        }.get(3, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    gen
                }, snap)
            }
            assertFalse(race.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertNull(store.record("p1"))
            assertNull(cache.read("p1", staleGen, "rt-1"))
            assertFalse(cache.writeIfCurrent("p1", staleGen, { store.generation("p1") }, snap))
            assertNull(cache.read("p1", store.generation("p1"), "rt-1"))
            assertTrue(store.conflictingProfiles("p2").isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun orcaRefreshThrottleIsIndependentOfTmuxPath() {
        val dir = kotlin.io.path.createTempDirectory("orca-refresh-test").toFile()
        try {
            val cache = OrcaInventoryCache(dir, MemoryPrefs())
            assertTrue(cache.shouldRefresh("p1", "route-1", now = 1_000_000L))
            cache.markAttempt("p1", "route-1", now = 1_000_000L)
            // Same SSH route within 5 minutes -> throttled even if tmux path changed.
            assertFalse(cache.shouldRefresh("p1", "route-1", now = 1_100_000L))
            // SSH route changed -> immediately eligible to refresh.
            assertTrue(cache.shouldRefresh("p1", "route-2", now = 1_100_000L))
            // After 5 minutes -> eligible again.
            assertTrue(cache.shouldRefresh("p1", "route-1", now = 1_300_001L))
        } finally {
            dir.deleteRecursively()
        }
    }
}
