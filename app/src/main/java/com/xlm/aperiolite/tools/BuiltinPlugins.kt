package com.xlm.aperiolite.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** AP1 能力逐项补回 Aperio：以插件包形式接入，开关在设置→插件，用户自己管。 */
private class SimpleTool(
    override val name: String, override val nameEn: String,
    override val description: String, private val keys: List<String>,
    override val risk: Risk = Risk.CONFIRM,
    private val action: (Context, String) -> ToolResult
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}"""
    override fun match(text: String) = keys.any { it in text }
    override fun describe(text: String) = "执行「$name」：" + text.take(60)
    override fun run(ctx: Context, text: String) = action(ctx, text)
}

private fun openUrl(ctx: Context, url: String, ok: String): ToolResult = try {
    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); ToolResult(true, ok)
} catch (_: Exception) { ToolResult(false, "打不开浏览器，未执行") }

private fun shareFile(ctx: Context, f: File, title: String): ToolResult = try {
    val uri = androidx.core.content.FileProvider.getUriForFile(
        ctx, ctx.packageName + ".fileprovider", f)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    ctx.startActivity(Intent.createChooser(intent, title)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    ToolResult(true, "已生成「" + f.name + "」，分享面板已打开，可存到文件/发给别人")
} catch (_: Exception) { ToolResult(false, "文件已生成但分享打不开：" + f.name) }

private fun prefs(ctx: Context) = ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)

object BuiltinPlugins {
    private fun pack(
        id: String, name: String, tools: List<Tool>,
        essential: Boolean = false, description: String = ""
    ) = PluginManifest(id, name, "1.0.0", 1, 1,
            essential = essential, description = description) to object : Plugin {
            override val name = name; override fun tools() = tools
        }

    /** 用户代码插件：真 JS 代码，注册成工具走同一确认闸门。 */
    fun codePack(plugin: CodePlugin) =
        PluginManifest(plugin.id, plugin.name, plugin.version, 1, 1,
            permissions = listOf("代码执行（确认后）"),
            essential = false,
            description = plugin.description.ifEmpty { "代码插件" },
            source = plugin.source) to object : Plugin {
            override val name = plugin.name
            override fun tools() = listOf(CodePluginTool(plugin))
        }

    fun codePlugins(store: Store): List<CodePlugin> =
        CodePluginStore.parse(store.codePluginsJson())

    fun saveCodePlugins(store: Store, list: List<CodePlugin>) {
        store.saveCodePluginsJson(CodePluginStore.toJson(list))
    }

    fun registerAll(ctx: Context, hostVersionCode: Int) {
        val store = Store(ctx)
        val packs = listOf(
            pack("daily", "日常生活", listOf(SimpleTool("时间日期", "datetime",
                "查当前时间和日期", listOf("现在几点", "今天几号", "星期几"), Risk.SAFE) { _, _ ->
                ToolResult(true, SimpleDateFormat("yyyy年M月d日 EEEE HH:mm", Locale.CHINA)
                    .format(Date())) })),
            pack("translate", "消息翻译", listOf(SimpleTool("翻译", "translate",
                "打开翻译页查", listOf("翻译")) { ctx, t ->
                val q = t.removePrefix("翻译").trim()
                if (q.isEmpty()) ToolResult(false, "说清要翻译什么，如「翻译你好」")
                else openUrl(ctx, "https://fanyi.baidu.com/#zh/en/" +
                    URLEncoder.encode(q, "UTF-8"), "已打开翻译页") })),
            pack("web", "网页搜索", listOf(SimpleTool("网页搜索", "web_search",
                "浏览器搜索或打开网址", listOf("搜索", "打开网页", "查一下")) { ctx, t ->
                val q = t.replace("搜索", "").replace("打开网页", "").replace("查一下", "").trim()
                if (q.isEmpty()) ToolResult(false, "说清搜什么，如「搜索天气」")
                else if (q.startsWith("http")) openUrl(ctx, q, "已打开网页")
                else openUrl(ctx, "https://www.bing.com/search?q=" +
                    URLEncoder.encode(q, "UTF-8"), "已打开搜索：" + q) })),
            pack("system", "系统工具", listOf(SimpleTool("系统状态", "system_status",
                "电量和存储", listOf("电量", "存储空间", "系统状态"), Risk.SAFE) { ctx, _ ->
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val stat = StatFs(Environment.getDataDirectory().path)
                val freeGb = stat.availableBytes / 1024 / 1024 / 1024
                ToolResult(true, "电量 " + level + "%，可用存储约 " + freeGb + "GB") })),
            pack("file", "增强文件", listOf(SimpleTool("文件统计", "file_stats",
                "统计应用文件", listOf("文件统计"), Risk.SAFE) { ctx, _ ->
                val files = ctx.filesDir.walkTopDown().filter { it.isFile }.toList()
                ToolResult(true, "应用内文件 " + files.size + " 个，共约 " +
                    (files.sumOf { it.length() } / 1024 / 1024) + "MB") })),
            pack("office", "Office文档", listOf(SimpleTool("生成文档", "make_doc",
                "把内容存成文本文件", listOf("生成文档", "存成文件")) { ctx, t ->
                val body = t.replace("生成文档", "").replace("存成文件", "").trim()
                if (body.isEmpty()) ToolResult(false, "说清文档内容，如「生成文档：……」")
                else {
                    val f = File(ctx.filesDir, "ap2-doc-" + System.currentTimeMillis() + ".txt")
                    f.writeText(body); shareFile(ctx, f, "分享文档")
                } })),
            pack("goal", "目标与计划", listOf(SimpleTool("目标计划", "goal_plan",
                "记录或查看目标计划", listOf("我的目标", "记下目标", "计划模式", "目标模式")) { ctx, t ->
                val p = prefs(ctx)
                val body = t.replace("记下目标", "").replace("目标模式", "")
                    .replace("计划模式", "").trim()
                if ("我的目标" in t || body.isEmpty())
                    ToolResult(true, p.getString("goal", "还没记目标，说「记下目标…」")!!)
                else { p.edit().putString("goal", body).apply()
                    ToolResult(true, "已记下目标：" + body.take(60)) } })),
            pack("workflow", "工作流", listOf(SimpleTool("工作流", "workflow",
                "记录或查看工作流", listOf("工作流", "记下工作流")) { ctx, t ->
                val p = prefs(ctx)
                val body = t.replace("记下工作流", "").replace("工作流是", "").trim()
                if (body.isEmpty() || body.startsWith("查看") || body == "工作流")
                    ToolResult(true, p.getString("workflow", "还没记工作流，说「记下工作流…」")!!)
                else { p.edit().putString("workflow", body).apply()
                    ToolResult(true, "已记下工作流：" + body.take(60)) } })),
            pack("coding", "编程套装", listOf(SimpleTool("编程助手", "coding",
                "保存代码片段", listOf("保存代码", "编程套装")) { ctx, t ->
                val body = t.replace("保存代码", "").replace("编程套装", "").trim()
                if (body.isEmpty()) ToolResult(false, "把代码发给我再说保存代码")
                else {
                    val f = File(ctx.filesDir, "ap2-code-" + System.currentTimeMillis() + ".txt")
                    f.writeText(body); shareFile(ctx, f, "分享代码")
                } })),
            pack("review", "变更审阅", listOf(SimpleTool("变更审阅", "change_review",
                "对比两段文本差异", listOf("变更审阅", "对比文本"), Risk.SAFE) { _, t ->
                val parts = t.split("|||")
                if (parts.size < 2) ToolResult(false, "用 ||| 分开改前和改后两段再审阅")
                else {
                    val a = parts[0].trim().lines(); val b = parts[1].trim().lines()
                    val removed = a.filter { it !in b }.take(5)
                    val added = b.filter { it !in a }.take(5)
                    ToolResult(true, if (removed.isEmpty() && added.isEmpty()) "无变化"
                    else "删掉：" + removed.joinToString(" / ").ifEmpty { "无" } +
                        "\n新增：" + added.joinToString(" / ").ifEmpty { "无" })
                } })),
            pack("terminal", "终端", listOf(SimpleTool("终端", "terminal",
                "白名单命令（方式/超时/工作目录在设置→手机终端配置）",
                listOf("终端执行", "运行命令")) { ctx, t ->
                val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
                // 内置终端做满常用只读命令，不依赖 Termux；不给删除/改系统
                val cmdHead = cmd.substringBefore(" ")
                val cmdOk = cmd in listOf("date", "pwd", "whoami", "id",
                    "uname", "uname -a", "df", "ls") ||
                    (cmdHead == "echo" && cmd.length in 6..120 &&
                        cmd.none { it in ";|&><`$\\" }) ||
                    (cmdHead in listOf("ls", "cat") &&
                        cmd.substringAfter(" ", "").trim().let { path ->
                            path.isNotEmpty() && ".." !in path &&
                                path.none { c -> c in ";|&><`$" } &&
                                (!path.startsWith("/") ||
                                    path.startsWith(ctx.filesDir.absolutePath) ||
                                    path.startsWith("/storage/emulated/0/Download") ||
                                    path.startsWith("/data/data/com.termux/files/home"))
                        })
                if (!cmdOk) {
                    ToolResult(false, "只允许 date/pwd/whoami/id/uname/df/ls/" +
                        "cat 文件/echo 文字，未执行")
                } else {
                    val store = Store(ctx)
                    val workDirPath = when (store.terminalWorkDir) {
                        "termux_home" -> "/data/data/com.termux/files/home"
                        "download" -> Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS).absolutePath
                        else -> ctx.filesDir.absolutePath
                    }
                    if (store.terminalMode == "termux") {
                        val installed = runCatching {
                            ctx.packageManager.getPackageInfo("com.termux", 0); true
                        }.getOrDefault(false)
                        if (!installed) {
                            ToolResult(false, "已选 Termux 但没装：去设置→手机终端" +
                                "切回内置终端，未执行")
                        } else try {
                            val parts = cmd.split(" ")
                            val intent = Intent("com.termux.RUN_COMMAND").apply {
                                setClassName("com.termux",
                                    "com.termux.app.RunCommandService")
                                putExtra("com.termux.RUN_COMMAND_PATH",
                                    "/data/data/com.termux/files/usr/bin/" + parts[0])
                                putExtra("com.termux.RUN_COMMAND_ARGUMENTS",
                                    parts.drop(1).toTypedArray())
                                putExtra("com.termux.RUN_COMMAND_WORKDIR", workDirPath)
                                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                            }
                            ctx.startService(intent)
                            ToolResult(true, "已发给 Termux 执行「" + cmd +
                                "」（工作目录 " + workDirPath + "）")
                        } catch (_: Exception) {
                            ToolResult(false, "Termux 没授权外部应用：去设置→手机终端配置" +
                                "按步骤改配置文件后重启 Termux，未执行")
                        }
                    } else try {
                        val dir = File(workDirPath).takeIf { it.isDirectory }
                            ?: ctx.filesDir
                        val proc = ProcessBuilder(cmd.split(" "))
                            .directory(dir).redirectErrorStream(true).start()
                        val finished = proc.waitFor(
                            store.terminalTimeoutSec.toLong(), TimeUnit.SECONDS)
                        if (!finished) {
                            proc.destroyForcibly()
                            ToolResult(false, "终端超时（" +
                                store.terminalTimeoutSec + " 秒）已停，可重试；" +
                                "可在设置→手机终端调大超时")
                        } else {
                            val out = proc.inputStream.bufferedReader()
                                .readText().take(500)
                            if (proc.exitValue() != 0) {
                                ToolResult(false, "终端没跑通（退出码 " +
                                    proc.exitValue() + "），可重试或去设置→手机终端测试")
                            } else ToolResult(true, out.ifBlank { "已执行，无输出" })
                        }
                    } catch (_: Exception) {
                        ToolResult(false, "终端启动失败：本机终端不可用，可重试，" +
                            "或去设置→手机终端测试")
                    }
                }
            })),
            pack("account", "账号查询", listOf(SimpleTool("GitHub查询", "github_query",
                "查询 GitHub 用户/仓库（填了令牌就带令牌查）", listOf("GitHub查", "github查"), Risk.SAFE) { ctx, t ->
                val q = t.replace("GitHub查", "").replace("github查", "").trim()
                if (q.isBlank()) ToolResult(false, "说清查谁，如「GitHub查 lxm5440-ai」")
                else try {
                    val client = OkHttpClient.Builder()
                        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
                    val token = Store(ctx).accountSecret("github")
                    val path = if ("/" in q) "repos/" + q.split("/").joinToString("/") {
                        URLEncoder.encode(it, "UTF-8") }
                    else "users/" + URLEncoder.encode(q, "UTF-8")
                    val req = Request.Builder()
                        .url("https://api.github.com/" + path)
                        .header("User-Agent", "Aperio")
                    if (token.isNotEmpty()) {
                        req.header("Authorization", "Bearer " + token)
                    }
                    val resp = client.newCall(req.build()).execute()
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) ToolResult(false, "GitHub 没查到「$q」")
                    else { val j = JSONObject(body)
                        if ("/" in q) ToolResult(true, q + "：" +
                            j.optString("description").ifEmpty { "无简介" } +
                            "，星 " + j.optInt("stargazers_count") +
                            "，语言 " + j.optString("language").ifEmpty { "未标" })
                        else ToolResult(true, q + "：公开仓库 " + j.optInt("public_repos") +
                            " 个，关注者 " + j.optInt("followers") + " 人") }
                } catch (_: Exception) { ToolResult(false, "GitHub 查询失败，检查网络") } })),
            pack("root", "根通道", listOf(SimpleTool("根命令", "root_cmd",
                "用根权限执行命令（确认后）", listOf("根执行", "用根执行")) { _, t ->
                val cmd = t.replace("根执行", "").replace("用根执行", "").trim()
                if (cmd.isEmpty()) ToolResult(false, "说清命令，如「根执行 id」")
                else {
                    val (ok, out) = com.xlm.aperiolite.core.ChannelPolicy.runRoot(cmd)
                    ToolResult(ok, out)
                } })),
            pack("devkit", "插件清单", listOf(SimpleTool("插件清单", "plugin_list",
                "查看已装插件", listOf("插件清单"), Risk.SAFE) { _, _ ->
                ToolResult(true, "已装插件：" +
                    PluginRegistry.manifests().joinToString("、") { it.name }) }))
        )
        val essentialIds = setOf("daily", "system", "file", "devkit")
        val removed = store.removedPlugins()
        val disabled = store.pluginDisabled()
        packs.forEach { (manifest, plugin) ->
            if (manifest.id in removed) return@forEach
            val m = if (manifest.id in essentialIds)
                manifest.copy(essential = true,
                    description = manifest.description.ifEmpty { "必要插件 · 只能开关，不能删除" })
            else manifest
            PluginRegistry.register(m, plugin, hostVersionCode)
            PluginRegistry.setEnabled(m.id, m.id !in disabled)
        }
        // 旧版自加插件一次性转成真实 JS 代码（内容不丢，可看可改可删），
        // 转完清空旧存储；开关状态沿用原来的，不擅自改用户开关
        runCatching {
            val legacy = JSONArray(store.legacyPluginsJson())
            if (legacy.length() > 0) {
                val current = codePlugins(store).toMutableList()
                var converted = 0
                for (i in 0 until legacy.length()) {
                    val o = legacy.optJSONObject(i) ?: continue
                    val id = o.optString("id"); val name = o.optString("name")
                    val keyword = o.optString("keyword")
                    val reply = o.optString("reply")
                    if (id.isBlank() || name.isBlank() || keyword.isBlank()) continue
                    if (current.any { it.id == id }) continue
                    current += CodePluginStore.legacyToCode(id, name, keyword, reply)
                    converted++
                }
                if (converted > 0) {
                    saveCodePlugins(store, current)
                    store.scriptMigrationNotice =
                        "旧插件已转成代码插件 " + converted +
                            " 个，在下面可查看/编辑/删除"
                }
                store.clearLegacyPlugins()
            }
        }
        // 用户代码插件恢复注册（删掉的已从清单移除，不会复活）
        codePlugins(store).forEach { cp ->
            if (cp.id in removed) return@forEach
            val (m, plugin) = codePack(cp)
            PluginRegistry.register(m, plugin, hostVersionCode)
            PluginRegistry.setEnabled(cp.id, cp.id !in disabled)
        }
    }
}
