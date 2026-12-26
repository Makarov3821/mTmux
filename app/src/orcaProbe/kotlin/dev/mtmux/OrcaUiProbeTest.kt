package dev.mtmux

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import android.content.pm.ActivityInfo
import android.view.KeyEvent
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Base64

/** Only enabled for the disposable, pinned OpenSSH + orca_fixture.py environment. */
class OrcaUiProbeTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(30_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun terminal(): TerminalView {
        val field = MainActivity::class.java.getDeclaredField("terminalView").apply { isAccessible = true }
        return field.get(compose.activity) as TerminalView
    }

    private fun waitForTerminalText(pattern: Regex, timeout: Long) {
        val received = java.util.concurrent.atomic.AtomicBoolean()
        compose.waitUntil(timeout) {
            compose.runOnUiThread {
                terminal().snapshot { if (pattern.containsMatchIn(it.text)) received.set(true) }
            }
            received.get()
        }
    }

    private fun evaluate(script: String): String {
        val done = java.util.concurrent.CountDownLatch(1)
        var result = ""
        compose.runOnUiThread { terminal().evaluateJavascript(script) { result = it; done.countDown() } }
        assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS))
        return result
    }

    private fun rotateLiveTerminal() {
        val activity = compose.activity
        val previous = activity.requestedOrientation
        val view = terminal()
        // Only the remote snapshot / resized event updates these dimensions.
        fun remoteSize(name: String) = (MainActivity::class.java.getDeclaredField(name + "\$delegate")
            .apply { isAccessible = true }.get(activity) as androidx.compose.runtime.IntState).intValue
        try {
            for (landscape in listOf(true, false)) {
                compose.runOnUiThread {
                    activity.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                compose.waitUntil(15_000) {
                    val cols = remoteSize("orcaRemoteCols")
                    val rows = remoteSize("orcaRemoteRows")
                    evaluate("""
                        (innerWidth > innerHeight) === $landscape && !viewOnly &&
                        terminal.cols === fit.proposeDimensions().cols && terminal.cols === $cols &&
                        terminal.rows === fit.proposeDimensions().rows && terminal.rows === $rows &&
                        terminal.buffer.active.viewportY === terminal.buffer.active.baseY &&
                        getComputedStyle(screen).visibility === 'visible' && screen.textContent.length > 0
                    """.trimIndent()) == "true"
                }
                assertSame(view, terminal())
            }
        } finally {
            compose.runOnUiThread { activity.requestedOrientation = previous }
        }
    }

    private fun tapPreview(name: String, tag: String, prefix: String = "FILES ") {
        val script = """
            (() => {
                if (getComputedStyle(screen).visibility !== 'visible') return null;
                const b = terminal.buffer.active, bounds = screen.getBoundingClientRect();
                for (let row = terminal.rows - 1; row >= 0; row--) {
                    const text = b.getLine(row + b.viewportY)?.translateToString(true);
                    if (!text || !text.startsWith('$prefix')) continue;
                    const col = text.indexOf('$name');
                    if (col < 0) continue;
                    return [(bounds.left + (col + 2.5) * bounds.width / terminal.cols) * devicePixelRatio,
                            (bounds.top + (row + 0.5) * bounds.height / terminal.rows) * devicePixelRatio];
                }
                return null;
            })()
        """.trimIndent()
        compose.waitUntil(10_000) { evaluate(script) != "null" }
        val point = org.json.JSONArray(evaluate(script))
        compose.onNodeWithTag("terminal-webview").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(point.getDouble(0).toFloat(), point.getDouble(1).toFloat()))
        }
        waitFor(hasTestTag("file-preview"))
        waitFor(hasTestTag(tag))
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.common_close)).performClick()
        compose.waitForIdle()
    }

    private val changes get() = InstrumentationRegistry.getArguments().getString("orcaChanges") == "true"

    private fun verifyNewChat(store: ServerProfiles, id: String, agent: String) {
        val start = "new-chat-$id"
        val plus = "new-session-$id"
        val alerts = "orca-alert-switch-$id"
        waitFor(hasTestTag(plus))
        compose.onNodeWithTag(start).assertDoesNotExist()
        compose.onNodeWithTag(alerts).assertDoesNotExist()
        fun menu() {
            compose.onNodeWithTag(plus).performScrollTo().performClick()
            waitFor(hasTestTag(start) and isEnabled())
            compose.onNodeWithTag("new-orca-$id").assertIsEnabled()
            compose.onNodeWithTag("new-tmux-$id").assertIsEnabled()
        }
        fun back() {
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            compose.waitForIdle()
        }
        if (agent == "codex") {
            menu()
            compose.onNodeWithTag("new-orca-$id").performClick()
            waitFor(hasTestTag("create-orca-terminal") and isEnabled())
            back()
        }
        val attempts = if (agent == "codex") 10 else 1
        repeat(attempts) { index ->
            menu()
            compose.onNodeWithTag(start).performClick()
            waitFor(hasTestTag("chat-first") or hasTestTag("chat-start-error"))
            compose.onNodeWithTag("chat-start-error").assertDoesNotExist()
            if (index % 2 == 0) {
                // Codex may return origin=unknown with no model list. Both states allow server defaults.
                val settled = hasTestTag("chat-model") or hasTestTag("chat-model-default")
                compose.waitUntil(40_000) { compose.onAllNodes(settled).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("chat-model-loading").assertDoesNotExist()
                compose.onNodeWithTag("chat-start-error").assertDoesNotExist()
                compose.onNodeWithTag("chat-create").assertIsEnabled()
            }
            if (index + 1 < attempts) back()
        }
        if (agent != "codex") {
            compose.onNodeWithTag("chat-agent").performScrollTo().performClick()
            compose.onNodeWithTag("chat-agent-claude").assertExists()
            if (OrcaAuthStore(compose.activity).record(id)?.appVersion == "1.4.300") {
                compose.onNodeWithTag("chat-agent-kiro").performScrollTo().performClick()
                waitFor(hasTestTag("chat-start-error"))
                compose.onNodeWithTag("chat-create").assertIsNotEnabled()
                compose.onNodeWithTag("chat-agent").performScrollTo().performClick()
            }
            compose.onNodeWithTag("chat-agent-$agent").performScrollTo().performClick()
        }
        waitFor(hasTestTag("chat-first"))
        compose.onNodeWithTag("chat-start-error").assertDoesNotExist()
        compose.onNodeWithTag("chat-permission").assertTextContains(compose.activity.getString(R.string.chat_ask))
        compose.onNodeWithTag("chat-permission").performScrollTo().performClick()
        compose.onNodeWithTag("chat-permission-full").performClick()
        compose.onNodeWithTag("chat-create").assertIsNotEnabled()
        compose.onNodeWithTag("chat-permission").performScrollTo().performClick()
        compose.onNodeWithTag("chat-permission-ask").performClick()
        if (agent == "opencode") {
            waitFor(hasTestTag("chat-model"))
            compose.onNodeWithTag("chat-model").performScrollTo().performClick()
            compose.onNodeWithTag("chat-model-fixture/fixture").performClick()
        }
        compose.onNodeWithTag("chat-first").performScrollTo().performTextInput("P3_START_$agent")
        compose.onNodeWithTag("chat-create").performClick()
        val done = hasTestTag("chat-state") and hasText(compose.activity.getString(R.string.chat_completed))
        waitFor(done)
        compose.onNodeWithTag("chat-list").performScrollToNode(hasText("P3_START_$agent"))
        val created = store.recent().first()
        assertEquals(agent, created.orcaAgent)
        assertNull(OrcaAuthStore(compose.activity).pendingLaunch(id))
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val resolver = compose.activity.contentResolver
            val file = checkNotNull(resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "mtmux-$agent.txt")
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                }))
            try {
                checkNotNull(resolver.openOutputStream(file)).use { it.write("fixture".repeat(30000).encodeToByteArray()) }
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val filter = android.content.IntentFilter(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(android.content.Intent.CATEGORY_OPENABLE)
                    addDataType("*/*")
                }
                val monitor = instrumentation.addMonitor(filter,
                    android.app.Instrumentation.ActivityResult(android.app.Activity.RESULT_OK, android.content.Intent().setData(file)), true)
                try {
                    compose.onNodeWithTag("chat-attach").performClick()
                    assertEquals(1, monitor.hits)
                    waitFor(hasTestTag("chat-picked"))
                } finally {
                    instrumentation.removeMonitor(monitor)
                }
                compose.onNodeWithTag("chat-draft").performTextInput("P3_FILE_$agent")
                compose.onNodeWithTag("chat-send").performClick()
                waitFor(hasTestTag("chat-attachment"))
                waitFor(done)
                compose.onNodeWithTag("chat-picked").assertDoesNotExist()
            } finally {
                resolver.delete(file, null, null)
            }
        }
        compose.onNodeWithTag("chat-manage").performClick()
        compose.onNodeWithTag("chat-new-name").performTextInput("Mobile $agent")
        compose.onNodeWithTag("chat-rename").performClick()
        waitFor(hasTestTag("chat-manage") and isEnabled())
        compose.onNodeWithTag("chat-manage").performClick()
        compose.onNodeWithTag("chat-delete").performClick()
        compose.onNodeWithTag("chat-delete-confirm").performClick()
        waitFor(hasTestTag(plus))
        assertFalse(store.recent().any { it.isChat && it.orcaHandle == created.orcaHandle })
        compose.onNodeWithTag("orca-$id-${created.orcaHandle}").assertDoesNotExist()
    }

    private fun verifyReview() {
        waitFor(hasTestTag("orca-review"))
        compose.onNodeWithTag("orca-review").performClick()
        for ((area, before, after) in listOf(Triple("STAGED", "original", "index"), Triple("UNSTAGED", "index", "working"))) {
            val row = hasTestTag("review-$area") and hasText("sample.txt")
            waitFor(row)
            compose.onNode(row).performScrollTo().performClick()
            waitFor(hasText(before))
            compose.onNodeWithText(after).assertExists()
            compose.onNodeWithTag("review-preview").performClick()
            compose.onNodeWithText(after).assertExists()
            compose.onNodeWithText(before).assertDoesNotExist()
            compose.onNodeWithTag("review-back").performClick()
        }
        compose.onNodeWithTag("review-back").performClick()
    }

    private fun verifyChat(store: ServerProfiles, id: String, agent: String, session: String) {
        val tag = "orca-$id-$session"
        waitFor(hasTestTag(tag))
        compose.onNodeWithTag(tag).performScrollTo().performClick()
        compose.waitUntil(30_000) {
            store.recent().firstOrNull()?.let { it.isChat && it.orcaHandle == session && it.orcaAgent == agent } == true
        }
        if (changes) verifyReview()
        val draft = compose.onNodeWithTag("chat-draft")
        assertEquals("", draft.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text)
        draft.performTextInput("P3_WAIT")
        waitFor(hasTestTag("chat-send") and isEnabled())
        compose.onNodeWithTag("chat-send").performClick()
        waitFor(hasTestTag("chat-stop") and isEnabled())
        compose.onNodeWithTag("chat-stop").performClick()
        waitFor(hasTestTag("chat-state") and hasText(compose.activity.getString(R.string.chat_stopped)))
        waitFor(hasTestTag("chat-send"))
        draft.performTextInput("P3_UI_$agent")
        val auth = OrcaAuthStore(compose.activity)
        val paired = checkNotNull(auth.record(id))
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        auth.confirmRuntime(paired, "previous-process", "1.4.309")
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        waitFor(hasTestTag("chat-send") and isEnabled())
        assertEquals(paired, auth.record(id))
        draft.assertTextContains("P3_UI_$agent")
        compose.onNodeWithTag("chat-send").performClick()
        waitFor(hasTestTag("chat-state") and hasText(compose.activity.getString(R.string.chat_completed)))
        compose.onNodeWithTag("chat-list").performScrollToNode(hasText("P3_UI_$agent"))
        fun send(text: String) {
            draft.performTextInput(text)
            waitFor(hasTestTag("chat-send") and isEnabled())
            compose.onNodeWithTag("chat-send").performClick()
        }
        fun respond(option: String?) {
            waitFor(hasTestTag("chat-request-0") and isEnabled())
            compose.onNodeWithTag("chat-request-0").performClick()
            if (option != null) {
                compose.onNodeWithTag("chat-option-$option").performScrollTo().performClick()
            } else {
                compose.onNodeWithTag("chat-answer").performScrollTo().performTextInput("Green")
            }
            compose.onNodeWithTag("chat-confirm").performClick()
            waitFor(hasTestTag("chat-state") and hasText(compose.activity.getString(R.string.chat_completed)))
        }
        if (agent == "codex") {
            send("P3_QUESTION")
            respond(null)
        }
        send("P3_APPROVAL")
        if (changes) {
            waitFor(hasTestTag("chat-request-0") and isEnabled())
            compose.onNodeWithTag("chat-back").performClick()
            waitFor(hasTestTag("orca-approval-$session"))
            compose.onNodeWithTag("orca-approval-$session").performScrollTo().performClick()
            waitFor(hasTestTag("chat-request-0") and isEnabled())
            assertEquals(session, store.recent().first().orcaHandle)
        }
        respond(if (agent == "codex") "accept" else "once")
        send("P3_WAIT")
        waitFor(hasTestTag("chat-stop") and isEnabled())
        draft.performTextInput("P3_QUEUE_UI_$agent")
        waitFor(hasTestTag("chat-queue") and isEnabled())
        compose.onNodeWithTag("chat-queue").performClick()
        waitFor(hasTestTag("chat-delivery") and hasText(compose.activity.getString(R.string.chat_queued)))
        waitFor(hasTestTag("chat-state") and hasText(compose.activity.getString(R.string.chat_completed)))
        waitFor(hasTestTag("chat-delivery") and hasText(compose.activity.getString(R.string.chat_recorded)))
        compose.onNodeWithTag("chat-list").performScrollToNode(hasText("P3_QUEUE_UI_$agent"))
        draft.performTextInput("draft-$agent")
        compose.onNodeWithTag("chat-back").performClick()
        waitFor(hasTestTag("orca-recent-chat"))
        compose.onNodeWithTag("orca-recent-chat").performScrollTo().performClick()
        waitFor(hasTestTag("chat-send") and isEnabled())
        compose.onNodeWithTag("chat-draft").assertTextContains("draft-$agent")
        compose.onNodeWithTag("chat-list").performScrollToNode(hasText("P3_UI_$agent"))
        compose.onNodeWithTag("chat-back").performClick()
        if (changes) {
            waitFor(hasTestTag("orca-completed-$session"))
            compose.onNodeWithTag("orca-approval-$session").assertDoesNotExist()
            if (agent == "codex") {
                compose.onNodeWithTag("orca-completed-$session").performScrollTo().performClick()
            } else {
                val manager = compose.activity.getSystemService(android.app.NotificationManager::class.java)
                compose.waitUntil(10000) { manager.activeNotifications.any { it.notification.channelId == "orca-activity" } }
                val notification = manager.activeNotifications.single {
                    it.notification.channelId == "orca-activity" &&
                        it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE) ==
                        compose.activity.getString(R.string.orca4_done)
                }.notification
                assertEquals(android.app.Notification.VISIBILITY_SECRET, notification.visibility)
                notification.contentIntent.send()
            }
            waitFor(hasTestTag("chat-send") and isEnabled())
            compose.onNodeWithTag("chat-draft").assertTextContains("draft-$agent")
            compose.onNodeWithTag("chat-back").performClick()
            waitFor(hasTestTag("orca-recent-chat"))
            compose.onNodeWithTag("orca-completed-$session").assertDoesNotExist()
        }
    }

    @Test fun pairViewTakeInputFitAndResume() {
        fun arg(key: String) = checkNotNull(InstrumentationRegistry.getArguments().getString(key))
        val cli = File(arg("orcaCLI"))
        val profile = ServerProfile(name = "Orca UI", host = "127.0.0.1", port = arg("fixturePort").toInt(),
            user = arg("fixtureUser"), path = arg("fixtureTmux"), keyAuthentication = true,
            enableTmux = InstrumentationRegistry.getArguments().getString("chatcodex") != null, enableOrca = true, orcaPort = arg("orcaPORT").toInt(),
            orcaCliPath = cli.path, orcaDataDir = cli.parentFile!!.parentFile!!.parentFile!!.path)
        val store = ServerProfiles(compose.activity)
        val auth = OrcaAuthStore(compose.activity)
        val id = profile.id
        val success = compose.activity.getString(R.string.orca_auth_paired_ok)
        store.save(profile, SavedCredentials(privateKey = Base64.getDecoder().decode(arg("fixtureKey"))),
            mapOf(profile.trustEndpoint() to arg("fixtureHostKey")))
        try {
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("more-$id").performClick()
            compose.onNodeWithTag("orca-auth-$id").performClick()
            compose.onNodeWithTag("orca-pair-auto").performScrollTo().performClick()
            waitFor(hasText(success))
            assertEquals(arg("orcaID"), auth.record(id)?.runtimeId)
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            compose.waitForIdle()
            // A changed port setting must require a new proof using the original device.
            val paired = checkNotNull(auth.record(id))
            store.save(profile.copy(orcaPort = 0))
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("more-$id").performClick()
            compose.onNodeWithTag("orca-auth-$id").performClick()
            compose.onNodeWithTag("orca-verify-route").performScrollTo().performClick()
            waitFor(hasText(success))
            val verified = checkNotNull(auth.record(id))
            assertEquals(paired.deviceId, verified.deviceId)
            assertTrue(verified.authGeneration > paired.authGeneration)
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            compose.waitForIdle()
            val chats = listOf("codex", "opencode").mapNotNull { agent ->
                InstrumentationRegistry.getArguments().getString("chat$agent")?.let { agent to it }
            }
            if (chats.isNotEmpty()) {
                for ((agent, _) in chats) verifyNewChat(store, id, agent)
                if (changes) {
                    compose.onNodeWithTag("settings").performClick()
                    waitFor(hasTestTag("orca-alert-switch-$id"))
                    compose.onNodeWithTag("orca-alert-switch-$id").performScrollTo().performClick()
                    compose.onNodeWithTag("orca-alert-switch-$id").assertIsOn()
                    compose.onNodeWithTag("settings-back").performClick()
                }
                for ((agent, session) in chats) {
                    if (changes && android.os.Build.VERSION.SDK_INT >= 33) {
                        val permission = android.Manifest.permission.POST_NOTIFICATIONS
                        if (agent == "codex") assertEquals(android.content.pm.PackageManager.PERMISSION_DENIED,
                            compose.activity.checkSelfPermission(permission))
                        else InstrumentationRegistry.getInstrumentation().uiAutomation
                            .grantRuntimePermission(compose.activity.packageName, permission)
                    }
                    verifyChat(store, id, agent, session)
                }
                if (changes) {
                    val handle = arg("orcaTERMINAL")
                    val row = "orca-$id-$handle"
                    waitFor(hasTestTag(row))
                    compose.onNodeWithTag(row).performScrollTo().performClick()
                    compose.waitUntil(30_000) {
                        store.recent().firstOrNull()?.let { it.orcaHandle == handle && it.orcaIncarnationId.isNotBlank() } == true
                    }
                    compose.onNodeWithTag("terminal-tools").performClick()
                    waitFor(hasTestTag("orca-mode-PHONE_FIT") and isSelected())
                    compose.onNodeWithTag("orca-mode-VIEW_ONLY").performScrollTo().performClick()
                    waitFor(hasTestTag("orca-mode-VIEW_ONLY") and isSelected())
                    verifyReview()
                    compose.onNodeWithTag("orca-mode-VIEW_ONLY").assertIsSelected()
                    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    compose.waitForIdle()
                    compose.onNodeWithTag("terminal-home").performClick()
                }
            } else {
                val row = "orca-$id-${arg("orcaTERMINAL")}"
                waitFor(hasTestTag(row))
                val recovery = InstrumentationRegistry.getArguments().getString("orcaRecovery") == "true"
                if (recovery) {
                    val refresh = hasTestTag("refresh-$id") and isEnabled()
                    waitFor(refresh)
                    auth.confirmRuntime(verified, "previous-process", "1.4.309")
                    compose.onNode(refresh).performClick()
                    compose.waitUntil(30_000) { auth.record(id) == verified }
                    waitFor(refresh)
                    waitFor(hasTestTag(row))
                }
                compose.onNodeWithTag(row).performClick()
                fun recent() = store.recent().firstOrNull { it.isOrca && it.profileId == id }
                if (InstrumentationRegistry.getArguments().getString("orcaExpectMissingWebView") == "true") {
                    compose.onNodeWithTag("terminal-page-error")
                        .assertTextEquals(compose.activity.getString(R.string.web_provider_missing))
                    assertNull(recent())
                } else {
                    compose.waitUntil(30_000) { recent() != null }
                    val first = checkNotNull(recent())
                    assertTrue(first.orcaIncarnationId.isNotBlank())
                    assertEquals(auth.generation(id), first.orcaGeneration)
                    waitFor(hasTestTag("terminal-keyboard") and isEnabled())
                    compose.waitUntil(10_000) { evaluate("terminal.cols === fit.proposeDimensions().cols && !viewOnly") == "true" }
                    val grid = evaluate("terminal.rows + ' ' + terminal.cols").trim('"')
                    tapPreview("preview/guide.md", "preview-webview", "HISTORY ")
                    compose.onNodeWithTag("terminal-keyboard").performClick()
                    compose.runOnUiThread {
                        fun findInput(root: android.view.View): DirectTerminalInput? {
                            if (root is DirectTerminalInput) return root
                            if (root is android.view.ViewGroup) for (i in 0 until root.childCount)
                                findInput(root.getChildAt(i))?.let { return it }
                            return null
                        }
                        val input = checkNotNull(findInput(compose.activity.window.decorView))
                        val ime = checkNotNull(input.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
                        ime.commitText("echo 中文-\$((17*19))", 1)
                        ime.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_NONE)
                    }
                    waitForTerminalText(Regex("中文-323"), 10_000)
                    compose.onNodeWithTag("terminal-editor").performClick()
                    val stress = InstrumentationRegistry.getArguments().getString("orcaStress") == "true"
                    val command = if (stress) {
                        "printf '\\033[?1049h'; for i in {1..600}; do " +
                            "yes '负载😀-0123456789' | head -n 2400; echo PULSE-\$i; sleep 1; done; " +
                            "printf '\\033[?1049l'; echo UI-\$((17*13))"
                    } else "cd preview && echo UI-\$((17*13))-\$(stty size) && echo FILES guide.md icon.svg image.png"
                    compose.onNodeWithTag("command-input").performTextInput(command)
                    compose.onNodeWithTag("insert-terminal").performClick()
                    compose.waitUntil(15_000) { compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isEmpty() }
                    compose.onNodeWithTag("terminal-key-Enter").performClick()
                    if (stress) {
                        // A silent reconnect can hide dropped output behind a replacement snapshot.
                        repeat(60) { index ->
                            Thread.sleep(10_000)
                            assertEquals(first.usedAt, recent()?.usedAt)
                            compose.onNodeWithTag("terminal-key-Enter").assertIsEnabled()
                            if (index == 0) waitForTerminalText(Regex("PULSE-[0-9]+"), 10_000)
                            val memory = android.os.Debug.MemoryInfo()
                            android.os.Debug.getMemoryInfo(memory)
                            android.util.Log.i("OrcaStress", "elapsed=${(index + 1) * 10} pssKiB=${memory.totalPss}")
                        }
                    }
                    val echo = Regex("UI-221")
                    waitForTerminalText(echo, if (stress) 120_000 else 15_000)
                    if (!stress) {
                        waitForTerminalText(Regex("UI-221-$grid"), 10_000)
                        compose.runOnUiThread {
                            val ime = compose.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                            ime.hideSoftInputFromWindow(terminal().windowToken, 0)
                        }
                        compose.onNodeWithTag("terminal-latest").performClick()
                        tapPreview("guide.md", "preview-webview")
                        tapPreview("icon.svg", "preview-svg")
                        tapPreview("image.png", "preview-image")
                    }
                    fun verifyResume(previous: Long) {
                        compose.waitUntil(30_000) { (recent()?.usedAt ?: 0) > previous }
                        assertEquals(first.orcaIncarnationId, recent()?.orcaIncarnationId)
                        waitForTerminalText(echo, 15_000)
                    }
                    compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                    // Simulate persisted metadata from before an authenticated server restart.
                    if (recovery) auth.confirmRuntime(verified, "previous-process", "1.4.309")
                    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                    verifyResume(first.usedAt)
                    if (recovery) {
                        assertEquals(verified, auth.record(id))
                        check(android.os.Build.VERSION.SDK_INT >= 29)
                        val beforeDrop = checkNotNull(recent()).usedAt
                        rotateLiveTerminal()
                        assertEquals(beforeDrop, recent()?.usedAt)
                        compose.runOnUiThread {
                            val field = MainActivity::class.java.getDeclaredField("client").apply { isAccessible = true }
                            (field.get(compose.activity) as dev.mtmux.core.SshClient).cancel()
                        }
                        verifyResume(beforeDrop)
                        val beforeReload = checkNotNull(recent()).usedAt
                        compose.runOnUiThread {
                            assertTrue(checkNotNull(terminal().webViewRenderProcess).terminate())
                        }
                        waitFor(hasTestTag("reload-terminal"))
                        compose.onNodeWithTag("reload-terminal").performClick()
                        verifyResume(beforeReload)
                    }
                    compose.onNodeWithTag("terminal-tools").performClick()
                    waitFor(hasTestTag("orca-mode-PHONE_FIT") and isSelected())
                    for (mode in listOf("TAKE_INPUT", "PHONE_FIT", "VIEW_ONLY")) {
                        val tag = "orca-mode-$mode"
                        compose.onNodeWithTag(tag).performScrollTo().performClick()
                        waitFor(hasTestTag(tag) and isSelected())
                    }
                    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    compose.waitForIdle()
                    compose.onNodeWithTag("terminal-key-Enter").assertIsNotEnabled()
                    val beforeViewResume = checkNotNull(recent()).usedAt
                    compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                    verifyResume(beforeViewResume)
                    waitFor(hasTestTag("orca-view-only"))
                    compose.onNodeWithTag("terminal-key-Enter").assertIsNotEnabled()
                    assertEquals("true", evaluate("viewOnly && screen.getBoundingClientRect().right <= innerWidth + 1"))
                }
                compose.onNodeWithTag("terminal-home").performClick()
            }
            compose.onNodeWithTag("more-$id").performClick()
            compose.onNodeWithTag("orca-auth-$id").performClick()
            compose.onNodeWithTag("orca-revoke-server").performScrollTo().performClick()
            compose.onNodeWithTag("orca-confirm-revoke").performClick()
            waitFor(hasText(compose.activity.getString(R.string.orca_auth_revoked_both)))
            assertNull(auth.record(id))
            assertFalse(store.recent().any { it.isOrca && it.profileId == id })
        } finally {
            store.delete(id)
        }
    }
}
