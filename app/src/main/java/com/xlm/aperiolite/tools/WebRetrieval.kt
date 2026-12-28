package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.BrowserAutomation
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.Store
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 三级漏斗联网检索：直连接口（含 B站/YouTube/Reddit/GitHub 等平台直连，
 * 见 PlatformReach）-> 搜+深抓 -> 后台浏览器兜底。
 * 模型仍是主：这里只把一次调用能拿到的真数据拿全，不砍轮次、不硬拦截。
 * 坑位口径：负缓存熔断、continuation 有界、SSRF 每跳 DNS 复查、
 * 缓存键含参数、结构化错误码、补参入口、总超时贯穿三级。
 */
object WebRetrieval {

    enum class Code {
        OK, PARTIAL, EMPTY_QUERY, BAD_ARGS, NO_RESULT, HTTP_403, HTTP_404,
        HTTP_ERROR, TIMEOUT, NETWORK, SSRF_BLOCKED, RESTRICTED,
        JS_SHELL, EMPTY_BODY, CURSOR_EXPIRED, BROWSER_FAILED
    }

    data class Outcome(
        val ok: Boolean, val text: String, val code: Code,
        val tier: Int, val cached: Boolean = false
    ) {
        fun toToolResult(): ToolResult = ToolResult(ok,
            if (ok) text else text + "\n[错误码 " + code.name + "]")
    }

    private data class Hit(val title: String, val snippet: String, val url: String)
    private data class Fetched(
        val url: String, val code: Int, val text: String,
        val error: Code = Code.OK
    )
    private data class CacheEntry(val outcome: Outcome, val expiresAt: Long)

    private const val MAX_CACHE = 64
    private const val MAX_NEGATIVE = 64
    private const val NEGATIVE_TTL_MS = 15_000L
    private const val MAX_CONTINUATIONS = 16
    private const val MAX_CONTINUATION_CHARS = 60_000
    private const val CONTINUATION_TTL_MS = 10 * 60_000L
    private const val SEARCH_BUDGET = 12_000
    private const val READ_BUDGET = 12_000

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val negative = ConcurrentHashMap<String, CacheEntry>()
    private val inflight = ConcurrentHashMap<String, Future<Outcome>>()
    private val browserSlot = Semaphore(1)
    private val continuations = object :
        LinkedHashMap<String, Pair<String, Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Pair<String, Long>>
        ): Boolean = size > MAX_CONTINUATIONS
    }

    // ---------- 搜索回答口径：多源核实 + 编号引用 + 简短（模型仍是主，只给证据结构） ----------
    internal fun domainOf(url: String): String = try {
        URI(url).host?.lowercase()?.removePrefix("www.").orEmpty()
    } catch (e: Exception) {
        // 非法 URL 的 host 为空是可恢复输入错误，但不能静默吞异常。
        AppLog.swallowed("WebRetrieval.domain", e)
        ""
    }

    /** 不同域名数决定核实强度；同站多条不算多源。 */
    internal fun corroborationNote(urls: List<String>): String {
        val domains = urls.map { domainOf(it) }.filter { it.isNotEmpty() }.distinct()
        return when {
            domains.size >= 3 -> "核实：${domains.size} 个不同来源（${domains.joinToString("、")}），可交叉印证；说法冲突时明说分歧、别只挑一条。"
            domains.size == 2 -> "核实：2 个不同来源（${domains.joinToString("、")}），关键数字两边对上才下结论。"
            domains.size == 1 -> "核实：只有 1 个来源（${domains[0]}），未交叉印证，回答时注明单源、别说死。"
            else -> "核实：来源不明，谨慎引用。"
        }
    }

    internal const val ANSWER_GUIDE =
        "作答口径：先给结论再给依据，简短说清；每条关键事实后标来源编号如 [1]；" +
        "不复读原文、不整屏贴过程；数字/时间/价格以正文为准、摘要只作线索；" +
        "查不到就明说没查到，别编。"

    // ---------- 补参入口：明确 > 对话已定 > 默认记忆，旧默认不覆盖本次明确 ----------
    internal fun resolveLocation(
        explicit: String?, conversation: String?, savedDefault: String?
    ): String? = listOf(explicit, conversation, savedDefault)
        .firstOrNull { !it.isNullOrBlank() }?.trim()

    internal fun cacheKey(
        intent: String, query: String, params: Map<String, String>
    ): String = intent + "|" + query.trim().lowercase() + "|" +
        params.entries.sortedBy { it.key }
            .joinToString("&") { it.key + "=" + it.value.trim().lowercase() }

    /** 登录/验证码误判修复：长正文里出现「登录」不算受限，只认短页+强标记。 */
    internal fun looksRestricted(text: String): Boolean {
        val t = text.trim()
        if (t.length >= 600) return false
        val lower = t.lowercase()
        val strong = listOf("captcha", "verify you are human",
            "人机验证", "请完成验证", "滑动验证", "短信验证码登录",
            "扫码登录", "sign in to continue", "log in to continue")
        if (strong.any { it in lower }) return true
        val loginWall = ("登录" in t || "sign in" in lower) &&
            t.length < 300 &&
            listOf("密码", "password", "账号", "手机号").any { it in lower }
        return loginWall
    }

    internal fun looksJsShell(text: String): Boolean {
        val t = text.trim()
        if (t.length >= 600) return false
        val lower = t.lowercase()
        return t.length < 200 || listOf("enable javascript",
            "请开启 javascript", "请启用 javascript", "正在加载",
            "loading...").any { it in lower }
    }

    // ---------- continuation 有界：条数/单条字数/TTL 三重上限 ----------
    @Synchronized
    internal fun storeContinuation(full: String): String {
        val capped = full.take(MAX_CONTINUATION_CHARS)
        val id = "doc" + System.nanoTime().toString(36) +
            capped.hashCode().toString(36).replace("-", "m")
        val now = System.currentTimeMillis()
        continuations.entries.removeAll { now - it.value.second > CONTINUATION_TTL_MS }
        continuations[id] = capped to now
        return id
    }

    @Synchronized
    internal fun continueFrom(cursor: String, chunk: Int = READ_BUDGET): Outcome {
        val parts = cursor.trim().removePrefix("cursor:").split("#")
        val id = parts.getOrNull(0).orEmpty()
        val offset = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val entry = continuations[id]
        if (entry == null ||
            System.currentTimeMillis() - entry.second > CONTINUATION_TTL_MS) {
            continuations.remove(id)
            return Outcome(false,
                "续读游标已过期（最多保留 " + MAX_CONTINUATIONS +
                    " 篇、" + (CONTINUATION_TTL_MS / 60000) +
                    " 分钟），重新读原链接就行", Code.CURSOR_EXPIRED, 2)
        }
        val full = entry.first
        if (offset >= full.length) return Outcome(true,
            "已读完（共 " + full.length + " 字）", Code.OK, 2)
        val end = minOf(offset + chunk, full.length)
        val next = if (end < full.length)
            "\n…（显示 " + offset + "-" + end + "/" + full.length +
                " 字，续读传 cursor:" + id + "#" + end + "）" else ""
        return Outcome(true, full.substring(offset, end) + next,
            if (end < full.length) Code.PARTIAL else Code.OK, 2)
    }

    private fun withContinuation(text: String, budget: Int): Pair<String, Code> {
        if (text.length <= budget) return text to Code.OK
        val id = storeContinuation(text)
        return (text.take(budget) + "\n…（正文共 " + text.length +
            " 字，已显示前 " + budget + " 字；续读传 cursor:" +
            id + "#" + budget + "，不要重复打开原链接）") to Code.PARTIAL
    }

    // ---------- 缓存/负缓存/合并/总超时 ----------
    private fun ttlFor(intent: String): Long = when (intent) {
        "weather" -> 3 * 60_000L
        "ticker", "fx" -> 30_000L
        "news" -> 2 * 60_000L
        else -> 5 * 60_000L
    }

    private fun trimBounded(map: ConcurrentHashMap<String, CacheEntry>, max: Int) {
        val now = System.currentTimeMillis()
        map.entries.removeAll { it.value.expiresAt <= now }
        while (map.size > max) {
            val eldest = map.entries.minByOrNull { it.value.expiresAt } ?: break
            map.remove(eldest.key)
        }
    }

    internal fun runCached(
        key: String, intent: String, forceRefresh: Boolean,
        totalTimeoutMs: Long, block: (Long) -> Outcome
    ): Outcome {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cache[key]?.takeIf { it.expiresAt > now }
                ?.let { return it.outcome.copy(cached = true) }
            negative[key]?.takeIf { it.expiresAt > now }?.let {
                return it.outcome.copy(cached = true,
                    text = it.outcome.text +
                        "\n（刚才已失败，短时熔断中未重复请求；" +
                        "说「刷新」可强制重试）")
            }
        }
        val deadline = now + totalTimeoutMs
        // 先占位再提交：旧写法先 submit 再 putIfAbsent，输掉竞争的
        // 请求可能已经开跑，cancel(false) 无法停止运行中的网络活，
        // 同一查询会出现重复抓取。FutureTask 先入表，只有 owner 提交。
        val mine = FutureTask<Outcome> { block(deadline) }
        val existing = inflight.putIfAbsent(key, mine)
        val owner = existing == null
        val future = existing ?: mine
        if (owner) {
            try {
                AppExecutors.io.execute(mine)
            } catch (e: RejectedExecutionException) {
                mine.cancel(false) // 唤醒已拿到该 FutureTask 的等待者
                inflight.remove(key, mine)
                AppLog.log("WebRetrieval", "联网任务队列繁忙，未启动重复请求")
                return Outcome(false, "联网任务排队繁忙，请稍后重试",
                    Code.NETWORK, 0)
            }
        }
        var waiterTimedOut = false
        val outcome = try {
            future.get(maxOf(1L, deadline - System.currentTimeMillis()),
                TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            // 只有 owner 有权取消共享任务/清理 in-flight 项。
            // 等待者自己的预算到期不能把其他调用者正在等的任务杀掉。
            waiterTimedOut = !owner
            if (owner) future.cancel(true)
            Outcome(false, "联网总超时（" + totalTimeoutMs / 1000 +
                " 秒），已停下不死等", Code.TIMEOUT, 0)
        } catch (e: Exception) {
            AppLog.swallowed("WebRetrieval", e)
            Outcome(false, "联网失败，检查网络", Code.NETWORK, 0)
        }
        // 等待者超时只结束自己的等待，不把仍在运行的共享任务
        // 写入负缓存；否则后续请求会被错误的短时熔断挡住。
        if (waiterTimedOut) return outcome
        if (outcome.ok) {
            cache[key] = CacheEntry(outcome,
                System.currentTimeMillis() + ttlFor(intent))
            negative.remove(key)
            trimBounded(cache, MAX_CACHE)
        } else if (outcome.code in setOf(Code.HTTP_404, Code.HTTP_403,
                Code.TIMEOUT, Code.EMPTY_BODY, Code.NO_RESULT)) {
            negative[key] = CacheEntry(outcome,
                System.currentTimeMillis() + NEGATIVE_TTL_MS)
            trimBounded(negative, MAX_NEGATIVE)
        }
        // 先发布成功/负缓存，再移除 in-flight；避免新调用恰好落在
        // 两者之间，缓存未见、共享任务已消失，从而又启动一次抓取。
        if (owner) inflight.remove(key, future)
        return outcome
    }

    private fun remaining(deadline: Long): Long =
        deadline - System.currentTimeMillis()

    // ---------- SSRF：每跳复查 DNS 解析，防 302 跳内网 ----------
    internal fun publicOk(u: String): Boolean {
        val uri = try { URI(u) } catch (e: Exception) {
            AppLog.swallowed("WebRetrieval.uri", e); return false
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        val host = uri.host.orEmpty()
        return host.isNotEmpty() && !HostGuard.resolvesToPrivate(host)
    }

    private fun httpGet(url: String, deadline: Long, maxBytes: Int = 512 * 1024,
        rawBody: Boolean = false): Fetched {
        if (!publicOk(url)) return Fetched(url, 0, "", Code.SSRF_BLOCKED)
        var cur = url
        var hops = 0
        while (true) {
            val left = remaining(deadline)
            if (left <= 500) return Fetched(cur, 0, "", Code.TIMEOUT)
            val client = sharedHttp.newBuilder()
                .followRedirects(false).followSslRedirects(false)
                .callTimeout(left, TimeUnit.MILLISECONDS).build()
            val reqBuilder = Request.Builder().url(cur)
                .header("User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Aperio")
            // 平台公开接口的门槛头：B站要 Referer、GitHub 要 Accept，
            // 缺了直接 412/403；只按固定域名加，不带任何密钥
            if ("api.bilibili.com" in cur)
                reqBuilder.header("Referer", "https://www.bilibili.com/")
            if ("api.github.com" in cur)
                reqBuilder.header("Accept", "application/vnd.github+json")
            val req = reqBuilder.build()
            var code = 0
            var contentType = ""
            var raw = ""
            val loc = try {
                client.newCall(req).execute().use { r ->
                    code = r.code
                    contentType = r.header("Content-Type").orEmpty().lowercase()
                    if (code in 300..399) r.header("Location") else {
                        val bytes = r.body?.byteStream()?.use { input ->
                            val buf = ByteArray(maxBytes)
                            var total = 0
                            while (total < buf.size) {
                                val n = input.read(buf, total, buf.size - total)
                                if (n < 0) break
                                total += n
                            }
                            buf.copyOf(total)
                        } ?: ByteArray(0)
                        raw = String(bytes, Charsets.UTF_8)
                        null
                    }
                }
            } catch (e: Exception) {
                AppLog.swallowed("WebRetrieval.http", e)
                return Fetched(cur, 0, "",
                    if (remaining(deadline) <= 500) Code.TIMEOUT else Code.NETWORK)
            }
            if (loc == null) {
                val err = when (code) {
                    in 200..299 -> Code.OK
                    403 -> Code.HTTP_403
                    404 -> Code.HTTP_404
                    else -> Code.HTTP_ERROR
                }
                return Fetched(cur, code,
                    if (err == Code.OK) (if (rawBody) raw else extractText(raw, cur, contentType)) else "", err)
            }
            if (++hops > 3) return Fetched(cur, code, "", Code.HTTP_ERROR)
            cur = try { URI(cur).resolve(loc).toString() } catch (e: Exception) {
                AppLog.swallowed("WebRetrieval.redirect", e); ""
            }
            if (cur.isEmpty() || !publicOk(cur))
                return Fetched(cur, 0, "", Code.SSRF_BLOCKED)
        }
    }

    private fun extractText(raw: String, url: String, contentType: String): String {
        val lowerUrl = url.lowercase().substringBefore('?').substringBefore('#')
        val plain = "text/plain" in contentType || "application/json" in contentType ||
            "raw.githubusercontent.com" in lowerUrl ||
            listOf(".kt", ".java", ".py", ".js", ".ts", ".json", ".xml",
                ".md", ".txt", ".yml", ".yaml", ".gradle", ".kts")
                .any { lowerUrl.endsWith(it) }
        if (plain) return raw.replace("\r\n", "\n").trimEnd()
        // 正文保真：不 distinct 去重（重复行可能是表格/代码），只剥标签脚本
        return raw
            .replace(Regex("(?is)<script.*?</script>"), " ")
            .replace(Regex("(?is)<style.*?</style>"), " ")
            .replace(Regex("(?i)</(p|div|li|tr|h[1-6])>"), "\n")
            .replace(cachedRegexBuiltinPlugins37, " ")
            .replace("&amp;", "&").replace("&lt;", "<")
            .replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&#39;", "'").replace("&nbsp;", " ")
            .lines().map { it.trim() }.filter { it.length > 1 }
            .joinToString("\n")
    }

    // ---------- 第一级：直连 ----------
    private fun directWeather(q: String, deadline: Long): Outcome? {
        if ("天气" !in q && "气温" !in q && "下雨" !in q) return null
        var loc = q
        listOf("今天", "明天", "后天", "现在", "天气", "气温", "怎么样",
            "如何", "查一下", "看看", "会下雨吗", "下雨", "吗", "呢")
            .forEach { loc = loc.replace(it, "") }
        loc = loc.trim().trim('：', ':', ' ', '，', ',')
        val explicit = loc.takeIf { it.length in 2..12 }
        val correctedCity = com.xlm.aperiolite.core.ContextFactEngine
            .freshFact("location.city")
            ?.takeIf { it.source == com.xlm.aperiolite.core.ContextFactEngine.SOURCE_USER_CORRECTION }
            ?.value?.substringBefore("（")?.trim()
        val gpsCoords = com.xlm.aperiolite.core.ContextFactEngine
            .freshFact("location.coords")?.value?.replace(" ", "")
        val place = resolveLocation(explicit, correctedCity ?: gpsCoords, null)
        // 无明确城市且无有效定位/用户纠正城市时，严禁请求 wttr.in/?format=j1 拿出口 IP 猜假城市预报
        if (place.isNullOrBlank()) {
            return Outcome(
                false,
                "未获取到有效城市或定位坐标，暂不猜城市查天气；请说明城市名或先打开位置权限后重试。",
                Code.BAD_ARGS,
                0
            )
        }
        val url = "https://wttr.in/" + URLEncoder.encode(place, "UTF-8") + "?format=j1"
        val f = httpGet(url, deadline)
        if (f.error != Code.OK || f.text.isBlank()) return null
        return try {
            val root = JSONObject(f.text)
            val area = root.optJSONArray("nearest_area")
                ?.optJSONObject(0)?.optJSONArray("areaName")
                ?.optJSONObject(0)?.optString("value").orEmpty()
            val cur = root.optJSONArray("current_condition")?.optJSONObject(0)
            val dayIdx = when { "后天" in q -> 2; "明天" in q -> 1; else -> 0 }
            val day = root.optJSONArray("weather")?.optJSONObject(dayIdx)
            val desc = cur?.optJSONArray("weatherDesc")
                ?.optJSONObject(0)?.optString("value").orEmpty()
            val sb = StringBuilder()
            sb.append(if (place != null) place else area.ifBlank { "当前位置" })
            sb.append(when (dayIdx) { 1 -> "明天"; 2 -> "后天"; else -> "现在" })
            if (desc.isNotBlank()) sb.append(" ").append(desc)
            cur?.optString("temp_C")?.takeIf { it.isNotBlank() }
                ?.let { sb.append("，").append(it).append("°C") }
            cur?.optString("FeelsLikeC")?.takeIf { it.isNotBlank() }
                ?.let { sb.append("，体感 ").append(it).append("°C") }
            day?.let {
                sb.append("，今日 ").append(it.optString("mintempC"))
                    .append("~").append(it.optString("maxtempC")).append("°C")
            }
            cur?.optString("humidity")?.takeIf { it.isNotBlank() }
                ?.let { sb.append("，湿度 ").append(it).append("%") }
            sb.append("\n（来源 wttr.in 实时接口）")
            Outcome(true, sb.toString(), Code.OK, 1)
        } catch (e: Exception) {
            AppLog.swallowed("WebRetrieval.weather", e); null
        }
    }

    private fun directFxCrypto(q: String, deadline: Long): Outcome? {
        val crypto = when {
            "比特币" in q || "BTC" in q.uppercase() -> "BTCUSDT" to "比特币 BTC"
            "以太坊" in q || "ETH" in q.uppercase() -> "ETHUSDT" to "以太坊 ETH"
            else -> null
        }
        if (crypto != null && listOf("价格", "多少钱", "行情", "价")
                .any { it in q }) {
            val f = httpGet(
                "https://api.binance.com/api/v3/ticker/price?symbol=" +
                    crypto.first, deadline)
            if (f.error == Code.OK) {
                val price = try {
                    JSONObject(f.text).optString("price")
                } catch (e: Exception) {
                    AppLog.swallowed("WebRetrieval.crypto", e); ""
                }
                if (price.isNotBlank()) return Outcome(true,
                    crypto.second + " 现价 " + price +
                        " USDT\n（来源 Binance 公开行情接口）", Code.OK, 1)
            }
            return null
        }
        val names = mapOf("美元" to "USD", "人民币" to "CNY", "欧元" to "EUR",
            "日元" to "JPY", "英镑" to "GBP", "港币" to "HKD")
        val found = names.entries.filter { it.key in q }.map { it.value }
        val pair = Regex("([A-Z]{3})\\s*/\\s*([A-Z]{3})")
            .find(q.uppercase())?.let { it.groupValues[1] to it.groupValues[2] }
        val fromTo = pair ?: if (found.size >= 2) found[0] to found[1] else null
        if (fromTo != null && listOf("汇率", "兑", "换").any { it in q }) {
            val f = httpGet("https://api.frankfurter.app/latest?from=" +
                fromTo.first + "&to=" + fromTo.second, deadline)
            if (f.error == Code.OK) {
                val rate = try {
                    JSONObject(f.text).optJSONObject("rates")
                        ?.optDouble(fromTo.second, Double.NaN)
                } catch (e: Exception) {
                    AppLog.swallowed("WebRetrieval.fx", e); null
                }
                if (rate != null && !rate.isNaN()) return Outcome(true,
                    "1 " + fromTo.first + " = " + rate + " " + fromTo.second +
                        "\n（来源 Frankfurter 汇率接口）", Code.OK, 1)
            }
        }
        return null
    }

    // ---------- 第二级：搜 + 深抓 ----------
    private fun bingHits(q: String, deadline: Long): List<Hit> {
        val f = httpGet("https://www.bing.com/search?format=rss&q=" +
            URLEncoder.encode(q, "UTF-8"), deadline, rawBody = true)
        if (f.error != Code.OK) return emptyList()
        fun clean(x: String) = x.replace(cachedRegexBuiltinPlugins37, "")
            .replace("&amp;", "&").replace("&lt;", "<")
            .replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&#39;", "'").trim()
        return cachedRegexBuiltinPlugins38.findAll(f.text).take(6).map { m ->
            Hit(clean(m.groupValues[1]), clean(m.groupValues[3]).take(160),
                clean(m.groupValues[2]))
        }.toList()
    }

    private fun tavilyHits(ctx: Context, q: String, deadline: Long): List<Hit> {
        val key = SearchProviders.tavilyKey(Store(ctx))
        if (key.isEmpty()) return emptyList()
        val left = remaining(deadline)
        if (left <= 1000) return emptyList()
        return try {
            val client = SharedHttp.client(connectSec = 5L, readSec = 15L,
                writeSec = 5L, callSec = maxOf(2L, left / 1000))
            client.newCall(SearchProviders.tavilyRequest(key, q))
                .execute().use { r ->
                    if (!r.isSuccessful) emptyList()
                    else SearchProviders.parseTavily(
                        SharedHttp.limitedTruncate(r, 256 * 1024))
                        .map { Hit(it.title, it.snippet.take(160), it.url) }
                }
        } catch (e: Exception) {
            AppLog.swallowed("WebRetrieval.tavily", e); emptyList()
        }
    }

    private fun browserFallback(
        ctx: Context, url: String, deadline: Long
    ): Outcome? {
        val left = remaining(deadline)
        if (left < 5_000) return null
        val acquired = try {
            browserSlot.tryAcquire(left - 4_000, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            AppLog.swallowed("WebRetrieval.slot", e); false
        }
        if (!acquired) return null
        try {
            val wait = remaining(deadline)
            if (wait < 5_000) return null
            val out = BrowserAutomation.execute(ctx, "open", url = url,
                timeoutMs = minOf(wait, 20_000L))
            return if (out.ok && out.text.isNotBlank())
                Outcome(true, out.text, Code.OK, 3)
            else Outcome(false, out.text, Code.BROWSER_FAILED, 3)
        } finally {
            browserSlot.release()
        }
    }

    fun search(ctx: Context, rawQuery: String): ToolResult {
        val force = listOf("刷新", "重新查", "重新搜").any { it in rawQuery }
        val q = rawQuery.replace("刷新", "").trim()
        if (q.isEmpty()) return Outcome(false,
            "没搜：还没说搜什么，告诉我关键词就搜",
            Code.EMPTY_QUERY, 0).toToolResult()
        val intent = when {
            "天气" in q || "气温" in q -> "weather"
            "新闻" in q || "热搜" in q -> "news"
            "汇率" in q -> "fx"
            "比特币" in q || "以太坊" in q -> "ticker"
            else -> "web"
        }
        val key = cacheKey(intent, q, mapOf(
            "deep" to "2", "budget" to SEARCH_BUDGET.toString()))
        return runCached(key, intent, force, 28_000L) { deadline ->
            directWeather(q, deadline)?.let { return@runCached it }
            directFxCrypto(q, deadline)?.let { return@runCached it }
            // 平台直连：B站/YouTube/Reddit/GitHub 公开接口先拿真数据；
            // 小红书/知乎/微博/抖音/X 无公开搜索接口，改站点限定词落回
            // 搜+深抓；直连失败也走站点限定，不扔回模型重搜（同类一并处理）
            PlatformReach.search(q) { u ->
                val f = httpGet(u,
                    minOf(deadline, System.currentTimeMillis() + 7_000L))
                f.code to f.text
            }?.let {
                return@runCached Outcome(true,
                    it.text + "\n（来源 " + it.source + "）\n" + ANSWER_GUIDE,
                    Code.OK, 1)
            }
            val effectiveQ = PlatformReach.siteQuery(q) ?: q
            // 多源并发：必应必走，Tavily 有 key 才并入（零 key 不强绑）
            val bingFuture = AppExecutors.io.submit(Callable { bingHits(effectiveQ, deadline) })
            val tavFuture = AppExecutors.io.submit(Callable { tavilyHits(ctx, effectiveQ, deadline) })
            fun awaitHits(f: Future<List<Hit>>): List<Hit> = try {
                f.get(maxOf(1L, remaining(deadline)), TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                AppLog.swallowed("WebRetrieval.hits", e); emptyList()
            }
            val merged = (awaitHits(tavFuture) + awaitHits(bingFuture))
                .filter { it.url.startsWith("http") }
                .distinctBy { it.url.substringBefore('#') }
            // 多源核实：同域名最多占 2 席，前排尽量铺开不同来源
            val perDomain = HashMap<String, Int>()
            val hits = merged.filter { h ->
                val d = domainOf(h.url)
                val n = (perDomain[d] ?: 0) + 1; perDomain[d] = n; n <= 2
            }.take(5).ifEmpty { merged.take(5) }
            if (hits.isEmpty()) return@runCached Outcome(false,
                "没搜到「$q」", Code.NO_RESULT, 2)
            // 深抓前 2 条并发，总预算封顶
            val fetchFutures = hits.take(2).map { h ->
                AppExecutors.io.submit(Callable {
                    // 深抓也先走平台直连：平台链接网页抓取多是 JS 壳/摘要，
                    // 接口能直接给标题简介数据；失败再落回普通抓取
                    val pr = PlatformReach.read(h.url) { u ->
                        val f = httpGet(u,
                            minOf(deadline,
                                System.currentTimeMillis() + 7_000L),
                            rawBody = PlatformReach.looksFeedUrl(u))
                        f.code to f.text
                    }
                    if (pr != null) Fetched(h.url, 200, pr.text)
                    else httpGet(h.url, deadline)
                })
            }
            val fetched = fetchFutures.map { f ->
                try {
                    f.get(maxOf(1L, remaining(deadline)), TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    AppLog.swallowed("WebRetrieval.deep", e)
                    Fetched("", 0, "", Code.TIMEOUT)
                }
            }
            val good = fetched.filter {
                it.error == Code.OK && it.text.length >= 200 &&
                    !looksRestricted(it.text)
            }
            val sb = StringBuilder("搜索「$q」：\n")
            sb.append(corroborationNote(hits.map { it.url })).append("\n")
            hits.forEachIndexed { i, h ->
                sb.append("\n[").append(i + 1).append("] ").append(h.title)
                val d = domainOf(h.url)
                if (d.isNotEmpty()) sb.append("（").append(d).append("）")
                if (h.snippet.isNotBlank()) sb.append("\n").append(h.snippet)
                sb.append("\n").append(h.url).append("\n")
            }
            if (good.isNotEmpty()) {
                var budget = SEARCH_BUDGET - sb.length
                for (g in good) {
                    if (budget <= 500) break
                    val take = minOf(g.text.length, budget)
                    val idx = hits.indexOfFirst { it.url == g.url } + 1
                    sb.append("\n【正文 [").append(if (idx > 0) idx else 1)
                        .append("] ").append(g.url).append("】\n")
                        .append(g.text.take(take))
                    if (g.text.length > take) {
                        val id = storeContinuation(g.text)
                        sb.append("\n…（正文共 ").append(g.text.length)
                            .append(" 字，续读传 cursor:").append(id)
                            .append("#").append(take).append("）")
                    }
                    budget -= take
                }
                return@runCached Outcome(true,
                    sb.toString() + "\n" + ANSWER_GUIDE, Code.OK, 2)
            }
            // 第三级：深抓全是短页/拦截/JS 壳才升浏览器；验证码墙不死循环
            val candidate = hits.firstOrNull { h ->
                fetched.none { it.url == h.url && looksRestricted(it.text) }
            }
            if (candidate != null) {
                browserFallback(ctx, candidate.url, deadline)?.let { fb ->
                    if (fb.ok) return@runCached Outcome(true,
                        sb.toString() + "\n【浏览器渲染正文 [" +
                            (hits.indexOf(candidate) + 1) + "]】\n" + fb.text +
                            "\n" + ANSWER_GUIDE,
                        Code.OK, 3)
                }
            }
            val restricted = fetched.any { looksRestricted(it.text) }
            Outcome(true, sb.toString() +
                (if (restricted) "\n（前排页面有登录/验证码墙，已给摘要，不自动重试）"
                else "\n（正文没抓到，先给摘要；可打开上面链接细看）") +
                "\n" + ANSWER_GUIDE,
                if (restricted) Code.RESTRICTED else Code.PARTIAL, 2)
        }.toToolResult()
    }

    fun readUrl(ctx: Context, raw: String): ToolResult {
        val cursor = Regex("cursor:([A-Za-z0-9]+#\\d+)").find(raw)
            ?.groupValues?.get(1)
        if (cursor != null) return continueFrom(cursor).toToolResult()
        val url = cachedRegexBuiltinPlugins43.find(raw)?.value.orEmpty()
        if (url.isEmpty()) return Outcome(false,
            "没读成：还没给我链接，把链接发我就行",
            Code.EMPTY_QUERY, 0).toToolResult()
        val force = "刷新" in raw || "重新读" in raw
        val key = cacheKey("read", url, mapOf(
            "budget" to READ_BUDGET.toString()))
        return runCached(key, "web", force, 25_000L) { deadline ->
            // 平台链接直连优先（B站/YouTube/Reddit/GitHub/X/RSS）：
            // 拿结构化正文，不等网页抓取撞 JS 壳再升浏览器；失败落回原漏斗
            PlatformReach.read(url) { u ->
                val pf = httpGet(u,
                    minOf(deadline, System.currentTimeMillis() + 8_000L),
                    rawBody = PlatformReach.looksFeedUrl(u))
                pf.code to pf.text
            }?.let {
                val (text, code) = withContinuation(it.text, READ_BUDGET)
                return@runCached Outcome(true,
                    "链接正文（" + it.source + "）：\n" + text, code, 1)
            }
            val f = httpGet(url, deadline)
            when {
                f.error == Code.SSRF_BLOCKED -> Outcome(false,
                    "内网/本机地址不读，没办成", Code.SSRF_BLOCKED, 2)
                f.error == Code.HTTP_404 -> Outcome(false,
                    "链接打不开（404）：检查路径/分支/大小写，不要原样重试",
                    Code.HTTP_404, 2)
                f.error == Code.OK && f.text.length >= 200 &&
                    !looksRestricted(f.text) && !looksJsShell(f.text) -> {
                    val (text, code) = withContinuation(f.text, READ_BUDGET)
                    Outcome(true, "链接正文：\n" + text, code, 2)
                }
                f.error == Code.OK && looksRestricted(f.text) ->
                    Outcome(false,
                        "页面有登录/验证码墙，自动读不了；" +
                            "在浏览器手动登录后再说「读当前网页」",
                        Code.RESTRICTED, 2)
                else -> {
                    // 空正文/JS 壳/403 自动升阶后台浏览器，不扔回模型重搜
                    val fb = browserFallback(ctx, url, deadline)
                    if (fb != null && fb.ok) fb
                    else Outcome(false,
                        "链接里没读到正文" +
                            if (f.code != 0) "（HTTP " + f.code + "）" else "",
                        if (f.error != Code.OK) f.error else Code.EMPTY_BODY, 3)
                }
            }
        }.toToolResult()
    }
}
