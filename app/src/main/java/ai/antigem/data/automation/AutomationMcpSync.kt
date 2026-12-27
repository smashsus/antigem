package ai.antigem.data.automation

import android.content.Context
import ai.antigem.data.agent.claude.ClaudeBridgeClient
import ai.antigem.data.agent.claude.ClaudeMcpAddRequest
import ai.antigem.data.agent.codex.CodexBridgeClient
import ai.antigem.data.agent.dsh.DshBridgeClient
import ai.antigem.data.agent.dsh.DshJson
import ai.antigem.data.agent.dsh.DshMcpServer
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.bool
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.remote.AndroidLocalBridgeServer
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.LocalServerAuth
import ai.antigem.data.remote.McpDeviceId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject

/**
 * Adds the Android Automation MCP server to each agent's own config automatically when On-Demand Screen
 * Interaction is enabled, so every chat can use it without adding the preset by hand. The server itself still
 * refuses to connect or run tools until the user turns consent on and the accessibility service is running.
 */
object AutomationMcpSync {

    data class SyncResult(val agent: String, val ok: Boolean, val alreadyConnected: Boolean = false, val error: String? = null)

    private const val SERVER_NAME = AndroidLocalBridgeServer.ANDROID_AUTOMATION_MCP_NAME
    private const val HEADER = McpDeviceId.HEADER

    private fun serverUrl() = "http://127.0.0.1:${AndroidLocalBridgeServer.DEFAULT_PORT}/android"

    /** Syncs every agent; returns one result per agent. Does nothing unless consent is enabled. */
    suspend fun syncAll(context: Context): List<SyncResult> = coroutineScope {
        val app = context.applicationContext
        if (!AndroidAutomation.isUserConsentEnabled(app)) return@coroutineScope emptyList()
        val url = serverUrl()
        val deviceId = LocalServerAuth.key(app)
        val headers = mapOf(HEADER to deviceId)
        listOf(
            async { runSync("Antigravity") { syncAgy(url, headers) } },
            async { runSync("Claude Code") { syncClaude(url, headers, deviceId) } },
            async { runSync("OpenCode") { syncOpenCode(url, headers) } },
            async { runSync("Codex") { syncCodex(url, headers) } },
            async { runSync("DeepSeek") { syncDsh(url, headers) } }
        ).awaitAll()
    }

    private inline fun runSync(agent: String, block: () -> SyncResult): SyncResult =
        try {
            block()
        } catch (e: Exception) {
            SyncResult(agent, false, error = e.message ?: e.javaClass.simpleName)
        }

    // ---------------- Antigravity (mcp_config.json through the hub) ----------------

    private suspend fun syncAgy(url: String, headers: Map<String, String>): SyncResult {
        val raw = IdeApiClient.getMcpConfig() ?: "{}"
        val json = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
        val servers = json.optJSONObject("mcpServers") ?: JSONObject().also { json.put("mcpServers", it) }
        val existing = servers.optJSONObject(SERVER_NAME)
        if (existing != null &&
            existing.optString("serverUrl") == url &&
            existing.optJSONObject("headers")?.optString(HEADER) == headers[HEADER] &&
            !existing.optBoolean("disabled", false)
        ) return SyncResult("Antigravity", true, alreadyConnected = true)
        val serverObj = (existing ?: JSONObject()).apply {
            put("serverUrl", url)
            put("headers", JSONObject().apply { headers.forEach { (k, v) -> put(k, v) } })
            remove("disabled")
            remove("command")
            remove("args")
            remove("env")
            remove("cwd")
        }
        servers.put(SERVER_NAME, serverObj)
        if (!IdeApiClient.saveMcpConfig(json.toString(2))) {
            return SyncResult("Antigravity", false, error = "could not save Antigravity MCP config")
        }
        runCatching { AgyHubClient().refreshMcpServers() }
        return SyncResult("Antigravity", true)
    }

    // ---------------- Claude Code ----------------

    private suspend fun syncClaude(url: String, headers: Map<String, String>, deviceId: String): SyncResult {
        val client = ClaudeBridgeClient()
        val response = client.mcpServers().getOrThrow()
        if (!response.success) return SyncResult("Claude Code", false, error = response.error ?: "could not list MCP servers")
        val existing = response.servers.firstOrNull { it.name == SERVER_NAME }
        val req = ClaudeMcpAddRequest(name = SERVER_NAME, scope = "user", transport = "http", url = url, headers = headers)
        if (existing != null) {
            val cfg = existing.config
            val sameUrl = cfg.str("url") == url || cfg.str("serverUrl") == url
            val hdr = cfg.o("headers")?.let { h ->
                h.entries.firstOrNull { it.key.equals(HEADER, ignoreCase = true) }?.value?.let { (it as? JsonPrimitive)?.content }
            }
            val cfgText = cfg?.toString().orEmpty()
            if ((sameUrl && hdr == deviceId) ||
                (cfgText.contains(url) && cfgText.contains(deviceId) && cfgText.contains(HEADER, ignoreCase = true))
            ) return SyncResult("Claude Code", true, alreadyConnected = true)
            if (sameUrl) {
                val updated = client.updateMcpDeviceId(req, deviceId)
                if (updated.isSuccess) return SyncResult("Claude Code", true)
            }
            client.removeMcpServer(SERVER_NAME, existing.scope, null)
        }
        val result = client.addMcpServer(req).getOrThrow()
        return if (result.success) SyncResult("Claude Code", true)
        else SyncResult("Claude Code", false, error = result.error?.lines()?.lastOrNull { it.isNotBlank() } ?: result.output.ifBlank { "could not add MCP server" })
    }

    // ---------------- OpenCode ----------------

    private suspend fun syncOpenCode(url: String, headers: Map<String, String>): SyncResult {
        val client = OpenCodeBridgeClient()
        val deviceId = headers[HEADER]
        val existing = client.mcpList().getOrThrow().firstOrNull { it.name == SERVER_NAME && it.saved }
        if (existing != null) {
            val cfg = existing.config
            val sameUrl = cfg.str("url") == url
            val hdr = cfg.o("headers")?.str(HEADER)
            if (sameUrl && hdr == deviceId) {
                if (existing.status == "disabled") client.setMcpEnabled(SERVER_NAME, true)
                return SyncResult("OpenCode", true, alreadyConnected = true)
            }
        }
        client.addRemoteMcp(SERVER_NAME, url, headers).getOrThrow()
        runCatching { client.setMcpEnabled(SERVER_NAME, true) }
        return SyncResult("OpenCode", true)
    }

    // ---------------- Codex ----------------

    private suspend fun syncCodex(url: String, headers: Map<String, String>): SyncResult {
        val client = CodexBridgeClient()
        val deviceId = headers[HEADER]
        val read = client.rpc("config/read", buildJsonObject { put("includeLayers", false) }).getOrThrow()
        val servers = read.obj().o("config").o("mcp_servers") ?: JsonObject(emptyMap())
        val existing = servers[SERVER_NAME]?.obj()
        if (existing != null &&
            existing.str("url") == url &&
            existing.o("http_headers")?.str(HEADER) == deviceId &&
            existing.bool("enabled") != false
        ) return SyncResult("Codex", true, alreadyConnected = true)
        val value = buildJsonObject {
            put("url", url)
            put("http_headers", buildJsonObject { headers.forEach { (k, v) -> put(k, v) } })
        }
        client.rpc("config/batchWrite", buildJsonObject {
            put("edits", JsonArray(listOf(buildJsonObject {
                put("keyPath", "mcp_servers.$SERVER_NAME")
                put("value", value)
                put("mergeStrategy", "replace")
            })))
            put("reloadUserConfig", true)
        }).getOrThrow()
        client.rpc("config/mcpServer/reload")
        return SyncResult("Codex", true)
    }

    // ---------------- DeepSeek Harness (dsh) ----------------

    private suspend fun syncDsh(url: String, headers: Map<String, String>): SyncResult {
        val client = DshBridgeClient()
        val config = client.config().getOrThrow()
        val existing = config.mcp.firstOrNull { it.name == SERVER_NAME }
        val desired = DshMcpServer(
            name = SERVER_NAME,
            transport = "streamable-http",
            url = url,
            headers = headers,
            disabled = false
        )
        if (existing == desired) return SyncResult("DeepSeek", true, alreadyConnected = true)
        val updated = config.mcp.filterNot { it.name == SERVER_NAME } + desired
        val patch = buildJsonObject {
            put("mcp", JsonArray(updated.map { DshJson.encodeToJsonElement(DshMcpServer.serializer(), it) }))
        }
        client.saveConfig(patch).getOrThrow()
        return SyncResult("DeepSeek", true)
    }
}
