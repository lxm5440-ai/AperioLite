package com.xlm.aperiolite.tools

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

    fun render(repos: List<Repo>, range: String): String {
        if (repos.isEmpty()) return "GitHub Trending 暂时没有可解析的公开项目，请稍后再试。"
        return buildString {
            append("GitHub Trending · ").append(range).append("\n")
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

    fun fetch(range: String = "daily", language: String = ""): ToolResult = try {
        SharedHttp.client(connectSec = 10, readSec = 20, writeSec = 10, callSec = 30)
            .newCall(request(range, language)).execute().use { response ->
                if (!response.isSuccessful) ToolResult(false,
                    "GitHub Trending 请求失败（HTTP ${response.code}），稍后重试。")
                else {
                    val html = SharedHttp.limitedTruncate(response, 1024 * 1024)
                    val repos = parse(html)
                    if (repos.isEmpty()) ToolResult(false,
                        "GitHub Trending 页面结构暂时无法识别，未编造榜单。")
                    else ToolResult(true, render(repos, when (range) {
                        "weekly" -> "本周"; "monthly" -> "本月"; else -> "今日"
                    }))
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
