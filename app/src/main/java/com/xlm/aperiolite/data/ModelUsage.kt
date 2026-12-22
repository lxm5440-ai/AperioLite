package com.xlm.aperiolite.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 模型用量与费用展示（自研最小版，2026-12-22 攒批）：
 * 以前只有上下文估算（ContextBudget）和生图/视频本机次数，
 * 没有按供应商记真实词元用量。这里只记接口响应里真回的
 * usage（OpenAI 兼容 / Gemini usageMetadata / Anthropic
 * usage 三种形状），接口没回就不记、不拿字数估算冒充真实
 * 用量。费用只在免费档或单价已核实（[ModelUsage.priceOf]）
 * 时给结论；单价没核实明说未知，不编价格。
 */

/** 一次请求接口回的词元用量；total 至少为输入+输出。 */
data class TokenUsage(
    val promptTokens: Long, val completionTokens: Long,
    val totalTokens: Long
) {
    val isEmpty: Boolean get() = totalTokens <= 0L
}

/** 一家供应商在本机累计的用量（只记主聊天/工作区通路）。 */
data class ProviderUsage(
    val provider: String, val baseUrl: String, val model: String,
    val requests: Long, val promptTokens: Long,
    val completionTokens: Long, val totalTokens: Long,
    val lastAt: Long
)

/** 已核实单价（元/百万词元）；没核实不进表，费用显示未知。 */
data class ModelPrice(
    val promptPerMillionYuan: Double,
    val completionPerMillionYuan: Double
)

object ModelUsage {

    private fun num(o: JSONObject, vararg keys: String): Long {
        for (k in keys) {
            if (o.has(k) && !o.isNull(k)) {
                val v = o.optLong(k, 0L)
                if (v > 0L) return v
            }
        }
        return 0L
    }

    private fun normalized(prompt: Long, completion: Long,
                           total: Long): TokenUsage? {
        val p = prompt.coerceAtLeast(0L)
        val c = completion.coerceAtLeast(0L)
        val t = maxOf(total.coerceAtLeast(0L), p + c)
        return if (t <= 0L) null else TokenUsage(p, c, t)
    }

    /**
     * 从一整段响应 JSON 或一个流式片里读 usage；没有/全零
     * 返回 null。三种形状：
     * - OpenAI 兼容：usage{prompt_tokens, completion_tokens,
     *   total_tokens}（也认 input_tokens/output_tokens）
     * - Anthropic：usage{input_tokens, output_tokens}，流式
     *   message_start 的在 message.usage 里；缓存读写词元
     *   算进输入，不低估
     * - Gemini：usageMetadata{promptTokenCount,
     *   candidatesTokenCount, thoughtsTokenCount,
     *   totalTokenCount}，思考词元算进输出
     */
    fun parse(json: JSONObject?): TokenUsage? {
        if (json == null) return null
        val meta = json.optJSONObject("usageMetadata")
        if (meta != null) {
            return normalized(
                num(meta, "promptTokenCount"),
                num(meta, "candidatesTokenCount") +
                    num(meta, "thoughtsTokenCount"),
                num(meta, "totalTokenCount"))
        }
        val usage = json.optJSONObject("usage")
            ?: json.optJSONObject("message")
                ?.optJSONObject("usage")
            ?: return null
        val prompt = num(usage, "prompt_tokens", "input_tokens") +
            num(usage, "cache_creation_input_tokens") +
            num(usage, "cache_read_input_tokens")
        val completion =
            num(usage, "completion_tokens", "output_tokens")
        return normalized(prompt, completion,
            num(usage, "total_tokens"))
    }

    /**
     * 流式多片合并：各家都是累计值（Gemini 每片带累计
     * usageMetadata、Anthropic 输入在 message_start/输出在
     * message_delta 分开给、OpenAI 兼容只在最后一片给），
     * 所以逐项取最大，不逐片相加防重复计数。
     */
    fun mergeStream(prev: TokenUsage?, next: TokenUsage?):
        TokenUsage? {
        if (prev == null) return next
        if (next == null) return prev
        return normalized(
            maxOf(prev.promptTokens, next.promptTokens),
            maxOf(prev.completionTokens, next.completionTokens),
            maxOf(prev.totalTokens, next.totalTokens))
    }

    /**
     * 免费档判定（额度内免费，超了以供应商为准）：Inferaft
     * 备线免费额度、AMD 每日免费额度（见 ModelPresets
     * 预设注释）。只认 host 精确匹配或供应商名，不认地址
     * 子串，防冒充域名标免费。模型级免费（如某 flash
     * 模型）不在这里猜，没核实不标。
     */
    fun isFreeTier(provider: String, baseUrl: String): Boolean =
        HostGuard.isInferaft(baseUrl) || HostGuard.isAmd(baseUrl) ||
            provider.startsWith("Inferaft") ||
            provider == "AMD"

    /**
     * 已核实单价表：目前为空——各家价格没逐一核实过，
     * 不写猜价。核实了往这里加（按 host 精确匹配），
     * 费用估算自动生效；加之前显示「费用未知」。
     */
    fun priceOf(baseUrl: String, model: String): ModelPrice? = null

    /** 按单价估算费用（元）；纯逻辑，单价由调用方给。 */
    fun estimateYuan(promptTokens: Long, completionTokens: Long,
                     price: ModelPrice): Double =
        promptTokens.coerceAtLeast(0L) / 1_000_000.0 *
            price.promptPerMillionYuan +
            completionTokens.coerceAtLeast(0L) / 1_000_000.0 *
                price.completionPerMillionYuan

    /** 费用一句话：免费档标免费，有单价给估算，没有明说未知。 */
    fun costText(u: ProviderUsage): String = when {
        isFreeTier(u.provider, u.baseUrl) -> "免费（额度内）"
        else -> {
            val price = priceOf(u.baseUrl, u.model)
            if (price == null) "费用未知（单价没核实，不编）"
            else "估算约 ¥" + "%.2f".format(
                java.util.Locale.US,
                estimateYuan(u.promptTokens, u.completionTokens,
                    price))
        }
    }

    /** 设置页一行：供应商 · 共 X 词元（输入/输出，N 次）· 费用。 */
    fun summaryLine(u: ProviderUsage): String =
        u.provider + "：共 " + ContextBudget.tokenText(u.totalTokens) +
            " 词元（输入 " +
            ContextBudget.tokenText(u.promptTokens) + " / 输出 " +
            ContextBudget.tokenText(u.completionTokens) + "，" +
            u.requests + " 次）· " + costText(u)

    /**
     * 把一次用量并进累计表：同供应商累加，地址/模型记最近
     * 一次（免费判定和单价按最近配置算）；按总词元降序，
     * 最多留 50 家，防坏数据/乱填地址撑爆存储。
     */
    fun record(list: List<ProviderUsage>, provider: String,
               baseUrl: String, model: String,
               usage: TokenUsage, at: Long): List<ProviderUsage> {
        val name = provider.ifBlank { "自定义" }
        val old = list.firstOrNull { it.provider == name }
        val merged = ProviderUsage(
            provider = name,
            baseUrl = baseUrl.ifBlank { old?.baseUrl.orEmpty() },
            model = model.ifBlank { old?.model.orEmpty() },
            requests = (old?.requests ?: 0L) + 1L,
            promptTokens = (old?.promptTokens ?: 0L) +
                usage.promptTokens,
            completionTokens = (old?.completionTokens ?: 0L) +
                usage.completionTokens,
            totalTokens = (old?.totalTokens ?: 0L) +
                usage.totalTokens,
            lastAt = maxOf(at, old?.lastAt ?: 0L))
        return (list.filterNot { it.provider == name } + merged)
            .sortedByDescending { it.totalTokens }
            .take(50)
    }

    /** 落盘编码（Store 存 SharedPreferences 一串 JSON）。 */
    fun encode(list: List<ProviderUsage>): String {
        val arr = JSONArray()
        list.forEach { u ->
            arr.put(JSONObject()
                .put("provider", u.provider)
                .put("baseUrl", u.baseUrl)
                .put("model", u.model)
                .put("requests", u.requests)
                .put("prompt", u.promptTokens)
                .put("completion", u.completionTokens)
                .put("total", u.totalTokens)
                .put("lastAt", u.lastAt))
        }
        return arr.toString()
    }

    /** 读回累计表：坏数据/负数/空名整条跳过，不陪葬不崩。 */
    fun decode(raw: String): List<ProviderUsage> {
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull()
            ?: return emptyList()
        val out = mutableListOf<ProviderUsage>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val provider = o.optString("provider").trim()
            val total = o.optLong("total", 0L)
            if (provider.isEmpty() || total <= 0L) continue
            out += ProviderUsage(
                provider = provider,
                baseUrl = o.optString("baseUrl"),
                model = o.optString("model"),
                requests = o.optLong("requests", 0L)
                    .coerceAtLeast(0L),
                promptTokens = o.optLong("prompt", 0L)
                    .coerceAtLeast(0L),
                completionTokens = o.optLong("completion", 0L)
                    .coerceAtLeast(0L),
                totalTokens = total,
                lastAt = o.optLong("lastAt", 0L)
                    .coerceAtLeast(0L))
        }
        return out.sortedByDescending { it.totalTokens }.take(50)
    }
}
