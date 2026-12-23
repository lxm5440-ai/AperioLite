package com.xlm.aperiolite.data

import com.xlm.aperiolite.core.AppLog
import org.json.JSONArray
import org.json.JSONObject

// 从 Store.kt 拆出（AP 技术点2 本地攒批）：不碰 SharedPreferences/
// 锁/缓存的纯编解码——模型名推断、对话页/历史/工作页 JSON 解析、
// 任务日志行、备份字符串封顶。坏数据留底仍走 Store.stashBadRaw，
// 以 onBadRaw 回调传入，行为不变；解析失败另记 AppLog.swallowed
// 留痕（以前只留底不记日志）。同包 internal，调用处不改名。

internal fun inferProfileName(base: String): String = when {
    HostGuard.isZhipu(base) -> "智谱"
    HostGuard.isArk(base) -> "豆包"
    HostGuard.isSiliconFlow(base) -> "硅基流动"
    HostGuard.hostMatches(base, "api.deepseek.com") -> "DeepSeek"
    HostGuard.isAnthropic(base) -> "Anthropic Claude"
    HostGuard.isScaleDown(base) -> "ScaleDown"
    HostGuard.isAmd(base) -> "AMD"
    else -> "我的模型"
}


internal fun chatPageToJson(pg: ChatPage): JSONObject =
    JSONObject().put("id", pg.id).put("title", pg.title.take(100))
        .put("updated", pg.updatedAt).put("renamed", pg.renamed)
        .put("msgs", msgsToJson(
            cleanMsgs(pg.msgs).takeLast(MAX_CHAT_PAGE_MSGS)))

internal fun chatPagesToJson(list: List<ChatPage>): JSONArray {
    val a = JSONArray()
    list.forEach { a.put(chatPageToJson(it)) }
    return a
}

internal fun parseChatPageObj(o: JSONObject): ChatPage? {
    val id = o.optLong("id")
    if (id == 0L) return null
    val arr = o.optJSONArray("msgs") ?: JSONArray()
    val ms = mutableListOf<Msg>()
    for (j in 0 until arr.length()) {
        val m = arr.optJSONObject(j) ?: continue
        msgFromJson(m)?.let { ms += it }
    }
    return ChatPage(
        id,
        (o.opt("title") as? String)?.trim()?.take(100) ?: "",
        o.optLong("updated"),
        cleanMsgs(ms).takeLast(MAX_CHAT_PAGE_MSGS),
        o.optBoolean("renamed", false)
    )
}

/** 旧版整串 chat_pages 解析（迁移/备份兼容用）。 */
internal fun parseChatPages(raw: String,
    onBadRaw: (String, String) -> Unit): List<ChatPage> = try {
    val a = JSONArray(raw)
    val out = mutableListOf<ChatPage>()
    for (i in 0 until a.length()) {
        val o = a.optJSONObject(i) ?: continue
        parseChatPageObj(o)?.let { out += it }
    }
    out.distinctBy { it.id }
        .sortedByDescending { it.updatedAt }.take(MAX_CHAT_PAGES)
} catch (apErr: Exception) { AppLog.swallowed("StoreCodecs", apErr);
    onBadRaw("chat_pages", raw)
    emptyList()
}

internal fun parseHistory(raw: String,
    onBadRaw: (String, String) -> Unit): List<Msg> = try {
    val a = JSONArray(raw)
    val out = mutableListOf<Msg>()
    // 一条坏了只跳过一条，不让整段历史陪葬（下次保存还会把空列表写回去永久丢）
    for (i in 0 until a.length()) {
        val o = a.optJSONObject(i) ?: continue
        msgFromJson(o)?.let { out += it }
    }
    cleanMsgs(out)
} catch (apErr: Exception) { AppLog.swallowed("StoreCodecs", apErr);
    onBadRaw("history", raw)
    emptyList()
}

internal fun parseWorkPages(raw: String,
    onBadRaw: (String, String) -> Unit): List<WorkPage> = try {
    val a = JSONArray(raw)
    val out = mutableListOf<WorkPage>()
    for (i in 0 until a.length()) {
        val o = a.optJSONObject(i) ?: continue
        val ctxArr = o.optJSONArray("context") ?: JSONArray()
        val ctx = mutableListOf<Msg>()
        for (j in 0 until ctxArr.length()) {
            val m = ctxArr.optJSONObject(j) ?: continue
            msgFromJson(m)?.let { ctx += it }
        }
        val (createdText, createdMs) =
            workCreatedPair(o.opt("created"), o.optLong("createdMs"))
        out += WorkPage(
            o.optLong("id"),
            (o.opt("title") as? String)?.trim()?.take(100)?.ifEmpty { "工作页" }
                ?: "工作页",
            createdText,
            cleanMsgs(ctx).takeLast(MAX_WORK_CONTEXT),
            createdMs
        )
    }
    out.distinctBy { it.id }.take(MAX_WORK_PAGES)
} catch (apErr: Exception) { AppLog.swallowed("StoreCodecs", apErr);
    onBadRaw("work_pages", raw)
    emptyList()
}

internal fun taskLogLines(entries: List<String>): String =
    entries.joinToString("") {
        JSONObject().put("t", it).toString() + "\n"
    }

/** 把 JSON 对象里的字符串值封顶+脱敏，防一条超长记录撑爆
 *  存储和备份，学习记录里的密钥形状也不落盘原文。 */
internal fun capJsonStrings(o: JSONObject, maxChars: Int): JSONObject {
    val out = JSONObject()
    val keys = o.keys()
    while (keys.hasNext()) {
        val k = keys.next()
        val v = o.opt(k)
        out.put(k, if (v is String)
            LogRedact.redact(v).take(maxChars) else v)
    }
    return out
}
