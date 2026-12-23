package com.xlm.aperiolite.data

import org.json.JSONArray
import org.json.JSONObject

internal val VALID_ROLES = setOf("user", "assistant", "system")
private const val MAX_HISTORY_MSGS = 1000
internal const val MAX_MSG_CHARS = 20_000
private const val MAX_HISTORY_CHARS = 900_000
internal const val MAX_WORK_PAGES = 20
internal const val MAX_CHAT_PAGES = 50
// 全部对话页总字数预算：以前 50 页 × 单页 90 万字理论 4500 万字
// 全塞一个 SP 字符串，每次存盘整串序列化、启动整串解析
internal const val MAX_CHAT_TOTAL_CHARS = 6_000_000
// 单页封顶：当前页 history 仍按旧上限存，切走再切回只保留最近这些条
internal const val MAX_CHAT_PAGE_MSGS = 500
internal const val MAX_WORK_CONTEXT = 60

/** 不切碎表情等双字字符地取头。 */
private fun safeTake(text: String, count: Int): String {
    if (count <= 0) return ""
    if (text.length <= count) return text
    var end = count
    if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
    return text.substring(0, end)
}

/** 不切碎表情等双字字符地取尾。 */
private fun safeTakeLast(text: String, count: Int): String {
    if (count <= 0) return ""
    if (text.length <= count) return text
    var start = text.length - count
    if (start < text.length && Character.isLowSurrogate(text[start])) start++
    return text.substring(start)
}

/** 超长文本截头尾并明说截过，总长不超过 maxChars（含截断说明）。 */
internal fun capText(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    val marker = "\n…（中间太长已截断）…\n"
    if (maxChars <= marker.length) return safeTake(text, maxChars)
    val budget = maxChars - marker.length
    val head = budget / 2
    return safeTake(text, head) + marker + safeTakeLast(text, budget - head)
}

/** 清洗消息列表：角色合法、非空、单条封顶、条数和总字数封顶，保留最近的连续一段。 */
internal fun cleanMsgs(list: List<Msg>): List<Msg> {
    val cleaned = list
        .filter { it.role in VALID_ROLES && it.text.isNotBlank() }
        .takeLast(MAX_HISTORY_MSGS)
        .map { it.copy(text = capText(it.text, MAX_MSG_CHARS),
                at = it.at.coerceAtLeast(0L),
                trace = it.trace.take(MAX_TRACE_CHARS),
                attachments = sanitizeAttachments(it.attachments),
                variants = sanitizeVariants(it.variants),
                variantIndex = it.currentVariantIndex()) }
        .map { it.alignVariant() }
    // 过程记录也占存盘体积，一并计入封顶，免得 500 条×6000 字撑爆存储
    var total = cleaned.sumOf { it.text.length + it.trace.length +
        it.variants.sumOf { v -> v.text.length + v.trace.length } +
        it.attachments.sumOf { a -> a.name.length + a.ref.length + 40 } }
    var start = 0
    while (start < cleaned.size - 1 && total > MAX_HISTORY_CHARS) {
        total -= cleaned[start].text.length + cleaned[start].trace.length +
            cleaned[start].variants.sumOf { v -> v.text.length + v.trace.length } +
            cleaned[start].attachments.sumOf {
                a -> a.name.length + a.ref.length + 40 }
        start++
    }
    return cleaned.drop(start)
}

internal fun msgsToJson(list: List<Msg>): JSONArray {
    val a = JSONArray()
    list.forEach {
        val o = JSONObject().put("r", it.role).put("t", it.text)
        if (it.at > 0L) o.put("at", it.at)
        if (it.trace.isNotBlank()) o.put("tr", it.trace.take(MAX_TRACE_CHARS))
        val atts = sanitizeAttachments(it.attachments)
        if (atts.isNotEmpty()) {
            val arr = JSONArray()
            atts.forEach { att ->
                arr.put(JSONObject()
                    .put("id", att.id).put("n", att.name)
                    .put("m", att.mime).put("s", att.sizeBytes)
                    .put("src", att.source).put("ref", att.ref)
                    .put("k", att.kind))
            }
            o.put("att", arr)
        }
        variantsToJson(it)?.let { arr ->
            o.put("var", arr).put("vi", it.currentVariantIndex())
        }
        a.put(o)
    }
    return a
}

/**
 * 从存盘 JSON 还原附件记录：att 数组坏项逐个跳过不整条陪葬；
 * 没有 att 的旧记录从正文标记迁移（大小未知记 0 不编数）。
 */
internal fun attachmentsFromJson(o: JSONObject,
                                 text: String): List<MsgAttachment> {
    val arr = o.optJSONArray("att")
    if (arr != null) {
        val out = mutableListOf<MsgAttachment>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val name = a.opt("n") as? String ?: continue
            out += MsgAttachment(
                id = (a.opt("id") as? String).orEmpty(),
                name = name,
                mime = (a.opt("m") as? String).orEmpty(),
                sizeBytes = a.optLong("s", 0L).coerceAtLeast(0L),
                source = (a.opt("src") as? String).orEmpty(),
                ref = (a.opt("ref") as? String).orEmpty(),
                kind = (a.opt("k") as? String).orEmpty())
        }
        val clean = sanitizeAttachments(out)
        if (clean.isNotEmpty()) return clean
    }
    return legacyAttachmentsFromText(text)
}

/** 从存盘 JSON 还原一条消息（含回复时间/过程/附件）；角色或正文坏了返回 null。 */
internal fun msgFromJson(o: JSONObject): Msg? {
    val role = o.opt("r") as? String ?: return null
    val text = o.opt("t") as? String ?: return null
    if (role !in VALID_ROLES || text.isBlank()) return null
    val (vars, vi) = variantsFromJson(o)
    return Msg(role, text,
        at = o.optLong("at", 0L).coerceAtLeast(0L),
        trace = (o.opt("tr") as? String)?.take(MAX_TRACE_CHARS) ?: "",
        attachments = attachmentsFromJson(o, text),
        variants = vars, variantIndex = vi).alignVariant()
}
