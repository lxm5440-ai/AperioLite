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

/** AP1 能力逐项补回 AP2：以插件包形式接入，开关在设置→插件，用户自己管。 */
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

private fun prefs(ctx: Context) = ctx.getSharedPreferences("ap2_plugins", Context.MODE_PRIVATE)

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
                "打开翻译查询", listOf("翻译")) { ctx, t ->
                openUrl(ctx, "https://fanyi.baidu.com/#zh/en/" +
                    URLEncoder.encode(t.removePrefix("翻译").trim(), "UTF-8"), "已打开翻译") })),
            pack("web", "网页自动化", listOf(SimpleTool("网页搜索", "web_search",
                "浏览器搜索或打开网址", listOf("搜索", "打开网页", "查一下")) { ctx, t ->
                val q = t.replace("搜索", "").replace("打开网页", "").replace("查一下", "").trim()
                if (q.startsWith("http")) openUrl(ctx, q, "已打开网页")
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
                val files = ctx.filesDir.listFiles()?.toList().orEmpty()
                ToolResult(true, "应用内文件 " + files.size + " 个，共约 " +
                    (files.sumOf { it.length() } / 1024) + "KB") })),
            pack("office", "Office文档", listOf(SimpleTool("生成文档", "make_doc",
                "把内容存成文本文件", listOf("生成文档", "存成文件")) { ctx, t ->
                val f = File(ctx.filesDir, "ap2-doc-" + System.currentTimeMillis() + ".txt")
                f.writeText(t); ToolResult(true, "已生成文档：" + f.name) })),
            pack("goal", "目标与计划", listOf(SimpleTool("目标计划", "goal_plan",
                "记录或查看目标计划", listOf("我的目标", "记下目标", "计划模式", "目标模式")) { ctx, t ->
                val p = prefs(ctx)
                if ("我的目标" in t) ToolResult(true, p.getString("goal", "还没记目标，说「记下目标…」")!!)
                else { p.edit().putString("goal", t).apply(); ToolResult(true, "已记下目标计划") } })),
            pack("workflow", "工作流", listOf(SimpleTool("工作流", "workflow",
                "记录或查看工作流", listOf("工作流")) { ctx, t ->
                val p = prefs(ctx)
                if (t.trim() == "工作流") ToolResult(true, p.getString("workflow", "还没记工作流")!!)
                else { p.edit().putString("workflow", t).apply(); ToolResult(true, "已记下工作流") } })),
            pack("coding", "编程套装", listOf(SimpleTool("编程助手", "coding",
                "保存代码片段", listOf("保存代码", "编程套装")) { ctx, t ->
                val f = File(ctx.filesDir, "ap2-code-" + System.currentTimeMillis() + ".txt")
                f.writeText(t); ToolResult(true, "代码已保存：" + f.name + "，可在工作区继续改") })),
            pack("review", "变更审阅", listOf(SimpleTool("变更审阅", "change_review",
                "对比两段文本差异", listOf("变更审阅", "对比文本"), Risk.SAFE) { _, t ->
                val parts = t.split("|||")
                if (parts.size < 2) ToolResult(false, "用 ||| 分开改前和改后两段再审阅")
                else ToolResult(true, "改前 " + parts[0].length + " 字，改后 " +
                    parts[1].length + " 字，" +
                    if (parts[0].trim() == parts[1].trim()) "无变化" else "有变化，请在工作区细看") })),
            pack("terminal", "终端", listOf(SimpleTool("终端", "terminal",
                "白名单命令", listOf("终端执行", "运行命令")) { _, t ->
                val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
                if (cmd !in listOf("date", "pwd", "echo AP2", "whoami"))
                    ToolResult(false, "只允许白名单命令 date/pwd/echo AP2/whoami，未执行")
                else try {
                    val proc = ProcessBuilder(cmd.split(" ")).redirectErrorStream(true).start()
                    val out = proc.inputStream.bufferedReader().readText().take(500)
                    proc.waitFor(5, TimeUnit.SECONDS); ToolResult(true, out.ifBlank { "已执行，无输出" })
                } catch (_: Exception) { ToolResult(false, "终端执行失败") } })),
            pack("account", "账号查询", listOf(SimpleTool("GitHub查询", "github_query",
                "查询 GitHub 用户/仓库（填了令牌就带令牌查）", listOf("GitHub查", "github查"), Risk.SAFE) { ctx, t ->
                val q = t.replace("GitHub查", "").replace("github查", "").trim()
                if (q.isBlank()) ToolResult(false, "说清查谁，如「GitHub查 lxm5440-ai」")
                else try {
                    val client = OkHttpClient.Builder()
                        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
                    val token = Store(ctx).accountSecret("github")
                    val req = Request.Builder()
                        .url("https://api.github.com/users/" + URLEncoder.encode(q, "UTF-8"))
                        .header("User-Agent", "AP2")
                    if (token.isNotEmpty()) {
                        req.header("Authorization", "Bearer " + token)
                    }
                    val resp = client.newCall(req.build()).execute()
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) ToolResult(false, "GitHub 没查到「$q」")
                    else { val j = JSONObject(body)
                        ToolResult(true, q + "：公开仓库 " + j.optInt("public_repos") +
                            " 个，关注者 " + j.optInt("followers") + " 人") }
                } catch (_: Exception) { ToolResult(false, "GitHub 查询失败，检查网络") } })),
            pack("devkit", "插件开发与协作", listOf(SimpleTool("插件清单", "plugin_list",
                "查看已装插件", listOf("插件清单", "多节点协作"), Risk.SAFE) { _, _ ->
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
