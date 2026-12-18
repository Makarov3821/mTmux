package dev.mtmux.orca

import dev.mtmux.core.ExecutionHostRef
import dev.mtmux.core.WorkspaceRef
import kotlinx.serialization.json.*
import kotlin.test.*

class OrcaPhase3CTest {
    @Test fun registryRejectsInvalidIdsAndKeepsExtraChatProviders() {
        val registry = json("""{"agents":[{"agent":"claude"},{"agent":"kiro"},null,{"agent":"my-agent_2"},
            {"agent":"claude"},{"agent":"../bad"},{"agent":true},{"agent":""}]}""")
        assertEquals(listOf("claude", "kiro", "my-agent_2"), registeredChatAgents(registry))
        assertFailsWith<IllegalArgumentException> { ChatTarget("work", "a/b", "session1") }
        assertEquals("kiro", ChatTarget("work", "kiro", "session1").agent)
    }

    @Test fun workspaceMustStillBeUniquelyBoundToThisHost() {
        val work = WorkspaceRef("w", name = "repo", path = "/repo", executionHost = ExecutionHostRef("local", true))
        val row = """{"id":"w","path":"/repo"}"""
        val listing = """{"worktrees":[$row]}"""
        verifyLaunchWorkspace(json(listing), work, "runtime")
        for (bad in listOf(listing.replace("/repo", "/other"), listing.replace(row, "$row,$row"),
            """{"worktrees":[$row],"truncated":true}""", """{"worktrees":[]}""",
            """{"worktrees":[{"id":"w","path":"/repo","executionHostId":"other"}]}""")) {
            assertFailsWith<LaunchWorkspaceChanged> { verifyLaunchWorkspace(json(bad), work, "runtime") }
        }
    }

    @Test fun malformedOptionalCatalogRowsDoNotBreakTheLaunchForm() {
        val listing = json("""{"models":[null,1,{"id":"good","efforts":[null,{"value":"high"}]}]}""")
        assertEquals(mapOf("high" to "high"), chatModels(listing, true).single().efforts)
        val defaults = LaunchChoices(emptyList(), false)
        val offline = defaults.withCatalog(true) { throw java.io.IOException("timeout") }
        assertTrue(offline.catalogUnavailable)
        assertEquals(offline, defaults.withCatalog(false) { json("""{"origin":"unknown"}""") })
        assertFailsWith<OrcaAuthRejectedException> { defaults.withCatalog(false) { throw OrcaAuthRejectedException() } }
        for (reason in listOf("cliMissing", "notSignedIn")) {
            val error = assertFailsWith<LaunchAgentUnavailable> {
                defaults.withCatalog(true) { json("""{"unavailable":{"reason":"$reason"}}""") }
            }
            assertEquals(reason == "notSignedIn", error.signInRequired)
        }
        assertNull(LaunchOptions().fields(offline)["model"])
        assertFailsWith<ChatRefused> { LaunchOptions("explicit").fields(offline) }
    }

    @Test fun serverDefaultIsNotPermissionToGrantFullAccess() {
        val choices = LaunchChoices(emptyList(), true)
        assertEquals("ask", LaunchOptions().fields(choices).text("permissionMode"))
        assertEquals("full-access", LaunchOptions(fullAccess = true).fields(choices).text("permissionMode"))
        assertFailsWith<ChatRefused> { LaunchOptions(fullAccess = true).fields(choices.copy(fullAccess = false)) }
    }

    @Test fun staleModelAndEffortAreNotSilentlySubstituted() {
        val catalog = json("""{"models":[{"id":"","label":"unknown"},{"id":"m","efforts":[{"value":"low"}]},{"id":"n"}]}""")
        val choices = LaunchChoices(chatModels(catalog, true), false)
        assertEquals(listOf("m","n"), choices.models.map { it.id })
        assertEquals("low", LaunchOptions("m","low").fields(choices).text("effort"))
        assertFailsWith<ChatRefused> { LaunchOptions("n","low").fields(choices) }
        assertFailsWith<ChatRefused> { LaunchOptions("gone").fields(choices) }
        assertFailsWith<ChatRefused> { LaunchOptions(null,"low").fields(choices) }
        assertTrue(chatModels(catalog, false).all { it.efforts.isEmpty() })
    }

    @Test fun malformedDocumentsNeverStartUploading() {
        for (name in listOf("", ".", "..", "a/b", "a\\b", "x\ny", "a\"b", "a".repeat(256))) {
            assertFailsWith<IllegalArgumentException> { ChatAttachment(name, 1, false) { error("unexpected read") } }
        }
        for (size in listOf(-1L, 0L, ChatAttachment.LIMIT + 1)) {
            assertFailsWith<IllegalArgumentException> { ChatAttachment("file.txt", size, false) { error("unexpected read") } }
        }
    }

    @Test fun documentAndImageHistoryKeepLabelsWithoutHostStoragePaths() {
        val base = "/private/agent-session-attachments/00000000-0000-0000-0000-000000000000/"
        for (image in listOf(false, true)) {
            val name = if (image) "图.png" else "新 文件.txt"
            val message = messageBody("hi", StoredAttachment(base + name, name, image))
            val item = chatItem(buildJsonObject {
                put("itemId","test")
                put("revision",1)
                put("sequence",1)
                put("body",message)
            })!!
            assertEquals("hi", item.content)
            assertEquals(listOf(name), item.attachments)
            assertFalse(item.toString().contains("/private/"))
        }
        val names = mutableListOf<String>()
        assertEquals("@\"/tmp/file\"", documentText("@\"/tmp/file\"", names))
        assertTrue(names.isEmpty())
    }
}
