package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.ErrorText
import com.xlm.aperiolite.core.SharedHttp
import android.content.Context
import android.net.Uri
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.Store
import org.json.JSONArray
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

// 全插件共用一个 OkHttp：连接池复用，搜索/读链接/GitHub 不再每次新建连接
internal val sharedHttp: OkHttpClient by lazy {
    SharedHttp.base.newBuilder().connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS).build()
}
internal var searchCache: Pair<String, Pair<Long, String>>? = null
// 朗读工具的 TTS 引擎引用：不留住会被回收，念一半就没声；念完自关
@Volatile
internal var readAloudTts: android.speech.tts.TextToSpeech? = null

/**
 * 朗读串行闸：两次朗读并发时以前各关各的引擎、互相
 * 覆盖 readAloudTts 引用，先念的被后念的掐掉还可能
 * 关错引擎。启动段（关旧→建新→等开始确认）与念完/
 * 出错回调的关引擎+清引用都过同一把锁，一次只放行
 * 一段；回调先放行 latch 再等锁，持锁方等确认不会
 * 与回调互等死锁。
 */
internal object ReadAloudTtsGate {
    @PublishedApi internal val lock = Any()
    inline fun <T> serial(block: () -> T): T =
        synchronized(lock, block)
}
internal var appLabelCache: Pair<Long, List<String>>? = null

/**
 * GitHub 查询目标归一。以前只认 owner / owner/repo，用户发完整链接
 * （github.com/owner/repo、带 tree/blob/issues 路径和锚点、
 * api.github.com、raw 直链）时整串被拼进 API 路径，必然 404，
 * 还假报「没查到」。这里先把各种形态认成 API 路径或 raw 地址。
 * apiPath/rawUrl 都空 = 认出了但查不了，note 明说原因。
 */
private data class GithubTarget(
    val apiPath: String, val rawUrl: String = "",
    val label: String, val note: String = ""
)

private val githubLinkRegex = Regex(
    "(?i)(?:https?://)?(?:www\\.)?(?:api\\.github\\.com|" +
        "raw\\.githubusercontent\\.com|gist\\.github\\.com|github\\.com)" +
        "/[^\\s，。；、）)】》\"'<>]+")

internal fun githubLinkIn(text: String): Boolean =
    githubLinkRegex.containsMatchIn(text)

private fun githubSeg(s: String): String = URLEncoder.encode(s, "UTF-8")
    .replace("+", "%20")

private fun githubRepoTarget(owner: String, repo: String,
                             note: String = ""): GithubTarget {
    val r = repo.removeSuffix(".git")
    return GithubTarget("repos/" + githubSeg(owner) + "/" + githubSeg(r),
        label = owner + "/" + r, note = note)
}

private fun githubTargetFromUrl(url: String): GithubTarget? {
    val noScheme = url.replace(cachedRegexBuiltinPlugins32, "")
        .replace(cachedRegexBuiltinPlugins33, "")
    val host = noScheme.substringBefore('/').lowercase()
    val path = noScheme.substringAfter('/', "")
        .substringBefore('#').substringBefore('?')
    val seg = path.split('/').filter { it.isNotEmpty() }.map {
        runCatching { Uri.decode(it) }.getOrDefault(it)
    }
    if (seg.isEmpty()) return GithubTarget("", label = host,
        note = "这只是 GitHub 首页链接，没有具体用户或仓库，未查询。" +
            "发仓库链接、owner/repo 或用户名就能查")
    return when (host) {
        // api.github.com 的路径原样查（repos/users/issues 等都行）
        "api.github.com" -> GithubTarget(
            seg.joinToString("/") { githubSeg(it) },
            label = "api.github.com/" + seg.joinToString("/"))
        // raw 直链：owner/repo/分支/文件路径，读文件正文摘录
        "raw.githubusercontent.com" -> if (seg.size >= 4) GithubTarget("",
            rawUrl = "https://raw.githubusercontent.com/" +
                seg.joinToString("/") { githubSeg(it) },
            label = seg[0] + "/" + seg[1] + " 文件 " +
                seg.drop(3).joinToString("/"))
        else if (seg.size >= 2) githubRepoTarget(seg[0], seg[1],
            "链接没指到具体文件，下面是仓库概况")
        else GithubTarget("users/" + githubSeg(seg[0]), label = seg[0])
        "gist.github.com" -> {
            val last = seg.last()
            if (seg.size >= 2 || cachedRegexBuiltinPlugins34.matches(last))
                GithubTarget("gists/" + githubSeg(last),
                    label = "Gist " + last.take(12))
            else GithubTarget("users/" + githubSeg(seg[0]) + "/gists",
                label = seg[0] + " 的 Gist 列表")
        }
        else -> { // github.com
            // orgs/<名>、users/<名> 是组织/用户页，不是 owner/repo
            if ((seg[0] == "orgs" || seg[0] == "users") && seg.size >= 2) {
                val kind = if (seg[0] == "orgs") "orgs/" else "users/"
                return GithubTarget(kind + githubSeg(seg[1]),
                    label = seg[1])
            }
            // 站内功能页不是用户名/仓库，别拿去查假报没查到
            val reserved = setOf("settings", "login", "logout",
                "explore", "search", "notifications", "marketplace",
                "topics", "trending", "features", "pricing", "about",
                "join", "new", "codespaces", "sponsors", "collections",
                "events", "issues", "pulls", "dashboard")
            if (seg[0].lowercase() in reserved) return GithubTarget("",
                label = "github.com/" + seg.joinToString("/"),
                note = "这是 GitHub 站内页面（" + seg[0] +
                    "），不是用户或仓库，未查询。" +
                    "发仓库链接、owner/repo 或用户名就能查")
            if (seg.size == 1) {
                return GithubTarget("users/" + githubSeg(seg[0]),
                    label = seg[0])
            }
            val owner = seg[0]; val repo = seg[1].removeSuffix(".git")
            val rest = seg.drop(2)
            val base = "repos/" + githubSeg(owner) + "/" + githubSeg(repo)
            val label = owner + "/" + repo
            when (rest.firstOrNull()) {
                null -> githubRepoTarget(owner, repo)
                "issues" -> if (rest.size >= 2 &&
                    rest[1].all { it.isDigit() })
                    GithubTarget(base + "/issues/" + rest[1],
                        label = label + " 问题 #" + rest[1])
                else GithubTarget(base + "/issues?state=open&per_page=5",
                    label = label + " 未关闭问题")
                "pull" -> if (rest.size >= 2 &&
                    rest[1].all { it.isDigit() })
                    GithubTarget(base + "/pulls/" + rest[1],
                        label = label + " 合并请求 #" + rest[1])
                else githubRepoTarget(owner, repo,
                    "链接没指到具体合并请求，下面是仓库概况")
                "pulls" -> GithubTarget(
                    base + "/pulls?state=open&per_page=5",
                    label = label + " 未合并的合并请求")
                "releases" -> if (rest.size >= 3 && rest[1] == "tag")
                    GithubTarget(base + "/releases/tags/" +
                        rest.drop(2).joinToString("/") { githubSeg(it) },
                        label = label + " 发布 " +
                            rest.drop(2).joinToString("/"))
                else GithubTarget(base + "/releases?per_page=5",
                    label = label + " 最近发布")
                "commit", "commits" -> if (rest.size >= 2)
                    GithubTarget(base + "/commits/" + githubSeg(rest[1]),
                        label = label + " 提交 " + rest[1].take(12))
                else githubRepoTarget(owner, repo)
                // blob/raw 指向具体文件：转 raw 直链读正文
                "blob", "raw" -> if (rest.size >= 3) GithubTarget("",
                    rawUrl = "https://raw.githubusercontent.com/" +
                        githubSeg(owner) + "/" + githubSeg(repo) + "/" +
                        rest.drop(1).joinToString("/") { githubSeg(it) },
                    label = label + " 文件 " +
                        rest.drop(2).joinToString("/"))
                else githubRepoTarget(owner, repo,
                    "链接没指到具体文件，下面是仓库概况")
                "tree" -> if (rest.size >= 2) {
                    val branch = rest[1]
                    val subPath = rest.drop(2).joinToString("/") { githubSeg(it) }
                    val pathPart = if (subPath.isNotEmpty()) "/$subPath" else ""
                    GithubTarget(
                        base + "/contents" + pathPart + "?ref=" + githubSeg(branch),
                        label = label + " 目录 " + (if (rest.size > 2) rest.drop(2).joinToString("/") else "(根目录)") + " [" + branch + "]"
                    )
                } else GithubTarget(base + "/contents", label = label + " 根目录")
                "actions" -> GithubTarget(
                    base + "/actions/runs?per_page=8",
                    label = label + " Actions 构建记录"
                )
                // wiki/stargazers 等子页：查仓库概况并明说
                else -> githubRepoTarget(owner, repo,
                    "链接指向仓库子页「" + rest[0] +
                        "」，下面是仓库概况")
            }
        }
    }
}

private fun githubTarget(rawText: String): GithubTarget? {
    var t = rawText.trim()
    // 模型参数没走 text/query 字段时可能是 JSON 原文：抽里面字段
    if (t.startsWith("{")) {
        fun field(k: String) = Regex(
            "\"" + k + "\"\\s*:\\s*\"([^\"]*)\"")
            .find(t)?.groupValues?.get(1)?.trim().orEmpty()
        val owner = field("owner")
        val repo = field("repo").ifEmpty { field("repository") }
        val user = field("username").ifEmpty { field("user") }
        t = listOf(field("url"), field("query"), field("text"),
            field("input")).firstOrNull { it.isNotEmpty() }
            ?: when {
                owner.isNotEmpty() && repo.isNotEmpty() ->
                    owner + "/" + repo
                user.isNotEmpty() -> user
                owner.isNotEmpty() -> owner
                else -> t
            }
    }
    // 一句话里带链接就抽链接（带不带 https:// 都认），
    // 句尾标点不算链接的一部分
    val url = githubLinkRegex.find(t)?.value
        ?.trimEnd('.', ',', ';', '。', '，', '；', '、', ')', '）')
    if (url != null) return githubTargetFromUrl(url)
    // 不是链接：剥触发词后认 owner、owner/repo、@owner
    var q = t
    listOf("GitHub查询", "github查询", "GitHub查", "github查",
        "查询", "查一下", "查查", "看一下", "看看")
        .forEach { q = q.replace(it, " ", ignoreCase = true) }
    q = q.trim().trim('：', ':', '，', ',', ' ', '。')
    val whole = cachedRegexBuiltinPlugins35
        .matchEntire(q)
    val m = whole ?: cachedRegexBuiltinPlugins36
        .find(q) ?: return null
    val owner = m.groupValues[1]
    val repo = m.groupValues.getOrElse(2) { "" }
    return if (repo.isNotEmpty()) githubRepoTarget(owner, repo)
    else GithubTarget("users/" + githubSeg(owner), label = owner)
}

/** GitHub 返回 JSON 摘成一句人话；认不出的形状给字段摘录，不编。 */
private fun githubSummarize(label: String, body: String): String {
    val trimmed = body.trim()
    if (trimmed.startsWith("[")) {
        val arr = runCatching { JSONArray(trimmed) }.getOrNull()
            ?: return label + "：返回看不懂，未汇总"
        if (arr.length() == 0) return label + "：暂无（列表是空的）"
        val firstObj = arr.optJSONObject(0)
        val isContentsList = firstObj != null && (firstObj.optString("type") == "file" || firstObj.optString("type") == "dir")
        if (isContentsList) {
            val lines = (0 until minOf(arr.length(), 30)).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val kind = if (o.optString("type") == "dir") "[目录]" else "[文件]"
                val sizeStr = if (o.optString("type") == "file") {
                    val b = o.optLong("size", 0L)
                    if (b >= 1024) " (" + String.format("%.1f", b / 1024.0) + " KB)" else " ($b B)"
                } else ""
                "$kind ${o.optString("name")}$sizeStr"
            }
            val more = if (arr.length() > 30) "\n…共 ${arr.length()} 项（仅显示前 30 项）" else ""
            return label + "（共 " + arr.length() + " 项）：\n" +
                lines.joinToString("\n").take(3000) + more
        }
        val lines = (0 until minOf(arr.length(), 5)).map { i ->
            val o = arr.optJSONObject(i)
            if (o == null) arr.optString(i).take(120)
            else listOf(o.optString("full_name"), o.optString("title"),
                o.optString("tag_name"), o.optString("name"),
                o.optString("login")).firstOrNull { it.isNotEmpty() }
                .orEmpty().ifEmpty { "（无标题）" } +
                o.optString("state").let {
                    if (it.isEmpty()) "" else "（" + it + "）" } +
                o.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        }
        return label + "（本页 " + arr.length() + " 条）：\n" +
            lines.joinToString("\n").take(2000)
    }
    val j = runCatching { JSONObject(trimmed) }.getOrNull()
        ?: return label + "：\n" + trimmed.take(1500)
    val out = when {
        // GitHub Actions 运行记录
        j.has("workflow_runs") -> {
            val runs = j.optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) label + "：暂无 Actions 运行记录"
            else {
                val lines = (0 until minOf(runs.length(), 8)).mapNotNull { i ->
                    val r = runs.optJSONObject(i) ?: return@mapNotNull null
                    val wf = r.optString("name").ifBlank { "Workflow" }
                    val status = r.optString("status")
                    val concl = r.optString("conclusion")
                    val badge = when {
                        concl == "success" -> "✓ 成功"
                        concl == "failure" -> "✗ 失败"
                        concl == "cancelled" -> "○ 已取消"
                        status == "in_progress" || status == "queued" -> "⋯ $status"
                        else -> concl.ifBlank { status }.ifBlank { "未知" }
                    }
                    val branch = r.optString("head_branch")
                    val sha = r.optString("head_sha").take(7)
                    val at = r.optString("created_at").substringBefore('T')
                    val url = r.optString("html_url")
                    "• $wf [$badge] · $branch@$sha · $at" + (if (url.isNotEmpty()) "\n  $url" else "")
                }
                label + "（最近 " + lines.size + " 次）：\n" + lines.joinToString("\n")
            }
        }
        // 仓库
        j.has("stargazers_count") && j.optString("full_name")
            .isNotEmpty() -> j.optString("full_name") + "：" +
            j.optString("description").ifEmpty { "无简介" } +
            "，星 " + j.optInt("stargazers_count") +
            "，复刻 " + j.optInt("forks_count") +
            "，语言 " + j.optString("language").ifEmpty { "未标" } +
            "，未关闭问题 " + j.optInt("open_issues_count") +
            (if (j.optBoolean("archived")) "，已归档" else "") +
            (if (j.optBoolean("private")) "，私有仓库" else "") +
            j.optString("updated_at").let {
                if (it.isEmpty()) "" else "，最近更新 " +
                    it.substringBefore('T') } +
            j.optString("html_url").let {
                if (it.isEmpty()) "" else "\n" + it }
        // 用户/组织
        j.optString("login").isNotEmpty() &&
            (j.has("public_repos") || j.has("followers")) ->
            j.optString("login") +
                j.optString("name").let {
                    if (it.isEmpty()) "" else "（" + it + "）" } + "：" +
                j.optString("bio").let {
                    if (it.isEmpty()) "" else it.take(200) + "，" } +
                "公开仓库 " + j.optInt("public_repos") +
                " 个，关注者 " + j.optInt("followers") + " 人" +
                j.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        // 发布
        j.optString("tag_name").isNotEmpty() -> label + "：" +
            j.optString("name").ifEmpty { j.optString("tag_name") } +
            j.optString("published_at").let {
                if (it.isEmpty()) "" else "，发布于 " +
                    it.substringBefore('T') } +
            j.optString("body").let {
                if (it.isBlank()) "" else "\n" + it.trim().take(600) } +
            j.optString("html_url").let {
                if (it.isEmpty()) "" else "\n" + it }
        // 问题/合并请求
        j.optString("title").isNotEmpty() &&
            j.optString("state").isNotEmpty() -> label + "：" +
            j.optString("title") + "（" + j.optString("state") +
            (if (j.optString("merged_at").isNotEmpty()) "，已合并"
            else "") + "，评论 " + j.optInt("comments") + " 条）" +
            j.optString("body").let {
                if (it.isBlank()) "" else "\n" + it.trim().take(600) } +
            j.optString("html_url").let {
                if (it.isEmpty()) "" else "\n" + it }
        // 提交
        j.optString("sha").isNotEmpty() &&
            j.optJSONObject("commit") != null -> {
            val c = j.optJSONObject("commit")
            label + "：" + c?.optString("message").orEmpty()
                .lineSequence().firstOrNull().orEmpty().take(200) +
                j.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        }
        // Gist
        j.optJSONObject("files") != null -> {
            val files = j.optJSONObject("files")
            val names = mutableListOf<String>()
            val keys = files?.keys()
            if (keys != null) while (keys.hasNext()) names += keys.next()
            label + "：" + j.optString("description")
                .ifEmpty { "无简介" } + "，文件 " +
                names.take(10).joinToString("、") +
                j.optString("html_url").let {
                    if (it.isEmpty()) "" else "\n" + it }
        }
        else -> label + "：" + listOf("full_name", "name", "title",
            "login", "description", "message")
            .map { j.optString(it) }.filter { it.isNotEmpty() }
            .distinct().joinToString("，").take(800)
            .ifEmpty { trimmed.take(800) }
    }
    return out.take(4000)
}

internal fun githubQuery(ctx: Context, text: String): ToolResult {
    val target = githubTarget(text) ?: return ToolResult(false,
        "没查成：没认出查谁，把 GitHub 链接、仓库名或用户名发我就行")
    if (target.apiPath.isEmpty() && target.rawUrl.isEmpty())
        return ToolResult(false, target.note.ifEmpty {
            "这个链接查不了，未查询" })
    val token = GithubConnector.currentAccessToken(ctx)
    val url = target.rawUrl.ifEmpty {
        "https://api.github.com/" + target.apiPath }
    return try {
        fun execute(auth: String): Triple<Int, String, String> {
            val builder = Request.Builder().url(url)
                .header("User-Agent", "Aperio")
                .header("Accept", "application/vnd.github+json")
            if (auth.isNotEmpty() && HostGuard.requireHttpsForKey(url, auth) &&
                HostGuard.hostMatches(url, "api.github.com", "raw.githubusercontent.com")) {
                builder.header("Authorization", "Bearer $auth")
            }
            return sharedHttp.newCall(builder.get().build()).execute().use { r ->
                Triple(r.code, SharedHttp.limitedTruncate(r, 512 * 1024),
                    r.header("X-RateLimit-Remaining").orEmpty())
            }
        }
        var (code, body, rateLeft) = execute(token)
        if (code == 401 && token.isNotEmpty() &&
            (target.apiPath.startsWith("repos/") ||
                target.rawUrl.startsWith("https://raw.githubusercontent.com/"))) {
            // 公开只读令牌失效时匿名重试一次；私有资源不伪装成可访问。
            val anonymous = execute("")
            code = anonymous.first
            body = anonymous.second
            rateLeft = anonymous.third
        }
        if (code !in 200..299) {
            val apiMsg = runCatching {
                JSONObject(body).optString("message")
            }.getOrDefault("").take(160)
            val reason = when {
                code == 404 -> "GitHub 上没找到「" + target.label +
                    "」（404）：不存在，或是私有仓库且当前令牌没权限"
                code == 401 -> "GitHub 令牌无效或已过期（401），" +
                    "去账号里重新填令牌；没填令牌查公开仓库不用令牌"
                code == 403 && rateLeft == "0" ->
                    "GitHub 接口限流了（403，额度用完），过一会儿再查" +
                        if (token.isEmpty())
                            "；填上 GitHub 令牌额度更高" else ""
                code == 403 -> "GitHub 拒绝访问（403）" +
                    if (apiMsg.isEmpty()) "" else "：" + apiMsg
                code == 429 -> "GitHub 请求太频繁（429），稍后再查"
                code in 500..599 -> "GitHub 服务端出错（" + code +
                    "），稍后再查，不是查的对象不存在"
                else -> "GitHub 查询失败（" + code + "）" +
                    if (apiMsg.isEmpty()) "" else "：" + apiMsg
            }
            ToolResult(false, reason)
        } else if (target.rawUrl.isNotEmpty()) {
            // raw 文件：二进制不硬读成乱码
            val ctrl = body.count { it.code < 9 || it.code in 14..31 }
            if (body.isNotEmpty() && ctrl > body.length / 20)
                ToolResult(false, target.label +
                    " 不是文本文件，没读正文（文件存在，链接能打开）")
            else ToolResult(true, target.label + " 正文摘录：\n" +
                body.take(3500) +
                if (body.length > 3500) "\n…（只摘前 3500 字）" else "")
        } else {
            val summary = githubSummarize(target.label, body)
            ToolResult(true,
                if (target.note.isEmpty()) summary
                else target.note + "\n" + summary)
        }
    } catch (e: Exception) {
        // 网络失败明说类别，不假报「没查到」
        val reason = when (e) {
            is java.net.UnknownHostException ->
                "域名解析不了，多半没网或 DNS（域名解析）被拦"
            is java.net.SocketTimeoutException ->
                "连接超时，网络太慢或 GitHub 连不上"
            is java.net.ConnectException -> "连不上 GitHub"
            is javax.net.ssl.SSLException ->
                "加密连接失败，检查网络/代理设置"
            else -> ErrorText.of(e, "未知错误")
        }
        ToolResult(false, "GitHub 查询失败：" + reason +
            "。没查到结果，不代表「" + target.label + "」不存在")
    }
}
