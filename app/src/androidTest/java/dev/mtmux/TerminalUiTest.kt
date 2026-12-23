package dev.mtmux

import android.view.View
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.view.WindowManager
import android.webkit.WebView
import java.io.File
import android.view.ViewGroup
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.*
import org.junit.Rule
import org.junit.rules.RuleChain
import dev.mtmux.core.discoverTaskSnapshots
import org.junit.Test
import org.junit.Assume.assumeTrue
import androidx.test.platform.app.InstrumentationRegistry
import dev.mtmux.core.Login
import dev.mtmux.core.PinStore
import dev.mtmux.core.SshClient
import dev.mtmux.core.Tmux
import java.util.Base64
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class TerminalUiTest {
    // Assertions below use the Chinese UI text; pin the app language before the Activity starts.
    val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(AppLocaleRule("zh-CN")).around(compose)

    /** Component-only rendering tests expose the terminal without a real SSH login. */
    private fun showTerminalForFixture() {
        compose.runOnUiThread {
            val field = MainActivity::class.java.getDeclaredField("showConfig\$delegate")
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            (field.get(compose.activity) as androidx.compose.runtime.MutableState<Boolean>).value = false
            val status=MainActivity::class.java.getDeclaredField("status\$delegate").apply { isAccessible=true }
            @Suppress("UNCHECKED_CAST")
            (status.get(compose.activity) as androidx.compose.runtime.MutableState<TerminalStatus>).value=TerminalStatus.NONE
        }
        compose.waitForIdle()
    }

    /** The editor and tools are bottom sheets in their own windows; hide the IME from whichever window owns it. */
    private fun appWindows(): List<android.view.View> =
        android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isAttachedToWindow && it.context.applicationContext == compose.activity.applicationContext }
    private fun hideKeyboard() {
        compose.runOnUiThread {
            val imm=compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            appWindows().forEach { imm.hideSoftInputFromWindow(it.windowToken,0) }
        }
        compose.waitUntil(10000) {
            var hidden=false
            compose.runOnUiThread {hidden=appWindows().none { ViewCompat.getRootWindowInsets(it)?.isVisible(WindowInsetsCompat.Type.ime())==true }}
            hidden
        }
    }

    private fun findTerminal(view: View): TerminalView? {
        if (view is TerminalView) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findTerminal(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    private fun terminal(): TerminalView {
        var result: TerminalView? = null
        compose.runOnUiThread { result = findTerminal(compose.activity.window.decorView) }
        return requireNotNull(result)
    }

    private fun evaluate(view: WebView, script: String): String {
        val done = CountDownLatch(1)
        var result = ""
        compose.runOnUiThread { view.evaluateJavascript(script) { result = it; done.countDown() } }
        assertTrue("JavaScript did not respond", done.await(10, TimeUnit.SECONDS))
        return result
    }

    /** Verify actual window pixels, not just xterm's internal text buffer. */
    private fun assertPaintedGreenText(view: TerminalView, name: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        // Compose's test clock does not advance SurfaceFlinger/dialog transitions.
        Thread.sleep(750)
        assertEquals("Terminal container must fill the WebView viewport", "true", evaluate(view,
            "terminal.rows > 1 && Math.abs(document.getElementById('terminal').getBoundingClientRect().height-innerHeight) < 2"))
        println("TERMINAL_GEOMETRY native=${view.width}x${view.height} web=" + evaluate(view,
            "JSON.stringify({cols:terminal.cols,rows:terminal.rows,viewport:[innerWidth,innerHeight],container:(()=>{const r=document.getElementById('terminal').getBoundingClientRect();return [r.width,r.height]})(),screen:(()=>{const r=document.querySelector('.xterm-screen').getBoundingClientRect();return [r.width,r.height]})()})"))
        val ready = CountDownLatch(1)
        val rect = Rect()
        compose.runOnUiThread {
            view.getGlobalVisibleRect(rect)
            view.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) { view.invalidate(); ready.countDown() }
            })
        }
        assertTrue("WebView did not produce a visual frame", ready.await(20, TimeUnit.SECONDS))
        assertTrue("Terminal is outside the visible window: $rect", rect.width() > 40 && rect.height() > 40)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        // AGP pulls this directory before uninstalling the test app.
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        val folder = File(output?.let { File(it) } ?: compose.activity.getExternalFilesDir(null), "ui-evidence").apply { mkdirs() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        var greenPixels = 0
        do {
            Thread.sleep(250)
            val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: continue
            greenPixels = 0
            // Inspect only the two fixture text rows, not green buttons/overlays elsewhere.
            val density = view.resources.displayMetrics.density
            for (y in maxOf(0, rect.top + 3) until minOf(bitmap.height, rect.bottom - 3, rect.top + (32 * density).toInt())) {
                for (x in maxOf(0, rect.left + 3) until minOf(bitmap.width, rect.right - 3, rect.left + (250 * density).toInt())) {
                    val pixel = bitmap.getPixel(x, y)
                    if (Color.green(pixel) > 70 && Color.green(pixel) > Color.red(pixel) + 25 &&
                        Color.green(pixel) > Color.blue(pixel) + 20) greenPixels++
                }
            }
            File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            if (greenPixels >= 40) return
        } while (System.nanoTime() < deadline)
        fail("Buffer contains text but Android terminal pixels are blank ($greenPixels green pixels); screenshot: $folder/$name.png")
    }

    private fun closeEditor() {
        if(compose.onAllNodesWithTag("close-text-editor").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("close-text-editor").performClick()
            compose.waitForIdle()
        }
    }
    private fun draftNode(): androidx.compose.ui.test.SemanticsNodeInteraction {
        if(compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isEmpty())
            compose.onNodeWithTag("terminal-editor").performClick()
        return compose.onNodeWithTag("command-input")
    }
    private fun openReplies() {closeEditor();compose.onNodeWithTag("quick-replies").performClick()}
    private fun openTools() {closeEditor();compose.onNodeWithText("工具").performClick()}
    private fun sendEditor() {
        compose.onNodeWithTag("insert-terminal").performClick()
        compose.waitUntil(30000) {
            var pending=true
            compose.runOnUiThread {
                val field=MainActivity::class.java.getDeclaredField("pastePending\$delegate").apply {isAccessible=true}
                @Suppress("UNCHECKED_CAST")
                pending=(field.get(compose.activity) as androidx.compose.runtime.MutableState<Boolean>).value
            }
            !pending
        }
        if(compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isEmpty())
            compose.onNodeWithTag("terminal-key-Enter").performClick()
    }

    private fun disconnectFixture() {
        // Disconnect is no longer a product button; still exercise stale-output protection.
        compose.runOnUiThread {
            val method=MainActivity::class.java.getDeclaredMethod("disconnect",TerminalStatus::class.java,Boolean::class.javaPrimitiveType)
            method.isAccessible=true
            method.invoke(compose.activity,TerminalStatus(uiText(R.string.status_disconnected)),true)
        }
    }

    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        Thread.sleep(750)
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        val folder = File(output?.let { File(it) } ?: compose.activity.getExternalFilesDir(null), "ui-evidence").apply { mkdirs() }
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun lightDarkAndSystemThemesPersistAndKeepTerminalContent() {
        val prefs=compose.activity.getSharedPreferences("terminal-settings",0)
        val previousPalette=prefs.getString("palette",null)
        val mode=compose.activity.getSystemService(android.app.UiModeManager::class.java)
        try {
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithTag("palette-EMERALD").performScrollTo().performClick()
            compose.onNodeWithTag("theme-LIGHT").performScrollTo().performClick().assertIsSelected()
            saveScreenshot("settings-light")
            compose.onNodeWithTag("settings-back").performClick()
            saveScreenshot("home-light")
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithTag("theme-LIGHT").assertIsSelected()
            val view=terminal()
            compose.waitUntil(30000) { evaluate(view,"typeof setTerminalAppearance")=="\"function\"" }
            assertEquals("\"#f7faf8\"",evaluate(view,"terminal.options.theme.background"))
            compose.onNodeWithTag("theme-SYSTEM").performClick()
            val activity=compose.activity
            compose.runOnUiThread { mode.setApplicationNightMode(android.app.UiModeManager.MODE_NIGHT_YES) }
            compose.waitUntil(10000) { evaluate(view,"terminal.options.theme.background")=="\"#111916\"" }
            assertSame(activity,compose.activity)
            compose.runOnUiThread { mode.setApplicationNightMode(android.app.UiModeManager.MODE_NIGHT_NO) }
            compose.waitUntil(10000) { evaluate(view,"terminal.options.theme.background")=="\"#f7faf8\"" }
            compose.onNodeWithTag("theme-DARK").performClick()
            compose.waitUntil(10000) { evaluate(view,"terminal.options.theme.foreground")=="\"#e9efec\"" }
            compose.onNodeWithTag("theme-LIGHT").performClick()
            compose.onNodeWithTag("settings-back").performClick()
            showTerminalForFixture()
            compose.runOnUiThread { view.connection("theme-test") }
            view.render("浅色终端 Light terminal\r\n\u001b[31mError red\u001b[0m / \u001b[32mSuccess green\u001b[0m".toByteArray(),"theme-test")
            saveScreenshot("terminal-light")
            openTools()
            compose.onNodeWithTag("select-terminal-text").performScrollTo().performClick()
            compose.onNodeWithText("选择复制").assertExists()
            compose.runOnUiThread {
                val text=android.view.inspector.WindowInspector.getGlobalWindowViews().firstNotNullOf {it.findViewWithTag<android.widget.TextView>("terminal-copy-text")}
                assertEquals(0xFF18251E.toInt(),text.currentTextColor)
            }
            saveScreenshot("copy-light")
            compose.onNodeWithTag("close-terminal-copy").performClick()
            assertTrue(evaluate(view,"terminalSnapshot().text").contains("浅色终端"))
        } finally {
            prefs.edit().remove("appearance").putString("palette",previousPalette).commit()
            compose.runOnUiThread { mode.setApplicationNightMode(android.app.UiModeManager.MODE_NIGHT_AUTO) }
            compose.activityRule.scenario.recreate()
        }
    }

    @Test fun pastedPrivateKeySupportsClipboardCancellationAndPersistence() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureKey"))
        val store=ServerProfiles(compose.activity)
        store.all().forEach {store.delete(it.id)}
        val key=Base64.getDecoder().decode(args.getString("fixtureKey"))
        val profile=ServerProfile(name="paste-key-test",host="127.0.0.1",port=9,user="test",path="tmux",keyAuthentication=true)
        store.save(profile,SavedCredentials("",key,"original-passphrase"))
        ServerCache(compose.activity).markAttempt(profile)
        try {
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("more-${profile.id}").performClick()
            compose.onNodeWithText("编辑服务器").performClick()
            compose.onNodeWithTag("server-key-file").performScrollTo().assertExists()
            compose.onNodeWithTag("server-key-paste").performScrollTo().performClick()
            compose.onNodeWithTag("private-key-text").performTextReplacement("ssh-ed25519 AAAA public")
            compose.onNodeWithTag("confirm-key-paste").performClick()
            compose.onNodeWithText("请粘贴完整私钥",substring=true).assertExists()
            compose.onAllNodesWithText("取消").onLast().performClick()
            compose.onNodeWithTag("server-key-paste").performScrollTo().performClick()
            compose.runOnUiThread {
                (compose.activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("fixture",key.toString(Charsets.UTF_8)))
            }
            compose.onNodeWithTag("paste-key-clipboard").performClick()
            compose.onNodeWithTag("confirm-key-paste").performClick()
            compose.onNodeWithTag("server-secret").performScrollTo().performTextReplacement("paste-passphrase-marker")
            compose.runOnUiThread {
                (compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .hideSoftInputFromWindow(compose.activity.window.decorView.windowToken,0)
            }
            Thread.sleep(1000)
            saveScreenshot("private-key-auth")
            compose.onNodeWithTag("save-server").performClick()
            compose.waitUntil(30000) { compose.onAllNodesWithTag("save-server-anyway").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("save-server-anyway").performClick()
            compose.waitUntil(10000) { store.credentials(profile)?.passphrase == "paste-passphrase-marker" }
            assertArrayEquals(key,store.credentials(profile)!!.privateKey)
            assertEquals("paste-passphrase-marker",store.credentials(profile)!!.passphrase)
            val log=DebugLog.snapshot().toString(Charsets.UTF_8)
            assertTrue(log.contains("KEY_PASTE"))
            assertFalse(log.contains("paste-passphrase-marker"))
            assertFalse(log.contains("BEGIN OPENSSH"))
        } finally {store.delete(profile.id)}
    }

    @Test fun debugLogsAreRedactedBoundedAndExportable() {
        DebugLog.clear()
        DebugLog.event(DebugLog.Event.CONNECTION_FAILED,7,error=IllegalStateException("SECRET_MARKER password=abc key=PRIVATE command=echo-private"))
        DebugLog.stage(dev.mtmux.core.ConnectProgress(2,dev.mtmux.core.ConnectProgress.Stage.AUTHENTICATING),7)
        DebugLog.connectionTrace(DebugLog.Owner.CONNECT, 7, dev.mtmux.core.ConnectionTrace(
            3, dev.mtmux.core.ConnectionPhase.DNS, dev.mtmux.core.TraceResult.OK, 25, 0, parent=1))
        val snapshot=DebugLog.snapshot().toString(Charsets.UTF_8)
        // Stage codes are structural (hop*10+stage), independent of UI language.
        assertTrue(snapshot.contains("SSH_STAGE a=7 b=22"))
        assertTrue(snapshot.contains("diagnostics v2"))
        assertTrue(snapshot.contains("SSH_TRACE source=CONNECT a=7 attempt=7 op=3 parent=1 phase=DNS result=OK elapsedMs=25 hop=0"))
        assertTrue(snapshot.contains("CONNECTION_FAILED a=7 b=0 type=IllegalStateException reason=OTHER "))
        assertTrue(snapshot.contains("CONNECTION_FAILED"));assertTrue(snapshot.contains("processStartedAt="))
        assertFalse(snapshot.contains("SECRET_MARKER"));assertFalse(snapshot.contains("SECRET_PROGRESS"))
        assertFalse(snapshot.contains("echo-private"));assertFalse(snapshot.contains("example.invalid"))
        assertTrue(snapshot.toByteArray().size<10*1024*1024+1024)
        compose.onNodeWithTag("settings").performClick()
        compose.onNodeWithText("首页任务状态灯").assertDoesNotExist()
        compose.onNodeWithTag("export-debug-log").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("最多保留最近 10 MiB",substring=true).assertDoesNotExist()
        saveScreenshot("debug-log-settings")
        compose.onNodeWithTag("export-debug-log").performClick()
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        fun saveNode(): android.view.accessibility.AccessibilityNodeInfo? {
            val root=automation.rootInActiveWindow ?: return null
            val queue=java.util.ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>();queue.add(root)
            while(queue.isNotEmpty()) {
                val node=queue.removeFirst()
                if(node.text?.toString()?.equals("save",true)==true && node.isEnabled && node.isClickable) return node
                for(j in 0 until node.childCount) node.getChild(j)?.let {queue.add(it)}
            }
            return null
        }
        compose.waitUntil(10000) {saveNode()!=null}
        assertTrue(saveNode()!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
        compose.waitUntil(10000) {compose.onAllNodesWithText("日志已保存，可作为附件反馈问题").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("clear-debug-log").performScrollTo().performClick()
        compose.waitUntil(10000) {compose.onAllNodesWithText("历史日志已清空，后续事件继续记录").fetchSemanticsNodes().isNotEmpty()}
        assertFalse(DebugLog.snapshot().toString(Charsets.UTF_8).contains("CONNECTION_FAILED"))
    }

    @Test fun homeTaskLightsPersistExpireAndAggregateWithoutStoringText() {
        val store=ServerProfiles(compose.activity)
        store.all().forEach {store.delete(it.id)}
        val profile=ServerProfile(name="状态灯示例",host="127.0.0.1",port=9,user="test",path="tmux",keyAuthentication=false)
        store.save(profile,SavedCredentials("test"))
        val tasks=(0..4).map {i -> RecentTask(profile.id,profile.host,9,"test","tmux","pin","1:2:${'$'}0:@$i:%$i:${100+i}","Agent","任务 $i")}
        val states=listOf(dev.mtmux.core.TaskState.ATTENTION,dev.mtmux.core.TaskState.RUNNING,dev.mtmux.core.TaskState.COMPLETED,dev.mtmux.core.TaskState.UNKNOWN,dev.mtmux.core.TaskState.COMPLETED)
        val sibling=tasks[4].copy(identity="1:2:${'$'}0:@4:%5:105")
        val cache=ServerCache(compose.activity)
        try {
            val written=cache.write(profile,tasks+ sibling,tasks.zip(states).associate {it.first.identity!! to it.second}+mapOf(sibling.identity!! to dev.mtmux.core.TaskState.UNKNOWN))
            cache.markAttempt(profile)
            compose.activityRule.scenario.recreate()
            tasks.forEachIndexed {i,task ->
                val expected=if(i==4) dev.mtmux.core.TaskState.UNKNOWN else states[i]
                compose.onNodeWithTag("task-status-${profile.id}-${task.binding!!.pane}",useUnmergedTree=true).performScrollTo().assertContentDescriptionEquals("上次刷新：${compose.activity.getString(expected.text())}")
                assertEquals(dev.mtmux.core.TaskState.UNKNOWN,written.taskState(task,written.updatedAt+30*60*1000L))
            }
            assertEquals(dev.mtmux.core.TaskState.COMPLETED,ServerCache(compose.activity).read(profile)!!.taskState(tasks[2]))
            saveScreenshot("home-task-lights")
            compose.onNodeWithTag("task-${profile.id}-%4").performScrollTo().performClick()
            compose.onNodeWithTag("pane-status-${profile.id}-%5",useUnmergedTree=true).performScrollTo().assertContentDescriptionEquals("上次刷新：未知或已过期")
            // A failed refresh must not continue displaying a green cached success.
            compose.onNodeWithTag("refresh-${profile.id}").performScrollTo().performClick()
            compose.waitUntil(10000) {compose.onAllNodesWithText("显示上次缓存",substring=true).fetchSemanticsNodes().isNotEmpty()}
            compose.onNodeWithTag("task-status-${profile.id}-%2",useUnmergedTree=true).assertContentDescriptionEquals("上次刷新：未知或已过期")
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("task-status-${profile.id}-%2",useUnmergedTree=true).assertContentDescriptionEquals("上次刷新：未知或已过期")
        } finally {store.delete(profile.id)}
    }

    @Test fun taskStatusDiscoveryReadsExactPaneWithoutChangingFocus() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureTmux"))
        val key=Base64.getDecoder().decode(args.getString("fixtureKey"))
        val profile=ServerProfile(name="status-probe",host="127.0.0.1",port=args.getString("fixturePort")!!.toInt(),user=args.getString("fixtureUser")!!,path=args.getString("fixtureTmux")!!,keyAuthentication=true)
        val client=dev.mtmux.core.SshClient(object:dev.mtmux.core.PinStore {override fun get(endpoint:String)=args.getString("fixtureHostKey")})
        val tmux=dev.mtmux.core.Tmux.quote(profile.path)
        var session=""
        try {
            client.connect(dev.mtmux.core.Login(profile.host,profile.port,profile.user,"",key))
            // A supplied window name disables tmux automatic-rename: the two discovery calls
            // must compare the same fixture, not a startup transition from bash to sleep.
            session=client.exec("$tmux new-session -d -P -F '#{session_id}' -s phone-status-fixture -n status-fixture 'printf \"Reply complete\\n› Ask Codex to do anything\\nGPT-6-Astra medium · ~/project  ⚠ 5 · f2\\n\"; sleep 120'").output.trim()
            assertTrue(session.startsWith("$"))
            Thread.sleep(250)
            val tasks=client.discoverTasks(profile,args.getString("fixtureHostKey")!!).filter {it.binding?.session==session}
            assertEquals(1,tasks.size)
            val batch = client.discoverTaskSnapshots(profile.path).filter { it.binding.session == session }
            assertEquals(tasks.map { it.copy(usedAt=0) }, batch.recentTasks(profile, args.getString("fixtureHostKey")!!).map { it.copy(usedAt=0) })
            assertEquals(dev.mtmux.core.TaskState.COMPLETED, batch.single().state)
            val bound=client.bindPane(session,profile.path)
            val before=client.exec("$tmux display-message -p -t ${dev.mtmux.core.Tmux.quote(session)} '#{window_id}:#{pane_id}:#{pane_in_mode}'").output
            assertEquals(dev.mtmux.core.TaskState.COMPLETED,client.discoverTaskStates(tasks,profile.path)[tasks.single().identity])
            assertEquals(before,client.exec("$tmux display-message -p -t ${dev.mtmux.core.Tmux.quote(session)} '#{window_id}:#{pane_id}:#{pane_in_mode}'").output)
            val dead=tasks.single().copy(identity=bound.identity.substringBeforeLast(':')+":999999")
            assertEquals(dev.mtmux.core.TaskState.UNKNOWN,client.discoverTaskStates(listOf(dead),profile.path)[dead.identity])
            val cache=ServerCache(compose.activity)
            cache.write(profile,tasks,client.discoverTaskStates(tasks,profile.path))
            val raw=compose.activity.getSharedPreferences("server-profiles",0).getString("cache:${profile.id}","")!!
            assertFalse(raw.contains("Ask Codex to do anything"))
            // A refresh newer than the last minute tick must light immediately, without recreation.
            val store = ServerProfiles(compose.activity)
            store.all().forEach { store.delete(it.id) }
            store.save(profile, SavedCredentials("",key,""))
            compose.activity.getSharedPreferences("host-pins",0).edit().putString(profile.trustEndpoint(),args.getString("fixtureHostKey")).commit()
            cache.write(profile,tasks)
            cache.markAttempt(profile)
            compose.activityRule.scenario.recreate()
            val tag = "task-status-${profile.id}-${bound.pane}"
            compose.onNodeWithTag(tag,useUnmergedTree=true).assertContentDescriptionEquals("上次刷新：未知或已过期")
            compose.onNodeWithTag("refresh-${profile.id}").performScrollTo().performClick()
            compose.waitUntil(10000) {
                compose.onAllNodes(hasTestTag(tag) and hasContentDescription("上次刷新：${compose.activity.getString(dev.mtmux.core.TaskState.COMPLETED.text())}"),useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()
            }
            saveScreenshot("home-status-immediate")
        } finally {
            if(session.startsWith("$")) client.exec("$tmux kill-session -t ${dev.mtmux.core.Tmux.quote(session)}")
            client.close();ServerProfiles(compose.activity).delete(profile.id)
        }
    }

    @Test fun bottomQuickRepliesSendImmediatelyAndKeepTheLocalDraft() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureTmux"))
        val store=ServerProfiles(compose.activity)
        store.all().forEach {store.delete(it.id)}
        val profile=ServerProfile(name="Agent fixture",host="127.0.0.1",port=args.getString("fixturePort")!!.toInt(),user=args.getString("fixtureUser")!!,path=args.getString("fixtureTmux")!!,keyAuthentication=true)
        store.save(profile,SavedCredentials("",Base64.getDecoder().decode(args.getString("fixtureKey")),""))
        ServerCache(compose.activity).markAttempt(profile)
        compose.activity.getSharedPreferences("host-pins",0).edit().putString(profile.trustEndpoint(),args.getString("fixtureHostKey")).commit()
        val prefs=compose.activity.getSharedPreferences("terminal-settings",0)
        val savedReplies=prefs.getString("quick-replies",null)
        val firstReply="printf 'MTMUX_QUICK_%s\\n' SENT_ONE"
        val editedReply="printf 'MTMUX_QUICK_%s\\n' EDITED"
        QuickReplies(compose.activity).save(listOf(firstReply,"another reply"))
        try {
            compose.activityRule.scenario.recreate()
            val view=terminal()
            compose.onNodeWithTag("ssh-${profile.id}").performClick()
            compose.waitUntil(30000) {evaluate(view,"typeof connected !== 'undefined' && connected")=="true" && evaluate(view,"terminalSnapshot().text").contains("MTMUX_SSH_WELCOME")}
            evaluate(view,"window.replyInputs=[];terminal.onData(d=>replyInputs.push(d));")
            compose.onNodeWithTag("agent-card").assertDoesNotExist()
            compose.onNodeWithTag("hide-keyboard").assertDoesNotExist()
            val toolsButton=compose.onNodeWithTag("terminal-tools").fetchSemanticsNode().boundsInRoot
            val repliesButton=compose.onNodeWithTag("quick-replies").fetchSemanticsNode().boundsInRoot
            assertTrue(toolsButton.right<=repliesButton.left)
            assertEquals(toolsButton.center.y,repliesButton.center.y,1f)
            // Use an identical local draft: a direct quick reply must not clear it on acknowledgement.
            draftNode().performTextReplacement(firstReply)
            openReplies()
            compose.onNodeWithTag("quick-reply-0").performClick()
            compose.onNodeWithTag("command-input").assertDoesNotExist()
            compose.onNodeWithTag("append-quick-reply").assertDoesNotExist()
            compose.waitUntil(30000) {evaluate(view,"terminalSnapshot().text.split('\\n').filter(l=>l.trim()==='MTMUX_QUICK_SENT_ONE').length")=="1"}
            draftNode().assertTextContains(firstReply)
            openReplies()
            compose.onNodeWithTag("edit-quick-reply-0").performClick()
            compose.onNodeWithTag("quick-reply-editor").performTextReplacement(editedReply)
            compose.onNodeWithTag("save-quick-reply").performClick()
            assertEquals(editedReply,QuickReplies(compose.activity).all().first())
            compose.onNodeWithTag("quick-reply-0").performClick()
            compose.waitUntil(30000) {evaluate(view,"terminalSnapshot().text.split('\\n').filter(l=>l.trim()==='MTMUX_QUICK_EDITED').length")=="1"}
            draftNode().assertTextContains(firstReply)
            openReplies()
            evaluate(view,"replyInputs=[]")
            disconnectFixture()
            compose.onNodeWithTag("quick-reply-0").performClick()
            compose.onNodeWithText(compose.activity.getString(R.string.status_quick_reply_stale)).assertExists()
            assertEquals("[]",evaluate(view,"replyInputs"))
            draftNode().assertTextContains(firstReply)
        } finally {
            store.delete(profile.id)
            prefs.edit().apply {if(savedReplies==null) remove("quick-replies") else putString("quick-replies",savedReplies)}.commit()
        }
    }

    @Test fun quickRepliesSubmitToBoundPaneWithoutFollowingDesktopFocus() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureTmux"))
        val port=args.getString("fixturePort")!!.toInt()
        val path=args.getString("fixtureTmux")!!
        val login=Login("127.0.0.1",port,args.getString("fixtureUser")!!,"",Base64.getDecoder().decode(args.getString("fixtureKey")))
        val controller=SshClient(object:PinStore {override fun get(endpoint:String)=args.getString("fixtureHostKey")})
        controller.connect(login)
        val tmux=Tmux.quote(path)
        val session=controller.exec("$tmux new-session -d -P -F '#{session_id}' -s quick-bound -x 80 -y 24 'stty -echo; cat'").output.trim()
        val prefs=compose.activity.getSharedPreferences("terminal-settings",0)
        val savedReplies=prefs.getString("quick-replies",null)
        QuickReplies(compose.activity).save(listOf("QUICK_BOUND_SENT"))
        try {
            val bound=controller.bindPane(session,path)
            showTerminalForFixture()
            val view=terminal()
            compose.waitUntil(30000) {evaluate(view,"typeof window.receive")=="\"function\""}
            compose.runOnUiThread {
                compose.activity.getSharedPreferences("host-pins",0).edit().putString("[127.0.0.1]:$port",args.getString("fixtureHostKey")).commit()
                val connect=MainActivity::class.java.getDeclaredMethod("connect",Login::class.java,String::class.java,String::class.java,Boolean::class.javaPrimitiveType)
                connect.isAccessible=true
                connect.invoke(compose.activity,login,path,session,false)
            }
            compose.waitUntil(30000) {evaluate(view,"connected")=="true"}
            fun capture(pane:String)=controller.exec(Tmux.history(pane,path)).output
            fun submitted()=capture(bound.pane).lineSequence().count {it.trim()=="QUICK_BOUND_SENT"}
            openReplies()
            compose.onNodeWithTag("quick-reply-0").performClick()
            // Echo is disabled: cat only prints the line once Enter has actually reached the pane.
            compose.waitUntil(10000) {submitted()==1}
            compose.onNodeWithTag("command-input").assertDoesNotExist()
            openReplies()
            val second=controller.exec("$tmux split-window -h -P -F '#{pane_id}' -t '${bound.pane}' 'stty -echo; cat'").output.trim()
            assertTrue(second,second.matches(Regex("%[0-9]+")))
            compose.onNodeWithTag("quick-reply-0").performClick()
            compose.waitUntil(10000) {compose.onAllNodesWithText(compose.activity.getString(R.string.status_input_blocked)).fetchSemanticsNodes().isNotEmpty()}
            assertEquals(1,submitted())
            assertFalse(capture(second).contains("QUICK_BOUND_SENT"))
            controller.exec("$tmux select-pane -t '${bound.pane}'")
            openReplies()
            compose.onNodeWithTag("quick-reply-0").performClick()
            compose.waitUntil(10000) {submitted()==2}
            assertFalse(capture(second).contains("QUICK_BOUND_SENT"))
            disconnectFixture()
        } finally {
            try {controller.exec("$tmux kill-session -t '$session'")}
            finally {
                controller.close()
                prefs.edit().apply {if(savedReplies==null) remove("quick-replies") else putString("quick-replies",savedReplies)}.commit()
            }
        }
    }

    @Test fun connectionErrorsIdentifyTargetAndJumpWithoutCredentialText() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureTmux"))
        val port=args.getString("fixturePort")!!.toInt()
        val user=args.getString("fixtureUser")!!
        val store=ServerProfiles(compose.activity)
        store.all().forEach { store.delete(it.id) }
        val target=ServerProfile(name="认证失败测试",host="127.0.0.1",port=port,user=user,path="tmux",keyAuthentication=false)
        val jump=JumpHost(host="127.0.0.1",port=port,user=user,keyAuthentication=true)
        val via=target.copy(id="error-jump-fixture",name="跳板错误测试",jumps=listOf(jump))
        store.save(target,SavedCredentials("DO_NOT_DISPLAY_PASSWORD"))
        store.save(via,SavedCredentials("DO_NOT_DISPLAY_PASSWORD",jumps=mapOf(jump.id to SavedCredentials("","PRIVATE_KEY_MARKER".toByteArray(),""))))
        val cache=ServerCache(compose.activity)
        listOf(target,via).forEach { cache.markAttempt(it) }
        compose.activity.getSharedPreferences("host-pins",0).edit().putString(target.trustEndpoint(),args.getString("fixtureHostKey")).commit()
        try {
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("ssh-${target.id}").performClick()
            try { compose.waitUntil(20000) { compose.onAllNodesWithText("目标服务器：认证失败",substring=true).fetchSemanticsNodes().isNotEmpty() } }
            catch(error: Throwable) {saveScreenshot("failure-auth-status");throw error}
            compose.onNodeWithText("DO_NOT_DISPLAY_PASSWORD",substring=true).assertDoesNotExist()
            saveScreenshot("connection-auth-error")
            compose.onNodeWithTag("terminal-home").performClick()
            compose.onNodeWithTag("ssh-${via.id}").performClick()
            compose.waitUntil(15000) { compose.onAllNodesWithText("跳板 1：私钥无法读取",substring=true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("PRIVATE_KEY_MARKER",substring=true).assertDoesNotExist()
            saveScreenshot("connection-jump-error")
            compose.onNodeWithTag("terminal-home").performClick()
        } finally { store.delete(target.id);store.delete(via.id) }
    }

    @Test fun nativeSelectionCopiesImmutableUnicodeTextWithoutRemoteInput() {
        showTerminalForFixture()
        val view=terminal()
        compose.waitUntil(30000) { evaluate(view,"typeof terminalSnapshot")=="\"function\"" }
        compose.runOnUiThread { view.connection("copy-test") }
        view.render("中文选择 👋 copy words\r\n第二行 command --help".toByteArray(),"copy-test")
        evaluate(view,"window.copyInputs=[]; terminal.onData(d=>copyInputs.push(d));")
        openTools()
        compose.onNodeWithTag("select-terminal-text").performScrollTo().performClick()
        compose.onNodeWithText("选择复制").assertExists()
        var nativeText: android.widget.TextView? = null
        compose.runOnUiThread {
            nativeText=android.view.inspector.WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull {
                it.findViewWithTag<android.widget.TextView>("terminal-copy-text")
            }
        }
        val text=requireNotNull(nativeText)
        val location=IntArray(2)
        var pressX=0f; var pressY=0f
        compose.runOnUiThread {
            text.getLocationOnScreen(location)
            pressX=location[0]+text.totalPaddingLeft+text.layout.getPrimaryHorizontal(1)
            pressY=(location[1]+text.totalPaddingTop+(text.layout.getLineTop(0)+text.layout.getLineBottom(0))/2).toFloat()
        }
        val down=android.os.SystemClock.uptimeMillis()
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        instrumentation.sendPointerSync(android.view.MotionEvent.obtain(down,down,android.view.MotionEvent.ACTION_DOWN,pressX,pressY,0).apply { source=android.view.InputDevice.SOURCE_TOUCHSCREEN })
        Thread.sleep(android.view.ViewConfiguration.getLongPressTimeout().toLong()+250)
        instrumentation.sendPointerSync(android.view.MotionEvent.obtain(down,android.os.SystemClock.uptimeMillis(),android.view.MotionEvent.ACTION_UP,pressX,pressY,0).apply { source=android.view.InputDevice.SOURCE_TOUCHSCREEN })
        fun handles(view: View): List<View> = (if(view.javaClass.simpleName.contains("Selection") && view.javaClass.simpleName.endsWith("HandleView")) listOf(view) else emptyList()) +
            (if(view is ViewGroup) (0 until view.childCount).flatMap { handles(view.getChildAt(it)) } else emptyList())
        compose.waitUntil(10000) {
            var count=0
            compose.runOnUiThread { count=android.view.inspector.WindowInspector.getGlobalWindowViews().flatMap { handles(it) }.size }
            count>=2
        }
        saveScreenshot("terminal-copy-selection")
        var selected=""
        compose.waitUntil(10000) {
            var hasSelection=false
            compose.runOnUiThread { hasSelection=text.selectionStart >= 0 && text.selectionEnd>text.selectionStart }
            hasSelection
        }
        compose.runOnUiThread {
            assertTrue(text.isTextSelectable)
            selected=text.text.substring(text.selectionStart,text.selectionEnd)
            assertTrue(text.onTextContextMenuItem(android.R.id.copy))
        }
        compose.runOnUiThread {
            val clipboard=compose.activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            assertEquals(selected,clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
        view.render("\r\nLATER_OUTPUT".toByteArray(),"copy-test")
        compose.onNodeWithTag("copy-all-terminal").performClick()
        compose.runOnUiThread {
            val clipboard=compose.activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            assertEquals("中文选择 👋 copy words\n第二行 command --help",clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
        assertEquals("[]",evaluate(view,"copyInputs"))
        saveScreenshot("terminal-native-copy")
        compose.onNodeWithTag("close-terminal-copy").performClick()
        assertTrue(evaluate(view,"terminalSnapshot().text").contains("LATER_OUTPUT"))
    }

    @Test fun privacyDisplayPersistsAndProtectsCredentialScreens() {
        val prefs=compose.activity.getSharedPreferences("privacy-display",0)
        prefs.edit().clear().commit()
        val store=ServerProfiles(compose.activity)
        val profile=ServerProfile(name="private-user@192.0.2.67",host="192.0.2.67",port=22,user="private-user",path="tmux",keyAuthentication=false)
        store.save(profile,SavedCredentials("fixture",null,""))
        ServerCache(compose.activity).markAttempt(profile)
        compose.activityRule.scenario.recreate()
        fun assertSecure(expected:Boolean) {
            compose.waitUntil(10000) {
                var secure=false
                compose.runOnUiThread {secure=compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0}
                secure==expected
            }
        }
        try {
            val label=PrivacyDisplay(compose.activity).label(profile,true)
            assertEquals(label,PrivacyDisplay(compose.activity).label(profile.copy(name=""),true))
            assertEquals("工作机器",PrivacyDisplay(compose.activity).label(profile.copy(name="工作机器"),true))
            compose.onNodeWithTag("server-title-${profile.id}",useUnmergedTree=true).assertTextContains(label,substring=true)
            compose.onAllNodesWithText(profile.host,substring=true).assertCountEquals(0)
            assertSecure(false)
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithTag("privacy-display").performScrollTo().assertIsOn().performClick()
            assertSecure(true)
            compose.onNodeWithTag("settings-back").performClick()
            compose.onNodeWithTag("server-title-${profile.id}",useUnmergedTree=true).assertTextContains("private-user@192.0.2.67",substring=true)
            compose.activityRule.scenario.recreate()
            assertSecure(true)
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithTag("privacy-display").performScrollTo().assertIsOff().performClick()
            compose.onNodeWithTag("settings-back").performClick()
            assertSecure(false)
            compose.onNodeWithTag("server-title-${profile.id}",useUnmergedTree=true).assertTextContains(label,substring=true)
            compose.onNodeWithTag("add-server").performClick()
            assertSecure(true)
            compose.onNodeWithTag("server-key-paste").performScrollTo().performClick()
            assertSecure(true)
            compose.onNodeWithTag("private-key-text").assertIsDisplayed()
            if (android.os.Build.VERSION.SDK_INT >= 29) compose.runOnUiThread {
                val windows=android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }
                assertTrue(windows.size >= 2)
                assertTrue(windows.all { (it.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_SECURE != 0 })
            }
            // Close nested private-key dialog, then leave the protected editor.
            compose.onAllNodesWithText("取消").onLast().performClick()
            assertSecure(true)
            compose.onNodeWithTag("cancel-edit").performClick()
            assertSecure(false)
            compose.onNodeWithTag("more-${profile.id}").performClick()
            compose.onNodeWithText("编辑服务器").performClick()
            assertSecure(true)
            compose.onNodeWithTag("profile-name").assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("")))
            compose.onNodeWithTag("save-server").performClick()
            assertSecure(false)
            assertEquals("",store.all().first {it.id==profile.id}.name)
            compose.activityRule.scenario.recreate()
            assertSecure(false)
            assertEquals(label,PrivacyDisplay(compose.activity).label(profile,true))
            saveScreenshot("privacy-home")
            showTerminalForFixture()
            compose.onNodeWithTag("terminal-title").performClick()
            assertSecure(true)
            compose.onNodeWithText("关闭").performClick()
            assertSecure(false)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            assertSecure(true)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            assertSecure(false)
        } finally {
            store.delete(profile.id)
            prefs.edit().putBoolean("enabled",true).commit()
        }
    }

    @Test fun terminalRightEdgeFitsChineseAndAscii() {
        showTerminalForFixture()
        val view=terminal()
        compose.waitUntil(30000) { evaluate(view,"typeof window.receive") == "\"function\"" }
        compose.runOnUiThread { view.connection("edge-test") }
        for (size in listOf(14, 13, 17, 20)) {
            compose.runOnUiThread { view.font(size) }
            Thread.sleep(300)
            val cols=evaluate(view,"terminal.cols").toInt()
            val chinese="中文终端，右侧文字。测试：完成！".repeat(cols).take((cols-2)/2) + "A".repeat((cols-2)%2) + "末"
            view.render(("\u001b[2J\u001b[H"+chinese+"\r\n"+"W".repeat(cols)+"\r\n\u001b[1m"+chinese+"\u001b[0m").toByteArray(),"edge-test")
            Thread.sleep(400)
            val geometry=evaluate(view,"""JSON.stringify({
                cols:terminal.cols, viewport:innerWidth, dpr:devicePixelRatio,
                screen:document.querySelector('.xterm-screen').getBoundingClientRect().width,
                rows:[...document.querySelectorAll('.xterm-rows > div')].slice(0,3).map(row=>{
                    const range=document.createRange();range.selectNodeContents(row);
                    return {text:row.textContent,right:range.getBoundingClientRect().right};
                })
            })""")
            println("RIGHT_EDGE size=$size nativeWidth=${view.width} geometry=$geometry")
            saveScreenshot("right-edge-$size")
            assertEquals("Rendered row clipped: $geometry","true",evaluate(view,"""[...document.querySelectorAll('.xterm-rows > div')].slice(0,3).every(row=>{
                const range=document.createRange();range.selectNodeContents(row);
                return range.getBoundingClientRect().right <= document.querySelector('.xterm-screen').getBoundingClientRect().right + 1;
            })"""))
        }
    }

    @Test fun terminalRendersBytesAndSurvivesConfigurationPanelAndKeyboard() {
        showTerminalForFixture()
        val view = terminal()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (evaluate(view, "typeof window.receive") != "\"function\"") {
            assertTrue("Terminal asset page did not load", System.nanoTime() < deadline)
            Thread.sleep(100)
        }
        compose.runOnUiThread { view.connection("ui-test") }
        view.render("\u001b[32m中文 terminal ready\u001b[0m\r\n$ ".toByteArray(), "ui-test")
        assertTrue(evaluate(view, "terminal.buffer.active.getLine(0).translateToString(true)").contains("中文 terminal ready"))
        assertPaintedGreenText(view, "local-terminal-output")
        compose.runOnUiThread { assertTrue("WebView has no visible height", view.height >= 80 * view.resources.displayMetrics.density) }
        compose.onNodeWithTag("terminal-home").performClick()
        showTerminalForFixture()
        assertSame("Opening settings must not recreate the terminal", view, terminal())
        assertPaintedGreenText(view, "after-settings")
        draftNode().performClick().performTextInput("pwd")
        compose.waitUntil(15000) {
            var visible = false
            compose.runOnUiThread {
                visible = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            visible
        }
        compose.waitForIdle()
        draftNode().assertTextContains("pwd")
        compose.runOnUiThread { assertTrue("IME must not collapse WebView to zero", view.height >= 80 * view.resources.displayMetrics.density) }
        hideKeyboard()
        compose.onNodeWithTag("terminal-panel").assertIsDisplayed()
        compose.waitUntil(10000) { evaluate(view, "terminal.rows > 1") == "true" }
        assertPaintedGreenText(view, "after-keyboard")
    }
    @Test fun directTypingAndEditedPasteUseRemoteInputWithoutAutomaticSubmit() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use scripts/test_ssh.py --android", args.containsKey("fixturePort"))
        val port = args.getString("fixturePort")!!.toInt()
        showTerminalForFixture()
        val view = terminal()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (evaluate(view, "typeof window.sendDraft") != "\"function\"") {
            assertTrue(System.nanoTime() < deadline)
            Thread.sleep(100)
        }
        compose.runOnUiThread {
            compose.activity.getSharedPreferences("host-pins", 0).edit()
                .putString("[127.0.0.1]:$port", args.getString("fixtureHostKey")).commit()
            val login = Login("127.0.0.1", port, args.getString("fixtureUser")!!, "",
                Base64.getDecoder().decode(args.getString("fixtureKey")))
            // Test-only reflection avoids shipping any credential injection/debug network entry point.
            val method = MainActivity::class.java.getDeclaredMethod("connect", Login::class.java,
                String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
            method.isAccessible = true
            method.invoke(compose.activity, login, "tmux", null, false)
        }
        compose.waitUntil(30000) {
            evaluate(view,"connected") == "true"
        }
        val outputScript = "Array.from({length:terminal.buffer.active.length},(_,i)=>terminal.buffer.active.getLine(i).translateToString(true)).join('\\n')"
        compose.waitUntil(30000) { evaluate(view, outputScript).contains("MTMUX_SSH_WELCOME") }
        assertPaintedGreenText(view, "ssh-welcome-before-input")
        compose.onNodeWithTag("command-input").assertDoesNotExist()
        compose.runOnUiThread {
            fun endpoint(root: View): DirectTerminalInput? {
                if(root is DirectTerminalInput) return root
                if(root is ViewGroup) for(i in 0 until root.childCount) endpoint(root.getChildAt(i))?.let {return it}
                return null
            }
            val input=requireNotNull(endpoint(compose.activity.window.decorView))
                .onCreateInputConnection(android.view.inputmethod.EditorInfo())!!
            input.setComposingText("NEVER_COMMIT_PINYIN",1)
            input.commitText("printf '\\104\\111\\122\\105\\103\\124_OK\\n'XXXX",1)
            repeat(4) {repeat -> input.sendKeyEvent(android.view.KeyEvent(0,0,android.view.KeyEvent.ACTION_DOWN,android.view.KeyEvent.KEYCODE_DEL,repeat))}
            input.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_NONE)
        }
        compose.waitUntil(30000) {evaluate(view,outputScript).contains("DIRECT_OK")}
        assertFalse(evaluate(view,outputScript).contains("NEVER_COMMIT_PINYIN"))
        draftNode().performTextInput("printf '\\115\\124\\115\\125\\130_READY\\n'")
        compose.onNodeWithTag("insert-terminal").performClick()
        compose.waitUntil(30000) {compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isEmpty()}
        assertFalse(evaluate(view,outputScript).contains("MTMUX_READY"))
        compose.onNodeWithTag("terminal-key-Enter").performClick()
        compose.waitUntil(30000) {compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().isEmpty()}
        compose.waitUntil(30000) { evaluate(view, outputScript).contains("MTMUX_READY") }
        assertPaintedGreenText(view, "ssh-command-result")
        draftNode().performTextInput("keep this draft")
        disconnectFixture()
        draftNode().assertTextContains("keep this draft")
        compose.onNodeWithTag("insert-terminal").assertIsNotEnabled()
        compose.waitUntil(10000) { evaluate(view, outputScript).trim('"', '\n', ' ') == "" || !evaluate(view, outputScript).contains("MTMUX_READY") }
        compose.onNodeWithText("尚未连接 · 请查看上方提示\n可返回首页检查配置或重新连接。").assertIsDisplayed()
        view.render("LATE_STALE_OUTPUT".toByteArray(), "old-token")
        assertFalse(evaluate(view, outputScript).contains("LATE_STALE_OUTPUT"))
        saveScreenshot("manual-disconnect-cleared")
    }

    @Test fun functionKeyPagesFillWidthAndDeliverAllTwelveKeysToBoundPane() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureTmux"))
        val path=args.getString("fixtureTmux")!!
        val port=args.getString("fixturePort")!!.toInt()
        val login=Login("127.0.0.1",port,args.getString("fixtureUser")!!,"",Base64.getDecoder().decode(args.getString("fixtureKey")))
        val controller=dev.mtmux.core.SshClient(object:dev.mtmux.core.PinStore {override fun get(endpoint:String)=args.getString("fixtureHostKey")})
        controller.connect(login)
        val tmux=dev.mtmux.core.Tmux.quote(path)
        val script="import os,tty; tty.setraw(0); data=b''\nwhile len(data)<52: data+=os.read(0,52-len(data))\nprint('KEY_BYTES='+data.hex(),flush=True)"
        val command="python3 -c " + dev.mtmux.core.Tmux.quote(script) + "; sleep 300"
        val session=controller.exec("$tmux new-session -d -P -F '#{session_id}' -s function-keys -x 80 -y 24 " + dev.mtmux.core.Tmux.quote(command)).output.trim()
        try {
            val binding=controller.bindPane(session,path)
            showTerminalForFixture()
            val view=terminal()
            compose.waitUntil(30000) {evaluate(view,"typeof window.receive")=="\"function\""}
            compose.runOnUiThread {
                compose.activity.getSharedPreferences("host-pins",0).edit().putString(login.endpoint,args.getString("fixtureHostKey")).commit()
                MainActivity::class.java.getDeclaredMethod("connect",Login::class.java,String::class.java,String::class.java,Boolean::class.javaPrimitiveType).apply {isAccessible=true}.invoke(compose.activity,login,path,session,false)
            }
            compose.waitUntil(30000) {evaluate(view,"connected")=="true"}
            draftNode().performTextInput("UNSENT_FUNCTION_DRAFT");closeEditor()
            hideKeyboard()
            fun verifyWidth(labels:List<String>) {
                val bounds=labels.map {compose.onNodeWithTag("terminal-key-$it").fetchSemanticsNode().boundsInRoot}
                val bar=compose.onNodeWithTag("terminal-key-pages").fetchSemanticsNode().boundsInRoot
                assertTrue(kotlin.math.abs(bounds.first().left-bar.left)<2)
                assertTrue(kotlin.math.abs(bounds.last().right-bar.right)<2)
                // Keycaps have gaps since the 0.9 refresh: six equal keys still span the whole bar.
                assertTrue(bounds.all {kotlin.math.abs(it.width-bounds.first().width)<2})
                assertTrue(bounds.zipWithNext().all {(a,b) -> b.left>=a.right-1})
            }
            verifyWidth(listOf("Esc","Tab","Ctrl-C","↑","↓","Enter"))
            compose.onNodeWithTag("terminal-key-pages").performTouchInput {swipeLeft()}
            compose.onNodeWithTag("terminal-key-Ctrl").assertIsDisplayed()
            compose.onNodeWithTag("terminal-key-pages").performTouchInput {swipeLeft()}
            verifyWidth((1..6).map {"F$it"})
            saveScreenshot("terminal-keys-f1-f6")
            (1..6).forEach {compose.onNodeWithTag("terminal-key-F$it").performClick()}
            compose.onNodeWithTag("terminal-key-pages").performTouchInput {swipeLeft()}
            verifyWidth((7..12).map {"F$it"})
            saveScreenshot("terminal-keys-f7-f12")
            (7..12).forEach {compose.onNodeWithTag("terminal-key-F$it").performClick()}
            val expected="1b4f501b4f511b4f521b4f531b5b31357e1b5b31377e1b5b31387e1b5b31397e1b5b32307e1b5b32317e1b5b32337e1b5b32347e"
            compose.waitUntil(15000) {controller.exec(dev.mtmux.core.Tmux.history(binding.pane,path)).output.replace("\n","").replace("\r","").contains("KEY_BYTES="+expected)}
            draftNode().assertTextContains("UNSENT_FUNCTION_DRAFT");closeEditor()
            compose.onNodeWithTag("terminal-key-pages").performTouchInput {swipeRight()}
            compose.onNodeWithTag("terminal-key-F1").assertIsDisplayed()
            disconnectFixture()
            compose.onNodeWithTag("terminal-key-F1").assertIsNotEnabled()
        } finally {controller.exec("$tmux kill-session -t '$session'");controller.close()}
    }

    @Test fun keyboardPreservesTopAnchorAndGridForHistoryAndAlternateScreen() {
        showTerminalForFixture()
        val view=terminal()
        compose.waitUntil(30000) { evaluate(view,"typeof setVisibleHeight")=="\"function\"" }
        compose.runOnUiThread { view.connection("anchor-test") }
        val anchor="JSON.stringify([terminal.cols,terminal.rows,terminal.buffer.active.viewportY,terminal.buffer.active.getLine(terminal.buffer.active.viewportY).translateToString(true),document.querySelector('.xterm-screen').getBoundingClientRect().top])"
        for(alternate in listOf(false,true)) {
            if(!alternate) {
                view.render((0..200).joinToString("\r\n") { "ANCHOR-$it" }.toByteArray(),"anchor-test")
                evaluate(view,"terminal.scrollToLine(70);true")
            } else {
                view.render("\u001b[?1049h\u001b[H\u001b[32mALTERNATE_ANCHOR\u001b[0m".toByteArray(),"anchor-test")
            }
            evaluate(view,"window.resizeCount=0;terminal.onResize(()=>window.resizeCount++);true")
            val before=evaluate(view,anchor)
            val top=IntArray(2);compose.runOnUiThread { view.getLocationOnScreen(top) }
            repeat(10) {
                draftNode().performClick()
                compose.waitUntil(10000) { var open=false;compose.runOnUiThread {open=ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime())==true};open }
                Thread.sleep(250)
                assertEquals(before,evaluate(view,anchor))
                val location=IntArray(2);compose.runOnUiThread {view.getLocationOnScreen(location)}
                assertEquals("Native WebView must not move",top[1],location[1])
                if(it==0) saveScreenshot(if(alternate) "terminal-alternate-keyboard" else "terminal-history-keyboard")
                hideKeyboard()
                compose.waitUntil(10000) { var closed=false;compose.runOnUiThread {closed=ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime())==false};closed }
                Thread.sleep(250)
                assertEquals(before,evaluate(view,anchor))
            }
            assertEquals("IME must not resize PTY/grid","0",evaluate(view,"window.resizeCount"))
        }
        saveScreenshot("terminal-keyboard-hidden")
    }

    @Test fun attachAndRotationSettleOnLiveOutputWithoutMouseInput() {
        showTerminalForFixture()
        val view = terminal()
        compose.waitUntil(30000) { evaluate(view, "typeof window.receive") == "\"function\"" }
        val activity = compose.activity
        val original = activity.requestedOrientation
        val token = "rotate-test"
        val visible = "getComputedStyle(screen).visibility === 'visible'"
        val latest = "terminal.buffer.active.viewportY === terminal.buffer.active.baseY"
        val fitted = "terminal.cols === fit.proposeDimensions().cols && terminal.rows === fit.proposeDimensions().rows"
        compose.runOnUiThread { view.connection(token) }
        evaluate(view, "window.sent=0;terminal.onData(()=>window.sent++);true")
        repeat(6) { part ->
            view.render(("\u001b[?1000h\u001b[?1006h" + "part-$part\r\n".repeat(80)).toByteArray(), token)
        }
        compose.waitUntil(10000) { evaluate(view, "$visible && $latest && screen.textContent.includes('part-5')") == "true" }
        try {
            for (landscape in listOf(true, false)) {
                compose.runOnUiThread {
                    activity.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                compose.waitUntil(15000) {
                    evaluate(view, "(innerWidth > innerHeight) === $landscape && $fitted") == "true"
                }
                assertSame(view, terminal())
                val parsed = CountDownLatch(1)
                view.renderAsync("snapshot\r\n".repeat(500).toByteArray(), token, snapshot = true) { parsed.countDown() }
                assertTrue(parsed.await(10, TimeUnit.SECONDS))
                view.render("live-$landscape".toByteArray(), token)
                compose.waitUntil(10000) {
                    evaluate(view, "$visible && $latest && $fitted && screen.textContent.includes('live-$landscape')") == "true"
                }
                assertEquals("0", evaluate(view, "window.sent"))
                assertEquals("1", evaluate(view, "document.querySelectorAll('.xterm-rows').length"))
            }
        } finally {
            compose.runOnUiThread { activity.requestedOrientation = original }
        }
    }

    @Test fun shellHistoryRespondsToTouchWithoutSendingInput() {
        showTerminalForFixture()
        val view = terminal()
        compose.waitUntil(30000) { evaluate(view, "typeof window.receive") == "\"function\"" }
        compose.runOnUiThread { view.connection("scroll-test") }
        view.render((0 until 200).joinToString("\r\n") { "line-%03d".format(it) }.toByteArray(), "scroll-test")
        compose.waitUntil(10000) { evaluate(view, "terminal.buffer.active.baseY > 100") == "true" }
        evaluate(view, "window.touchWrites=0;terminal.onData(()=>window.touchWrites++);true")
        compose.runOnUiThread { view.remoteTouch(false) }
        view.render("\u001b[?1000h\u001b[?1006h".toByteArray(), "scroll-test")
        val before = evaluate(view, "terminal.buffer.active.viewportY").toInt()
        compose.onNodeWithTag("terminal-webview").performTouchInput { swipeDown() }
        compose.waitUntil(10000) { evaluate(view, "terminal.buffer.active.viewportY").toInt() < before }
        assertEquals("Touch reading must not send mouse/key input", "0", evaluate(view, "window.touchWrites"))
        val readingPosition = evaluate(view, "terminal.buffer.active.viewportY").toInt()
        saveScreenshot("shell-touch-history")
        view.render("\r\nnew-output".toByteArray(), "scroll-test")
        assertTrue(evaluate(view, "terminal.buffer.active.viewportY").toInt() <= readingPosition)
        compose.onNodeWithTag("terminal-latest").performClick()
        compose.waitUntil(10000) { evaluate(view, "terminal.buffer.active.viewportY === terminal.buffer.active.baseY") == "true" }
    }

    @Test fun foldersSearchAndSortSurviveRecreationWithoutChangingConnections() {
        val store=ServerProfiles(compose.activity)
        val organization=ServerOrganization(compose.activity)
        val cache=ServerCache(compose.activity)
        store.all().forEach {store.delete(it.id)}
        organization.folders().forEach {organization.deleteFolder(it.id)}
        organization.sort(ServerSort.ADDED)
        val z=ServerProfile(name="Zulu",host="z.example.invalid",port=22,user="dev",path="tmux",keyAuthentication=false)
        val a=z.copy(id="alpha-folder-test",name="Alpha",host="a.example.invalid")
        val c=z.copy(id="chinese-folder-test",name="开发服务器",host="hidden.example.invalid")
        val profiles=listOf(z,a,c)
        profiles.forEach {store.save(it,SavedCredentials("FOLDER_SECRET"));cache.markAttempt(it)}
        val task=RecentTask(z.id,z.host,z.port,z.user,z.path,"pin","1:2:$0:@0:%0:3","Agent 会话","opencode 工作区",usedAt=2000)
        cache.write(z,listOf(task));store.rememberTask(task)
        store.rememberTask(RecentTask(a.id,a.host,a.port,a.user,a.path,"pin",null,"","",usedAt=1000))
        val prefs=compose.activity.getSharedPreferences("server-profiles",0)
        val before=profiles.associate {it.id to prefs.getString("credential:${it.id}",null)}
        val probe=prefs.getString("probe:${z.id}",null)
        try {
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("add-folder").performClick()
            compose.onNodeWithTag("folder-name").performTextInput("工作")
            compose.onNodeWithTag("save-folder").performClick()
            val folder=organization.folders().single()
            for(profile in listOf(z,a)) {
                compose.onNodeWithTag("more-${profile.id}").performScrollTo().performClick()
                compose.onNodeWithText("移动到文件夹").performClick()
                compose.onNodeWithTag("move-folder-${folder.id}").performClick()
            }
            compose.onNodeWithTag("server-sort").performClick()
            compose.onNodeWithTag("sort-NAME").performClick()
            fun y(id:String)=compose.onNodeWithTag("profile-$id").fetchSemanticsNode().boundsInRoot.top
            assertTrue(y(a.id)<y(z.id))
            compose.onNodeWithTag("server-sort").performClick()
            compose.onNodeWithTag("sort-RECENT").performClick()
            assertTrue(y(z.id)<y(a.id))
            compose.onNodeWithTag("folder-${folder.id}").performScrollTo().performClick()
            compose.onNodeWithTag("profile-${z.id}").assertDoesNotExist()
            compose.onNodeWithTag("server-search").performTextInput("OPENCODE")
            compose.onNodeWithTag("task-${z.id}-%0").assertExists()
            compose.onNodeWithTag("profile-${a.id}").assertDoesNotExist()
            compose.onNodeWithTag("profile-${c.id}").assertDoesNotExist()
            saveScreenshot("home-folder-search")
            compose.onNodeWithTag("server-search").performTextClearance()
            compose.onNodeWithTag("profile-${z.id}").assertDoesNotExist()
            compose.onNodeWithTag("server-search").performTextInput("hidden.example")
            compose.onNodeWithTag("profile-${c.id}").assertExists()
            compose.onNodeWithTag("profile-${z.id}").assertDoesNotExist()
            compose.onNodeWithTag("server-search").performTextReplacement("no-such-result")
            compose.onNodeWithText("没有匹配的服务器或缓存任务").assertExists()
            compose.onNodeWithTag("server-search").performTextClearance()
            compose.activityRule.scenario.recreate()
            assertEquals(ServerSort.RECENT,ServerOrganization(compose.activity).sort())
            assertEquals(folder.id,ServerOrganization(compose.activity).folderOf(z.id))
            compose.onNodeWithTag("profile-${z.id}").assertDoesNotExist()
            compose.onNodeWithTag("folder-${folder.id}").performClick()
            assertTrue(y(z.id)<y(a.id))
            compose.onNodeWithTag("folder-menu-${folder.id}").performClick()
            compose.onNodeWithText("重命名文件夹").performClick()
            compose.onNodeWithTag("folder-name").performTextReplacement("生产环境")
            compose.onNodeWithTag("save-folder").performClick()
            assertEquals("生产环境",organization.folders().single().name)
            saveScreenshot("home-folders-sort")
            compose.onNodeWithTag("more-${z.id}").performScrollTo().performClick()
            compose.onNodeWithText("移动到文件夹").performClick()
            compose.onNodeWithTag("move-folder-ungrouped").performClick()
            assertEquals(null,organization.folderOf(z.id))
            compose.onNodeWithTag("folder-menu-${folder.id}").performScrollTo().performClick()
            compose.onNodeWithText("删除文件夹").performClick()
            compose.onNodeWithTag("confirm-delete-folder").performClick()
            assertTrue(organization.folders().isEmpty())
            assertEquals(null,organization.folderOf(a.id))
            assertEquals(3,store.all().size)
            assertEquals(task.identity,cache.read(z)!!.tasks.single().identity)
            assertTrue(store.recent().any {it.profileId==z.id})
            assertEquals(probe,prefs.getString("probe:${z.id}",null))
            profiles.forEach {assertEquals(before[it.id],prefs.getString("credential:${it.id}",null));assertEquals("FOLDER_SECRET",store.credentials(it)!!.password)}
        } finally {
            profiles.forEach {store.delete(it.id)}
            organization.folders().forEach {organization.deleteFolder(it.id)}
            organization.sort(ServerSort.ADDED)
        }
    }

    @Test fun folderValidationAndProfileDeletionDoNotLeaveMemberships() {
        val store=ServerProfiles(compose.activity)
        val organization=ServerOrganization(compose.activity)
        val profile=ServerProfile(name="folder-data",host="folder.invalid",port=22,user="dev",path="tmux",keyAuthentication=false)
        val folder=organization.saveFolder(name="folder-data-test")
        try {
            assertTrue(runCatching {organization.saveFolder(name="   ")}.isFailure)
            assertTrue(runCatching {organization.saveFolder(name="FOLDER-DATA-TEST")}.isFailure)
            store.save(profile,SavedCredentials("local-only"))
            organization.move(profile.id,folder.id)
            assertTrue(runCatching {organization.move(profile.id,"missing")}.isFailure)
            store.delete(profile.id)
            assertEquals(null,organization.folderOf(profile.id))
            assertTrue(runCatching {organization.move(profile.id,folder.id)}.isFailure)
            assertTrue(organization.folders().any {it.id==folder.id})
        } finally {store.delete(profile.id);organization.deleteFolder(folder.id)}
    }

    @Test fun folderRefreshRespectsExternalEntryAndSavedCollapse() {
        val store=ServerProfiles(compose.activity)
        store.all().forEach { store.delete(it.id) }
        val organization=ServerOrganization(compose.activity)
        organization.folders().forEach { organization.deleteFolder(it.id) }
        val folder=organization.saveFolder(null,"休眠组")
        val first=ServerProfile(name="第一台",host="127.0.0.1",port=9,user="test",path="tmux",keyAuthentication=false)
        val second=first.copy(id="folder-second-fixture",name="第二台")
        val loose=first.copy(id="folder-loose-fixture",name="未分组测试")
        val cache=ServerCache(compose.activity)
        listOf(first,second,loose).forEach { store.save(it,SavedCredentials("test")) }
        organization.move(first.id,folder.id); organization.move(second.id,folder.id)
        organization.collapse(folder.id,true)
        fun expire() { listOf(first,second,loose).forEach { cache.markAttempt(it,System.currentTimeMillis()-31*60*1000L) } }
        fun foreground() {
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            compose.waitForIdle()
        }
        try {
            expire()
            compose.activityRule.scenario.recreate()
            compose.waitUntil(10000) { !cache.shouldRefresh(loose) }
            assertTrue(cache.shouldRefresh(first)); assertTrue(cache.shouldRefresh(second))
            compose.onNodeWithTag("profile-${first.id}").assertDoesNotExist()
            // Searching reveals cached children without changing the saved collapse or refresh policy.
            compose.onNodeWithTag("server-search").performTextInput("第一台")
            foreground()
            assertTrue(cache.shouldRefresh(first)); assertTrue(cache.shouldRefresh(second))
            compose.onNodeWithTag("refresh-folder-${folder.id}").performClick()
            compose.waitUntil(10000) { !cache.shouldRefresh(first) && !cache.shouldRefresh(second) }
            compose.onNodeWithText("清除").performClick()
            compose.onNodeWithTag("profile-${first.id}").assertDoesNotExist()
            // Manual refresh also bypasses the interval while folded.
            compose.waitUntil(10000) { runCatching { compose.onNodeWithTag("refresh-folder-${folder.id}").assertIsEnabled() }.isSuccess }
            val prefs=compose.activity.getSharedPreferences("server-profiles",0)
            val before=prefs.getString("probe:${second.id}",null)
            compose.onNodeWithTag("refresh-folder-${folder.id}").performClick()
            compose.waitUntil(10000) { prefs.getString("probe:${second.id}",null)!=before }
            compose.waitForIdle()
            expire()
            compose.onNodeWithTag("folder-${folder.id}").performClick()
            compose.waitForIdle()
            assertTrue(cache.shouldRefresh(first)) // Expanding alone is local.
            foreground()
            compose.waitUntil(10000) { !cache.shouldRefresh(first) && !cache.shouldRefresh(second) && !cache.shouldRefresh(loose) }
            assertFalse(ServerOrganization(compose.activity).collapsed(folder.id))
            saveScreenshot("home-folder-refresh")
        } finally {
            listOf(first,second,loose).forEach { store.delete(it.id) }
            organization.deleteFolder(folder.id)
        }
    }

    @Test fun discoveryIntervalPersistsAndRespectsBoundaryAndTargetChanges() {
        val profile=ServerProfile(name="throttle",host="example.invalid",port=22,user="test",path="tmux",keyAuthentication=false)
        val cache=ServerCache(compose.activity)
        val now=System.currentTimeMillis()
        try {
            assertTrue(cache.shouldRefresh(profile,now))
            cache.markAttempt(profile,now) // No successful snapshot: failures must also be throttled.
            val restored=ServerCache(compose.activity)
            assertFalse(restored.shouldRefresh(profile,now+5*60*1000L-1))
            assertTrue(restored.shouldRefresh(profile,now+5*60*1000L))
            assertTrue(restored.shouldRefresh(profile,now-1)) // Wall clock rollback must not block forever.
            assertFalse(restored.shouldRefresh(profile.copy(name="renamed"),now+1))
            assertTrue(restored.shouldRefresh(profile.copy(host="another.invalid"),now+1))
            assertTrue(restored.shouldRefresh(profile.copy(jumps=listOf(JumpHost(host="jump.invalid",port=22,user="test",keyAuthentication=false))),now+1))
        } finally { ServerProfiles(compose.activity).delete(profile.id) }
    }

    @Test fun homeCacheSettingsEditorAndTwoJumpConnectionWorkTogether() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureTmux"))
        val port=args.getString("fixturePort")!!.toInt()
        val hostKey=args.getString("fixtureHostKey")!!
        val user=args.getString("fixtureUser")!!
        val key=Base64.getDecoder().decode(args.getString("fixtureKey"))
        val encrypted=Base64.getDecoder().decode(args.getString("fixtureEncryptedKey"))
        val hop1=JumpHost(host="127.0.0.1",port=port,user=user,keyAuthentication=true)
        val hop2=JumpHost(host="127.0.0.1",port=port,user=user,keyAuthentication=true)
        val profile=ServerProfile(name="开发服务器",host="127.0.0.1",port=port,user=user,path=args.getString("fixtureTmux")!!,keyAuthentication=true,jumps=listOf(hop1,hop2))
        val offline=ServerProfile(name="离线服务器",host="127.0.0.1",port=9,user="test",path="tmux",keyAuthentication=false)
        val store=ServerProfiles(compose.activity)
        store.all().forEach { store.delete(it.id) }
        store.save(profile,SavedCredentials("",key,"",mapOf(hop1.id to SavedCredentials("",key,""),hop2.id to SavedCredentials("",encrypted,"p0-test-only"))))
        store.save(offline,SavedCredentials("fixture-password"))
        val offlineTask=RecentTask(offline.id,offline.host,9,offline.user,"tmux","fixture-pin","1:2:$0:@0:%0:3","缓存会话","缓存窗口")
        ServerCache(compose.activity).write(offline,listOf(offlineTask))
        val first=Login(profile.host,port,user,"",key)
        val second=Login(profile.host,port,user,"",encrypted,"p0-test-only",listOf(first))
        val pins=compose.activity.getSharedPreferences("host-pins",0)
        pins.edit().putString(first.trustEndpoint,hostKey).putString(second.trustEndpoint,hostKey).putString(store.login(profile).trustEndpoint,hostKey).commit()
        assertTrue(runCatching { store.credentials(profile.copy(jumps=listOf(hop2,hop1))) }.isFailure)
        try {
            compose.activityRule.scenario.recreate()
            compose.waitUntil(45000) { ServerCache(compose.activity).read(profile)?.tasks?.isNotEmpty()==true }
            compose.onNodeWithTag("ssh-${profile.id}").assertExists()
            compose.onNodeWithTag("home-title").assertExists()
            compose.onNodeWithText("缓存会话").assertExists(); compose.onNodeWithText("缓存窗口",substring=true).assertExists()
            compose.waitUntil(15000) { compose.onAllNodesWithText("显示上次缓存",substring=true).fetchSemanticsNodes().isNotEmpty() }
            val before=ServerCache(compose.activity).read(profile)!!.updatedAt
            compose.onNodeWithTag("refresh-${profile.id}").performClick()
            compose.waitUntil(45000) { (ServerCache(compose.activity).read(profile)?.updatedAt ?: 0)>before }
            compose.onNodeWithText("$user@127.0.0.1:$port",substring=true).assertDoesNotExist()
            compose.onNodeWithTag("server-updated-${profile.id}",useUnmergedTree=true).assertIsDisplayed()
            saveScreenshot("ui-server-home")
            compose.onNodeWithTag("settings").performClick()
            saveScreenshot("ui-settings")
            compose.onNodeWithTag("settings-speed").performScrollTo().performTouchInput { click(androidx.compose.ui.geometry.Offset(width*0.9f,height*0.5f)) }
            val updated=ServerCache(compose.activity).read(profile)!!.updatedAt
            compose.onNodeWithTag("settings-back").performClick()
            compose.waitForIdle()
            assertEquals(updated,ServerCache(compose.activity).read(profile)!!.updatedAt)
            compose.activityRule.scenario.recreate()
            compose.waitForIdle()
            assertEquals(updated,ServerCache(compose.activity).read(profile)!!.updatedAt)
            // Internal navigation never refreshes, even when the interval has expired.
            ServerCache(compose.activity).markAttempt(profile,System.currentTimeMillis()-5*60*1000L)
            compose.onNodeWithTag("settings").performClick()
            compose.onNodeWithTag("settings-back").performClick()
            compose.waitForIdle()
            assertEquals(updated,ServerCache(compose.activity).read(profile)!!.updatedAt)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            compose.waitUntil(45000) { ServerCache(compose.activity).read(profile)!!.updatedAt>updated }
            assertTrue(compose.activity.getSharedPreferences("terminal-settings",0).getFloat("scrollSensitivity",1f)>1f)
            compose.onNodeWithTag("more-${profile.id}").performClick()
            compose.onNodeWithText("编辑服务器").performClick()
            compose.onNodeWithText("Jump Host").assertDoesNotExist()
            saveScreenshot("ui-server-editor")
            compose.onNodeWithTag("advanced").performScrollTo().performClick()
            compose.onNodeWithTag("jump-1-host").performScrollTo().assertTextContains("127.0.0.1")
            compose.onNodeWithTag("jump-2-host").performScrollTo().assertTextContains("127.0.0.1")
            saveScreenshot("ui-jump-hosts")
            compose.onNodeWithTag("profile-name").performScrollTo().performTextReplacement("开发服务器 · 已编辑")
            compose.onNodeWithTag("save-server").performClick()
            compose.waitUntil(10000) { store.all().first { it.id==profile.id }.name.contains("已编辑") }
            assertEquals(2,store.login(store.all().first { it.id==profile.id }).jumps.size)
            compose.onNodeWithTag("ssh-${profile.id}").performScrollTo().performClick()
            val view=terminal()
            compose.waitUntil(45000) { evaluate(view,"terminal.buffer.active.getLine(0).translateToString(true)").contains("MTMUX_SSH_WELCOME") }
            draftNode().performTextInput("printf 'JUMP_UI_OK\\n'")
            sendEditor()
            compose.waitUntil(15000) { evaluate(view,"Array.from({length:terminal.buffer.active.length},(_,i)=>terminal.buffer.active.getLine(i).translateToString(true)).join('\\n')").contains("JUMP_UI_OK") }
            val beforeHome=ServerCache(compose.activity).read(profile)!!.updatedAt
            // A recent automatic probe must not suppress the explicit terminal-return refresh.
            ServerCache(compose.activity).markAttempt(profile)
            ServerCache(compose.activity).markAttempt(offline)
            val probePrefs=compose.activity.getSharedPreferences("server-profiles",0)
            val offlineProbe=probePrefs.getString("probe:${offline.id}",null)
            compose.onNodeWithTag("terminal-home").performClick()
            compose.waitUntil(30000) { (ServerCache(compose.activity).read(profile)?.updatedAt ?: 0L) > beforeHome }
            assertFalse(ServerCache(compose.activity).shouldRefresh(profile))
            assertEquals(offlineProbe,probePrefs.getString("probe:${offline.id}",null))
            compose.onNodeWithTag("task-${profile.id}-%0").performScrollTo().performClick()
            compose.waitUntil(45000) { evaluate(view,"connected")=="true" }
            openTools()
            compose.onNodeWithTag("reply-target").assertTextEquals("回复目标 %0")
            compose.onNodeWithText("关闭").performClick()
            val organization=ServerOrganization(compose.activity)
            val folded=organization.saveFolder(name="返回刷新-${profile.id}")
            try {
                organization.move(profile.id,folded.id)
                organization.collapse(folded.id,true)
                ServerCache(compose.activity).markAttempt(profile,System.currentTimeMillis()-5*60*1000L)
                val foldedProbe=probePrefs.getString("probe:${profile.id}",null)
                compose.onNodeWithTag("terminal-home").performClick()
                compose.onNodeWithTag("folder-${folded.id}").assertExists()
                compose.waitForIdle()
                assertEquals(foldedProbe,probePrefs.getString("probe:${profile.id}",null))
            } finally { organization.deleteFolder(folded.id) }
        } finally {
            // Route edits invalidate target caches; shared hop trust survives until its last profile is removed.
            val saved = store.all().first { it.id == profile.id }
            val secrets = store.credentials(saved)!!
            val shared = saved.copy(id="shared-route-fixture", name="共享跳板")
            store.save(shared,secrets)
            store.delete(profile.id)
            assertEquals(hostKey,pins.getString(saved.trustEndpoint(),null))
            ServerCache(compose.activity).write(shared,emptyList())
            store.save(shared.copy(jumps=shared.jumps.reversed()),secrets)
            assertEquals(null,ServerCache(compose.activity).read(shared))
            store.delete(shared.id);store.delete(offline.id)
            assertEquals(null,ServerCache(compose.activity).read(offline))
            assertEquals(null,pins.getString(first.trustEndpoint,null))
            compose.activity.getSharedPreferences("terminal-settings",0).edit().putFloat("scrollSensitivity",1f).commit()
        }
    }

    @Test fun profilesRestoreEncryptedPasswordAndCanBeDeleted() {
        compose.runOnUiThread { compose.activity.getSharedPreferences("server-profiles",0).edit().clear().commit() }
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("add-server").performClick()
        compose.onNodeWithTag("profile-name").performTextInput("测试服务器")
        compose.onNodeWithTag("server-host").performTextInput("127.0.0.1")
        compose.onNodeWithTag("server-port").performTextReplacement("9")
        compose.onNodeWithTag("server-user").performTextInput("tester")
        compose.onNodeWithText("密码",useUnmergedTree=true).performScrollTo().performClick()
        compose.onNodeWithTag("server-secret").performScrollTo().performTextInput("NEVER_PERSIST_SECRET")
        compose.onNodeWithTag("save-server").performClick()
        val store=ServerProfiles(compose.activity)
        compose.waitUntil(30000) { compose.onAllNodesWithTag("save-server-anyway").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(store.all().isEmpty())
        compose.onNodeWithTag("save-server-anyway").performClick()
        compose.waitUntil(10000) { store.all().size==1 }
        val profile=store.all().single()
        assertFalse(compose.activity.getSharedPreferences("server-profiles",0).all.values.joinToString().contains("NEVER_PERSIST_SECRET"))
        compose.onNodeWithTag("profile-${profile.id}").assertExists()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("more-${profile.id}").performClick()
        compose.onNodeWithText("编辑服务器").performClick()
        compose.onNodeWithTag("profile-name").assertTextContains("测试服务器")
        compose.onNodeWithTag("server-host").assertTextContains("127.0.0.1")
        assertEquals("NEVER_PERSIST_SECRET",store.credentials(profile)!!.password)
        compose.onNodeWithTag("cancel-edit").performClick()
        compose.onNodeWithTag("more-${profile.id}").performClick()
        compose.onNodeWithText("删除服务器").performClick()
        compose.onNodeWithText("删除").performClick()
        assertTrue(store.all().isEmpty())
    }

    @Test fun tmuxNamesAndHistoryIncludeOutputBeforeAttach() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use scripts/test_ssh.py --android", args.containsKey("fixtureTmux"))
        val port = args.getString("fixturePort")!!.toInt()
        showTerminalForFixture()
        val view = terminal()
        compose.waitUntil(30000) { evaluate(view, "typeof window.receive") == "\"function\"" }
        fun connect(session: String?, discover: Boolean) {
            compose.runOnUiThread {
                compose.activity.getSharedPreferences("host-pins", 0).edit()
                    .putString("[127.0.0.1]:$port", args.getString("fixtureHostKey")).commit()
                val login = Login("127.0.0.1", port, args.getString("fixtureUser")!!, "",
                    Base64.getDecoder().decode(args.getString("fixtureKey")))
                val method = MainActivity::class.java.getDeclaredMethod("connect", Login::class.java,
                    String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
                method.isAccessible = true
                method.invoke(compose.activity, login, args.getString("fixtureTmux"), session, discover)
            }
        }
        connect(null, true)
        compose.waitUntil(30000) { compose.onAllNodesWithText("发现 1 个 pane，可按名称选择会话").fetchSemanticsNodes().isNotEmpty() }
        connect("$0", false)
        compose.waitUntil(30000) { evaluate(view,"connected")=="true" }
        compose.onNodeWithText("历史快照").assertDoesNotExist()
        compose.onNodeWithText("退出 tmux 滚动").assertDoesNotExist()
        compose.onNodeWithTag("terminal-title").assertExists()
        saveScreenshot("terminal-named-tmux")
        disconnectFixture()
    }

    @Test fun wideTablePreviewRecoversWrappedHistoryAndScrollsHorizontally() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use scripts/test_ssh.py --android", args.containsKey("fixtureTmux"))
        val path = requireNotNull(args.getString("fixtureTmux"))
        val port = requireNotNull(args.getString("fixturePort")).toInt()
        val login = Login("127.0.0.1", port, requireNotNull(args.getString("fixtureUser")), "",
            Base64.getDecoder().decode(requireNotNull(args.getString("fixtureKey"))))
        val controller = dev.mtmux.core.SshClient(object : dev.mtmux.core.PinStore {
            override fun get(endpoint: String) = args.getString("fixtureHostKey")
        })
        val quote = dev.mtmux.core.Tmux::quote
        val tmux = quote(path) + " -u"
        val widths = listOf(16, 38, 36)
        fun border(left: String, join: String, right: String) =
            widths.joinToString(join, left, right) { "─".repeat(it + 2) }
        fun row(vararg cells: Pair<String, Int>) = cells.zip(widths).joinToString("│", "│", "│") { (cell, width) ->
            " " + cell.first + " ".repeat(width + 1 - cell.second)
        }
        val lines = listOf(
            border("┌", "┬", "┐"),
            row("来源" to 4, "收录" to 4, "不收" to 4),
            border("├", "┼", "┤"),
            row("USPTO-30K" to 9, "普通分子" to 8, "RIGHT-MOST" to 10),
            row("文档" to 4, "wide-table.md" to 13, " " to 1),
            border("└", "┴", "┘")
        )
        controller.connect(login)
        var tableSession: String? = null
        try {
            fun remote(command: String): String {
                val result = controller.exec(command)
                assertEquals(result.error, 0, result.status)
                return result.output.trim()
            }
            val drawing = lines.joinToString("\n", prefix = "Report\n", postfix = "\n" + "\n".repeat(24)) { "  $it" }
            val print = "printf '%s' " + quote(drawing) + "; exec sleep 120"
            val folder = quote(path.substringBeforeLast('/'))
            remote("printf '# Table link\\n' > $folder/wide-table.md")
            val (session, pane) = remote("$tmux new-session -d -P -F '#{session_id} #{pane_id}' -s wide-table -x 110 -y 24 -c $folder " +
                quote(print)).split(' ')
            tableSession = session
            val paneTarget = quote(pane)
            remote("$tmux resize-window -t $paneTarget -x 110 -y 24")
            compose.waitUntil(10000) { remote("$tmux capture-pane -p -J -S - -t $paneTarget").contains("RIGHT-MOST") }
            showTerminalForFixture()
            val view = terminal()
            compose.waitUntil(30000) { evaluate(view, "typeof window.receive") == "\"function\"" }
            compose.runOnUiThread {
                compose.activity.getSharedPreferences("host-pins", 0).edit()
                    .putString("[127.0.0.1]:$port", args.getString("fixtureHostKey")).commit()
                MainActivity::class.java.getDeclaredMethod("connect", Login::class.java, String::class.java,
                    String::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                    .invoke(compose.activity, login, path, session, false)
            }
            compose.waitUntil(30000) { evaluate(view, "connected") == "true" }
            val columns = evaluate(view, "terminal.cols").toInt()
            assertTrue("Fixture requires a viewport narrower than the table", columns in 24..55)
            remote("$tmux set-window-option -t $paneTarget window-size latest")
            compose.waitUntil(10000) { remote("$tmux display-message -p -t $paneTarget '#{pane_width}'") == columns.toString() }
            remote("$tmux copy-mode -t $paneTarget && $tmux send-keys -t $paneTarget -X history-top")
            fun positionScript(marker: String, excluded: String = "") = """
                (() => {
                  const buffer = terminal.buffer.active;
                  const marker = ${org.json.JSONObject.quote(marker)};
                  const excluded = ${org.json.JSONObject.quote(excluded)};
                  for (let row = 1; row < terminal.rows; row++) {
                    const line = buffer.getLine(buffer.viewportY + row);
                    if (!line || (excluded && line.translateToString(true).includes(excluded))) continue;
                    let column = 0;
                    while (column < terminal.cols && !line.translateToString(false, column).startsWith(marker)) column++;
                    if (column === terminal.cols) continue;
                    const bounds = document.querySelector('.xterm-screen').getBoundingClientRect();
                    return { x: (bounds.left + (column + 1.5) * bounds.width / terminal.cols) * devicePixelRatio,
                      y: (bounds.top + (row + 0.5) * bounds.height / terminal.rows) * devicePixelRatio };
                  }
                  return null;
                })()
            """.trimIndent()
            try {
                compose.waitUntil(15000) { evaluate(view, positionScript("RIGHT-MOST", "USPTO-30K")) != "null" }
            } catch (failure: ComposeTimeoutException) {
                throw AssertionError("Wrapped border missing on screen. columns=$columns, screen=" +
                    evaluate(view, "terminalSnapshot().text"), failure)
            }
            val before = remote("$tmux display-message -p -t $paneTarget '#{pane_width}:#{pane_mode}:#{scroll_position}'")
            fun tap(position: org.json.JSONObject) {
                compose.onNodeWithTag("terminal-webview").performTouchInput {
                    click(androidx.compose.ui.geometry.Offset(position.getDouble("x").toFloat(), position.getDouble("y").toFloat()))
                }
            }
            val linkPosition = org.json.JSONObject(evaluate(view, positionScript("wide-table.md")))
            val linkHit = "fileLinks.hit(${linkPosition.getDouble("x")} / devicePixelRatio," +
                " ${linkPosition.getDouble("y")} / devicePixelRatio)?.uri"
            compose.waitUntil(5000) { evaluate(view, linkHit) == "\"wide-table.md\"" }
            tap(linkPosition)
            try {
                compose.waitUntil(15000) { compose.onAllNodesWithTag("preview-webview").fetchSemanticsNodes().isNotEmpty() }
            } catch (failure: ComposeTimeoutException) {
                val dialog = compose.onAllNodesWithTag("file-preview").fetchSemanticsNodes().isNotEmpty()
                val cwd = remote("$tmux display-message -p -t $paneTarget '#{pane_current_path}'")
                throw AssertionError("Markdown preview did not load. dialog=$dialog, cwd=$cwd, hit=" +
                    evaluate(view, linkHit), failure)
            }
            compose.onNodeWithTag("wide-table-content").assertDoesNotExist()
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.common_close)).performClick()
            val position = org.json.JSONObject(evaluate(view, positionScript("RIGHT-MOST", "USPTO-30K")))
            tap(position)
            var preview: WebView? = null
            try {
                compose.waitUntil(15000) {
                    compose.runOnUiThread { preview = appWindows().firstNotNullOfOrNull { root -> root.findViewWithTag("wide-table-webview") } }
                    preview != null
                }
            } catch (failure: ComposeTimeoutException) {
                val rows = evaluate(view, "Array.from({length:terminal.rows},(_,i)=>terminal.buffer.active.getLine(terminal.buffer.active.viewportY+i)?.translateToString(true))")
                val info = remote("$tmux display-message -p -t $paneTarget '#{pane_width}:#{pane_height}:#{pane_mode}:#{scroll_position}'")
                throw AssertionError("Wide table did not open. Client rows=$rows, pane=$info, tap=$position", failure)
            }
            val content = requireNotNull(preview)
            compose.waitUntil(15000) {
                evaluate(content, "document.getElementById('viewport')?.dataset.ready === 'true' && " +
                    "document.getElementById('grid').textContent.includes('RIGHT-MOST')") == "true"
            }
            compose.runOnUiThread {
                assertFalse(ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true)
            }
            saveScreenshot("wide-table-left")
            compose.onNodeWithTag("wide-table-content").performTouchInput { swipeLeft() }
            compose.waitUntil(10000) { evaluate(content, "document.getElementById('viewport').scrollLeft > 0") == "true" }
            saveScreenshot("wide-table-right")
            compose.onNodeWithTag("close-wide-table").performClick()
            assertEquals(before, remote("$tmux display-message -p -t $paneTarget '#{pane_width}:#{pane_mode}:#{scroll_position}'"))
        } finally {
            try {
                disconnectFixture()
            } finally {
                controller.use { connection ->
                    tableSession?.let { connection.exec("$tmux kill-session -t ${quote(it)}") }
                }
            }
        }
    }

    @Test fun codexStyleFilePathsOpenRemotePreviewsWithoutFocusingTheIme() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue("Use scripts/test_ssh.py --android",args.containsKey("fixtureTmux"))
        val port=args.getString("fixturePort")!!.toInt()
        val path=args.getString("fixtureTmux")!!
        val login=Login("127.0.0.1",port,args.getString("fixtureUser")!!,"",Base64.getDecoder().decode(args.getString("fixtureKey")))
        val controller=dev.mtmux.core.SshClient(object:dev.mtmux.core.PinStore {
            override fun get(endpoint:String)=args.getString("fixtureHostKey")
        })
        controller.connect(login)
        val folder=controller.exec("mktemp -d /tmp/mtmux-link-taps-XXXXXX").output.trim()
        val quote=dev.mtmux.core.Tmux::quote
        val tmux=quote(path)+" -u"
        try {
            assertEquals(0,controller.exec("mkdir -p "+quote("$folder/docs/design")+" "+quote("$folder/assets")).status)
            assertEquals(0,controller.exec("cat > "+quote("$folder/docs/design/code-review.md"),"# Clicked from terminal\n".toByteArray()).status)
            val bitmap=Bitmap.createBitmap(8,8,Bitmap.Config.ARGB_8888).apply {eraseColor(Color.GREEN)}
            val image=java.io.ByteArrayOutputStream().also {bitmap.compress(Bitmap.CompressFormat.PNG,100,it);bitmap.recycle()}.toByteArray()
            assertEquals(0,controller.exec("cat > "+quote("$folder/assets/image.png"),image).status)
            val output="\u001b[2J\u001b[H\u001b[4;32m  docs/design/code-review.md\u001b[0m\r\n  assets/image.png\r\n"
            val frame=quote("$folder/frame")
            val command="printf '%s' "+quote(output)+"; while sleep 0.1; do if [ -f $frame ]; then cat -- $frame; rm -f -- $frame; fi; done"
            assertEquals(0,controller.exec("$tmux respawn-pane -k -t '%0' -c "+quote(folder)+" "+quote(command)).status)
            showTerminalForFixture()
            val view=terminal()
            compose.waitUntil(30000) {evaluate(view,"typeof window.receive")=="\"function\""}
            compose.runOnUiThread {
                compose.activity.getSharedPreferences("host-pins",0).edit().putString("[127.0.0.1]:$port",args.getString("fixtureHostKey")).commit()
                MainActivity::class.java.getDeclaredMethod("connect",Login::class.java,String::class.java,String::class.java,Boolean::class.javaPrimitiveType)
                    .apply {isAccessible=true}.invoke(compose.activity,login,path,"$0",false)
            }
            fun failure():Throwable? {
                var result:Throwable?=null
                compose.runOnUiThread {
                    val state=MainActivity::class.java.getDeclaredField("connectFailure\$delegate").apply {isAccessible=true}.get(compose.activity)
                    result=(state as androidx.compose.runtime.State<*>).value as? Throwable
                }
                return result
            }
            try {compose.waitUntil(30000) {failure()?.let {throw AssertionError("Link fixture connection: "+diagnosticReason(it),it)}
                evaluate(view,"connected")=="true" && evaluate(view,"terminalSnapshot().text").contains("code-review.md")}}
            catch(error:Throwable) {
                throw AssertionError("Link fixture did not attach: failure="+failure()?.let {diagnosticReason(it)}+" connected="+evaluate(view,"connected")+" screen="+evaluate(view,"terminalSnapshot().text")+
                    " pane="+controller.exec("$tmux capture-pane -p -t '%0'").output,error)
            }
            hideKeyboard()
            fun clickText(text:String) {
                val literal=org.json.JSONObject.quote(text)
                val position=org.json.JSONObject(org.json.JSONTokener(evaluate(view,"JSON.stringify((()=>{const b=terminal.buffer.active;for(let y=b.viewportY;y<b.viewportY+terminal.rows;y++){const line=b.getLine(y);for(let x=0;x<terminal.cols;x++){if(line.translateToString(false,x).startsWith($literal)){const r=screen.getBoundingClientRect();return {x:r.x+(x+2.5)*r.width/terminal.cols,y:r.y+(y-b.viewportY+.5)*r.height/terminal.rows,scale:devicePixelRatio};}}}})())")).nextValue().toString())
                compose.onNodeWithTag("terminal-webview").performTouchInput {click(androidx.compose.ui.geometry.Offset(
                    (position.getDouble("x")*position.getDouble("scale")).toFloat(),(position.getDouble("y")*position.getDouble("scale")).toFloat()))}
            }
            clickText("docs/design/code-review.md")
            compose.waitUntil(20000) {compose.onAllNodesWithTag("preview-webview").fetchSemanticsNodes().isNotEmpty()}
            compose.runOnUiThread {assertFalse("File tap must not show the keyboard",ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime())==true)}
            saveScreenshot("terminal-file-tap-markdown")
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.common_close)).performClick()
            clickText("assets/image.png")
            compose.waitUntil(20000) {compose.onAllNodesWithTag("preview-image").fetchSemanticsNodes().isNotEmpty()}
            compose.runOnUiThread {assertFalse("Image tap must not show the keyboard",ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime())==true)}
            saveScreenshot("terminal-file-tap-image")
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.common_close)).performClick()
            // Keep the pane process/identity, but paint an indented hard wrap like a TUI.
            val cols=evaluate(view,"terminal.cols").toInt()
            val first="  docs/".padEnd(cols-2,'x')
            val relative=first.trimStart()+"/code-review.md"
            assertEquals(0,controller.exec("mkdir -p "+quote("$folder/"+first.trimStart())).status)
            assertEquals(0,controller.exec("cat > "+quote("$folder/$relative"),"# Wrapped file click\n".toByteArray()).status)
            val nextFrame=quote("$folder/frame.next")
            assertEquals(0,controller.exec("cat > $nextFrame && mv -- $nextFrame $frame",("\u001b[2J\u001b[H"+first+"\r\n  /code-review.md").toByteArray()).status)
            try {compose.waitUntil(10000) {evaluate(view,"terminalSnapshot().text").contains(first.trimStart())}}
            catch(error:Throwable) {
                throw AssertionError("Wrapped frame missing: cols=$cols snapshot="+evaluate(view,"terminalSnapshot().text")+
                    " pane="+controller.exec("$tmux capture-pane -p -t '%0'").output+
                    " size="+controller.exec("$tmux display-message -p -t '%0' '#{pane_width}:#{pane_height}:#{pane_dead}'").output+
                    " frame="+controller.exec("test -f $frame && cat $frame").output,error)
            }
            val painted=CountDownLatch(1)
            compose.runOnUiThread {view.postVisualStateCallback(1,object:WebView.VisualStateCallback() {
                override fun onComplete(requestId:Long) {painted.countDown()}
            })}
            assertTrue("Updated terminal frame did not paint",painted.await(10,TimeUnit.SECONDS))
            clickText("/code-review.md")
            compose.waitUntil(20000) {compose.onAllNodesWithTag("preview-webview").fetchSemanticsNodes().isNotEmpty()}
            compose.runOnUiThread {assertFalse(ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime())==true)}
            saveScreenshot("terminal-file-tap-wrapped")
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.common_close)).performClick()
            val report="2nd/tackle-1/batch/reports/index.html"
            assertEquals(0,controller.exec("mkdir -p "+quote("$folder/2nd/tackle-1/batch/reports")).status)
            assertEquals(0,controller.exec("cat > "+quote("$folder/$report"),"<title>Report from terminal</title><h1>Report from terminal</h1>".toByteArray()).status)
            val reportOutput="\u001b[2J\u001b[Hbatch)，可以查看处理报告 (2nd/tackle-1/\r\nbatch/reports/index.html)。"
            assertEquals(0,controller.exec("cat > $nextFrame && mv -- $nextFrame $frame",reportOutput.toByteArray()).status)
            compose.waitUntil(10000) {evaluate(view,"terminalSnapshot().text").contains("处理报告")}
            val reportPainted=CountDownLatch(1)
            compose.runOnUiThread {view.postVisualStateCallback(2,object:WebView.VisualStateCallback() {
                override fun onComplete(requestId:Long) {reportPainted.countDown()}
            })}
            assertTrue(reportPainted.await(10,TimeUnit.SECONDS))
            clickText("batch/reports/index.html")
            compose.waitUntil(20000) {compose.onAllNodesWithTag("preview-webview").fetchSemanticsNodes().isNotEmpty()}
            compose.runOnUiThread {assertFalse(ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime())==true)}
            saveScreenshot("terminal-file-tap-html-report")
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.common_close)).performClick()
            disconnectFixture()
        } finally {controller.exec("rm -rf -- "+quote(folder));controller.close()}
    }

    private fun connectFixtureShell(args: android.os.Bundle): TerminalView {
        val port = args.getString("fixturePort")!!.toInt()
        showTerminalForFixture()
        val view = terminal()
        compose.waitUntil(30000) { evaluate(view, "typeof window.receive") == "\"function\"" }
        compose.runOnUiThread {
            compose.activity.getSharedPreferences("host-pins", 0).edit()
                .putString("[127.0.0.1]:$port", args.getString("fixtureHostKey")).commit()
            val login = Login("127.0.0.1", port, args.getString("fixtureUser")!!, "",
                Base64.getDecoder().decode(args.getString("fixtureKey")))
            val method = MainActivity::class.java.getDeclaredMethod("connect", Login::class.java,
                String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
            method.isAccessible = true
            method.invoke(compose.activity, login, "tmux", null, false)
        }
        compose.waitUntil(30000) { evaluate(view,"connected") == "true" }
        return view
    }

    @Test fun terminalConsoleErrorKeepsSshAndOutputWorking() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixturePort"))
        val view = connectFixtureShell(args)
        val token = evaluate(view, "connectionToken")
        evaluate(view, "console.error('mtmux-console-test-payload')")
        assertEquals(token, evaluate(view, "connectionToken"))
        draftNode().performTextInput("printf '%s%s\\n' 'MTMUX_RENDER' '_ALIVE'")
        sendEditor()
        compose.waitUntil(15000) { evaluate(view, "terminalSnapshot().text").contains("MTMUX_RENDER_ALIVE") }
        assertEquals(token, evaluate(view, "connectionToken"))
        compose.onNodeWithTag("terminal-page-error").assertDoesNotExist()
        val diagnostics = DebugLog.snapshot().toString(Charsets.UTF_8)
        assertTrue(diagnostics.contains("WEB_SCRIPT_FAILED"))
        assertFalse(diagnostics.contains("mtmux-console-test-payload"))
        disconnectFixture()
    }

    @Test fun terminalRendererExitAllowsReloadInsideApp() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixturePort"))
        val store = ServerProfiles(compose.activity)
        val profile = ServerProfile(name = "Renderer recovery", host = "127.0.0.1",
            port = args.getString("fixturePort")!!.toInt(), user = args.getString("fixtureUser")!!,
            path = args.getString("fixtureTmux")!!, keyAuthentication = true)
        store.save(profile, SavedCredentials("", Base64.getDecoder().decode(args.getString("fixtureKey")), ""))
        ServerCache(compose.activity).markAttempt(profile)
        compose.activity.getSharedPreferences("host-pins", 0).edit()
            .putString(profile.trustEndpoint(), args.getString("fixtureHostKey")).commit()
        try {
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("ssh-${profile.id}").performClick()
            compose.waitUntil(15000) { compose.onAllNodesWithTag("terminal-webview").fetchSemanticsNodes().isNotEmpty() }
            val original = terminal()
            compose.waitUntil(30000) { evaluate(original, "typeof connected !== 'undefined' && connected") == "true" }
            val token = evaluate(original, "connectionToken")
            // Android's diagnostic URL crashes the real WebView renderer.
            compose.runOnUiThread { original.loadUrl("chrome://crash") }
            compose.waitUntil(15000) {
                compose.onAllNodesWithTag("terminal-page-error").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("terminal-page-error").assertTextEquals("终端渲染进程已退出")
            compose.onNodeWithTag("terminal-webview").assertDoesNotExist()
            compose.onNodeWithTag("reload-terminal").performClick()
            compose.onNodeWithTag("terminal-page-error").assertDoesNotExist()
            compose.waitUntil(15000) { compose.onAllNodesWithTag("terminal-webview").fetchSemanticsNodes().isNotEmpty() }
            val replacement = terminal()
            assertNotSame(original, replacement)
            compose.waitUntil(30000) { evaluate(replacement, "typeof connected !== 'undefined' && connected") == "true" }
            assertNotEquals(token, evaluate(replacement, "connectionToken"))
            draftNode().performTextInput("printf '%s%s\\n' 'MTMUX_RELOADED' '_ALIVE'")
            sendEditor()
            compose.waitUntil(15000) { evaluate(replacement, "terminalSnapshot().text").contains("MTMUX_RELOADED_ALIVE") }
            assertTrue(DebugLog.snapshot().toString(Charsets.UTF_8).contains("WEB_RENDERER_GONE a=1"))
        } finally {
            disconnectFixture()
            store.delete(profile.id)
        }
    }

    @Test fun remoteDisconnectPreservesOutputAndMarksItAsHistory() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixturePort"))
        val view = connectFixtureShell(args)
        // Kill the per-session sshd process: the connection drops without an exit status.
        draftNode().performTextInput("printf 'REMOTE_DONE\\n'; kill -9 \$PPID")
        sendEditor()
        compose.waitUntil(30000) { compose.onAllNodesWithTag("disconnected-history").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(evaluate(view, "Array.from({length:terminal.buffer.active.length},(_,i)=>terminal.buffer.active.getLine(i).translateToString(true)).join('\\n')").contains("REMOTE_DONE"))
        // Inserting closes the editor; reopen it with a new draft: nothing may be sent to the dropped connection.
        draftNode().performTextInput("AFTER_DROP")
        compose.onNodeWithTag("insert-terminal").assertIsNotEnabled()
        compose.onNodeWithTag("add-server").assertDoesNotExist() // stays on the terminal
        saveScreenshot("remote-disconnect-retained")
    }

    @Test fun remoteExitReturnsToServerList() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixturePort"))
        connectFixtureShell(args)
        draftNode().performTextInput("exit")
        sendEditor()
        compose.waitUntil(30000) { compose.onAllNodesWithTag("add-server").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("home-title").assertIsDisplayed()
        val field = MainActivity::class.java.getDeclaredField("wireToken\$delegate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        assertEquals("", (field.get(compose.activity) as androidx.compose.runtime.MutableState<String>).value)
        assertTrue(DebugLog.snapshot().toString(Charsets.UTF_8).contains("REMOTE_EXIT"))
        saveScreenshot("remote-exit-home")
    }

    @Test fun editorChoosesFolderAndCopiesSavedServerAsJumpHosts() {
        val store=ServerProfiles(compose.activity); store.all().forEach { store.delete(it.id) }
        val organization=ServerOrganization(compose.activity); organization.folders().forEach { organization.deleteFolder(it.id) }
        val folder=organization.saveFolder(null,"工作")
        // A saved server that itself goes through one jump host: both hops must be copied, in order.
        val innerJump=JumpHost(host="198.51.100.1",port=2201,user="bastion",keyAuthentication=false)
        val saved=ServerProfile(name="已存跳板",host="198.51.100.2",port=2202,user="relay",path="tmux",keyAuthentication=false,jumps=listOf(innerJump))
        store.save(saved,SavedCredentials("relay-secret",jumps=mapOf(innerJump.id to SavedCredentials("bastion-secret"))))
        try {
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("add-server").performClick()
            compose.onNodeWithTag("profile-name").performTextInput("新服务器")
            compose.onNodeWithTag("server-host").performTextInput("203.0.113.9")
            compose.onNodeWithTag("server-user").performTextInput("target")
            compose.onNodeWithText("密码",useUnmergedTree=true).performScrollTo().performClick()
            compose.onNodeWithTag("server-secret").performScrollTo().performTextInput("target-secret")
            compose.onNodeWithTag("advanced").performScrollTo().performClick()
            compose.onNodeWithTag("editor-folder").performScrollTo().assertTextContains("未分组",substring=true).performClick()
            compose.onNodeWithTag("editor-folder-${folder.id}").performClick()
            compose.onNodeWithTag("editor-folder").assertTextContains("工作",substring=true)
            // The dropdown owns a separate window. Finish dismissing it and the IME before
            // scrolling/tapping the switch, so its physical click uses settled coordinates.
            compose.waitUntil(10000){compose.onAllNodesWithTag("editor-folder-${folder.id}").fetchSemanticsNodes().isEmpty()}
            // Release the password field too: a pending IME/bring-into-view request can
            // otherwise restore its viewport after performScrollTo and hide the switch.
            compose.runOnUiThread { appWindows().forEach { it.findFocus()?.clearFocus() } }
            hideKeyboard()
            try {
                compose.onNodeWithTag("jump-enabled").performScrollTo().assertIsDisplayed().assertIsOff().performClick().assertIsOn()
                compose.waitUntil(10000){compose.onAllNodesWithTag("jump-from-saved").fetchSemanticsNodes().isNotEmpty()}
            } catch(error:Throwable) {
                println("JUMP_IMPORT_FAILURE\n"+compose.onRoot(useUnmergedTree=true).printToString())
                saveScreenshot("failure-editor-jump-switch")
                throw error
            }
            compose.onNodeWithTag("jump-from-saved").performScrollTo().performClick()
            compose.onNodeWithTag("jump-pick-${saved.id}").assertTextContains("已存跳板",substring=true).performClick()
            // Blank hop from the switch is replaced; imported hops are collapsed summaries.
            compose.onNodeWithText("relay@198.51.100.2:2202").performScrollTo().assertIsDisplayed()
            saveScreenshot("editor-folder-saved-jumps")
            compose.onNodeWithTag("save-server").performClick()
            compose.waitUntil(30000) { compose.onAllNodesWithTag("save-server-anyway").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(store.all().none { it.name=="新服务器" })
            compose.onNodeWithTag("save-server-anyway").performClick()
            compose.waitUntil(10000) { store.all().any { it.name=="新服务器" } }
            val created=store.all().single { it.name=="新服务器" }
            assertEquals(folder.id,organization.folderOf(created.id))
            assertEquals(listOf("bastion@198.51.100.1:2201","relay@198.51.100.2:2202"),created.jumps.map { "${it.user}@${it.host}:${it.port}" })
            assertTrue(created.jumps.none { it.id==innerJump.id }) // copies, not shared hop IDs
            val secrets=store.credentials(created)!!
            assertEquals("target-secret",secrets.password)
            assertEquals(listOf("bastion-secret","relay-secret"),created.jumps.map { secrets.jumps[it.id]!!.password })
            compose.onNodeWithTag("profile-${created.id}").assertExists() // listed under the folder
            // Editing can move it back to ungrouped without touching credentials.
            compose.onNodeWithTag("more-${created.id}").performClick()
            compose.onNodeWithText("编辑服务器").performClick()
            compose.onNodeWithTag("advanced").performScrollTo().performClick()
            compose.onNodeWithTag("editor-folder").performScrollTo().performClick()
            compose.onNodeWithTag("editor-folder-ungrouped").performClick()
            compose.onNodeWithTag("save-server").performClick()
            compose.waitForIdle()
            assertNull(organization.folderOf(created.id))
            assertEquals("target-secret",store.credentials(created)!!.password)
        } finally {
            store.all().forEach { store.delete(it.id) }
            organization.deleteFolder(folder.id)
        }
    }

    @Test fun encryptedPrivateKeysRestoreAndConnectWithOneClick() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureEncryptedKey"))
        val port = args.getString("fixturePort")!!.toInt()
        for (encrypted in listOf(false, true)) {
            val key = Base64.getDecoder().decode(args.getString(if (encrypted) "fixtureEncryptedKey" else "fixtureKey"))
            val profile = ServerProfile(name = "一键连接", host = "127.0.0.1", port = port,
                user = args.getString("fixtureUser")!!, path = "tmux", keyAuthentication = true)
            compose.runOnUiThread {
                val store = ServerProfiles(compose.activity)
                store.all().forEach { store.delete(it.id) }
                store.save(profile, SavedCredentials(privateKey = key, passphrase = if (encrypted) "p0-test-only" else ""))
                val raw = compose.activity.getSharedPreferences("server-profiles", 0).all.values.joinToString()
                assertFalse(raw.contains("OPENSSH PRIVATE KEY"))
                assertFalse(raw.contains(Base64.getEncoder().encodeToString(key)))
                assertFalse(raw.contains("p0-test-only"))
                compose.activity.getSharedPreferences("host-pins", 0).edit()
                    .putString("[127.0.0.1]:$port", args.getString("fixtureHostKey")).commit()
            }
            compose.activityRule.scenario.recreate()
            val view = terminal()
            compose.waitUntil(30000) { evaluate(view, "typeof window.receive") == "\"function\"" }
            compose.onNodeWithTag("ssh-${profile.id}").performScrollTo().performClick()
            try {compose.waitUntil(30000) { evaluate(view,"connected") == "true" }}
            catch(error:Throwable) {
                println("KEY_RESTORE_CONNECT_FAILURE encrypted=$encrypted\n"+compose.onRoot(useUnmergedTree=true).printToString())
                println("KEY_RESTORE_DIAGNOSTICS\n"+DebugLog.snapshot().toString(Charsets.UTF_8))
                throw error
            }
            try {compose.waitUntil(30000) {evaluate(view,"terminalSnapshot().text").contains("MTMUX_SSH_WELCOME")}}
            catch(error:Throwable) {
                throw AssertionError("Fixture welcome missing after key restore (encrypted=$encrypted): "+evaluate(view,"terminalSnapshot().text"),error)
            }
            println("KEY_RESTORE_RENDER encrypted=$encrypted row0HasWelcome="+
                evaluate(view,"terminal.buffer.active.getLine(0).translateToString(true)").contains("MTMUX_SSH_WELCOME"))
            disconnectFixture()
            compose.runOnUiThread {
                val store = ServerProfiles(compose.activity)
                store.delete(profile.id)
                assertNull(store.credentials(profile))
                assertFalse(compose.activity.getSharedPreferences("server-profiles", 0).contains("credential:${profile.id}"))
            }
        }
    }

    @Test fun credentialCipherRejectsTamperingAndWrongServer() {
        compose.runOnUiThread {
            val profile = ServerProfile(name = "密文测试", host = "one", port = 22, user = "u", path = "tmux", keyAuthentication = false)
            val store = ServerProfiles(compose.activity)
            store.save(profile, SavedCredentials("secret-roundtrip"))
            val preferences = compose.activity.getSharedPreferences("server-profiles", 0)
            val first = preferences.getString("credential:${profile.id}", null)!!
            store.save(profile, SavedCredentials("secret-roundtrip"))
            assertNotEquals(first, preferences.getString("credential:${profile.id}", null))
            assertTrue(runCatching { store.credentials(profile.copy(host = "different")) }.isFailure)
            val record = org.json.JSONObject(preferences.getString("credential:${profile.id}", null)!!)
            val bytes = Base64.getDecoder().decode(record.getString("data"))
            bytes[0] = (bytes[0].toInt() xor 1).toByte()
            record.put("data", Base64.getEncoder().encodeToString(bytes))
            preferences.edit().putString("credential:${profile.id}", record.toString()).commit()
            assertTrue(runCatching { store.credentials(profile) }.isFailure)
            store.delete(profile.id)
        }
    }

    @Test fun warmConnectionRevisionChangesWithCredentialsPinsAndTarget() {
        val store = ServerProfiles(compose.activity)
        val profile = ServerProfile(name="revision-fixture", host="${java.util.UUID.randomUUID()}.invalid", port=22,
            user="test", path="tmux", keyAuthentication=false)
        val pins = compose.activity.getSharedPreferences("host-pins", 0)
        try {
            store.save(profile, SavedCredentials("first-fixture-secret"))
            val initial = store.connectionRevision(profile)
            assertEquals(initial, store.connectionRevision(profile))
            store.save(profile, SavedCredentials("second-fixture-secret"))
            val credentials = store.connectionRevision(profile)
            assertNotEquals(initial, credentials)
            pins.edit().putString(profile.trustEndpoint(), "first-fixture-pin").commit()
            val trusted = store.connectionRevision(profile)
            assertNotEquals(credentials, trusted)
            pins.edit().putString(profile.trustEndpoint(), "second-fixture-pin").commit()
            assertNotEquals(trusted, store.connectionRevision(profile))
            assertNotEquals(store.connectionRevision(profile), store.connectionRevision(profile.copy(user="other")))
            val jump = JumpHost(host="jump.invalid", port=22, user="jump", keyAuthentication=false)
            assertNotEquals(store.connectionRevision(profile), store.connectionRevision(profile.copy(jumps=listOf(jump))))
        } finally { store.delete(profile.id) }
    }

    @Test fun reconnectRetriesFailedSelectionEvenWhenAnotherTaskWasLastSuccessful() {
        val store = ServerProfiles(compose.activity)
        val cache = ServerCache(compose.activity)
        val preferences = compose.activity.getSharedPreferences("server-profiles", 0)
        val previousHistory = preferences.getString("recent-tasks", null)
        val successful = ServerProfile(name="previous-success", host="192.0.2.1", port=22, user="test", path="tmux", keyAuthentication=false)
        val failed = successful.copy(id=java.util.UUID.randomUUID().toString(), name="current-failure", host="192.0.2.2")
        fun task(profile: ServerProfile) = RecentTask(profile.id, profile.host, profile.port, profile.user, profile.path,
            "fixture-pin", "123:456:\$1:@2:%3:789", "session", "window")
        try {
            preferences.edit().remove("recent-tasks").commit()
            // Deliberately missing credentials: failure is immediate and requires no network.
            store.save(successful); store.save(failed)
            store.rememberTask(task(successful))
            cache.write(failed, listOf(task(failed)))
            cache.markAttempt(successful); cache.markAttempt(failed)
            compose.activityRule.scenario.recreate()
            compose.onNodeWithTag("task-${failed.id}-%3").performScrollTo().performClick()
            compose.onNodeWithTag("connection-status").assertTextEquals(compose.activity.getString(R.string.status_credentials_unreadable))
            compose.onNodeWithTag("reconnect-recent").assertExists()
            compose.waitUntil(30000) { evaluate(terminal(), "typeof window.receive") == "\"function\"" }
            repeat(2) {
                compose.onNodeWithTag("reconnect-recent").assertIsEnabled().performClick()
                compose.onNodeWithTag("connection-status").assertTextEquals(compose.activity.getString(R.string.status_credentials_unreadable))
                assertEquals(successful.id, store.recent().first().profileId)
            }
            // A first-ever failed selection must also offer retry without any successful history.
            store.delete(successful.id)
            assertTrue(store.recent().isEmpty())
            compose.onNodeWithTag("reconnect-recent").assertExists().performClick()
            compose.onNodeWithTag("connection-status").assertTextEquals(compose.activity.getString(R.string.status_credentials_unreadable))
            compose.onNodeWithTag("terminal-home").performClick()
            compose.onNodeWithTag("ssh-${failed.id}").performScrollTo().performClick()
            compose.onNodeWithTag("reconnect-recent").assertExists().performClick()
            compose.onNodeWithTag("connection-status").assertTextEquals(compose.activity.getString(R.string.status_credentials_unreadable))
        } finally {
            store.delete(successful.id); store.delete(failed.id)
            preferences.edit().putString("recent-tasks", previousHistory).commit()
        }
    }

    @Test fun recentTaskSurvivesRecreationAndReconnectDoesNotReplayDraft() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureTmux"))
        val port = args.getString("fixturePort")!!.toInt()
        val path = args.getString("fixtureTmux")!!
        val key = Base64.getDecoder().decode(args.getString("fixtureKey"))
        val login = Login("127.0.0.1", port, args.getString("fixtureUser")!!, "", key)
        val control = dev.mtmux.core.SshClient(object : dev.mtmux.core.PinStore {
            override fun get(endpoint: String) = args.getString("fixtureHostKey")
        })
        control.connect(login)
        val tmux = dev.mtmux.core.Tmux.quote(path)
        val session = control.exec("$tmux new-session -d -P -F '#{session_id}' -s recent-phone -n agent 'stty -echo; cat'").output.trim()
        val original = control.bindPane(session, path)
        val profile = ServerProfile(name="最近任务服务器", host=login.host, port=port, user=login.user, path=path, keyAuthentication=true)
        val store = ServerProfiles(compose.activity)
        try {
            store.save(profile, SavedCredentials("", key, ""))
            store.rememberTask(RecentTask(profile.id, profile.host, port, profile.user, path,
                args.getString("fixtureHostKey")!!, original.identity, "recent-phone", "agent"))
            compose.activity.getSharedPreferences("host-pins",0).edit().putString(login.endpoint,args.getString("fixtureHostKey")).commit()
            compose.activityRule.scenario.recreate()
            val tag = "task-${profile.id}-${original.pane}"
            compose.waitUntil(30000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(tag).performScrollTo().assertIsEnabled().performClick()
            var view = terminal()
            compose.waitUntil(30000) { evaluate(view,"connected") == "true" }
            val firstToken = evaluate(view,"connectionToken")
            draftNode().performTextInput("UNSENT_DRAFT");closeEditor()
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            compose.waitUntil(10000) { evaluate(view,"connected") == "false" }
            control.exec("$tmux new-window -t '$session' -n elsewhere 'stty -echo; cat'")
            compose.onNodeWithTag("reconnect-recent").performClick()
            compose.waitUntil(30000) { evaluate(view,"connected") == "true" }
            assertNotEquals(firstToken,evaluate(view,"connectionToken"))
            assertEquals(original,control.bindPane(session,path))
            draftNode().assertTextContains("UNSENT_DRAFT");closeEditor()
            assertFalse(control.exec(dev.mtmux.core.Tmux.history(original.pane,path)).output.contains("UNSENT_DRAFT"))
            evaluate(view,"sendDraft('STALE_REPLAY', $firstToken, 'old-request', true); true")
            Thread.sleep(150)
            assertFalse(control.exec(dev.mtmux.core.Tmux.history(original.pane,path)).output.contains("STALE_REPLAY"))
            disconnectFixture()
            compose.activity.getSharedPreferences("host-pins",0).edit().putString(login.endpoint,"changed-test-pin").commit()
            compose.onNodeWithTag("reconnect-recent").performClick()
            compose.waitUntil(10000) { compose.onAllNodesWithText("服务器信任记录已改变",substring=true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("false",evaluate(view,"connected"))
            assertEquals(original.identity,store.recent().first { it.profileId==profile.id }.identity)
            compose.activity.getSharedPreferences("host-pins",0).edit().putString(login.endpoint,args.getString("fixtureHostKey")).commit()
            control.exec("$tmux respawn-pane -k -t '${original.pane}' 'stty -echo; cat'")
            compose.onNodeWithTag("reconnect-recent").performClick()
            compose.waitUntil(30000) { compose.onAllNodesWithText("原任务已结束", substring=true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("false",evaluate(view,"connected"))
            draftNode().assertTextContains("UNSENT_DRAFT");closeEditor()
            assertEquals(original.identity,store.recent().first { it.profileId==profile.id }.identity)
            saveScreenshot("recent-task-stale-blocked")
            compose.onNodeWithTag("terminal-home").performClick()
            compose.onNodeWithTag("refresh-${profile.id}").performScrollTo().performClick()
            compose.waitUntil(30000) { ServerCache(compose.activity).read(profile)?.tasks?.any { it.binding?.pane==original.pane && it.identity!=original.identity } == true }
            compose.onNodeWithTag(tag).performScrollTo().performClick()
            compose.waitUntil(30000) { evaluate(view,"connected") == "true" }
            assertNotEquals(original.identity,store.recent().first().identity)
            assertFalse(control.exec(dev.mtmux.core.Tmux.history(original.pane,path)).output.contains("UNSENT_DRAFT"))
            disconnectFixture()
            compose.activityRule.scenario.recreate()
            compose.waitUntil(30000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            saveScreenshot("recent-task-entry")
        } finally {
            store.delete(profile.id)
            control.exec("$tmux kill-session -t '$session'")
            control.close()
        }
    }

    @Test fun recentTasksAreBoundedAndInvalidatedByProfileEditsAndDeletion() {
        val store = ServerProfiles(compose.activity)
        val profile = ServerProfile(name="recent-store-test",host="test.invalid",port=22,user="test",path="tmux",keyAuthentication=false)
        store.save(profile,SavedCredentials("local-test-password",null,""))
        try {
            repeat(12) { index -> store.rememberTask(RecentTask(profile.id,profile.host,22,profile.user,"tmux","test-host-key",
                "123:456:$1:@$index:%$index:789","session","window",index.toLong())) }
            assertEquals(10,store.recent().count { it.profileId==profile.id })
            assertEquals("%11",store.recent().first().binding!!.pane)
            assertEquals(profile.id,store.last())
            assertFalse(compose.activity.getSharedPreferences("server-profiles",0).getString("recent-tasks","")!!.contains("local-test-password"))
            store.save(profile.copy(name="renamed"))
            assertEquals(10,store.recent().count { it.profileId==profile.id })
            store.rememberTask(RecentTask(profile.id,profile.host,22,profile.user,"tmux","test-host-key",
                "123:456:$1:@11:%11:999","session","window",20))
            assertEquals(10,store.recent().count { it.profileId==profile.id })
            assertEquals(1,store.recent().count { it.profileId==profile.id && it.binding?.pane=="%11" })
            store.rememberTask(RecentTask(profile.id,profile.host,22,profile.user,"tmux","test-host-key",
                "999:999:$1:@0:%0:999","session","window",21))
            assertEquals(1,store.recent().count { it.profileId==profile.id })
            store.save(profile.copy(host="changed.invalid"),SavedCredentials("replacement",null,""))
            assertTrue(store.recent().none { it.profileId==profile.id })
            store.save(profile,SavedCredentials("local-test-password",null,""))
            assertTrue(store.recent().none { it.profileId==profile.id })
            store.rememberTask(RecentTask(profile.id,profile.host,22,profile.user,"tmux","test-host-key",null,"",""))
            store.delete(profile.id)
            assertTrue(store.recent().none { it.profileId==profile.id })
        } finally { store.delete(profile.id) }
    }

    @Test fun draftIsRetainedWhenDesktopChangesPane() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureTmux"))
        val port = args.getString("fixturePort")!!.toInt()
        val path = args.getString("fixtureTmux")!!
        val login = Login("127.0.0.1", port, args.getString("fixtureUser")!!, "",
            Base64.getDecoder().decode(args.getString("fixtureKey")))
        val controller = dev.mtmux.core.SshClient(object : dev.mtmux.core.PinStore {
            override fun get(endpoint: String) = args.getString("fixtureHostKey")
        })
        controller.connect(login)
        val tmux = dev.mtmux.core.Tmux.quote(path)
        val session = controller.exec("$tmux new-session -d -P -F '#{session_id}' -s phone-binding -x 80 -y 24 'stty -echo; cat'").output.trim()
        try {
            val bound = controller.bindPane(session, path)
            showTerminalForFixture()
            val view = terminal()
            compose.waitUntil(30000) { evaluate(view, "typeof window.receive") == "\"function\"" }
            compose.runOnUiThread {
                compose.activity.getSharedPreferences("host-pins", 0).edit()
                    .putString("[127.0.0.1]:$port", args.getString("fixtureHostKey")).commit()
                val method = MainActivity::class.java.getDeclaredMethod("connect", Login::class.java,
                    String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
                method.isAccessible = true
                method.invoke(compose.activity, login, path, session, false)
            }
            compose.waitUntil(30000) { evaluate(view, "connected") == "true" }
            // A real xterm DA2 response must go to the attached tmux client, not pane paste.
            evaluate(view,"window.daReplies=[];terminal.onData(d=>window.daReplies.push(d));true")
            val connectionToken=org.json.JSONTokener(evaluate(view,"connectionToken")).nextValue() as String
            repeat(3) { view.render("\u001b[>c".toByteArray(),connectionToken) }
            compose.waitUntil(10000) { evaluate(view,"daReplies.filter(d=>d==='\\x1b[>0;276;0c').length").toInt()>=3 }
            // Flush the same writer queue with a legitimate bound input before checking capture.
            draftNode().performTextInput("DA_ROUTE_BARRIER")
            sendEditor()
            compose.waitUntil(10000) { controller.exec(dev.mtmux.core.Tmux.history(bound.pane,path)).output.contains("DA_ROUTE_BARRIER") }
            assertFalse(controller.exec(dev.mtmux.core.Tmux.history(bound.pane,path)).output.contains("0;276;0c"))
            openTools()
            compose.onNodeWithTag("reply-target").assertTextEquals("回复目标 ${bound.pane}")
            compose.onNodeWithText("关闭").performClick()
            draftNode().performTextInput("PHONE_BOUND_REPLY")
            val second = controller.exec("$tmux split-window -h -P -F '#{pane_id}' -t '${bound.pane}' 'stty -echo; cat'").output.trim()
            assertTrue("split pane failed: $second", second.matches(Regex("%[0-9]+")))
            sendEditor()
            compose.waitUntil(10000) { compose.onAllNodesWithText("未发送：", substring = true).fetchSemanticsNodes().isNotEmpty() }
            draftNode().assertTextContains("PHONE_BOUND_REPLY")
            fun capture(pane: String) = controller.exec(dev.mtmux.core.Tmux.history(pane, path)).output
            assertFalse(capture(second).contains("PHONE_BOUND_REPLY"))
            assertFalse(capture(bound.pane).contains("PHONE_BOUND_REPLY"))
            controller.exec("$tmux select-pane -t '${bound.pane}'")
            sendEditor()
            compose.waitUntil(10000) { capture(bound.pane).contains("PHONE_BOUND_REPLY") }
            compose.onNodeWithTag("command-input").assertDoesNotExist()
            assertFalse(capture(second).contains("PHONE_BOUND_REPLY"))
            controller.exec("$tmux select-pane -t '$second'")
            openTools()
            compose.onNodeWithText("使用当前 pane").performScrollTo().performClick()
            compose.waitUntil(10000) { compose.onAllNodesWithText("回复目标 $second").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("关闭").performClick()
            draftNode().performTextInput("EXPLICIT_NEW_TARGET")
            sendEditor()
            compose.waitUntil(10000) { capture(second).contains("EXPLICIT_NEW_TARGET") }
            assertFalse(capture(bound.pane).contains("EXPLICIT_NEW_TARGET"))
            saveScreenshot("bound-pane-reply")
            disconnectFixture()
        } finally {
            controller.exec("$tmux kill-session -t '$session'")
            controller.close()
        }
    }

    @Test fun touchScrollAndClickOperateTheLiveTmuxTerminal() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureTmux"))
        val port = args.getString("fixturePort")!!.toInt()
        val path = args.getString("fixtureTmux")!!
        val login = Login("127.0.0.1", port, args.getString("fixtureUser")!!, "",
            Base64.getDecoder().decode(args.getString("fixtureKey")))
        val controller = dev.mtmux.core.SshClient(object : dev.mtmux.core.PinStore {
            override fun get(endpoint: String) = args.getString("fixtureHostKey")
        })
        controller.connect(login)
        val tmux = dev.mtmux.core.Tmux.quote(path) + " -u"
        fun state(format: String) = controller.exec("$tmux display-message -p -t '%0' '$format'").output.trim()
        var secondPane: String? = null
        try {
            showTerminalForFixture()
            val view = terminal()
            compose.waitUntil(30000) { evaluate(view, "typeof window.receive") == "\"function\"" }
            compose.runOnUiThread {
                compose.activity.getSharedPreferences("host-pins", 0).edit()
                    .putString("[127.0.0.1]:$port", args.getString("fixtureHostKey")).commit()
                val method = MainActivity::class.java.getDeclaredMethod("connect", Login::class.java,
                    String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
                method.isAccessible = true
                method.invoke(compose.activity, login, path, "$0", false)
            }
            compose.waitUntil(30000) { evaluate(view, "terminal.modes.mouseTrackingMode !== 'none'") == "true" }
            val webCols=evaluate(view,"terminal.cols").toInt()
            val webRows=evaluate(view,"terminal.rows").toInt()
            compose.waitUntil(10000) {
                controller.exec("$tmux list-clients -F '#{client_width}:#{client_height}'").output.trim()=="$webCols:$webRows"
            }
            assertEquals("tmux pane must match the mobile width",webCols,state("#{pane_width}").toInt())
            // This fixture has one tmux status row.
            assertEquals(webRows-1,state("#{pane_height}").toInt())
            println("LIVE_GEOMETRY xterm=$webCols:$webRows tmuxPane="+state("#{pane_width}:#{pane_height}"))
            // Real-time held gesture: the old fast Compose swipe never exercised
            // WebView long-press timers or continued drag after a remote redraw.
            val location = IntArray(2)
            compose.runOnUiThread { view.getLocationOnScreen(location) }
            val downAt = android.os.SystemClock.uptimeMillis()
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun touch(action: Int, fraction: Float) {
                val event = android.view.MotionEvent.obtain(downAt, android.os.SystemClock.uptimeMillis(), action,
                    location[0] + view.width * 0.1f, location[1] + view.height * fraction, 0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
            evaluate(view, "window.slowTrace=[];['touchstart','touchmove','touchcancel','touchend'].forEach(t=>document.addEventListener(t,e=>slowTrace.push([t,terminal.modes.mouseTrackingMode,e.touches[0]?.clientY]),true));true")
            var previous = 0
            touch(android.view.MotionEvent.ACTION_DOWN, 0.18f)
            try {
                for (stage in 0..2) {
                    for (step in 1..12) {
                        Thread.sleep(60)
                        touch(android.view.MotionEvent.ACTION_MOVE, 0.18f + stage * 0.17f + step * 0.17f / 12)
                    }
                    Thread.sleep(180)
                    val position = state("#{scroll_position}").toIntOrNull() ?: 0
                    println("SLOW_DRAG stage=$stage previous=$previous position=$position trace=" + evaluate(view, "JSON.stringify(slowTrace)"))
                    assertTrue("Held slow drag stopped at stage $stage: $previous -> $position", position > previous)
                    previous = position
                }
            } finally { touch(android.view.MotionEvent.ACTION_UP, 0.69f) }
            compose.waitUntil(10000) { state("#{pane_in_mode}") == "1" && state("#{scroll_position}").toIntOrNull()?.let { it > 0 } == true }
            val before = state("#{scroll_position}").toInt()
            saveScreenshot("live-tmux-touch-history")
            val tmuxAnchor=state("#{pane_width}:#{pane_height}:#{scroll_position}:#{pane_in_mode}")
            val topLine=evaluate(view,"terminal.buffer.active.getLine(terminal.buffer.active.viewportY).translateToString(true)")
            repeat(3) {
                draftNode().performClick()
                compose.waitUntil(10000) { var open=false;compose.runOnUiThread {open=ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime())==true};open }
                Thread.sleep(300)
                assertEquals(tmuxAnchor,state("#{pane_width}:#{pane_height}:#{scroll_position}:#{pane_in_mode}"))
                assertEquals(topLine,evaluate(view,"terminal.buffer.active.getLine(terminal.buffer.active.viewportY).translateToString(true)"))
                if(it==0) saveScreenshot("terminal-tmux-keyboard-anchor")
                hideKeyboard()
                compose.waitUntil(10000) { var closed=false;compose.runOnUiThread {closed=ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime())==false};closed }
                Thread.sleep(300)
                assertEquals(tmuxAnchor,state("#{pane_width}:#{pane_height}:#{scroll_position}:#{pane_in_mode}"))
            }
            // The bottom terminal row is tmux's status bar: wheel there selects windows.
            // Scroll within pane content, just as a desktop mouse would.
            compose.onNodeWithTag("terminal-webview").performTouchInput {
                swipe(androidx.compose.ui.geometry.Offset(width * 0.5f, height * 0.8f),
                    androidx.compose.ui.geometry.Offset(width * 0.5f, height * 0.2f))
            }
            compose.waitUntil(10000) { state("#{pane_in_mode}") == "0" || (state("#{scroll_position}").toIntOrNull() ?: before) < before }
            compose.onNodeWithTag("terminal-latest").performClick()
            compose.waitUntil(10000) { state("#{pane_in_mode}") == "0" }
            secondPane = controller.exec("$tmux split-window -h -d -P -F '#{pane_id}' -t '%0' 'sleep 300'").output.trim()
            assertTrue(secondPane!!.matches(Regex("%[0-9]+")))
            Thread.sleep(500)
            compose.onNodeWithTag("terminal-webview").performTouchInput {
                click(androidx.compose.ui.geometry.Offset(width * 0.75f, height * 0.35f))
            }
            compose.waitUntil(10000) {
                controller.exec("$tmux display-message -p -t '$0' '#{pane_id}'").output.trim() == secondPane
            }
            saveScreenshot("live-tmux-tap-pane")
            disconnectFixture()
        } finally {
            secondPane?.takeIf { it.matches(Regex("%[0-9]+")) }?.let { controller.exec("$tmux kill-pane -t '$it'") }
            controller.exec("$tmux send-keys -X -t '%0' cancel")
            controller.close()
        }
    }

    @Test fun mouseEventsReachAFullScreenApplicationInsideTmux() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("fixtureMouseCommand"))
        val port = args.getString("fixturePort")!!.toInt()
        val path = args.getString("fixtureTmux")!!
        val login = Login("127.0.0.1", port, args.getString("fixtureUser")!!, "",
            Base64.getDecoder().decode(args.getString("fixtureKey")))
        val controller = dev.mtmux.core.SshClient(object : dev.mtmux.core.PinStore {
            override fun get(endpoint: String) = args.getString("fixtureHostKey")
        })
        controller.connect(login)
        val tmux = dev.mtmux.core.Tmux.quote(path) + " -u"
        val pane = controller.exec("$tmux new-window -P -F '#{pane_id}' -t '$0' -n mouse-tui " +
            dev.mtmux.core.Tmux.quote(args.getString("fixtureMouseCommand")!!)).output.trim()
        assertTrue(pane.matches(Regex("%[0-9]+")))
        fun capture() = controller.exec("$tmux capture-pane -p -t '$pane'").output
        try {
            showTerminalForFixture()
            val view = terminal()
            compose.waitUntil(30000) { evaluate(view, "typeof window.receive") == "\"function\"" }
            compose.runOnUiThread {
                compose.activity.getSharedPreferences("host-pins", 0).edit()
                    .putString("[127.0.0.1]:$port", args.getString("fixtureHostKey")).commit()
                val method = MainActivity::class.java.getDeclaredMethod("connect", Login::class.java,
                    String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
                method.isAccessible = true
                method.invoke(compose.activity, login, path, "$0", false)
            }
            compose.waitUntil(30000) { evaluate(view, "terminal.buffer.active.getLine(0).translateToString(true)").contains("SYNTHETIC_MOUSE_TUI") }
            compose.onNodeWithTag("terminal-webview").performTouchInput {
                swipe(androidx.compose.ui.geometry.Offset(width * 0.4f, height * 0.2f), androidx.compose.ui.geometry.Offset(width * 0.4f, height * 0.7f))
            }
            compose.waitUntil(10000) { Regex("UP=[1-9][0-9]*").containsMatchIn(capture()) }
            compose.onNodeWithTag("terminal-webview").performTouchInput {
                swipe(androidx.compose.ui.geometry.Offset(width * 0.4f, height * 0.7f), androidx.compose.ui.geometry.Offset(width * 0.4f, height * 0.2f))
            }
            compose.waitUntil(10000) { Regex("DOWN=[1-9][0-9]*").containsMatchIn(capture()) }
            assertTrue("Scrolling must not click", capture().contains("CLICK=0"))
            compose.onNodeWithTag("terminal-webview").performTouchInput { click(center) }
            compose.waitUntil(10000) { capture().contains("CLICK=1") }
            saveScreenshot("mouse-inside-fullscreen-tui")
            disconnectFixture()
        } finally {
            controller.exec("$tmux kill-pane -t '$pane'")
            controller.exec("$tmux select-window -t '$0:@0'")
            controller.close()
        }
    }


    @Test fun flavorExposesOnlyItsVoiceCapability() {
        val voice = BuildConfig.FLAVOR == "voice"
        val prefs=compose.activity.getSharedPreferences("terminal-settings",0)
        val saved=prefs.getBoolean("voiceSendWithEnter",true)
        val hadSetting=prefs.contains("voiceSendWithEnter")
        prefs.edit().remove("voiceSendWithEnter").commit()
        compose.onNodeWithTag("settings").performClick()
        compose.onNodeWithTag("voice-model-info").assertDoesNotExist()
        try {
            if(voice) {
                compose.onNodeWithTag("voice-send-direct").performScrollTo().assertIsOn().performClick().assertIsOff()
                assertFalse(savedVoiceSendWithEnter(compose.activity))
                compose.activityRule.scenario.recreate()
                compose.onNodeWithTag("settings").performClick()
                compose.onNodeWithTag("voice-send-direct").performScrollTo().assertIsOff().performClick().assertIsOn()
                assertTrue(savedVoiceSendWithEnter(compose.activity))
            } else compose.onNodeWithTag("voice-send-direct").assertDoesNotExist()
        } finally {
            prefs.edit().apply {if(hadSetting) putBoolean("voiceSendWithEnter",saved) else remove("voiceSendWithEnter")}.commit()
        }
        compose.onNodeWithTag("settings-back").performClick()
        showTerminalForFixture()
        val control=compose.onNodeWithTag("voice-input")
        if (voice) {
            control.assertExists().assertIsNotEnabled()
            compose.onNodeWithTag("hide-keyboard").assertDoesNotExist()
            val tools=compose.onNodeWithTag("terminal-tools").fetchSemanticsNode().boundsInRoot
            val microphone=control.fetchSemanticsNode().boundsInRoot
            val replies=compose.onNodeWithTag("quick-replies").fetchSemanticsNode().boundsInRoot
            assertTrue("voice button must be between tools and quick replies",tools.right <= microphone.left && microphone.right <= replies.left)
            val bar=compose.onNodeWithTag("terminal-key-pages").fetchSemanticsNode().boundsInRoot
            assertEquals(bar.center.x,microphone.center.x,1f)
            assertEquals(microphone.width,microphone.height,1f)
        } else control.assertDoesNotExist()
    }

    @Test fun voiceFlavorRecordsAndTranscribesWithoutAutoSending() {
        if(BuildConfig.FLAVOR!="voice") return
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.executeShellCommand("pm grant ${compose.activity.packageName} android.permission.RECORD_AUDIO").close()
        compose.activity.getSharedPreferences("voice-settings",0).edit().putBoolean("automatic-language",false).commit()
        showTerminalForFixture()
        compose.runOnUiThread {
            fun textState(name:String,value:String) {
                val field=MainActivity::class.java.getDeclaredField("${name}\$delegate").apply {isAccessible=true}
                @Suppress("UNCHECKED_CAST")
                (field.get(compose.activity) as androidx.compose.runtime.MutableState<String>).value=value
            }
            textState("wireToken","voice-ui-test")
            textState("draftScopeKey","voice-ui-pane")
        }
        compose.waitUntil(10000){runCatching{compose.onNodeWithTag("voice-input").assertIsEnabled()}.isSuccess}
        val voiceButton=compose.onNodeWithTag("voice-input")
        voiceButton.performTouchInput {down(center)}
        var recording=false
        try {
            compose.waitUntil(10000) {
                recording=compose.onAllNodesWithTag("voice-recording").fetchSemanticsNodes().isNotEmpty()
                recording || compose.onAllNodesWithTag("voice-error").fetchSemanticsNodes().isNotEmpty()
            }
            if(recording) Thread.sleep(500)
        } finally {voiceButton.performTouchInput {up()}}
        if(recording) {
            compose.waitUntil(60000) {
                compose.onAllNodesWithTag("voice-transcribing").fetchSemanticsNodes().isEmpty() &&
                    (compose.onAllNodesWithTag("voice-error").fetchSemanticsNodes().isNotEmpty() ||
                     compose.onAllNodesWithTag("voice-result").fetchSemanticsNodes().isNotEmpty() ||
                     compose.onAllNodesWithTag("command-input").fetchSemanticsNodes().any {node -> node.config
                        .getOrElse(androidx.compose.ui.semantics.SemanticsProperties.EditableText){androidx.compose.ui.text.AnnotatedString("")}.text.isNotEmpty()})
            }
        }
        compose.runOnUiThread {
            val field=MainActivity::class.java.getDeclaredField("pastePending\$delegate").apply{isAccessible=true}
            @Suppress("UNCHECKED_CAST")
            assertFalse((field.get(compose.activity) as androidx.compose.runtime.MutableState<Boolean>).value)
        }
    }
}
