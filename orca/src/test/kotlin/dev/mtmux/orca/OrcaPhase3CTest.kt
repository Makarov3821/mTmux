package dev.mtmux.orca

import kotlinx.serialization.json.*
import kotlin.test.*

class OrcaPhase3CTest {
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
