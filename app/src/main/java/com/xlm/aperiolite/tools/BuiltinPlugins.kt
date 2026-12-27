package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.Context
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.core.CapabilityHub
import com.xlm.aperiolite.core.syncFromPluginRegistry
import com.xlm.aperiolite.data.Store
import org.json.JSONArray

/**
 * 核心必要插件默认保护名单：daily（时间日期）与 system（系统状态）。
 * 自我管理 ap1_self 在其 pack 声明处单独标记 essential，作为
 * 自我恢复入口同样不可删除；两类必要包都仍允许用户显式关闭，
 * essential 只阻止删除，不锁定启用状态。
 */
internal val ESSENTIAL_BUILTIN_IDS = setOf("daily", "system")

/**
 * 插件精简（2026-12-22 用户：插件太多了，精简或隐藏）：
 * 常用包默认启用，低频/重复包默认关闭并在包管理收起隐藏，
 * 可展开一键开启，不丢功能；默认关闭名单以 DEFAULT_OFF_BUILTIN_IDS
 * 为准，不在注释中维护易过期的数量。
 * 模型工具清单只含已启用工具。用户自加代码插件不受影响；
 * 手动开过的低频包记进 pluginForceEnabled 不被默认冲掉。
 * 以前默认全开、没手动选过的，这次起低频包先关着。
 */
internal val DEFAULT_OFF_BUILTIN_IDS = setOf(
    "ap1_branch", "ap1_browser_deep", "ap1_change_review",
    "ap1_coding", "ap1_context", "ap1_docs", "ap1_goal_plan",
    "ap1_http", "ap1_proactive",
    "ap1_prompt", "ap1_search", "ap1_skill",
    "ap1_subagent", "ap1_system_setting", "ap1_terminal_session", "ap1_train",
    "ap1_userscript", "ap1_workflow_io", "ap1_workspace", "ap1_worldbook",
    "bookmarks", "colorconv", "countdown",
    "dateinterval", "dns",
    "encode", "filehash", "habit", "imageinfo",
    "lifecalc", "netspeed", "pomodoro", "publicip", "qr", "qrdecode",
    "quickreply", "randomdecide", "sensor", "textclean", "textcrypto", "texttools", "timestamp",
    "usagestats", "workflow", "longtask", "ap1_mcp_stdio",
    "diagnostics", "archiveinspect", "encryptedshare", "linuxenv",
    "enginectl", "sshremote", "agentmode", "perappnotes",
    "captureprivacy", "actiontiming")

fun isDefaultOffBuiltin(id: String): Boolean =
    id in DEFAULT_OFF_BUILTIN_IDS

/** 造一个内置插件包：清单 + 插件对象（原 BuiltinPlugins.pack，抽包后改顶层 internal）。 */
internal fun builtinPack(
    id: String, name: String, tools: List<Tool>,
    essential: Boolean = false, description: String = ""
): Pair<PluginManifest, Plugin> = PluginManifest(id, name, "1.0.0", 1, 1,
        essential = essential, description = description) to object : Plugin {
        override val name = name; override fun tools() = tools
    }

object BuiltinPlugins {
    /** 用户代码插件：真 JS 代码，注册成工具走同一确认闸门。 */
    fun codePack(plugin: CodePlugin): Pair<PluginManifest, Plugin> =
        PluginManifest(plugin.id, plugin.name, plugin.version, 1, 1,
            permissions = listOf("代码执行"),
            essential = false,
            description = plugin.description.ifEmpty { "代码插件" },
            source = plugin.source) to object : Plugin {
            override val name = plugin.name
            override fun tools() = listOf(CodePluginTool(plugin))
        }

    fun codePlugins(store: Store): List<CodePlugin> =
        CodePluginStore.parse(store.codePluginsJson())

    fun saveCodePlugins(store: Store, list: List<CodePlugin>): Boolean {
        val json = CodePluginStore.toJson(list)
        store.saveCodePluginsJson(json)
        // apply() 后立即回读：写入未确认时不更新声明目录，避免运行时与持久化分叉。
        val persisted = codePlugins(store)
        val saved = persisted == list
        if (saved) {
            // 插件新增/编辑/删除无需等下次启动才反映到自我认知目录。
            PluginRegistry.replaceDeclaredCodeManifests(
                persisted.map { codePack(it).first })
        }
        return saved
    }

    fun registerAll(ctx: Context, hostVersionCode: Int) {
        // 宿主版本号以已装包为准，调用方传的旧数字不算数；
        // 读不到/读出 0 时退回调用方数字，绝不拿 0 去卡全部插件
        // （曾出现整页包都没了、提示「需要更新的 Aperio」）
        val actualCode = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                .longVersionCode.toInt()
        }.getOrDefault(0)
        val hostCode = maxOf(actualCode, hostVersionCode).takeIf { it > 0 } ?: 1
        val failures = mutableListOf<String>()
        val store = Store(ctx)
        val packs = PcControlTools.packs() + VideoStudioTools.packs() + listOf(
            builtinPackDaily(),
            builtinPackWeb(),
            builtinPackSystem(),
            builtinPackDocument(),
            builtinPackNotifications(),
            builtinPackTerminal(),
            builtinPackAccount(),
            builtinPackClipboard(),
            builtinPackDevicectl(),
            builtinPackCalc(),
            builtinPackNotes(),
            builtinPackPhone(),
            builtinPackMedia(),
            builtinPackScreenshot(),
            builtinPackWebread(),
            builtinPackFiles(),
            builtinPackSettings(),
            builtinPackCalendar(),
            builtinPackQr(),
            builtinPackLedger(),
            builtinPackCountdown(),
            builtinPackTexttools(),
            builtinPackQuickopen(),
            builtinPackNetspeed(),
            builtinPackDeviceinfo(),
            builtinPackTodo(),
            builtinPackHabit(),
            builtinPackTranslate(),
            builtinPackMediagen(store),
            builtinPackCurrency(),
            builtinPackCalendarinfo(),
            builtinPackImagezip(),
            builtinPackUsagestats(),
            builtinPackNetinfo(),
            builtinPackBookmarks(),
            builtinPackQuickreply(),
            builtinPackTextcrypto(),
            builtinPackFilezip(),
            builtinPackDisplayctl(),
            builtinPackPomodoro(),
            builtinPackLifecalc(),
            builtinPackNotifdigest(),
            builtinPackStorageadvice(),
            builtinPackQrdecode(),
            builtinPackTextdigest(),
            builtinPackDateinterval(),
            builtinPackRandomdecide(),
            builtinPackFilehash(),
            builtinPackImageinfo(),
            builtinPackEncode(),
            builtinPackTimestamp(),
            builtinPackTextclean(),
            builtinPackColorconv(),
            builtinPackImageconvert(),
            builtinPackSensor(),
            builtinPackPublicip(),
            builtinPackDns(),
            builtinPackShizuku(),
            builtinPackRoot(),
        ) + FileOfficeTools.packs() + BrowserAutomationTools.packs() +
            WorkflowTools.packs() + PluginFileIo.packs() +
            Ap1PackTools.packs() + Ap1CoreTools.packs() +
            DshPackTools.packs() + FreefallPackTools.packs() +
            ImageEditTools.packs() + CodePreviewTools.packs()
        // 插件清单里给一句例子,自然说就行,不用背固定句式
        val examples = mapOf(
            "daily" to "例如：现在几点 / 你有什么功能", "web" to "例如：今天天气 / 搜索新闻 / 查股价",
            "system" to "例如：电量", "document" to "例如：生成文档：内容",
            "notifications" to "例如：最近通知",
            "terminal" to "例如：终端执行 ls",
            "account" to "例如：GitHub查 用户名",
            "clipboard" to "例如：读剪贴板",
            "devicectl" to "例如：打开手电筒 / 音量调到50",
            "calc" to "例如：计算 12*8", "notes" to "例如：记一下 内容",
            "phone" to "例如：拨打10086 / 导航到火车站 / 查看附近的酒店",
            "media" to "例如：暂停音乐 / 下一首",
            "screenshot" to "例如：截屏保存",
            "webread" to "例如：读链接 https://…",
            "files" to "例如：找文件 名字 / 删除下载目录里全部apk / 列目录 下载目录",
            "settings" to "例如：打开WiFi设置",
            "calendar" to "例如：新建日程 明天晚上7点开会",
            "qr" to "例如：生成二维码 https://…",
            "ledger" to "例如：记账 午饭35 / 看账本",
            "countdown" to "例如：倒数日 2027-01-01 元旦",
            "texttools" to "例如：字数统计 … / 随机密码",
            "quickopen" to "例如：打开相机 / 打开相册",
            "netspeed" to "例如：测网速",
            "deviceinfo" to "例如：设备信息",
            "shizuku" to "例如：Shizuku执行 id",
            "root" to "例如：根执行 id",
            "agentmode" to "例如：演练模式 / 指导模式 / 直接模式 / 演练演示",
            "perappnotes" to "例如：设置应用说明 微信：回复前先问我",
            "captureprivacy" to "例如：截图排除 微信 / 查看截图排除",
            "screenelements" to "例如：编号看屏 / 点第3个",
            "actiontiming" to "例如：动作耗时",
            "todo" to "例如：加待办 明天交电费 / 待办清单",
            "habit" to "例如：打卡 跑步 / 看打卡记录",
            "translate" to "例如：翻译一下 hello / 翻译成英文 你好",
            "mediagen" to "例如：生成图片 一只猫在窗边 / 生成竖版壁纸 山水 / 生成视频 海边日落 / 继续生成视频",
            "currency" to "例如：100美元换人民币 / 美元汇率",
            "calendarinfo" to "例如：今天农历 / 下个假期",
            "imagezip" to "例如：压缩图片",
            "imageedit" to "例如：去水印 / 视频去水印 / 去掉视频右下角的水印 / 去除多余的部分还有贴纸 / 向右转90度 / 暖色滤镜 / 右下角加文字 xlm（附照片/视频或最近一个，原文件保留）",
            "usagestats" to "例如：应用使用时长",
            "netinfo" to "例如：WiFi信息 / 蓝牙设备",
            "bookmarks" to "例如：收藏网址 官网 https://… / 我的网址收藏",
            "quickreply" to "例如：存回复模板 地址：… / 快捷回复 地址",
            "textcrypto" to "例如：加密文字 口令：abc 内容：…",
            "filezip" to "例如：压缩文件 报告 / 解压文件 报告",
            "displayctl" to "例如：亮度调到50 / 打开勿扰",
            "pomodoro" to "例如：番茄钟25分钟 / 开始计时10分钟",
            "lifecalc" to "例如：算BMI 身高170体重65 / 房贷月供 100万30年利率3.1%",
            "notifdigest" to "例如：通知摘要",
            "storageadvice" to "例如：清除手机垃圾 / 扫描手机文件",
            "qrdecode" to "例如：识别二维码",
            "textdigest" to "例如：本地摘要：长文… / 朗读这段：…",
            "dateinterval" to "例如：日期间隔 2026-01-01 到 2026-12-16 / 30天后是几号",
            "randomdecide" to "例如：帮我选一个：火锅还是烧烤 / 抛硬币",
            "filehash" to "例如：校验文件 报告.pdf",
            "imageinfo" to "例如：图片信息",
            "encode" to "例如：Base64编码 你好 / JSON格式化 {\"a\":1}",
            "timestamp" to "例如：现在时间戳 / 世界时间",
            "textclean" to "例如：文本去重：… / 提取链接 …",
            "colorconv" to "例如：颜色换算 #3A7BD5",
            "imageconvert" to "例如：图片转png / 图片转webp",
            "sensor" to "例如：指南针 / 传感器数据",
            "publicip" to "例如：公网IP",
            "dns" to "例如：域名解析 example.com",
            "pccontrol" to "例如：在电脑上打字 你好 / 电脑状态",
            "file_ops" to "例如：把 报告.pdf 重命名为 总结.pdf / 打开文件 报告.pdf",
            "office" to "例如：把 报告.docx 里的「张三」替换成「李四」 / 撤销上次修改 报告.docx",
            "browserauto" to "例如：在浏览器打开 example.com / 读当前网页",
            "workflow" to "例如：创建工作流 晨间 每天7点半：系统状态；电量 / 查看工作流",
            "longtask" to "例如：建计划 搬家：打包；找车；退租 / 查看计划",
            "pluginfile" to "例如：导出全部插件到文件",
            "codepreview" to "例如：虚拟屏跑个烟花代码 / 跑一段网页代码 / 做个雪花动画")
        val essentialIds = ESSENTIAL_BUILTIN_IDS
        val removed = store.removedPlugins()
        val disabled = store.pluginDisabled()
        val forceEnabled = store.pluginForceEnabled()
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
            val r = runCatching { PluginRegistry.register(m, plugin, hostCode) }
                .getOrElse { ToolResult(false, "插件「" + m.name + "」注册异常，未加载") }
            // 注册失败不假装成功:不去开关同名包,原因留到插件页明说
            if (r.ok || "已注册" in r.text) PluginRegistry.setEnabled(m.id,
                m.id !in disabled &&
                    (!isDefaultOffBuiltin(m.id) || m.id in forceEnabled))
            else failures += r.text
        }
        // 按需启用资格：默认关的低频包、且用户没手动关过/
        // 没删过的，用户或模型点名要用时可临时启用真办
        // （PluginRegistry.enableOnDemand），不用先去插件页
        // 手动开；用户手动关过的永不复活。只改内存不落盘，
        // 重启仍按默认关走，精简口径不变。
        PluginRegistry.setOnDemandEligible(
            DEFAULT_OFF_BUILTIN_IDS - disabled - removed)
        // 旧版自加插件一次性转成真实 JS 代码（内容不丢，可看可改可删）；
        // 全部转完才清空旧存储，有跳过/失败就保留旧数据并明说，
        // 不吞异常、不把跳过项悄悄清掉；开关状态沿用原来的
        var migrationNotice = ""
        try {
            val legacy = JSONArray(store.legacyPluginsJson())
            if (legacy.length() > 0) {
                val current = codePlugins(store).toMutableList()
                var converted = 0
                var already = 0
                val skipped = mutableListOf<String>()
                for (i in 0 until legacy.length()) {
                    val o = legacy.optJSONObject(i)
                    if (o == null) {
                        skipped += "第" + (i + 1) + "项格式不对"
                        continue
                    }
                    val id = o.optString("id"); val name = o.optString("name")
                    val keyword = o.optString("keyword")
                    val reply = o.optString("reply")
                    if (id.isBlank() || name.isBlank() ||
                        keyword.isBlank()) {
                        skipped += (name.ifBlank { "第" + (i + 1) + "项" }) +
                            "缺名字/触发词"
                        continue
                    }
                    val asCode = CodePluginStore
                        .legacyToCode(id, name, keyword, reply)
                    when {
                        // 上次已转过且内容一模一样：算已完成，可清旧数据
                        current.any { it == asCode } -> already++
                        current.any { it.id == id } ->
                            skipped += name + "与现有插件重名(id相同)"
                        else -> { current += asCode; converted++ }
                    }
                }
                if (converted > 0) {
                    saveCodePlugins(store, current)
                    // 回读核对真存上了，存不上不清除旧数据
                    val savedIds = codePlugins(store).map { it.id }.toSet()
                    if (!current.all { it.id in savedIds })
                        throw IllegalStateException("save verify")
                }
                if (skipped.isEmpty()) {
                    store.clearLegacyPlugins()
                    if (converted > 0) migrationNotice =
                        "旧插件已转成代码插件 " + converted +
                            " 个，在下面可查看/编辑/删除"
                } else {
                    // 跳过项还在旧存储里没清，下次启动会再提示，
                    // 直到处理掉；已转的不会重复转
                    migrationNotice = "旧插件转了 " + converted +
                        " 个" +
                        (if (already > 0) "（另有 " + already +
                            " 个之前已转）" else "") +
                        "，还有 " + skipped.size + " 个没转：" +
                        skipped.take(3).joinToString("、") +
                        (if (skipped.size > 3) "等" else "") +
                        "。没转的旧数据还留着，没清除"
                }
                if (migrationNotice.isNotEmpty())
                    store.scriptMigrationNotice = migrationNotice
            }
        } catch (e: Exception) {
            migrationNotice = "旧插件转换失败，旧数据没清除，" +
                "下次启动再试（" + (e.message ?: "未知错误") + "）"
            runCatching { store.scriptMigrationNotice = migrationNotice }.onFailure { AppLog.swallowed("BuiltinPlugins", it) }
        }
        // 在旧插件迁移完成后取最终代码插件目录，避免漏掉本轮刚迁移的插件。
        val declaredCodePlugins = codePlugins(store)
        PluginRegistry.setDeclaredManifests(
            packs.map { it.first } + declaredCodePlugins.map { codePack(it).first },
            hostVersionCode = hostCode)
        // 用户代码插件恢复注册（删掉的已从清单移除，不会复活）
        declaredCodePlugins.forEach { cp ->
            if (cp.id in removed) return@forEach
            val (m, plugin) = codePack(cp)
            val r = runCatching { PluginRegistry.register(m, plugin, hostCode) }
                .getOrElse { ToolResult(false, "插件「" + cp.name + "」注册异常，未加载") }
            if (r.ok || "已注册" in r.text) PluginRegistry.setEnabled(cp.id, cp.id !in disabled)
            else failures += r.text + "（在脚本与包里改名或删除这个插件）"
        }
        // 提示只反映本轮结果：全注册成功就清掉旧的「未加载」残留，
        // 不让上次失败的提示一直挂着吓人；旧插件转代码的提示保留
        when {
            failures.isNotEmpty() -> store.scriptMigrationNotice =
                (if (migrationNotice.isNotEmpty())
                    migrationNotice + "；" else "") +
                    failures.first() + if (failures.size > 1)
                        "（另有 " + (failures.size - 1) +
                            " 个插件未加载）" else ""
            migrationNotice.isNotEmpty() -> Unit // 上面已写入，保留
            "未加载" in store.scriptMigrationNotice ->
                store.scriptMigrationNotice = ""
        }
        // Verified MCP discoveries join the same Agent tool catalog.
        // This only reads the last successful tools/list cache; no startup network call.
        runCatching { McpDynamicTools.sync(ctx, hostCode) }
            .onFailure { AppLog.swallowed("McpDynamicTools", it) }
        // Keep capability discovery synchronized with the authoritative plugin registry.
        CapabilityHub.syncFromPluginRegistry()
    }
}
