package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppExecutors

import com.xlm.aperiolite.core.AppLog

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexMcpStdio1 by lazy { Regex("\\s+") }

/**
 * MCP stdio 客户端纯逻辑层（零 Android 依赖，可本地实编实跑单测）。
 *
 * 按 MCP 官方规范 stdio transport：客户端把 server 当子进程拉起，
 * stdin/stdout 上逐行交换 JSON-RPC 2.0（newline-delimited，
 * 消息内不许有裸换行），日志走 stderr。生命周期：
 * initialize 请求 → notifications/initialized 通知 → tools/list /
 * tools/call。协议版本与现有 streamable HTTP 客户端一致用
 * 2024-11-05（兼容面最广），server 回什么版本就认什么并明说。
 *
 * 这里只管编解码/分帧/会话/配置解析；进程怎么拉起（本机 sh /
 * 根 su / Shizuku newProcess）和配置存哪在 McpStdioTool.kt。
 * 命令只能来自用户明确配置后落盘的配置，调用时不接受现编命令。
 */

/** JSON 编解码错误（用户参数写错 / server 回了坏 JSON）。 */
internal class McpJsonException(message: String) : Exception(message)

/** stdio 传输/协议失败，message 是可直接给用户看的中文原因。 */
internal class McpStdioException(message: String) : Exception(message)

/**
 * 极小 JSON 编解码：对象→LinkedHashMap、数组→List、整数→Long、
 * 小数→Double。自己写而不是用 org.json，原因：分帧要保证出站
 * 严格单行、入站要有深度/长度上限防坏 server 撑爆内存，且纯
 * 逻辑能脱离 Android 本地实跑单测。深度封顶 64。
 */
internal object McpJson {
    private const val MAX_DEPTH = 64

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skipWs()
        val v = p.value(0)
        p.skipWs()
        if (!p.atEnd()) throw McpJsonException(
            "JSON 后面还有多余内容（第 " + (p.pos + 1) + " 字附近）")
        return v
    }

    fun stringify(value: Any?): String {
        val sb = StringBuilder()
        write(sb, value, 0)
        return sb.toString()
    }

    private fun write(sb: StringBuilder, v: Any?, depth: Int) {
        if (depth > MAX_DEPTH) throw McpJsonException("JSON 嵌套太深")
        when (v) {
            null -> sb.append("null")
            is String -> writeString(sb, v)
            is Boolean -> sb.append(if (v) "true" else "false")
            is Long, is Int, is Short, is Byte -> sb.append(v.toString())
            is Double -> {
                if (v.isNaN() || v.isInfinite())
                    throw McpJsonException("数字不是有限值，不能发给 MCP")
                // 整数值的小数写成整数，免得 server 收到 1.0 当浮点
                if (v == Math.floor(v) && Math.abs(v) < 9.0e15)
                    sb.append(v.toLong().toString())
                else sb.append(v.toString())
            }
            is Float -> write(sb, v.toDouble(), depth)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, item) in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    write(sb, item, depth + 1)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in v) {
                    if (!first) sb.append(',')
                    first = false
                    write(sb, item, depth + 1)
                }
                sb.append(']')
            }
            is Array<*> -> write(sb, v.toList(), depth)
            else -> throw McpJsonException(
                "这种值不能转成 JSON：" + v.javaClass.simpleName)
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c.code < 0x20)
                    sb.append("\\u%04x".format(c.code))
                else sb.append(c)
            }
        }
        sb.append('"')
    }

    private class Parser(private val s: String) {
        var pos = 0
        fun atEnd() = pos >= s.length
        fun skipWs() {
            while (pos < s.length && s[pos] in " \t\r\n") pos++
        }
        private fun err(what: String) = McpJsonException(
            what + "（第 " + (pos + 1) + " 字附近）")

        fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw err("JSON 嵌套太深")
            if (atEnd()) throw err("JSON 没写完")
            return when (s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                '-', in '0'..'9' -> number()
                else -> throw err("JSON 这里不该出现「" + s[pos] + "」")
            }
        }

        private fun literal(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) throw err("JSON 写法不对")
            pos += word.length
            return v
        }

        private fun obj(depth: Int): Map<String, Any?> {
            pos++ // {
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (!atEnd() && s[pos] == '}') { pos++; return out }
            while (true) {
                skipWs()
                if (atEnd() || s[pos] != '"') throw err("对象键必须是字符串")
                val key = string()
                skipWs()
                if (atEnd() || s[pos] != ':') throw err("对象键后面缺冒号")
                pos++
                skipWs()
                out[key] = value(depth + 1)
                skipWs()
                if (atEnd()) throw err("对象没写完")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return out }
                    else -> throw err("对象里缺逗号")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            pos++ // [
            val out = mutableListOf<Any?>()
            skipWs()
            if (!atEnd() && s[pos] == ']') { pos++; return out }
            while (true) {
                skipWs()
                out += value(depth + 1)
                skipWs()
                if (atEnd()) throw err("数组没写完")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return out }
                    else -> throw err("数组里缺逗号")
                }
            }
        }

        private fun string(): String {
            pos++ // 开引号
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) throw err("字符串没写完")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (atEnd()) throw err("转义没写完")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> sb.append(unicodeEscape())
                            else -> throw err("不认识的转义 \\" + e)
                        }
                    }
                    c.code < 0x20 -> throw err("字符串里有裸控制字符")
                    else -> sb.append(c)
                }
            }
        }

        private fun unicodeEscape(): String {
            fun hex4(): Int {
                if (pos + 4 > s.length) throw err("\\u 转义没写完")
                var v = 0
                repeat(4) {
                    val d = s[pos++].digitToIntOrNull(16)
                        ?: throw err("\\u 后面必须是十六进制")
                    v = v * 16 + d
                }
                return v
            }
            val first = hex4()
            // 高代理后面跟 \u 低代理才拼成一个字，孤代理原样保留
            if (first in 0xD800..0xDBFF && pos + 6 <= s.length &&
                s[pos] == '\\' && s[pos + 1] == 'u') {
                val save = pos
                pos += 2
                val second = hex4()
                if (second in 0xDC00..0xDFFF)
                    return String(Character.toChars(
                        0x10000 + ((first - 0xD800) shl 10) +
                            (second - 0xDC00)))
                pos = save
            }
            return first.toChar().toString()
        }

        private fun number(): Any {
            val start = pos
            if (s[pos] == '-') pos++
            while (!atEnd() && s[pos].isDigit()) pos++
            var isDouble = false
            if (!atEnd() && s[pos] == '.') {
                isDouble = true; pos++
                if (atEnd() || !s[pos].isDigit()) throw err("小数没写完")
                while (!atEnd() && s[pos].isDigit()) pos++
            }
            if (!atEnd() && (s[pos] == 'e' || s[pos] == 'E')) {
                isDouble = true; pos++
                if (!atEnd() && (s[pos] == '+' || s[pos] == '-')) pos++
                if (atEnd() || !s[pos].isDigit()) throw err("指数没写完")
                while (!atEnd() && s[pos].isDigit()) pos++
            }
            val raw = s.substring(start, pos)
            if (raw == "-") throw err("数字没写完")
            return if (isDouble) raw.toDoubleOrNull()
                ?: throw err("数字写错了")
            else raw.toLongOrNull() ?: raw.toDoubleOrNull()
                ?: throw err("数字写错了")
        }
    }
}

/**
 * stdio 分帧：字节流按 \n 切行（容忍 \r\n），半行攒着等下个
 * 分片，一片多行逐行出。单行封顶（默认 4MB），超限抛错——
 * server 狂喷不换行不能把内存撑爆。空行也原样返回，由会话层
 * 跳过（规范不该有空行，但容忍比断连好）。
 */
internal class McpLineFramer(private val maxLineBytes: Int = 4 * 1024 * 1024) {
    private val buf = ByteArrayOutputStream()

    fun feed(chunk: ByteArray, off: Int = 0, len: Int = chunk.size)
        : List<String> {
        val lines = mutableListOf<String>()
        var i = off
        val end = off + len
        while (i < end) {
            var nl = i
            while (nl < end && chunk[nl] != '\n'.code.toByte()) nl++
            if (nl == end) {
                buf.write(chunk, i, end - i)
                if (buf.size() > maxLineBytes) throw McpStdioException(
                    "MCP 服务输出单行超过 " + (maxLineBytes / 1024 / 1024) +
                        "MB 没换行，不像 MCP 协议，已断开")
                break
            }
            buf.write(chunk, i, nl - i)
            if (buf.size() > maxLineBytes) throw McpStdioException(
                "MCP 服务输出单行超过 " + (maxLineBytes / 1024 / 1024) +
                    "MB，不像 MCP 协议，已断开")
            var bytes = buf.toByteArray()
            buf.reset()
            if (bytes.isNotEmpty() &&
                bytes[bytes.size - 1] == '\r'.code.toByte())
                bytes = bytes.copyOf(bytes.size - 1)
            lines += String(bytes, Charsets.UTF_8)
            i = nl + 1
        }
        return lines
    }

    fun pendingBytes(): Int = buf.size()

    /** EOF 时剩下的半行（诊断用，空返回 null）。 */
    fun finish(): String? {
        if (buf.size() == 0) return null
        val s = String(buf.toByteArray(), Charsets.UTF_8)
        buf.reset()
        return s.ifBlank { null }
    }
}

internal data class McpRpcError(
    val code: Long?, val message: String, val data: Any?
) {
    fun describe(): String = buildString {
        append(message.ifBlank { "server 没给错误说明" })
        if (code != null) append("（错误码 ").append(code).append("）")
        if (data != null) append("：")
            .append(McpJson.stringify(data).take(300))
    }
}

internal sealed interface McpMessage {
    data class Response(
        val id: Any, val result: Any?, val error: McpRpcError?
    ) : McpMessage
    data class Notification(
        val method: String, val params: Any?
    ) : McpMessage
    data class ServerRequest(
        val id: Any, val method: String, val params: Any?
    ) : McpMessage
    data class Invalid(
        val reason: String, val rawPreview: String
    ) : McpMessage
}

/** 一行 stdout → JSON-RPC 消息。坏行不抛错，归 Invalid 由会话层计数明说。 */
internal fun parseMcpMessage(line: String): McpMessage {
    val raw = line.trim()
    if (raw.isEmpty()) return McpMessage.Invalid("空行", "")
    val parsed = try {
        McpJson.parse(raw)
    } catch (e: McpJsonException) {
        return McpMessage.Invalid(
            "不是 JSON（" + e.message + "）", raw.take(160))
    }
    if (parsed is List<*>) return McpMessage.Invalid(
        "收到批量数组，MCP 不用批量消息", raw.take(160))
    val obj = parsed as? Map<*, *>
        ?: return McpMessage.Invalid("不是 JSON 对象", raw.take(160))
    val version = obj["jsonrpc"]
    if (version != null && version != "2.0")
        return McpMessage.Invalid(
            "jsonrpc 版本不对：" + version, raw.take(160))
    val method = obj["method"] as? String
    val hasId = obj.containsKey("id")
    val id = obj["id"]
    if (method != null) {
        return if (hasId && id != null)
            McpMessage.ServerRequest(id, method, obj["params"])
        else McpMessage.Notification(method, obj["params"])
    }
    if (!hasId || id == null) {
        // JSON-RPC 解析错误响应 id 为 null：把错误说明带出来诊断
        val err = rpcErrorOf(obj["error"])
        return McpMessage.Invalid(
            if (err != null) "server 报协议错误：" + err.describe()
            else "响应缺 id", raw.take(160))
    }
    val error = rpcErrorOf(obj["error"])
    if (error == null && !obj.containsKey("result"))
        return McpMessage.Invalid(
            "响应既没 result 也没 error", raw.take(160))
    return McpMessage.Response(id, obj["result"], error)
}

private fun rpcErrorOf(v: Any?): McpRpcError? {
    val m = v as? Map<*, *> ?: return null
    return McpRpcError(
        code = (m["code"] as? Number)?.toLong(),
        message = (m["message"] as? String).orEmpty(),
        data = m["data"])
}

internal fun mcpRequestLine(id: Long, method: String, params: Any?): String {
    val obj = linkedMapOf<String, Any?>(
        "jsonrpc" to "2.0", "id" to id, "method" to method)
    if (params != null) obj["params"] = params
    return McpJson.stringify(obj)
}

internal fun mcpNotificationLine(method: String, params: Any?): String {
    val obj = linkedMapOf<String, Any?>(
        "jsonrpc" to "2.0", "method" to method)
    if (params != null) obj["params"] = params
    return McpJson.stringify(obj)
}

internal fun mcpResultLine(id: Any, result: Any?): String =
    McpJson.stringify(linkedMapOf<String, Any?>(
        "jsonrpc" to "2.0", "id" to id, "result" to result))

internal fun mcpErrorLine(id: Any, code: Long, message: String): String =
    McpJson.stringify(linkedMapOf<String, Any?>(
        "jsonrpc" to "2.0", "id" to id,
        "error" to linkedMapOf<String, Any?>(
            "code" to code, "message" to message)))

/* ================= 配置 ================= */

internal enum class McpStdioChannel(val label: String) {
    AUTO("自动"), ROOT("根"), SHIZUKU("Shizuku"), BUILTIN("本机")
}

internal data class McpStdioServer(
    val name: String,
    val command: String,
    val channel: McpStdioChannel = McpStdioChannel.AUTO,
    val cwd: String = "",
    val enabled: Boolean = true
) {
    /** 配置指纹：变了就重启会话，不拿旧进程冒充新配置。 */
    fun fingerprint(): String =
        name + "\u0000" + command + "\u0000" + channel.name + "\u0000" + cwd
}

internal fun mcpStdioServersToJson(list: List<McpStdioServer>): String =
    McpJson.stringify(list.map {
        linkedMapOf<String, Any?>(
            "name" to it.name, "command" to it.command,
            "channel" to it.channel.name, "cwd" to it.cwd,
            "enabled" to it.enabled)
    })

/** 配置损坏抛错明说，调用方不许拿空表覆盖了事。 */
internal fun mcpStdioServersFromJson(raw: String): List<McpStdioServer> {
    if (raw.isBlank()) return emptyList()
    val parsed = McpJson.parse(raw)
    val arr = parsed as? List<*>
        ?: throw McpJsonException("本地MCP配置不是数组")
    return arr.mapNotNull { item ->
        val m = item as? Map<*, *> ?: return@mapNotNull null
        val name = (m["name"] as? String).orEmpty()
        val command = (m["command"] as? String).orEmpty()
        if (name.isBlank() || command.isBlank()) return@mapNotNull null
        McpStdioServer(
            name = name, command = command,
            channel = runCatching {
                McpStdioChannel.valueOf(
                    (m["channel"] as? String).orEmpty())
            }.getOrDefault(McpStdioChannel.AUTO),
            cwd = (m["cwd"] as? String).orEmpty(),
            enabled = m["enabled"] as? Boolean ?: true)
    }
}

internal enum class McpStdioAction {
    ADD, LIST, TOOLS, CALL, DELETE, STOP, TEST, ENABLE, DISABLE, HELP
}

/** 意图分类：顺序即优先级（删除/停用别被「工具」抢，调用别被清单抢）。 */
internal fun classifyMcpStdioAction(text: String): McpStdioAction {
    val t = text.trim()
    return when {
        listOf("怎么用", "用法", "帮助", "help").any { it in t } &&
            "添加" !in t && "调用" !in t -> McpStdioAction.HELP
        listOf("添加", "新建", "新增").any { it in t } ->
            McpStdioAction.ADD
        listOf("删除", "移除", "去掉").any { it in t } ->
            McpStdioAction.DELETE
        listOf("停用", "禁用").any { it in t } -> McpStdioAction.DISABLE
        "启用" in t -> McpStdioAction.ENABLE
        listOf("停止", "停掉", "关掉", "关闭").any { it in t } ->
            McpStdioAction.STOP
        "调用" in t -> McpStdioAction.CALL
        listOf("测试", "验活", "检查连接", "连一下").any { it in t } ->
            McpStdioAction.TEST
        "工具" in t -> McpStdioAction.TOOLS
        listOf("列出", "有哪些", "查看", "清单", "列表").any { it in t } ->
            McpStdioAction.LIST
        else -> McpStdioAction.TOOLS
    }
}

internal data class McpStdioAddDraft(
    val server: McpStdioServer?, val error: String?
)

private val MCP_CMD_MARKER = Regex("命令\\s*[:：]")
private val MCP_CHANNEL_MARKER =
    Regex("通道\\s*[:：]\\s*([^\\s，,；;]+)")
private val MCP_CWD_MARKER = Regex("目录\\s*[:：]\\s*([^\\s，,；;]+)")

/**
 * 解析「添加本地MCP 名字 [通道：根|Shizuku|本机|自动] [目录：/路径]
 * 命令：<用户自己给的完整命令>」。命令必须带「命令：」标记——
 * 这是用户明确配置的证据形状，模型不许自创命令直接跑；
 * 没标记就明说格式，不猜。
 */
internal fun parseMcpStdioAdd(text: String): McpStdioAddDraft {
    val t = text.trim()
    val marker = MCP_CMD_MARKER.find(t)
        ?: return McpStdioAddDraft(null,
            "没找到「命令：」，未添加。格式：「添加本地MCP 名字 " +
                "命令：完整启动命令」，如「添加本地MCP 文件服务 " +
                "命令：sh /sdcard/Download/mcp-server.sh」。" +
                "命令只能由你明确给出，我不会自己编")
    var command = t.substring(marker.range.last + 1).trim()
    // 命令整体被「」或引号包住时剥掉一层
    if (command.length >= 2 &&
        ((command.first() == '「' && command.last() == '」') ||
            (command.first() == '"' && command.last() == '"') ||
            (command.first() == '\'' && command.last() == '\'')))
        command = command.substring(1, command.length - 1).trim()
    if (command.isBlank())
        return McpStdioAddDraft(null, "「命令：」后面是空的，未添加")
    if (command.length > 1500)
        return McpStdioAddDraft(null,
            "命令太长（" + command.length + " 字，上限 1500），未添加")
    if ('\n' in command)
        return McpStdioAddDraft(null,
            "命令只能写一行，未添加（多步先写成脚本文件再启动它）")

    var head = t.substring(0, marker.range.first)
    var channel = McpStdioChannel.AUTO
    MCP_CHANNEL_MARKER.find(head)?.let { m ->
        val raw = m.groupValues[1].trim().lowercase()
        channel = when (raw) {
            "自动", "auto" -> McpStdioChannel.AUTO
            "根", "root", "su" -> McpStdioChannel.ROOT
            "shizuku" -> McpStdioChannel.SHIZUKU
            "本机", "内置", "builtin", "应用" -> McpStdioChannel.BUILTIN
            "termux" -> return McpStdioAddDraft(null,
                "Termux 的外部命令接口不回传输出，没法做 stdio " +
                    "双向通信，未添加。要用 Termux 里的程序，" +
                    "走根通道直接启动它，如「添加本地MCP 名字 通道：根 " +
                    "命令：LD_LIBRARY_PATH=/data/data/com.termux/" +
                    "files/usr/lib /data/data/com.termux/files/usr/" +
                    "bin/python3 -u /sdcard/Download/server.py」")
            else -> return McpStdioAddDraft(null,
                "不认识通道「" + m.groupValues[1] +
                    "」，未添加。通道只能是：自动/根/Shizuku/本机")
        }
        head = head.removeRange(m.range)
    }
    var cwd = ""
    MCP_CWD_MARKER.find(head)?.let { m ->
        cwd = m.groupValues[1].trim()
        if (!cwd.startsWith("/"))
            return McpStdioAddDraft(null,
                "目录必须是绝对路径（如 /sdcard/Download），未添加")
        head = head.removeRange(m.range)
    }
    // 头部去掉动作词和 MCP 字样，剩下的第一个词是名字。
    // 「服务」只剥句首独立出现的那种（添加本地MCP服务 名字），
    // 名字本身带「服务」（文件服务）不能误伤
    var namePart = head
    listOf("添加", "新建", "新增", "本地", "MCP", "mcp", "Mcp",
        "stdio", "STDIO", "请", "帮我")
        .forEach { namePart = namePart.replace(it, " ") }
    namePart = namePart.trim()
    for (prefix in listOf("服务器 ", "服务 ")) {
        if (namePart.startsWith(prefix)) {
            namePart = namePart.removePrefix(prefix).trim()
            break
        }
    }
    val name = namePart.trim()
        .trim('「', '」', '：', ':', '，', ',', ' ')
        .split(cachedRegexMcpStdio1).firstOrNull().orEmpty()
    if (name.isBlank())
        return McpStdioAddDraft(null,
            "没说清给这个本地MCP起什么名字，未添加。" +
                "格式：「添加本地MCP 名字 命令：…」")
    if (name.length > 40)
        return McpStdioAddDraft(null, "名字太长（上限 40 字），未添加")
    return McpStdioAddDraft(
        McpStdioServer(name, command, channel, cwd, true), null)
}

/** 文本里提到的已配置服务名（长名优先，防短名是长名前缀时认错）。 */
internal fun mcpStdioServerNameIn(
    text: String, names: List<String>
): String? = names.filter { it.isNotBlank() && it in text }
    .maxByOrNull { it.length }

internal data class McpStdioCallDraft(
    val toolName: String,
    val args: Map<String, Any?>,
    val timeoutSec: Int?,
    val error: String?
)

private val MCP_TIMEOUT_MARKER = Regex("超时\\s*[:：]?\\s*(\\d+)\\s*秒")

/**
 * 解析「调用本地MCP 服务名 工具名 {JSON参数} [超时：N秒]」。
 * 只认已配置服务名之后的工具名和参数，不接受现编命令。
 */
internal fun parseMcpStdioCall(
    text: String, serverName: String
): McpStdioCallDraft {
    var rest = if (serverName in text)
        text.substringAfter(serverName).trim()
    else {
        // 只有一个服务时用户会省略服务名（调用本地MCP echo {}）：
        // 剥掉动作词，剩下就是工具名+参数
        var s = text.trim()
        listOf("调用", "本地", "MCP", "mcp", "Mcp", "stdio", "STDIO")
            .forEach { s = s.replace(it, " ") }
        s.trim()
    }
    if (rest.isEmpty())
        return McpStdioCallDraft("", emptyMap(), null,
            "没说清调用哪个工具，未调用")
    var timeoutSec: Int? = null
    MCP_TIMEOUT_MARKER.find(rest)?.let { m ->
        timeoutSec = m.groupValues[1].toIntOrNull()?.coerceIn(5, 600)
        rest = rest.removeRange(m.range).trim()
    }
    rest = rest.removePrefix("的工具").removePrefix("工具")
        .trim().trimStart('：', ':', ' ')
    val brace = rest.indexOf('{')
    val toolPart = if (brace >= 0) rest.substring(0, brace) else rest
    val toolName = toolPart.trim()
        .split(cachedRegexMcpStdio1).firstOrNull().orEmpty()
        .trim('「', '」', '：', ':')
    if (toolName.isBlank())
        return McpStdioCallDraft("", emptyMap(), timeoutSec,
            "没说清调用哪个工具。先说「本地MCP工具 " + serverName +
                "」看清单，再说「调用本地MCP " + serverName +
                " 工具名 {参数}」")
    if (toolName.length > 80 || toolName.any { it.isWhitespace() })
        return McpStdioCallDraft("", emptyMap(), timeoutSec,
            "工具名不对，未调用")
    if (brace < 0) {
        // 工具名后面还有散字又不是 JSON：不猜参数，明说
        val tail = toolPart.trim().substringAfter(toolName).trim()
        if (tail.isNotBlank())
            return McpStdioCallDraft(toolName, emptyMap(), timeoutSec,
                "参数要写成 JSON，如「调用本地MCP " + serverName + " " +
                    toolName + " {\\\"参数\\\":\\\"值\\\"}」，未调用")
        return McpStdioCallDraft(toolName, emptyMap(), timeoutSec, null)
    }
    val jsonText = rest.substring(brace).trim()
    val args = try {
        McpJson.parse(jsonText)
    } catch (e: McpJsonException) {
        return McpStdioCallDraft(toolName, emptyMap(), timeoutSec,
            "参数 JSON 写错了，未调用：" + e.message)
    }
    val map = args as? Map<*, *>
        ?: return McpStdioCallDraft(toolName, emptyMap(), timeoutSec,
            "参数必须是 JSON 对象 {…}，未调用")
    @Suppress("UNCHECKED_CAST")
    return McpStdioCallDraft(
        toolName, map as Map<String, Any?>, timeoutSec, null)
}

/* ================= 会话 ================= */

/** 一个已拉起的 server 进程（本机/根/Shizuku 三种实现共用形状）。 */
internal interface McpStdioProcess {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
    fun isAlive(): Boolean
    fun exitCodeOrNull(): Int?
    /** 温和结束（SIGTERM 级别）。 */
    fun destroyGraceful()
    /** 连子进程一起强杀。 */
    fun destroyTree()
}

internal data class McpToolInfo(
    val name: String,
    val description: String,
    val paramNames: List<String>,
    val requiredParams: List<String>
)

internal data class McpCallOutcome(val isError: Boolean, val text: String)

/**
 * 一条 stdio 会话：initialize 握手后长驻复用（npx/python 冷启动
 * 慢，每次重拉太费）。读线程分帧派发响应，stderr 单独攒尾巴
 * 诊断，绝不混进协议流。请求串行（工具执行本来全局串行），
 * 超时发 notifications/cancelled 并杀会话明说结果未知；
 * 进程中途死掉明说退出码+stderr 尾巴，不假成功、不自动重跑
 * tools/call（副作用未知）。
 */
internal class McpStdioSession(
    val server: McpStdioServer,
    private val process: McpStdioProcess,
    val channelLabel: String,
    private val shouldAbort: () -> Boolean = { false },
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    val startedAt: Long = nowMs()
    @Volatile var lastUsedAt: Long = startedAt
        private set
    @Volatile var protocolVersion: String = ""
        private set
    @Volatile var serverInfo: String = ""
        private set
    @Volatile private var closed = false
    @Volatile private var closeReason = ""
    private val nextId = AtomicLong(1)
    private val pending =
        ConcurrentHashMap<Long, CompletableFuture<McpMessage.Response>>()
    private val writeLock = Any()
    private val requestLock = ReentrantLock()
    private val notes = ArrayDeque<String>()
    private val stderrTail = StringBuilder()
    @Volatile private var invalidLines = 0
    @Volatile private var lastInvalid = ""
    private val readerDone = AtomicBoolean(false)

    val alive: Boolean get() = !closed && process.isAlive()

    fun start() {
        AppExecutors.newDaemonThread(
            "ap2-mcp-stdio-reader-" + server.name) { readLoop() }
            .apply { start() }
        AppExecutors.newDaemonThread(
            "ap2-mcp-stdio-stderr-" + server.name) { stderrLoop() }
            .apply { start() }
    }

    private fun readLoop() {
        val framer = McpLineFramer()
        val chunk = ByteArray(8192)
        try {
            while (true) {
                val n = process.stdout.read(chunk)
                if (n < 0) break
                if (n == 0) continue
                for (line in framer.feed(chunk, 0, n)) {
                    if (line.isBlank()) continue
                    dispatch(line)
                }
            }
            framer.finish()?.let { dispatch(it) }
        } catch (e: McpStdioException) {
            lastInvalid = e.message.orEmpty()
            if (!closed) closeReason = e.message.orEmpty()
            runCatching { process.destroyTree() }.onFailure { AppLog.swallowed("McpStdio", it) }
        } catch (apErr: Exception) { AppLog.swallowed("McpStdio", apErr);
            // 管道被关/进程被杀都会走到这，收尾统一在下面
        } finally {
            readerDone.set(true)
            val wasClosed = closed
            closed = true
            val code = process.exitCodeOrNull()
            val why = when {
                wasClosed && closeReason.isNotBlank() -> closeReason
                code != null -> "MCP服务「" + server.name +
                    "」进程已退出（退出码 " + code + "）"
                else -> "MCP服务「" + server.name + "」输出已断开"
            }
            failAllPending(why + stderrNote())
        }
    }

    private fun stderrLoop() {
        val chunk = ByteArray(4096)
        try {
            while (true) {
                val n = process.stderr.read(chunk)
                if (n < 0) break
                if (n == 0) continue
                val s = String(chunk, 0, n, Charsets.UTF_8)
                synchronized(stderrTail) {
                    stderrTail.append(s)
                    if (stderrTail.length > 8192)
                        stderrTail.delete(
                            0, stderrTail.length - 8192)
                }
            }
        } catch (e: Exception) { AppLog.swallowed("McpStdio", e) }
    }

    fun stderrNote(): String {
        val tail = synchronized(stderrTail) {
            stderrTail.toString().trim()
        }
        return if (tail.isBlank()) ""
        else "。服务日志尾巴：" + tail.takeLast(500)
    }

    private fun note(text: String) {
        synchronized(notes) {
            notes.addLast(text.take(300))
            while (notes.size > 30) notes.removeFirst()
        }
    }

    fun drainNotes(): List<String> = synchronized(notes) {
        val out = notes.toList(); notes.clear(); out
    }

    private fun dispatch(line: String) {
        when (val msg = parseMcpMessage(line)) {
            is McpMessage.Response -> {
                val id = (msg.id as? Number)?.toLong()
                val future = if (id != null) pending.remove(id) else null
                if (future != null) future.complete(msg)
                else note("收到对不上号的响应（id=" + msg.id +
                    "），已忽略")
            }
            is McpMessage.Notification -> {
                val params = msg.params as? Map<*, *>
                val detail = (params?.get("message") as? String)
                    ?: (params?.get("data") as? String)
                    ?: params?.let { McpJson.stringify(it).take(160) }
                    .orEmpty()
                note("服务通知 " + msg.method +
                    if (detail.isBlank()) "" else "：" + detail)
            }
            is McpMessage.ServerRequest -> {
                // 我们 capabilities 声明为空：ping 按规范回空结果，
                // roots 回空表，其余明说没声明此能力，不装懂
                when (msg.method) {
                    "ping" -> writeLine(mcpResultLine(
                        msg.id, emptyMap<String, Any?>()))
                    "roots/list" -> writeLine(mcpResultLine(msg.id,
                        mapOf("roots" to emptyList<Any?>())))
                    else -> {
                        writeLine(mcpErrorLine(msg.id, -32601,
                            "Aperio 未声明此能力：" + msg.method))
                        note("服务反过来请求 " + msg.method +
                            "，已回未声明此能力")
                    }
                }
            }
            is McpMessage.Invalid -> {
                invalidLines++
                lastInvalid = msg.reason +
                    if (msg.rawPreview.isBlank()) ""
                    else "：" + msg.rawPreview
                if (invalidLines <= 3)
                    note("服务往 stdout 写了非协议内容（" +
                        msg.reason + "），已忽略这一行")
            }
        }
    }

    private fun writeLine(line: String): Boolean {
        synchronized(writeLock) {
            return try {
                process.stdin.write(
                    (line + "\n").toByteArray(Charsets.UTF_8))
                process.stdin.flush()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun failAllPending(why: String) {
        val all = pending.values.toList()
        pending.clear()
        all.forEach {
            it.completeExceptionally(McpStdioException(why))
        }
    }

    fun initialize(timeoutMs: Long) {
        val result = request("initialize", linkedMapOf<String, Any?>(
            "protocolVersion" to "2024-11-05",
            "capabilities" to emptyMap<String, Any?>(),
            "clientInfo" to linkedMapOf<String, Any?>(
                "name" to "Aperio", "version" to "1.0")), timeoutMs)
        val map = result as? Map<*, *>
            ?: throw McpStdioException(
                "MCP服务「" + server.name + "」握手回的内容不对" +
                    stderrNote())
        protocolVersion =
            (map["protocolVersion"] as? String).orEmpty()
        val info = map["serverInfo"] as? Map<*, *>
        serverInfo = listOfNotNull(
            info?.get("name") as? String,
            info?.get("version") as? String)
            .joinToString(" ").trim()
        if (!writeLine(mcpNotificationLine(
                "notifications/initialized", null)))
            throw McpStdioException(
                "MCP服务「" + server.name + "」握手后断开" +
                    stderrNote())
        lastUsedAt = nowMs()
    }

    /**
     * 发一个请求等响应。失败一律抛 McpStdioException 明说：
     * server 报 error、超时（发取消通知+杀会话，结果未知）、
     * 进程死掉、用户停止。绝不返回假结果。
     */
    fun request(method: String, params: Any?, timeoutMs: Long): Any? {
        requestLock.withLock {
            if (closed || !process.isAlive()) throw McpStdioException(
                "MCP服务「" + server.name + "」没在运行" +
                    (if (closeReason.isBlank()) "" else "（" +
                        closeReason + "）") + stderrNote())
            val id = nextId.getAndIncrement()
            val future = CompletableFuture<McpMessage.Response>()
            pending[id] = future
            if (!writeLine(mcpRequestLine(id, method, params))) {
                pending.remove(id)
                throw McpStdioException(
                    "往 MCP服务「" + server.name +
                        "」写请求失败，进程可能已退出" + stderrNote())
            }
            lastUsedAt = nowMs()
            val deadline = nowMs() + timeoutMs
            try {
                while (true) {
                    if (shouldAbort()) {
                        pending.remove(id)
                        close("已停止")
                        throw McpStdioException(
                            "已停止，MCP「" + server.name +
                                "」未完成（服务进程已停）")
                    }
                    val remain = deadline - nowMs()
                    if (remain <= 0) throw TimeoutException()
                    try {
                        val resp = future.get(
                            minOf(remain, 200L), TimeUnit.MILLISECONDS)
                        lastUsedAt = nowMs()
                        resp.error?.let {
                            throw McpStdioException(
                                "MCP服务「" + server.name + "」报错：" +
                                    it.describe())
                        }
                        return resp.result
                    } catch (apErr: TimeoutException) { AppLog.swallowed("McpStdio", apErr);
                        // 切片等待：查停止/总时限后继续
                    }
                }
            } catch (e: TimeoutException) {
                pending.remove(id)
                // 按规范先发取消通知，再杀会话：状态已不可信，
                // 留着下次响应会串号。结果未知，明说不假成功
                writeLine(mcpNotificationLine(
                    "notifications/cancelled",
                    linkedMapOf<String, Any?>(
                        "requestId" to id,
                        "reason" to "client timeout")))
                close("超时")
                throw McpStdioException(
                    "MCP服务「" + server.name + "」" +
                        (timeoutMs / 1000) + " 秒没回 " + method +
                        "，已发取消并停掉服务进程，结果未知，未确认办成" +
                        stderrNote() +
                        if (invalidLines > 0)
                            "。期间收到 " + invalidLines +
                                " 行非协议输出，最后一条：" + lastInvalid
                        else "")
            } catch (e: ExecutionException) {
                throw (e.cause as? McpStdioException)
                    ?: McpStdioException(
                        "MCP服务「" + server.name + "」调用失败" +
                            stderrNote())
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                pending.remove(id)
                close("已停止")
                throw McpStdioException(
                    "已停止，MCP「" + server.name + "」未完成")
            }
        }
    }

    fun listTools(timeoutMs: Long): List<McpToolInfo> {
        val out = mutableListOf<McpToolInfo>()
        var cursor: String? = null
        var pages = 0
        while (pages < 20 && out.size < 500) {
            pages++
            val params = if (cursor == null)
                emptyMap<String, Any?>()
            else mapOf<String, Any?>("cursor" to cursor)
            val result = request("tools/list", params, timeoutMs)
            val map = result as? Map<*, *>
                ?: throw McpStdioException(
                    "MCP服务「" + server.name +
                        "」工具清单回的内容不对")
            val tools = map["tools"] as? List<*> ?: emptyList<Any?>()
            for (item in tools) {
                val t = item as? Map<*, *> ?: continue
                val name = (t["name"] as? String).orEmpty()
                if (name.isBlank()) continue
                val schema = t["inputSchema"] as? Map<*, *>
                val props = schema?.get("properties") as? Map<*, *>
                val required = (schema?.get("required") as? List<*>)
                    ?.filterIsInstance<String>().orEmpty()
                out += McpToolInfo(
                    name = name,
                    description = (t["description"] as? String)
                        .orEmpty(),
                    paramNames = props?.keys
                        ?.filterIsInstance<String>().orEmpty(),
                    requiredParams = required)
            }
            cursor = map["nextCursor"] as? String
            if (cursor.isNullOrBlank()) break
        }
        return out
    }

    fun callTool(
        toolName: String, args: Map<String, Any?>, timeoutMs: Long
    ): McpCallOutcome {
        val result = request("tools/call", linkedMapOf<String, Any?>(
            "name" to toolName, "arguments" to args), timeoutMs)
        val map = result as? Map<*, *>
            ?: return McpCallOutcome(false,
                "MCP工具「" + toolName + "」回的内容不对：" +
                    McpJson.stringify(result).take(500))
        val isError = map["isError"] as? Boolean ?: false
        val sb = StringBuilder()
        val content = map["content"] as? List<*>
        content?.forEach { item ->
            val c = item as? Map<*, *> ?: return@forEach
            when (c["type"] as? String) {
                "text" -> (c["text"] as? String)?.let {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(it)
                }
                "image", "audio" -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append("[服务回了").append(
                        if (c["type"] == "image") "图片" else "音频")
                        .append("内容（")
                        .append((c["mimeType"] as? String)
                            .orEmpty().ifBlank { "类型未说明" })
                        .append("），这里不展开二进制]")
                }
                "resource", "resource_link" -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    val res = c["resource"] as? Map<*, *>
                    val uri = (c["uri"] as? String)
                        ?: (res?.get("uri") as? String).orEmpty()
                    val text = res?.get("text") as? String
                    sb.append("[资源 ").append(uri).append("]")
                    if (!text.isNullOrBlank())
                        sb.append('\n').append(text)
                }
                else -> {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append("[服务回了 ").append(c["type"])
                        .append(" 类型内容，未展开]")
                }
            }
        }
        map["structuredContent"]?.let {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(McpJson.stringify(it).take(4000))
        }
        val text = sb.toString().trim()
        return McpCallOutcome(isError, text.ifBlank {
            if (isError) "服务报错但没给说明"
            else "服务没回文字内容（原始结果：" +
                McpJson.stringify(map).take(500) + "）"
        })
    }

    /**
     * 关会话：先关 stdin 让 server 自己退（规范的优雅关停），
     * 不退再温和杀、最后杀进程树。返回是否确认进程真死了；
     * 没确认明说，不假报已停。
     */
    fun close(reason: String, gracefulMs: Long = 2000): Boolean {
        if (closed && !process.isAlive()) return true
        closed = true
        if (closeReason.isBlank()) closeReason = reason
        runCatching { process.stdin.close() }.onFailure { AppLog.swallowed("McpStdio", it) }
        if (waitDead(gracefulMs)) {
            failAllPending("MCP服务「" + server.name + "」已停止")
            return true
        }
        runCatching { process.destroyGraceful() }.onFailure { AppLog.swallowed("McpStdio", it) }
        if (waitDead(1000)) {
            failAllPending("MCP服务「" + server.name + "」已停止")
            return true
        }
        runCatching { process.destroyTree() }.onFailure { AppLog.swallowed("McpStdio", it) }
        val dead = waitDead(1000)
        failAllPending("MCP服务「" + server.name + "」已停止")
        return dead
    }

    private fun waitDead(ms: Long): Boolean {
        val deadline = System.currentTimeMillis() + ms
        while (process.isAlive() &&
            System.currentTimeMillis() < deadline)
            Thread.sleep(50)
        return !process.isAlive()
    }
}

/* ================= 会话管理 ================= */

/**
 * 按服务名管长驻会话：配置没变且进程活着就复用，死了/改了
 * 配置就重启（重启只发生在发请求之前；请求中途死掉不自动
 * 重跑）。空闲 5 分钟回收，不让 server 进程常驻耗电。
 */
internal class McpStdioManager(
    private val launcher: (McpStdioServer) -> LaunchedMcp,
    private val shouldAbort: () -> Boolean = { false },
    private val idleTimeoutMs: Long = 5 * 60_000L,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    data class LaunchedMcp(
        val process: McpStdioProcess, val channelLabel: String
    )

    private val sessions = HashMap<String, McpStdioSession>()
    @Volatile private var reaper: ScheduledExecutorService? = null

    /**
     * 拿到可用会话（必要时拉起+握手）。返回 (会话, 是否新建/重启)。
     * 拉起或握手失败抛 McpStdioException，不留半死会话。
     */
    @Synchronized
    fun sessionFor(
        server: McpStdioServer, initTimeoutMs: Long = 30_000
    ): Pair<McpStdioSession, Boolean> {
        val existing = sessions[server.name]
        if (existing != null && existing.alive &&
            existing.server.fingerprint() == server.fingerprint())
            return existing to false
        if (existing != null) {
            sessions.remove(server.name)
            existing.close("配置已变更或进程已退出", gracefulMs = 500)
        }
        val launched = launcher(server)
        val session = McpStdioSession(
            server, launched.process, launched.channelLabel,
            shouldAbort, nowMs)
        session.start()
        try {
            session.initialize(initTimeoutMs)
        } catch (e: Exception) {
            session.close("握手失败", gracefulMs = 500)
            throw if (e is McpStdioException) e
            else McpStdioException(
                "MCP服务「" + server.name + "」握手失败：" +
                    (e.message ?: "没回响应") + session.stderrNote())
        }
        sessions[server.name] = session
        ensureReaper()
        return session to true
    }

    /** 停一个会话：null=本来没在运行，true=确认停了，false=没确认停下。 */
    @Synchronized
    fun stop(name: String): Boolean? {
        val session = sessions.remove(name) ?: return null
        if (!session.alive) {
            session.close("已停止", gracefulMs = 200)
            return true
        }
        return session.close("用户停止")
    }

    @Synchronized
    fun isRunning(name: String): Boolean {
        val s = sessions[name] ?: return false
        if (!s.alive) {
            sessions.remove(name)
            return false
        }
        return true
    }

    @Synchronized
    fun runningNames(): List<String> {
        val dead = sessions.filterValues { !it.alive }.keys
        dead.forEach { sessions.remove(it) }
        return sessions.keys.sorted()
    }

    /** 用户点停止时立刻杀全部进程（不等工具锁）。 */
    fun killAllNow() {
        val snapshot = synchronized(this) { sessions.values.toList() }
        snapshot.forEach { runCatching { it.close("已停止", 200) }.onFailure { AppLog.swallowed("McpStdio", it) } }
    }

    @Synchronized
    fun reapIdle(): List<String> {
        val now = nowMs()
        val idle = sessions.filterValues {
            !it.alive || now - it.lastUsedAt > idleTimeoutMs
        }.keys.toList()
        idle.forEach { name ->
            sessions.remove(name)?.close("空闲回收", gracefulMs = 500)
        }
        return idle
    }

    private fun ensureReaper() {
        if (reaper != null) return
        reaper = AppExecutors.newScheduled(
            "ap2-mcp-stdio-reaper").also {
            it.scheduleWithFixedDelay(
                { runCatching { reapIdle() }.onFailure { AppLog.swallowed("McpStdio", it) } },
                30, 30, TimeUnit.SECONDS)
        }
    }
}
