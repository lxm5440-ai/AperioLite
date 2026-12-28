package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.data.LogRedact

/**
 * AP1 功能打包进 AP2（本地补齐批）：Skill / 世界书式知识条目 /
 * 目标模式 / 计划模式 / 编程套装 / 上下文限层 / MCP 客户端 /
 * 子代理 / 问另一个模型 / 模型侧记忆 / 对话管理 / 变更审阅 /
 * 通用 HTTP / 搜索源扩展 / 学术检索 / Office 读取。
 *
 * 全部真代码、真落盘、真回读核实；不做空架子。
 * 已定不回来的（闹钟/天气/口腔/Tailscale/角色卡本体）不在这里复活：
 * 世界书只保留「关键词→知识条目注入」这一实用部分，不做角色扮演。
 */
internal class Ap1Tool(
    override val name: String, override val nameEn: String,
    override val description: String, private val keys: List<String>,
    override val risk: Risk = Risk.CONFIRM,
    private val contentBody: Boolean = false,
    private val action: (Context, String) -> ToolResult
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"完整指令原文，带清对象和参数，如「设定目标 把AP2唤醒修好」「添加知识条目 关键词：内容」；不要只填英文动作词"}},"required":["text"]}"""

    override fun match(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 20000) return false
        val head = s.removePrefix("请帮我").removePrefix("帮我")
            .removePrefix("麻烦你").removePrefix("请").trim()
        if (listOf("不要", "别", "不用", "无需", "禁止", "不许", "不想")
                .any { head.startsWith(it) }) return false
        if (!contentBody &&
            com.xlm.aperiolite.core.DirectRouter.isNegated(s)) return false
        // 概念问不直达：「怎么删除知识条目」是问方法不是下令
        // （与 SimpleTool 同一道防护，2026-12-17 审计补齐）。
        if (listOf("怎么", "如何", "教程", "什么意思", "有什么用")
                .any { it in s }) return false
        return keys.any { it in s }
    }

    // describe 会进确认卡/日志/进度，原文可能带密钥令牌
    // （添加MCP token …/http请求带key），先脱敏再回显
    override fun describe(text: String) = "执行「$name」：" +
        LogRedact.redact(text).take(160) +
        if (text.length > 160) "…" else ""

    override fun run(ctx: Context, text: String) = action(ctx, text)
}

internal fun ap1Pack(
    id: String, name: String, tools: List<Tool>, description: String
): Pair<PluginManifest, Plugin> =
    PluginManifest(id, name, "1.0.0", 1, 1, description = description) to
        object : Plugin {
            override val name = name
            override fun tools() = tools
        }

/**
 * 保存截断统一声明（审计 2026-12-21）：存的时候被 take(N)
 * 截掉的，回执必须明说只存了前 N 字、原文共多少字，
 * 不许静默丢后半截还报保存成功。没截断返回空串。
 */
internal fun truncSaveNote(original: String, limit: Int,
                           what: String = "内容"): String =
    if (original.length <= limit) ""
    else "（注意：" + what + "共 " + original.length +
        " 字，只保存了前 " + limit + " 字，后面 " +
        (original.length - limit) + " 字没存）"
