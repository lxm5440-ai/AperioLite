package com.xlm.aperiolite.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.speech.SpeechRecognizer
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.safe

/**
 * Aperio 只有聊天、工作两区，不做多余分组（工作区分组不吸收）。
 * 核心四条硬规矩：能直达就直达、直接执行（支付购买类先确认）、失败明说、一键停止。
 */
data class CapabilityItem(val name: String, val ready: Boolean, val note: String)

/**
 * 任务开始时扫一遍系统本身有的能力，充分利用、不瞎猜：
 * 直达工具、办事通道、账号、语音输入、悬浮窗、插件。
 * 结果缓存 5 分钟，开关/权限变化后由界面层 invalidate，不拖慢任务。
 */
private val CAPABILITY_NEWLINE_RE = Regex("[\\r\\n]+")

object CapabilityScanner {
    private const val CACHE_MS = 5 * 60 * 1000L
    @Volatile private var cachedAt = 0L
    private var cached: List<CapabilityItem> = emptyList()
    private var cachedKey = 0

    fun invalidate() { cachedAt = 0L; cachedKey = 0 }

    /** 仅当缓存超过 [maxAgeMs] 时失效：短时间切回前台复用高频扫描结果，权限变更仍走 [invalidate]。 */
    fun invalidateIfOlderThan(maxAgeMs: Long = 60_000L) {
        val now = System.currentTimeMillis()
        if (cachedAt == 0L || now - cachedAt >= maxAgeMs.coerceAtLeast(0L)) {
            invalidate()
        }
    }

    @Synchronized
    fun scan(
        ctx: Context,
        tools: List<Tool>,
        accountNotes: List<CapabilityItem> = emptyList(),
        force: Boolean = false
    ): List<CapabilityItem> {
        // 缓存必须认入参：工具清单/账号说明变了就重扫，不能拿旧
        // 结果糊弄新状态。键用滚动哈希，不拼上百个工具名的长串。
        var key = tools.size
        for (tool in tools) {
            val t = tool.safe()
            key = key * 31 + t.nameEn.hashCode()
            key = key * 31 + if (t.available()) 1 else 0
            key = key * 31 + t.description.hashCode()
        }
        for (note in accountNotes) {
            key = key * 31 + note.name.hashCode()
            key = key * 31 + if (note.ready) 1 else 0
            key = key * 31 + note.note.hashCode()
        }
        // 通道/语音/悬浮窗/插件开关变化也要作废缓存，不能只认
        // 工具名拿 5 分钟前的状态糊弄（探测都是只读轻量检查）
        val channelProbe = try {
            ChannelPolicy.probe(ctx)
        } catch (e: Exception) {
            AppLog.swallowed("CapabilityScanner.channelProbe", e)
            emptyList()
        }
        for (ch in channelProbe) {
            key = key * 31 + ch.channel.label.hashCode()
            key = key * 31 + if (ch.ready) 1 else 0
            key = key * 31 + ch.note.hashCode()
        }
        key = key * 31 + if (try {
                SpeechRecognizer.isRecognitionAvailable(ctx)
            } catch (e: Exception) {
                AppLog.swallowed("CapabilityScanner.voiceProbe", e)
                false
            }) 1 else 0
        key = key * 31 + if (OverlayReserve.canDraw(ctx)) 1 else 0
        for (tool in PluginRegistry.activeTools())
            key = key * 31 + tool.safe().nameEn.hashCode()
        val now = System.currentTimeMillis()
        if (!force && cached.isNotEmpty() && key == cachedKey &&
            now - cachedAt < CACHE_MS) return cached
        val items = ArrayList<CapabilityItem>(tools.size + 8)
        tools.forEach { raw ->
            val t = raw.safe()
            val ok = t.available()
            items += CapabilityItem("工具·${t.name}", ok,
                if (ok) t.description else "当前不可用")
        }
        // 单个探测抛异常只少报这一项，不拖垮整次扫描
        if (channelProbe.isEmpty()) {
            items += CapabilityItem("通道", false, "通道状态探测失败")
        } else channelProbe.forEach {
            items += CapabilityItem("通道·${it.channel.label}", it.ready, it.note)
        }
        items += accountNotes
        val voiceOk = try { SpeechRecognizer.isRecognitionAvailable(ctx) } catch (e: Exception) {
            AppLog.swallowed("CapabilityScanner.voiceProbe", e)
            false
        }
        items += CapabilityItem("语音输入", voiceOk,
            if (voiceOk) "系统语音识别可用，点麦克风说话" else "本机没有可用的语音识别服务")
        val overlayOk = OverlayReserve.canDraw(ctx)
        items += CapabilityItem("悬浮窗", overlayOk,
            if (overlayOk) "已授权，可在权限页开启光点" else "未授权，需要时在设置里开启")
        val pluginTools = PluginRegistry.activeTools()
        items += CapabilityItem("插件", pluginTools.isNotEmpty(),
            if (pluginTools.isEmpty()) "暂无已启用插件"
            else "已启用 " + pluginTools.size + " 个工具：" +
                pluginTools.take(12).joinToString("、") { it.safe().name } +
                if (pluginTools.size > 12) " 等" else "")
        cached = items; cachedAt = now; cachedKey = key
        return items
    }

    /**
     * 给模型的能力说明。纯聊天模型绝不能收到整份「工具·…」清单：
     * 它没有真调用通道，只会把清单和调用过程写成正文冒充执行。
     * 这类模型只告诉它办不了、该让用户说什么直达触发词。
     */
    fun summaryForModel(
        items: List<CapabilityItem>, canCallTools: Boolean = true
    ): String {
        // 原则性说明，不堆禁令：长规则清单只会让弱模型
        // 盯着规则不敢答、或把清单复读成正文。事实边界
        // （没工具通道、没真执行）说清即可，怎么答模型定。
        if (!canCallTools) return "当前模型没有工具调用通道：" +
            "结合上下文能答的直接答；需要真执行或查实时信息" +
            "而这次办不了的，明说没办成、卡在哪，不假装已" +
            "执行（本地直达可能没命中，不保证已查到）。" +
            RealtimeFacts.promptRule(withTools = false)
        // 工具清单已经在接口 tools 参数里逐个给了，系统提示再列
        // 一遍上百个中文名纯属重复占上下文，还给模型正文仿冒
        // 「工具·…」提供素材。这里只报数量、通道/账号等非工具
        // 能力和暂不可用项，模型照 tools 参数真调用。
        var readyTools = 0
        val readyOther = mutableListOf<String>()
        val notReady = mutableListOf<String>()
        for (item in items) {
            // 没换行不跑正则（上百项每发一句扫一遍）
            val name = (if ('\n' in item.name || '\r' in item.name)
                item.name.replace(CAPABILITY_NEWLINE_RE, " ")
            else item.name).take(40)
            when {
                item.ready && name.startsWith("工具·") -> readyTools++
                item.ready -> readyOther += name
                else -> notReady += name
            }
        }
        return "本机可用工具 " + readyTools +
            " 个，在接口工具清单里，按需真调用即可；" +
            "闲聊和能直接答的不必调工具。其他可用能力：" +
            readyOther.take(12).joinToString("、")
                .ifEmpty { "无" } +
            "。暂不可用：" +
            notReady.take(12).joinToString("、").ifEmpty { "无" } +
            (if (notReady.size > 12)
                " 等 " + notReady.size + " 项" else "") +
            "（不在本轮清单的，如默认关闭或被关掉的插件包，" +
            "这轮用不了）。结果以工具真返回为准，没办成" +
            "明说卡在哪。" +
            RealtimeFacts.promptRule(withTools = true)
    }
}

/** 悬浮窗权限探测与引导（云朵窗本体在 ui/FloatingDot.kt）。 */
object OverlayReserve {
    fun canDraw(ctx: Context): Boolean = try {
        Settings.canDrawOverlays(ctx)
    } catch (e: Exception) {
        AppLog.swallowed("OverlayReserve.canDraw", e)
        false
    }

    fun guideIntent(ctx: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:" + ctx.packageName)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun statusText(ctx: Context): String =
        if (canDraw(ctx)) "悬浮窗：已授权，可开启流光光点（贴边半隐藏，点开小窗，长按说话，拖到底部隐藏）"
        else "悬浮窗：未授权，点「去开启」在系统设置里允许 Aperio 显示在其他应用上层"
}

// 纯逻辑对象已拆独立文件（同包）：RecordEntry/FollowUpLogic/DirectRouter/
// TaskLog/ExperienceMemoryLogic/TaskLearning/Stop/ToolProgress/PluginRegistry。
