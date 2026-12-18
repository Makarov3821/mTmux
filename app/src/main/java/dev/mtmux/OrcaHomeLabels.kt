package dev.mtmux

import dev.mtmux.core.InventoryItem

internal data class OrcaHomeLine(
    val item: InventoryItem,
    val projectKey: String,
    val project: String,
    val tree: String,
    val agent: String,
    val compactTree: String = tree,
    val colorIndex: Int = 0,
    val number: Int? = null
)

internal fun OrcaHomeLine.matchesOrcaSearch(query: String): Boolean =
    listOfNotNull(project, tree, agent, item.title, item.subtitle, item.ref.agent, item.workspace?.name,
        item.workspace?.projectName, item.workspace?.branch).any { it.contains(query, ignoreCase = true) }

internal fun String.orcaAgentName() = when (lowercase()) {
    "codex" -> "Codex"
    "opencode" -> "OpenCode"
    "opencode2" -> "OpenCode 2"
    "claude" -> "Claude"
    "kiro" -> "Kiro"
    "gemini" -> "Gemini"
    "copilot" -> "Copilot"
    "qwen-code" -> "Qwen Code"
    else -> replaceFirstChar { it.uppercase() }
}

private val space = Regex("""\s+""")
private val opaque = Regex("""(?i)(?:[a-f0-9]{8}-[a-f0-9-]{27,}|[a-f0-9]{24,}|(?:term|repo|workspace|worktree)_[a-z0-9_-]{10,})""")

private fun String?.shortName(): String? = this?.substringAfterLast("::")
    ?.trim()?.trimEnd('/', '\\')?.substringAfterLast('/')?.substringAfterLast('\\')
    ?.replace(space, " ")?.takeUnless { it.isBlank() || opaque.matches(it) }

internal fun String?.orcaBranch(): String? = this?.trim()?.removePrefix("refs/heads/")
    ?.removePrefix("refs/remotes/")?.takeUnless { it.isEmpty() || it == "HEAD" || it.startsWith('/') }
    ?.replace(space, " ")

// Number before filtering. Searching for one of two otherwise identical panes must not rename it.
internal fun orcaHomeLines(
    items: List<InventoryItem>, fallbackProject: String, fallbackTree: String, terminal: String
): List<OrcaHomeLine> {
    val rows = items.map { item ->
        val ws = item.workspace
        val branch = ws?.branch.orcaBranch()
        val name = ws?.name?.takeUnless { it == ws.id || it == ws.path }?.shortName()
        val directory = ws?.path.shortName()
        val project = ws?.projectName.shortName() ?: directory ?: name ?: fallbackProject
        val projectKey = ws?.projectId ?: ws?.projectName ?: ws?.id ?: item.ref.workspaceId.orEmpty()
        val tree = when {
            name != null && name != project && name != directory && name != branch?.shortName() -> name
            branch != null -> branch
            name != null && name != project -> name
            else -> fallbackTree
        }
        OrcaHomeLine(item, projectKey, project, tree, item.ref.agent?.orcaAgentName() ?: terminal)
    }
    val sorted = rows.sortedWith(compareBy({ it.project.lowercase() }, { it.projectKey }, { it.tree.lowercase() },
        { it.item.ref.workspaceId }, { it.agent.lowercase() }, { it.item.ref.kind }, { it.item.ref.stableId }))
    val colors = mutableMapOf<String, Int>()
    val used = mutableSetOf<Int>()
    val counts = sorted.groupingBy { Triple(it.project, it.tree, it.agent) }.eachCount()
    val seen = mutableMapOf<Triple<String, String, String>, Int>()
    val names = sorted.groupBy { it.projectKey to it.tree.substringAfterLast('/') }
        .mapValues { (_, group) -> group.map { it.tree }.distinct().size }
    return sorted.map { line ->
        val color = colors.getOrPut(line.projectKey) {
            if (used.size == PROJECT_COLOR_COUNT) used.clear()
            var slot = line.projectKey.hashCode().mod(PROJECT_COLOR_COUNT)
            while (!used.add(slot)) slot = (slot + 1) % PROJECT_COLOR_COUNT
            slot
        }
        val key = Triple(line.project, line.tree, line.agent)
        val number = if (counts.getValue(key) > 1) (seen.getOrDefault(key, 0) + 1).also { seen[key] = it } else null
        val leaf = line.tree.substringAfterLast('/')
        val compact = if (leaf.isNotBlank() && names[line.projectKey to leaf] == 1) leaf else line.tree
        line.copy(compactTree = compact, colorIndex = color, number = number)
    }
}

internal const val PROJECT_COLOR_COUNT = 6
