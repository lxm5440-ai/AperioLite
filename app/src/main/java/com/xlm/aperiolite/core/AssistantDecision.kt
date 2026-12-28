package com.xlm.aperiolite.core

import org.json.JSONObject

/** 结构化用户决策卡协议；不匹配/不完整时按普通文本显示，绝不丢正文。 */
object AssistantDecision {
    const val OPEN = "[[AP_DECISION]]"
    const val CLOSE = "[[/AP_DECISION]]"

    data class Option(val label: String, val effect: String, val choice: String)
    data class Card(val title: String, val context: String, val options: List<Option>)
    data class Parsed(val body: String, val card: Card)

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
