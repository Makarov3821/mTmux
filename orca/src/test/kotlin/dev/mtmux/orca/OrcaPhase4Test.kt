package dev.mtmux.orca

import kotlinx.serialization.json.*
import kotlin.test.*

class OrcaPhase4Test {
    private fun diff(a: String, b: String) = fileChanges(buildJsonObject {
        put("kind", "text")
        put("originalContent", a)
        put("modifiedContent", b)
    })

    @Test fun rejectTraversalAndMarkShortenedLists() {
        listOf("", "/", "../other", "a/./b", "a//b", "/absolute", "nul\u0000").forEach { assertFalse(gitPath(it)) }
        val status = parseChanges(buildJsonObject {
            put("branch", "refs/heads/feature/one")
            putJsonArray("entries") {
                for (path in listOf("新 文件.md", "../escape")) addJsonObject {
                    put("path", path)
                    put("area", "staged")
                    put("status", "added")
                }
            }
        })
        assertEquals("新 文件.md", status.files.single().path)
        assertEquals("feature/one", status.branch)
        assertTrue(status.partial)
    }

    @Test fun lineNumbersPreserveBothSidesEvenAcrossRepeatedLines() {
        for ((a, b) in listOf("a\nb\na\nc" to "a\na\nq\nc", "x\n" to "", "" to "y", "a" to "a\n",
            "a\nb\nc" to "a\nc", "x\n".repeat(1500) to "y\n".repeat(1500))) {
            val lines = diff(a,b).lines
            val old = lines.filter { it.before != null }
            val new = lines.filter { it.after != null }
            fun restore(rows: List<ChangeLine>) = rows.joinToString("") { it.text + if (it.newline) "\n" else "" }
            assertEquals(a, restore(old))
            assertEquals(b, restore(new))
            assertEquals((1..old.size).toList(), old.mapNotNull { it.before })
            assertEquals((1..new.size).toList(), new.mapNotNull { it.after })
        }
    }

    @Test fun incompleteAndOversizedResponsesDoNotRenderAsEmptyFiles() {
        assertTrue(diff("", "x".repeat(17000)).limited)
        assertTrue(diff("a\n".repeat(12001), "").limited)
        assertTrue(diff("", "a".repeat(525000)).limited)
        assertTrue(fileChanges(buildJsonObject { put("truncated", true) }).limited)
        assertTrue(fileChanges(buildJsonObject { put("kind", "binary") }).binary)
        assertFails { fileChanges(buildJsonObject { put("kind", "text") }) }
    }
}
