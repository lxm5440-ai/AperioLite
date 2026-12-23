package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppExecutors

import com.xlm.aperiolite.core.AppLog

import com.xlm.aperiolite.core.ErrorText

import com.xlm.aperiolite.core.SharedHttp

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexTerminalEngine1 by lazy { Regex("[A-Za-z_][A-Za-z0-9_]*=.*") }
private val cachedRegexTerminalEngine2 by lazy { Regex("\\s+") }
private val cachedRegexTerminalEngine3 by lazy { Regex("rm\\s+(-\\S*\\s+)*(/|/\\*|/system\\S*|/data/?(\\*|\\s|$|;)|/sdcard/?(\\*|\\s|$|;)|/storage/(emulated/0|self/primary)/?(\\*|\\s|$|;)|~/?(\\*|\\s|$|;)|\\\$HOME/?(\\*|\\s|$|;))") }
private val cachedRegexTerminalEngine4 by lazy { Regex(":\\s*\\(\\s*\\)\\s*\\{") }
private val cachedRegexTerminalEngine5 by lazy { Regex("dd\\b[^;|&]*of=/dev/") }
private val cachedRegexTerminalEngine6 by lazy { Regex(">\\s*/dev/(block|sd)") }
private val cachedRegexTerminalEngine7 by lazy { Regex("chmod\\s+(-\\S*\\s+)*777\\s+/\\s*$") }
private val cachedRegexTerminalEngine8 by lazy { Regex("mkfs\\b[^;|&]*/dev/") }
private val cachedRegexTerminalEngine9 by lazy { Regex("\\b(wipefs|blkdiscard)\\b") }
private val cachedRegexTerminalEngine10 by lazy { Regex("rm\\s+(-\\S*\\s+)*\\.\\s*$") }
private val cachedRegexTerminalEngine11 by lazy { Regex("\\bfind\\b[^;|&]*(-delete|-exec)") }
private val cachedRegexTerminalEngine12 by lazy { Regex("\\bxargs\\b[^;|&]*\\brm\\b") }
private val cachedRegexTerminalEngine13 by lazy { Regex("\\bsed\\b[^;|&]*\\s-i") }
private val cachedRegexTerminalEngine14 by lazy { Regex("\\b(pm|am)\\s+(uninstall|clear|disable|force-stop)") }
private val cachedRegexTerminalEngine15 by lazy { Regex("\\bsettings\\s+put\\b") }
private val cachedRegexTerminalEngine16 by lazy { Regex("\\btar\\b[^;|&]*\\s-?x") }
private val cachedRegexTerminalEngine17 by lazy { Regex("\\bunzip\\b[^;|&]*\\s-o\\b") }
private val cachedRegexTerminalEngine18 by lazy { Regex("(^|[^>])>\\s*\\S") }
private val cachedRegexTerminalEngine19 by lazy { Regex("\\bmv\\b[^;|&]*\\s-f\\b") }
private val cachedRegexTerminalEngine20 by lazy { Regex("\\bcp\\b[^;|&]*\\s-f\\b") }
private val cachedRegexTerminalEngine21 by lazy { Regex("\\bln\\b[^;|&]*\\s-\\S*f") }
private val cachedRegexTerminalEngine22 by lazy { Regex("\\$\\(|`") }
private val cachedRegexTerminalEngine23 by lazy { Regex("\\bawk\\b[^;|&]*system\\s*\\(") }
private val cachedRegexTerminalEngine24 by lazy { Regex("\\btee\\b") }
private val cachedRegexTerminalEngine25 by lazy { Regex("\\b(curl|wget|download)\\b[^;|&]*(\\s-o\\s|\\s--output)") }
private val cachedRegexTerminalEngine26 by lazy { Regex("\\b(cp|mv)\\b[^;|&]*\\s/(sdcard|storage|data)/") }
private val cachedRegexTerminalEngine27 by lazy { Regex("\\s-c\\s") }
private val cachedRegexTerminalEngine28 by lazy { Regex("(^|[;&|]\\s*)ping(\\s|$)") }
private val cachedRegexTerminalEngine29 by lazy { Regex("\\s-[nb]\\b") }
private val cachedRegexTerminalEngine30 by lazy { Regex("(^|[;&|]\\s*)top(\\s|$)") }
private val cachedRegexTerminalEngine31 by lazy { Regex("\\s-[dtT]\\b") }
private val cachedRegexTerminalEngine32 by lazy { Regex("(^|[;&|]\\s*)logcat(\\s|$)") }
private val cachedRegexTerminalEngine33 by lazy { Regex("^\\s*[A-Za-z_][A-Za-z0-9_]*=") }
private val cachedRegexTerminalEngine34 by lazy { Regex("[/\\\\:*?\"<>|]") }

/**
 * 内置终端引擎：终端窗口和终端工具共用。
 * 常用命令放开（经系统 sh 跑，支持管道/重定向/多条命令），
 * curl/wget/download 内置下载到系统下载目录并报进度，
 * 危险命令直接执行，毁灭性命令直接拒绝。
 */
object TerminalEngine {

    enum class Danger { SAFE, CONFIRM, BLOCKED }

    data class Result(val ok: Boolean, val text: String)

    const val HELP =
        "常用命令都能跑，支持管道 | 和多条 ; &&\n" +
            "文件：ls cat head tail grep find cp mv mkdir touch rm chmod tar gzip unzip\n" +
            "系统：date pwd whoami id uname df du ps getprop ping env echo cd clear\n" +
            "下载：curl 网址 -O / wget 网址 / download 网址 [文件名]（存到下载目录）\n" +
            "危险命令（删除/改权限/杀进程等）直接执行，毁灭性命令拒绝\n"

    private val allowed = setOf(
        // 查看/文本
        "date", "pwd", "whoami", "id", "uname", "hostname", "df", "du", "ls",
        "cat", "head", "tail", "wc", "grep", "egrep", "fgrep", "find", "stat",
        "file", "readlink", "realpath", "basename", "dirname", "env", "printenv",
        "echo", "printf", "seq", "expr", "test", "[", "true", "false", "sleep",
        "clear", "help", "cd", "history", "ps", "getprop", "uptime", "free",
        "sort", "uniq", "cut", "tr", "tee", "xargs", "diff", "cmp", "md5sum",
        "sha1sum", "sha256sum", "base64", "xxd", "hexdump", "od", "strings",
        "sed", "awk", "zcat", "logcat", "dumpsys", "which", "type", "command",
        "export", "unset", "alias", "unalias", "set", "umask", "ulimit",
        "jobs", "fg", "bg", "wait", "top",
        // 文件操作（危险的直接执行）
        "cp", "mv", "mkdir", "rmdir", "touch", "rm", "chmod", "chown", "ln",
        "tar", "gzip", "gunzip", "unzip", "zip", "truncate", "shred", "dd",
        // 网络/下载
        "ping", "ping6", "netstat", "ss", "ip", "ifconfig", "nslookup", "host",
        "curl", "wget", "download", "ssh", "scp", "rsync", "telnet", "ftp",
        // 进程/系统（走确认）
        "kill", "killall", "pkill", "su", "sudo", "sh", "bash", "source", ".",
        "eval", "exec", "reboot", "shutdown", "poweroff", "halt", "mount",
        "umount", "setprop", "pm", "am", "settings", "svc", "input",
        "screencap", "service", "cmd", "appops", "mkfs",
        // Termux 里才有的，内置会明说没有
        "pkg", "apt", "apt-get", "pip", "pip3", "npm", "node", "python",
        "python3", "git", "vim", "vi", "nano", "less", "more", "man", "htop"
    )

    private val interactive = setOf("vim", "vi", "nano", "less", "more",
        "man", "htop", "ssh", "telnet", "ftp")

    private val dangerHeads = mapOf(
        "rm" to "删除文件", "rmdir" to "删除目录", "shred" to "粉碎文件",
        "chmod" to "改文件权限", "chown" to "改文件归属",
        "kill" to "结束进程", "killall" to "结束进程", "pkill" to "结束进程",
        "reboot" to "重启手机", "shutdown" to "关机", "poweroff" to "关机",
        "halt" to "关机", "mount" to "挂载文件系统", "umount" to "卸载文件系统",
        "setprop" to "改系统属性", "dd" to "直接写磁盘/文件",
        "mkfs" to "格式化", "su" to "用根权限执行", "sudo" to "用根权限执行",
        "sh" to "执行脚本", "bash" to "执行脚本", "source" to "执行脚本",
        "." to "执行脚本", "eval" to "执行拼接命令", "exec" to "执行命令",
        "truncate" to "截断文件", "svc" to "开关系统服务",
        "input" to "模拟按键/触摸", "service" to "调用系统服务",
        "cmd" to "调用系统命令", "appops" to "改应用权限",
        "ssh" to "远程登录", "scp" to "远程传文件", "rsync" to "同步文件"
    )

    // 每次运行一个独立 session：以前 cancel/proc/call 是全局单例，
    // 终端窗口与聊天终端并发时互相覆盖，停止可能杀错或杀不到，
    // 新一轮还会把已取消的另一轮“复活”
    private class Session {
        @Volatile var cancelled = false
        @Volatile var proc: Process? = null
        @Volatile var call: okhttp3.Call? = null
    }
    private val sessions =
        java.util.Collections.newSetFromMap(
            java.util.concurrent.ConcurrentHashMap<Session, Boolean>())

    fun cancel() {
        sessions.forEach { it.cancelled = true
            runCatching { it.call?.cancel() }.onFailure { AppLog.swallowed("TerminalEngine", it) }
            killTree(it.proc) }
    }

    /**
     * 杀进程树：只杀 sh 子进程时，它派生的 sleep/curl 等还会活着
     * 继续产生副作用。按 /proc 的父子关系找全部后代，先杀后代
     * 再杀 sh 本身。
     */
    private fun killTree(proc: Process?) {
        proc ?: return
        val root = runCatching {
            // Process.pid() 是较新 API，低版本反射拿，拿不到就不杀树
            (proc.javaClass.getMethod("pid").invoke(proc) as Number)
                .toInt()
        }.getOrDefault(-1)
        if (root > 0 && root != android.os.Process.myPid()) {
            val children = mutableMapOf<Int, MutableList<Int>>()
            runCatching {
                File("/proc").listFiles()?.forEach { f ->
                    val pid = f.name.toIntOrNull() ?: return@forEach
                    val stat = runCatching {
                        File(f, "stat").readText() }.getOrNull()
                        ?: return@forEach
                    // comm 在括号里可能带空格，从最后一个 ) 后解析：
                    // 字段依次是 state、ppid
                    val rest = stat.substringAfterLast(')')
                        .trim().split(' ')
                    val ppid = rest.getOrNull(1)?.toIntOrNull()
                        ?: return@forEach
                    children.getOrPut(ppid) { mutableListOf() } += pid
                }
            }.onFailure { AppLog.swallowed("TerminalEngine", it) }
            val order = mutableListOf<Int>()
            val queue = ArrayDeque<Int>()
            queue += root
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                children[cur]?.forEach { order += it; queue += it }
            }
            order.asReversed().forEach {
                runCatching { android.os.Process.killProcess(it) }.onFailure { AppLog.swallowed("TerminalEngine", it) }
            }
        }
        runCatching { proc.destroyForcibly() }.onFailure { AppLog.swallowed("TerminalEngine", it) }
    }

    /**
     * 按顶层 ; && || & 换行切段（引号/括号内不切），
     * 返回 (与前段的连接符, 段文本)，首段连接符为空。
     * 单 & 是后台，&& 不是；>& <& &> 是重定向不是后台。
     */
    private fun splitTopLevel(cmd: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val cur = StringBuilder()
        var op = ""
        var quote: Char? = null
        var depth = 0
        var i = 0
        fun flush(nextOp: String) {
            out += op to cur.toString(); cur.clear(); op = nextOp
        }
        while (i < cmd.length) {
            val c = cmd[i]
            if (quote != null) {
                cur.append(c)
                if (c == '\\' && quote == '"' && i + 1 < cmd.length)
                    cur.append(cmd[++i])
                else if (c == quote) quote = null
                i++; continue
            }
            when {
                c == '\'' || c == '"' -> { quote = c; cur.append(c); i++ }
                c == '\\' && i + 1 < cmd.length -> {
                    cur.append(c); cur.append(cmd[++i]); i++
                }
                c == '(' -> { depth++; cur.append(c); i++ }
                c == ')' -> { if (depth > 0) depth--; cur.append(c); i++ }
                depth == 0 && (c == ';' || c == '\n') -> { flush(";"); i++ }
                depth == 0 && c == '&' && i + 1 < cmd.length &&
                    cmd[i + 1] == '&' -> { flush("&&"); i += 2 }
                depth == 0 && c == '|' && i + 1 < cmd.length &&
                    cmd[i + 1] == '|' -> { flush("||"); i += 2 }
                depth == 0 && c == '&' &&
                    cmd.getOrNull(i - 1) !in listOf('>', '<') &&
                    cmd.getOrNull(i + 1) != '>' -> { flush("&"); i++ }
                else -> { cur.append(c); i++ }
            }
        }
        out += op to cur.toString()
        return out
    }

    /** 按引号切词，够 curl/wget 参数用。 */
    fun tokenize(cmd: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < cmd.length) {
            val c = cmd[i]
            when {
                quote != null -> {
                    if (c == quote) quote = null
                    else if (c == '\\' && quote == '"' && i + 1 < cmd.length) {
                        cur.append(cmd[++i])
                    } else cur.append(c)
                }
                c == '\'' || c == '"' -> quote = c
                c == '\\' && i + 1 < cmd.length -> cur.append(cmd[++i])
                c.isWhitespace() -> {
                    if (cur.isNotEmpty()) { out += cur.toString(); cur.clear() }
                }
                else -> cur.append(c)
            }
            i++
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    /** 按 ; && || | & 切段（引号内不切），返回每段的命令头。 */
    fun segmentHeads(cmd: String): List<String> {
        val segments = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < cmd.length) {
            val c = cmd[i]
            if (quote != null) {
                cur.append(c)
                if (c == quote) quote = null
                i++; continue
            }
            when {
                c == '\'' || c == '"' -> { quote = c; cur.append(c); i++ }
                c == ';' || c == '\n' -> {
                    segments += cur.toString(); cur.clear(); i++
                }
                c == '&' || c == '|' -> {
                    segments += cur.toString(); cur.clear()
                    i += if (i + 1 < cmd.length && cmd[i + 1] == c) 2 else 1
                }
                else -> { cur.append(c); i++ }
            }
        }
        segments += cur.toString()
        return segments.mapNotNull { seg ->
            val tokens = tokenize(seg.trim().removePrefix("(").trim())
            var idx = 0
            while (idx < tokens.size &&
                (tokens[idx].matches(cachedRegexTerminalEngine1) ||
                    tokens[idx] in listOf("command", "env", "nohup", "time"))) idx++
            tokens.getOrNull(idx)?.substringAfterLast('/')
        }
    }

    fun headOf(cmd: String): String =
        segmentHeads(cmd).firstOrNull() ?: ""

    fun isDownload(cmd: String): Boolean =
        headOf(cmd) in listOf("curl", "wget", "download") &&
            segmentHeads(cmd).size == 1

    /** 危险判定：SAFE 直接跑，CONFIRM 先弹窗，BLOCKED 直接拒绝。 */
    fun dangerOf(cmd: String): Pair<Danger, String> {
        val norm = cmd.trim().replace(cachedRegexTerminalEngine2, " ")
        val blocked = listOf(
            // 只拦删根目录级目标，删单个文件（如下载目录里的）不拦
            cachedRegexTerminalEngine3,
            cachedRegexTerminalEngine4,
            cachedRegexTerminalEngine5,
            cachedRegexTerminalEngine6,
            cachedRegexTerminalEngine7,
            cachedRegexTerminalEngine8,
            cachedRegexTerminalEngine9,
            cachedRegexTerminalEngine10
        )
        if (blocked.any { it.containsMatchIn(norm) })
            return Danger.BLOCKED to "这条会毁系统，已拒绝"
        val heads = segmentHeads(cmd)
        for (h in heads) {
            dangerHeads[h]?.let { return Danger.CONFIRM to it }
        }
        val confirmPatterns = listOf(
            cachedRegexTerminalEngine11,
            cachedRegexTerminalEngine12,
            cachedRegexTerminalEngine13,
            cachedRegexTerminalEngine14,
            cachedRegexTerminalEngine15,
            cachedRegexTerminalEngine16,
            cachedRegexTerminalEngine17,
            cachedRegexTerminalEngine18,
            cachedRegexTerminalEngine19,
            cachedRegexTerminalEngine20,
            cachedRegexTerminalEngine21,
            // 命令替换/反引号里藏的命令段头扫描看不见，走确认
            cachedRegexTerminalEngine22,
            cachedRegexTerminalEngine23,
            cachedRegexTerminalEngine24,
            // 下载写到指定路径会覆盖已有文件，走确认
            cachedRegexTerminalEngine25,
            cachedRegexTerminalEngine26
        )
        if (confirmPatterns.any { it.containsMatchIn(norm) })
            return Danger.CONFIRM to "会改动/覆盖文件"
        return Danger.SAFE to ""
    }

    fun unknownHead(cmd: String): String? =
        segmentHeads(cmd).firstOrNull { it !in allowed && !it.startsWith("./") }

    /**
     * 执行一条命令（阻塞，调用方放后台线程）。
     * onProgress 只给下载用，报「下载中 x%」。
     */
    fun run(
        ctx: Context, cmd: String, cwd: File, timeoutSec: Int,
        onProgress: (String) -> Unit = {}
    ): Result {
        val session = Session()
        sessions += session
        try {
            return runSession(ctx, cmd, cwd, timeoutSec, onProgress, session)
        } finally {
            sessions -= session
        }
    }

    private fun runSession(
        ctx: Context, cmd: String, cwd: File, timeoutSec: Int,
        onProgress: (String) -> Unit, session: Session
    ): Result {
        val trimmed = cmd.trim()
        if (trimmed.isEmpty()) return Result(false, "没输入命令")
        val (danger, reason) = dangerOf(trimmed)
        if (danger == Danger.BLOCKED) return Result(false, reason)
        if (isDownload(trimmed))
            return download(ctx, trimmed, cwd, timeoutSec, onProgress, session)
        unknownHead(trimmed)?.let {
            return Result(false, "不认识命令「" + it +
                "」。输入 help 看常用命令，更多命令装 Termux 后在终端方式里选它")
        }
        val heads = segmentHeads(trimmed)
        heads.firstOrNull { it in interactive }?.let {
            return Result(false, "「" + it +
                "」是交互界面，内置终端跑不了；看文件用 cat，完整终端选 Termux")
        }
        var effective = trimmed
        // 防挂死：ping 默认 4 次、top 只刷一次、logcat 只倒已有日志
        if ("ping" in heads && !cachedRegexTerminalEngine27.containsMatchIn(effective))
            effective = effective.replace(cachedRegexTerminalEngine28,
                "$1ping -c 4$2")
        if ("top" in heads && !cachedRegexTerminalEngine29.containsMatchIn(effective))
            effective = effective.replace(cachedRegexTerminalEngine30,
                "$1top -n 1$2")
        if ("logcat" in heads &&
            !cachedRegexTerminalEngine31.containsMatchIn(effective))
            effective = effective.replace(cachedRegexTerminalEngine32,
                "$1logcat -d$2")
        return runShell(ctx, effective, cwd, timeoutSec, session)
    }

    private data class ShOutcome(
        val code: Int, val output: String, val totalChars: Long,
        val readerIssue: Boolean, val timedOut: Boolean,
        val startError: String = ""
    )

    /** 跑一段 sh（带 pipefail，管道中间段失败也算失败）。 */
    private fun execSh(
        ctx: Context, cmd: String, cwd: File, timeoutSec: Int,
        session: Session
    ): ShOutcome {
        val proc = try {
            ProcessBuilder("/system/bin/sh", "-c", cmd)
                .directory(if (cwd.isDirectory) cwd else ctx.filesDir)
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = ctx.filesDir.absolutePath
                    environment()["TMPDIR"] = ctx.cacheDir.absolutePath
                    environment()["PATH"] =
                        "/system/bin:/system/xbin:/vendor/bin:" +
                            (environment()["PATH"] ?: "")
                }.start()
        } catch (e: Exception) {
            return ShOutcome(-2, "", 0, false, false,
                "启动失败：" + ErrorText.of(e, "本机终端不可用"))
        }
        session.proc = proc
        // 边跑边读，输出再多也不堵死；总字数和读错都记账，
        // 截断/读不全必须声明，不能拿半截输出报成功
        val buf = StringBuilder()
        val totalChars = java.util.concurrent.atomic.AtomicLong(0)
        val readerError = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = AppExecutors.newDaemonThread(
            "ap2-terminal-reader") {
            try {
                proc.inputStream.bufferedReader().use { r ->
                    val chunk = CharArray(4096)
                    while (true) {
                        val n = r.read(chunk)
                        if (n < 0) break
                        totalChars.addAndGet(n.toLong())
                        synchronized(buf) {
                            val room = 60000 - buf.length
                            if (room > 0)
                                buf.append(chunk, 0, minOf(n, room))
                        }
                    }
                }
            } catch (_: Exception) {
                readerError.set(true)
            }
        }
        reader.start()
        val done = proc.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
        if (!done) {
            killTree(proc)
            reader.join(
                com.xlm.aperiolite.core.ShellTimeouts.READER_JOIN_ERR_MS)
            session.proc = null
            return ShOutcome(-1, synchronized(buf) { buf.toString() },
                totalChars.get(), readerError.get() || reader.isAlive,
                timedOut = true)
        }
        reader.join(
            com.xlm.aperiolite.core.ShellTimeouts.READER_JOIN_TINY_MS)
        session.proc = null
        return ShOutcome(proc.exitValue(),
            synchronized(buf) { buf.toString() }, totalChars.get(),
            readerError.get() || reader.isAlive, timedOut = false)
    }

    private fun capOutput(out: String, totalChars: Long,
                          cap: Int): String {
        val shown = out.take(cap)
        return shown + if (out.length > cap || totalChars > out.length)
            "\n（输出已截断，只显示前 " + cap + " 字，共约 " +
                totalChars + " 字）" else ""
    }

    /**
     * 复合命令成败判定：以前只看 sh 最后退出码，`false; echo ok`
     * 也报成功。现在能逐段跑的逐段跑、逐段记退出码（&&/|| 按
     * 语义短路，|| 救回的失败不算最终失败）；带 cd/export/控制
     * 结构等不能拆的整段跑，但明说未逐段确认；含后台 & 的
     * 后台成败未知，不报全部成功。
     */
    private fun runShell(
        ctx: Context, effective: String, cwd: File, timeoutSec: Int,
        session: Session
    ): Result {
        val rawSegments = splitTopLevel(effective)
        val segments = rawSegments.filter { it.second.isNotBlank() }
        // 中间有空段（如 `a &&`、`a;;b`）是语法错误，整段交给
        // sh 报错，不拆段把残缺命令跑成成功
        val hasBlankMiddle = rawSegments
            .dropLastWhile { it.second.isBlank() }
            .any { it.second.isBlank() }
        val hasBackground = segments.any { it.first == "&" }
        val statefulHeads = setOf(
            "cd", "export", "unset", "alias", "unalias", "source", ".",
            "eval", "exec", "set", "umask", "ulimit", "jobs", "fg", "bg",
            "wait", "if", "for", "while", "until", "case", "function",
            "{", "(", "then", "do", "else", "elif", "fi", "done", "esac")
        val canSplit = segments.size > 1 && !hasBackground &&
            !hasBlankMiddle &&
            "$(" !in effective && "`" !in effective &&
            segments.none { (_, text) ->
                val head = segmentHeads(text).firstOrNull() ?: ""
                head in statefulHeads ||
                    cachedRegexTerminalEngine33
                        .containsMatchIn(text)
            }
        if (!canSplit) {
            val r = execSh(ctx, "set -o pipefail; " + effective,
                cwd, timeoutSec, session)
            if (r.startError.isNotEmpty())
                return Result(false, r.startError)
            if (session.cancelled) return Result(false, "已停止")
            if (r.timedOut) return Result(false,
                capOutput(r.output, r.totalChars, 4000) +
                    "\n超时（" + timeoutSec +
                    " 秒）已停（进程树已杀），可调大超时再跑")
            val shown = capOutput(r.output, r.totalChars, 6000)
            // 后台/读不全=成败未知，判失败；带 ; 的多段只声明
            // 未逐段确认（&&/|| 链的退出码本身可信，不声明）
            val unknownNotes = buildString {
                if (hasBackground) append(
                    "\n（含后台命令 &，后台成败未知，未确认全部成功）")
                if (r.readerIssue) append(
                    "\n（输出读取不完整，未确认全部结果）")
            }
            val declareNote =
                if (segments.any { it.first == ";" })
                    "\n（多条命令只确认了整体退出码，" +
                        "前面各段成败未逐段确认）" else ""
            val notes = unknownNotes + declareNote
            return when {
                r.code == 0 && unknownNotes.isEmpty() ->
                    Result(true, shown.ifBlank { "(无输出)" } +
                        declareNote)
                r.code == 0 -> Result(false,
                    shown.ifBlank { "(无输出)" } + notes)
                r.code == 127 -> Result(false, shown.ifBlank {
                    "本机没有这个命令" } +
                    "\n内置终端只有系统自带命令，装 Termux 后选 Termux 能跑更多" +
                    notes)
                else -> Result(false, shown.ifBlank { "没跑通" } +
                    "\n[退出码 " + r.code + "]" + notes)
            }
        }
        val deadline = System.currentTimeMillis() +
            timeoutSec.coerceAtLeast(1) * 1000L
        val outputs = StringBuilder()
        var totalChars = 0L
        var readerIssue = false
        var prevCode = 0
        var prevExecutedIdx = -1
        val unrecovered = mutableListOf<Int>()
        for ((idx, seg) in segments.withIndex()) {
            val (op, text) = seg
            val shouldRun = when (op) {
                "&&" -> prevCode == 0
                "||" -> prevCode != 0
                else -> true
            }
            if (!shouldRun) continue
            if (session.cancelled) return Result(false, "已停止")
            val remainSec = ((deadline - System.currentTimeMillis()) /
                1000).toInt()
            if (remainSec <= 0) return Result(false,
                capOutput(outputs.toString(), totalChars, 4000) +
                    "\n超时（" + timeoutSec + " 秒）已停，可调大超时再跑")
            val r = execSh(ctx, "set -o pipefail; " + text.trim(),
                cwd, remainSec.coerceAtLeast(1), session)
            if (r.startError.isNotEmpty())
                return Result(false, r.startError)
            totalChars += r.totalChars
            if (r.readerIssue) readerIssue = true
            if (r.output.isNotBlank()) {
                if (outputs.isNotEmpty()) outputs.append("\n")
                outputs.append(r.output.trimEnd())
            }
            if (session.cancelled) return Result(false, "已停止")
            if (r.timedOut) return Result(false,
                capOutput(outputs.toString(), totalChars, 4000) +
                    "\n第 " + (idx + 1) + " 段超时（总时限 " +
                    timeoutSec + " 秒）已停（进程树已杀），后面的没跑")
            if (r.code != 0) {
                unrecovered += idx
                if (outputs.isNotEmpty()) outputs.append("\n")
                outputs.append("[第 " + (idx + 1) + " 段退出码 " +
                    r.code + "]")
            } else if (op == "||" &&
                unrecovered.lastOrNull() == prevExecutedIdx) {
                // || 后段成功救回了前段失败，按 shell 语义不算失败
                unrecovered.removeAt(unrecovered.lastIndex)
            }
            prevCode = r.code
            prevExecutedIdx = idx
        }
        val shown = capOutput(outputs.toString(), totalChars, 6000)
        return when {
            unrecovered.isNotEmpty() ->
                Result(false, shown.ifBlank { "没跑通" })
            readerIssue -> Result(false,
                shown.ifBlank { "(无输出)" } +
                    "\n（输出读取不完整，未确认全部结果）")
            else -> Result(true, shown.ifBlank { "(无输出)" })
        }
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes < 0 -> "未知大小"
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> bytes.toString() + " B"
    }

    private fun fileNameFromUrl(url: String): String {
        val raw = url.substringBefore('?').substringBefore('#')
            .substringAfterLast('/').ifEmpty { "download.bin" }
        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }
            .getOrDefault(raw)
        return decoded.replace(cachedRegexTerminalEngine34, "_")
            .ifBlank { "download.bin" }
    }

    /**
     * curl/wget/download 内置下载：默认存系统下载目录，报进度和结果。
     * 参数严格校验：不认识的参数明拒（以前 curl -X DELETE / -d
     * 被吞掉实际发 GET 还报成功），-o 缺参、多网址都明说；
     * 总时限按 timeoutSec，落盘后回查实际文件名/大小才报成功。
     */
    private fun download(
        ctx: Context, cmd: String, cwd: File, timeoutSec: Int,
        onProgress: (String) -> Unit, session: Session
    ): Result {
        val tokens = tokenize(cmd)
        val head = tokens.firstOrNull() ?: return Result(false, "没输入命令")
        var url = ""
        var outName: String? = null
        var remoteName = head == "wget" || head == "download"
        var headOnly = false
        val headers = mutableListOf<Pair<String, String>>()
        fun unsupported(param: String): Result = Result(false,
            "内置下载不支持参数 " + param + "，未下载" +
                "（不会假装按这个参数执行）。支持：-O、-o 文件名、" +
                "-H \"名: 值\"、-I（只看头）、-L、-s；" +
                "要发 POST/删除等请求请用别的工具")
        fun addHeader(h: String): Boolean {
            val k = h.substringBefore(':').trim()
            val v = h.substringAfter(':', "").trim()
            if (k.isEmpty() || ':' !in h) return false
            headers += k to v
            return true
        }
        var noMoreFlags = false
        var i = 1
        while (i < tokens.size) {
            val t = tokens[i]
            if (!noMoreFlags && t == "--") { noMoreFlags = true; i++; continue }
            if (!noMoreFlags && t.startsWith("--")) {
                val name = t.substringBefore('=')
                val inline = if ('=' in t) t.substringAfter('=') else null
                when (name) {
                    "--output", "--output-document" -> {
                        if (head == "download") return unsupported(name)
                        outName = inline ?: tokens.getOrNull(i + 1)
                            ?: return Result(false,
                                name + " 后面没写保存文件名，未下载")
                        i += if (inline != null) 1 else 2
                    }
                    "--remote-name" -> {
                        if (head != "curl") return unsupported(name)
                        remoteName = true; i++
                    }
                    "--head" -> {
                        if (head != "curl") return unsupported(name)
                        headOnly = true; i++
                    }
                    "--header" -> {
                        val h = inline ?: tokens.getOrNull(i + 1)
                            ?: return Result(false,
                                "--header 后面没写请求头，未下载")
                        if (!addHeader(h)) return Result(false,
                            "请求头格式不对（应是 \"名: 值\"），未下载")
                        i += if (inline != null) 1 else 2
                    }
                    "--location", "--silent", "--show-error",
                    "--insecure", "--fail", "--quiet", "--no-verbose" -> i++
                    else -> return unsupported(name)
                }
                continue
            }
            if (!noMoreFlags && t.startsWith("-") && t.length > 1) {
                var j = 1
                var consumedNext = false
                while (j < t.length) {
                    when (val ch = t[j]) {
                        'O' -> when (head) {
                            "wget" -> {
                                val rest = t.substring(j + 1)
                                outName = rest.ifEmpty {
                                    consumedNext = true
                                    tokens.getOrNull(i + 1)
                                        ?: return Result(false,
                                            "-O 后面没写保存文件名，未下载")
                                }
                                j = t.length
                            }
                            "curl" -> { remoteName = true; j++ }
                            else -> return unsupported("-O")
                        }
                        'o' -> {
                            if (head == "download") return unsupported("-o")
                            val rest = t.substring(j + 1)
                            outName = rest.ifEmpty {
                                consumedNext = true
                                tokens.getOrNull(i + 1)
                                    ?: return Result(false,
                                        "-o 后面没写保存文件名，未下载")
                            }
                            j = t.length
                        }
                        'H' -> {
                            val rest = t.substring(j + 1)
                            val h = rest.ifEmpty {
                                consumedNext = true
                                tokens.getOrNull(i + 1)
                                    ?: return Result(false,
                                        "-H 后面没写请求头，未下载")
                            }
                            if (!addHeader(h)) return Result(false,
                                "请求头格式不对（应是 \"名: 值\"），未下载")
                            j = t.length
                        }
                        'I' -> {
                            if (head != "curl") return unsupported("-I")
                            headOnly = true; j++
                        }
                        'L', 's', 'S', 'k', 'f', 'q', 'v' -> j++
                        else -> return unsupported("-" + ch)
                    }
                }
                i += if (consumedNext) 2 else 1
                continue
            }
            when {
                url.isEmpty() -> url = t
                head == "download" && outName == null -> outName = t
                else -> return Result(false,
                    "一次只下一个网址，「" + t.take(60) +
                        "」未下载；分开一条一条下")
            }
            i++
        }
        if (url.isEmpty()) return Result(false,
            "说清网址，如 curl https://example.com/a.zip -O")
        if (!url.startsWith("http://") && !url.startsWith("https://"))
            return Result(false, "只支持 http/https 网址，未下载")
        // -o - / wget -O- 是打到终端，不是存一个叫「-」的文件
        if (outName == "-") { outName = null; remoteName = false }
        val totalTimeoutSec = timeoutSec.coerceIn(5, 3600)
        val deadline = System.currentTimeMillis() + totalTimeoutSec * 1000L
        val client = SharedHttp.base.newBuilder()
            .connectTimeout(minOf(15, totalTimeoutSec).toLong(),
                TimeUnit.SECONDS)
            .readTimeout(minOf(60, totalTimeoutSec).toLong(),
                TimeUnit.SECONDS)
            .callTimeout(totalTimeoutSec.toLong(), TimeUnit.SECONDS)
            .build()
        val reqBuilder = Request.Builder().url(url)
            .header("User-Agent", "Aperio")
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        if (headOnly) reqBuilder.head()
        val call = client.newCall(reqBuilder.build())
        session.call = call
        return try {
            call.execute().use { resp ->
                if (!resp.isSuccessful)
                    return Result(false, "下载失败：服务器返回 " + resp.code)
                if (headOnly) {
                    val hs = resp.headers.joinToString("\n") {
                        it.first + ": " + it.second }
                    return Result(true, "HTTP " + resp.code + "\n" + hs)
                }
                val body = resp.body ?: return Result(false, "下载失败：没有内容")
                val total = body.contentLength()
                val saveName = (outName?.substringAfterLast('/')
                    ?: fileNameFromUrl(url)).trim('.', ' ')
                    .ifBlank { "download.bin" }
                val explicitPath = outName?.contains('/') == true
                if (!remoteName && outName == null) {
                    // curl 不带 -o/-O：内容打到终端，截断明说
                    var truncated = false
                    val bytes = body.byteStream().use { input ->
                        val acc = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(16384)
                        while (acc.size() < 200000) {
                            if (session.cancelled)
                                throw InterruptedException("已停止")
                            if (System.currentTimeMillis() > deadline)
                                throw java.util.concurrent.TimeoutException()
                            val n = input.read(chunk)
                            if (n < 0) break
                            acc.write(chunk, 0, n)
                        }
                        if (acc.size() >= 200000 &&
                            input.read() >= 0) truncated = true
                        acc.toByteArray()
                    }
                    val text = String(bytes, Charsets.UTF_8)
                    val binary = text.count { it.code < 9 || it.code in 14..31 }
                    session.call = null
                    return if (binary > text.length / 20 + 10)
                        Result(true, "这是二进制文件（" + fmtSize(total) +
                            "），加 -O 存到下载目录")
                    else Result(true, text.take(6000) +
                        if (truncated || text.length > 6000)
                            "\n（内容太长，只显示前一段，已截断；" +
                                "加 -O 存成文件看全部）" else "")
                }
                // 显式 -o 路径只许落在手机存储/当前目录/应用目录内：
                // 防模型被诱导 curl -o ../../ 覆盖应用私有文件
                if (explicitPath) {
                    val f0 = if (outName!!.startsWith("/"))
                        File(outName) else File(cwd, outName.orEmpty())
                    val canon = runCatching { f0.canonicalFile }
                        .getOrNull()
                    val roots = listOfNotNull(
                        runCatching {
                            Environment.getExternalStorageDirectory()
                        }.getOrNull(),
                        ctx.getExternalFilesDir(null))
                        .mapNotNull { runCatching { it.canonicalFile }
                            .getOrNull() }
                    if (canon == null || roots.none { r ->
                            canon.path.startsWith(r.path + "/") })
                        return Result(false,
                            "保存路径不在手机存储内，未下载：" +
                                "把 -o 改到下载目录等存储路径")
                }
                // 打开落盘目标：显式路径写该路径，否则系统下载目录
                var mediaUri: Uri? = null
                var targetFile: File? = null
                val sink: java.io.OutputStream = if (explicitPath) {
                    val f = if (outName!!.startsWith("/")) File(outName)
                    else File(cwd, outName.orEmpty())
                    f.parentFile?.mkdirs()
                    targetFile = f
                    f.outputStream()
                } else if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, saveName)
                        put(MediaStore.Downloads.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    mediaUri = ctx.contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    val uri = mediaUri
                    if (uri != null) {
                        ctx.contentResolver.openOutputStream(uri)
                            ?: throw IllegalStateException("打不开下载目录")
                    } else {
                        val dir = ctx.getExternalFilesDir(
                            Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
                        dir.mkdirs()
                        val f = File(dir, saveName)
                        targetFile = f
                        f.outputStream()
                    }
                } else {
                    val dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS)
                    dir.mkdirs()
                    val f = File(dir, saveName)
                    targetFile = f
                    f.outputStream()
                }
                var written = 0L
                var lastBucket = -1
                val maxBytes = 2L * 1024 * 1024 * 1024
                if (total > maxBytes) {
                    runCatching { sink.close() }.onFailure { AppLog.swallowed("TerminalEngine", it) }
                    mediaUri?.let { runCatching {
                        ctx.contentResolver.delete(it, null, null) }.onFailure { AppLog.swallowed("TerminalEngine", it) } }
                    targetFile?.delete()
                    return Result(false, "文件超过 2GB，未下载")
                }
                try {
                sink.use { out ->
                    body.byteStream().use { input ->
                        val chunk = ByteArray(65536)
                        while (true) {
                            if (session.cancelled) throw InterruptedException("已停止")
                            if (System.currentTimeMillis() > deadline)
                                throw java.util.concurrent.TimeoutException()
                            val n = input.read(chunk)
                            if (n < 0) break
                            written += n
                            if (written > maxBytes)
                                throw IllegalStateException("文件超过 2GB")
                            out.write(chunk, 0, n)
                            if (total > 0) {
                                val pct = (written * 100 / total).toInt()
                                val bucket = pct / 10
                                if (bucket != lastBucket && pct < 100) {
                                    lastBucket = bucket
                                    onProgress("下载中 " + pct + "%（" +
                                        fmtSize(written) + "/" +
                                        fmtSize(total) + "）")
                                }
                            } else if (written / 1048576 > lastBucket) {
                                lastBucket = (written / 1048576).toInt()
                                onProgress("下载中 " + fmtSize(written))
                            }
                        }
                    }
                }
                } catch (e: Exception) {
                    // 半截文件清掉，不留假下载
                    mediaUri?.let { runCatching {
                        ctx.contentResolver.delete(it, null, null) }.onFailure { AppLog.swallowed("TerminalEngine", it) } }
                    targetFile?.delete()
                    throw e
                }
                if (total > 0 && written != total) {
                    mediaUri?.let { runCatching {
                        ctx.contentResolver.delete(it, null, null) }.onFailure { AppLog.swallowed("TerminalEngine", it) } }
                    targetFile?.delete()
                    return Result(false, "下载没下完整，未保存，再试一次")
                }
                // 落盘校验：公开结果和实际文件名/大小都回查，
                // 对不上删掉报失败，不拿计划文件名冒充
                var actualName = saveName
                val uri = mediaUri
                if (uri != null) {
                    val done = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    val rows = runCatching {
                        ctx.contentResolver.update(uri, done, null, null)
                    }.getOrDefault(0)
                    var verified = false
                    if (rows == 1) runCatching {
                        ctx.contentResolver.query(uri, arrayOf(
                            MediaStore.Downloads.DISPLAY_NAME,
                            MediaStore.Downloads.SIZE),
                            null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                actualName = c.getString(0) ?: saveName
                                verified = c.getLong(1) == written
                            }
                        }
                    }.onFailure { AppLog.swallowed("TerminalEngine", it) }
                    if (!verified) {
                        runCatching {
                            ctx.contentResolver.delete(uri, null, null) }.onFailure { AppLog.swallowed("TerminalEngine", it) }
                        return Result(false,
                            "下载完了但没能在下载目录确认落盘，未保存，再试一次")
                    }
                } else if (targetFile != null) {
                    val f = targetFile!!
                    if (!f.isFile || f.length() != written) {
                        f.delete()
                        return Result(false,
                            "下载文件没写完整，未保存，再试一次")
                    }
                    actualName = f.name
                }
                session.call = null
                val where = when {
                    explicitPath -> targetFile?.absolutePath ?: actualName
                    mediaUri != null -> "下载/" + actualName
                    else -> targetFile?.absolutePath ?: actualName
                }
                Result(true, "已下载到 " + where + "（" +
                    fmtSize(written) + "）" +
                    if (mediaUri != null && actualName != saveName)
                        "（重名，系统实际存为这个名字）" else "")
            }
        } catch (e: InterruptedException) {
            session.call = null
            Result(false, "已停止下载")
        } catch (e: java.util.concurrent.TimeoutException) {
            session.call = null
            Result(false, "下载超时（" + totalTimeoutSec +
                " 秒）未下完，未保存；可调大超时再试")
        } catch (e: Exception) {
            session.call = null
            when {
                session.cancelled -> Result(false, "已停止下载")
                System.currentTimeMillis() > deadline ->
                    Result(false, "下载超时（" + totalTimeoutSec +
                        " 秒）未下完，未保存；可调大超时再试")
                else -> Result(false, "下载失败：" +
                    ErrorText.of(e, "检查网络和网址"))
            }
        }
    }
}
