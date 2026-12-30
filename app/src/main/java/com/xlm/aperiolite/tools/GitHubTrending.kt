package com.xlm.aperiolite.tools

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.SharedHttp
import okhttp3.Request
import java.util.Locale

/** GitHub 官方 Trending 页面解析；只读取公开榜单，不需要 GitHub token。 */
internal object GitHubTrending {
    data class Repo(val name: String, val description: String, val language: String,
                    val totalStars: String, val todayStars: String, val url: String)

    private val article = Regex("<article\\b[^>]*class=[\"'][^\"']*Box-row[^\"']*[\"'][^>]*>(.*?)</article>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val repoLink = Regex("<h2\\b[^>]*>.*?<a\\b[^>]*href=[\"'](/[^/\"']+/[^\"']+)[\"'][^>]*>(.*?)</a>.*?</h2>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val description = Regex("<p\\b[^>]*>(.*?)</p>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val language = Regex("itemprop=[\"']programmingLanguage[\"'][^>]*>(.*?)</span>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val totalStars = Regex("""href=["'][^"']+/stargazers["'][^>]*>\s*([0-9,]+)""")
    private val todayStars = Regex("([0-9,]+)\\s+stars?\\s+today", RegexOption.IGNORE_CASE)

    fun parse(html: String, limit: Int = 15): List<Repo> {
        if (html.isBlank() || limit !in 1..30) return emptyList()
        return article.findAll(html).take(limit).mapNotNull { block ->
            val body = block.groupValues[1]
            val link = repoLink.find(body) ?: return@mapNotNull null
            val path = link.groupValues[1].trim()
            if (!path.matches(Regex("/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) return@mapNotNull null
            val name = clean(link.groupValues[2]).ifBlank { path.removePrefix("/") }
            val desc = description.find(body)?.groupValues?.get(1)?.let(::clean).orEmpty()
            val lang = language.find(body)?.groupValues?.get(1)?.let(::clean).orEmpty()
            val stars = totalStars.find(body)?.groupValues?.get(1).orEmpty()
            val today = todayStars.find(clean(body))?.groupValues?.get(1).orEmpty()
            Repo(name, desc, lang, stars, today, "https://github.com$path")
        }.toList()
    }

    fun render(repos: List<Repo>, range: String,
               excludedPreviouslyShown: Boolean = false,
               sourceLabel: String = "GitHub 官方"): String {
        if (repos.isEmpty()) return "GitHub Trending 暂时没有可解析的公开项目，请稍后再试。"
        return buildString {
            append("GitHub Trending · ").append(range)
            append(" · 来源：").append(sourceLabel)
            if (excludedPreviouslyShown) append("（已排除此前推荐项目）")
            append("\n")
            repos.forEachIndexed { i, repo ->
                append(i + 1).append(". ").append(repo.name)
                if (repo.todayStars.isNotBlank()) append("（今日 +").append(repo.todayStars).append(" ⭐）")
                append("\n").append(repo.description.ifBlank { "暂无项目简介" }.take(130))
                if (repo.language.isNotBlank()) append(" · ").append(repo.language)
                append("\n").append(repo.url).append("\n")
            }
        }.trim()
    }

    fun request(range: String = "daily", language: String = ""): Request {
        val period = range.lowercase(Locale.ROOT).let {
            if (it in setOf("daily", "weekly", "monthly")) it else "daily"
        }
        val lang = language.trim().takeIf { it.matches(Regex("[A-Za-z0-9_+.-]{1,40}")) }
        val url = "https://github.com/trending" +
            (if (lang == null) "" else "/$lang") + "?since=$period"
        return Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (compatible; AperioLite/1.0)")
            .header("Accept", "text/html").get().build()
    }

    private fun historyKey(range: String, language: String): String =
        "repos_" + range.lowercase() + "_" +
            language.trim().lowercase().ifBlank { "all" }
                .replace(Regex("[^a-z0-9_.+-]"), "_")

    /** 只在明确要求换批/排除旧推荐时过滤；普通查询仍显示官方榜单。 */
    fun filterUnseen(repos: List<Repo>, seenUrls: Set<String>,
                     limit: Int = 15): List<Repo> =
        repos.filterNot { it.url in seenUrls }.take(limit)

    data class QueryFilter(val range: String, val language: String)

    /** 换批时只覆盖用户明确改变的维度，未提到的周期/语言沿用上一查询。 */
    fun resolveFilter(range: String, language: String,
                      previousRange: String, previousLanguage: String,
                      excludePreviouslyShown: Boolean): QueryFilter {
        val effectiveRange = range.ifBlank {
            if (excludePreviouslyShown) previousRange else "daily"
        }.lowercase(Locale.ROOT).let {
            if (it in setOf("daily", "weekly", "monthly")) it else "daily"
        }
        val effectiveLanguage = language.ifBlank {
            if (excludePreviouslyShown) previousLanguage else ""
        }.trim().takeIf {
            it.isBlank() || it.matches(Regex("[A-Za-z0-9_+.-]{1,40}"))
        }.orEmpty()
        return QueryFilter(effectiveRange, effectiveLanguage)
    }

    /** JSON Feed 备用网页源：数据由第三方定时采集 GitHub Trending，非官方 API。 */
    fun parseFallbackFeed(json: String, limit: Int = 30): List<Repo> {
        if (json.isBlank() || limit !in 1..30) return emptyList()
        val items = runCatching {
            JSONObject(json).optJSONArray("items")
        }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Repo>()
        val seen = mutableSetOf<String>()
        for (i in 0 until minOf(items.length(), 100)) {
            val item = items.optJSONObject(i) ?: continue
            val title = item.optString("title").trim()
            val rawUrl = item.optString("url").trim()
            val fullName = Regex("""(?:^|\s)([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)(?:$|\s)""")
                .find(title)?.groupValues?.get(1)
                ?: Regex("""github\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)""")
                    .find(rawUrl)?.groupValues?.get(1)
                ?: continue
            if (!seen.add(fullName.lowercase(Locale.ROOT))) continue
            val url = "https://github.com/$fullName"
            val body = listOf(
                item.optString("content_text"),
                item.optString("summary"),
                item.optString("content_html")
            ).firstOrNull { it.isNotBlank() }.orEmpty()
            val desc = clean(body).take(240)
            val today = Regex("""([0-9,]+)\s+stars?\s+today""", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.get(1).orEmpty()
            out += Repo(fullName, desc, "", "", today, url)
            if (out.size >= limit) break
        }
        return out
    }

    private fun fetchText(url: String): String =
        SharedHttp.client(connectSec = 8, readSec = 15, writeSec = 10, callSec = 22)
            .newCall(Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (compatible; AperioLite/1.0)")
                .header("Accept", "text/html, application/feed+json, application/json")
                .get().build()).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
                SharedHttp.limitedTruncate(response, 1024 * 1024)
            }

    fun fetch(ctx: Context, range: String = "",
              language: String = "",
              excludePreviouslyShown: Boolean = false): ToolResult {
        return try {
        val prefs = ctx.getSharedPreferences(
            "github_trending_history", Context.MODE_PRIVATE)
        val filter = resolveFilter(range, language,
            prefs.getString("last_range", "daily") ?: "daily",
            prefs.getString("last_language", "") ?: "",
            excludePreviouslyShown)
        var repos = emptyList<Repo>()
        var sourceLabel = "GitHub 官方"
        var officialError = ""
        try {
            repos = parse(fetchText(request(filter.range, filter.language).url.toString()), 30)
            if (repos.isEmpty()) officialError = "官方页面返回内容无法解析"
        } catch (e: Exception) {
            officialError = e.message ?: e.javaClass.simpleName
        }

        // 备用源只提供日榜；不把日榜冒充周榜/月榜，也不静默丢弃语言筛选。
        if (repos.isEmpty() && filter.range == "daily") {
            val fallbackUrl = if (filter.language.isBlank())
                "https://githubtrending.today/feed.json"
            else "https://githubtrending.today/feed/language/${filter.language}.json"
            try {
                repos = parseFallbackFeed(fetchText(fallbackUrl), 30)
                if (repos.isNotEmpty()) sourceLabel =
                    "备用网页源 githubtrending.today（日榜，非官方）"
            } catch (e: Exception) {
                officialError += "；备用网页源：" +
                    (e.message ?: e.javaClass.simpleName)
            }
        }
        if (repos.isEmpty()) {
            val scopeNote = if (filter.range != "daily")
                "；备用网页源目前只提供日榜，未擅自替换周榜/月榜" else ""
            return ToolResult(false,
                "GitHub Trending 暂时获取失败。官方源：" +
                    officialError + scopeNote + "。稍后可重试。")
        }

        val key = historyKey(filter.range, filter.language)
        prefs.edit()
            .putString("last_range", filter.range)
            .putString("last_language", filter.language)
            .commit()
        val seen = runCatching {
            val array = JSONArray(prefs.getString(key, "[]"))
            (0 until array.length()).mapNotNull {
                array.optString(it).takeIf(String::isNotBlank)
            }.toSet()
        }.getOrDefault(emptySet())
        val selected = if (excludePreviouslyShown)
            filterUnseen(repos, seen)
        else repos.take(15)
        if (selected.isEmpty()) ToolResult(true,
            "当前 GitHub Trending 榜单可见项目都已推荐过了；没有编造新项目。")
        else {
            val updated = (seen + selected.map { it.url })
                .toList().takeLast(150)
            prefs.edit().putString(key, JSONArray(updated).toString()).commit()
            val rangeLabel = when (filter.range) {
                "weekly" -> "本周"; "monthly" -> "本月"; else -> "今日"
            }
            val attribution = if (sourceLabel.startsWith("备用网页源"))
                "；备用榜单数据按 githubtrending.today 的 CC BY 4.0 条款注明来源" else ""
            ToolResult(true, render(selected, rangeLabel,
                excludePreviouslyShown, sourceLabel) + attribution)
        }
    } catch (e: Exception) {
        AppLog.swallowed("GitHubTrendingFetch", e)
        ToolResult(false, "GitHub Trending 暂时无法访问；官方源和备用网页源均未取得可验证榜单。")
        }
    }

    private fun clean(raw: String): String = raw
        .replace(Regex("<[^>]+>"), " ")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")
        .replace(Regex("\\s+"), " ").trim()
}
