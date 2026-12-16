package dev.mtmux

import androidx.test.platform.app.InstrumentationRegistry
import dev.mtmux.core.Login
import dev.mtmux.core.PinStore
import dev.mtmux.core.SshClient
import dev.mtmux.core.Tmux
import dev.mtmux.orca.MobileClient
import dev.mtmux.orca.MobileOffer
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import java.util.UUID

class OrcaProbeTest {
    private val args = InstrumentationRegistry.getArguments()
    private fun arg(name: String) = checkNotNull(args.getString(name))

    @Test fun mobilePairAttachReconnectAndRevoke() {
        val login = Login("127.0.0.1", arg("fixturePort").toInt(), arg("fixtureUser"), "",
            Base64.getDecoder().decode(arg("fixtureKey")))
        val pins = object : PinStore {
            override fun get(endpoint: String) = arg("fixtureHostKey")
        }
        val cli = Tmux.quote(arg("orcaCLI"))
        val port = arg("orcaPORT").toInt()
        val handle = arg("orcaTERMINAL")
        val runtime = arg("orcaID")
        fun connection() = SshClient(pins).apply { connect(login) }
        fun client(ssh: SshClient) = MobileClient(ssh, port, runtime)
        val device = connection().use { ssh ->
            val status = ssh.exec("$cli status --environment local --json")
            assertEquals(0, status.status)
            val result = Json.parseToJsonElement(status.output).jsonObject.getValue("result").jsonObject
            assertEquals(JsonPrimitive(runtime), result.getValue("runtime").jsonObject["runtimeId"])
            val offer = ssh.exec("$cli pair --environment local --mobile --address 127.0.0.1 --json")
            assertEquals(0, offer.status)
            client(ssh).register(MobileOffer.fromCli(offer.output, port))
        }
        try {
            var prior: String? = null
            for ((cols, rows) in listOf(65 to 30, 100 to 25)) {
                connection().use { ssh ->
                    client(ssh).connected(device) { rpc ->
                        val inventory = rpc.call("terminal.list").jsonObject.getValue("terminals").jsonArray
                        assertEquals(JsonPrimitive("mtmux-g0"), inventory.single {
                            it.jsonObject["handle"] == JsonPrimitive(handle)
                        }.jsonObject["title"])
                        val terminal = rpc.attach(handle, cols, rows)
                        val snapshot = generateSequence { terminal.nextEvent() }.take(30)
                            .first { it["type"] == JsonPrimitive("scrollback") }
                            .getValue("serialized").jsonPrimitive.content
                        val pid = checkNotNull(Regex("G0-OFFLINE-([0-9]+)").find(snapshot)).groupValues[1]
                        prior?.let { assertTrue(snapshot.contains(it)) }
                        terminal.setPhoneFit(true)
                        try {
                            terminal.resize(cols, rows)
                            val tag = UUID.randomUUID().toString().take(6)
                            val expected = "手机-$tag-$pid-$pid-$rows $cols"
                            terminal.send("echo 手机-$tag-\$MTMUX_RUN-\$\$-\$(stty size)", true)
                            val output = StringBuilder()
                            repeatUntilOutput(terminal, output, expected)
                            prior = expected
                        } finally {
                            terminal.setPhoneFit(false)
                        }
                    }
                    assertTrue(ssh.isReusable())
                }
            }
        } finally {
            connection().use { ssh ->
                assertEquals(0, ssh.exec("$cli pair revoke ${Tmux.quote(device.id)} --environment local --json").status)
            }
        }
    }

    private fun repeatUntilOutput(terminal: MobileClient.Terminal, output: StringBuilder, expected: String) {
        repeat(50) {
            val event = terminal.nextEvent()
            if (event["type"] == JsonPrimitive("data")) output.append(event.getValue("chunk").jsonPrimitive.content)
            if (expected in output) return
        }
        fail("Missing live PTY output")
    }
}
