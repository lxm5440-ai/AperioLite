package com.xlm.aperiolite.core

import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult

/**
 * AP2 只有聊天、工作两区，不做多余分组（工作区分组不吸收）。
 * 核心四条硬规矩：能直达就直达、先确认后执行、失败明说、一键停止。
 */
object CapabilityScanner {
    fun scan(tools: List<Tool>) = tools.filter { it.available() }.map { it.name }
}

/** 第一层：直达路由，关键词命中直接走工具，不靠模型，纯聊天模型也能办事。 */
object DirectRouter {
    fun route(text: String, tools: List<Tool>): Tool? =
        tools.firstOrNull { it.available() && it.match(text) }
}

/**
 * 第二层预留：直达没命中时让模型挑工具，与第一层共用 Tool 接口和确认闸门。
 * 当前实现见 ui 层 streamChat 的 tools 参数与 tool_calls 解析（自动判断模型是否支持，无手动开关）。
 */
interface ModelToolLayer {
    fun enabled(): Boolean
    fun onModelToolCall(nameEn: String, argsJson: String): Pair<Tool, String>?
}

/** 任务日志：工作区展示，封顶防无限涨；learnHint 供以后同类任务改进。 */
object TaskLog {
    private const val MAX = 100
    val entries = mutableListOf<String>()
    @Synchronized
    fun log(s: String) {
        entries += s
        while (entries.size > MAX) entries.removeAt(0)
    }
    fun learnHint(): String = entries.takeLast(5).joinToString(";")
}

object Stop {
    @Volatile var stopped = false
    fun stop() { stopped = true }
    fun reset() { stopped = false }
}

/** 后面加东西的预留接口：都以 Tool 形式接入，不改核心、不加分组。口腔录入以后走 Plugin 插件接，不进核心。 */
interface Plugin { val name: String; fun tools(): List<Tool> }
interface PcLink { fun send(task: String): ToolResult }
interface WakeEngine { fun start(); fun stop() }
/** 通道不写死只 Shizuku：直达/Shizuku/无障碍独立应用/根，优先已有，见 ChannelPolicy。 */
interface ScreenReader { fun read(): ToolResult }
