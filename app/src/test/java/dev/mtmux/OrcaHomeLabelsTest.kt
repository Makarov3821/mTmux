package dev.mtmux

import dev.mtmux.core.*
import org.junit.Assert.*
import org.junit.Test

class OrcaHomeLabelsTest {
    private val host = ExecutionHostRef("local", true)
    private fun item(id: String, project: String, tree: String, agent: String? = "codex"): InventoryItem {
        val ws = WorkspaceRef("$project::$tree", project, tree, "/private/$tree", "refs/heads/$tree", host, project)
        return InventoryItem(SessionRef(BackendKind.ORCA, "demo", "runtime", host, ws.id,
            stableId = id, agent = agent), "terminal /private/$tree", workspace = ws)
    }

    private fun lines(vararg items: InventoryItem) = orcaHomeLines(items.toList(), "Other", "Default", "Terminal")

    @Test fun projectThenTreeThenAgentAndStableNumbers() {
        val a = item("z", "Atlas", "main").copy(title = "Deployment")
        val b = item("b", "Atlas", "main")
        val c = item("c", "mtmux", "main")
        val d = item("a", "Atlas", "feat/alerts", "opencode")
        val rows = lines(a, c, d, b)
        assertEquals(listOf(d, b, a, c), rows.map { it.item })
        assertEquals(listOf(null, 1, 2, null), rows.map { it.number })
        assertEquals("feat/alerts", rows.first().tree)
        assertEquals("OpenCode", rows.first().agent)
        assertEquals(rows, lines(b, d, c, a))
        assertEquals(2, rows.filter { it.matchesOrcaSearch("deploy") }.single().number)
    }

    @Test fun directoryFallbackDoesNotReplaceTheBranchName() {
        val raw = item("a", "Atlas", "feat/alerts")
        val workspace = raw.workspace!!.copy(name = "tree-3579", path = "/private/tree-3579")
        val line = lines(raw.copy(workspace = workspace)).single()
        assertEquals("alerts", line.compactTree)
        assertTrue(line.matchesOrcaSearch("feat/alerts"))
    }

    @Test fun branchPrefixOnlyRemainsWhenItDisambiguatesNames() {
        val rows = lines(item("a", "Aa", "feat/alerts"), item("b", "Aa", "fix/alerts"),
            item("c", "BB", "feat/alerts"))
        assertEquals(listOf("feat/alerts", "fix/alerts", "alerts"), rows.map { it.compactTree })
        // Aa and BB have the same String.hashCode.
        assertNotEquals(rows.first().colorIndex, rows.last().colorIndex)
    }

    @Test fun customTreeWinsAndNoRemotePathOrHandleIsShown() {
        val raw = item("term_0123456789012345", "/home/user/Atlas", "main", null)
        val renamed = raw.copy(workspace = raw.workspace!!.copy(name = "Review"))
        val row = lines(renamed).single()
        assertEquals("Atlas", row.project)
        assertEquals("Review", row.tree)
        assertEquals("Terminal", row.agent)
        val missing = lines(raw.copy(workspace = null)).single()
        assertEquals("Other", missing.project)
        assertEquals("Default", missing.tree)
    }
}
