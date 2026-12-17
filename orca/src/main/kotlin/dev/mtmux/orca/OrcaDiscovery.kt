package dev.mtmux.orca

import dev.mtmux.core.SshClient
import dev.mtmux.core.Tmux
import kotlinx.serialization.json.*
import java.net.URI

data class OrcaDiscoveryResult(
    val runtimeId: String,
    val appVersion: String,
    val state: String,
    val pid: Int?,
    val port: Int?,
    val loopbackOnly: Boolean?,
    val installMode: String?,
    val capabilities: Set<String>,
    val fixedLoopback: Boolean = false
) {
    val isReady: Boolean get() = state.equals("ready", ignoreCase = true)
    val canAutoPairLoopback: Boolean get() = isReady && port != null && loopbackOnly == true && fixedLoopback
}

enum class OrcaRevokeOutcome { REVOKED, NOT_FOUND, CLI_UNAVAILABLE, FAILED }

data class OrcaDiagnosticCheck(
    val key: String,
    val status: String, // "ok" | "warn" | "failed" | "unknown"
    val detail: String
)

data class OrcaDiagnosticReport(
    val checkedAt: Long,
    val checks: List<OrcaDiagnosticCheck>,
    val discovery: OrcaDiscoveryResult?
)

/**
 * Read-only discovery, user-confirmed pairing offer generation, owner-CLI revocation,
 * and read-only Orca Doctor diagnostics over an existing SSH session.
 */
object OrcaDiscovery {
    const val DEFAULT_CLI = "orca-ide"
    const val DEFAULT_PORT = 6768

    internal fun envPrefix(dataDir: String): String = buildString {
        append("PATH=\"\$HOME/.orca/cli/bin:\$PATH\" ORCA_ENVIRONMENT=local ")
        val trimmed = dataDir.trim()
        if (trimmed.isNotEmpty()) {
            require(trimmed.none { it.isISOControl() }) { "Invalid Orca data directory" }
            val quoted = Tmux.quote(trimmed)
            append("ORCA_USER_DATA=").append(quoted)
            append(" ORCA_USER_DATA_PATH=").append(quoted).append(' ')
        }
    }

    internal fun quoteCli(cliPath: String): String {
        val trimmed = cliPath.trim().ifEmpty { DEFAULT_CLI }
        require(trimmed.none { it.isISOControl() || it.isWhitespace() }) { "Invalid Orca CLI path" }
        return Tmux.quote(trimmed)
    }

    internal fun cliCommand(cliPath: String, dataDir: String, subcommand: String): String =
        "${envPrefix(dataDir)}${quoteCli(cliPath)} $subcommand --environment local --json"

    internal fun runtimeMetadataCommand(dataDir: String): String {
        val trimmed = dataDir.trim()
        return if (trimmed.isNotEmpty()) {
            require(trimmed.none { it.isISOControl() }) { "Invalid Orca data directory" }
            "cat ${Tmux.quote(trimmed.trimEnd('/') + "/orca-runtime.json")} 2>/dev/null"
        } else {
            "cat \"\$HOME/.orca/orca-runtime.json\" 2>/dev/null"
        }
    }

    fun discover(
        ssh: SshClient,
        cliPath: String = DEFAULT_CLI,
        dataDir: String = "",
        configuredPort: Int = 0
    ): OrcaDiscoveryResult {
        val statusRes = ssh.exec(cliCommand(cliPath, dataDir, "status"), timeoutMs = 15_000)
        if (statusRes.status != 0) {
            error("Orca CLI status failed (${statusRes.status})")
        }
        val parsed = parseStatusOutput(statusRes.output)
        val metaRes = ssh.exec(runtimeMetadataCommand(dataDir), timeoutMs = 10_000)
        val metadata = metaRes.output.takeIf { metaRes.status == 0 && it.isNotBlank() }
            ?: return parsed.copy(port = configuredPort.takeIf { it in 1..65535 })
        val root = json(metadata)
        val pid = parsed.pid
        val (port, local) = parseRuntimeTransports(metadata)
        val sameInstance = pid != null && pid > 0 && root["pid"] == JsonPrimitive(pid) &&
            root["runtimeId"] == JsonPrimitive(parsed.runtimeId) && port != null &&
            (configuredPort == 0 || configuredPort == port)
        // The advertised address alone says nothing about whether pair may widen the bind.
        // Return only the verdict, never process arguments.
        val fixed = sameInstance && local == true && ssh.exec(
            """awk 'BEGIN { RS="\0" } prev=="--bind" { count++; ok=($0=="127.0.0.1") }
              /^--bind=/ { count++; ok=($0=="--bind=127.0.0.1") }
              { prev=$0 } END { exit !(count==1 && ok) }' /proc/$pid/cmdline""",
            timeoutMs = 5_000
        ).status == 0
        return parsed.copy(port = port, loopbackOnly = local, fixedLoopback = fixed)
    }

    /** Generates a Mobile offer pinned to 127.0.0.1. Never passes --mobile-pairing or --rotate. */
    fun createMobileOffer(
        ssh: SshClient,
        cliPath: String = DEFAULT_CLI,
        dataDir: String = "",
        expectedPort: Int,
        expectedRuntime: String? = null
    ): MobileOffer {
        require(expectedPort in 1..65535)
        val before = discover(ssh, cliPath, dataDir, expectedPort)
        check(before.canAutoPairLoopback && (expectedRuntime == null || before.runtimeId == expectedRuntime))
        ssh.openLoopback(expectedPort).close()
        val result = ssh.exec(
            cliCommand(cliPath, dataDir, "pair --mobile --address 127.0.0.1"),
            timeoutMs = 15_000
        )
        check(result.status == 0) { "Orca pair failed (${result.status})" }
        val after = discover(ssh, cliPath, dataDir, expectedPort)
        check(after.canAutoPairLoopback && after.runtimeId == before.runtimeId && after.pid == before.pid)
        return MobileOffer.fromCli(result.output, expectedPort)
    }

    /** Revokes a paired device via the local owner CLI. */
    fun revokeDevice(
        ssh: SshClient,
        cliPath: String = DEFAULT_CLI,
        dataDir: String = "",
        deviceId: String,
        expectedRuntime: String? = null
    ): OrcaRevokeOutcome {
        require(deviceId.isNotBlank() && deviceId.none { it.isISOControl() || it.isWhitespace() })
        fun listed(): Boolean {
            val response = ssh.exec(cliCommand(cliPath, dataDir, "pair devices"), timeoutMs = 15_000)
            check(response.status == 0)
            return json(response.output).getValue("result").jsonObject.getValue("devices").jsonArray.any {
                it.jsonObject["deviceId"] == JsonPrimitive(deviceId) && it.jsonObject["scope"] == JsonPrimitive("mobile")
            }
        }
        fun verifyTarget() {
            if (expectedRuntime != null) check(discover(ssh, cliPath, dataDir).runtimeId == expectedRuntime)
        }
        verifyTarget()
        if (!listed()) return OrcaRevokeOutcome.NOT_FOUND
        val result = ssh.exec(
            cliCommand(cliPath, dataDir, "pair revoke ${Tmux.quote(deviceId)}"),
            timeoutMs = 15_000
        )
        if (result.status == 127) return OrcaRevokeOutcome.CLI_UNAVAILABLE
        if (result.status != 0) return OrcaRevokeOutcome.FAILED
        return runCatching {
            val status = json(result.output)["result"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull
            when (status) {
                "revoked" -> {
                    verifyTarget()
                    if (!listed()) OrcaRevokeOutcome.REVOKED else OrcaRevokeOutcome.FAILED
                }
                "not_found" -> OrcaRevokeOutcome.NOT_FOUND
                else -> OrcaRevokeOutcome.FAILED
            }
        }.getOrDefault(OrcaRevokeOutcome.FAILED)
    }

    fun diagnose(
        ssh: SshClient,
        cliPath: String = DEFAULT_CLI,
        dataDir: String = "",
        configuredPort: Int = 0
    ): OrcaDiagnosticReport {
        val checks = mutableListOf<OrcaDiagnosticCheck>()
        val trimmedCli = cliPath.trim().ifEmpty { DEFAULT_CLI }

        val cliCheck = ssh.exec("${envPrefix(dataDir)}command -v ${quoteCli(trimmedCli)} && ${envPrefix(dataDir)}${quoteCli(trimmedCli)} --version", timeoutMs = 10_000)
        if (cliCheck.status != 0) {
            checks += OrcaDiagnosticCheck("cli", "failed", "missing")
            return OrcaDiagnosticReport(System.currentTimeMillis(), checks, null)
        }
        val cliVersion = cliCheck.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.lastOrNull().orEmpty()
        checks += OrcaDiagnosticCheck("cli", "ok", cliVersion)

        val discovery = runCatching { discover(ssh, trimmedCli, dataDir, configuredPort) }.getOrNull()
        if (discovery == null) {
            checks += OrcaDiagnosticCheck("runtime", "failed", "unreachable")
            return OrcaDiagnosticReport(System.currentTimeMillis(), checks, null)
        }
        checks += OrcaDiagnosticCheck(
            "runtime",
            if (discovery.isReady) "ok" else "failed",
            "${discovery.state} · ${discovery.appVersion}"
        )

        val bindStatus = when {
            discovery.port == null -> "failed"
            discovery.fixedLoopback -> "ok"
            discovery.loopbackOnly == false -> "warn"
            else -> "unknown"
        }
        val bindDetail = when {
            discovery.port == null -> "no_websocket_listener"
            discovery.loopbackOnly == true -> "127.0.0.1:${discovery.port}"
            discovery.loopbackOnly == false -> "wide:${discovery.port}"
            else -> "port:${discovery.port}"
        }
        checks += OrcaDiagnosticCheck("bind", bindStatus, bindDetail)

        // Check SSH user vs running Orca process owner (A-01).
        val pid = discovery.pid
        if (pid != null && pid > 0) {
            val ownerRes = ssh.exec("printf '%s\\n%s\\n' \"\$(id -un)\" \"\$(ps -o user= -p $pid 2>/dev/null | tr -d ' ')\"", timeoutMs = 10_000)
            val lines = ownerRes.output.lines().map { it.trim() }
            val sshUser = lines.getOrNull(0).orEmpty()
            val procUser = lines.getOrNull(1).orEmpty()
            checks += when {
                sshUser.isNotEmpty() && procUser.isNotEmpty() && sshUser == procUser ->
                    OrcaDiagnosticCheck("user", "ok", sshUser)
                sshUser.isNotEmpty() && procUser.isNotEmpty() ->
                    OrcaDiagnosticCheck("user", "warn", "$sshUser != $procUser")
                else -> OrcaDiagnosticCheck("user", "unknown", "unavailable")
            }
        } else {
            checks += OrcaDiagnosticCheck("user", "unknown", "no_pid")
        }

        // Check systemd lingering (R-01) — unknown on containers/Pod without loginctl.
        val lingerRes = ssh.exec("command -v loginctl >/dev/null 2>&1 && loginctl show-user \"\$USER\" -p Linger --value 2>/dev/null || printf unknown", timeoutMs = 10_000)
        val linger = lingerRes.output.trim().lowercase()
        checks += when (linger) {
            "yes" -> OrcaDiagnosticCheck("linger", "ok", "yes")
            "no" -> OrcaDiagnosticCheck("linger", "warn", "no")
            else -> OrcaDiagnosticCheck("linger", "unknown", "no_systemd")
        }

        return OrcaDiagnosticReport(System.currentTimeMillis(), checks, discovery)
    }

    internal fun parseStatusOutput(stdout: String): OrcaDiscoveryResult {
        val root = json(stdout)
        require(root["ok"] == JsonPrimitive(true)) { "Orca status returned not ok" }
        val result = root.getValue("result").jsonObject
        val runtime = result.getValue("runtime").jsonObject
        val app = result["app"] as? JsonObject
        val runtimeId = runtime.getValue("runtimeId").jsonPrimitive.content
        val appVersion = (runtime["appVersion"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val state = (runtime["state"] as? JsonPrimitive)?.contentOrNull ?: "unknown"
        val pid = (app?.get("pid") as? JsonPrimitive)?.intOrNull
        val installMode = ((runtime["remoteUpdateSupport"] as? JsonObject)
            ?.get("installMode") as? JsonPrimitive)?.contentOrNull
        val caps = (runtime["capabilities"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.toSet()
            .orEmpty()
        return OrcaDiscoveryResult(
            runtimeId = runtimeId,
            appVersion = appVersion,
            state = state,
            pid = pid,
            port = null,
            loopbackOnly = null,
            installMode = installMode,
            capabilities = caps
        )
    }

    internal fun parseRuntimeTransports(metadataJson: String): Pair<Int?, Boolean?> {
        val root = json(metadataJson)
        val transports = root["transports"] as? JsonArray ?: return null to null
        var wsPort: Int? = null
        var allLoopback = true
        var foundWs = false
        for (item in transports) {
            val obj = item as? JsonObject ?: continue
            if ((obj["kind"] as? JsonPrimitive)?.contentOrNull != "websocket") continue
            val endpoint = (obj["endpoint"] as? JsonPrimitive)?.contentOrNull ?: continue
            val uri = runCatching { URI(endpoint) }.getOrNull() ?: continue
            if (foundWs) allLoopback = false
            foundWs = true
            val host = uri.host.orEmpty().lowercase()
            if (uri.scheme != "ws" || host != "127.0.0.1") {
                allLoopback = false
            }
            if (uri.port in 1..65535 && wsPort == null) {
                wsPort = uri.port
            }
        }
        return if (foundWs) wsPort to allLoopback else null to null
    }
}
