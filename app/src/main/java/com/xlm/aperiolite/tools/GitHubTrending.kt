package com.xlm.aperiolite.tools

import android.content.Context
import org.json.JSONArray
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
               excludedPreviouslyShown: Boolean = false): String {
        if (repos.isEmpty()) return "GitHub Trending 暂时没有可解析的公开项目，请稍后再试。"
        return buildString {
            append("GitHub Trending · ").append(range)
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
        }.trim().lowercase(Locale.ROOT)
        return QueryFilter(effectiveRange, effectiveLanguage)
    }

    fun fetch(ctx: Context, range: String = "",
              language: String = "",
              excludePreviouslyShown: Boolean = false): ToolResult = try {
        val prefs = ctx.getSharedPreferences(
            "github_trending_history", Context.MODE_PRIVATE)
        val filter = resolveFilter(range, language,
            prefs.getString("last_range", "daily") ?: "daily",
            prefs.getString("last_language", "") ?: "",
            excludePreviouslyShown)
        SharedHttp.client(connectSec = 10, readSec = 20, writeSec = 10, callSec = 30)
            .newCall(request(filter.range, filter.language)).execute().use { response ->
                if (!response.isSuccessful) ToolResult(false,
                    "GitHub Trending 请求失败（HTTP ${response.code}），稍后重试。")
                else {
                    val html = SharedHttp.limitedTruncate(response, 1024 * 1024)
                    val allRepos = parse(html, limit = 30)
                    if (allRepos.isEmpty()) ToolResult(false,
                        "GitHub Trending 页面结构暂时无法识别，未编造榜单。")
                    else {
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
                            filterUnseen(allRepos, seen)
                        else allRepos.take(15)
                        if (selected.isEmpty()) ToolResult(true,
                            "当前 GitHub Trending 榜单可见项目都已推荐过了；没有编造新项目。")
                        else {
                            // 记录真正展示的项目，按周期/语言分桶，最多保留150个。
                            val updated = (seen + selected.map { it.url })
                                .toList().takeLast(150)
                            prefs.edit().putString(key,
                                JSONArray(updated).toString()).commit()
                            ToolResult(true, render(selected, when (filter.range) {
                                "weekly" -> "本周"; "monthly" -> "本月"; else -> "今日"
                            }, excludePreviouslyShown))
                        }
                    }
                }
            }
    } catch (e: Exception) {
        AppLog.swallowed("GitHubTrendingFetch", e)
        ToolResult(false, "GitHub Trending 暂时无法访问，请检查网络。")
    }

    private fun clean(raw: String): String = raw
        .replace(Regex("<[^>]+>"), " ")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")
        .replace(Regex("\\s+"), " ").trim()
}
