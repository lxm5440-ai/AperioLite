package com.xlm.aperiolite.data

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

/**
 * 消息变体（同一条回复的多个版本）：AP 的「重新生成/重写」
 * （MainActivity 长按菜单）不再删旧版，新版追加进来，
 * 气泡上 ‹ 2/3 › 切换，失败时旧版原样保留不追加。
 *
 * 不变量：Msg.text/at/trace 永远等于当前选中版
 * （variants[variantIndex]），所以上下文组装（historyForModel）、
 * 搜索、导出、复制看到的都是当前版，不用各处改。存盘走
 * Data.kt 的 cleanMsgs/msgsToJson（var/vi 字段），封顶复用
 * 那边的 capText/MAX_MSG_CHARS/MAX_TRACE_CHARS，不另定一套。
 * variants 为空 = 老数据/单版，行为与以前完全一致。
 */
@Immutable
data class MsgVariant(val text: String, val at: Long = 0L,
    val trace: String = "")

/** 一条消息最多留几个版本，超了丢最旧的非当前版。 */
const val MAX_MSG_VARIANTS = 10

/** 清洗变体列表：空文本丢、单版封顶、条数封顶。 */
internal fun sanitizeVariants(list: List<MsgVariant>): List<MsgVariant> =
    list.filter { it.text.isNotBlank() }
        .takeLast(MAX_MSG_VARIANTS)
        .map { it.copy(text = capText(it.text, MAX_MSG_CHARS),
            at = it.at.coerceAtLeast(0L),
            trace = it.trace.take(MAX_TRACE_CHARS)) }

/** 当前版序号（夹在合法范围）；无变体返回 0。 */
fun Msg.currentVariantIndex(): Int =
    if (variants.isEmpty()) 0
    else variantIndex.coerceIn(0, variants.size - 1)

/** 版本总数（无变体按 1 算，界面不显示切换条）。 */
fun Msg.variantCount(): Int = maxOf(1, variants.size)

/**
 * 追加一个新版并切到它。老消息（无变体）先把当前正文
 * 收成第一版，旧版不丢。超上限丢最旧版。
 */
fun Msg.withVariantAppended(newText: String, at: Long = 0L,
    trace: String = ""): Msg {
    if (newText.isBlank()) return this
    // 老消息先把当前正文收成第一版；正文空白（不该发生）就不收，
    // 免得 sanitize 把它丢掉后序号错位。封顶/丢最旧全交给
    // sanitizeVariants 一处，不在这里再截一遍。
    val base = when {
        variants.isNotEmpty() -> variants
        text.isNotBlank() -> listOf(MsgVariant(text, this.at, this.trace))
        else -> emptyList()
    }
    val clean = sanitizeVariants(base + MsgVariant(newText, at, trace))
    val idx = clean.size - 1
    val cur = clean[idx]
    return copy(text = cur.text, at = cur.at, trace = cur.trace,
        variants = clean, variantIndex = idx)
}

/** 切到第 index 版（越界夹住）；无变体原样返回。 */
fun Msg.switchVariant(index: Int): Msg {
    if (variants.size <= 1) return this
    val clean = sanitizeVariants(variants)
    if (clean.size <= 1) return copy(variants = clean,
        variantIndex = 0)
    val idx = index.coerceIn(0, clean.size - 1)
    val cur = clean[idx]
    return copy(text = cur.text, at = cur.at, trace = cur.trace,
        variants = clean, variantIndex = idx)
}

/** 上一版/下一版（delta ±1，到头停住不绕圈）。 */
fun Msg.stepVariant(delta: Int): Msg =
    switchVariant(currentVariantIndex() + delta)

/**
 * 编辑当前版正文时同步变体里那一版，切换回来不串。
 * 无变体只改正文。空白编辑不收（与 sanitize 丢空版一致，
 * 免得切走再切回那一版凭空消失、序号错位）；超长按存盘
 * 同一封顶截，正文与变体里那版永远一字不差。
 * 注：AP 目前没有编辑消息的界面入口，本函数只有单测在用，
 * 是给以后编辑入口预留的同步点，别当已接通。
 */
fun Msg.withEditedText(newText: String): Msg {
    if (newText.isBlank()) return this
    val capped = capText(newText, MAX_MSG_CHARS)
    if (variants.isEmpty()) return copy(text = capped)
    val clean = sanitizeVariants(variants).toMutableList()
    if (clean.isEmpty()) return copy(text = capped,
        variants = emptyList(), variantIndex = 0)
    val idx = variantIndex.coerceIn(0, clean.size - 1)
    clean[idx] = clean[idx].copy(text = capped)
    return copy(text = capped, variants = clean, variantIndex = idx)
}

/** 变体序列化（存盘/备份共用）；无变体返回 null 不占体积。 */
internal fun variantsToJson(m: Msg): JSONArray? {
    val clean = sanitizeVariants(m.variants)
    if (clean.size <= 1) return null
    val a = JSONArray()
    clean.forEach { v ->
        val o = JSONObject().put("t", v.text)
        if (v.at > 0L) o.put("at", v.at)
        if (v.trace.isNotBlank()) o.put("tr", v.trace)
        a.put(o)
    }
    return a
}

/**
 * 从存盘 JSON 还原变体：坏项逐个跳过；老数据没有 var
 * 字段返回空（单版迁移零改动）。返回（变体, 当前序号）。
 */
internal fun variantsFromJson(o: JSONObject):
    Pair<List<MsgVariant>, Int> {
    val arr = o.optJSONArray("var") ?: return emptyList<MsgVariant>() to 0
    val out = mutableListOf<MsgVariant>()
    for (i in 0 until arr.length()) {
        val v = arr.optJSONObject(i) ?: continue
        val t = v.opt("t") as? String ?: continue
        if (t.isBlank()) continue
        out += MsgVariant(t,
            at = v.optLong("at", 0L).coerceAtLeast(0L),
            trace = (v.opt("tr") as? String)
                ?.take(MAX_TRACE_CHARS) ?: "")
    }
    val clean = sanitizeVariants(out)
    if (clean.size <= 1) return emptyList<MsgVariant>() to 0
    val idx = o.optInt("vi", clean.size - 1)
        .coerceIn(0, clean.size - 1)
    return clean to idx
}

/**
 * 还原后对齐不变量：正文以选中版为准（存盘正文若被
 * 外部改过，以变体为准，不两边打架）。
 */
internal fun Msg.alignVariant(): Msg {
    if (variants.size <= 1)
        return if (variants.isEmpty()) this
        else copy(variants = emptyList(), variantIndex = 0)
    return switchVariant(variantIndex)
}
