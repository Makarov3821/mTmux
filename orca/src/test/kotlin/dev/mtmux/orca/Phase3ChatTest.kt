package dev.mtmux.orca

import dev.mtmux.core.Login
import dev.mtmux.core.PinStore
import dev.mtmux.core.SshClient
import dev.mtmux.core.Tmux
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Runs only on the opt-in, isolated loopback model fixture. Never attach to a supplied chat ID. */
class Phase3ChatTest {
    private val structured = "agent-session.structured.v1"
    private val launch = "agent-session.structured.client-launch-mode.v1"
    private val caps = listOf(
        structured, launch, "agent-session.structured.registered-agents.v1",
        "agent-session.current-requests.v1", "agent-session.turn-item.v1",
        "agent-session.queued-messages.v2", "agent-session.accepted-send.v1"
    )

    // Only the simple ASCII keys and JSON values in these fixtures need canonicalization.
    private fun canonical(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(value.map(::canonical))
        else -> value
    }

    private fun operationId() = "${System.currentTimeMillis()}-${UUID.randomUUID().toString().replace("-", "")}"

    private fun op(method: String, id: String, fields: JsonObject, fence: JsonElement = JsonNull,
                   operation: String = operationId()): JsonObject {
        val source = buildJsonObject {
            put("fields", fields)
            put("method", "agentSession.$method")
            put("sessionId", id)
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(canonical(source).toString().toByteArray())
        return buildJsonObject {
            putJsonObject("envelope") {
                put("clientOperationId", operation)
                put("expectedRuntimeFence", fence)
                put("payloadFingerprint", hash.joinToString("") { "%02x".format(it) })
                put("sessionId", id)
            }
            fields.forEach { (key, value) -> put(key, value) }
        }
    }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.obj(key: String) = getValue(key).jsonObject
    private fun JsonObject.list(key: String) = getValue(key).jsonArray.map(JsonElement::jsonObject)

    private fun MobileClient.Rpc.chat(method: String, params: JsonObject) =
        call("agentSession.$method", params).jsonObject

    private fun JsonObject.accepted(): JsonObject {
        assertTrue(this["ok"] == JsonPrimitive(true), "Refused: ${(this["refusal"] as? JsonObject)?.get("code")}")
        return this
    }

    private fun MobileClient.Rpc.page(id: String, direction: String = "tail", cursor: JsonElement? = null,
                                      limit: Int = 100) = chat("history", buildJsonObject {
        put("sessionId", id)
        put("direction", direction)
        put("limit", limit)
        if (cursor != null) put("cursor", cursor)
    }).accepted().obj("page").also { assertEquals(id, it.str("sessionId")) }

    private fun MobileClient.Rpc.message(id: String, text: String, operation: String = operationId(),
                                         queue: Boolean = false) = op("send", id, buildJsonObject {
        putJsonObject("body") {
            put("kind", "message")
            put("role", "user")
            putJsonArray("blocks") { addJsonObject { put("type", "text"); put("text", text) } }
        }
        if (queue) put("delivery", "queue-if-active")
    }, page(id).getValue("fence"), operation)

    private fun MobileClient.Rpc.recorded(id: String, operation: String) = chat("sendRecorded", buildJsonObject {
        put("sessionId", id)
        put("clientMessageId", operation)
    }).getValue("recorded").jsonPrimitive.boolean

    private fun MobileClient.Rpc.requests(id: String): List<JsonObject> {
        // A stale marker must trigger a restart, never an empty "no prompts" verdict.
        fun read(version: String) = chat("currentRequests", buildJsonObject {
            put("sessionId", id)
            put("version", version)
        })
        val stale = read(UUID.randomUUID().toString())
        assertEquals(JsonPrimitive(true), stale["restart"])
        assertEquals(id, stale.obj("marker").str("sessionId"))
        val reply = read(stale.obj("marker").str("version"))
        if (reply["restart"] == JsonPrimitive(true)) return emptyList()
        assertEquals(JsonNull, reply["nextCursor"], "Expected single-page fixture")
        return Json.parseToJsonElement(reply.str("json")).jsonArray.map { it.jsonObject }
    }

    private fun await(label: String, test: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
        do {
            if (test()) return
            Thread.sleep(150)
        } while (System.nanoTime() < end)
        fail("No $label within 18 seconds")
    }

    private fun JsonObject.messages(text: String) = list("items").count { item ->
        val body = item.obj("body")
        body.str("kind") == "message" && body.list("blocks").any { it["text"] == JsonPrimitive(text) }
    }

    private fun MobileClient.Rpc.waitForReply(id: String, count: Int) {
        await("completed reply #$count") {
            val history = page(id)
            history["working"] == JsonPrimitive(false) && history.messages("P3_MODEL_OK") == count
        }
    }

    private fun MobileClient.Rpc.verifyListing(id: String) {
        val snapshots = call("session.tabs.listAll").jsonObject.list("snapshots")
        val matches = snapshots.flatMap { snapshot ->
            snapshot.obj("agentSenderAssociations").list("associations").filter {
                it["sessionId"] == JsonPrimitive(id) && it["worktreeId"] == snapshot["worktree"]
            }
        }
        assertEquals(1, matches.size, "Expected one workspace binding for the exact session")
    }

    // Dedicated socket so that events can be read while another device writes.
    private fun stream(ssh: SshClient, port: Int, runtime: String, device: MobileDevice,
                       id: String, send: () -> Unit) {
        ssh.openLoopback(port).use { channel ->
            OrcaSocket(channel, URI("ws://127.0.0.1:$port")).use { socket ->
                val cipher = authenticate(socket, MobileHandshake(device.server), null, device, caps)
                val request = UUID.randomUUID().toString()
                val method = "agentSession.subscribe"
                val body = buildJsonObject {
                    put("id", request)
                    put("method", method)
                    putJsonObject("params") { put("sessionId", id) }
                }
                socket.send(cipher.seal(body.toString().toByteArray()).base64())
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                val types = mutableListOf<String>()
                while (types.size < 100) {
                    val frame = decryptOrcaFrame(cipher, socket.receive(end))
                    val reply = json(frame.bytes.decodeToString())
                    if (reply["_keepalive"] == JsonPrimitive(true)) continue
                    val event = rpcResult(runtime, reply, request, method).jsonObject
                    types.add(event.str("type"))
                    if (types.size == 1) {
                        assertEquals("snapshot", event.str("type"))
                        assertEquals(id, event.str("sessionId"))
                        send()
                    } else if ("P3_MODEL_OK" in event.toString()) {
                        println("N1 stream " + types.distinct())
                        return
                    }
                }
                fail("Missing streamed response")
            }
        }
    }

    private fun MobileClient.Rpc.answer(id: String, item: JsonObject, option: String?): JsonObject {
        val body = item.obj("body")
        val kind = body.str("kind")
        val fields = buildJsonObject {
            put("itemId", item.str("itemId"))
            put("expectedRevision", item.getValue("revision"))
            if (option != null) put("optionId", option)
            else putJsonArray("answers") {
                addJsonObject {
                    put("questionId", body.str("freeTextQuestionId"))
                    putJsonArray("optionIds") {}
                    put("other", "Green")
                }
            }
        }
        val method = if (kind == "question") "respondToQuestion" else "respondToApproval"
        return chat(method, op("respondTo:$kind", id, fields, page(id).getValue("fence")))
    }

    private fun verifyPrompts(a: MobileClient.Rpc, b: MobileClient.Rpc, id: String, openCode: Boolean = false) {
        val modes = if (openCode) listOf("deny", "allow") else listOf("choice", "text", "deny", "allow")
        for (mode in modes) {
            val before = a.page(id).messages("P3_MODEL_OK")
            val kind = if (mode == "choice" || mode == "text") "question" else "approval"
            a.chat("send", a.message(id, "P3_" + kind.uppercase())).accepted()
            await("$mode request") { b.requests(id).isNotEmpty() }
            val item = b.requests(id).single()
            assertEquals(kind, item.obj("body").str("kind"))
            if (kind == "approval") {
                if (openCode) assertEquals("printf P3_FIXTURE", item.obj("body").str("title"))
                else assertEquals("/bin/bash -lc 'printf P3_FIXTURE'", item.obj("body").str("detail"))
            }
            val options = item.obj("body").list("options").map { it.str("id") }
            println("N3 $kind options $options")
            val option = when (mode) {
                "choice" -> "color:Blue"
                "text" -> null
                "deny" -> if (openCode) "reject" else "cancel"
                else -> if (openCode) "once" else "accept"
            }
            if (option != null) assertTrue(option in options)
            val outcomes = listOf(a, b).map { rpc ->
                val decision = if (rpc === b && mode == "choice") "color:Red" else option
                CompletableFuture.supplyAsync { rpc.answer(id, item, decision) }
            }.map { it.get(15, TimeUnit.SECONDS) }
            println("N3 $mode " + outcomes.map { it["ok"] to (it["refusal"] as? JsonObject)?.get("code") })
            assertTrue(outcomes.any { it["ok"] == JsonPrimitive(true) })
            val accepted = outcomes.filter { it["ok"] == JsonPrimitive(true) }.map { it.obj("value") }
            // Delivery metadata can change between replies. Compare the decision against history below.
            if (mode == "text") {
                assertEquals("Green", accepted.first().obj("resolution").list("answers").single().str("other"))
            }
            if (option != null && mode != "choice") {
                assertEquals(option, accepted.first().obj("resolution").str("selectedOptionId"))
            }
            val resolved = accepted.first()
            assertEquals("resolved", resolved.obj("resolution").str("state"))
            if (mode == "choice") assertEquals(1, accepted.size)
            if (mode != "deny") b.waitForReply(id, before + 1)
            else await("stop") { b.page(id)["working"] == JsonPrimitive(false) }
            assertTrue(b.requests(id).isEmpty())
            val previous = b.page(id).list("items").single { it["itemId"] == item["itemId"] }
            assertTrue(previous.str("revision").toInt() >= resolved.str("revision").toInt())
            val recorded = previous.obj("body").obj("resolution")
            val returned = resolved.obj("resolution")
            for (answer in accepted) {
                for (key in listOf("state", "selectedOptionId", "answers", "resolvedAt", "resolvedBy")) {
                    assertTrue(answer.obj("resolution")[key] == recorded[key], "Mismatched $key")
                }
            }
            val late = b.answer(id, item, option)
            if (late["ok"] == JsonPrimitive(true)) {
                assertTrue(returned["selectedOptionId"] == late.obj("value").obj("resolution")["selectedOptionId"])
            }
            assertTrue(b.requests(id).isEmpty())
        }
    }

    private fun verifyDelivery(client: MobileClient, first: MobileDevice, second: MobileDevice, id: String) {
        val queued = operationId()
        val cursor = client.connected(first, caps) { a ->
            val initial = a.page(id)
            a.chat("send", a.message(id, "P3_WAIT")).accepted()
            await("busy turn") { a.page(id)["working"] == JsonPrimitive(true) }
            val result = a.chat("send", a.message(id, "P3_QUEUED", queued, queue = true)).accepted()
            assertEquals(queued, result.obj("value").str("clientMessageId"))
            initial.getValue("liveCursor")
        }
        client.connected(second, caps) { b ->
            val queue = b.page(id).list("queuedMessages")
            println("N2 queued=${queue.size} recorded=${b.recorded(id, queued)}")
            assertEquals(1, queue.size)
            assertTrue(queued in queue.single().toString())
            assertTrue(b.recorded(id, queued))
            await("queue drained") {
                val page = b.page(id)
                page["working"] == JsonPrimitive(false) && page.messages("P3_QUEUED") == 1
            }
            assertTrue(b.recorded(id, queued))
            assertEquals(1, b.page(id, "after", cursor).messages("P3_QUEUED"))
            b.chat("send", b.message(id, "P3_WAIT")).accepted()
            await("cancellable turn") { b.page(id)["working"] == JsonPrimitive(true) }
            b.chat("cancel", op("cancel", id, buildJsonObject {}, b.page(id).getValue("fence"))).accepted()
            await("cancelled turn") { b.page(id)["working"] == JsonPrimitive(false) }
            val replies = b.page(id).messages("P3_MODEL_OK")
            b.chat("send", b.message(id, "P3_CONTINUE")).accepted()
            b.waitForReply(id, replies + 1)
            assertEquals(1, b.page(id).messages("P3_CONTINUE"))
            println("N2 stop and continue on original session ok")
        }
    }

    private fun lostReply(ssh: SshClient, port: Int, client: MobileClient, device: MobileDevice,
                          observer: MobileDevice, id: String) {
        val operation = operationId()
        val message = client.connected(device, caps) { it.message(id, "P3_LOST", operation) }
        client.connected(observer, caps) { peer ->
            assertFalse(peer.recorded(id, operation))
            ssh.openLoopback(port).use { channel ->
                OrcaSocket(channel, URI("ws://127.0.0.1:$port")).use { socket ->
                    val cipher = authenticate(socket, MobileHandshake(device.server), null, device, caps)
                    val body = buildJsonObject {
                        put("id", UUID.randomUUID().toString())
                        put("method", "agentSession.send")
                        put("params", message)
                    }
                    socket.send(cipher.seal(body.toString().toByteArray()).base64())
                    // Only the observer reads. Discard this socket without consuming the reply.
                    await("peer observation") { peer.recorded(id, operation) }
                }
            }
        }
        client.connected(device, caps) { rpc ->
            assertTrue(rpc.recorded(id, operation))
            await("lost reply reconciliation") {
                val history = rpc.page(id)
                history.messages("P3_LOST") == 1 && history["working"] == JsonPrimitive(false)
            }
            println("N2 reply discarded and reconciled without replay")
        }
    }

    private fun verifyAppChat(client: MobileClient, login: Login, pins: PinStore, port: Int, runtime: String,
                              device: MobileDevice, other: MobileDevice, agent: String, id: String) {
        val snapshot = client.connected(device, OrcaChat.readCapabilities) {
            OrcaInventory.fetch(it, "profile", device.server, runtime).snapshot
        }
        val ref = snapshot.items.single { it.ref.stableId == id }.ref
        assertEquals(agent, ref.agent)
        val target = ChatTarget(checkNotNull(ref.workspaceId), agent, id)
        // Re-enter from a deliberately tiny previous window to exercise production paging.
        val tail = client.connected(device, caps) { it.page(id, limit = 1) }
        val previous = java.util.concurrent.atomic.AtomicReference(ChatJournal(id).apply { replace(tail) }.current!!)
        assertTrue(previous.get().hasOlder)
        fun open(test: (OrcaChat) -> Unit) {
            SshClient(pins).use { ssh ->
                ssh.connect(login)
                val chat = OrcaChat(MobileClient(ssh, port, runtime), device, target, previous.get())
                val ready = CompletableFuture<Unit>()
                val watcher = CompletableFuture.runAsync {
                    try {
                        chat.watch { history ->
                            previous.set(history)
                            ready.complete(Unit)
                        }
                    } catch (error: Exception) {
                        ready.completeExceptionally(error)
                        throw error
                    }
                }
                try {
                    ready.get(12, TimeUnit.SECONDS)
                    assertTrue(chat.writable)
                    test(chat)
                    if (watcher.isDone) watcher.get()
                } finally {
                    ssh.cancel()
                    runCatching { watcher.get(5, TimeUnit.SECONDS) }
                    assertTrue(watcher.isDone)
                }
            }
        }
        open { chat ->
            chat.loadOlder()
            assertEquals(1, previous.get().items.count { it.content == "P3_HELLO" })
            val operation = OrcaChat.operationId()
            chat.send("P3_WAIT", operation)
            await("live cancellable turn") { previous.get().turnId != null }
            assertTrue(chat.recorded(operation))
            assertFailsWith<ChatRefused> { chat.stop("stale-turn") }
            chat.stop(checkNotNull(previous.get().turnId))
            await("stopped") { !previous.get().working }
        }
        client.connected(other, caps) { peer ->
            val prior = peer.page(id).messages("P3_MODEL_OK")
            peer.chat("send", peer.message(id, "P3_WHILE_AWAY")).accepted()
            peer.waitForReply(id, prior + 1)
        }
        open { chat ->
            assertEquals(1, previous.get().items.count { it.content == "P3_WHILE_AWAY" })
            val count = previous.get().items.count { it.content == "P3_MODEL_OK" }
            chat.send("中文\nP3_RESUME", OrcaChat.operationId())
            await("continued reply") {
                val history = previous.get()
                history.items.count { it.content == "P3_MODEL_OK" } == count + 1 &&
                    history.state == dev.mtmux.core.AgentState.COMPLETED
            }
            assertEquals(1, previous.get().items.count { it.content == "中文\nP3_RESUME" })
            val canonical = client.connected(other, caps) { it.page(id).list("items").mapNotNull(::chatItem) }
            await("same final history as independent reader") { previous.get().items == canonical }
        }
        println("3A $agent inventory, subscribe, send, stop, reconnect and continue passed")
        open { chat ->
            assertTrue(chat.supportsRequests && chat.supportsQueue)
            val actions = if (agent == "codex") listOf("choice", "text", "remote", "deny", "allow")
                else listOf("remote", "deny", "allow")
            for (action in actions) {
                val question = action in listOf("choice", "text")
                chat.send(if (question) "P3_QUESTION" else "P3_APPROVAL", OrcaChat.operationId())
                await("$agent $action request") { previous.get().requests.size == 1 }
                val prompt = previous.get().requests.single()
                assertEquals(!question, prompt.approval)
                val deny = if (agent == "codex") "cancel" else "reject"
                val allow = if (agent == "codex") "accept" else "once"
                if (!question) {
                    val tool = checkNotNull(previous.get().toolFor(prompt))
                    assertTrue(tool.command!!.contains("printf P3_FIXTURE"))
                    assertNotNull(tool.cwd)
                }
                when (action) {
                    "remote" -> client.connected(other, caps) { peer ->
                        peer.answer(id, peer.requests(id).single(), deny).accepted()
                        assertFailsWith<ChatRequestExpired> { chat.respond(prompt, allow) }
                    }
                    "deny" -> chat.respond(prompt, deny)
                    "allow" -> chat.respond(prompt, allow)
                    "choice" -> chat.respond(prompt, "color:Blue")
                    "text" -> chat.respond(prompt, text = "Green")
                }
                await("$agent $action resolved") {
                    val history = previous.get()
                    history.canSend && history.items.any { it.id == prompt.id && it.request?.state == "resolved" }
                }
                if (action == "allow") assertEquals("P3_FIXTURE", previous.get().toolFor(prompt)?.output)
            }
            val queued = OrcaChat.operationId()
            chat.send("P3_WAIT", OrcaChat.operationId())
            await("queue enabled") { previous.get().canQueue }
            chat.send("P3_MOBILE_QUEUE", queued, queue = true)
            assertEquals(Delivery.QUEUED, chat.delivery(queued))
            await("queue dispatched once") {
                val h = previous.get()
                h.canSend && h.items.count { it.content == "P3_MOBILE_QUEUE" } == 1
            }
            assertEquals(Delivery.RECORDED, chat.delivery(queued))
        }
        println("3B $agent request, tool result, stale response and queue passed")
    }

    @Test fun verifyChat() {
        assumeTrue(System.getenv("MTMUX_ORCA_CHAT") == "1")
        val root = File(System.getenv("MTMUX_ORCA_FIXTURE")).canonicalFile
        val config = json(File(root, "fixture.json").readText())
        require(config.str("chatFixture") == "loopback-codex")
        val version = config.str("version")
        val port = config.getValue("port").jsonPrimitive.int
        val runtime = config.str("runtime")
        val cli = Tmux.quote(File(root, "data/cli/bin/orca-ide").absolutePath)
        val login = Login("127.0.0.1", System.getenv("MTMUX_TEST_PORT").toInt(),
            System.getenv("MTMUX_TEST_USER"), "", File(System.getenv("MTMUX_TEST_KEY")).readBytes())
        val pins = object : PinStore {
            override fun get(endpoint: String) = System.getenv("MTMUX_TEST_HOST_KEY")
        }
        SshClient(pins).use { ssh ->
            ssh.connect(login)
            val client = MobileClient(ssh, port, runtime)
            val devices = mutableListOf<MobileDevice>()
            fun pair(): MobileDevice {
                val offer = ssh.exec("$cli pair --environment local --mobile --address 127.0.0.1 --json")
                assertEquals(0, offer.status)
                return client.register(MobileOffer.fromCli(offer.output, port)).also { devices.add(it) }
            }
            val worktree = "path:${File(root, "work").absolutePath}"
            fun target(agent: String) = buildJsonObject { put("agent", agent); put("worktree", worktree) }
            try {
                val first = pair()
                val second = pair()
                assertNotEquals(first.id, second.id)
                for (mode in listOf(emptyList(), listOf(structured), listOf(structured, launch))) {
                    client.connected(first, mode) { rpc ->
                        val agents = runCatching { rpc.chat("agents", buildJsonObject {}) }
                        if (structured in mode) assertTrue(agents.getOrThrow().list("agents").any { it.str("agent") == "codex" })
                        else assertIs<RpcRejectedException>(agents.exceptionOrNull())
                        if (launch !in mode) {
                            val error = assertFailsWith<RpcRejectedException> { rpc.chat("createSupport", target("codex")) }
                            assertEquals("structured_agent_session_unsupported", error.reason)
                        } else {
                            for (agent in listOf("codex", "opencode", "kiro", "claude")) {
                                val res = rpc.chat("createSupport", target(agent))
                                println("N4 $version $agent supported=${res["supported"]} reason=${res["reason"]}")
                                if (agent == "codex") assertEquals(JsonPrimitive(true), res["supported"])
                            }
                        }
                    }
                }

                val agents = if (config["openCode"] == JsonPrimitive(true)) listOf("codex", "opencode")
                    else listOf("codex")
                for (agent in agents) {
                    val id = UUID.randomUUID().toString()
                    client.connected(first, caps) { a ->
                        val missing = a.call("nativeChat.readSession", buildJsonObject {
                            put("agent", agent)
                            put("sessionId", id)
                        }).jsonObject
                        assertEquals(JsonPrimitive(true), missing["notFound"])
                        val error = assertFailsWith<RpcRejectedException> { a.page(id) }
                        assertEquals("agent_session_identity_required", error.code)
                        val fields = buildJsonObject {
                            put("agent", agent)
                            putJsonObject("options") { put("permissionMode", "ask") }
                            put("worktree", worktree)
                        }
                        val result = a.chat("create", op("create", id, fields)).accepted()
                        assertEquals(id, result.obj("value").str("sessionId"))
                        println("N4 $agent session created")
                    }
                    val operation = operationId()
                    client.connected(second, caps) { b ->
                        b.verifyListing(id)
                        assertFalse(b.recorded(id, operation))
                        val send = b.message(id, "P3_HELLO", operation)
                        stream(ssh, port, runtime, first, id) {
                            b.chat("send", send).accepted()
                        }
                        b.waitForReply(id, 1)
                        assertTrue(b.recorded(id, operation))
                        val replay = b.chat("send", send).accepted()
                        assertEquals(JsonPrimitive(true), replay["replayed"])
                        println("N2 replay=${replay["replayed"]} ok=${replay["ok"]}")
                        assertEquals(1, b.page(id).messages("P3_HELLO"))
                        val tail = b.page(id, limit = 1)
                        assertEquals(JsonPrimitive(true), tail["hasOlder"])
                        val older = b.page(id, "before", tail.obj("window").getValue("nextCursor"))
                        assertEquals(1, older.messages("P3_HELLO"))
                        println("N1 history tail/before ok")
                    }
                    client.connected(first, caps) { a ->
                        client.connected(second, caps) { b ->
                            verifyPrompts(a, b, id, openCode = agent == "opencode")
                        }
                    }
                    lostReply(ssh, port, client, first, second, id)
                    verifyDelivery(client, first, second, id)
                    verifyAppChat(client, login, pins, port, runtime, first, second, agent, id)
                    File(root, "ui-$agent.id").writeText(id)
                }
            } finally {
                val results = devices.map { ssh.exec("$cli pair revoke ${Tmux.quote(it.id)} --environment local --json").status }
                assertTrue(results.all { it == 0 }, "Fixture device revocation failed")
            }
        }
    }
}
