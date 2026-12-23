package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.Context
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.data.LogRedact
import okhttp3.Request
import org.json.JSONObject

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexSkillGithubInstall1 by lazy { Regex("([A-Za-z0-9][A-Za-z0-9_.-]*)/" +
                "([A-Za-z0-9][A-Za-z0-9_.-]*)") }

/**
 * 技能从 GitHub 安装（借鉴技能市场的「给链接就装」设计，
 * 只借设计不抄代码）：接受 GitHub 仓库链接 / blob 链接 /
 * raw 链接 / owner/repo 简写，下载 SKILL.md，走现有
 * parseSkillMarkdown 解析 + 技能自检，记录来源 URL 与
 * 内容 SHA-256 后存进现有 ap1_skills。不新增确认弹窗
 * （确认只留支付类），装完明说来源、哈希和自检提醒。
 *
 * 关于「现有 selfCheck」：CodePluginStore.selfCheck 查的是
 * JS 代码插件（必须有 exports.run 入口等），SKILL.md 是
 * 说明文档、不是代码，套上去必然误报。所以这里做同
 * 形状（errors/warnings）的技能自检 skillSelfCheck：
 * 名字/内容为空、内容过短是 errors 不装；说明缺失、
 * 疑似危险指令、含敏感串、与已有同名覆盖是 warnings，
 * 装但明说。
 */
object SkillGithubInstall {
    /** 与本地导入 SKILL.md 相同的大小上限。 */
    const val MAX_SKILL_BYTES = 200_000L

    private val OWNER_REPO_RE =
        Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}")
    private val URL_IN_TEXT_RE =
        Regex("https://[^\\s，。；、\"'「」]+")

    /**
     * 从指令文本里认 GitHub 技能来源，返回按顺序试的
     * raw 下载候选 URL 列表；认不出/不合法返回空列表，
     * 原因由 [rejectReason] 给。只认 https 的 github.com /
     * raw.githubusercontent.com，不跟去别的域名下载
     * （防链接被掉包成任意站点内容装进技能）。
     */
    fun candidateRawUrls(text: String): List<String> {
        val url = URL_IN_TEXT_RE.find(text)?.value
            ?.trimEnd('.', '。', ')', '）')
        if (url == null) {
            if ("github" !in text.lowercase()) return emptyList()
            // owner/repo 简写：「从GitHub安装Skill owner/repo」
            val m = cachedRegexSkillGithubInstall1.find(text)
                ?: return emptyList()
            val (owner, repo) = m.destructured
            if (!validOwnerRepo(owner, repo)) return emptyList()
            return repoCandidates(owner, repo.removeSuffix(".git"))
        }
        val clean = url.substringBefore('#')
        if ('?' in clean) return emptyList()
        val host = clean.removePrefix("https://")
            .substringBefore('/')
        val path = clean.removePrefix("https://")
            .substringAfter('/', "")
        val segs = path.split('/').filter { it.isNotEmpty() }
        return when (host) {
            "raw.githubusercontent.com" -> {
                // owner/repo/ref/路径…（路径至少一层文件）
                if (segs.size < 4) emptyList()
                else if (!validOwnerRepo(segs[0], segs[1]) ||
                    segs.any { it == ".." || it == "." })
                    emptyList()
                else listOf(clean)
            }
            "github.com" -> when {
                segs.size == 2 ->
                    if (validOwnerRepo(segs[0], segs[1]))
                        repoCandidates(segs[0],
                            segs[1].removeSuffix(".git"))
                    else emptyList()
                segs.size >= 4 && segs[2] == "blob" -> {
                    // owner/repo/blob/ref/路径…
                    val rest = segs.drop(3)
                    if (!validOwnerRepo(segs[0], segs[1]) ||
                        rest.any { it == ".." || it == "." })
                        emptyList()
                    else listOf("https://raw.githubusercontent.com/" +
                        segs[0] + "/" +
                        segs[1].removeSuffix(".git") + "/" +
                        rest.joinToString("/"))
                }
                segs.size >= 4 && segs[2] == "tree" -> {
                    // owner/repo/tree/ref/子目录… -> 子目录/SKILL.md
                    val rest = segs.drop(3)
                    if (!validOwnerRepo(segs[0], segs[1]) ||
                        rest.any { it == ".." || it == "." })
                        emptyList()
                    else listOf("https://raw.githubusercontent.com/" +
                        segs[0] + "/" +
                        segs[1].removeSuffix(".git") + "/" +
                        rest.joinToString("/") + "/SKILL.md")
                }
                else -> emptyList()
            }
            else -> emptyList()
        }
    }

    private fun validOwnerRepo(owner: String, repo: String): Boolean =
        OWNER_REPO_RE.matches(owner) &&
            OWNER_REPO_RE.matches(repo.removeSuffix(".git")) &&
            owner !in listOf(".", "..") &&
            repo.removeSuffix(".git") !in listOf(".", "..")

    /** 仓库根的 SKILL.md：先 main 后 master，404 再换。 */
    private fun repoCandidates(owner: String, repo: String) =
        listOf("main", "master").map {
            "https://raw.githubusercontent.com/" +
                owner + "/" + repo + "/" + it + "/SKILL.md"
        }

    /** 认不出时给用户的中文原因（明说未安装）。 */
    fun rejectReason(text: String): String = when {
        "http://" in text ->
            "只接受 https 的 GitHub 链接，未安装"
        URL_IN_TEXT_RE.find(text) != null ->
            "这个链接不是 GitHub 仓库/raw 链接，未安装。" +
                "例：「从GitHub安装Skill https://github.com/作者/仓库」" +
                "或 raw.githubusercontent.com 的 SKILL.md 直链"
        else ->
            "没认出 GitHub 仓库，未安装。" +
                "例：「从GitHub安装Skill 作者/仓库」"
    }

    data class SkillCheck(
        val errors: List<String>, val warnings: List<String>)

    /**
     * 技能自检（与代码插件 selfCheck 同形状：errors 不装、
     * warnings 装但明说）。只查文本，不执行任何东西。
     */
    internal fun skillSelfCheck(draft: SkillDraft,
                       existingNames: List<String>): SkillCheck {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        if (draft.name.isBlank()) errors += "没读出 Skill 名称"
        if (draft.body.isBlank()) errors += "Skill 内容是空的"
        else if (draft.body.length < 20)
            errors += "Skill 内容太短（" + draft.body.length +
                " 字），不像一份做法说明"
        if (draft.desc.isBlank())
            warnings += "没写说明（description），相关对话可能认不出何时用它"
        if (draft.name in existingNames)
            warnings += "与已有 Skill 同名，保存会覆盖旧的" +
                "（启用/停用状态保留不动）"
        if (draft.body.length >= 20000)
            warnings += "内容只保存了前 20000 字"
        // 疑似危险指令：技能只是注入做法，真正执行仍走工具
        // 闸门；这里先明说，让用户知道装的是什么
        val danger = listOf("rm -rf", "格式化", "恢复出厂",
            "删除全部", "付款", "转账", "发送短信", "群发")
            .filter { it in draft.body }
        if (danger.isNotEmpty())
            warnings += "内容里提到「" + danger.joinToString("、") +
                "」这类动作，执行时仍走原有闸门（付款要确认、" +
                "毁系统拒绝），先看清再用"
        if (LogRedact.redact(draft.body) != draft.body)
            warnings += "内容里疑似带密钥/令牌，已打码后保存"
        return SkillCheck(errors, warnings)
    }

    /**
     * 下载并安装。成功/失败都返回 ToolResult 明说；
     * 来源 URL（实际下到的那个 raw 地址）与内容 SHA-256
     * 一并存进技能条目，列出 Skill 时能看到出处。
     */
    fun install(ctx: Context, text: String): ToolResult {
        val candidates = candidateRawUrls(text)
        if (candidates.isEmpty())
            return ToolResult(false, rejectReason(text))
        var lastError = "下载失败"
        for (url in candidates) {
            val downloaded = download(url)
            if (downloaded == null) {
                lastError = "下载不到 " + url +
                    "（仓库/分支/路径不对或没网）"
                continue
            }
            val (bytes, sourceUrl) = downloaded
            return installBytes(ctx, bytes, sourceUrl)
        }
        return ToolResult(false, lastError + "，未安装")
    }

    /** 下载单个 raw 地址：超限/非 200 返回 null。 */
    private fun download(url: String): Pair<ByteArray, String>? {
        return try {
            val req = Request.Builder().url(url)
                .header("Accept", "text/plain")
                .build()
            SharedHttp.client(connectSec = 15, readSec = 30,
                writeSec = 15, callSec = 60)
                .newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    // 重定向后的最终地址才是真来源
                    val finalUrl = resp.request.url.toString()
                    val host = resp.request.url.host
                    if (host != "raw.githubusercontent.com" &&
                        host != "github.com") return null
                    // 原始字节限长读：哈希按原文算，不经
                    // 字符串往返（坏 UTF-8 不能被悄悄改写）
                    val bytes = resp.peekBody(
                        MAX_SKILL_BYTES + 1).bytes()
                    if (bytes.size > MAX_SKILL_BYTES) return null
                    bytes to finalUrl
                }
        } catch (_: Exception) { null }
    }

    /**
     * 已下载字节 -> 解析/自检/落盘。拆出来方便单测与
     * 复用；bytes 是原文，哈希按原文算。
     */
    fun installBytes(ctx: Context, bytes: ByteArray,
                     sourceUrl: String): ToolResult {
        if (bytes.isEmpty())
            return ToolResult(false, "下到的 SKILL.md 是空的，未安装")
        if (bytes.size > MAX_SKILL_BYTES)
            return ToolResult(false,
                "SKILL.md 太大（超过 200KB），未安装")
        val md = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(
                    java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(
                    java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString()
        } catch (apErr: Exception) { AppLog.swallowed("SkillGithubInstall", apErr);
            return ToolResult(false,
                "SKILL.md 不是 UTF-8 文本，未安装")
        }
        val draft = parseSkillMarkdown(md)
        val arr = Ap1State.jsonArray(ctx, "ap1_skills")
        val names = (0 until arr.length()).mapNotNull {
            arr.optJSONObject(it)?.optString("name")
        }
        val check = skillSelfCheck(draft, names)
        if (check.errors.isNotEmpty())
            return ToolResult(false,
                "Skill 自检没过，未安装：" +
                    check.errors.joinToString("；"))
        val sha = sha256Hex(bytes)
        val idx = names.indexOf(draft.name)
        // 覆盖同名时保留原启用/停用状态，不擅自改开关；
        // 新装与本地导入一致：启用
        val enabled = if (idx >= 0)
            arr.optJSONObject(idx)?.optBoolean("enabled", true)
                ?: true
        else true
        val obj = JSONObject()
            .put("name", draft.name)
            .put("desc", draft.desc)
            .put("body", LogRedact.redact(draft.body))
            .put("keywords", "")
            .put("enabled", enabled)
            .put("sourceUrl", sourceUrl)
            .put("sha256", sha)
            .put("installedAt", System.currentTimeMillis())
        if (idx >= 0) arr.put(idx, obj) else arr.put(obj)
        if (!Ap1State.saveJsonArray(ctx, "ap1_skills", arr))
            return ToolResult(false, "Skill 保存失败，未安装")
        // 回读核实：名字与哈希都真存住了才报成功
        val back = Ap1State.jsonArray(ctx, "ap1_skills")
        val saved = (0 until back.length()).any {
            val o = back.optJSONObject(it)
            o?.optString("name") == draft.name &&
                o.optString("sha256") == sha
        }
        if (!saved)
            return ToolResult(false,
                "Skill 保存后回读核对不上，未确认安装")
        return ToolResult(true,
            "已从 GitHub 安装 Skill「" + draft.name + "」" +
                (if (enabled) "（启用）" else "（保持停用）") +
                "\n来源：" + sourceUrl +
                "\nSHA-256：" + sha +
                if (check.warnings.isEmpty()) ""
                else "\n自检提醒：" +
                    check.warnings.joinToString("；"))
    }
}
