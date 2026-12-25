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
    CONNECTORS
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
    }

    /** 返回完整目录状态，包含需要授权/配置的能力，供设置页和诊断使用。 */
    fun inspect(context: Context): List<CapabilityCandidate> {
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
            CapabilityCandidate(descriptor, availability)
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
    private val snapshot: PluginRegistry.CapabilitySnapshot
) : CapabilityProvider {
    private val manifest get() = snapshot.manifest
    private val pluginId get() = manifest.id
    private fun current(): PluginRegistry.CapabilitySnapshot? =
        PluginRegistry.capabilitySnapshot(pluginId)
    private val webSearchIds = setOf("web", "webread", "browserauto")
    private val networkIds = setOf(
        "web", "webread", "browserauto", "currency", "publicip", "dns",
        "netspeed"
    )
    private val connectorIds = setOf(
        "account", "pccontrol", "pluginfile", "ap1_mcp", "ap1_mcp_stdio"
    )
    // Only positively identified local/system packs are marked FREE.
    // New or third-party packs default to UNKNOWN and cannot auto-route.
    private val localFreeIds = setOf(
        "daily", "system", "document", "office", "file_ops", "files",
        "filezip", "calc", "lifecalc", "dateinterval", "timestamp",
        "colorconv", "encode", "textclean", "texttools", "randomdecide",
        "terminal", "codepreview", "root", "shizuku", "devicectl",
        "settings", "media", "phone", "calendar", "notifications",
        "clipboard", "screenshot", "displayctl", "sensor", "netinfo",
        "deviceinfo", "quickopen", "imageinfo", "imageconvert",
        "imagezip", "qr", "qrdecode", "textdigest"
    )

    private val domain: CapabilityDomain = when (pluginId) {
        in webSearchIds -> CapabilityDomain.WEB_SEARCH
        in connectorIds -> CapabilityDomain.CONNECTORS
        "document", "office", "file_ops", "files", "filezip" ->
            CapabilityDomain.DOCUMENT_PARSING
        "calc", "lifecalc", "dateinterval", "timestamp", "colorconv",
        "encode", "textclean", "texttools", "randomdecide" ->
            CapabilityDomain.COMPUTE
        "terminal", "codepreview", "root", "shizuku" ->
            CapabilityDomain.CODE_EXECUTION
        "devicectl", "system", "settings", "media", "phone", "calendar",
        "notifications", "clipboard", "screenshot", "displayctl",
        "sensor", "netinfo", "deviceinfo", "quickopen" ->
            CapabilityDomain.DEVICE_CONTROL
        else -> CapabilityDomain.COMPUTE
    }

    private val localOnly = pluginId in localFreeIds
    private val cost = when {
        pluginId in localFreeIds || pluginId in networkIds -> CapabilityCost.FREE
        else -> CapabilityCost.UNKNOWN
    }

    override val descriptor = CapabilityDescriptor(
        id = "plugin.$pluginId",
        title = manifest.name,
        domain = domain,
        source = when {
            pluginId in localFreeIds -> CapabilitySource.ON_DEVICE
            pluginId in networkIds -> CapabilitySource.FREE_NETWORK
            else -> CapabilitySource.USER_CONFIGURED
        },
        cost = cost,
        localOnly = localOnly,
        tags = setOf("plugin", manifest.source, pluginId),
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
        if (live.tools.isEmpty() || live.tools.none { runCatching { it.available() }.getOrDefault(false) }) {
            return CapabilityAvailability(
                CapabilityAvailabilityState.TEMPORARILY_UNAVAILABLE,
                "插件没有当前可用的工具"
            )
        }
        return CapabilityAvailability(CapabilityAvailabilityState.READY)
    }

    override fun tools(): List<Tool> = current()?.tools.orEmpty()
}

/** Rebuild only the plugin-backed portion; independent native providers are preserved. */
@Synchronized
fun CapabilityHub.syncFromPluginRegistry() {
    synchronized(this) {
        syncedPluginProviderIds.forEach { unregister(it) }
        syncedPluginProviderIds.clear()
        PluginRegistry.capabilitySnapshots().forEach { snapshot ->
            val provider = RegisteredPluginCapabilityProvider(snapshot)
            if (register(provider)) syncedPluginProviderIds += provider.descriptor.id
        }
    }
}
