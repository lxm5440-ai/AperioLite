package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.ApCommand
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.core.Stop
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Standalone loopback HTTP JSON-RPC 2.0 MCP Server for AP.
 *
 * Security invariants:
 * - Binds strictly to 127.0.0.1:18790 (never 0.0.0.0, never NodeServer's 8765).
 * - Public access must terminate HTTPS via Tailscale Funnel (or another HTTPS tunnel)
 *   forwarding exclusively to 127.0.0.1:18790.
 * - Every /mcp request requires a valid Bearer token verified in constant time via
 *   [MuseMcpTokenStore.authenticate]; disabled service or rotated token fails with 401.
 * - Repeated invalid Bearer attempts are rate-limited with 429 Too Many Requests.
 * - Tool outputs are scrubbed so the active Bearer token can never leak back to callers.
 * - Risk.BLOCK tools are never exposed or executed.
 * - Payment, purchase, file-deletion, dangerous, or write tools (Risk.CONFIRM) never
 *   run directly from a remote call: they are queued through AP's native confirmation
 *   flow ([ApCommand.enqueueExternalConfirm]).
 */
object MuseMcpServer {
    const val PROTOCOL_VERSION = "2024-11-05"
    const val SERVER_NAME = "AperioLite"
    const val SERVER_VERSION = "1.0.0"
    const val PORT = MuseMcpTokenStore.DEFAULT_PORT

    private const val MAX_BODY_BYTES = 256 * 1024
    private const val MAX_HEADER_LINE_BYTES = 8 * 1024
    private const val MAX_HEADERS = 64
    private const val SOCKET_TIMEOUT_MS = 15_000
    private const val CONFIRM_STATUS_TOOL = "ap_confirm_status"

    private const val AUTH_FAIL_WINDOW_MS = 60_000L
    private const val AUTH_FAIL_MAX = 15

    private val lock = Any()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile var running: Boolean = false
        private set
    @Volatile var onStateChanged: (() -> Unit)? = null
    @Volatile private var appContext: Context? = null

    private val confirmResults = ConcurrentHashMap<String, ConfirmState>()
    private val authFailures = ArrayDeque<Long>()

    data class ConfirmState(
        val status: String,
        val ok: Boolean,
        val message: String,
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    private val DANGEROUS_KEYWORDS = listOf(
        "delete", "remove", "unlink", "rmdir", "format", "wipe", "destroy",
        "pay", "purchase", "buy", "checkout", "order", "transfer", "refund",
        "terminal", "shell", "root", "shizuku", "exec", "command", "script",
        "write", "send", "install", "uninstall", "reboot", "shutdown",
        "删除", "清空", "格式化", "付款", "支付", "购买", "下单", "结账", "转账", "红包",
        "终端", "命令", "脚本", "写入", "发送", "安装", "卸载", "重启", "关机"
    )

    fun start(ctx: Context): String {
        val app = ctx.applicationContext
        if (!MuseMcpTokenStore.state(app).enabled) {
            return "MCP 服务当前处于关闭状态，请先开启开关"
        }
        if (!MuseMcpTokenStore.state(app).hasToken) {
            return "尚未生成访问令牌，无法启动 MCP 服务"
        }
        synchronized(lock) {
            if (running && serverSocket?.isClosed == false) {
                return "MCP 服务已在运行（127.0.0.1:$PORT）"
            }
            appContext = app
            ApCommand.onExternalConfirmResolved = { confirmId, ok, message ->
                confirmResults[confirmId] = ConfirmState(
                    status = if (ok) "completed" else "declined_or_failed",
                    ok = ok,
                    message = message.take(2000)
                )
                pruneConfirmResults()
            }
            val sock = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName(MuseMcpTunnel.LOCAL_HOST), PORT), 16)
                }
            } catch (e: Exception) {
                AppLog.swallowed("MuseMcpServer.bind", e)
                return "MCP 服务端口 $PORT 启动失败：" + (e.message ?: e.javaClass.simpleName)
            }
            serverSocket = sock
            running = true
            synchronized(authFailures) { authFailures.clear() }
            AppExecutors.newDaemonThread("ap-muse-mcp-accept") {
                acceptLoop(sock)
            }.start()
            runCatching { onStateChanged?.invoke() }.onFailure { AppLog.swallowed("MuseMcpServer", it) }
            return "MCP 服务已启动（仅监听 127.0.0.1:$PORT）"
        }
    }

    fun stop() {
        synchronized(lock) {
            running = false
            val sock = serverSocket
            serverSocket = null
            runCatching { sock?.close() }.onFailure { AppLog.swallowed("MuseMcpServer.close", it) }
            runCatching { onStateChanged?.invoke() }.onFailure { AppLog.swallowed("MuseMcpServer", it) }
        }
    }

    private fun acceptLoop(sock: ServerSocket) {
        while (running && !sock.isClosed) {
            val client = try {
                sock.accept()
            } catch (_: SocketException) {
                break
            } catch (e: Exception) {
                AppLog.swallowed("MuseMcpServer.accept", e)
                if (!running) break else continue
            }
            AppExecutors.launch("ap-muse-mcp-conn") {
                handleClient(client)
            }
        }
        synchronized(lock) {
            if (serverSocket === sock) {
                serverSocket = null
                running = false
                runCatching { onStateChanged?.invoke() }.onFailure { AppLog.swallowed("MuseMcpServer", it) }
            }
        }
    }

    internal fun isAuthRateLimited(nowMs: Long = System.currentTimeMillis()): Boolean {
        synchronized(authFailures) {
            val cutoff = nowMs - AUTH_FAIL_WINDOW_MS
            while (authFailures.isNotEmpty() && authFailures.first() < cutoff) {
                authFailures.removeFirst()
            }
            return authFailures.size >= AUTH_FAIL_MAX
        }
    }

    internal fun recordAuthFailure(nowMs: Long = System.currentTimeMillis()) {
        synchronized(authFailures) {
            val cutoff = nowMs - AUTH_FAIL_WINDOW_MS
            while (authFailures.isNotEmpty() && authFailures.first() < cutoff) {
                authFailures.removeFirst()
            }
            authFailures.addLast(nowMs)
        }
    }

    internal fun resetAuthRateLimit() {
        synchronized(authFailures) { authFailures.clear() }
    }

    internal fun redactSecret(text: String, secret: String?): String {
        if (secret.isNullOrBlank() || secret.length < 16) return text
        return text.replace(secret, "[REDACTED]")
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = SOCKET_TIMEOUT_MS
                val input = BufferedInputStream(socket.getInputStream())
                val output = BufferedOutputStream(socket.getOutputStream())
                val requestLine = readLineLimited(input, MAX_HEADER_LINE_BYTES) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) {
                    writeJson(output, 400, "Bad Request", errJson(-32700, "Malformed request line"))
                    return
                }
                val method = parts[0].uppercase(Locale.ROOT)
                val path = parts[1].substringBefore("?")
                val headers = mutableMapOf<String, String>()
                var headerCount = 0
                while (true) {
                    val line = readLineLimited(input, MAX_HEADER_LINE_BYTES) ?: break
                    if (line.isEmpty()) break
                    if (++headerCount > MAX_HEADERS) {
                        writeJson(output, 431, "Request Header Fields Too Large",
                            errJson(-32600, "Too many headers"))
                        return
                    }
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] =
                            line.substring(idx + 1).trim()
                    }
                }

                // Minimal liveness endpoint (no secrets, no tool inventory).
                if ((method == "GET" || method == "HEAD") && path == MuseMcpTunnel.HEALTH_PATH) {
                    val ctx = appContext
                    val enabled = ctx != null && MuseMcpTokenStore.state(ctx).enabled
                    val payload = JSONObject().put("ok", true).put("server", "ap-mcp").put("enabled", enabled)
                    if (method == "HEAD") {
                        writeRaw(output, 200, "OK", ByteArray(0), "application/json; charset=utf-8")
                    } else {
                        writeJson(output, 200, "OK", payload)
                    }
                    return
                }

                if (path != MuseMcpTunnel.MCP_PATH && path != "/") {
                    writeJson(output, 404, "Not Found", errJson(-32601, "Endpoint not found"))
                    return
                }

                if (isAuthRateLimited()) {
                    writeJson(
                        output, 429, "Too Many Requests",
                        errJson(-32029, "Too many failed authentication attempts; retry later"),
                        extraHeaders = mapOf("Retry-After" to "60")
                    )
                    return
                }

                val ctx = appContext
                if (ctx == null || !MuseMcpTokenStore.state(ctx).enabled) {
                    writeUnauthorized(output, "MCP service is disabled")
                    return
                }

                val bearer = extractBearerToken(headers["authorization"])
                if (bearer == null || !MuseMcpTokenStore.authenticate(ctx, bearer)) {
                    recordAuthFailure()
                    writeUnauthorized(output, "Invalid or revoked bearer token")
                    return
                }

                if (method != "POST") {
                    writeJson(
                        output, 405, "Method Not Allowed",
                        errJson(-32600, "Only POST JSON-RPC 2.0 is supported on /mcp"),
                        extraHeaders = mapOf("Allow" to "POST")
                    )
                    return
                }

                if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
                    writeJson(
                        output, 400, "Bad Request",
                        errJson(-32600, "Chunked transfer encoding is not supported; send Content-Length")
                    )
                    return
                }
                val contentLengthHeader = headers["content-length"]
                if (contentLengthHeader == null) {
                    writeJson(
                        output, 411, "Length Required",
                        errJson(-32600, "Content-Length header is required")
                    )
                    return
                }
                val contentLength = contentLengthHeader.toIntOrNull()
                if (contentLength == null || contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                    writeJson(output, 413, "Payload Too Large", errJson(-32600, "Request body exceeds limit"))
                    return
                }
                val bodyBytes = readExact(input, contentLength)
                if (bodyBytes == null) {
                    writeJson(output, 400, "Bad Request", errJson(-32700, "Incomplete request body"))
                    return
                }
                val rawBody = String(bodyBytes, StandardCharsets.UTF_8)
                val response = dispatchJsonRpc(ctx, rawBody, activeBearer = bearer)
                if (response == null) {
                    writeRaw(output, 202, "Accepted", ByteArray(0))
                } else {
                    writeJson(output, 200, "OK", response)
                }
            } catch (e: Exception) {
                AppLog.swallowed("MuseMcpServer.handleClient", e)
            }
        }
    }

    internal fun extractBearerToken(authHeader: String?): String? {
        val raw = authHeader?.trim().orEmpty()
        if (raw.length < 8) return null
        if (!raw.startsWith("Bearer ", ignoreCase = true)) return null
        return raw.substring(7).trim().takeIf { it.isNotBlank() }
    }

    internal fun dispatchJsonRpc(ctx: Context, rawBody: String, activeBearer: String? = null): JSONObject? {
        val trimmed = rawBody.trim()
        if (trimmed.startsWith("[")) {
            return errJson(-32600, "Batch JSON-RPC requests are not supported")
        }
        val req = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return errJson(-32700, "Parse error: invalid JSON")
        val id = if (req.has("id")) req.opt("id") else null
        val method = req.optString("method")
        val params = req.optJSONObject("params") ?: JSONObject()

        return when (method) {
            "initialize" -> okJson(
                id,
                JSONObject()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("capabilities", JSONObject().put("tools", JSONObject()))
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", SERVER_NAME)
                            .put("version", SERVER_VERSION)
                    )
            )
            "notifications/initialized" -> null
            "ping" -> okJson(id, JSONObject())
            "tools/list" -> okJson(id, JSONObject().put("tools", buildToolsList(ctx)))
            "tools/call" -> handleToolsCall(ctx, id, params, activeBearer)
            else -> errJson(-32601, "Method not found: $method", id)
        }
    }

    private fun availableExposedTools(ctx: Context): List<Tool> {
        if (PluginRegistry.activeTools().isEmpty()) {
            runCatching { BuiltinPlugins.registerAll(ctx, 0) }
                .onFailure { AppLog.swallowed("MuseMcpServer.registerAll", it) }
        }
        val combined = (defaultTools() + PluginRegistry.activeTools()).map { it.safe() }
        // Never expose blocked tools or recursive Muse proxy tools.
        return combined.filter { tool ->
            tool.available() &&
                tool.risk != Risk.BLOCK &&
                tool.nameEn.isNotBlank() &&
                !tool.name.contains(MuseMcpTokenStore.SERVER_NAME)
        }.distinctBy { it.nameEn }
    }

    private fun buildToolsList(ctx: Context): JSONArray {
        val arr = JSONArray()
        arr.put(
            JSONObject()
                .put("name", CONFIRM_STATUS_TOOL)
                .put("description", "查询本机确认流程中的远程 MCP 操作状态（不会绕过本机确认）。")
                .put(
                    "inputSchema",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put(
                                "confirm_id",
                                JSONObject().put("type", "string").put("description", "待确认操作 ID")
                            )
                        )
                        .put("required", JSONArray().put("confirm_id"))
                )
                .put("annotations", JSONObject().put("readOnlyHint", true))
        )

        for (tool in availableExposedTools(ctx)) {
            val requiresConfirm = requiresLocalConfirmation(tool, "")
            val schema = runCatching { JSONObject(tool.paramsSchema) }
                .getOrElse { JSONObject().put("type", "object").put("properties", JSONObject()) }
            val desc = tool.description.take(280) +
                if (requiresConfirm) " [需本机确认后执行]" else ""
            arr.put(
                JSONObject()
                    .put("name", tool.nameEn)
                    .put("description", desc)
                    .put("inputSchema", schema)
                    .put(
                        "annotations",
                        JSONObject()
                            .put("readOnlyHint", !requiresConfirm)
                            .put("requiresLocalConfirmation", requiresConfirm)
                    )
            )
        }
        return arr
    }

    internal fun requiresLocalConfirmation(tool: Tool, argText: String): Boolean {
        val safe = tool.safe()
        if (safe.risk != Risk.SAFE) return true
        if (paymentConfirmNeeded(safe, argText)) return true
        val lowerName = (safe.nameEn + " " + safe.name).lowercase(Locale.ROOT)
        if (DANGEROUS_KEYWORDS.any { it in lowerName }) return true
        val lowerArg = argText.lowercase(Locale.ROOT)
        return DANGEROUS_KEYWORDS.any { it in lowerArg }
    }

    private fun handleToolsCall(
        ctx: Context,
        id: Any?,
        params: JSONObject,
        activeBearer: String?
    ): JSONObject {
        val toolName = params.optString("name").trim()
        if (toolName.isBlank()) {
            return errJson(-32602, "Missing tool name", id)
        }
        val argsObj = params.optJSONObject("arguments") ?: JSONObject()

        if (toolName == CONFIRM_STATUS_TOOL) {
            val confirmId = argsObj.optString("confirm_id").trim()
            if (confirmId.isBlank()) {
                return mcpTextResult(id, "缺少 confirm_id", isError = true)
            }
            val pending = ApCommand.pendingConfirms(ctx).any { it.id == confirmId }
            val resolved = confirmResults[confirmId]
            val payload = when {
                resolved != null -> JSONObject()
                    .put("confirm_id", confirmId)
                    .put("status", resolved.status)
                    .put("ok", resolved.ok)
                    .put("message", redactSecret(resolved.message, activeBearer))
                pending -> JSONObject()
                    .put("confirm_id", confirmId)
                    .put("status", "pending_confirmation")
                    .put("ok", false)
                    .put("message", "仍在等待手机本机确认")
                else -> JSONObject()
                    .put("confirm_id", confirmId)
                    .put("status", "not_found_or_expired")
                    .put("ok", false)
                    .put("message", "确认单不存在或已过期")
            }
            return mcpTextResult(id, payload.toString(), isError = false)
        }

        val tool = availableExposedTools(ctx).firstOrNull { it.nameEn == toolName }
            ?: return errJson(-32602, "Tool not found or unavailable: $toolName", id)

        val argText = extractArgText(argsObj)

        if (requiresLocalConfirmation(tool, argText)) {
            val taskId = "mcp_" + UUID.randomUUID().toString().replace("-", "").take(16)
            val confirmId = runCatching {
                ApCommand.enqueueExternalConfirm(ctx, taskId, tool, argText)
            }.getOrNull()
            if (confirmId.isNullOrBlank()) {
                return mcpTextResult(
                    id,
                    "该操作属于需确认或写操作，本机确认机制当前不可用，已拒绝远程直接执行。",
                    isError = true
                )
            }
            confirmResults.remove(confirmId)
            val pendingPayload = JSONObject()
                .put("status", "pending_confirmation")
                .put("confirm_id", confirmId)
                .put("tool", tool.nameEn)
                .put("message", "已提交 AP 本机确认，请用户在手机端确认执行或取消；未获批准前不会执行。")
            return mcpTextResult(id, pendingPayload.toString(), isError = false)
        }

        return try {
            val outcome = ToolPipeline.runSingle(ctx, tool, argText, Stop.token())
            val safeText = redactSecret(outcome.text.take(16_000), activeBearer)
            mcpTextResult(id, safeText, isError = !outcome.ok)
        } catch (e: Exception) {
            AppLog.swallowed("MuseMcpServer.call", e)
            val safeMsg = redactSecret((e.message ?: e.javaClass.simpleName).take(200), activeBearer)
            mcpTextResult(id, "工具执行失败：$safeMsg", isError = true)
        }
    }

    private fun extractArgText(argsObj: JSONObject): String {
        if (argsObj.length() == 0) return ""
        val single = argsObj.optString("text", "")
            .ifBlank { argsObj.optString("query", "") }
            .ifBlank { argsObj.optString("arg", "") }
        return if (argsObj.length() == 1 && single.isNotBlank()) single else argsObj.toString()
    }

    private fun pruneConfirmResults() {
        val now = System.currentTimeMillis()
        val cutoff = now - 30 * 60_000L
        confirmResults.entries.removeIf { it.value.updatedAtMs < cutoff }
    }

    private fun mcpTextResult(id: Any?, text: String, isError: Boolean): JSONObject = okJson(
        id,
        JSONObject()
            .put("isError", isError)
            .put(
                "content",
                JSONArray().put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", text)
                )
            )
    )

    private fun okJson(id: Any?, result: JSONObject): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put("result", result)

    private fun errJson(code: Int, message: String, id: Any? = null): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put(
            "error",
            JSONObject()
                .put("code", code)
                .put("message", message)
        )

    private fun writeUnauthorized(output: BufferedOutputStream, message: String) {
        val body = errJson(-32001, message).toString().toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 401 Unauthorized\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("WWW-Authenticate: Bearer realm=\"AperioLite MCP\"\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("Content-Length: ").append(body.size).append("\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun writeJson(
        output: BufferedOutputStream,
        status: Int,
        reason: String,
        json: JSONObject,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val body = json.toString().toByteArray(StandardCharsets.UTF_8)
        writeRaw(output, status, reason, body, "application/json; charset=utf-8", extraHeaders)
    }

    private fun writeRaw(
        output: BufferedOutputStream,
        status: Int,
        reason: String,
        body: ByteArray,
        contentType: String = "application/octet-stream",
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Cache-Control: no-store\r\n")
            for ((k, v) in extraHeaders) {
                append(k).append(": ").append(v).append("\r\n")
            }
            append("Connection: close\r\n")
            append("Content-Length: ").append(body.size).append("\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }

    private fun readLineLimited(input: BufferedInputStream, maxBytes: Int): String? {
        val buf = ByteArrayOutputStream()
        var b: Int
        while (true) {
            b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (buf.size() >= maxBytes) return null
                buf.write(b)
            }
        }
        return buf.toString("UTF-8")
    }

    private fun readExact(input: BufferedInputStream, length: Int): ByteArray? {
        if (length == 0) return ByteArray(0)
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(out, offset, length - offset)
            if (n <= 0) return null
            offset += n
        }
        return out
    }
}
