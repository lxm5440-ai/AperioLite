package com.xlm.aperiolite.core

import android.content.Context
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.safe

/**
 * Aperio 能力中心的发现与调度目录。
 *
 * 这里负责“有什么能力、来源/成本/隐私是什么、当前能不能用、该选谁”；
 * 真正执行仍交给现有 Tool/ToolPipeline，继续共用停止、权限闸门、
 * 串行锁、幂等与结果汇总。能力中心不提供绕过执行闸门的快捷入口。
 *
 * 默认策略只选择明确免费的能力；付费、计量收费或成本未知的来源
 * 不会被自动调度。网络能力必须由请求显式允许。
 */
enum class CapabilityDomain {
    IMAGE_UNDERSTANDING,
    OCR,
    DOCUMENT_PARSING,
    COMPUTE,
    CODE_EXECUTION,
    WEB_SEARCH,
    SPEECH_RECOGNITION,
    SPEECH_SYNTHESIS,
    DEVICE_CONTROL,
    CONNECTORS,
    PERSONAL_PRODUCTIVITY,
    IMAGE_PROCESSING
}

enum class CapabilitySource {
    ON_DEVICE,
    ANDROID_SYSTEM,
    FREE_NETWORK,
    USER_CONFIGURED,
    PAID_EXTERNAL
}

enum class CapabilityCost {
    FREE,
    METERED,
    PAID,
    UNKNOWN
}

enum class CapabilityAvailabilityState {
    READY,
    NEEDS_PERMISSION,
    NEEDS_SETUP,
    TEMPORARILY_UNAVAILABLE,
    UNAVAILABLE
}

data class CapabilityDescriptor(
    val id: String,
    val title: String,
    val domain: CapabilityDomain,
    val source: CapabilitySource,
    val cost: CapabilityCost,
    val localOnly: Boolean,
    val supportedMimeTypes: Set<String> = emptySet(),
    val tags: Set<String> = emptySet(),
    val priority: Int = 0,
    val enabled: Boolean = true
)

data class CapabilityAvailability(
    val state: CapabilityAvailabilityState,
    val reason: String = ""
)

data class CapabilityQuery(
    val domain: CapabilityDomain,
    val mimeType: String? = null,
    val allowNetwork: Boolean = false,
    val allowMetered: Boolean = false,
    val allowPaid: Boolean = false,
    val preferLocal: Boolean = true
)

data class CapabilityCandidate(
    val descriptor: CapabilityDescriptor,
    val availability: CapabilityAvailability
) {
    val ready: Boolean
        get() = availability.state == CapabilityAvailabilityState.READY
}

data class CapabilityToolRouting(
    val tools: List<Tool>,
    val preferredNames: Set<String>
)

/**
 * 一个能力提供方可以暴露一个或多个既有 Tool。
 * 不允许在这里直接执行动作；返回的 Tool 必须交给既有执行管线。
 */
interface CapabilityProvider {
    val descriptor: CapabilityDescriptor
    fun availability(context: Context): CapabilityAvailability
    fun tools(): List<Tool>
}

object CapabilityHub {
    internal val syncedPluginProviderIds = LinkedHashSet<String>()
    private val providers = LinkedHashMap<String, CapabilityProvider>()
    @Volatile private var pluginCatalogDirty: Boolean = false

    /** 通知能力中心插件或 MCP 目录已变更，下一次读取前自动重建插件镜像。 */
    internal fun markPluginCatalogDirty() {
        pluginCatalogDirty = true
    }

    internal fun markPluginCatalogClean() {
        pluginCatalogDirty = false
    }

    private fun ensurePluginCatalogFresh() {
        if (!pluginCatalogDirty) return
        // 在无 PluginRegistry 锁的前提下重建，避免锁序倒置；重复变更只合并同步一次。
        synchronized(this) {
            if (!pluginCatalogDirty) return
            pluginCatalogDirty = false
            syncFromPluginRegistry()
        }
    }

    @Synchronized
    fun register(provider: CapabilityProvider): Boolean {
        val descriptor = runCatching { provider.descriptor }.getOrNull()
            ?: return false
        if (!descriptor.id.matches(Regex("[a-z0-9][a-z0-9_.-]{1,63}")) ||
            descriptor.title.isBlank() || descriptor.id in providers
        ) return false
        providers[descriptor.id] = provider
        return true
    }

    @Synchronized
    fun unregister(id: String): Boolean = providers.remove(id) != null

    @Synchronized
    fun clearForTests() {
        providers.clear()
        syncedPluginProviderIds.clear()
        pluginCatalogDirty = false
    }

    /** 返回完整目录状态，包含需要授权/配置的能力，供设置页和诊断使用。 */
    fun inspect(context: Context): List<CapabilityCandidate> {
        ensurePluginCatalogFresh()
        val snapshot = synchronized(this) { providers.values.toList() }
        return snapshot.mapNotNull { provider ->
            val descriptor = runCatching { provider.descriptor }.getOrNull()
                ?: return@mapNotNull null
            val availability = runCatching {
                provider.availability(context.applicationContext)
            }.getOrElse {
                AppLog.swallowed("CapabilityHub", it)
                CapabilityAvailability(
                    CapabilityAvailabilityState.TEMPORARILY_UNAVAILABLE,
                    "状态检查失败，暂不可用"
                )
            }
            CapabilityCandidate(
                descriptor.copy(
                    enabled = availability.state != CapabilityAvailabilityState.UNAVAILABLE
                ),
                availability
            )
        }.sortedWith(
            compareBy<CapabilityCandidate> { it.descriptor.domain.ordinal }
                .thenBy { it.descriptor.title }
        )
    }

    /** 只返回符合当前成本/网络/隐私策略且 READY 的候选。 */
    fun resolve(
        context: Context,
        query: CapabilityQuery
    ): List<CapabilityCandidate> {
        val candidates = inspect(context).filter { candidate ->
            val d = candidate.descriptor
            d.enabled &&
                d.domain == query.domain &&
                (query.mimeType.isNullOrBlank() ||
                    d.supportedMimeTypes.isEmpty() ||
                    d.supportedMimeTypes.any {
                        it.equals(query.mimeType, ignoreCase = true) ||
                            (it.endsWith("/*") &&
                                query.mimeType.startsWith(it.removeSuffix("*")))
                    }) &&
                (query.allowNetwork || d.localOnly) &&
                costAllowed(d.cost, query) &&
                candidate.ready
        }
        return if (query.preferLocal) {
            candidates.sortedWith(
                compareBy<CapabilityCandidate> { if (it.descriptor.localOnly) 0 else 1 }
                    .thenBy { it.descriptor.priority }
                    .thenBy { it.descriptor.title }
            )
        } else {
            candidates.sortedWith(
                compareBy<CapabilityCandidate> { it.descriptor.priority }
                    .thenBy { it.descriptor.title }
            )
        }
    }

    /**
     * 取得候选提供方暴露的工具。这里只做筛选/安全包装，
     * 后续仍必须经过原有 ToolPipeline 与权限裁决。
     */
    fun tools(
        context: Context,
        query: CapabilityQuery
    ): List<Tool> {
        val ids = resolve(context, query).map { it.descriptor.id }.toSet()
        val snapshot = synchronized(this) {
            providers.filterKeys { it in ids }.values.toList()
        }
        return snapshot.flatMap { provider ->
            runCatching { provider.tools().map { it.safe() } }
                .onFailure { AppLog.swallowed("CapabilityHub", it) }
                .getOrDefault(emptyList())
        }.filter { it.available() }
    }

    /** 给能力清单/诊断页使用的实时状态摘要。 */
    fun statusSummary(context: Context): String {
        val all = inspect(context)
        if (all.isEmpty()) return "能力中心：插件能力尚未登记。"
        val ready = all.filter { it.ready }
        val labels = ready.map { it.descriptor.domain }.distinct()
            .sortedBy { it.ordinal }.joinToString("、") { domain ->
                when (domain) {
                    CapabilityDomain.IMAGE_UNDERSTANDING -> "图片理解"
                    CapabilityDomain.OCR -> "OCR"
                    CapabilityDomain.DOCUMENT_PARSING -> "文档解析"
                    CapabilityDomain.COMPUTE -> "计算处理"
                    CapabilityDomain.CODE_EXECUTION -> "代码执行"
                    CapabilityDomain.WEB_SEARCH -> "网页搜索"
                    CapabilityDomain.SPEECH_RECOGNITION -> "语音识别"
                    CapabilityDomain.SPEECH_SYNTHESIS -> "语音合成"
                    CapabilityDomain.DEVICE_CONTROL -> "设备控制"
                    CapabilityDomain.CONNECTORS -> "连接器"
                    CapabilityDomain.PERSONAL_PRODUCTIVITY -> "个人效率"
                    CapabilityDomain.IMAGE_PROCESSING -> "图片处理"
                }
            }
        val pending = all.size - ready.size
        return "能力中心：已接入 ${ready.size} 个能力提供方（${labels.ifBlank { "暂无可用类别" }}）" +
            if (pending > 0) "；另有 ${pending} 个提供方需要启用、配置或恢复。" else "。"
    }

    /** 将用户当前意图映射到能力域，并返回候选工具及其优先级提示。 */
    fun routeTools(tools: List<Tool>, userText: String): CapabilityToolRouting {
        ensurePluginCatalogFresh()
        val domains = requestedDomains(userText)
        if (domains.isEmpty()) return CapabilityToolRouting(tools, emptySet())
        val snapshot = synchronized(this) { providers.values.toList() }
        val preferred = snapshot.flatMap { provider ->
            val descriptor = runCatching { provider.descriptor }
                .onFailure { AppLog.swallowed("CapabilityHub", it) }
                .getOrNull() ?: return@flatMap emptyList()
            if (descriptor.domain !in domains ||
                descriptor.cost != CapabilityCost.FREE ||
                (!descriptor.localOnly &&
                    descriptor.domain != CapabilityDomain.WEB_SEARCH))
                return@flatMap emptyList()
            runCatching { provider.tools() }
                .onFailure { AppLog.swallowed("CapabilityHub", it) }
                .getOrDefault(emptyList())
        }.map { it.safe() }
            .filter { it.available() && it.risk != com.xlm.aperiolite.tools.Risk.BLOCK }
            .distinctBy { it.nameEn }
        val names = preferred.map { it.nameEn }.filter { it.isNotBlank() }.toSet()
        val merged = if (preferred.isEmpty()) tools
            else (preferred + tools.map { it.safe() }).distinctBy { it.nameEn }
        return CapabilityToolRouting(merged, names)
    }

    fun prioritizeTools(tools: List<Tool>, userText: String): List<Tool> =
        routeTools(tools, userText).tools

    private fun requestedDomains(text: String): Set<CapabilityDomain> {
        val s = text.lowercase()
        val out = LinkedHashSet<CapabilityDomain>()
        fun has(vararg words: String) = words.any { w ->
            ModelShortlist.hasPositiveOccurrence(s, w)
        }
        if (has("搜索", "搜一下", "搜一搜", "联网", "网页", "新闻", "天气",
                "气温", "股价", "股票", "汇率", "公网ip", "域名解析",
                "附近", "周边", "酒店", "餐厅", "火车票", "车次",
                "实时", "查资料", "查最新")) out += CapabilityDomain.WEB_SEARCH
        if (has("文件", "文档", "pdf", "docx", "xlsx", "pptx", "表格",
                "读取", "解析", "提取文字", "压缩文件", "解压文件"))
            out += CapabilityDomain.DOCUMENT_PARSING
        if (has("识别图片文字", "图片转文字", "提取图片文字", "ocr",
                "识别文字", "扫描文字")) out += CapabilityDomain.OCR
        if (has("运行代码", "执行代码", "终端", "shell", "脚本",
                "命令行", "编译代码", "运行程序")) out += CapabilityDomain.CODE_EXECUTION
        if (has("打开应用", "启动应用", "手机设置", "wifi", "蓝牙",
                "音量", "亮度", "手电筒", "截屏", "截图", "屏幕",
                "通知", "拨打电话", "发短信", "传感器")) out += CapabilityDomain.DEVICE_CONTROL
        if (has("github", "邮箱", "邮件", "电脑上", "电脑端", "mcp",
                "连接器", "第三方账号")) out += CapabilityDomain.CONNECTORS
        if (has("计算", "算一下", "换算", "日期间隔", "时间戳",
                "编码", "解码", "颜色转换", "文本去重", "字数统计"))
            out += CapabilityDomain.COMPUTE
        if (has("待办", "提醒", "日程", "记账", "笔记", "备忘",
                "习惯", "番茄钟", "倒数日", "登记", "记录"))
            out += CapabilityDomain.PERSONAL_PRODUCTIVITY
        if (has("图片处理", "图片压缩", "图片转换", "裁剪图片",
                "旋转图片", "去水印", "修图", "二维码"))
            out += CapabilityDomain.IMAGE_PROCESSING
        return out
    }

    private fun costAllowed(
        cost: CapabilityCost,
        query: CapabilityQuery
    ): Boolean = when (cost) {
        CapabilityCost.FREE -> true
        CapabilityCost.METERED -> query.allowMetered
        CapabilityCost.PAID -> query.allowPaid
        CapabilityCost.UNKNOWN -> false
    }
}


/**
 * Bridges the existing PluginRegistry into the capability directory.
 * It never invokes tools: callers still pass returned tools to ToolPipeline.
 */
private class RegisteredPluginCapabilityProvider(
    private val snapshot: PluginRegistry.CapabilitySnapshot,
    private val domain: CapabilityDomain
) : CapabilityProvider {
    private val manifest get() = snapshot.manifest
    private val pluginId get() = manifest.id
    private fun current(): PluginRegistry.CapabilitySnapshot? =
        PluginRegistry.capabilitySnapshot(pluginId)

    private val freeLocalIds = setOf(
        "daily", "system", "document", "office", "file_ops",
        "archiveinspect", "notifications", "terminal", "codepreview",
        "clipboard", "devicectl", "calc", "notes", "screenshot", "media",
        "files", "settings", "calendar", "qr", "ledger", "countdown",
        "texttools", "quickopen", "deviceinfo", "todo", "habit",
        "calendarinfo", "imageinfo", "imageconvert", "imagezip",
        "filezip", "dateinterval", "lifecalc", "encode", "timestamp",
        "textclean", "colorconv", "randomdecide", "textdigest",
        "sensor", "netinfo", "storageadvice", "pomodoro", "filehash",
        "qrdecode", "textcrypto", "displayctl", "usagestats",
        "notifdigest", "bookmarks", "quickreply"
    )
    private val freeNetworkIds = setOf(
        "web", "webread", "currency", "publicip", "dns", "netspeed"
    )

    private fun belongs(tool: Tool): Boolean =
        classifyCapabilityTool(tool, pluginId) == domain

    private fun liveTools(): List<Tool> =
        current()?.takeIf { it.enabled }?.tools.orEmpty().filter(::belongs)

    private val domainLabel = when (domain) {
        CapabilityDomain.IMAGE_UNDERSTANDING -> "图片理解"
        CapabilityDomain.OCR -> "文字识别"
        CapabilityDomain.DOCUMENT_PARSING -> "文档解析"
        CapabilityDomain.COMPUTE -> "计算处理"
        CapabilityDomain.CODE_EXECUTION -> "代码执行"
        CapabilityDomain.WEB_SEARCH -> "网页搜索"
        CapabilityDomain.SPEECH_RECOGNITION -> "语音识别"
        CapabilityDomain.SPEECH_SYNTHESIS -> "语音合成"
        CapabilityDomain.DEVICE_CONTROL -> "设备控制"
        CapabilityDomain.CONNECTORS -> "外部连接器"
        CapabilityDomain.PERSONAL_PRODUCTIVITY -> "个人效率"
        CapabilityDomain.IMAGE_PROCESSING -> "图片处理"
    }
    private val phoneNetworkProvider = pluginId == "phone" &&
        domain == CapabilityDomain.WEB_SEARCH
    private val localOnly = pluginId in freeLocalIds ||
        (pluginId == "phone" && domain == CapabilityDomain.DEVICE_CONTROL)
    private val cost = when {
        phoneNetworkProvider -> CapabilityCost.UNKNOWN
        pluginId in freeLocalIds || pluginId in freeNetworkIds ||
            (pluginId == "phone" && domain == CapabilityDomain.DEVICE_CONTROL) ->
            CapabilityCost.FREE
        else -> CapabilityCost.UNKNOWN
    }

    override val descriptor = CapabilityDescriptor(
        id = "plugin.${pluginId.lowercase().replace(Regex("[^a-z0-9_.-]"), "_").take(20)}.${pluginId.hashCode().toString(16)}.${domain.name.lowercase()}",
        title = manifest.name + " · " + domainLabel,
        domain = domain,
        source = when {
            pluginId in freeLocalIds ||
                (pluginId == "phone" && domain == CapabilityDomain.DEVICE_CONTROL) ->
                CapabilitySource.ON_DEVICE
            pluginId in freeNetworkIds -> CapabilitySource.FREE_NETWORK
            else -> CapabilitySource.USER_CONFIGURED
        },
        cost = cost,
        localOnly = localOnly,
        supportedMimeTypes = when (domain) {
            CapabilityDomain.DOCUMENT_PARSING -> setOf(
                "application/pdf", "application/msword",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.ms-excel",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "text/*"
            )
            CapabilityDomain.IMAGE_PROCESSING,
            CapabilityDomain.IMAGE_UNDERSTANDING,
            CapabilityDomain.OCR -> setOf("image/*")
            else -> emptySet()
        },
        tags = setOf("plugin", manifest.source, pluginId, domain.name.lowercase()),
        priority = if (localOnly) 10 else 30,
        enabled = true
    )

    override fun availability(context: Context): CapabilityAvailability {
        val live = current() ?: return CapabilityAvailability(
            CapabilityAvailabilityState.UNAVAILABLE, "插件已从注册表移除"
        )
        if (!live.enabled) return CapabilityAvailability(
            CapabilityAvailabilityState.UNAVAILABLE, "插件当前已关闭"
        )
        val matching = live.tools.filter(::belongs)
        if (matching.isEmpty() || matching.none {
                runCatching { it.available() }.getOrDefault(false)
            }) return CapabilityAvailability(
                CapabilityAvailabilityState.TEMPORARILY_UNAVAILABLE,
                "该能力类别当前没有可用工具"
            )
        return CapabilityAvailability(CapabilityAvailabilityState.READY)
    }

    override fun tools(): List<Tool> = liveTools()
}

/** 按单个工具用途分类，避免把一个混合插件包整体误标成某种能力。 */
private fun classifyCapabilityTool(tool: Tool, pluginId: String): CapabilityDomain {
    val id = runCatching { tool.nameEn.lowercase() }.getOrDefault("")
    val text = id + " " +
        runCatching { tool.name.lowercase() }.getOrDefault("") + " " +
        runCatching { tool.description.take(300).lowercase() }.getOrDefault("")
    fun has(vararg words: String) = words.any { it in text }
    return when {
        has("ocr", "text_recognition", "recognize_text", "scan_text") ->
            CapabilityDomain.OCR
        has("github", "email", "mail_", "mcp", "pc_control",
            "computer_", "connector") -> CapabilityDomain.CONNECTORS
        has("web_search", "search_web", "web_read", "read_web",
            "nearby_poi", "train_12306", "public_ip", "dns_lookup",
            "currency", "exchange_rate", "network_speed") ->
            CapabilityDomain.WEB_SEARCH
        has("read_file", "write_file", "find_file", "file_", "office",
            "pdf", "document", "spreadsheet", "archive", "zip_file") ->
            CapabilityDomain.DOCUMENT_PARSING
        has("terminal", "shell", "run_code", "code_preview",
            "script_", "root_cmd", "shizuku_cmd") ->
            CapabilityDomain.CODE_EXECUTION
        has("image", "photo", "watermark", "qr_", "qrcode") ->
            CapabilityDomain.IMAGE_PROCESSING
        has("open_app", "app_operate", "screen", "wifi", "bluetooth",
            "volume", "flashlight", "brightness", "system_status",
            "screenshot", "phone", "media_control", "sensor",
            "notification", "settings", "device_") ->
            CapabilityDomain.DEVICE_CONTROL
        has("calculator", "calc", "date_interval", "timestamp",
            "encode", "decode", "color_convert", "text_clean",
            "text_digest", "random") -> CapabilityDomain.COMPUTE
        has("reminder", "todo", "calendar", "note", "ledger",
            "habit", "countdown", "pomodoro", "bookmark",
            "quick_reply") -> CapabilityDomain.PERSONAL_PRODUCTIVITY
        else -> when (pluginId) {
            "web", "webread", "ap1_search", "ap1_train" ->
                CapabilityDomain.WEB_SEARCH
            "account", "pccontrol", "pluginfile", "ap1_mcp",
            "ap1_mcp_stdio" -> CapabilityDomain.CONNECTORS
            "document", "office", "files", "file_ops", "filezip",
            "archiveinspect" -> CapabilityDomain.DOCUMENT_PARSING
            "terminal", "codepreview", "root", "shizuku",
            "ap1_terminal_session", "linuxenv" -> CapabilityDomain.CODE_EXECUTION
            "system", "settings", "media", "phone", "notifications",
            "clipboard", "devicectl", "screenshot", "displayctl",
            "sensor", "deviceinfo", "netinfo", "usagestats" ->
                CapabilityDomain.DEVICE_CONTROL
            "calc", "dateinterval", "lifecalc", "timestamp",
            "encode", "textclean", "colorconv", "randomdecide",
            "texttools", "textdigest" -> CapabilityDomain.COMPUTE
            "imageinfo", "imageconvert", "imagezip", "qr", "qrdecode",
            "imageedit" -> CapabilityDomain.IMAGE_PROCESSING
            else -> CapabilityDomain.PERSONAL_PRODUCTIVITY
        }
    }
}

/** Rebuild only the plugin-backed portion; independent native providers are preserved. */
@Synchronized
fun CapabilityHub.syncFromPluginRegistry() {
    synchronized(this) {
        syncedPluginProviderIds.forEach { unregister(it) }
        syncedPluginProviderIds.clear()
        PluginRegistry.capabilitySnapshots().forEach { snapshot ->
            snapshot.tools.map {
                classifyCapabilityTool(it, snapshot.manifest.id)
            }.distinct().forEach { domain ->
                val provider = RegisteredPluginCapabilityProvider(snapshot, domain)
                if (register(provider)) syncedPluginProviderIds += provider.descriptor.id
            }
        }
        // 已完成镜像同步后复位脏标记，避免下一次读取重复全量重建。
        markPluginCatalogClean()
    }
}
