package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 平台直连取数：给 URL 返回 (HTTP 状态码, 正文)，由 WebRetrieval 的 SSRF 安全抓取提供。 */
typealias PlatformFetch = (String) -> Pair<Int, String>

/**
 * 平台直连层（借 Agent-Reach 思路自研，不抄其代码）：各平台能直连的走公开接口
 * 直接拿结构化真数据，不再只靠网页摘要；没有公开接口的（小红书/知乎/微博/抖音/X 搜索）
 * 给站点限定搜索词，落回三级漏斗的搜+深抓，读链接再落后台浏览器。
 *
 * 接入点只有 WebRetrieval 一处：web_search 命中平台意图先走这里，
 * read_url 与搜索深抓遇到平台链接先走这里；失败一律返回 null 落回原漏斗，
 * 不硬拦截模型、不新增工具面，模型仍是主。全部零 Key、不用登录态。
 */
object PlatformReach {

    data class Result(val text: String, val source: String)

    private val INVIDIOUS = listOf(
        "https://inv.nadeko.net", "https://invidious.nerdvpn.de",
        "https://yt.artemislena.eu")

    private val SITE_DOMAIN = mapOf(
        "bilibili" to "bilibili.com", "youtube" to "youtube.com",
        "reddit" to "reddit.com", "github" to "github.com",
        "xiaohongshu" to "xiaohongshu.com", "x" to "x.com",
        "zhihu" to "zhihu.com", "weibo" to "weibo.com",
        "douyin" to "douyin.com")

    private val INTENT_WORDS = listOf(
        "bilibili" to listOf("bilibili", "哔哩哔哩", "哔哩", "b站"),
        "youtube" to listOf("youtube", "油管"),
        "reddit" to listOf("reddit"),
        "github" to listOf("github"),
        "xiaohongshu" to listOf("xiaohongshu", "小红书"),
        "x" to listOf("twitter", "推特"),
        "zhihu" to listOf("zhihu", "知乎"),
        "weibo" to listOf("weibo", "微博"),
        "douyin" to listOf("douyin", "抖音"))

    // ---------- 意图与关键词 ----------
    internal fun intentOf(query: String): String? {
        val q = query.lowercase()
        for ((platform, domain) in SITE_DOMAIN) {
            if ("site:$domain" in q || "site:www.$domain" in q) return platform
        }
        for ((platform, words) in INTENT_WORDS) {
            if (words.any { it in q }) return platform
        }
        if (Regex("(^|[^a-z])x上").containsMatchIn(q)) return "x"
        return null
    }

    internal fun keywordOf(query: String, platform: String): String {
        var kw = query
        kw = kw.replace(Regex("(?i)site:\\S+"), " ")
        val words = INTENT_WORDS.firstOrNull { it.first == platform }
            ?.second.orEmpty()
        for (w in words.sortedByDescending { it.length }) {
            kw = kw.replace(w, " ", ignoreCase = true)
        }
        listOf("帮我", "请", "在", "上搜", "上查", "里搜", "里查",
            "搜一下", "查一下", "搜索", "查找", "搜搜", "查查",
            "看看", "看一下", "有没有", "相关的", "相关")
            .forEach { kw = kw.replace(it, " ") }
        kw = kw.trim().trim('：', ':', '，', ',', '。', '？', '?', ' ')
        // 句首残留的单字动词/介词去掉，正文里的字不动
        kw = kw.replace(Regex("^(搜|查|看|上|里|的)+\\s*"), "")
        kw = kw.replace(Regex("\\s*(的视频|的帖子|视频|帖子)$"), "")
        return kw.trim()
    }

    /** 无公开接口或直连失败时：站点限定搜索词，落回搜+深抓。 */
    internal fun siteQuery(query: String): String? {
        val platform = intentOf(query) ?: return null
        val kw = keywordOf(query, platform)
        if (kw.isBlank()) return null
        return kw + " site:" + SITE_DOMAIN[platform]
    }

    internal fun platformOf(url: String): String? {
        val host = hostOf(url)
        fun belongs(domain: String) = host == domain || host.endsWith(".$domain")
        return when {
            belongs("bilibili.com") -> "bilibili"
            belongs("youtube.com") || host == "youtu.be" -> "youtube"
            belongs("reddit.com") -> "reddit"
            host == "github.com" -> "github"
            belongs("x.com") || belongs("twitter.com") -> "x"
            belongs("xiaohongshu.com") -> "xiaohongshu"
            else -> null
        }
    }

    private fun hostOf(url: String): String = try {
        URI(url).host?.lowercase()?.removePrefix("www.")?.removePrefix("m.")
            .orEmpty()
    } catch (e: Exception) {
        AppLog.swallowed("PlatformReach.host", e)
        ""
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    internal fun clean(s: String): String = s
        // 行内强调/链接标签不应把词语切开（B站标题常见 <em>高亮</em>）。
        .replace(Regex("(?is)</?(?:em|strong|b|i|span|a|u|s|small|font|code|mark)(?:\\s[^>]*)?>"), "")
        // 结构标签仍换成空格，避免段落/换行边界两侧文字粘连。
        .replace(Regex("(?is)<[^>]+>"), " ")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        .replace("&nbsp;", " ").replace("&hellip;", "…")
        .replace(Regex("\\s+"), " ").trim()

    internal fun fmtCount(n: Long): String = when {
        n >= 100_000_000 -> String.format(Locale.CHINA, "%.1f亿", n / 1e8)
        n >= 10_000 -> String.format(Locale.CHINA, "%.1f万", n / 1e4)
        else -> n.toString()
    }

    internal fun fmtDuration(sec: Long): String {
        if (sec <= 0) return ""
        val h = sec / 3600; val m = (sec % 3600) / 60; val s = sec % 60
        return if (h > 0) String.format(Locale.CHINA, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.CHINA, "%d:%02d", m, s)
    }

    private fun fmtDate(epochSec: Long): String =
        if (epochSec <= 0) ""
        else SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
            .format(Date(epochSec * 1000))

    // ---------- 搜索：有公开接口的平台直连 ----------
    fun search(query: String, fetch: PlatformFetch): Result? {
        val platform = intentOf(query) ?: return null
        val kw = keywordOf(query, platform)
        if (kw.isBlank()) return null
        return try {
            when (platform) {
                "bilibili" -> fetch(
                    "https://api.bilibili.com/x/web-interface/search/type" +
                        "?search_type=video&keyword=" + enc(kw) + "&page=1")
                    .let { (code, body) ->
                        if (code in 200..299) parseBilibiliSearch(body, kw)
                        else null
                    }?.let { Result(it, "B站公开接口") }
                "youtube" -> youtubeSearch(kw, fetch)
                "reddit" -> fetch(
                    "https://www.reddit.com/search.json?limit=8&sort=relevance&q=" +
                        enc(kw)).let { (code, body) ->
                    if (code in 200..299) parseRedditSearch(body, kw) else null
                }?.let { Result(it, "Reddit 公开接口") }
                "github" -> fetch(
                    "https://api.github.com/search/repositories?per_page=8&q=" +
                        enc(kw)).let { (code, body) ->
                    if (code in 200..299) parseGithubSearch(body, kw) else null
                }?.let { Result(it, "GitHub 公开接口") }
                else -> null // 小红书/知乎/微博/抖音/X：无公开搜索接口，走 site: 限定
            }
        } catch (e: Exception) {
            AppLog.swallowed("PlatformReach.search", e)
            null
        }
    }

    private fun youtubeSearch(kw: String, fetch: PlatformFetch): Result? {
        for (base in INVIDIOUS) {
            val (code, body) = fetch(
                base + "/api/v1/search?type=video&q=" + enc(kw))
            if (code in 200..299 && body.trimStart().startsWith("[")) {
                parseYoutubeSearch(body, kw)?.let {
                    return Result(it, "YouTube（Invidious 公开实例）")
                }
            }
        }
        return null
    }

    // ---------- 读链接：平台链接直连拿正文 ----------
    fun read(url: String, fetch: PlatformFetch): Result? {
        return try {
            when (platformOf(url)) {
                "bilibili" -> bilibiliRead(url, fetch)
                "youtube" -> youtubeRead(url, fetch)
                "reddit" -> redditRead(url, fetch)
                "github" -> githubRead(url, fetch)
                "x" -> xRead(url, fetch)
                else -> if (looksFeedUrl(url)) rssRead(url, fetch) else null
            }
        } catch (e: Exception) {
            AppLog.swallowed("PlatformReach.read", e)
            null
        }
    }

    internal fun bilibiliId(url: String): String? =
        Regex("BV[0-9A-Za-z]{10}").find(url)?.value
            ?: Regex("/video/av(\\d+)").find(url)?.groupValues?.get(1)
                ?.let { "av$it" }

    private fun bilibiliRead(url: String, fetch: PlatformFetch): Result? {
        val id = bilibiliId(url) ?: return null
        val api = if (id.startsWith("av"))
            "https://api.bilibili.com/x/web-interface/view?aid=" +
                id.removePrefix("av")
        else "https://api.bilibili.com/x/web-interface/view?bvid=$id"
        val (code, body) = fetch(api)
        if (code !in 200..299) return null
        return parseBilibiliView(body)?.let { Result(it, "B站公开接口") }
    }

    internal fun youtubeId(url: String): String? =
        Regex("[?&]v=([0-9A-Za-z_-]{11})").find(url)?.groupValues?.get(1)
            ?: Regex("youtu\\.be/([0-9A-Za-z_-]{11})").find(url)
                ?.groupValues?.get(1)
            ?: Regex("/(?:shorts|live|embed)/([0-9A-Za-z_-]{11})")
                .find(url)?.groupValues?.get(1)

    private fun youtubeRead(url: String, fetch: PlatformFetch): Result? {
        val id = youtubeId(url) ?: return null
        for (base in INVIDIOUS) {
            val (code, body) = fetch(base + "/api/v1/videos/$id")
            if (code in 200..299 && body.trimStart().startsWith("{")) {
                parseYoutubeVideo(body, id)?.let {
                    return Result(it, "YouTube（Invidious 公开实例）")
                }
            }
        }
        val (code, body) = fetch(
            "https://www.youtube.com/oembed?format=json&url=" +
                enc("https://www.youtube.com/watch?v=$id"))
        if (code !in 200..299) return null
        val (title, author) = parseOembed(body) ?: return null
        return Result(
            "YouTube 视频：$title\n作者：$author\n" +
                "https://www.youtube.com/watch?v=$id" +
                "\n（简介接口未通，只拿到标题作者；要细看可打开链接）",
            "YouTube oEmbed")
    }

    private fun redditRead(url: String, fetch: PlatformFetch): Result? {
        val cleanUrl = url.substringBefore('?').substringBefore('#')
            .trimEnd('/')
        if ("/comments/" !in cleanUrl && "/r/" !in cleanUrl) return null
        val (code, body) = fetch("$cleanUrl.json?limit=8&raw_json=1")
        if (code !in 200..299) return null
        val text = if ("/comments/" in cleanUrl) parseRedditPost(body)
        else parseRedditSearch(body, cleanUrl.substringAfterLast("/r/"))
        return text?.let { Result(it, "Reddit 公开接口") }
    }

    internal fun githubPath(url: String): List<String> = try {
        URI(url).path.orEmpty().trim('/').split('/')
            .filter { it.isNotBlank() }
    } catch (e: Exception) {
        AppLog.swallowed("PlatformReach.githubPath", e)
        emptyList()
    }

    private fun githubRead(url: String, fetch: PlatformFetch): Result? {
        val seg = githubPath(url)
        if (seg.size < 2) return null
        val owner = seg[0]; val repo = seg[1].removeSuffix(".git")
        if (seg.size >= 4 && (seg[2] == "issues" || seg[2] == "pull") &&
            seg[3].all { it.isDigit() }) {
            val (code, body) = fetch(
                "https://api.github.com/repos/$owner/$repo/issues/${seg[3]}")
            if (code !in 200..299) return null
            return parseGithubIssue(body)?.let {
                Result(it, "GitHub 公开接口")
            }
        }
        if (seg.size > 2) return null // 文件/目录页落回原漏斗读 raw
        val (code, body) = fetch("https://api.github.com/repos/$owner/$repo")
        if (code !in 200..299) return null
        val head = parseGithubRepo(body) ?: return null
        val (rCode, readme) = fetch(
            "https://raw.githubusercontent.com/$owner/$repo/HEAD/README.md")
        val text = if (rCode in 200..299 && readme.isNotBlank())
            head + "\n\n【README】\n" + readme.trim()
        else head
        return Result(text, "GitHub 公开接口")
    }

    private fun xRead(url: String, fetch: PlatformFetch): Result? {
        if ("/status/" !in url) return null
        val (code, body) = fetch(
            "https://publish.twitter.com/oembed?omit_script=true&url=" +
                enc(url.substringBefore('?')))
        if (code !in 200..299) return null
        val root = JSONObject(body)
        val html = root.optString("html")
        val author = root.optString("author_name")
        val text = clean(html)
        if (text.isBlank()) return null
        return Result("X 帖子（$author）：\n$text\n$url", "X oEmbed")
    }

    internal fun looksFeedUrl(url: String): Boolean {
        val u = url.lowercase().substringBefore('?')
        return u.endsWith(".xml") || u.endsWith("/feed") ||
            u.endsWith("/rss") || u.endsWith("/atom") ||
            "/feed/" in u || "rss" in u.substringAfterLast('/')
    }

    private fun rssRead(url: String, fetch: PlatformFetch): Result? {
        val (code, body) = fetch(url)
        if (code !in 200..299) return null
        return parseFeed(body)?.let { Result(it, "RSS/Atom 订阅源") }
    }

    // ---------- 解析（纯函数，单测覆盖） ----------
    internal fun parseBilibiliSearch(json: String, kw: String): String? {
        val root = JSONObject(json)
        if (root.optInt("code", -1) != 0) return null
        val items = root.optJSONObject("data")?.optJSONArray("result")
            ?: return null
        val sb = StringBuilder("B站搜索「$kw」：\n")
        var n = 0
        for (i in 0 until minOf(items.length(), 8)) {
            val it = items.optJSONObject(i) ?: continue
            val title = clean(it.optString("title"))
            val bvid = it.optString("bvid")
            if (title.isBlank() || bvid.isBlank()) continue
            n++
            sb.append("\n[").append(n).append("] ").append(title)
            val meta = listOf(
                it.optString("author").takeIf { a -> a.isNotBlank() }
                    ?.let { a -> "UP主 $a" },
                it.optLong("play").takeIf { p -> p > 0 }
                    ?.let { p -> "播放 " + fmtCount(p) },
                it.optString("duration").takeIf { d -> d.isNotBlank() },
                fmtDate(it.optLong("pubdate")).takeIf { d -> d.isNotBlank() }
            ).filterNotNull()
            if (meta.isNotEmpty())
                sb.append("\n").append(meta.joinToString(" · "))
            clean(it.optString("description")).takeIf { d -> d.isNotBlank() }
                ?.let { d -> sb.append("\n").append(d.take(160)) }
            sb.append("\nhttps://www.bilibili.com/video/").append(bvid)
                .append("\n")
        }
        return if (n == 0) null else sb.toString().trim()
    }

    internal fun parseBilibiliView(json: String): String? {
        val root = JSONObject(json)
        if (root.optInt("code", -1) != 0) return null
        val d = root.optJSONObject("data") ?: return null
        val title = clean(d.optString("title"))
        if (title.isBlank()) return null
        val stat = d.optJSONObject("stat")
        val sb = StringBuilder("B站视频：").append(title)
        d.optJSONObject("owner")?.optString("name")
            ?.takeIf { it.isNotBlank() }
            ?.let { sb.append("\nUP主：").append(it) }
        val meta = listOf(
            fmtDuration(d.optLong("duration")).takeIf { it.isNotBlank() }
                ?.let { "时长 $it" },
            stat?.optLong("view")?.takeIf { it > 0 }
                ?.let { "播放 " + fmtCount(it) },
            stat?.optLong("like")?.takeIf { it > 0 }
                ?.let { "点赞 " + fmtCount(it) },
            stat?.optLong("coin")?.takeIf { it > 0 }
                ?.let { "投币 " + fmtCount(it) },
            stat?.optLong("favorite")?.takeIf { it > 0 }
                ?.let { "收藏 " + fmtCount(it) },
            fmtDate(d.optLong("pubdate")).takeIf { it.isNotBlank() }
        ).filterNotNull()
        if (meta.isNotEmpty()) sb.append("\n").append(meta.joinToString(" · "))
        clean(d.optString("desc")).takeIf { it.isNotBlank() }
            ?.let { sb.append("\n简介：").append(it.take(2000)) }
        d.optString("bvid").takeIf { it.isNotBlank() }
            ?.let { sb.append("\nhttps://www.bilibili.com/video/").append(it) }
        return sb.toString()
    }

    internal fun parseYoutubeSearch(json: String, kw: String): String? {
        val items = JSONArray(json)
        val sb = StringBuilder("YouTube 搜索「$kw」：\n")
        var n = 0
        for (i in 0 until items.length()) {
            if (n >= 8) break
            val it = items.optJSONObject(i) ?: continue
            if (it.optString("type") != "video") continue
            val title = clean(it.optString("title"))
            val id = it.optString("videoId")
            if (title.isBlank() || id.isBlank()) continue
            n++
            sb.append("\n[").append(n).append("] ").append(title)
            val meta = listOf(
                it.optString("author").takeIf { a -> a.isNotBlank() },
                it.optLong("viewCount").takeIf { v -> v > 0 }
                    ?.let { v -> "播放 " + fmtCount(v) },
                fmtDuration(it.optLong("lengthSeconds"))
                    .takeIf { d -> d.isNotBlank() },
                it.optString("publishedText").takeIf { p -> p.isNotBlank() }
            ).filterNotNull()
            if (meta.isNotEmpty())
                sb.append("\n").append(meta.joinToString(" · "))
            clean(it.optString("description")).takeIf { d -> d.isNotBlank() }
                ?.let { d -> sb.append("\n").append(d.take(160)) }
            sb.append("\nhttps://www.youtube.com/watch?v=").append(id)
                .append("\n")
        }
        return if (n == 0) null else sb.toString().trim()
    }

    internal fun parseYoutubeVideo(json: String, id: String): String? {
        val d = JSONObject(json)
        val title = clean(d.optString("title"))
        if (title.isBlank()) return null
        val sb = StringBuilder("YouTube 视频：").append(title)
        d.optString("author").takeIf { it.isNotBlank() }
            ?.let { sb.append("\n作者：").append(it) }
        val meta = listOf(
            fmtDuration(d.optLong("lengthSeconds")).takeIf { it.isNotBlank() }
                ?.let { "时长 $it" },
            d.optLong("viewCount").takeIf { it > 0 }
                ?.let { "播放 " + fmtCount(it) },
            d.optLong("likeCount").takeIf { it > 0 }
                ?.let { "点赞 " + fmtCount(it) },
            d.optString("publishedText").takeIf { it.isNotBlank() }
        ).filterNotNull()
        if (meta.isNotEmpty()) sb.append("\n").append(meta.joinToString(" · "))
        clean(d.optString("description")).takeIf { it.isNotBlank() }
            ?.let { sb.append("\n简介：").append(it.take(3000)) }
        sb.append("\nhttps://www.youtube.com/watch?v=").append(id)
        return sb.toString()
    }

    internal fun parseOembed(json: String): Pair<String, String>? {
        val root = JSONObject(json)
        val title = clean(root.optString("title"))
        if (title.isBlank()) return null
        return title to root.optString("author_name")
    }

    internal fun parseRedditSearch(json: String, kw: String): String? {
        val children = JSONObject(json).optJSONObject("data")
            ?.optJSONArray("children") ?: return null
        val sb = StringBuilder("Reddit 搜索「$kw」：\n")
        var n = 0
        for (i in 0 until minOf(children.length(), 8)) {
            val d = children.optJSONObject(i)?.optJSONObject("data")
                ?: continue
            val title = clean(d.optString("title"))
            if (title.isBlank()) continue
            n++
            sb.append("\n[").append(n).append("] ").append(title)
            val meta = listOf(
                d.optString("subreddit_name_prefixed")
                    .takeIf { it.isNotBlank() },
                d.optLong("score").takeIf { it != 0L }
                    ?.let { "赞 " + fmtCount(it) },
                d.optLong("num_comments").takeIf { it > 0 }
                    ?.let { "评论 " + fmtCount(it) }
            ).filterNotNull()
            if (meta.isNotEmpty())
                sb.append("\n").append(meta.joinToString(" · "))
            clean(d.optString("selftext")).takeIf { it.isNotBlank() }
                ?.let { sb.append("\n").append(it.take(200)) }
            d.optString("permalink").takeIf { it.isNotBlank() }
                ?.let { sb.append("\nhttps://www.reddit.com").append(it) }
            sb.append("\n")
        }
        return if (n == 0) null else sb.toString().trim()
    }

    internal fun parseRedditPost(json: String): String? {
        val listings = JSONArray(json)
        val post = listings.optJSONObject(0)?.optJSONObject("data")
            ?.optJSONArray("children")?.optJSONObject(0)
            ?.optJSONObject("data") ?: return null
        val title = clean(post.optString("title"))
        if (title.isBlank()) return null
        val sb = StringBuilder("Reddit 帖子：").append(title)
        val meta = listOf(
            post.optString("subreddit_name_prefixed")
                .takeIf { it.isNotBlank() },
            post.optString("author").takeIf { it.isNotBlank() }
                ?.let { "作者 $it" },
            post.optLong("score").takeIf { it != 0L }
                ?.let { "赞 " + fmtCount(it) }
        ).filterNotNull()
        if (meta.isNotEmpty()) sb.append("\n").append(meta.joinToString(" · "))
        clean(post.optString("selftext")).takeIf { it.isNotBlank() }
            ?.let { sb.append("\n").append(it.take(4000)) }
        val comments = listings.optJSONObject(1)?.optJSONObject("data")
            ?.optJSONArray("children")
        if (comments != null) {
            var shown = 0
            for (i in 0 until comments.length()) {
                if (shown >= 5) break
                val c = comments.optJSONObject(i)?.optJSONObject("data")
                    ?: continue
                val body = clean(c.optString("body"))
                if (body.isBlank() || body == "[deleted]" ||
                    body == "[removed]") continue
                if (shown == 0) sb.append("\n\n【热门评论】")
                shown++
                sb.append("\n- ").append(c.optString("author"))
                    .append("：").append(body.take(300))
            }
        }
        post.optString("permalink").takeIf { it.isNotBlank() }
            ?.let { sb.append("\nhttps://www.reddit.com").append(it) }
        return sb.toString()
    }

    internal fun parseGithubSearch(json: String, kw: String): String? {
        val items = JSONObject(json).optJSONArray("items") ?: return null
        val sb = StringBuilder("GitHub 搜索「$kw」：\n")
        var n = 0
        for (i in 0 until minOf(items.length(), 8)) {
            val it = items.optJSONObject(i) ?: continue
            val name = it.optString("full_name")
            if (name.isBlank()) continue
            n++
            sb.append("\n[").append(n).append("] ").append(name)
            val meta = listOf(
                it.optLong("stargazers_count").takeIf { s -> s > 0 }
                    ?.let { s -> "★ " + fmtCount(s) },
                it.optString("language").takeIf { l -> l.isNotBlank() },
                it.optString("updated_at").take(10)
                    .takeIf { u -> u.isNotBlank() }?.let { u -> "更新 $u" }
            ).filterNotNull()
            if (meta.isNotEmpty())
                sb.append("（").append(meta.joinToString(" · ")).append("）")
            clean(it.optString("description")).takeIf { d -> d.isNotBlank() }
                ?.let { d -> sb.append("\n").append(d.take(200)) }
            sb.append("\n").append(it.optString("html_url")).append("\n")
        }
        return if (n == 0) null else sb.toString().trim()
    }

    internal fun parseGithubRepo(json: String): String? {
        val d = JSONObject(json)
        val name = d.optString("full_name")
        if (name.isBlank()) return null
        val sb = StringBuilder("GitHub 仓库：").append(name)
        clean(d.optString("description")).takeIf { it.isNotBlank() }
            ?.let { sb.append("\n").append(it) }
        val meta = listOf(
            d.optLong("stargazers_count").takeIf { it > 0 }
                ?.let { "★ " + fmtCount(it) },
            d.optLong("forks_count").takeIf { it > 0 }
                ?.let { "Fork " + fmtCount(it) },
            d.optString("language").takeIf { it.isNotBlank() },
            d.optJSONObject("license")?.optString("spdx_id")
                ?.takeIf { it.isNotBlank() && it != "NOASSERTION" },
            d.optString("pushed_at").take(10).takeIf { it.isNotBlank() }
                ?.let { "最近推送 $it" }
        ).filterNotNull()
        if (meta.isNotEmpty()) sb.append("\n").append(meta.joinToString(" · "))
        sb.append("\n").append(d.optString("html_url"))
        return sb.toString()
    }

    internal fun parseGithubIssue(json: String): String? {
        val d = JSONObject(json)
        val title = clean(d.optString("title"))
        if (title.isBlank()) return null
        val kind = if (d.has("pull_request")) "PR" else "Issue"
        val sb = StringBuilder("GitHub ").append(kind).append(" #")
            .append(d.optInt("number")).append("：").append(title)
        val meta = listOf(
            d.optString("state").takeIf { it.isNotBlank() },
            d.optJSONObject("user")?.optString("login")
                ?.takeIf { it.isNotBlank() }?.let { "作者 $it" },
            d.optLong("comments").takeIf { it > 0 }
                ?.let { "评论 " + fmtCount(it) }
        ).filterNotNull()
        if (meta.isNotEmpty()) sb.append("\n").append(meta.joinToString(" · "))
        clean(d.optString("body")).takeIf { it.isNotBlank() }
            ?.let { sb.append("\n").append(it.take(4000)) }
        sb.append("\n").append(d.optString("html_url"))
        return sb.toString()
    }

    internal fun parseFeed(xml: String): String? {
        val head = xml.take(2000).lowercase()
        if ("<rss" !in head && "<feed" !in head && "<rdf" !in head)
            return null
        fun tag(block: String, name: String): String {
            val m = Regex(
                "(?is)<$name(?:\\s[^>]*)?>(.*?)</$name>").find(block)
                ?: return ""
            return clean(m.groupValues[1]
                .removePrefix("<![CDATA[").removeSuffix("]]>"))
        }
        fun linkOf(block: String): String {
            val plain = tag(block, "link")
            if (plain.startsWith("http")) return plain
            return Regex("(?is)<link[^>]*href=\"([^\"]+)\"")
                .find(block)?.groupValues?.get(1).orEmpty()
        }
        val channelTitle = tag(xml.substringBefore("<item")
            .substringBefore("<entry"), "title")
        val blocks = Regex("(?is)<(item|entry)(?:\\s[^>]*)?>(.*?)</\\1>")
            .findAll(xml).map { it.groupValues[2] }.take(10).toList()
        if (blocks.isEmpty()) return null
        val sb = StringBuilder(
            if (channelTitle.isNotBlank()) "订阅源「$channelTitle」最新：\n"
            else "订阅源最新：\n")
        var n = 0
        for (b in blocks) {
            val title = tag(b, "title")
            if (title.isBlank()) continue
            n++
            sb.append("\n[").append(n).append("] ").append(title)
            val date = tag(b, "pubDate").ifBlank { tag(b, "updated") }
                .ifBlank { tag(b, "published") }
            if (date.isNotBlank()) sb.append("\n").append(date.take(25))
            val desc = tag(b, "description").ifBlank { tag(b, "summary") }
            if (desc.isNotBlank()) sb.append("\n").append(desc.take(200))
            linkOf(b).takeIf { it.isNotBlank() }
                ?.let { sb.append("\n").append(it) }
            sb.append("\n")
        }
        return if (n == 0) null else sb.toString().trim()
    }
}
