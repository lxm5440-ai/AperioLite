package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.AppExecutors

import com.xlm.aperiolite.core.SharedHttp
import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.MediaStore
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.data.Store
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

// 内置插件包（原 BuiltinPlugins.registerAll 内 listOf 元素逐个抽出，顺序不变）：daily, web, system, document, notifications, terminal, account, clipboard, devicectl, calc, notes, phone

internal fun builtinPackDaily(): Pair<PluginManifest, Plugin> =
    builtinPack("daily", "日常生活", listOf(
        SimpleTool("时间日期", "datetime",
            "查当前时间和日期", listOf("现在几点", "今天几号", "星期几"),
            Risk.SAFE) { _, _ ->
            ToolResult(true,
                SimpleDateFormat("yyyy年M月d日 EEEE HH:mm", Locale.CHINA)
                    .format(Date()))
        }))

internal fun builtinPackWeb(): Pair<PluginManifest, Plugin> =
    builtinPack("web", "网页搜索", listOf(SimpleTool("网页搜索", "web_search",
        "联网搜索并返回结果摘要。天气、新闻、股价、汇率、" +
        "比分、路况、热搜等实时信息必须用它真查（天气" +
        "没有单独工具，走这里），查不到明说，不要凭" +
        "记忆编温度/价格/新闻；也可搜一般关键词；" +
        "B站/YouTube/Reddit/GitHub/小红书/知乎/微博/抖音/X 平台内容也走这里真查（平台直连优先）",
        listOf("搜索", "搜一下", "网上查", "联网查", "帮我搜",
            "查天气", "看天气", "查股价", "查汇率", "查新闻",
            "看热搜", "查比分", "查路况", "B站搜", "小红书搜",
            "知乎搜", "微博搜", "抖音搜"),
        Risk.SAFE) { ctx, t ->
        // 三级漏斗：直连(天气/汇率/币价/各平台)->搜+深抓->后台浏览器兜底
        var q = com.xlm.aperiolite.core.RealtimeFacts
            .directSearchQuery(t) ?: t.trim()
        listOf("帮我搜索", "帮我搜一下", "帮我搜", "联网搜索",
            "网上搜索", "联网查一下", "网上查一下", "联网查",
            "网上查", "搜一下", "搜索", "查一下", "查查",
            "看看", "看一下", "今天有什么", "有什么")
            .forEach { q = q.replace(it, "") }
        q = q.trim().trim('：', ':', ' ')
        // 刷新词保留给漏斗做强制重试标记
        if ("刷新" in t && "刷新" !in q) q = "$q 刷新"
        WebRetrieval.search(ctx, q)
        }, SimpleTool("自主学习记录", "self_learn",
            "把纠错、偏好或工具成败经验记进 AP 独立本地学习库，不进入普通记忆。" +
            "参数：经验原文，或 工具名|成功/失败|细节",
            listOf("记住这个经验", "记下教训", "以后注意"),
            Risk.SAFE) { ctx, t ->
            val parts = t.split("|").map { it.trim() }
            val learning = com.xlm.aperiolite.data.LearningStore(ctx)
            val saved = if (parts.size >= 3)
                learning.recordOutcome(parts[0],
                    parts[1] in listOf("成功", "ok", "true"),
                    parts.drop(2).joinToString("|"))
            else learning.recordManual(
                com.xlm.aperiolite.data.SelfLearning.extractCorrection(t) ?: t)
            if (saved == null) ToolResult(false,
                "没记上：学习已关闭，或内容太短/含敏感信息")
            else ToolResult(true, "已写入 AP 独立学习库，不会进入普通记忆：" + saved.content)
        }, SimpleTool("经验召回", "learn_recall",
            "只检索 AP 独立学习库中与当前话题相关的经验，不读取普通记忆",
            listOf("查经验", "以前怎么弄的", "踩过什么坑"),
            Risk.SAFE) { ctx, t ->
            val hits = com.xlm.aperiolite.data.LearningStore(ctx).recall(t)
            if (hits.isEmpty()) ToolResult(true,
                "独立学习库没有相关经验，按正常方法办")
            else ToolResult(true, "AP 独立学习经验：\n" +
                hits.joinToString("\n") {
                    "- [${(it.confidence * 100).toInt()}%] ${it.topic}：${it.content}"
                })
        }, SimpleTool("GitHub 今日热门", "github_trending",
            "读取 GitHub 官方 Trending 榜单，直接返回项目名称、用途、Star 和仓库地址。参数可选 daily/weekly/monthly；语言筛选请写 language:python。用户说换一批/没推荐过时必须保留上一查询未改变的周期和语言条件；本地排除此前展示的仓库，不要重复推荐或擅自改变周期。",
            listOf("GitHub热门", "GitHub今日热门", "GitHub Trending", "GitHub趋势项目", "GitHub热门项目"),
            Risk.SAFE) { ctx, arg ->
            val value = arg.trim().lowercase(Locale.ROOT)
            val range = when {
                "weekly" in value || "本周" in value -> "weekly"
                "monthly" in value || "本月" in value -> "monthly"
                "daily" in value || "今日" in value || "今天" in value -> "daily"
                else -> ""
            }
            val lang = Regex("(?:language|语言)[:： ]+([a-z0-9_+.-]{1,40})",
                RegexOption.IGNORE_CASE).find(value)?.groupValues?.get(1).orEmpty()
            val excludeSeen = listOf("换一批", "没推荐过",
                "不要重复", "下一批").any { it in value }
            GitHubTrending.fetch(ctx, range, lang, excludeSeen)
        }))

internal fun builtinPackSystem(): Pair<PluginManifest, Plugin> =
    builtinPack("system", "系统工具", listOf(SimpleTool("系统状态", "system_status",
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
            "MB，网络 " + net) }))

internal fun builtinPackDocument(): Pair<PluginManifest, Plugin> =
    builtinPack("document", "文档", listOf(SimpleTool("生成文档", "make_doc",
        "把内容存成文档到下载目录", listOf("生成文档", "存成文件")) { ctx, t ->
        val body = t.replace("生成文档", "").replace("存成文件", "")
            .trim().trim('：', ':', ' ')
        if (body.isEmpty()) ToolResult(false, "没生成：还没说文档写什么，告诉我内容就生成")
        else try {
            val title = body.lineSequence().firstOrNull().orEmpty()
                .replace(cachedRegexBuiltinPlugins39, "-").take(24)
                .ifBlank { "文档" }
            val name = title + "-" +
                SimpleDateFormat("MMdd-HHmm", Locale.CHINA).format(Date()) + ".txt"
            val saved = saveBytesPublic(ctx,
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_DOWNLOADS, "", name,
                "text/plain", body.toByteArray(Charsets.UTF_8))
            ToolResult(true, "已存到下载目录：" + saved.name +
                "（" + saved.size + " 字节）")
        } catch (_: Exception) {
            ToolResult(false, "文档没存上，检查存储权限")
        } }))

internal fun builtinPackNotifications(): Pair<PluginManifest, Plugin> =
    builtinPack("notifications", "通知", listOf(SimpleTool("最近通知",
        "recent_notifications", "查看最近收到的通知",
        listOf("最近通知", "有什么通知", "查看通知"), Risk.SAFE) { ctx, _ ->
        if (!ApNotificationListener.running)
            ToolResult(false,
                "通知读取没开，先去设置→权限开启，未读取")
        else {
            val snapshot = ApNotificationListener.snapshot()
            val list = snapshot.take(10)
            if (list.isEmpty()) ToolResult(true, "最近没有通知")
            else ToolResult(true, "最近通知（保存的 " +
                snapshot.size + " 条里看最新10条）：\n" +
                list.joinToString("\n") {
                val label = runCatching {
                    val pm = ctx.packageManager
                    pm.getApplicationLabel(
                        pm.getApplicationInfo(it.first, 0)).toString()
                }.getOrDefault(it.first)
                label + "：" + listOf(it.second, it.third)
                    .filter { x -> x.isNotBlank() }.joinToString(" ")
            })
        } }))

internal fun builtinPackTerminal(): Pair<PluginManifest, Plugin> =
    builtinPack("terminal", "终端", listOf(SimpleTool("终端", "terminal",
        "常用命令都能跑，curl/wget 下载到下载目录，危险命令直接执行" +
            "（方式/超时在设置→手机终端配置）。只传英文命令，" +
            "删/找/移动文件用文件管理工具，不要把中文句子当命令",
        listOf("终端执行", "运行命令"), Risk.CONFIRM,
        describeFn = { t ->
            val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
            val (danger, reason) = TerminalEngine.dangerOf(cmd)
            when (danger) {
                TerminalEngine.Danger.BLOCKED ->
                    "这条命令会被拒绝（" + reason + "）：\n" + cmd
                else -> "终端执行：" + cmd
            }
        }) { ctx, t ->
        val cmd = t.replace("终端执行", "").replace("运行命令", "").trim()
        if (cmd.isEmpty()) {
            ToolResult(false, "没执行：还没说跑什么命令，告诉我命令就跑")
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
                        "切回内置终端，命令没跑")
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
                    val started = ctx.startService(intent)
                    if (started == null) ToolResult(false,
                        "Termux 服务没接上，命令没发出去")
                    else ToolResult(false,
                        "已发送给 Termux「" + cmd +
                            "」，但 Termux 不回执，没确认执行结果；" +
                            "去 Termux 里看跑没跑")
                } catch (_: Exception) {
                    ToolResult(false, "Termux 没授权外部应用：去设置→手机终端" +
                        "按步骤配置后重启 Termux，命令没跑")
                }
            } else {
                val timeout = if (TerminalEngine.isDownload(cmd))
                    maxOf(store.terminalTimeoutSec,
                        com.xlm.aperiolite.core.ShellTimeouts
                            .TERMINAL_DOWNLOAD_MIN_SEC)
                else store.terminalTimeoutSec
                val r = TerminalEngine.run(ctx, cmd, cwd, timeout)
                ToolResult(r.ok, r.text)
            }
        }
    }))

internal fun builtinPackAccount(): Pair<PluginManifest, Plugin> =
    builtinPack("account", "GitHub连接器", listOf(
        SimpleTool("GitHub查询", "github_query",
            "只用于读取 GitHub 用户/公开或已授权私有仓库、Issue、PR、Release 和文件：输入 github.com 链接、api.github.com、raw 链接、owner/repo 或用户名。公开资源优先直连 GitHub API；令牌失效时公开只读自动匿名重试一次；私有资源需要有效令牌。不要用它查 Actions 构建状态/失败日志（分别用 github_list_actions、github_action_logs）；不要为公开仓库查询先打开 GitHub 首页。" ,
            listOf("GitHub查", "github查", "GitHub查询", "github查询"),
            Risk.SAFE) { ctx, t -> githubQuery(ctx, t) },
        SimpleTool("GitHub仓库列表", "github_repositories",
            "仅用于列出当前已连接账号可访问的仓库（最多30个），需要有效 GitHub 账号授权；不用于查询已知公开仓库内容，已知 owner/repo 请用 github_query。" ,
            listOf("列出我的GitHub仓库", "查看GitHub仓库列表", "我的GitHub仓库"),
            Risk.SAFE) { ctx, _ -> GithubConnector.listRepositories(ctx) },
        SimpleTool("GitHub问题列表", "github_list_issues",
            "只读列出指定 owner/repo 未关闭的 Issue；参数必须是 owner/repo。公开仓库可匿名查询，私有仓库需要有效令牌；不用于创建/修改 Issue。" ,
            listOf("列出GitHub问题", "查看仓库问题", "GitHub未关闭问题"),
            Risk.SAFE) { ctx, t -> GithubConnector.listIssues(ctx, t) },
        SimpleTool("GitHub PR列表", "github_list_pull_requests",
            "只读列出指定 owner/repo 未关闭的 PR，包含分支和草稿状态。公开仓库可匿名查询，私有仓库需要有效令牌；不用于创建/合并 PR。" ,
            listOf("列出GitHub PR", "查看GitHub拉取请求", "GitHub未合并PR"),
            Risk.SAFE) { ctx, t -> GithubConnector.listPullRequests(ctx, t) },
        SimpleTool("GitHub创建问题", "github_create_issue",
            "在指定仓库创建 Issue。需要 repository、title、body 参数；这是外部写入操作，必须经用户确认",
            listOf("在GitHub创建问题", "创建GitHub Issue", "给仓库提Issue"),
            Risk.CONFIRM) { ctx, t -> GithubConnector.createIssue(ctx, t) },
        SimpleTool("GitHub仓库文件", "github_list_contents",
            "列出指定 owner/repo 仓库某个分支或目录的文件树（支持私有仓库）；参数可填 owner/repo、完整 github.com 链接或 JSON {repository,path,ref}",
            listOf("查看GitHub文件", "仓库文件列表", "仓库目录", "查看仓库里有没有"),
            Risk.SAFE) { ctx, t ->
            val pair = GithubConnector.parseRepository(t)
            if (pair == null) ToolResult(false, "没识别出仓库，请提供 owner/repo。")
            else {
                val obj = runCatching { org.json.JSONObject(t.trim()) }.getOrNull()
                val path = obj?.optString("path").orEmpty().trim('/')
                val ref = obj?.optString("ref").orEmpty().ifBlank { obj?.optString("branch").orEmpty() }.trim()
                GithubConnector.listContents(ctx, pair.first, pair.second, path, ref)
            }
        },
        SimpleTool("GitHub Actions记录", "github_list_actions",
            "用户问最新构建/CI 状态时优先调用：直接查指定 owner/repo 最近运行，返回 run_id、分支、commit、状态和链接。默认项目仓库是 lxm5440-ai/AperioLite，除非用户明确指定其他仓库。公开仓库无需令牌，私有仓库需要 actions:read；不要先查 GitHub 首页或用 github_query 代替。" ,
            listOf("查看GitHub Actions", "构建状态", "Actions构建记录", "编译成功没"),
            Risk.SAFE) { ctx, t ->
            val pair = GithubConnector.parseRepository(t)
            if (pair == null) ToolResult(false, "没识别出仓库，请提供 owner/repo。")
            else GithubConnector.listWorkflowRuns(ctx, pair.first, pair.second)
        },
        SimpleTool("GitHub Actions报错日志", "github_action_logs",
            "只在 github_list_actions 已确认目标 run 失败后调用；优先传入该 run 的精确 run_id，避免误查更早的失败构建。提取失败行及前后上下文，帮助定位具体测试/任务/报错行。最新 run 若仍排队或运行中，应报告进行中，不得改抓旧失败日志。公开仓库尝试匿名读取；私有仓库需要 actions:read。不要先打开浏览器首页或重复调用失效令牌。" ,
            listOf("看报错日志", "构建报错", "Actions失败日志", "编译为什么失败"),
            Risk.SAFE) { ctx, t ->
            val pair = GithubConnector.parseRepository(t)
            if (pair == null) ToolResult(false, "没识别出仓库，请提供 owner/repo。")
            else {
                val obj = runCatching { org.json.JSONObject(t.trim()) }.getOrNull()
                val runId = obj?.optLong("run_id", 0L)?.takeIf { it > 0L }
                    ?: Regex("/runs/(\\d+)").find(t)?.groupValues?.getOrNull(1)?.toLongOrNull()
                    ?: 0L
                GithubConnector.getWorkflowRunFailureLog(ctx, pair.first, pair.second, runId)
            }
        },
        SimpleTool("Gmail收件箱", "gmail_list_messages",
            "列出最近 Gmail 邮件（只读）；需要先在账号与连接器完成 Gmail OAuth 授权",
            listOf("查看Gmail收件箱", "列出Gmail邮件", "查Gmail邮件"),
            Risk.SAFE) { ctx, _ ->
            MailConnectorFacade.listMessages(ctx, MailConnectorFacade.Provider.GMAIL)
        },
        SimpleTool("读取Gmail邮件", "gmail_read_message",
            "读取指定 Gmail 邮件正文；参数为邮件 ID（从收件箱结果获取）",
            listOf("读取Gmail邮件", "打开Gmail邮件"),
            Risk.SAFE) { ctx, t ->
            MailConnectorFacade.readMessage(ctx, MailConnectorFacade.Provider.GMAIL,
                t.trim().removeSurrounding("\\\""))
        },
        SimpleTool("Outlook收件箱", "outlook_list_messages",
            "列出最近 Outlook 邮件（只读）；需要先在账号与连接器完成 Outlook OAuth 授权",
            listOf("查看Outlook收件箱", "列出Outlook邮件", "查Outlook邮件"),
            Risk.SAFE) { ctx, _ ->
            MailConnectorFacade.listMessages(ctx, MailConnectorFacade.Provider.OUTLOOK)
        },
        SimpleTool("读取Outlook邮件", "outlook_read_message",
            "读取指定 Outlook 邮件正文；参数为邮件 ID（从收件箱结果获取）",
            listOf("读取Outlook邮件", "打开Outlook邮件"),
            Risk.SAFE) { ctx, t ->
            MailConnectorFacade.readMessage(ctx, MailConnectorFacade.Provider.OUTLOOK,
                t.trim().removeSurrounding("\\\""))
        },
        SimpleTool("发送Gmail邮件", "gmail_send_message",
            "发送 Gmail 邮件。参数包含收件人邮箱、主题和正文；必须先向用户展示最终内容并经过确认；账号需主动授予 gmail.send 权限。",
            listOf("发送Gmail邮件", "用Gmail发邮件", "Gmail发送邮件"),
            Risk.CONFIRM) { ctx, t ->
            val obj = runCatching { org.json.JSONObject(t) }.getOrNull()
            if (obj == null) ToolResult(false, "邮件参数格式不正确，未发送。请提供 to、subject、body。")
            else MailConnectorFacade.sendMessage(
                ctx, MailConnectorFacade.Provider.GMAIL,
                obj.optString("to"), obj.optString("subject"), obj.optString("body"),
                confirmed = true
            )
        },
        SimpleTool("发送Outlook邮件", "outlook_send_message",
            "发送 Outlook 邮件。参数包含收件人邮箱、主题和正文；必须先向用户展示最终内容并经过确认；账号需主动授予 Mail.Send 权限。",
            listOf("发送Outlook邮件", "用Outlook发邮件", "Outlook发送邮件"),
            Risk.CONFIRM) { ctx, t ->
            val obj = runCatching { org.json.JSONObject(t) }.getOrNull()
            if (obj == null) ToolResult(false, "邮件参数格式不正确，未发送。请提供 to、subject、body。")
            else MailConnectorFacade.sendMessage(
                ctx, MailConnectorFacade.Provider.OUTLOOK,
                obj.optString("to"), obj.optString("subject"), obj.optString("body"),
                confirmed = true
            )
        }
    ))

// 插件宁缺毋滥：只加日常真好用、稳定、无需额外权限的
internal fun builtinPackClipboard(): Pair<PluginManifest, Plugin> =
    builtinPack("clipboard", "剪贴板", listOf(
        SimpleTool("读剪贴板", "clipboard_read", "读剪贴板内容",
            listOf("剪贴板有什么", "读剪贴板"), Risk.SAFE) { ctx, _ ->
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            val t = cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
            if (t.isBlank()) ToolResult(true, "剪贴板是空的")
            else ToolResult(true, "剪贴板：" + t.take(1000) +
                if (t.length > 1000)
                    "\n…（共 " + t.length + " 字，只显示前1000字）"
                else "")
        },
        SimpleTool("写剪贴板", "clipboard_write", "把文字复制到剪贴板",
            listOf("复制到剪贴板")) { ctx, t ->
            val body = t.replace("复制到剪贴板", "").trim()
                .trim('：', ':', ' ')
            if (body.isEmpty()) ToolResult(false, "说清复制什么")
            else if (clipboardWriteVerified(ctx, body))
                ToolResult(true, "已复制到剪贴板")
            else ToolResult(false,
                "尝试复制了，但剪贴板对不上，确认不了复制成功；" +
                    "粘贴看看，不对再复制一次")
        }))

internal fun builtinPackDevicectl(): Pair<PluginManifest, Plugin> =
    builtinPack("devicectl", "设备控制", listOf(
        SimpleTool("WiFi开关", "wifi_switch",
            "开关WiFi（新系统弹系统面板手动拨，不找应用）",
            listOf("打开WiFi", "关闭WiFi", "打开wifi", "关闭wifi",
                "开WiFi", "关WiFi", "打开无线网", "关闭无线网",
                "打开无线", "关闭无线", "开无线", "关无线"))
        action@{ ctx, t ->
            val wm = ctx.applicationContext.getSystemService(
                Context.WIFI_SERVICE)
                as? android.net.wifi.WifiManager
            val wantOn = "关" !in t
            if (wm != null && wm.isWifiEnabled == wantOn)
                return@action ToolResult(true,
                    if (wantOn) "WiFi本来就开着" else "WiFi本来就关着")
            // Android 10+ 不许应用直接开关 WiFi，弹系统面板
            try {
                ctx.startActivity(Intent(
                    android.provider.Settings.Panel.ACTION_WIFI)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                ToolResult(false, "WiFi还没" +
                    (if (wantOn) "打开" else "关闭") +
                    "：新系统不让应用直接开关，已弹出WiFi面板，" +
                    "手动拨一下，未完成")
            } catch (_: Exception) {
                try {
                    ctx.startActivity(Intent(
                        android.provider.Settings.ACTION_WIFI_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    ToolResult(false, "WiFi还没" +
                        (if (wantOn) "打开" else "关闭") +
                        "：已打开WiFi设置，手动拨一下，未完成")
                } catch (_: Exception) {
                    ToolResult(false, "WiFi面板打不开")
                }
            }
        },
        SimpleTool("手电筒", "flashlight", "开关手电筒",
            listOf("打开手电筒", "关闭手电筒", "开手电筒", "关手电筒",
                "打开手电", "关闭手电", "开手电", "关手电",
                "打开闪光灯", "关闭闪光灯", "打开闪光", "关闭闪光",
                "开灯", "关灯")) action@{ ctx, t ->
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
                        "是打开还是关上？")
                }
                // 注册状态回调确认真开/真关，没收到确认不报成功
                val latch = java.util.concurrent.CountDownLatch(1)
                val thread = AppExecutors.newHandlerThread(
                    "aperio-torch").apply { start() }
                val callback = object :
                    android.hardware.camera2.CameraManager
                        .TorchCallback() {
                    override fun onTorchModeChanged(
                        cameraId: String, enabled: Boolean) {
                        if (cameraId == id && enabled == on)
                            latch.countDown()
                    }
                }
                try {
                    cm.registerTorchCallback(callback,
                        android.os.Handler(thread.looper))
                    cm.setTorchMode(id, on)
                    val confirmed = latch.await(1200,
                        java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (confirmed) ToolResult(true,
                        if (on) "手电筒打开了"
                        else "手电筒关了")
                    else ToolResult(false,
                        "我点了" + (if (on) "打开" else "关闭") +
                            "，但没确认" +
                            (if (on) "亮没亮" else "关没关") +
                            "，你看一眼")
                } finally {
                    runCatching { cm.unregisterTorchCallback(callback) }.onFailure { AppLog.swallowed("BuiltinPacksDaily", it) }
                    thread.quitSafely()
                }
            } catch (_: Exception) {
                ToolResult(false, "手电筒没打开，可能正被相机占用")
            }
        },
        SimpleTool("音量", "volume", "调媒体音量大小/静音",
            listOf("音量调到", "音量最大", "静音", "取消静音",
                "音量调大", "音量调小", "音量调高", "音量调低",
                "声音调大", "声音调小", "声音调高", "声音调低",
                "声音大一点", "声音小一点")) action@{ ctx, t ->
            val am = ctx.getSystemService(Context.AUDIO_SERVICE)
                as android.media.AudioManager
            val stream = android.media.AudioManager.STREAM_MUSIC
            val max = am.getStreamMaxVolume(stream)
            val pct = cachedRegexBuiltinPlugins40.find(t)?.groupValues?.get(1)
                ?.toIntOrNull()
            val current = am.getStreamVolume(stream)
            val step = maxOf(1, max / 5)
            val target = when {
                "取消静音" in t -> max / 2
                "静音" in t -> 0
                "最大" in t -> max
                "最小" in t -> 0
                listOf("调大", "调高", "大一点", "高一点", "大点")
                    .any { it in t } ->
                    (current + step).coerceAtMost(max)
                listOf("调小", "调低", "小一点", "低一点", "小点")
                    .any { it in t } ->
                    (current - step).coerceAtLeast(0)
                pct != null -> (max * pct.coerceIn(0, 100) / 100)
                else -> return@action ToolResult(false,
                    "没调音量：还没说调到多少或调大调小，告诉我就行")
            }
            am.setStreamVolume(stream, target, 0)
            val nowVol = am.getStreamVolume(stream)
            val nowPct = nowVol * 100 / max.coerceAtLeast(1)
            if (nowVol == target) ToolResult(true,
                "媒体音量已调到 " + nowPct + "%")
            else ToolResult(false,
                "想把媒体音量调到 " +
                    (target * 100 / max.coerceAtLeast(1)) +
                    "%，实际是 " + nowPct +
                    "%（系统限制或音量键档位对不齐），未调到目标")
        }))

internal fun builtinPackCalc(): Pair<PluginManifest, Plugin> =
    builtinPack("calc", "计算换算", listOf(SimpleTool("计算", "calculator",
        "四则运算和常用单位换算", listOf("计算", "等于多少", "换算"),
        Risk.SAFE) action@{ _, t ->
        val expr = t.replace("计算", "").replace("等于多少", "")
            .replace("换算", "").trim().trim('：', ':', ' ', '？', '?')
        // 单位换算：公里/米、斤/公斤、摄氏/华氏、MB/GB
        val conv = cachedRegexBuiltinPlugins41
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
                "没算成：没认出算式或要换算的量，告诉我算什么就行")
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
    }))

internal fun builtinPackNotes(): Pair<PluginManifest, Plugin> =
    builtinPack("notes", "随手记", listOf(SimpleTool("随手记", "quick_note",
        "记一句话/看最近记录", listOf("记一下", "随手记", "看记录")) { ctx, t ->
        val f = File(ctx.filesDir, "quick-notes.txt")
        if ("看记录" in t) {
            val all = readLinesOrNull(f)
            if (all == null) ToolResult(false,
                "记录文件读不了，未读取（没动原文件）")
            else {
                val lines = all.filter { it.isNotBlank() }
                if (lines.isEmpty()) ToolResult(true, "还没有记录")
                else ToolResult(true, "最近记录（共 " + lines.size +
                    " 条，只看最后10条）：\n" +
                    lines.takeLast(10).joinToString("\n"))
            }
        } else {
            val body = t.replace("记一下", "").replace("随手记", "")
                .trim().trim('：', ':', ' ')
                .replace("\n", " ").replace("\r", " ")
            if (body.isEmpty()) ToolResult(false, "说清记什么")
            else {
                val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                    .format(Date())
                if (!appendTextVerified(f,
                        stamp + " " + body.take(500) + "\n"))
                    ToolResult(false,
                        "没记上，记录文件写失败（原记录没动）")
                else ToolResult(true, "已记下：" + body.take(60) +
                    (if (body.length > 60) "…" else "") +
                    if (body.length > 500) "（只存前500字）" else "")
            }
        }
    }))

// 手机端对照 AP1 补齐：只加日常真好用、稳定、无需额外危险权限的；
// 拨号/短信只打开系统界面填好，不直接拨出/发出，用户最后确认
internal fun builtinPackPhone(): Pair<PluginManifest, Plugin> =
    builtinPack("phone", "电话短信导航", listOf(
        SimpleTool("拨号", "dial", "打开拨号盘并填好号码，不直接拨出",
            listOf("拨打", "打电话给", "拨号")) { ctx, t ->
            val num = cachedRegexBuiltinPlugins42.find(
                t.replace(" ", "").replace("-", ""))?.value.orEmpty()
            if (num.isEmpty()) ToolResult(false, "没拨：还没说打给哪个号码，告诉我号码就行")
            else openUrl(ctx, "tel:" + num, "已打开拨号盘，号码 " + num + "，确认再拨",
                "拨号盘打不开")
        },
        SimpleTool("发短信", "sms_compose", "打开短信界面填好号码，不直接发出",
            listOf("发短信给", "给号码发短信")) { ctx, t ->
            val parsed = parseSmsCompose(t)
            if (parsed == null) ToolResult(false,
                "没发短信：还没说发给哪个号码，告诉我号码就行")
            else {
                val (num, body) = parsed
                val uri = "smsto:" + num + if (body.isNotEmpty())
                    "?body=" + URLEncoder.encode(body, "UTF-8")
                    .replace("+", "%20") else ""
                openUrl(ctx, uri,
                    "已打开短信界面，号码 " + num +
                        if (body.isNotEmpty())
                            "，正文已填好，确认再发"
                        else "，写好确认再发",
                    "短信界面打不开")
            }
        },
        SimpleTool("导航", "navigate", "打开地图找目的地或附近地点",
            listOf("导航到", "带我去", "导航去"),
            describeFn = { t ->
                val dest = navigationDest(t)
                if (nearbyPlaceQuery(t).isNotEmpty())
                    "打开地图找附近「" + dest + "」？"
                else "打开地图找「" + dest + "」？"
            }) { ctx, t ->
            val dest = navigationDest(t)
            if (dest.isEmpty())
                ToolResult(false, "没导航：还没说去哪，告诉我目的地就行")
            else {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(
                    "geo:0,0?q=" + URLEncoder.encode(dest, "UTF-8")
                        .replace("+", "%20")))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // 明说用高德/百度/腾讯地图就真挑那个应用，
                // 找不到明说未执行，不拿别的地图冒充
                val mapApp = listOf("高德", "百度地图", "腾讯地图")
                    .firstOrNull { it in t }
                val picked = if (mapApp == null) true else {
                    val hit = runCatching {
                        ctx.packageManager
                            .queryIntentActivities(intent, 0)
                            .firstOrNull { info ->
                                val label = runCatching {
                                    info.loadLabel(ctx.packageManager)
                                        .toString()
                                }.getOrDefault("")
                                val pkg = info.activityInfo.packageName
                                label.contains(mapApp) ||
                                    (mapApp == "高德" &&
                                        "autonavi" in pkg) ||
                                    (mapApp == "百度地图" &&
                                        "baidu" in pkg) ||
                                    (mapApp == "腾讯地图" &&
                                        "tencent" in pkg)
                            }
                    }.getOrNull()
                    if (hit == null) false else {
                        intent.setPackage(
                            hit.activityInfo.packageName); true
                    }
                }
                if (!picked) ToolResult(false,
                    "没找到能打开地图的「" + mapApp + "」")
                else try {
                    ctx.startActivity(intent)
                    ToolResult(true,
                        if (nearbyPlaceQuery(t).isNotEmpty())
                            "已打开" + (mapApp ?: "地图") + "找附近「" +
                                dest + "」，按距离和评分看，" +
                                "性价比和环境以地图评价为准"
                        else "已打开" + (mapApp ?: "地图") +
                            "找「" + dest + "」")
                } catch (_: Exception) {
                    ToolResult(false, "地图打不开")
                }
            }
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
            } catch (_: Exception) { ToolResult(false, "分享打不开") }
        }))
