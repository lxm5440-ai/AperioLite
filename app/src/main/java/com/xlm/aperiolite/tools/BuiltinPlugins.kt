package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.SharedHttp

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
        """{"type":"object","properties":{"text":{"type":"string","description":"用户原话，如「记账 午饭35」「导航到火车站」；不要只填英文动作词"}},"required":["text"]}"""
    override fun match(text: String): Boolean {
        val s = text.trim()
        if (keys.none { it in s }) return false
        // 问原理/问方式不是办事指令，不直达误触发（同核心工具防误触发）
        if (nameEn != "web_search" && listOf(
                "怎么", "为什么", "如何", "能不能", "可不可以",
                "是什么", "教程", "区别", "原理"
            ).any { it in s }) return false
        return true
    }
    override fun describe(text: String) =
        describeFn?.invoke(text) ?: ("执行「$name」：" + text.take(200) +
            if (text.length > 200) "…（共 " + text.length + " 字）" else "")
    override fun run(ctx: Context, text: String) = action(ctx, text)
}

private fun openUrl(ctx: Context, url: String, ok: String,
                    fail: String = "打不开，未执行"): ToolResult = try {
    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); ToolResult(true, ok)
} catch (_: Exception) { ToolResult(false, fail) }

// 全插件共用一个 OkHttp：连接池复用，搜索/读链接/GitHub 不再每次新建连接
private val sharedHttp: OkHttpClient by lazy {
    SharedHttp.base.newBuilder().connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS).build()
}
private var searchCache: Pair<String, Pair<Long, String>>? = null
private var appLabelCache: Pair<Long, List<String>>? = null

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
        // 宿主版本号以已装包为准，调用方传的旧数字不算数
        val hostCode = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                .longVersionCode.toInt()
        }.getOrDefault(hostVersionCode)
        val store = Store(ctx)
        val packs = listOf(
            pack("daily", "日常生活", listOf(SimpleTool("时间日期", "datetime",
                "查当前时间和日期", listOf("现在几点", "今天几号", "星期几"), Risk.SAFE) { _, _ ->
                ToolResult(true, SimpleDateFormat("yyyy年M月d日 EEEE HH:mm", Locale.CHINA)
                    .format(Date())) })),
            pack("web", "网页搜索", listOf(SimpleTool("网页搜索", "web_search",
                "联网搜索并返回结果摘要", listOf("搜索"), Risk.SAFE) { _, t ->
                val q = t.replace("搜索", "").replace("查一下", "").trim()
                    .trim('：', ':', ' ')
                val cached = searchCache?.takeIf { it.first == q &&
                    System.currentTimeMillis() - it.second.first < 60_000 }
                    ?.second?.second
                if (q.isEmpty()) ToolResult(false, "说清搜什么，如「搜索新闻」")
                else if (cached != null) ToolResult(true, cached)
                else try {
                    val client = sharedHttp
                    val req = Request.Builder()
                        .url("https://www.bing.com/search?format=rss&q=" +
                            URLEncoder.encode(q, "UTF-8"))
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    val body = client.newCall(req).execute().use {
                        if (!it.isSuccessful) "" else SharedHttp.limitedTruncate(it, 512 * 1024) }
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
                    else {
                        val out = "搜索「$q」：\n" + items.joinToString("\n\n")
                        searchCache = q to (System.currentTimeMillis() to out)
                        ToolResult(true, out)
                    }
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
                val caps = runCatching {
                    cm.getNetworkCapabilities(cm.activeNetwork)
                }.getOrNull()
                val net = when {
                    caps == null -> "无网络"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                    else -> "已联网"
                }
                ToolResult(true, "电量 " +
                    (if (level in 0..100) level.toString() + "%" else "未知") +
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
                    when (danger) {
                        TerminalEngine.Danger.BLOCKED ->
                            "这条命令会被拒绝（" + reason + "）：\n" + cmd
                        TerminalEngine.Danger.CONFIRM ->
                            "危险命令（" + reason + "），确认执行？\n" + cmd
                        else -> "终端执行：" + cmd
                    }
                }) { ctx, t ->
                val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
                if (cmd.isEmpty()) {
                    ToolResult(false, "说清命令，如「终端执行 ls」")
                } else if (TerminalEngine.dangerOf(cmd).first ==
                    TerminalEngine.Danger.BLOCKED) {
                    // Termux 方式也一样拦毁灭性命令,不绕过
                    ToolResult(false, TerminalEngine.dangerOf(cmd).second)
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
                    val client = sharedHttp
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
                    val (respOk, body) = client.newCall(req.build())
                        .execute().use { it.isSuccessful to
                            SharedHttp.limitedTruncate(it, 2 * 1024 * 1024) }
                    if (!respOk) ToolResult(false, "GitHub 没查到「$q」")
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
                    listOf("打开手电筒", "关闭手电筒", "开手电筒", "关手电筒")) action@{ ctx, t ->
                    try {
                        val cm = ctx.getSystemService(Context.CAMERA_SERVICE)
                            as android.hardware.camera2.CameraManager
                        val id = cm.cameraIdList.firstOrNull { cid ->
                            cm.getCameraCharacteristics(cid).get(
                                android.hardware.camera2.CameraCharacteristics
                                    .FLASH_INFO_AVAILABLE) == true
                        } ?: return@action ToolResult(false, "这台手机没闪光灯")
                        val on = when {
                            "关" in t -> false
                            "开" in t -> true
                            else -> return@action ToolResult(false,
                                "说清「打开手电筒」还是「关闭手电筒」")
                        }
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
                    val nowVol = am.getStreamVolume(stream)
                    ToolResult(true, "媒体音量已调到 " +
                        (nowVol * 100 / max.coerceAtLeast(1)) + "%")
                })),
            pack("calc", "计算换算", listOf(SimpleTool("计算", "calculator",
                "四则运算和常用单位换算", listOf("计算", "等于多少", "换算"),
                Risk.SAFE) action@{ _, t ->
                val expr = t.replace("计算", "").replace("等于多少", "")
                    .replace("换算", "").trim().trim('：', ':', ' ', '？', '?')
                // 单位换算：公里/米、斤/公斤、摄氏/华氏、MB/GB
                val conv = Regex("([0-9.]+)\\s*(公里|千米|米|厘米|英寸|斤|公斤|千克|磅|亩|平方米|小时|分钟|摄氏度|华氏度|MB|GB)")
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
                            "厘米" -> "$v 厘米 = ${v / 2.54} 英寸"
                            "英寸" -> "$v 英寸 = ${v * 2.54} 厘米"
                            "磅" -> "$v 磅 = ${v * 0.4536} 公斤"
                            "亩" -> "$v 亩 = ${v * 666.67} 平方米"
                            "平方米" -> "$v 平方米 = ${v / 666.67} 亩"
                            "小时" -> "$v 小时 = ${v * 60} 分钟"
                            "分钟" -> "$v 分钟 = ${v / 60} 小时"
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
                    if (pos != clean.length)
                        throw ArithmeticException("trailing")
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
                        ToolResult(true, "已记下：" + body.take(60) +
                            if (body.length > 500) "（只存前500字）" else "")
                    }
                }
            })),
            // 手机端对照 AP1 补齐：只加日常真好用、稳定、无需额外危险权限的；
            // 拨号/短信只打开系统界面填好，不直接拨出/发出，用户最后确认
            pack("phone", "电话短信导航", listOf(
                SimpleTool("拨号", "dial", "打开拨号盘并填好号码，不直接拨出",
                    listOf("拨打", "打电话给", "拨号")) { ctx, t ->
                    val num = Regex("[0-9+]{3,20}").find(
                        t.replace(" ", "").replace("-", ""))?.value.orEmpty()
                    if (num.isEmpty()) ToolResult(false, "说清号码，如「拨打10086」")
                    else openUrl(ctx, "tel:" + num, "已打开拨号盘，号码 " + num + "，确认再拨",
                        "拨号盘打不开，未执行")
                },
                SimpleTool("发短信", "sms_compose", "打开短信界面填好号码，不直接发出",
                    listOf("发短信给", "给号码发短信")) { ctx, t ->
                    val num = Regex("[0-9+]{3,20}").find(
                        t.replace(" ", "").replace("-", ""))?.value.orEmpty()
                    if (num.isEmpty()) ToolResult(false, "说清号码，如「发短信给10086」")
                    else {
                        // 号码后面的话当短信正文带过去,不让人重打
                        val body = t.substringAfter(num).trim()
                            .trim('：', ':', '，', ',', ' ')
                        val uri = "smsto:" + num + if (body.isNotEmpty())
                            "?body=" + URLEncoder.encode(body, "UTF-8")
                            .replace("+", "%20") else ""
                        openUrl(ctx, uri,
                            "已打开短信界面" +
                                if (body.isNotEmpty()) "，正文已填好，确认再发"
                                else "，写好确认再发",
                            "短信界面打不开，未执行")
                    }
                },
                SimpleTool("导航", "navigate", "打开地图找目的地",
                    listOf("导航到", "带我去", "导航去")) { ctx, t ->
                    val dest = t.replace("导航到", "").replace("带我去", "")
                        .replace("导航去", "").trim().trim('：', ':', ' ')
                    if (dest.isEmpty()) ToolResult(false, "说清去哪，如「导航到火车站」")
                    else openUrl(ctx, "geo:0,0?q=" +
                        URLEncoder.encode(dest, "UTF-8").replace("+", "%20"),
                        "已打开地图找「" + dest + "」", "地图打不开，未执行")
                },
                SimpleTool("分享文字", "share_text", "把文字分享到其他应用",
                    listOf("分享文字", "分享这段")) { ctx, t ->
                    val body = t.replace("分享文字", "").replace("分享这段", "")
                        .trim().trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "说清分享什么")
                    else try {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, body)
                        }
                        ctx.startActivity(Intent.createChooser(send, "分享")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开分享，选应用发送")
                    } catch (_: Exception) { ToolResult(false, "分享打不开，未执行") }
                })),
            pack("media", "音乐控制", listOf(SimpleTool("音乐控制", "media_control",
                "暂停/继续/下一首/上一首当前音乐",
                listOf("暂停音乐", "继续播放", "下一首", "上一首", "播放音乐")) { ctx, t ->
                val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                    as android.media.AudioManager
                val code = when {
                    "下一首" in t -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                    "上一首" in t -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    "暂停" in t -> android.view.KeyEvent.KEYCODE_MEDIA_PAUSE
                    "播放" in t || "继续" in t ->
                        android.view.KeyEvent.KEYCODE_MEDIA_PLAY
                    else -> -1
                }
                if (code < 0) ToolResult(false,
                    "没听清音乐动作，说「暂停音乐/继续播放/下一首」")
                else if (!am.isMusicActive &&
                    code != android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
                    ToolResult(false, "现在没在放音乐，未执行")
                else {
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN, code))
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_UP, code))
                    ToolResult(true, "已发送音乐控制：" + t.trim().take(20))
                }
            })),
            pack("screenshot", "截屏保存", listOf(SimpleTool("截屏保存", "screenshot_save",
                "截当前屏存到相册 Aperio 文件夹（通道择优）",
                listOf("截屏保存", "保存截屏", "截图保存")) { ctx, _ ->
                if (com.xlm.aperiolite.core.ChannelPolicy.bestShellChannel() == null)
                    com.xlm.aperiolite.core.ChannelPolicy.tryRestoreRoot(ctx)
                val bytes = com.xlm.aperiolite.core.ChannelPolicy
                    .captureScreenPng()?.second
                if (bytes == null) ToolResult(false,
                    "截不了屏：根/Shizuku 任一去设置→权限开启，未保存")
                else try {
                    val name = "Aperio-" + SimpleDateFormat("MMdd-HHmmss",
                        Locale.CHINA).format(Date()) + ".png"
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(MediaStore.Images.Media.RELATIVE_PATH,
                                Environment.DIRECTORY_PICTURES + "/Aperio")
                        }
                        val uri = ctx.contentResolver.insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("insert")
                        ctx.contentResolver.openOutputStream(uri)?.use {
                            it.write(bytes) } ?: throw IllegalStateException("write")
                    } else {
                        val dir = File(Environment
                            .getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_PICTURES), "Aperio")
                            .apply { mkdirs() }
                        File(dir, name).writeBytes(bytes)
                    }
                    ToolResult(true, "截屏已存到相册 Aperio 文件夹：" + name)
                } catch (_: Exception) { ToolResult(false, "截屏没存上，检查存储权限") }
            })),
            pack("webread", "读链接", listOf(SimpleTool("读链接", "read_url",
                "打开链接读正文摘录，不跳浏览器",
                listOf("读链接", "打开链接读"), Risk.SAFE) { _, t ->
                val url = Regex("https?://[^\\s，。）)】》\"']+")
                    .find(t)?.value.orEmpty()
                val host = runCatching { java.net.URI(url).host.orEmpty() }
                    .getOrDefault("")
                val privateHost = host == "localhost" ||
                    host.startsWith("192.168.") || host.startsWith("10.") ||
                    host.startsWith("127.") || host == "::1" ||
                    Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host)
                if (url.isEmpty()) ToolResult(false, "把链接发我，如「读链接 https://…」")
                else if (privateHost) ToolResult(false,
                    "内网地址不读，未执行")
                else try {
                    val client = sharedHttp
                    val req = Request.Builder().url(url)
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    // 限读 512KB,不全量进内存
                    val (code, raw) = client.newCall(req).execute().use { r ->
                        val bytes = r.body?.byteStream()?.use { input ->
                            val buf = ByteArray(512 * 1024)
                            var total = 0
                            while (total < buf.size) {
                                val n = input.read(buf, total,
                                    buf.size - total)
                                if (n < 0) break
                                total += n
                            }
                            buf.copyOf(total)
                        } ?: ByteArray(0)
                        r.code to String(bytes, Charsets.UTF_8)
                    }
                    if (code !in 200..299) ToolResult(false, "链接打不开（" + code + "）")
                    else {
                        val text = raw
                            .replace(Regex("(?is)<script.*?</script>"), " ")
                            .replace(Regex("(?is)<style.*?</style>"), " ")
                            .replace(Regex("(?i)<br[^>]*>|</p>|</div>|</li>"), "\n")
                            .replace(Regex("<[^>]+>"), " ")
                            .replace("&amp;", "&").replace("&lt;", "<")
                            .replace("&gt;", ">").replace("&quot;", "\"")
                            .replace("&#39;", "'").replace("&nbsp;", " ")
                            .lines().map { it.trim() }.filter { it.length > 1 }
                            .distinct().joinToString("\n").take(3500)
                        if (text.isBlank()) ToolResult(false, "链接里没读到正文")
                        else ToolResult(true, "链接正文：\n" + text)
                    }
                } catch (_: Exception) { ToolResult(false, "读链接失败，检查网络") }
            })),
            pack("files", "文件查找", listOf(
                SimpleTool("找文件", "find_file", "在下载目录按名字找文件",
                    listOf("找文件", "下载目录有什么", "最近下载"), Risk.SAFE) { _, t ->
                    val dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS)
                    val listed = dir.listFiles()
                    val files = listed?.filter { it.isFile }
                        ?.sortedByDescending { it.lastModified() }
                        .orEmpty()
                    val kw = t.replace("找文件", "").replace("下载目录有什么", "")
                        .replace("最近下载", "").trim().trim('：', ':', ' ')
                    val hits = if (kw.isEmpty()) files.take(15)
                        else files.filter { kw.lowercase() in it.name.lowercase() }
                            .take(15)
                    if (listed == null) ToolResult(false,
                        "读不了下载目录：去设置→权限开「文件访问」再试")
                    else if (hits.isEmpty()) ToolResult(true,
                        if (kw.isEmpty()) "下载目录是空的"
                        else "下载目录没找到带「" + kw + "」的文件")
                    else ToolResult(true, "下载目录文件：\n" + hits.joinToString("\n") {
                        it.name + "（" + (it.length() / 1024) + "KB）" })
                },
                SimpleTool("查应用", "check_app", "查某个应用装没装",
                    listOf("装了没", "有没有装"), Risk.SAFE) { ctx, t ->
                    val name = t.replace("装了没", "").replace("有没有装", "")
                        .trim().trim('：', ':', ' ', '？', '?')
                    if (name.isEmpty()) ToolResult(false, "说清查哪个应用")
                    else {
                        val pm = ctx.packageManager
                        val now = System.currentTimeMillis()
                        val labels = appLabelCache?.takeIf {
                            now - it.first < 60_000 }?.second ?: run {
                            val all = runCatching {
                                pm.getInstalledApplications(0)
                            }.getOrNull()?.mapNotNull { app ->
                                runCatching {
                                    pm.getApplicationLabel(app).toString()
                                }.getOrNull()
                            }?.distinct()
                            if (all != null) appLabelCache = now to all
                            all
                        }
                        if (labels == null) ToolResult(false,
                            "应用列表读不了，查不了装没装")
                        else {
                        val hits = labels.filter {
                            name.lowercase() in it.lowercase()
                        }.take(8)
                        if (hits.isEmpty()) ToolResult(true, "没装带「" + name + "」的应用")
                        else ToolResult(true, "已装：" + hits.joinToString("、"))
                        }
                    }
                })),
            pack("settings", "系统设置", listOf(SimpleTool("打开设置页", "open_settings",
                "打开 WiFi/蓝牙/显示/声音/电池等系统设置页",
                listOf("打开WiFi设置", "打开wifi设置", "打开WIFI设置",
                    "打开蓝牙设置", "打开显示设置", "打开声音设置",
                    "打开电池设置", "打开系统设置", "打开设置")) { ctx, t ->
                val lower = t.lowercase()
                val action = when {
                    "wifi" in lower || "wi-fi" in lower ->
                        android.provider.Settings.ACTION_WIFI_SETTINGS
                    "蓝牙" in t -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
                    "显示" in t -> android.provider.Settings.ACTION_DISPLAY_SETTINGS
                    "声音" in t -> android.provider.Settings.ACTION_SOUND_SETTINGS
                    "电池" in t -> android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
                    "系统设置" in t || t.trim() == "打开设置" ->
                        android.provider.Settings.ACTION_SETTINGS
                    else -> ""
                }
                if (action.isEmpty()) ToolResult(false,
                    "没听清打开哪个设置，说「打开WiFi设置/蓝牙设置/系统设置」")
                else try {
                    ctx.startActivity(Intent(action)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    ToolResult(true, "已打开系统设置")
                } catch (_: Exception) { ToolResult(false, "设置页打不开，未执行") }
            })),
            pack("calendar", "日程", listOf(
                SimpleTool("新建日程", "add_calendar",
                    "打开系统日历新建日程，填好标题时间，确认再保存",
                    listOf("新建日程", "加日程", "日历提醒")) { ctx, t ->
                    val title = t.replace("新建日程", "").replace("加日程", "")
                        .replace("日历提醒", "").trim().trim('：', ':', ' ')
                    if (title.isEmpty()) ToolResult(false,
                        "说清日程，如「新建日程 明天9点开会」")
                    else try {
                        val cal = java.util.Calendar.getInstance()
                        // 具体日期优先:12月20日;没写年份按今年,过了算明年
                        val md = Regex("(\\d{1,2})月(\\d{1,2})日").find(title)
                        if (md != null) {
                            val month = md.groupValues[1].toInt()
                            val day = md.groupValues[2].toInt()
                            val valid = runCatching {
                                java.time.LocalDate.of(
                                    cal.get(java.util.Calendar.YEAR),
                                    month, day)
                            }.isSuccess
                            if (!valid) throw IllegalArgumentException("date")
                            cal.set(java.util.Calendar.MONTH, month - 1)
                            cal.set(java.util.Calendar.DAY_OF_MONTH, day)
                            if (cal.timeInMillis <
                                System.currentTimeMillis() - 86400_000L)
                                cal.add(java.util.Calendar.YEAR, 1)
                        } else when {
                            "后天" in title -> cal.add(
                                java.util.Calendar.DAY_OF_YEAR, 2)
                            "明天" in title -> cal.add(
                                java.util.Calendar.DAY_OF_YEAR, 1)
                        }
                        val hm = Regex("(\\d{1,2})[:点](半|\\d{1,2})?")
                            .find(title)
                        if (hm != null) {
                            var hour = hm.groupValues[1].toInt()
                            val minute = when (hm.groupValues[2]) {
                                "半" -> 30
                                "" -> 0
                                else -> hm.groupValues[2].toInt()
                            }
                            if (hour !in 0..23 || minute !in 0..59)
                                throw IllegalArgumentException("time")
                            // 下午/晚上/中午:1-11点按下午算
                            if (hour in 1..11 && listOf(
                                    "下午", "晚上", "傍晚", "中午")
                                    .any { it in title }) hour += 12
                            cal.set(java.util.Calendar.HOUR_OF_DAY, hour)
                            cal.set(java.util.Calendar.MINUTE, minute)
                        }
                        cal.set(java.util.Calendar.SECOND, 0)
                        val intent = Intent(Intent.ACTION_INSERT).apply {
                            data = android.provider.CalendarContract.Events.CONTENT_URI
                            putExtra(android.provider.CalendarContract.Events.TITLE,
                                title)
                            putExtra(android.provider.CalendarContract
                                .EXTRA_EVENT_BEGIN_TIME, cal.timeInMillis)
                            putExtra(android.provider.CalendarContract
                                .EXTRA_EVENT_END_TIME, cal.timeInMillis + 3600_000)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        ctx.startActivity(intent)
                        ToolResult(true, "已打开日历新建「" + title.take(40) +
                            "」，确认再保存")
                    } catch (_: Exception) {
                        ToolResult(false,
                            "日程没新建：日期/时间不对或日历打不开")
                    }
                },
                SimpleTool("打开日历", "open_calendar", "打开系统日历",
                    listOf("打开日历", "看日历")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW,
                            android.provider.CalendarContract.CONTENT_URI
                                .buildUpon().appendPath("time")
                                .appendPath(System.currentTimeMillis()
                                    .toString()).build())
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开日历")
                    } catch (_: Exception) { ToolResult(false, "日历打不开") }
                })),
            pack("qr", "二维码生成", listOf(SimpleTool("生成二维码", "make_qr",
                "把文字/链接生成二维码图片存到相册 Aperio 文件夹",
                listOf("生成二维码", "做二维码")) { ctx, t ->
                val body = t.replace("生成二维码", "").replace("做二维码", "")
                    .trim().trim('：', ':', ' ')
                if (body.isEmpty()) ToolResult(false,
                    "说清内容，如「生成二维码 https://…」")
                else try {
                    val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                        body, com.google.zxing.BarcodeFormat.QR_CODE, 720, 720)
                    val bmp = android.graphics.Bitmap.createBitmap(720, 720,
                        android.graphics.Bitmap.Config.RGB_565)
                    for (x in 0 until 720) for (y in 0 until 720)
                        bmp.setPixel(x, y, if (matrix[x, y])
                            android.graphics.Color.BLACK
                            else android.graphics.Color.WHITE)
                    val name = "二维码-" + SimpleDateFormat("MMdd-HHmmss",
                        Locale.CHINA).format(Date()) + ".png"
                    val out = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.PNG,
                        100, out); bmp.recycle()
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(MediaStore.Images.Media.RELATIVE_PATH,
                                Environment.DIRECTORY_PICTURES + "/Aperio")
                        }
                        val uri = ctx.contentResolver.insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("insert")
                        ctx.contentResolver.openOutputStream(uri)?.use {
                            it.write(out.toByteArray()) }
                            ?: throw IllegalStateException("write")
                    } else {
                        val dir = File(Environment
                            .getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_PICTURES), "Aperio")
                            .apply { mkdirs() }
                        File(dir, name).writeBytes(out.toByteArray())
                    }
                    ToolResult(true, "二维码已存到相册 Aperio 文件夹：" + name)
                } catch (_: Exception) {
                    ToolResult(false, "二维码没生成，内容可能太长")
                }
            })),
            pack("ledger", "记账", listOf(SimpleTool("记账", "ledger",
                "记一笔账/看本月账本合计", listOf("记账", "看账本")) { ctx, t ->
                val f = File(ctx.filesDir, "ledger.txt")
                if ("看账本" in t) {
                    val month = SimpleDateFormat("yyyy-MM", Locale.CHINA)
                        .format(Date())
                    val lines = if (f.exists()) f.readLines()
                        .filter { it.startsWith(month) } else emptyList()
                    if (lines.isEmpty()) ToolResult(true, "本月还没有账")
                    else {
                        val sum = lines.sumOf {
                            Regex("(-?\\d+(?:\\.\\d+)?)\\s*$").find(it)
                                ?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0 }
                        ToolResult(true, "本月共 " + lines.size + " 笔，合计 " +
                            String.format(Locale.CHINA, "%.2f", sum) + " 元：\n" +
                            lines.takeLast(15).joinToString("\n"))
                    }
                } else {
                    val body = t.replace("记账", "").trim().trim('：', ':', ' ')
                    val amt = Regex("(-?\\d+(?:\\.\\d+)?)")
                        .findAll(body).lastOrNull()
                        ?.groupValues?.get(1)?.toDoubleOrNull()
                    if (body.isEmpty() || amt == null) ToolResult(false,
                        "说清账目，如「记账 午饭35」")
                    else {
                        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm",
                            Locale.CHINA).format(Date())
                        f.appendText(stamp + " " + body.take(80) + " " + amt + "\n")
                        // 账本别无限长：超过 2000 行只留最近 1500 行
                        runCatching {
                            val all = f.readLines()
                            if (all.size > 2000)
                                f.writeText(all.takeLast(1500)
                                    .joinToString("\n") + "\n")
                        }
                        ToolResult(true, "已记账：" + body.take(40))
                    }
                }
            })),
            pack("countdown", "倒数日", listOf(SimpleTool("倒数日", "countdown",
                "记一个重要日子/看还有几天",
                listOf("倒数日", "还有几天到")) { ctx, t ->
                val f = File(ctx.filesDir, "countdown.txt")
                val dateM = Regex("(\\d{4})[-年/](\\d{1,2})[-月/](\\d{1,2})")
                    .find(t)
                if (dateM != null) {
                    val name = t.replace("倒数日", "")
                        .replace(dateM.value, "").trim().trim('：', ':', ' ')
                        .ifEmpty { "重要日子" }
                    val parsed = runCatching {
                        java.time.LocalDate.of(
                            dateM.groupValues[1].toInt(),
                            dateM.groupValues[2].toInt(),
                            dateM.groupValues[3].toInt())
                    }.getOrNull()
                    if (parsed == null) ToolResult(false,
                        "日期不对，如「倒数日 2027-01-01 元旦」")
                    else {
                        val date = parsed.toString()
                        val kept = if (f.exists()) f.readLines()
                            .filter {
                                it.isNotBlank() && !it.endsWith("|" + name)
                            } else emptyList()
                        f.writeText((kept + (date + "|" + name))
                            .joinToString("\n") + "\n")
                        ToolResult(true, "已记倒数日：" + name + " " + date)
                    }
                } else {
                    val lines = if (f.exists()) f.readLines()
                        .filter { "|" in it } else emptyList()
                    if (lines.isEmpty()) ToolResult(true,
                        "还没有倒数日，如「倒数日 2027-01-01 元旦」")
                    else {
                        val today = java.time.LocalDate.now()
                        ToolResult(true, lines.mapNotNull { line ->
                            val parts = line.split("|", limit = 2)
                            runCatching {
                                val d = java.time.LocalDate.parse(parts[0])
                                val days = java.time.temporal.ChronoUnit
                                    .DAYS.between(today, d)
                                parts[1] + "（" + parts[0] + "）" + when {
                                    days > 0 -> "还有 " + days + " 天"
                                    days == 0L -> "就是今天"
                                    else -> "已过 " + (-days) + " 天"
                                }
                            }.getOrNull()
                        }.joinToString("\n"))
                    }
                }
            })),
            pack("texttools", "文本工具", listOf(
                SimpleTool("字数统计", "word_count", "统计字数/行数",
                    listOf("字数统计", "数一下字数"), Risk.SAFE) { _, t ->
                    val body = t.replace("字数统计", "").replace("数一下字数", "")
                        .trim().trim('：', ':', ' ')
                    if (body.isEmpty()) ToolResult(false, "把文字发我")
                    else ToolResult(true, "共 " + body.length + " 字，" +
                        body.lines().size + " 行，不含空格 " +
                        body.count { !it.isWhitespace() } + " 字")
                },
                SimpleTool("随机密码", "random_password",
                    "生成随机密码并复制到剪贴板（不在聊天里显示明文）",
                    listOf("随机密码", "生成密码")) { ctx, t ->
                    val len = Regex("(\\d{1,2})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()?.coerceIn(8, 32) ?: 16
                    val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz" +
                        "23456789!@#%*+-"
                    val rnd = java.security.SecureRandom()
                    val pwd = buildString {
                        repeat(len) { append(chars[rnd.nextInt(chars.length)]) }
                    }
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData
                        .newPlainText("Aperio", pwd))
                    // 明文不进聊天历史/备份,只进剪贴板
                    ToolResult(true, "随机密码已生成并复制到剪贴板（" +
                        len + " 位，粘贴使用；不在聊天里显示）")
                },
                SimpleTool("随机数", "random_number", "抽一个随机数/掷骰子",
                    listOf("随机数", "掷骰子", "抽个号"), Risk.SAFE) { _, t ->
                    val max = Regex("(\\d{1,6})").find(t)?.groupValues?.get(1)
                        ?.toIntOrNull()?.coerceIn(2, 100000) ?: 6
                    val v = java.security.SecureRandom().nextInt(max) + 1
                    ToolResult(true, "1 到 " + max + " 抽中：" + v)
                })),
            pack("quickopen", "快捷打开", listOf(
                SimpleTool("打开相机", "open_camera", "打开相机拍照",
                    listOf("打开相机", "拍照")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(
                            android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开相机")
                    } catch (_: Exception) { ToolResult(false, "相机打不开") }
                },
                SimpleTool("打开相册", "open_gallery", "打开相册看照片",
                    listOf("打开相册", "看相册")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW,
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开相册")
                    } catch (_: Exception) { ToolResult(false, "相册打不开") }
                },
                SimpleTool("打开下载目录", "open_downloads",
                    "打开系统文件管理器的下载目录",
                    listOf("打开下载目录", "打开文件管理器")) { ctx, _ ->
                    try {
                        ctx.startActivity(Intent(
                            android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(true, "已打开下载目录")
                    } catch (_: Exception) {
                        ToolResult(false, "文件管理器打不开")
                    }
                })),
            pack("netspeed", "网速测试", listOf(SimpleTool("网速测试", "net_speed",
                "测当前下载速度", listOf("网速测试", "测网速"), Risk.SAFE) { _, _ ->
                try {
                    val req = Request.Builder()
                        .url("https://www.bing.com/favicon.ico")
                        .header("User-Agent", "Mozilla/5.0 Aperio").build()
                    val t0 = System.nanoTime()
                    var bytes = 0L
                    // 连下 3 次小文件取总耗时，估个量级，不假装精确实测
                    repeat(3) {
                        sharedHttp.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful)
                                bytes += resp.body?.bytes()?.size ?: 0
                        }
                    }
                    val sec = (System.nanoTime() - t0) / 1e9
                    if (bytes == 0L || sec <= 0) ToolResult(false,
                        "网速没测出来，检查网络")
                    else ToolResult(true, "网络响应约 " +
                        String.format(Locale.CHINA, "%.0f", sec * 1000 / 3) +
                        " 毫秒/次，下载约 " +
                        String.format(Locale.CHINA, "%.1f",
                            bytes * 8 / sec / 1000) + " Kbps（小文件估算）")
                } catch (_: Exception) {
                    ToolResult(false, "网速测试失败，检查网络")
                }
            })),
            pack("deviceinfo", "设备信息", listOf(SimpleTool("设备信息",
                "device_info", "型号、系统版本、屏幕和网络地址",
                listOf("设备信息", "手机型号", "安卓版本"), Risk.SAFE) { ctx, _ ->
                val dm = ctx.resources.displayMetrics
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as ConnectivityManager
                val ip = runCatching {
                    val props = cm.getLinkProperties(cm.activeNetwork)
                    props?.linkAddresses?.firstOrNull {
                        it.address is java.net.Inet4Address
                    }?.address?.hostAddress
                }.getOrNull().orEmpty()
                ToolResult(true, Build.MANUFACTURER + " " + Build.MODEL +
                    "，Android " + Build.VERSION.RELEASE + "（API " +
                    Build.VERSION.SDK_INT + "），屏幕 " + dm.widthPixels +
                    "×" + dm.heightPixels +
                    (if (ip.isNotEmpty()) "，IP " + ip else ""))
            })),
            pack("shizuku", "Shizuku通道", listOf(SimpleTool("Shizuku命令",
                "shizuku_cmd", "用 Shizuku 执行命令（确认后，仅用户明确要求时）",
                listOf("Shizuku执行", "shizuku执行"),
                describeFn = { t -> "Shizuku 执行：\n" + t
                    .replace("Shizuku执行", "").replace("shizuku执行", "")
                    .trim() }) { _, t ->
                val cmd = t.replace("Shizuku执行", "")
                    .replace("shizuku执行", "").trim()
                if (cmd.isEmpty()) ToolResult(false, "说清命令，如「Shizuku执行 id」")
                else if (TerminalEngine.dangerOf(cmd).first ==
                    TerminalEngine.Danger.BLOCKED)
                    ToolResult(false, TerminalEngine.dangerOf(cmd).second)
                else {
                    val (ok, out) = com.xlm.aperiolite.core.ShizukuChannel
                        .runShell(cmd)
                    ToolResult(ok, out)
                }
            })),
            pack("root", "根通道", listOf(SimpleTool("根命令", "root_cmd",
                "用根权限执行命令（确认后，仅用户明确要求时）",
                listOf("根执行", "用根执行"),
                describeFn = { t -> "根执行：\n" + t
                    .replace("根执行", "").replace("用根执行", "").trim() }
            ) { ctx, t ->
                val cmd = t.replace("根执行", "").replace("用根执行", "").trim()
                if (cmd.isEmpty()) ToolResult(false, "说清命令，如「根执行 id」")
                else if (TerminalEngine.dangerOf(cmd).first ==
                    TerminalEngine.Danger.BLOCKED)
                    ToolResult(false, TerminalEngine.dangerOf(cmd).second)
                else {
                    // 进程重启后 rootGranted 会丢：明确说根执行时后台验一次恢复
                    com.xlm.aperiolite.core.ChannelPolicy.tryRestoreRoot(ctx)
                    val (ok, out) = com.xlm.aperiolite.core.ChannelPolicy.runRoot(cmd)
                    ToolResult(ok, out)
                } })),
        )
        // 插件清单里给一句"这样说",用户不用猜触发词
        val examples = mapOf(
            "daily" to "这样说：现在几点", "web" to "这样说：搜索新闻",
            "system" to "这样说：电量", "document" to "这样说：生成文档：内容",
            "notifications" to "这样说：最近通知",
            "terminal" to "这样说：终端执行 ls",
            "account" to "这样说：GitHub查 用户名",
            "clipboard" to "这样说：读剪贴板",
            "devicectl" to "这样说：打开手电筒 / 音量调到50",
            "calc" to "这样说：计算 12*8", "notes" to "这样说：记一下 内容",
            "phone" to "这样说：拨打10086 / 导航到火车站",
            "media" to "这样说：暂停音乐 / 下一首",
            "screenshot" to "这样说：截屏保存",
            "webread" to "这样说：读链接 https://…",
            "files" to "这样说：找文件 名字 / 微信装了没",
            "settings" to "这样说：打开WiFi设置",
            "calendar" to "这样说：新建日程 明天晚上7点开会",
            "qr" to "这样说：生成二维码 https://…",
            "ledger" to "这样说：记账 午饭35 / 看账本",
            "countdown" to "这样说：倒数日 2027-01-01 元旦",
            "texttools" to "这样说：字数统计 … / 随机密码",
            "quickopen" to "这样说：打开相机 / 打开相册",
            "netspeed" to "这样说：测网速",
            "deviceinfo" to "这样说：设备信息",
            "shizuku" to "这样说：Shizuku执行 id",
            "root" to "这样说：根执行 id")
        val essentialIds = setOf("daily", "system")
        val removed = store.removedPlugins()
        val disabled = store.pluginDisabled()
        packs.forEach { (manifest, plugin) ->
            if (manifest.id in removed) return@forEach
            val withExample = manifest.copy(
                description = manifest.description.ifEmpty {
                    examples[manifest.id].orEmpty() })
            val m = if (manifest.id in essentialIds)
                withExample.copy(essential = true,
                    description = withExample.description +
                        " · 必要插件，只能开关不能删除")
            else withExample
            val r = PluginRegistry.register(m, plugin, hostCode)
            // 注册失败不假装成功:不去开关同名包,原因留到插件页明说
            if (r.ok) PluginRegistry.setEnabled(m.id, m.id !in disabled)
            else store.scriptMigrationNotice = r.text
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
            val r = PluginRegistry.register(m, plugin, hostCode)
            if (r.ok) PluginRegistry.setEnabled(cp.id, cp.id !in disabled)
            else store.scriptMigrationNotice = r.text +
                "（在脚本与包里改名或删除这个插件）"
        }
    }
}
