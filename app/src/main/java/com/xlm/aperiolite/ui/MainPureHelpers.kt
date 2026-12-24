package com.xlm.aperiolite.ui

import com.xlm.aperiolite.core.AnthropicNative
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.CapabilityItem
import com.xlm.aperiolite.core.GeminiNative
import com.xlm.aperiolite.core.TaskRecord
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.chatCompletionsUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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

// ---- 2026-12-23 v0.53.182 攒批再外抽 8 个纯函数（共 80 行）----
// traceClean/guessMime/cleanTitle/isCallScreenQuestion/
// chatTimeText/safeFileName/modelRequest/
// accountCapabilityNotes：只吃参数（accountCapabilityNotes
// 的 Store 也是参数传入），不捕获 Activity/AppState 状态，
// 同包 internal，MainActivity 调用处不改名。目的是让
// MainActivity 回到 TechPoint12Test 的 19700 行上限内，
// 不改上限、不删空行凑数。

internal fun traceClean(what: String): String = what
    .replace(cachedRegexMainActivity1, " ")
    .replace(cachedRegexMainActivity2, "Bearer ***")
    .replace(cachedRegexMainActivity3, "sk-***")
    .replace(cachedRegexMainActivity4, "AQ.***")
    .replace(cachedRegexMainActivity5,
        "$1=***")
    .trim().take(240)

// 个别文件管理器只报 octet-stream：按扩展名补 MIME，
// 图片才不会被当二进制文件挡住
internal fun guessMime(name: String, mime: String?): String {
    if (!mime.isNullOrBlank() &&
        mime != "application/octet-stream") return mime
    val ext = name.substringAfterLast('.', "").lowercase()
    return android.webkit.MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(ext)
        ?: mime ?: "application/octet-stream"
}

internal fun cleanTitle(text: String): String =
    text.replace(cachedRegexMainActivity6, " ").trim().take(18).ifEmpty { "工作页" }

internal fun isCallScreenQuestion(text: String): Boolean {
    val s = text.replace(cachedRegexMainActivity7, "")
    // 明确指令不抢看屏：亮度/电量/找文件/读这段文字
    // 是办事不是问当前画面（打开屏幕亮度调到50、
    // 屏幕太暗了调亮、帮我看看电量、帮我找文件报告、
    // 读一下这段文字曾全被截屏问屏抢走）
    if (listOf("亮度", "太暗", "太亮", "调亮", "调暗",
            "音量", "电量", "手电筒", "手电").any { it in s })
        return false
    if (("帮我找" in s || "找一下" in s) &&
        listOf("文件", "报告", "照片", "视频", "应用",
            "软件", "文档").any { it in s }) return false
    if (listOf("读一下", "念一下", "朗读").any { it in s } &&
        listOf("这段", "文字", "文章", "这句", "消息")
            .any { it in s } &&
        listOf("屏幕", "页面", "这页").none { it in s })
        return false
    if (listOf("帮我看看", "看看", "看一下").any {
            s.startsWith(it) } &&
        listOf("电量", "天气", "新闻", "时间", "通知",
            "文件", "几点").any { it in s }) return false
    if (listOf("打开", "关闭", "关掉", "删除", "发送",
            "播放", "暂停", "搜索", "生成", "保存", "上滑",
            "下滑", "下一首", "上一首").any {
            s.startsWith(it) } &&
        listOf("这页", "页面上", "屏幕上", "按钮在哪",
            "点哪个").none { it in s }) return false
    // 明确指当前画面的说法才截屏：「这个模型怎么样」这类闲聊
    // 带「这个」不该误截（慢、还白白把屏幕发给模型）
    val strong = listOf(
        "这页", "页面", "屏幕", "按钮", "在哪", "哪里", "怎么点",
        "点哪个", "选哪个", "选哪", "这是什么", "这是啥",
        "写着", "写了什么", "显示什么", "读一下", "念一下",
        "帮我看看", "帮我找", "找不到", "看一下这个",
        "看看这个", "这个页面", "当前页面", "现在这个页面",
        "上面那个", "下面那个", "左边那个", "右边那个",
        "下一步点", "下一步怎么", "怎么操作", "卡住了",
        "什么意思", "这个呢", "这里呢")
    if (strong.any { it in s }) return true
    // 弱提示要带疑问/指向才算：这个/这里 + 呢/吗/怎么/哪
    val weak = listOf("这个", "这里", "上面", "下面", "左边", "右边")
    val asking = listOf("呢", "吗", "怎么", "哪", "什么", "帮我")
    return weak.any { it in s } && asking.any { it in s }
}

internal fun chatTimeText(ts: Long): String {
    if (ts <= 0L) return ""
    val now = java.util.Calendar.getInstance()
    val cal = java.util.Calendar.getInstance()
        .apply { timeInMillis = ts }
    val sameDay =
        now.get(java.util.Calendar.YEAR) ==
            cal.get(java.util.Calendar.YEAR) &&
        now.get(java.util.Calendar.DAY_OF_YEAR) ==
            cal.get(java.util.Calendar.DAY_OF_YEAR)
    return java.text.SimpleDateFormat(
        if (sameDay) "HH:mm" else "M月d日 HH:mm",
        java.util.Locale.CHINA).format(java.util.Date(ts))
}

internal fun safeFileName(raw: String): String =
    raw.replace(cachedRegexMainActivity8, "-")
        .trim('-').take(40).ifBlank { "对话" }

// 聊天和测试同一请求通路：地址归一、鉴权头一致。
internal fun modelRequest(base: String, key: String, body: JSONObject): Request =
    // Gemini AQ. Auth Key / 原生地址走 generateContent +
    // x-goog-api-key，绝不带 Bearer；Anthropic 官方地址/
    // sk-ant- 密钥+Claude 模型走 /v1/messages + x-api-key，
    // 同样不带 Bearer；其他供应商保持 OpenAI 兼容
    if (GeminiNative.isNative(base, key, body.optString("model"))) {
        GeminiNative.request(base, key, body)
    } else if (AnthropicNative.isNative(
            base, key, body.optString("model"))) {
        AnthropicNative.request(base, key, body)
    } else {
        Request.Builder()
            .url(chatCompletionsUrl(base))
            .header("Authorization", "Bearer " + key.trim())
            .post(body.toString()
                .toRequestBody("application/json".toMediaType()))
            .build()
    }

internal fun accountCapabilityNotes(store: Store): List<CapabilityItem> =
    listOf("github" to "账号·GitHub").map { (type, label) ->
        val ok = store.accountConfigured(type)
        CapabilityItem(label, ok,
            if (ok) "已保存登录信息" else "未登录，设置→账号里填")
    }
