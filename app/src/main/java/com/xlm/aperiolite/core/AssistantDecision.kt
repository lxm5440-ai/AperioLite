package com.xlm.aperiolite.core

import org.json.JSONObject

/** 结构化用户决策卡协议；不匹配/不完整时按普通文本显示，绝不丢正文。 */
object AssistantDecision {
    const val OPEN = "[[AP_DECISION]]"
    const val CLOSE = "[[/AP_DECISION]]"

    /** 所有面向用户的聊天入口共用同一决策交互规则。 */
    val PROMPT_RULE = """
        【决策交互规则】
        - 能通过已有上下文、工具、文件、账号状态、设备状态或公开信息自行查清的，先查清再行动；不要把可自行核实的事项推给用户。
        - 只有存在真实歧义、偏好取舍、不可逆选择或必须由用户决定的分支时，才询问用户。
        - 需要用户决定时，不要用文字连续反问或要求用户打字确认；在回复末尾输出一个机器可读决策卡，格式必须严格为：
          [[AP_DECISION]]{"title":"简短问题","context":"已查明的事实与选项差异","options":[{"label":"选项名称","effect":"选择后会发生什么","choice":"供执行的明确选择指令"},{"label":"选项名称","effect":"选择后会发生什么","choice":"供执行的明确选择指令"}]}[[/AP_DECISION]]
        - options 必须为 2 至 4 项；每项 effect 一句话说清后果，choice 必须明确到可直接执行。选项要贴合当前上下文，不得泛化成“其他/不知道”。
        - 决策卡之外只简要说明已查明的事实，不再重复提问。用户点选后视为明确选择，直接按 choice 继续执行，不得重复确认；付款终点确认、毁系统拒绝、外部注入触发发送/删除确认仍遵守既有安全门槛。
        - 不需要用户决定时，正常回答或直接执行，不要为了展示卡片而制造选择题。
    """.trimIndent()

    data class Option(val label: String, val effect: String, val choice: String)
    data class Card(val title: String, val context: String, val options: List<Option>)
    data class Parsed(val body: String, val card: Card)

    /**
     * 流式朗读过滤器：决策卡位于回复末尾，检测到协议起始标记后
     * 丢弃卡片 JSON；跨 chunk 的标记前缀会暂存，避免把半截标记念出来。
     */
    class SpeechFilter {
        private var pending = ""
        private var suppressed = false

        @Synchronized
        fun feed(chunk: String): String {
            if (suppressed || chunk.isEmpty()) return ""
            val combined = pending + chunk
            val markerAt = combined.indexOf(OPEN)
            if (markerAt >= 0) {
                pending = ""
                suppressed = true
                return combined.substring(0, markerAt)
            }
            var hold = 0
            for (size in 1 until OPEN.length) {
                if (combined.endsWith(OPEN.substring(0, size)))
                    hold = size
            }
            return if (hold > 0) {
                pending = combined.takeLast(hold)
                combined.dropLast(hold)
            } else {
                pending = ""
                combined
            }
        }

        /** 回复结束或停止时清空本轮状态；不朗读不完整的协议前缀。 */
        @Synchronized
        fun reset() {
            pending = ""
            suppressed = false
        }

        @Synchronized
        fun finish() {
            reset()
        }
    }


    /**
     * 流式气泡只展示决策卡之前的正文。模型可能把协议标记拆成多个
     * chunk；未凑齐 OPEN 的后缀也暂存隐藏，避免把半截标记/JSON闪到屏幕。
     */
    fun visibleStreamingBody(text: String): String {
        val markerAt = text.indexOf(OPEN)
        if (markerAt >= 0) return text.substring(0, markerAt)
        var hold = 0
        for (size in 1 until OPEN.length) {
            if (text.endsWith(OPEN.substring(0, size))) hold = size
        }
        return if (hold > 0) text.dropLast(hold) else text
    }

    fun parse(text: String): Parsed? {
        val start = text.lastIndexOf(OPEN)
        if (start < 0) return null
        val end = text.indexOf(CLOSE, start + OPEN.length)
        if (end < 0) return null
        val json = text.substring(start + OPEN.length, end).trim()
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val arr = obj.optJSONArray("options") ?: return null
        if (arr.length() !in 2..4) return null
        val options = (0 until arr.length()).map { i ->
            val item = arr.optJSONObject(i) ?: return null
            val label = item.optString("label").trim()
            val effect = item.optString("effect").trim()
            val choice = item.optString("choice").trim()
            if (label.isBlank() || effect.isBlank() || choice.isBlank()) return null
            Option(label.take(40), effect.take(120), choice.take(500))
        }
        if (options.map { it.label }.distinct().size != options.size) return null
        val card = Card(
            title = obj.optString("title").trim().ifBlank { "请选择下一步" }.take(80),
            context = obj.optString("context").trim().take(240),
            options = options
        )
        val body = (text.substring(0, start) + text.substring(end + CLOSE.length)).trim()
        return Parsed(body, card)
    }

    /** 点选后发回明确的承接指令，携带原始 choice，不再二次询问。 */
    fun continuation(option: Option): String =
        "我选择「${option.label}」。请直接按此选择继续执行：${option.choice}。不要重复确认；完成后汇报结果。"
}
