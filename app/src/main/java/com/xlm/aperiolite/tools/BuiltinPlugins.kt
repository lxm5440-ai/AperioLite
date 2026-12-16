package com.xlm.aperiolite.tools

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.MediaStore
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
    private val describeFn: ((String) -> String)? = null,
    private val action: (Context, String) -> ToolResult
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}"""
    override fun match(text: String) = keys.any { it in text }
    override fun describe(text: String) =
        describeFn?.invoke(text) ?: ("执行「$name」：" + text.take(60))
    override fun run(ctx: Context, text: String) = action(ctx, text)
}

private fun openUrl(ctx: Context, url: String, ok: String): ToolResult = try {
    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); ToolResult(true, ok)
} catch (_: Exception) { ToolResult(false, "打不开浏览器，未执行") }

object BuiltinPlugins {
    private fun pack(
        id: String, name: String, tools: List<Tool>,
        essential: Boolean = false, description: String = ""
    ): Pair<PluginManifest, Plugin> = PluginManifest(id, name, "1.0.0", 1, 1,
            essential = essential, description = description) to object : Plugin {
            override val name = name; override fun tools() = tools
        }

    /** 用户代码插件：真 JS 代码，注册成工具走同一确认闸门。 */
    fun codePack(plugin: CodePlugin): Pair<PluginManifest, Plugin> =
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
            pack("web", "网页搜索", listOf(SimpleTool("网页搜索", "web_search",
                "联网搜索并返回结果摘要", listOf("搜索", "查一下"), Risk.SAFE) { _, t ->
                val q = t.replace("搜索", "").replace("查一下", "").trim()
                    .trim('：', ':', ' ')
                if (q.isEmpty()) ToolResult(false, "说清搜什么，如「搜索天气」")
                else try {
                    val client = OkHttpClient.Builder()
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(15, TimeUnit.SECONDS).build()
                    val req = Request.Builder()
                        .url("https://www.bing.com/search?format=rss&q=" +
                            URLEncoder.encode(q, "UTF-8"))
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    val body = client.newCall(req).execute().use {
                        if (!it.isSuccessful) "" else it.body?.string().orEmpty() }
                    fun clean(x: String) = x.replace(Regex("<[^>]+>"), "")
                        .replace("&amp;", "&").replace("&lt;", "<")
                        .replace("&gt;", ">").replace("&quot;", "\"")
                        .replace("&#39;", "'").trim()
                    val items = Regex(
                        "<item>.*?<title>(.*?)</title>.*?<link>(.*?)</link>" +
                            "(?:.*?<description>(.*?)</description>)?",
                        setOf(RegexOption.DOT_MATCHES_ALL))
                        .findAll(body).take(5).map { m ->
                            clean(m.groupValues[1]) + "\n" +
                                clean(m.groupValues[3]).take(160) + "\n" +
                                clean(m.groupValues[2])
                        }.toList()
                    if (items.isEmpty())
                        ToolResult(false, "没搜到「$q」，换个说法再试")
                    else ToolResult(true, "搜索「$q」：\n" +
                        items.joinToString("\n\n"))
                } catch (_: Exception) {
                    ToolResult(false, "搜索失败，检查网络")
                } })),
            pack("system", "系统工具", listOf(SimpleTool("系统状态", "system_status",
                "电量、充电、存储、内存和网络", listOf("电量", "存储空间", "系统状态"),
                Risk.SAFE) { ctx, _ ->
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val charging = bm.isCharging
                val stat = StatFs(Environment.getDataDirectory().path)
                val freeGb = stat.availableBytes / 1024 / 1024 / 1024
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                val freeMem = mi.availMem / 1024 / 1024
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as ConnectivityManager
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                val net = when {
                    caps == null -> "无网络"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                    else -> "已联网"
                }
                ToolResult(true, "电量 " + level + "%" +
                    (if (charging) "（充电中）" else "") +
                    "，可用存储约 " + freeGb + "GB，可用内存约 " + freeMem +
                    "MB，网络 " + net) })),
            pack("document", "文档", listOf(SimpleTool("生成文档", "make_doc",
                "把内容存成文档到下载目录", listOf("生成文档", "存成文件")) { ctx, t ->
                val body = t.replace("生成文档", "").replace("存成文件", "")
                    .trim().trim('：', ':', ' ')
                if (body.isEmpty()) ToolResult(false, "说清文档内容，如「生成文档：……」")
                else try {
                    val title = body.lineSequence().firstOrNull().orEmpty()
                        .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-").take(24)
                        .ifBlank { "文档" }
                    val name = title + "-" +
                        SimpleDateFormat("MMdd-HHmm", Locale.CHINA).format(Date()) + ".txt"
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, name)
                            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                            put(MediaStore.Downloads.RELATIVE_PATH,
                                Environment.DIRECTORY_DOWNLOADS)
                        }
                        val uri = ctx.contentResolver.insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("insert")
                        ctx.contentResolver.openOutputStream(uri)?.use {
                            it.write(body.toByteArray(Charsets.UTF_8)) }
                            ?: throw IllegalStateException("write")
                    } else {
                        val dir = Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
                        File(dir, name).writeText(body)
                    }
                    ToolResult(true, "已存到下载目录：" + name)
                } catch (_: Exception) {
                    ToolResult(false, "文档没存上，检查存储权限")
                } })),
            pack("notifications", "通知", listOf(SimpleTool("最近通知",
                "recent_notifications", "查看最近收到的通知",
                listOf("最近通知", "有什么通知", "查看通知"), Risk.SAFE) { ctx, _ ->
                if (!ApNotificationListener.running)
                    ToolResult(false,
                        "通知读取没开，先去设置→权限开启，未读取")
                else {
                    val list = ApNotificationListener.snapshot().take(10)
                    if (list.isEmpty()) ToolResult(true, "最近没有通知")
                    else ToolResult(true, "最近通知：\n" + list.joinToString("\n") {
                        val label = runCatching {
                            val pm = ctx.packageManager
                            pm.getApplicationLabel(
                                pm.getApplicationInfo(it.first, 0)).toString()
                        }.getOrDefault(it.first)
                        label + "：" + listOf(it.second, it.third)
                            .filter { x -> x.isNotBlank() }.joinToString(" ")
                    })
                } })),
            pack("terminal", "终端", listOf(SimpleTool("终端", "terminal",
                "常用命令都能跑，curl/wget 下载到下载目录，危险命令先确认" +
                    "（方式/超时在设置→手机终端配置）",
                listOf("终端执行", "运行命令"), Risk.CONFIRM,
                describeFn = { t ->
                    val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
                    val (danger, reason) = TerminalEngine.dangerOf(cmd)
                    if (danger == TerminalEngine.Danger.CONFIRM)
                        "危险命令（" + reason + "），确认执行？\n" + cmd
                    else "终端执行：" + cmd.take(80)
                }) { ctx, t ->
                val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
                if (cmd.isEmpty()) {
                    ToolResult(false, "说清命令，如「终端执行 ls」")
                } else {
                    val store = Store(ctx)
                    // 默认工作目录就是下载目录
                    val workDirPath = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS).absolutePath
                    val cwd = File(workDirPath).takeIf { it.isDirectory }
                        ?: ctx.filesDir
                    if (store.terminalMode == "termux" &&
                        !TerminalEngine.isDownload(cmd)) {
                        val installed = runCatching {
                            ctx.packageManager.getPackageInfo("com.termux", 0); true
                        }.getOrDefault(false)
                        if (!installed) {
                            ToolResult(false, "已选 Termux 但没装：去设置→手机终端" +
                                "切回内置终端，未执行")
                        } else try {
                            val intent = Intent("com.termux.RUN_COMMAND").apply {
                                setClassName("com.termux",
                                    "com.termux.app.RunCommandService")
                                putExtra("com.termux.RUN_COMMAND_PATH",
                                    "/data/data/com.termux/files/usr/bin/sh")
                                putExtra("com.termux.RUN_COMMAND_ARGUMENTS",
                                    arrayOf("-c", cmd))
                                putExtra("com.termux.RUN_COMMAND_WORKDIR",
                                    cwd.absolutePath)
                                putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                            }
                            ctx.startService(intent)
                            ToolResult(true, "已发给 Termux 执行「" + cmd + "」")
                        } catch (_: Exception) {
                            ToolResult(false, "Termux 没授权外部应用：去设置→手机终端" +
                                "按步骤配置后重启 Termux，未执行")
                        }
                    } else {
                        val timeout = if (TerminalEngine.isDownload(cmd))
                            maxOf(store.terminalTimeoutSec, 600)
                        else store.terminalTimeoutSec
                        val r = TerminalEngine.run(ctx, cmd, cwd, timeout)
                        ToolResult(r.ok, r.text)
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
            // 插件宁缺毋滥：只加日常真好用、稳定、无需额外权限的
            pack("clipboard", "剪贴板", listOf(
                SimpleTool("读剪贴板", "clipboard_read", "读剪贴板内容",
                    listOf("剪贴板有什么", "读剪贴板"), Risk.SAFE) { ctx, _ ->
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    val t = cm.primaryClip?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                    if (t.isBlank()) ToolResult(true, "剪贴板是空的")
                    else ToolResult(true, "剪贴板：" + t.take(1000))
                },
                SimpleTool("写剪贴板", "clipboard_write", "把文字复制到剪贴板",
                    listOf("复制到剪贴板")) { ctx, t ->
                    val body = t.replace("复制到剪贴板", "").trim()
                        .trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "说清复制什么")
                    else {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData
                            .newPlainText("Aperio", body))
                        ToolResult(true, "已复制到剪贴板")
                    }
                })),
            pack("devicectl", "设备控制", listOf(
                SimpleTool("手电筒", "flashlight", "开关手电筒",
                    listOf("打开手电筒", "关闭手电筒", "手电筒")) action@{ ctx, t ->
                    try {
                        val cm = ctx.getSystemService(Context.CAMERA_SERVICE)
                            as android.hardware.camera2.CameraManager
                        val id = cm.cameraIdList.firstOrNull { cid ->
                            cm.getCameraCharacteristics(cid).get(
                                android.hardware.camera2.CameraCharacteristics
                                    .FLASH_INFO_AVAILABLE) == true
                        } ?: return@action ToolResult(false, "这台手机没闪光灯")
                        val on = "关" !in t
                        cm.setTorchMode(id, on)
                        ToolResult(true, if (on) "手电筒已打开" else "手电筒已关闭")
                    } catch (_: Exception) {
                        ToolResult(false, "手电筒开关失败，可能正被相机占用")
                    }
                },
                SimpleTool("音量", "volume", "调媒体音量大小/静音",
                    listOf("音量调到", "音量最大", "静音", "取消静音")) action@{ ctx, t ->
                    val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                        as android.media.AudioManager
                    val stream = android.media.AudioManager.STREAM_MUSIC
                    val max = am.getStreamMaxVolume(stream)
                    val pct = Regex("(\\d{1,3})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()
                    val target = when {
                        "取消静音" in t -> max / 2
                        "静音" in t -> 0
                        "最大" in t -> max
                        pct != null -> (max * pct.coerceIn(0, 100) / 100)
                        else -> return@action ToolResult(false,
                            "说清音量，如「音量调到50」")
                    }
                    am.setStreamVolume(stream, target, 0)
                    ToolResult(true, "媒体音量已调到 " +
                        (target * 100 / max.coerceAtLeast(1)) + "%")
                })),
            pack("calc", "计算换算", listOf(SimpleTool("计算", "calculator",
                "四则运算和常用单位换算", listOf("计算", "等于多少", "换算"),
                Risk.SAFE) action@{ _, t ->
                val expr = t.replace("计算", "").replace("等于多少", "")
                    .replace("换算", "").trim().trim('：', ':', ' ', '？', '?')
                // 单位换算：公里/米、斤/公斤、摄氏/华氏、MB/GB
                val conv = Regex("([0-9.]+)\\s*(公里|千米|米|斤|公斤|千克|摄氏度|华氏度|MB|GB)")
                    .find(expr)
                if (conv != null) {
                    val v = conv.groupValues[1].toDoubleOrNull()
                    if (v != null) {
                        val out = when (conv.groupValues[2]) {
                            "公里", "千米" -> "$v 公里 = ${v * 1000} 米"
                            "米" -> "$v 米 = ${v / 1000} 公里"
                            "斤" -> "$v 斤 = ${v / 2} 公斤"
                            "公斤", "千克" -> "$v 公斤 = ${v * 2} 斤"
                            "摄氏度" -> "$v 摄氏度 = ${v * 9 / 5 + 32} 华氏度"
                            "华氏度" -> "$v 华氏度 = ${(v - 32) * 5 / 9} 摄氏度"
                            "MB" -> "$v MB = ${v / 1024} GB"
                            else -> "$v GB = ${v * 1024} MB"
                        }
                        return@action ToolResult(true, out)
                    }
                }
                // 安全四则：只允许数字和 + - * / ( ) .，递归下降求值
                val clean = expr.replace("×", "*").replace("÷", "/")
                    .replace("＋", "+").replace("－", "-").replace(" ", "")
                if (clean.isEmpty() || !clean.all { it in "0123456789+-*/()." })
                    return@action ToolResult(false,
                        "说清算式，如「计算 12*8+5」或「换算 3公里」")
                var pos = 0
                // 局部函数不提升、互递归不能前向引用：parseExpr 先占位后赋值
                var parseExpr: () -> Double = { 0.0 }
                fun peek(): Char? = clean.getOrNull(pos)
                fun parseFactor(): Double {
                    if (peek() == '(') {
                        pos++; val v = parseExpr()
                        if (peek() == ')') pos++
                        return v
                    }
                    if (peek() == '-') { pos++; return -parseFactor() }
                    val start = pos
                    while (peek()?.let { it.isDigit() || it == '.' } == true) pos++
                    return clean.substring(start, pos).toDouble()
                }
                fun parseTerm(): Double {
                    var v = parseFactor()
                    while (peek() == '*' || peek() == '/') {
                        val op = clean[pos++]; val r = parseFactor()
                        if (op == '/' && r == 0.0)
                            throw ArithmeticException("div0")
                        v = if (op == '*') v * r else v / r
                    }
                    return v
                }
                parseExpr = {
                    var v = parseTerm()
                    while (peek() == '+' || peek() == '-') {
                        val op = clean[pos++]; val r = parseTerm()
                        v = if (op == '+') v + r else v - r
                    }
                    v
                }
                try {
                    val v = parseExpr()
                    val out = if (v == v.toLong().toDouble()) v.toLong().toString()
                        else String.format(Locale.CHINA, "%.4f", v)
                            .trimEnd('0').trimEnd('.')
                    ToolResult(true, expr + " = " + out)
                } catch (_: Exception) {
                    ToolResult(false, "算式不对或除以零，未计算")
                }
            })),
            pack("notes", "随手记", listOf(SimpleTool("随手记", "quick_note",
                "记一句话/看最近记录", listOf("记一下", "随手记", "看记录")) { ctx, t ->
                val f = File(ctx.filesDir, "quick-notes.txt")
                if ("看记录" in t) {
                    val lines = if (f.exists()) f.readLines()
                        .filter { it.isNotBlank() }.takeLast(10) else emptyList()
                    if (lines.isEmpty()) ToolResult(true, "还没有记录")
                    else ToolResult(true, "最近记录：\n" + lines.joinToString("\n"))
                } else {
                    val body = t.replace("记一下", "").replace("随手记", "")
                        .trim().trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "说清记什么")
                    else {
                        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                            .format(Date())
                        f.appendText(stamp + " " + body.take(500) + "\n")
                        ToolResult(true, "已记下：" + body.take(60))
                    }
                }
            })),
            pack("shizuku", "Shizuku通道", listOf(SimpleTool("Shizuku命令",
                "shizuku_cmd", "用 Shizuku 执行命令（确认后）",
                listOf("Shizuku执行", "shizuku执行")) { _, t ->
                val cmd = t.replace("Shizuku执行", "")
                    .replace("shizuku执行", "").trim()
                if (cmd.isEmpty()) ToolResult(false, "说清命令，如「Shizuku执行 id」")
                else {
                    val (ok, out) = com.xlm.aperiolite.core.ShizukuChannel
                        .runShell(cmd)
                    ToolResult(ok, out)
                }
            })),
            pack("root", "根通道", listOf(SimpleTool("根命令", "root_cmd",
                "用根权限执行命令（确认后）", listOf("根执行", "用根执行")) { ctx, t ->
                val cmd = t.replace("根执行", "").replace("用根执行", "").trim()
                if (cmd.isEmpty()) ToolResult(false, "说清命令，如「根执行 id」")
                else {
                    // 进程重启后 rootGranted 会丢：明确说根执行时后台验一次恢复
                    com.xlm.aperiolite.core.ChannelPolicy.tryRestoreRoot(ctx)
                    val (ok, out) = com.xlm.aperiolite.core.ChannelPolicy.runRoot(cmd)
                    ToolResult(ok, out)
                } })),
        )
        val essentialIds = setOf("daily", "system")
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
