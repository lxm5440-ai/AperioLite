package com.xlm.aperiolite.ui

/**
 * 主界面状态契约（重构第二步的安全部分，2026-12-23）。
 *
 * 背景：MainActivity 约 1.97 万行，AppState 内层类约 5500 行、
 * 直接捕获 Activity、launcher 与 Compose remember 槽位。整块搬走
 * 会同时动重组顺序、launcher 注册时机和 700 多处 s. 引用，收益只是
 * 维护、风险是真机才暴露的界面/状态回归，所以本步不硬拆（与
 * docs/roadmap.md「巨型文件只做顺手拆、不做大重构」一致）。
 *
 * 本文件只抽无 Android/Compose 依赖的纯状态规则，让字符串状态
 * （分区、确认原因、流式角色）先有类型和单测；MainActivity 仍持有
 * 原 mutableState 字段与原更新时机，行为不变。以后顺手拆某个区块时，
 * 新文件直接用这里的契约，不再各写一套字符串判定。
 */

/** 只有聊天/工作两区（用户定死，不新增分区）。storage 是落盘/恢复值。 */
enum class MainZone(val storage: String) {
    CHAT("chat"),
    WORK("work");

    companion object {
        /** 恢复保存值：认不出的返回 null，调用方保持当前区不乱跳。 */
        fun fromSaved(value: String?): MainZone? =
            entries.firstOrNull { it.storage == value }

        /** 必须给一个区时（如旧数据迁移）：认不出落回聊天区。 */
        fun fromStorageOrChat(value: String?): MainZone =
            fromSaved(value) ?: CHAT
    }
}

/**
 * 待确认原因只有两类：真付款/购买确认，与外部内容触发发送/删除的
 * 注入确认。队列回调仍传字符串（跨层协议不变），进界面状态时
 * 在这里收口成枚举；认不出的按付款类显示，与旧判定
 * （== "injection" 才算注入、其余按付款）一致，不新增确认种类。
 */
enum class PendingConfirmReason(val storage: String) {
    PAYMENT("payment"),
    INJECTION("injection");

    companion object {
        fun fromStorage(value: String?): PendingConfirmReason =
            if (value == INJECTION.storage) INJECTION else PAYMENT
    }
}

/**
 * 流式气泡状态快照。MainActivity 里仍是三个独立 mutableState
 * （streamingText/Role/ToolProgress）：逐片只改 text 时只有最后
 * 气泡重组，合并成一个状态对象会扩大重组范围，所以不合并字段，
 * 只把开始/清除/判定规则收口到这里。
 */
data class StreamingState(
    val text: String? = null,
    val role: String = "assistant",
    val toolProgress: Boolean = false
) {
    val active: Boolean get() = text != null

    /** 正在流模型回复正文（不是工具进度、不是语音草稿）。 */
    val isAssistantReply: Boolean
        get() = active && role == "assistant" && !toolProgress

    fun begin(role: String, initial: String = "",
              toolProgress: Boolean = false): StreamingState =
        StreamingState(initial, role, toolProgress)

    /** 清除只清文本与进度标记，角色保留（与旧 clearStreaming 一致）。 */
    fun cleared(): StreamingState =
        copy(text = null, toolProgress = false)
}

/** 忙时收到补充的去向（停止/通话/附件等前置判定仍在 send 里）。 */
enum class SupplementRoute {
    /** 流式回复/思考中：打断当前回复，原要求+补充合并重答。 */
    INTERRUPT_AND_MERGE,

    /** 工具/文件分析执行中：当前步做完再合并，剩余工具停下汇总。 */
    QUEUE_MERGE
}

object MainStateContract {
    /**
     * 与旧 send() 内联判定逐字等价：流式回复正文，或活动文案是
     * 正在想/正在自动选工具/正在汇总，才打断合并；工具进度气泡
     * 不算回复正文，走排队合并，避免把工具执行误当回复打断。
     */
    fun supplementRoute(streaming: StreamingState,
                        activity: String): SupplementRoute =
        if (streaming.isAssistantReply ||
            activity.startsWith("正在想") ||
            activity.startsWith("正在自动选工具") ||
            activity.startsWith("正在汇总"))
            SupplementRoute.INTERRUPT_AND_MERGE
        else SupplementRoute.QUEUE_MERGE

    /** 顶栏状态文案优先级：通话 > 待确认/忙碌活动 > 云备份 > 账号 > 就绪。 */
    fun statusText(callActive: Boolean, callStatus: String,
                   hasPending: Boolean, busy: Boolean,
                   activity: String, cloudBusy: Boolean,
                   accountBusy: Boolean): String = when {
        callActive -> callStatus.ifBlank { "通话中" }
        hasPending -> activity
        busy -> activity
        cloudBusy -> "正在备份/恢复…"
        accountBusy -> "正在验证账号…"
        else -> "就绪"
    }
}
