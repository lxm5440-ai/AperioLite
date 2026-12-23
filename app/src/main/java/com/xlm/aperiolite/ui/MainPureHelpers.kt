package com.xlm.aperiolite.ui

import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.TaskRecord
import org.json.JSONArray
import org.json.JSONObject

// 从 MainActivity.kt 拆出（AP 技术点2 本地攒批）：不捕获 Activity/
// AppState/Store 的纯逻辑三块——长回复切段缓存、接口错误文案、
// 任务学习记录 JSON 编解码。同包 internal，调用处不改名、
// 表达式原文未动。AppState/settings/dialog/streamChat 与
// Compose 槽位和生命周期强耦合，不硬拆（见评估文档）。

// 长回复分段渲染：整段一个 Text 时每来一片都要把全文重新排版，
// 回复越长越卡。按换行切成约 360 字一段（边界只由前文决定，
// 追加时已完成段落文字不变，Compose 直接跳过不重排），
// 只有最后一段跟着流式更新。换行保留在段尾，版式和整段一致。
/**
 * 长回复增量切段缓存：以前每来一片流式片段就把全文重新切段，
 * 每段都新分配字符串，回复越长越卡（O(n²)）。现在新文本是旧
 * 文本的续写时，已完成段落原样复用（同一字符串实例，Compose
 * 直接跳过重排），只从最后一段开头重切尾巴。
 */
internal class ReplyChunkCache {
    private var lastText: String = ""
    private var lastChunks: List<String> = emptyList()
    fun chunksFor(text: String): List<String> {
        if (text == lastText && lastChunks.isNotEmpty()) return lastChunks
        val out: List<String> = if (lastChunks.size > 1 &&
            text.length > lastText.length &&
            text.startsWith(lastText)) {
            val done = lastChunks.dropLast(1)
            val tailStart = done.sumOf { it.length }
            done + replyChunksStatic(text.substring(tailStart))
        } else replyChunksStatic(text)
        lastText = text; lastChunks = out
        return out
    }
}

/** 接口错误：中文原因 + 服务商原始简短原因（400 等），不倒整段原文。 */
internal fun httpErrorText(code: Int, detail: String? = null): String {
    val base = "失败（" + code + "）：" + when {
        code == 400 -> "模型或请求不对"
        code == 401 || code == 403 -> "密钥不对或没权限"
        code == 404 -> "地址或模型不对"
        code == 408 -> "超时"
        code == 429 -> "额度用完或太频繁"
        code >= 500 -> "服务暂时出问题"
        else -> "请求失败"
    }
    // 401/403 也要带服务商原因：Gemini AQ. 密钥的
    // ACCESS_TOKEN_TYPE_UNSUPPORTED 等关键信息就在 detail 里，
    // 以前被吞掉只剩「密钥不对」，用户无从判断是密钥还是节点
    if (code !in listOf(400, 401, 403, 404, 422, 429) ||
        detail.isNullOrBlank()) return base
    val msg = try {
        val o = JSONObject(detail)
        o.optJSONObject("error")?.optString("message")?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: o.optString("message").trim().takeUnless { it.isEmpty() }
            ?: o.optString("detail").trim().takeUnless { it.isEmpty() }
    } catch (apErr: Exception) { AppLog.swallowed("MainActivity", apErr); null }
        ?: detail.replace(cachedRegexMainActivity2, "Bearer ***")
            .replace(cachedRegexMainActivity3, "sk-***")
            .replace(cachedRegexMainActivity4, "AQ.***")
            .trim().take(160)
    // JSON 里取出的原因同样脱敏：只在非 JSON 兜底路打码会漏
    // 「bad model sk-…」这类服务商原文里的密钥形状
    val clean = msg.replace(cachedRegexMainActivity2, "Bearer ***")
        .replace(cachedRegexMainActivity3, "sk-***")
        .replace(cachedRegexMainActivity4, "AQ.***")
        .replace(cachedRegexMainActivity6, " ").trim().take(160)
    val hint = when {
        "ACCESS_TOKEN_TYPE_UNSUPPORTED" in detail ->
            "（Google 没认这把 AQ. 密钥：去 AI Studio 新建项目再领一把新密钥试，旧的别反复填）"
        "API_KEY_INVALID" in detail || "API key not valid" in detail ->
            "（密钥本身无效：重新复制完整密钥，别带空格引号）"
        "location" in detail.lowercase() &&
            "support" in detail.lowercase() ->
            "（节点地区不支持：Clash 换新加坡/日本/美国真节点，谷歌位置别是中国）"
        else -> ""
    }
    return (if (clean.isEmpty() || clean in base) base
        else base + "：" + clean) + hint
}

internal fun learningJson(records: List<TaskRecord>): String {
    val a = JSONArray()
    records.forEach {
        a.put(JSONObject().put("tool", it.toolName).put("intent", it.intent)
            .put("ok", it.ok).put("detail", it.detail).put("at", it.at)
            .put("app", it.appPackage).put("domain", it.domain)
            .put("verified", it.verified)
            .put("confidence", it.confidence)
            .put("misuse", it.misuseCount)
            .put("enabled", it.enabled)
            .put("lastVerifiedAt", it.lastVerifiedAt))
    }
    return a.toString()
}

internal fun parseLearning(json: String): List<TaskRecord> = try {
    val a = JSONArray(json)
    List(a.length()) {
        val o = a.getJSONObject(it)
        TaskRecord(o.optString("tool"), o.optString("intent"),
            o.optBoolean("ok"), o.optString("detail"), o.optLong("at"),
            appPackage = o.optString("app"),
            domain = o.optString("domain"),
            verified = o.optBoolean("verified"),
            confidence = o.optInt("confidence"),
            misuseCount = o.optInt("misuse"),
            enabled = o.optBoolean("enabled", true),
            lastVerifiedAt = o.optLong("lastVerifiedAt"))
    }
} catch (apErr: Exception) { AppLog.swallowed("MainPureHelpers", apErr); emptyList() }
