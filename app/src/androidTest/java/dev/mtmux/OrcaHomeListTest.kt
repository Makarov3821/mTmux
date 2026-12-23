package dev.mtmux

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.mtmux.core.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain

class OrcaHomeListTest {
    private val compose = createAndroidComposeRule<UiCatalogActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(AppLocaleRule("zh-CN")).around(compose)

    private fun capture(name: String) {
        val path = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        val bitmap = compose.onNodeWithTag("example").captureToImage().asAndroidBitmap()
        File(path, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun compactListKeepsTypeAndTargetAcrossViews() {
        val host = ExecutionHostRef("local", true)
        fun row(id: String, project: String, tree: String, agent: String?, chat: Boolean = false,
                state: AgentState = AgentState.IDLE): InventoryItem {
            val ws = WorkspaceRef("$project::$tree", project, tree, "/private/work/$project/$tree",
                "refs/heads/$tree", host, project)
            val ref = SessionRef(BackendKind.ORCA, "demo", "runtime", host, ws.id,
                if (chat) SessionKind.CHAT else SessionKind.TERMINAL, id, agent = agent)
            return InventoryItem(ref, "/private/repeated title", workspace = ws, state = state)
        }
        val items = listOf(
            row("chat0001", "mTmux", "feat/orca-integration", "codex", true, AgentState.RUNNING),
            row("shell002", "mTmux", "feat/orca-integration", "codex"),
            row("shell003", "mTmux", "fix-input", "opencode", state = AgentState.AWAITING_INPUT),
            row("shell004", "Atlas", "main", null),
            row("chat0005", "Atlas", "main", "claude", true, AgentState.COMPLETED),
            row("shell006", "server-platform", "worktrees/review/restore-terminal-state", "gemini")
        )
        val lines = orcaHomeLines(items, "其他", "默认", "终端")
        var projects by mutableStateOf(false)
        var opened: InventoryItem? = null
        compose.runOnUiThread {
            compose.activity.setContent {
                MaterialTheme(colorScheme = appColors(projects, AppPalette.TOKYO), typography = appTypography, shapes = appShapes) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.safeDrawingPadding().padding(12.dp)) {
                            Surface(Modifier.width(if (projects) 300.dp else 368.dp).testTag("example"),
                                shape = RoundedCornerShape(18.dp)) {
                                Column {
                                    BackendSectionHeader(BackendKind.TMUX)
                                    Text("work   main", Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium)
                                    BackendSectionHeader(BackendKind.ORCA)
                                    OrcaHomeList(lines, projects, true, true, true) { opened = it }
                                }
                            }
                        }
                    }
                }
            }
        }
        val tmuxHeader = compose.onNodeWithText("tmux").assertIsDisplayed().getUnclippedBoundsInRoot()
        val orcaHeader = compose.onNodeWithText("Orca").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(tmuxHeader.left, orcaHeader.left)
        assertEquals((tmuxHeader.bottom - tmuxHeader.top).value, (orcaHeader.bottom - orcaHeader.top).value, .5f)
        val chat = compose.onNodeWithTag("orca-demo-chat0001")
        val shell = compose.onNodeWithTag("orca-demo-shell002")
        compose.onAllNodesWithText("mTmux", useUnmergedTree = true).assertCountEquals(3)
        compose.onNodeWithText("/private", substring = true).assertDoesNotExist()
        chat.assertTextContains("Codex").assertTextContains("orca-integration")
        shell.assertTextContains("Codex")
        capture("orca-compact")
        chat.performClick()
        compose.runOnIdle { assertEquals(items[0], opened) }
        shell.performTouchInput { longClick() }
        compose.onNodeWithText("会话详情").assertExists()
        compose.onNodeWithText("关闭").performClick()
        compose.runOnIdle { projects = true }
        compose.onAllNodesWithText("mTmux", useUnmergedTree = true).assertCountEquals(1)
        chat.assertTextContains("feat/orca-integration")
        capture("orca-projects")
        shell.performClick()
        compose.runOnIdle { assertEquals(items[1], opened) }
    }
}
