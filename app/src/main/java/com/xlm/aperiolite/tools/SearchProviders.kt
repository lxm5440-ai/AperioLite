package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.LogRedact
import com.xlm.aperiolite.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexSearchProviders1 by lazy { Regex("\\s+") }

/**
 * 可选搜索源：Tavily / Google CSE（Custom Search JSON API）。
 *
 * 规矩和智谱搜索一致：有已存 key 才用，没 key 明说用不了并给
 * 设置方法，绝不假装搜了、也不拿别的源结果冒充。key 来源：
 * 1) 专用加密存储（Store.searchTavilyKey 等，说「设置Tavily
 *    密钥 xxx」存入，见多源搜索工具）；
 * 2) 已有模型配置里明显是这家的（地址 host 精确匹配或名称
 *    带 Tavily/Google搜索/CSE）——复用已存 key，不重复填。
 * Google 的 Gemini AQ. 密钥不是 CSE 密钥，不拿来冒充；
 * CSE 还必须有搜索引擎 ID（cx），缺一明说缺哪个。
 * 注意：Google CSE 已对新用户关闭、2027-01-01 停服，
 * 只有老账号的 key+cx 还能用，状态里明说。
 *
 * 密钥不进日志/结果/报错：Tavily 走 Authorization 头；
 * Google 按其协议 key 在 URL 查询串里，所以报错绝不带 URL，
 * 服务端回的错误文字先过 LogRedact 再展示。
 */
object SearchProviders {

    data class Hit(val title: String, val snippet: String, val url: String)

    // ---- key 解析（只读已存，不编） ----

    fun tavilyKey(store: Store): String {
        store.searchTavilyKey.trim().takeIf { it.isNotEmpty() }
            ?.let { return it }
        val profile = store.profiles().firstOrNull {
            HostGuard.hostMatches(it.baseUrl, "api.tavily.com") ||
                it.name.contains("Tavily", ignoreCase = true)
        } ?: return ""
        return store.profileApiKey(profile.id).trim()
    }

    fun googleKey(store: Store): String {
        store.searchGoogleKey.trim().takeIf { it.isNotEmpty() }
            ?.let { return it }
        val profile = store.profiles().firstOrNull {
            HostGuard.hostMatches(it.baseUrl,
                "www.googleapis.com", "customsearch.googleapis.com") ||
                it.name.contains("Google搜索") ||
                it.name.contains("谷歌搜索") ||
                it.name.contains("CSE", ignoreCase = true) ||
                it.name.contains("Custom Search", ignoreCase = true)
        } ?: return ""
        return store.profileApiKey(profile.id).trim()
    }

    fun googleCx(store: Store): String = store.searchGoogleCx.trim()

    /** 搜索源配置状态（只说有没有，绝不回显 key 本身）。 */
    fun statusText(store: Store): String {
        val tavily = tavilyKey(store).isNotEmpty()
        val gKey = googleKey(store).isNotEmpty()
        val gCx = googleCx(store).isNotEmpty()
        return buildString {
            append("可选搜索源状态：\n")
            append("· Tavily：").append(
                if (tavily) "已配密钥，说「用Tavily搜 关键词」"
                else "没配密钥，用不了。存密钥说「设置Tavily密钥 tvly-…」" +
                    "（密钥加密存本机，不回显）").append("\n")
            append("· Google CSE：").append(when {
                gKey && gCx -> "已配密钥和 cx，说「用Google搜 关键词」"
                gKey -> "有密钥、缺 cx（搜索引擎ID），用不了。" +
                    "存 cx 说「设置Google搜索cx …」"
                gCx -> "有 cx、缺密钥，用不了。" +
                    "存密钥说「设置Google搜索密钥 …」"
                else -> "没配密钥和 cx，用不了。存法：「设置Google搜索密钥 …」" +
                    "和「设置Google搜索cx …」"
            })
            append("\n· DuckDuckGo / 智谱搜索 / Crossref 学术检索照旧可用" +
                "（DuckDuckGo 和 Crossref 免 key）")
            append("\n注意：Google CSE 已对新用户关闭、2027-01-01 停服，" +
                "只有老账号的 key+cx 还能用；没有就用 Tavily 或 DuckDuckGo。")
        }
    }

    // ---- 请求构造 / 响应解析（纯逻辑，可单测） ----

    fun tavilyRequest(key: String, query: String): Request {
        val body = JSONObject()
            .put("query", query)
            .put("search_depth", "basic") // basic 1 额度，advanced 2，不偷花
            .put("max_results", 6)
            .put("include_answer", false)
        return Request.Builder()
            .url("https://api.tavily.com/search")
            .header("Authorization", "Bearer " + key.trim())
            .post(body.toString()
                .toRequestBody("application/json".toMediaType()))
            .build()
    }

    fun parseTavily(text: String): List<Hit> {
        val arr = runCatching { JSONObject(text).optJSONArray("results") }
            .getOrNull() ?: return emptyList()
        val out = mutableListOf<Hit>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title").trim()
            val url = o.optString("url").trim()
            if (title.isEmpty() && url.isEmpty()) continue
            out += Hit(title.ifEmpty { url },
                o.optString("content").trim(), url)
        }
        return out
    }

    fun googleRequest(key: String, cx: String, query: String): Request {
        // key 按 Google 协议放查询串；这个 URL 绝不进日志/报错
        val url = "https://www.googleapis.com/customsearch/v1" +
            "?key=" + URLEncoder.encode(key.trim(), "UTF-8") +
            "&cx=" + URLEncoder.encode(cx.trim(), "UTF-8") +
            "&q=" + URLEncoder.encode(query, "UTF-8") +
            "&num=6"
        return Request.Builder().url(url)
            .header("Accept", "application/json").build()
    }

    fun parseGoogle(text: String): List<Hit> {
        val arr = runCatching { JSONObject(text).optJSONArray("items") }
            .getOrNull() ?: return emptyList()
        val out = mutableListOf<Hit>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title").trim()
            val link = o.optString("link").trim()
            if (title.isEmpty() && link.isEmpty()) continue
            out += Hit(title.ifEmpty { link },
                o.optString("snippet").trim(), link)
        }
        return out
    }

    /** 服务端错误文字：抽 message、脱敏、限长，绝不带 key/URL。 */
    fun errorDetail(text: String): String {
        val msg = runCatching {
            val o = JSONObject(text)
            o.optJSONObject("error")?.optString("message")
                ?.takeIf { it.isNotBlank() }
                ?: o.optString("detail").takeIf { it.isNotBlank() }
                ?: o.optString("message").takeIf { it.isNotBlank() }
        }.getOrNull().orEmpty()
        return LogRedact.redact(msg).replace(cachedRegexSearchProviders1, " ")
            .trim().take(160)
    }

    // ---- 执行（无 key 明说，不发请求） ----

    fun searchTavily(ctx: Context, query: String): ToolResult {
        val key = tavilyKey(Store(ctx))
        if (key.isEmpty()) return ToolResult(false,
            "Tavily 没配密钥，这次没搜（不拿别的结果冒充）。" +
                "存密钥说「设置Tavily密钥 tvly-…」，或换 DuckDuckGo 搜不用 key")
        return execute(tavilyRequest(key, query), "Tavily", query) {
            parseTavily(it)
        }
    }

    fun searchGoogle(ctx: Context, query: String): ToolResult {
        val store = Store(ctx)
        val key = googleKey(store)
        val cx = googleCx(store)
        if (key.isEmpty() || cx.isEmpty()) return ToolResult(false,
            "Google CSE " + when {
                key.isEmpty() && cx.isEmpty() -> "没配密钥和 cx"
                key.isEmpty() -> "缺密钥"
                else -> "缺 cx（搜索引擎ID）"
            } + "，这次没搜（不拿别的结果冒充）。" +
                "存法：「设置Google搜索密钥 …」和「设置Google搜索cx …」；" +
                "注意 CSE 已对新用户关闭、2027-01-01 停服，" +
                "没有老账号就用 Tavily 或 DuckDuckGo")
        return execute(googleRequest(key, cx, query), "Google", query) {
            parseGoogle(it)
        }
    }

    private fun execute(
        req: Request, label: String, query: String,
        parse: (String) -> List<Hit>
    ): ToolResult = try {
        SharedHttp.client(connectSec = 10, readSec = 30,
            writeSec = 10, callSec = 45)
            .newCall(req).execute().use { r ->
                val raw = SharedHttp.limitedTruncate(r, 512 * 1024)
                if (!r.isSuccessful) {
                    val hint = when (r.code) {
                        400 -> "请求参数不对（Google 多半是 cx 不对）"
                        401, 403 -> "密钥不对、没权限或额度用完"
                        429, 432 -> "额度用完或太频繁"
                        else -> "服务暂时出问题"
                    }
                    val detail = errorDetail(raw)
                    ToolResult(false, label + "搜索返回 HTTP " + r.code +
                        "（" + hint + "），这次没搜成" +
                        if (detail.isNotEmpty()) "：" + detail else "")
                } else {
                    val hits = parse(raw)
                    if (hits.isEmpty())
                        ToolResult(false, label + "没搜到「$query」")
                    else ToolResult(true, label + "搜「$query」：\n" +
                        hits.take(6).joinToString("\n\n") { hit ->
                            hit.title + "\n" +
                                hit.snippet.take(240) + "\n" + hit.url
                        })
                }
            }
    } catch (e: Exception) {
        if (Stop.shouldAbort()) ToolResult(false, "已停止，搜索未完成")
        else ToolResult(false, label + "搜索失败，检查网络：" +
            LogRedact.redact(e.message ?: "").take(120))
    }
}
