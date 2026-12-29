package com.xlm.aperiolite.core

import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.defaultTools
import com.xlm.aperiolite.tools.safe
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/** 跨工具/界面通知插件清单变化，驱动工具清单和能力快照重建。 */
object PluginRefreshSignal {
    var tick by mutableIntStateOf(0)
}

// 2026-12-23 重架构第一步：自 Core.kt 机械搬移（同包，行为不变）。

/** 后面加东西的预留接口：都以 Tool 形式接入，不改核心、不加分组。扩展能力走 Plugin 接口接，不进核心。 */
interface Plugin { val name: String; fun tools(): List<Tool> }

/** 插件清单：所有脚本/包统一声明，不进核心。 */
data class PluginManifest(
    val id: String, val name: String, val version: String,
    val apiVersion: Int, val minHostVersionCode: Int,
    val permissions: List<String> = emptyList(),
    /** 必要插件：核心日常能力，只可开关、不可删除，免得删了助手残废。 */
    val essential: Boolean = false,
    val description: String = "",
    /** 来源：内置 / 粘贴代码 / 导入文件 / 导入包 / 旧插件转代码，界面明示。 */
    val source: String = "内置"
)

/**
 * 插件注册表：接口只增不改，宿主兼容最近两个大版本；
 * 工具重名整包拒绝并明说冲突，单个插件坏不拖垮全应用，开关用户自己管。
 */
object PluginRegistry {
    const val HOST_API = 1
    // 注册时把工具清单快照下来：之后不再反复调插件 tools()。
    // 否则插件每次返回不同清单能绕过重名检查，界面每次重组也白调一遍。
    private data class Entry(
        val manifest: PluginManifest, val plugin: Plugin, val tools: List<Tool>
    )
    private val plugins = mutableListOf<Entry>()
    // 当前构建声明的插件包目录：与运行注册表分离，便于区分代码存在/注册成功/启用。
    private val declared = LinkedHashMap<String, PluginManifest>()
    // 最近一次注册失败原因，供自我认知定位声明存在但不可用的原因。
    private val registrationIssues = LinkedHashMap<String, String>()
    private val enabled = mutableSetOf<String>()
    private val nameEnPattern = Regex("[a-zA-Z0-9_-]{1,64}")
    // 注册查重集合随注册/删除增量维护：启动注册几十个包时
    // 不再每包把已注册上百个工具全表 flatMap 扫两遍。
    private val registeredIds = mutableSetOf<String>()
    private val registeredNameEn = mutableSetOf<String>()
    private val registeredNames = mutableSetOf<String>()
    private val defaultNameEn by lazy {
        defaultTools().map { it.nameEn }.toSet()
    }
    private val defaultNames by lazy {
        defaultTools().map { it.name }.toSet()
    }
    // 已启用工具清单缓存：路由/扫描/清单生成高频调用，
    // 注册、删除、开关变化时才重建。
    private var activeCache: List<Tool>? = null
    // 按需启用资格（2026-12-24 入口统一）：低频包默认关
    // 是精简清单、不是删功能。用户/模型点名要用时可临时
    // 启用整包真办，不用先去插件页手动开。资格只给
    // 「默认关且用户没手动关过」的包，由 BuiltinPlugins
    // 注册后写入；用户手动关任何包（setEnabled false）
    // 立刻撤销资格，模型不许把用户关掉的包复活。
    private val onDemandEligible = mutableSetOf<String>()
    private var declaredHostVersionCode: Int = 0

    /** 所有目录变更统一使能力扫描缓存和能力中心插件镜像失效，并通知界面刷新。 */
    private fun invalidateCapabilityCatalog() {
        CapabilityScanner.invalidate()
        CapabilityHub.markPluginCatalogDirty()
        PluginRefreshSignal.tick++
    }

    private fun rejectRegistration(manifest: PluginManifest, message: String): ToolResult {
        // 重复注册不能把一个已正常运行的包误标成注册失败。
        if (manifest.id !in registeredIds &&
            registrationIssues[manifest.id] != message) {
            registrationIssues[manifest.id] = message
            invalidateCapabilityCatalog()
        }
        return ToolResult(false, message)
    }

    @Synchronized fun registrationIssue(id: String): String? = registrationIssues[id]

    @Synchronized
    fun register(
        manifest: PluginManifest, plugin: Plugin, hostVersionCode: Int,
        reservedNameEn: Set<String> = emptySet()
    ): ToolResult {
        if (manifest.id.isBlank() || manifest.name.isBlank())
            return rejectRegistration(manifest, "插件清单不完整（缺编号或名字），未加载")
        if (manifest.apiVersion !in (HOST_API - 1)..HOST_API)
            return rejectRegistration(manifest, "插件「${manifest.name}」接口版本不兼容，未加载")
        if (hostVersionCode < manifest.minHostVersionCode)
            return rejectRegistration(manifest, "插件「${manifest.name}」需要更新的 Aperio，未加载")
        if (manifest.id in registeredIds)
            return rejectRegistration(manifest, "插件「${manifest.name}」已注册，未重复加载")
        // 单个插件坏不拖垮全应用：tools() 抛异常只拒这个插件
        val newTools = try { plugin.tools().map { it.safe() } } catch (apErr: Exception) { AppLog.swallowed("PluginRegistry", apErr);
            return rejectRegistration(manifest, "插件「${manifest.name}」工具清单读不了，未加载")
        }
        if (newTools.any { it.name.isBlank() || !nameEnPattern.matches(it.nameEn) })
            return rejectRegistration(manifest, "插件「${manifest.name}」有工具名字不合规，整包未加载")
        if (newTools.map { it.nameEn }.distinct().size != newTools.size ||
            newTools.map { it.name }.distinct().size != newTools.size)
            return rejectRegistration(manifest, "插件「${manifest.name}」自己有重名工具，整包未加载")
        // 核心工具名永远保留，调用方忘了传 reserved 也不能被插件顶掉
        val clash = newTools.firstOrNull {
            it.nameEn in reservedNameEn || it.nameEn in defaultNameEn ||
                it.nameEn in registeredNameEn
        }
        if (clash != null)
            return rejectRegistration(manifest, "插件「${manifest.name}」工具 ${clash.nameEn} 与已有冲突，整包未加载")
        // 中文名也查重:确认卡/学习记录按中文名,同名会混淆抢路由
        val cnClash = newTools.firstOrNull {
            it.name in defaultNames || it.name in registeredNames
        }
        if (cnClash != null)
            return rejectRegistration(manifest,
                "插件「${manifest.name}」工具名「${cnClash.name}」与已有工具重名，整包未加载，改个名字再导入")
        registrationIssues.remove(manifest.id)
        plugins += Entry(manifest, plugin, newTools)
        registeredIds += manifest.id
        newTools.forEach {
            registeredNameEn += it.nameEn; registeredNames += it.name
        }
        activeCache = null
        invalidateCapabilityCatalog()
        return ToolResult(true, "插件「${manifest.name}」已注册，启用后可用")
    }

    /** 更新当前构建声明目录；版本/成员变化时请求能力档案重建。 */
    @Synchronized fun setDeclaredManifests(
        manifests: List<PluginManifest>, hostVersionCode: Int = declaredHostVersionCode
    ) {
        val next = LinkedHashMap<String, PluginManifest>()
        manifests.forEach { manifest -> if (manifest.id.isNotBlank()) next[manifest.id] = manifest }
        val changed = declared != next || declaredHostVersionCode != hostVersionCode
        declared.clear(); declared.putAll(next)
        declaredHostVersionCode = hostVersionCode.coerceAtLeast(0)
        registrationIssues.keys.retainAll(next.keys)
        if (changed) invalidateCapabilityCatalog()
    }

    @Synchronized fun declaredManifests(): List<PluginManifest> = declared.values.toList()

    /** 删除插件时同步清理声明目录。 */
    @Synchronized fun removeDeclaredManifest(id: String): Boolean {
        val removed = declared.remove(id) != null
        val issueRemoved = registrationIssues.remove(id) != null
        if (removed || issueRemoved) invalidateCapabilityCatalog()
        return removed
    }
    @Synchronized fun declaredHostVersionCode(): Int = declaredHostVersionCode

    /** 用户代码插件增删改后，只替换代码来源项，保留内置构建目录。 */
    @Synchronized fun replaceDeclaredCodeManifests(manifests: List<PluginManifest>) {
        val next = LinkedHashMap<String, PluginManifest>()
        // 代码插件更新不能误删独立维护的 MCP 动态目录。
        declared.values.filter { it.source == "内置" || it.source == "MCP远程" }
            .forEach { next[it.id] = it }
        manifests.forEach { manifest ->
            if (manifest.id.isNotBlank()) next[manifest.id] = manifest
        }
        registrationIssues.keys.removeAll { id ->
            val old = declared[id]
            old?.source != "内置" && id !in next
        }
        if (next != declared) {
            declared.clear(); declared.putAll(next)
            invalidateCapabilityCatalog()
        }
    }

    /** MCP 目录由最近一次本地验证快照驱动，刷新时只替换 MCP 项。 */
    @Synchronized fun replaceDeclaredMcpManifests(manifests: List<PluginManifest>) {
        val next = LinkedHashMap<String, PluginManifest>()
        declared.values.filter { it.source != "MCP远程" }
            .forEach { next[it.id] = it }
        manifests.forEach { manifest ->
            if (manifest.id.isNotBlank() && manifest.source == "MCP远程")
                next[manifest.id] = manifest
        }
        registrationIssues.keys.removeAll { id ->
            declared[id]?.source == "MCP远程" && id !in next
        }
        if (next != declared) {
            declared.clear(); declared.putAll(next)
            invalidateCapabilityCatalog()
        }
    }

    /** 判断工具是否来自已注册插件；不把默认核心工具误标为插件。 */
    @Synchronized fun isRegisteredTool(nameEn: String): Boolean = nameEn in registeredNameEn

    @Synchronized fun setEnabled(id: String, on: Boolean) {
        val changed = if (on) enabled.add(id) else enabled.remove(id)
        val eligibilityChanged = if (!on) onDemandEligible.remove(id) else false
        if (changed || eligibilityChanged) {
            activeCache = null
            invalidateCapabilityCatalog()
        }
    }

    /** 注册后写入按需资格：只收已注册、当前未启用的包。 */
    @Synchronized fun setOnDemandEligible(ids: Set<String>) {
        val next = ids.filter { id -> id in registeredIds && id !in enabled }.toSet()
        if (next != onDemandEligible) {
            onDemandEligible.clear()
            onDemandEligible += next
            invalidateCapabilityCatalog()
        }
    }

    @Synchronized fun isOnDemandEligible(id: String): Boolean =
        id in onDemandEligible && id !in enabled

    /** 当前可按需启用的休眠工具（默认关的低频包）。 */
    @Synchronized fun dormantTools(): List<Tool> {
        val out = ArrayList<Tool>()
        for (entry in plugins) {
            if (entry.manifest.id in onDemandEligible &&
                entry.manifest.id !in enabled) out += entry.tools
        }
        return out
    }

    /** 休眠包里按英文名/中文名找工具，找到返回 (包编号, 工具)。 */
    @Synchronized fun dormantTool(name: String): Pair<String, Tool>? {
        val key = name.trim()
        if (key.isEmpty()) return null
        for (entry in plugins) {
            if (entry.manifest.id !in onDemandEligible ||
                entry.manifest.id in enabled) continue
            entry.tools.firstOrNull {
                it.nameEn == key || it.name == key
            }?.let { return entry.manifest.id to it }
        }
        return null
    }

    /**
     * 点名按需启用：工具在休眠包里就整包启用并返回工具；
     * 不在/没资格返回 null。只改内存开关不落盘——重启后
     * 仍按默认关+用户开关走，精简口径不被一次调用冲掉；
     * 用户想常开去插件页开（那条路落盘）。
     */
    @Synchronized fun enableOnDemand(name: String): Tool? {
        val (id, tool) = dormantTool(name) ?: return null
        enabled += id
        onDemandEligible -= id
        activeCache = null
        invalidateCapabilityCatalog()
        return tool
    }

    @Synchronized fun isEnabled(id: String): Boolean = id in enabled

    @Synchronized fun activeTools(): List<Tool> {
        activeCache?.let { return it }
        val out = ArrayList<Tool>()
        for (entry in plugins) {
            if (entry.manifest.id in enabled) out += entry.tools
        }
        activeCache = out
        return out
    }

    @Synchronized fun manifests(): List<PluginManifest> = plugins.map { it.manifest }

    /** Read-only snapshot consumed by CapabilityHub; tools remain owned by this registry. */
    data class CapabilitySnapshot(
        val manifest: PluginManifest,
        val enabled: Boolean,
        val tools: List<Tool>
    )

    @Synchronized
    fun capabilitySnapshots(): List<CapabilitySnapshot> =
        plugins.map { entry ->
            CapabilitySnapshot(
                manifest = entry.manifest,
                enabled = entry.manifest.id in enabled,
                tools = entry.tools.toList()
            )
        }

    @Synchronized
    fun capabilitySnapshot(id: String): CapabilitySnapshot? =
        plugins.firstOrNull { it.manifest.id == id }?.let { entry ->
            CapabilitySnapshot(
                manifest = entry.manifest,
                enabled = id in enabled,
                tools = entry.tools.toList()
            )
        }

    /** 备份恢复后整表重建用：先清空再按存储重新注册，开关状态由存储决定。 */
    @Synchronized fun clearAll() {
        plugins.clear(); enabled.clear(); onDemandEligible.clear()
        registeredIds.clear()
        registeredNameEn.clear(); registeredNames.clear()
        activeCache = null
        declared.clear(); declaredHostVersionCode = 0
        registrationIssues.clear()
        invalidateCapabilityCatalog()
    }

    /** 删除插件：必要插件拒绝删除并明说；删掉的由界面层持久化，重启不复活。 */
    @Synchronized fun unregister(id: String): ToolResult {
        val entry = plugins.firstOrNull { it.manifest.id == id }
            ?: return ToolResult(false, "没有这个插件，未删除")
        if (entry.manifest.essential)
            return ToolResult(false, "「" + entry.manifest.name + "」是必要插件，不能删除，只能关闭")
        plugins.remove(entry); enabled -= id
        registrationIssues.remove(id)
        onDemandEligible -= id
        registeredIds -= id
        entry.tools.forEach {
            registeredNameEn -= it.nameEn; registeredNames -= it.name
        }
        activeCache = null
        invalidateCapabilityCatalog()
        return ToolResult(true, "已删除插件「" + entry.manifest.name + "」")
    }
}
// 通道不写死只 Shizuku：直达优先，根/Shizuku/无障碍按已授权择优，见 ChannelPolicy。
// 电脑互联、唤醒词、读界面等没有真实实现前不留空接口，免得假装已接通。
