package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.Context
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.ShizukuChannel
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.core.killProcessTree
import com.xlm.aperiolite.data.LogRedact
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * MCP stdio 工具层：把 McpStdio.kt 的纯会话逻辑接到真机通道。
 *
 * 安全闸门（按已定规矩）：
 * - 命令只能来自用户明确配置并落盘的配置（「添加本地MCP 名字
 *   命令：…」），调用/看工具时只认服务名，模型自创命令无处可塞；
 * - 毁系统命令添加时和每次拉起前都查 TerminalEngine.dangerOf，
 *   BLOCKED 直接拒绝；
 * - 付款类（参数/工具名带付款、支付、下单等）走 paymentConfirmNeeded
 *   确认闸门（Tools.kt 已把 mcp_ 前缀纳入），没确认标记不调用；
 * - 其余不确认直接执行，失败/超时/进程死掉一律明说，不假成功。
 *
 * 拉起通道：自动=已授权根→已授权 Shizuku→本机 sh；也可配置时
 * 指定。Termux 外部命令接口不回传输出，做不了 stdio 双向通信，
 * 要用 Termux 里的程序走根通道直接启动其二进制（添加时明说）。
 */
internal object McpStdioTool {
    private const val PREFS = "lite"
    private const val KEY = "ap2_mcp_stdio_servers"
    private const val INIT_TIMEOUT_MS = 30_000L
    private const val LIST_TIMEOUT_MS = 30_000L
    private const val CALL_TIMEOUT_MS = 120_000L

    @Volatile private var appCtx: Context? = null

    private val manager = McpStdioManager(
        launcher = { server -> launch(server) },
        shouldAbort = { Stop.shouldAbort() })

    init {
        // 点停止立刻杀全部本地 MCP 进程，不等工具锁/超时
        Stop.addListener { manager.killAllNow() }
    }

    fun pack(): Pair<PluginManifest, Plugin> = ap1Pack(
        "ap1_mcp_stdio", "MCP本地服务", listOf(tool()),
        "AP1 MCP stdio：用户配置命令拉起本地服务、看工具、调用工具")

    private fun tool() = Ap1Tool(
        "MCP本地服务", "mcp_stdio",
        "MCP stdio 本地服务：把用户明确配置的命令拉起成本地 MCP " +
            "server（逐行 JSON-RPC），看它的工具、调用它的工具。" +
            "添加只能转述用户原话给的命令，绝不自己编命令；" +
            "调用只能用已添加的服务名。" +
            "例：添加本地MCP 文件服务 命令：sh /sdcard/Download/" +
            "mcp-server.sh；添加本地MCP 名字 通道：根 命令：…" +
            "（通道可自动/根/Shizuku/本机，默认自动）；" +
            "本地MCP工具 名字；调用本地MCP 名字 工具名 " +
            "{\"参数\":\"值\"}；列出本地MCP；停止本地MCP 名字；" +
            "删除本地MCP 名字；测试本地MCP 名字。" +
            "网络 MCP 服务器用 mcp_client，不要混",
        listOf("本地MCP", "本地mcp", "MCP本地", "mcp本地",
            "本地 MCP", "stdio", "STDIO"),
        Risk.CONFIRM, contentBody = true
    ) { ctx, text -> run(ctx, text) }

    /* ================= 配置存储 ================= */

    private class Loaded(
        val servers: List<McpStdioServer>, val corruptRaw: String?
    )

    private fun load(ctx: Context): Loaded {
        val raw = ctx.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "").orEmpty()
        if (raw.isBlank()) return Loaded(emptyList(), null)
        return try {
            Loaded(mcpStdioServersFromJson(raw), null)
        } catch (_: Exception) {
            Loaded(emptyList(), raw)
        }
    }

    private fun save(
        ctx: Context, list: List<McpStdioServer>,
        corruptBackup: String?
    ): Boolean {
        val sp = ctx.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = sp.edit()
        if (corruptBackup != null)
            editor.putString(KEY + "_corrupt_backup", corruptBackup)
        editor.putString(KEY, mcpStdioServersToJson(list))
        if (!editor.commit()) return false
        // 回读核实：写进去的能读回来且数量对上才算保存成功
        return load(ctx).servers.size == list.size
    }

    /* ================= 进程拉起 ================= */

    private class LocalProcess(
        private val proc: Process
    ) : McpStdioProcess {
        override val stdin: OutputStream get() = proc.outputStream
        override val stdout: InputStream get() = proc.inputStream
        override val stderr: InputStream get() = proc.errorStream
        override fun isAlive(): Boolean = proc.isAlive
        override fun exitCodeOrNull(): Int? =
            if (proc.isAlive) null
            else runCatching { proc.exitValue() }.getOrNull()
        override fun destroyGraceful() {
            runCatching { proc.destroy() }.onFailure { AppLog.swallowed("McpStdioTool", it) }
        }
        override fun destroyTree() = killProcessTree(proc)
    }

    /** Shizuku RemoteProcess 反射包装（与 ShizukuChannel 同一路子）。 */
    private class ShizukuProcess(
        private val proc: Any
    ) : McpStdioProcess {
        override val stdin: OutputStream =
            proc.javaClass.getMethod("getOutputStream")
                .invoke(proc) as OutputStream
        override val stdout: InputStream =
            proc.javaClass.getMethod("getInputStream")
                .invoke(proc) as InputStream
        override val stderr: InputStream =
            proc.javaClass.getMethod("getErrorStream")
                .invoke(proc) as InputStream

        override fun exitCodeOrNull(): Int? = try {
            proc.javaClass.getMethod("exitValue").invoke(proc) as? Int
        } catch (_: Exception) {
            null // 还没退出时 exitValue 抛 IllegalThreadStateException
        }

        override fun isAlive(): Boolean {
            runCatching {
                return proc.javaClass.getMethod("isAlive")
                    .invoke(proc) as Boolean
            }.onFailure { AppLog.swallowed("McpStdioTool", it) }
            return exitCodeOrNull() == null
        }

        override fun destroyGraceful() {
            runCatching {
                proc.javaClass.getMethod("destroy").invoke(proc)
            }.onFailure { AppLog.swallowed("McpStdioTool", it) }
        }

        override fun destroyTree() {
            // RemoteProcess 没有进程树接口：destroy 后强杀兜底，
            // 子进程若脱离父进程可能残留，停止结果会如实核实
            destroyGraceful()
            runCatching {
                proc.javaClass.getMethod("destroyForcibly")
                    .invoke(proc)
            }.onFailure { AppLog.swallowed("McpStdioTool", it) }
        }
    }

    private fun shellQuote(s: String): String =
        "'" + s.replace("'", "'\\''") + "'"

    private fun launch(server: McpStdioServer): McpStdioManager.LaunchedMcp {
        val ctx = appCtx ?: throw McpStdioException(
            "本地MCP还没初始化，未启动")
        // 每次拉起前复查毁系统闸门：配置被改过也拦得住
        val (danger, reason) = TerminalEngine.dangerOf(server.command)
        if (danger == TerminalEngine.Danger.BLOCKED)
            throw McpStdioException(
                "这条命令会毁系统，已拒绝启动「" + server.name +
                    "」：" + reason)
        val channel = when (server.channel) {
            McpStdioChannel.AUTO -> when {
                ChannelPolicy.isRootGranted() ||
                    ChannelPolicy.tryRestoreRoot(ctx) ->
                    McpStdioChannel.ROOT
                ShizukuChannel.authorized() -> McpStdioChannel.SHIZUKU
                else -> McpStdioChannel.BUILTIN
            }
            McpStdioChannel.ROOT -> {
                if (!ChannelPolicy.isRootGranted() &&
                    !ChannelPolicy.tryRestoreRoot(ctx))
                    throw McpStdioException(
                        "「" + server.name + "」配的是根通道，但根" +
                            "没授权，未启动：去设置→权限请求根授权，" +
                            "或改通道为自动/本机")
                McpStdioChannel.ROOT
            }
            McpStdioChannel.SHIZUKU -> {
                if (!ShizukuChannel.authorized())
                    throw McpStdioException(
                        "「" + server.name + "」配的是 Shizuku 通道，" +
                            "但 Shizuku 没启动或没授权，未启动：" +
                            "去设置→权限开启，或改通道为自动/本机")
                McpStdioChannel.SHIZUKU
            }
            McpStdioChannel.BUILTIN -> McpStdioChannel.BUILTIN
        }
        return when (channel) {
            McpStdioChannel.BUILTIN -> launchBuiltin(ctx, server)
            McpStdioChannel.ROOT -> launchRoot(ctx, server)
            McpStdioChannel.SHIZUKU -> launchShizuku(server)
            McpStdioChannel.AUTO -> throw McpStdioException(
                "通道没选定，未启动") // 上面已解析，不会走到
        }
    }

    private fun launchBuiltin(
        ctx: Context, server: McpStdioServer
    ): McpStdioManager.LaunchedMcp {
        val cwd = if (server.cwd.isBlank()) ctx.filesDir
        else File(server.cwd).also {
            if (!it.isDirectory) throw McpStdioException(
                "配置的目录不存在或进不去：" + server.cwd +
                    "，未启动「" + server.name + "」")
        }
        val proc = try {
            ProcessBuilder("/system/bin/sh", "-c", server.command)
                .directory(cwd)
                .redirectErrorStream(false)
                .apply {
                    environment()["HOME"] = ctx.filesDir.absolutePath
                    environment()["TMPDIR"] = ctx.cacheDir.absolutePath
                    environment()["PATH"] =
                        "/system/bin:/system/xbin:/vendor/bin:" +
                            (environment()["PATH"] ?: "")
                }.start()
        } catch (e: Exception) {
            throw McpStdioException(
                "本机通道拉起「" + server.name + "」失败，未启动：" +
                    (e.message ?: "sh 起不来"))
        }
        return McpStdioManager.LaunchedMcp(
            LocalProcess(proc), "本机")
    }

    private fun launchRoot(
        ctx: Context, server: McpStdioServer
    ): McpStdioManager.LaunchedMcp {
        val su = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su",
            "/su/bin/su", "/data/adb/ksu/bin/su",
            "/data/adb/magisk/su", "/data/local/xbin/su")
            .firstOrNull { runCatching { File(it).exists() }
                .getOrDefault(false) } ?: "su"
        // cwd 可能在应用进不去的目录（Termux 私有目录），
        // 不能用 ProcessBuilder.directory（应用身份 chdir 会失败），
        // 改在根 shell 里 cd，cd 不进去就退出明说
        val cmd = if (server.cwd.isBlank()) server.command
        else "cd " + shellQuote(server.cwd) +
            " || { echo 目录进不去: " + shellQuote(server.cwd) +
            " >&2; exit 126; }; " + server.command
        val proc = try {
            ProcessBuilder(su, "-c", cmd)
                .directory(ctx.filesDir)
                .redirectErrorStream(false)
                .start()
        } catch (e: Exception) {
            throw McpStdioException(
                "根通道拉起「" + server.name + "」失败，未启动：" +
                    (e.message ?: "su 起不来"))
        }
        return McpStdioManager.LaunchedMcp(LocalProcess(proc), "根")
    }

    private fun launchShizuku(
        server: McpStdioServer
    ): McpStdioManager.LaunchedMcp {
        val cls = runCatching {
            Class.forName("rikka.shizuku.Shizuku")
        }.getOrNull() ?: throw McpStdioException(
            "Shizuku 接口库缺失，未启动「" + server.name + "」")
        val proc = try {
            val m = cls.methods.firstOrNull { it.name == "newProcess" }
                ?: throw McpStdioException(
                    "当前 Shizuku 版本不支持直接执行命令，" +
                        "未启动「" + server.name + "」")
            m.invoke(null, arrayOf("sh", "-c", server.command),
                null, server.cwd.ifBlank { null })
        } catch (e: McpStdioException) {
            throw e
        } catch (e: Exception) {
            throw McpStdioException(
                "Shizuku 通道拉起「" + server.name + "」失败，未启动：" +
                    (e.cause?.message ?: e.message ?: "newProcess 失败"))
        } ?: throw McpStdioException(
            "Shizuku 通道拉起「" + server.name + "」失败，未启动")
        return McpStdioManager.LaunchedMcp(
            ShizukuProcess(proc), "Shizuku")
    }

    /* ================= 工具入口 ================= */

    private const val HELP =
        "本地MCP（stdio）用法：\n" +
            "添加：添加本地MCP 名字 命令：完整启动命令\n" +
            "　可选 通道：自动/根/Shizuku/本机（默认自动，" +
            "已授权根优先），目录：/绝对路径\n" +
            "　例：添加本地MCP 文件服务 命令：sh " +
            "/sdcard/Download/mcp-server.sh\n" +
            "　Termux 里的程序走根通道，如：添加本地MCP 我的服务 " +
            "通道：根 命令：LD_LIBRARY_PATH=/data/data/com.termux/" +
            "files/usr/lib /data/data/com.termux/files/usr/bin/" +
            "python3 -u /sdcard/Download/server.py\n" +
            "看工具：本地MCP工具 名字\n" +
            "调用：调用本地MCP 名字 工具名 {\"参数\":\"值\"}\n" +
            "列出：列出本地MCP；测试：测试本地MCP 名字；" +
            "停止：停止本地MCP 名字；删除：删除本地MCP 名字；" +
            "停用/启用：停用本地MCP 名字\n" +
            "命令只能由你明确给出，我不会自己编；" +
            "服务进程长驻复用，空闲 5 分钟自动停"

    private fun run(ctx: Context, rawText: String): ToolResult {
        appCtx = ctx.applicationContext
        // 付款闸门复查：队列确认过的带标记放行，没确认的碰到
        // 付款类关键词直接拦下明说，不调用
        if (paymentConfirmNeeded("mcp_stdio", rawText))
            return ToolResult(false,
                "这一步碰到付款/支付/下单类操作，未调用本地MCP，" +
                    "先确认。确认要做就带上「确认付款」再说一次，如" +
                    "「调用本地MCP 名字 工具名 {…}（确认付款）」")
        val text = stripPaymentMarker(rawText).trim()
        return try {
            when (classifyMcpStdioAction(text)) {
                McpStdioAction.HELP -> ToolResult(true, HELP)
                McpStdioAction.ADD -> add(ctx, text)
                McpStdioAction.LIST -> list(ctx)
                McpStdioAction.DELETE -> delete(ctx, text)
                McpStdioAction.STOP -> stop(ctx, text)
                McpStdioAction.ENABLE -> setEnabled(ctx, text, true)
                McpStdioAction.DISABLE -> setEnabled(ctx, text, false)
                McpStdioAction.TOOLS -> tools(ctx, text)
                McpStdioAction.TEST -> test(ctx, text)
                McpStdioAction.CALL -> call(ctx, text)
            }
        } catch (e: McpStdioException) {
            ToolResult(false, e.message ?: "本地MCP操作失败，未完成")
        } catch (e: Exception) {
            if (Stop.shouldAbort())
                ToolResult(false, "已停止，本地MCP未完成")
            else ToolResult(false,
                "本地MCP操作失败，未完成：" +
                    (e.message ?: "未知错误").take(300))
        }
    }

    private fun findServer(
        ctx: Context, text: String, needEnabled: Boolean
    ): Pair<McpStdioServer?, String?> {
        val loaded = load(ctx)
        if (loaded.corruptRaw != null)
            return null to "本地MCP配置已损坏，读不出来，未操作。" +
                "说「添加本地MCP 名字 命令：…」重新添加" +
                "（损坏的原配置会先备份再覆盖）"
        if (loaded.servers.isEmpty())
            return null to "还没有本地MCP服务。说「添加本地MCP 名字 " +
                "命令：…」添加，或说「本地MCP怎么用」看格式"
        val name = mcpStdioServerNameIn(
            text, loaded.servers.map { it.name })
            ?: loaded.servers.singleOrNull()?.name
            ?: return null to "没说清是哪个本地MCP服务。已配置：" +
                loaded.servers.joinToString("、") { it.name }
        val server = loaded.servers.first { it.name == name }
        if (needEnabled && !server.enabled)
            return null to "本地MCP「" + name + "」已停用，未操作。" +
                "说「启用本地MCP " + name + "」恢复"
        return server to null
    }

    private fun add(ctx: Context, text: String): ToolResult {
        val draft = parseMcpStdioAdd(text)
        draft.error?.let { return ToolResult(false, it) }
        val server = draft.server!!
        val (danger, reason) = TerminalEngine.dangerOf(server.command)
        if (danger == TerminalEngine.Danger.BLOCKED)
            return ToolResult(false,
                "这条命令会毁系统，已拒绝，未添加：" + reason)
        val loaded = load(ctx)
        val replacing = loaded.servers.any { it.name == server.name }
        // 先真拉起握手+列工具验活，死了不存假配置
        val (session, _) = manager.sessionFor(server, INIT_TIMEOUT_MS)
        val tools = try {
            session.listTools(LIST_TIMEOUT_MS)
        } catch (e: Exception) {
            manager.stop(server.name)
            throw e
        }
        val kept = loaded.servers.filter { it.name != server.name } +
            server
        if (!save(ctx, kept, loaded.corruptRaw)) {
            manager.stop(server.name)
            return ToolResult(false,
                "本地MCP「" + server.name + "」验活通过但保存失败，" +
                    "未添加（服务进程已停）")
        }
        return ToolResult(true, buildString {
            append(if (replacing) "已更新" else "已添加")
            append("本地MCP「").append(server.name).append("」")
            append("（").append(session.channelLabel).append("通道")
            if (session.serverInfo.isNotBlank())
                append("，服务自报 ").append(session.serverInfo)
            if (session.protocolVersion.isNotBlank())
                append("，协议 ").append(session.protocolVersion)
            append("），握手成功，它有 ").append(tools.size)
                .append(" 个工具")
            if (tools.isNotEmpty()) append("：")
                .append(tools.take(12).joinToString("、") { it.name })
            if (loaded.corruptRaw != null)
                append("。原配置已损坏，损坏件已备份后覆盖")
            append("。说「本地MCP工具 ").append(server.name)
                .append("」看清单，「调用本地MCP ").append(server.name)
                .append(" 工具名 {参数}」调用")
        })
    }

    private fun list(ctx: Context): ToolResult {
        val loaded = load(ctx)
        if (loaded.corruptRaw != null)
            return ToolResult(false,
                "本地MCP配置已损坏，读不出来。说「添加本地MCP 名字 " +
                    "命令：…」重新添加（损坏件会先备份再覆盖）")
        if (loaded.servers.isEmpty())
            return ToolResult(true,
                "还没有本地MCP服务。\n" + HELP)
        val running = manager.runningNames().toSet()
        return ToolResult(true, buildString {
            append("本地MCP服务共 ").append(loaded.servers.size)
                .append(" 个：")
            loaded.servers.forEach { s ->
                append("\n- ").append(s.name)
                    .append(" · 通道").append(s.channel.label)
                    .append(if (s.name in running) " · 运行中"
                    else " · 未运行")
                if (!s.enabled) append(" · 已停用")
                append("\n  命令：")
                    .append(LogRedact.redact(s.command).take(160))
                if (s.cwd.isNotBlank())
                    append("\n  目录：").append(s.cwd)
            }
        })
    }

    private fun delete(ctx: Context, text: String): ToolResult {
        val loaded = load(ctx)
        val name = mcpStdioServerNameIn(
            text, loaded.servers.map { it.name })
            ?: return ToolResult(false,
                "没找到这个本地MCP服务，未删除。说「列出本地MCP」看有哪些")
        val stopped = manager.stop(name)
        val kept = loaded.servers.filter { it.name != name }
        if (!save(ctx, kept, loaded.corruptRaw))
            return ToolResult(false,
                "删除「" + name + "」保存失败，配置还在")
        return ToolResult(true,
            "已删除本地MCP「" + name + "」" +
                when (stopped) {
                    true -> "（运行中的进程已停）"
                    false -> "（进程没确认停下，可能还在跑，" +
                        "重启手机或手动杀）"
                    null -> ""
                })
    }

    private fun stop(ctx: Context, text: String): ToolResult {
        val (server, err) = findServer(ctx, text, needEnabled = false)
        if (server == null) return ToolResult(false, err!!)
        return when (manager.stop(server.name)) {
            true -> ToolResult(true,
                "已停止本地MCP「" + server.name +
                    "」（进程确认已退出，下次调用会自动重新拉起）")
            false -> ToolResult(false,
                "已发停止但没确认「" + server.name +
                    "」进程停下，可能还在跑")
            null -> ToolResult(true,
                "本地MCP「" + server.name + "」本来就没在运行")
        }
    }

    private fun setEnabled(
        ctx: Context, text: String, enabled: Boolean
    ): ToolResult {
        val loaded = load(ctx)
        val name = mcpStdioServerNameIn(
            text, loaded.servers.map { it.name })
            ?: return ToolResult(false,
                "没找到这个本地MCP服务，未操作")
        if (!enabled) manager.stop(name)
        val updated = loaded.servers.map {
            if (it.name == name) it.copy(enabled = enabled) else it
        }
        if (!save(ctx, updated, loaded.corruptRaw))
            return ToolResult(false, "保存失败，未" +
                if (enabled) "启用" else "停用")
        return ToolResult(true,
            "已" + (if (enabled) "启用" else "停用") +
                "本地MCP「" + name + "」" +
                if (enabled) "" else "（运行中的进程已停）")
    }

    private fun tools(ctx: Context, text: String): ToolResult {
        val (server, err) = findServer(ctx, text, needEnabled = true)
        if (server == null) return ToolResult(false, err!!)
        val (session, fresh) = manager.sessionFor(server, INIT_TIMEOUT_MS)
        val tools = session.listTools(LIST_TIMEOUT_MS)
        if (tools.isEmpty())
            return ToolResult(true,
                "本地MCP「" + server.name + "」连上了（" +
                    session.channelLabel + "通道），但它没报工具")
        return ToolResult(true, buildString {
            append("本地MCP「").append(server.name).append("」的工具共 ")
                .append(tools.size).append(" 个（")
                .append(session.channelLabel).append("通道")
            if (fresh) append("，刚拉起")
            append("）：")
            tools.forEach { t ->
                append("\n- ").append(t.name)
                if (t.description.isNotBlank()) append("：")
                    .append(t.description.take(140))
                if (t.paramNames.isNotEmpty()) {
                    append("\n  参数：").append(
                        t.paramNames.joinToString("、") { p ->
                            if (p in t.requiredParams) p + "（必填）"
                            else p
                        })
                }
            }
        }.take(8000))
    }

    private fun test(ctx: Context, text: String): ToolResult {
        val (server, err) = findServer(ctx, text, needEnabled = true)
        if (server == null) return ToolResult(false, err!!)
        val wasRunning = manager.isRunning(server.name)
        val (session, _) = manager.sessionFor(server, INIT_TIMEOUT_MS)
        val tools = session.listTools(LIST_TIMEOUT_MS)
        return ToolResult(true,
            "本地MCP「" + server.name + "」" +
                (if (wasRunning) "本来就在运行" else "已拉起") +
                "（" + session.channelLabel + "通道" +
                (if (session.serverInfo.isNotBlank())
                    "，服务自报 " + session.serverInfo else "") +
                (if (session.protocolVersion.isNotBlank())
                    "，协议 " + session.protocolVersion else "") +
                "），工具 " + tools.size + " 个，连接正常")
    }

    private fun call(ctx: Context, text: String): ToolResult {
        val (server, err) = findServer(ctx, text, needEnabled = true)
        if (server == null) return ToolResult(false, err!!)
        val draft = parseMcpStdioCall(text, server.name)
        draft.error?.let { return ToolResult(false, it) }
        val (session, fresh) = manager.sessionFor(server, INIT_TIMEOUT_MS)
        session.drainNotes()
        val outcome = session.callTool(
            draft.toolName, draft.args,
            (draft.timeoutSec?.times(1000L)) ?: CALL_TIMEOUT_MS)
        val notes = session.drainNotes()
        return ToolResult(!outcome.isError, buildString {
            append(if (outcome.isError)
                "本地MCP工具「" + draft.toolName + "」报错："
            else "本地MCP工具「" + draft.toolName + "」结果：")
            append(outcome.text.take(6000))
            if (fresh) append("\n（服务刚重新拉起，")
                .append(session.channelLabel).append("通道）")
            if (notes.isNotEmpty()) append("\n服务通知：")
                .append(notes.take(5).joinToString("；"))
        })
    }
}
