package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import org.json.JSONObject

/**
 * 将最近一次成功验证发现的 MCP tools/list 结果注册为真正的 Agent 工具。
 * 服务器/工具名称全部命名空间化；每次执行仍回到 McpManager 做服务器、
 * 验证时间、工具清单和目标地址检查。远端 schema/description 均视为不可信数据。
 */
internal object McpDynamicTools {
    private const val PREFIX = "mcp_server_"

    /**
     * Muse 不是全局默认工具：仅当本轮用户明确点了 Muse 委派入口/明确说委派给 Muse，
     * 才把它的 MCP 工具暴露给本轮 Agent。普通聊天、浮点、唤醒、工作流不会误触发。
     */
    internal fun filterMuseForRequest(
        tools: List<Tool>,
        request: String,
        allowExplicitDelegation: Boolean = true
    ): List<Tool> {
        // 主聊天入口实际填入的是“请将以下任务明确委派给 Muse 执行：”；
        // 必须按完整入口文案识别，否则入口看起来可点，实际却拿不到远程工具。
        val normalized = request.replace(" ", "").replace("：", ":")
        val explicit = allowExplicitDelegation && listOf(
            "委派给Muse", "委托给Muse", "交给Muse执行",
            "让Muse执行", "请Muse执行", "Muse任务代理",
            "请将以下任务明确委派给Muse执行",
            "请将接下来的任务明确委派给Muse执行"
        ).any { it in normalized }
        return tools.filterNot { tool ->
            tool.name.contains(MuseMcpTokenStore.SERVER_NAME) && !explicit
        }
    }

    /**
     * 只接收 Agent-VScreen look 的 MCP image block；不把其他 MCP 服务
     * 的任意图片塞进设备画面上下文。MIME 与 Base64 长度均做白名单校验。
     */
    internal fun secondaryScreenImageDataUri(
        serverName: String,
        toolName: String,
        mimeType: String,
        data: String
    ): String? {
        val isLookTool = toolName.equals("look", ignoreCase = true) ||
            toolName.equals("vscreen_look", ignoreCase = true)
        if (!serverName.equals(AgentVScreenIntegration.SERVER_NAME, ignoreCase = true) ||
            !isLookTool) return null
        val mime = mimeType.trim().lowercase()
        if (mime !in setOf("image/png", "image/jpeg", "image/webp")) return null
        val compact = data.filterNot { it.isWhitespace() }
        if (compact.isBlank() || compact.length > 6 * 1024 * 1024 ||
            compact.length % 4 == 1 ||
            !compact.matches(Regex("[A-Za-z0-9+/]*={0,2}"))) return null
        // Some MCP servers omit Base64 padding; normalize it before building
        // the data URI instead of rejecting an otherwise valid image block.
        val encoded = compact + when (compact.length % 4) {
            2 -> "=="
            3 -> "="
            else -> ""
        }
        val decodedBytes = encoded.length.toLong() * 3L / 4L -
            when {
                encoded.endsWith("==") -> 2L
                encoded.endsWith("=") -> 1L
                else -> 0L
            }
        if (decodedBytes <= 0L || decodedBytes > 4L * 1024 * 1024) return null
        return "data:$mime;base64,$encoded"
    }

    /** 非主聊天入口（光点/唤醒）始终不暴露 Muse，保证 AP 自身模型默认行为。 */
    internal fun withoutMuse(tools: List<Tool>): List<Tool> =
        tools.filterNot { it.name.contains(MuseMcpTokenStore.SERVER_NAME) }

    @Synchronized
    fun clear() {
        PluginRegistry.manifests()
            .filter { it.id.startsWith(PREFIX) && it.source == "MCP远程" }
            .forEach { PluginRegistry.unregister(it.id) }
        PluginRegistry.replaceDeclaredMcpManifests(emptyList())
    }

    @Synchronized
    fun sync(ctx: Context, hostVersionCode: Int) {
        // 动态目录由 MCP 服务器开关与验证状态决定；先记录用户对每个
        // 已存在工具包的启用选择，再移除旧快照并从本地验证缓存重建。
        // 刷新不能把用户手动关闭的 MCP 工具包重新打开。
        val previousEnabled = PluginRegistry.manifests()
            .filter { it.id.startsWith(PREFIX) && it.source == "MCP远程" }
            .associate { it.id to PluginRegistry.isEnabled(it.id) }
        // 插件页的手动关闭状态是持久化设置，不能只依赖内存快照；
        // 应用重启后第一次重建动态 MCP 包也必须尊重该状态。
        val manuallyDisabled = Store(ctx).pluginDisabled()
        PluginRegistry.manifests()
            .filter { it.id.startsWith(PREFIX) && it.source == "MCP远程" }
            .forEach { PluginRegistry.unregister(it.id) }

        val declaredMcp = mutableListOf<PluginManifest>()
        // Keep last-known tools in the Agent catalogue during temporary
        // server outages. Actual invocation is still gated by McpManager.call.
        McpManager.listServers(ctx).filter { server ->
            server.enabled
        }.forEach { server ->
            val tools = McpManager.cachedTools(ctx, server.name)
            if (tools.isEmpty()) return@forEach
            val packId = packIdFor(server.name)
            val plugin = object : Plugin {
                override val name: String = "MCP · " + server.name.take(40)
                override fun tools(): List<Tool> = tools.map { remote ->
                    McpDynamicTool(server.name, remote)
                }
            }
            val manifest = PluginManifest(
                id = packId,
                name = "MCP · " + server.name.take(40),
                version = "1.0.0",
                apiVersion = 1,
                minHostVersionCode = 1,
                permissions = listOf("调用已验证的远程 MCP 工具"),
                description = "来自已验证 MCP 服务器「" +
                    server.name.take(40) + "」的动态工具目录",
                source = "MCP远程"
            )
            declaredMcp += manifest
            val result = PluginRegistry.register(manifest, plugin, hostVersionCode)
            if (result.ok || "已注册" in result.text) {
                val enabled = enabledAfterRefresh(
                    wasPreviouslyRegistered = packId in previousEnabled,
                    wasPreviouslyEnabled = previousEnabled[packId] == true,
                    isPersistentlyDisabled = packId in manuallyDisabled
                )
                PluginRegistry.setEnabled(packId, enabled)
            }
        }
        // 失败的远端包也进入声明目录，self_manifest 才能显示失败原因。
        PluginRegistry.replaceDeclaredMcpManifests(declaredMcp)
    }

    /** MCP 包 ID 由服务器名称稳定生成；改名时用于迁移用户开关。 */
    internal fun packIdFor(serverName: String): String =
        PREFIX + slug(serverName, 28) + "_" + stableSuffix(serverName)

    internal fun carryManualDisableOnRename(
        oldPackId: String,
        newPackId: String,
        disabledIds: Set<String>
    ): Boolean = oldPackId != newPackId && oldPackId in disabledIds

    /** 首次发现的服务器按原默认启用；后续目录刷新严格保留用户开关。 */
    internal fun enabledAfterRefresh(
        wasPreviouslyRegistered: Boolean,
        wasPreviouslyEnabled: Boolean,
        isPersistentlyDisabled: Boolean = false
    ): Boolean = !isPersistentlyDisabled &&
        (!wasPreviouslyRegistered || wasPreviouslyEnabled)

    internal fun toolNameFor(serverName: String, remoteName: String): String {
        val prefix = "mcp_" + slug(serverName, 18) + "_"
        val suffix = "_" + stableSuffix(serverName + "|" + remoteName)
        val remote = slug(remoteName, (64 - prefix.length - suffix.length)
            .coerceAtLeast(1))
        return (prefix + remote + suffix).take(64)
    }

    internal fun safeInputSchema(raw: String): String =
        safeInputSchemaOrNull(raw) ?: EMPTY_SCHEMA

    /**
     * 远端 Schema 白名单化。跳过单个不支持字段、危险默认值和非数值边界，
     * 但遇到整体预算/深度超限时拒绝整份定义，绝不静默截断 JSON。
     */
    internal fun safeInputSchemaOrNull(raw: String): String? {
        if (raw.length > McpManager.MAX_INPUT_SCHEMA_CHARS) return null
        return runCatching {
            fun exceedsSchemaDepth(node: JSONObject, depth: Int): Boolean {
                if (depth > 8) return true
                val props = node.optJSONObject("properties")
                if (props != null) {
                    val keys = props.keys()
                    while (keys.hasNext()) {
                        val child = props.optJSONObject(keys.next()) ?: continue
                        if (exceedsSchemaDepth(child, depth + 1)) return true
                    }
                }
                val items = node.optJSONObject("items")
                if (items != null && exceedsSchemaDepth(items, depth + 1)) return true
                val alternatives = node.optJSONArray("oneOf")
                if (alternatives != null) {
                    if (alternatives.length() !in 1..4) return true
                    for (i in 0 until alternatives.length()) {
                        val alternative = alternatives.optJSONObject(i) ?: return true
                        if (exceedsSchemaDepth(alternative, depth + 1)) return true
                    }
                }
                return false
            }
            val source = JSONObject(raw)
            if (exceedsSchemaDepth(source, 0)) return null
            fun sanitizeNode(node: JSONObject, depth: Int): JSONObject? {
                if (depth > 8) return null
                // Agent-VScreen uses oneOf<string, array<string>> for repeatable
                // command flags. Normalize that safe, narrow union to array<string>:
                // its argv adapter accepts JSON arrays and AP validates arrays natively.
                val alternatives = node.optJSONArray("oneOf")
                if (alternatives != null) {
                    if (alternatives.length() != 2) return null
                    val first = alternatives.optJSONObject(0) ?: return null
                    val second = alternatives.optJSONObject(1) ?: return null
                    val candidates = listOf(first, second)
                    val scalar = candidates.singleOrNull { it.optString("type") == "string" }
                    val array = candidates.singleOrNull {
                        it.optString("type") == "array" &&
                            it.optJSONObject("items")?.optString("type") == "string"
                    }
                    if (scalar == null || array == null) return null
                    val out = JSONObject()
                        .put("type", "array")
                        .put("items", JSONObject().put("type", "string"))
                    McpManager.sanitizeToolDescription(node.optString("description"))
                        .take(240).takeIf { it.isNotBlank() }
                        ?.let { out.put("description", it) }
                    return out
                }
                val declaredType = node.optString("type")
                val type = when {
                    declaredType in setOf("object", "string", "number", "integer", "boolean", "array") -> declaredType
                    declaredType.isBlank() && (node.has("properties") || node.has("required")) -> "object"
                    else -> return null
                }
                val out = JSONObject().put("type", type)
                McpManager.sanitizeToolDescription(node.optString("description"))
                    .take(240).takeIf { it.isNotBlank() }
                    ?.let { out.put("description", it) }
                node.optString("format")
                    .takeIf { it in setOf("date", "date-time", "time", "uri", "email") }
                    ?.let { out.put("format", it) }
                for (bound in listOf("minimum", "maximum")) {
                    val value = node.opt(bound)
                    if (value is Number && value.toDouble().isFinite())
                        out.put(bound, value)
                }
                if (node.has("default") && !node.isNull("default")) {
                    when (val value = node.opt("default")) {
                        is String -> if (value.length <= 240) out.put("default", value)
                        is Boolean -> out.put("default", value)
                        is Number -> if (value.toDouble().isFinite()) out.put("default", value)
                    }
                }
                val enum = node.optJSONArray("enum")
                if (enum != null) {
                    if (enum.length() !in 1..128) return null
                    val safeEnum = JSONArray()
                    for (i in 0 until enum.length()) {
                        when (val item = enum.opt(i)) {
                            is String -> if (item.length <= 1024) safeEnum.put(item) else return null
                            is Boolean -> safeEnum.put(item)
                            is Number -> if (item.toDouble().isFinite()) safeEnum.put(item) else return null
                            else -> return null
                        }
                    }
                    out.put("enum", safeEnum)
                }
                if (type == "object") {
                    val props = node.optJSONObject("properties")
                    val safeProps = JSONObject()
                    if (props != null) {
                        if (props.length() > 128) return null
                        val keys = props.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            if (key.isBlank() || key.length > 128 || key.any { it.isISOControl() })
                                return null
                            val child = props.optJSONObject(key) ?: continue
                            val safeChild = sanitizeNode(child, depth + 1) ?: continue
                            safeProps.put(key, safeChild)
                        }
                    }
                    out.put("properties", safeProps)
                    val required = JSONArray()
                    node.optJSONArray("required")?.let { arr ->
                        if (arr.length() > 128) return null
                        for (i in 0 until arr.length()) {
                            val key = arr.optString(i)
                            // A required field whose schema was dropped cannot safely
                            // become optional. Reject this tool definition instead of
                            // silently changing the remote contract presented to the model.
                            if (key.isBlank() || !safeProps.has(key)) return null
                            required.put(key)
                        }
                    }
                    if (required.length() > 0 || node.has("required"))
                        out.put("required", required)
                    out.put("additionalProperties", false)
                } else if (type == "array") {
                    val items = node.optJSONObject("items")
                    val safeItems = items?.let { sanitizeNode(it, depth + 1) }
                    if (safeItems == null) return null
                    out.put("items", safeItems)
                }
                return out
            }
            val root = sanitizeNode(JSONObject(raw), 0)
                ?.takeIf { it.optString("type") == "object" }
                ?: return null
            root.toString().takeIf {
                it.length <= McpManager.MAX_INPUT_SCHEMA_CHARS
            }
        }.getOrNull()
    }

    private fun slug(raw: String, max: Int): String =
        raw.lowercase().replace(Regex("[^a-z0-9]+"), "_")
            .trim('_').take(max).ifBlank { "tool" }

    private fun stableSuffix(raw: String): String =
        raw.hashCode().toUInt().toString(16).takeLast(8).padStart(8, '0')

    private const val EMPTY_SCHEMA =
        """{"type":"object","properties":{},"required":[]}"""
}

private class McpDynamicTool(
    private val serverName: String,
    private val remote: McpManager.McpToolInfo
) : Tool {
    private val safeRemoteLabel = McpManager.sanitizeToolDescription(remote.name)
        .ifBlank { "远程工具" }.take(60)
    override val name: String = "MCP · " + serverName.take(24) +
        " · " + safeRemoteLabel.take(32)
    override val nameEn: String =
        McpDynamicTools.toolNameFor(serverName, remote.name)
    override val description: String =
        "通过已验证的 MCP 服务器「" + serverName.take(40) +
            "」调用远程工具「" + safeRemoteLabel + "」。" +
            (if (serverName == MuseMcpTokenStore.SERVER_NAME) "仅当用户明确要求委派任务给 Muse 时才调用；普通聊天、常规消息发送和悬浮光点不得路由到 Muse。危险、付款、删除或外部写入操作必须经过 AP 确认。" else "") +
            remote.description.take(200) +
            if (serverName.equals(AgentVScreenIntegration.SERVER_NAME, ignoreCase = true)) {
                if (remote.name.equals("look", ignoreCase = true) ||
                    remote.name.equals("vscreen_look", ignoreCase = true))
                    " 副屏画面核对专用工具：需要查看/核对副屏当前画面时必须调用本工具（look）；" +
                        "严禁用 Android 主屏的 screen、screenshot、screen_elements 或其他主屏截图工具替代，" +
                        "也不得根据主屏内容推断副屏状态。若本工具未发现、调用失败或没有返回可读画面，必须明确说明无法核对，不能报已验证。"
                else
                    " 副屏用法：核对副屏当前画面必须调用同服务器的 look，绝不能读取主屏代替；" +
                        "连续步骤合并到一次 act 并用 until 核对结果；超时或结果不明先 look，不要直接重做；" +
                        "任务完成后执行 done 释放副屏。"
            } else ""
    override val paramsSchema: String =
        McpDynamicTools.safeInputSchema(remote.inputSchemaJson)
    override val risk: Risk =
        if (remote.readOnlyHint && serverName.equals(AgentVScreenIntegration.SERVER_NAME, ignoreCase = true)) {
            Risk.SAFE
        } else {
            Risk.CONFIRM
        }

    override fun match(text: String): Boolean = false
    override fun describe(text: String): String =
        "调用 MCP「" + serverName.take(40) + "」的工具「" +
            safeRemoteLabel + "」"
    override fun run(ctx: Context, text: String): ToolResult =
        ToolResult(false, "此 MCP 工具需要 Agent 提供符合 schema 的结构化参数，未执行。")

    override fun runTyped(ctx: Context, call: ToolCallRequest): ToolOutcome {
        if (Stop.shouldAbort()) return ToolOutcome.Cancelled("已停止，MCP工具未执行")
        val issues = call.args.validate(typedArgSpecs())
        if (issues.isNotEmpty()) return ToolOutcome.Refused(
            "MCP工具参数不符合要求：" + issues.take(4).joinToString("；") { (it.field + ": " + it.expected) }
        )
        return try {
            val result = McpManager.call(
                ctx, serverName, "tools/call",
                JSONObject().put("name", remote.name)
                    .put("arguments", call.args.toJSONObject())
            )
            val content = result.optJSONArray("content")
            var imageCount = 0
            var secondaryScreenImageDataUri = ""
            val summary = if (content == null) result.toString() else
                (0 until content.length()).mapNotNull { i ->
                    val block = content.optJSONObject(i) ?: return@mapNotNull null
                    when (block.optString("type")) {
                        "image" -> {
                            imageCount++
                            if (secondaryScreenImageDataUri.isBlank()) {
                                secondaryScreenImageDataUri =
                                    McpDynamicTools.secondaryScreenImageDataUri(
                                        serverName, remote.name,
                                        block.optString("mimeType"),
                                        block.optString("data")
                                    ).orEmpty()
                            }
                            null
                        }
                        "resource" -> {
                            val resource = block.optJSONObject("resource") ?: JSONObject()
                            val text = resource.optString("text")
                            val uri = resource.optString("uri")
                            when {
                                text.isNotBlank() -> "资源「" + uri.take(180) + "」：\n" + text
                                uri.isNotBlank() -> "远端返回资源引用：" + uri.take(300) + "（" + resource.optString("mimeType").take(80) + "）"
                                else -> null
                            }
                        }
                        "resource_link" -> block.optString("uri").takeIf { it.isNotBlank() }?.let { "远端文件/资源链接：" + it.take(300) }
                        else -> block.optString("text").takeIf { it.isNotBlank() }
                    }
                }.joinToString("\n")
            // 副屏的错误提示排在回复末尾，截断时头尾都保留
            fun clip(s: String, max: Int): String =
                if (s.length <= max) s
                else s.take(max * 6 / 10) + "\n…（中间省略）…\n" + s.takeLast(max * 4 / 10 - 12)
            val imageNote = when {
                secondaryScreenImageDataUri.isNotBlank() ->
                    "\n（Agent-VScreen 副屏截图已附入下一轮视觉输入；必须使用支持看图的模型核对，不得用主屏画面替代）"
                imageCount > 0 ->
                    "\n（远端返回 $imageCount 张图片，但不是可安全识别的副屏 look 图；本轮仅能依据文字结果判断）"
                else -> ""
            }
            if (result.optBoolean("isError")) ToolOutcome.Failure(
                "MCP工具「" + safeRemoteLabel + "」执行失败：" +
                    clip(summary.ifBlank { "远端返回错误" }, 5000) + imageNote,
                retryable = false
            ) else ToolOutcome.Success(
                "MCP工具「" + safeRemoteLabel + "」结果：" +
                    clip(summary.ifBlank { if (imageCount > 0) "（远端仅返回图片）" else "（远端未返回文本内容）" },
                        (6000 - imageNote.length).coerceAtLeast(1000)) + imageNote,
                data = if (secondaryScreenImageDataUri.isNotBlank())
                    ToolArgs.of(
                        "image_data_uri" to secondaryScreenImageDataUri,
                        "image_source" to "Agent-VScreen 副屏画面"
                    )
                else ToolArgs.EMPTY
            )
        } catch (e: Exception) {
            ToolOutcome.Failure(
                "MCP工具调用被安全检查拒绝或执行失败：" +
                    (e.message ?: "未知错误").take(300) +
                    "。操作可能已经执行，重试前先查看当前画面确认。",
                retryable = false
            )
        }
    }
}
