package com.xlm.aperiolite.tools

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
            runCatching { it.call?.cancel() }
            runCatching { it.proc?.destroyForcibly() } }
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
                (tokens[idx].matches(Regex("[A-Za-z_][A-Za-z0-9_]*=.*")) ||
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
        val norm = cmd.trim().replace(Regex("\\s+"), " ")
        val blocked = listOf(
            // 只拦删根目录级目标，删单个文件（如下载目录里的）不拦
            Regex("rm\\s+(-\\S*\\s+)*(/|/\\*|/system\\S*|/data/?(\\*|\\s|$|;)|/sdcard/?(\\*|\\s|$|;)|/storage/(emulated/0|self/primary)/?(\\*|\\s|$|;)|~/?(\\*|\\s|$|;)|\\\$HOME/?(\\*|\\s|$|;))"),
            Regex(":\\s*\\(\\s*\\)\\s*\\{"),
            Regex("dd\\b[^;|&]*of=/dev/"),
            Regex(">\\s*/dev/(block|sd)"),
            Regex("chmod\\s+(-\\S*\\s+)*777\\s+/\\s*$"),
            Regex("mkfs\\b[^;|&]*/dev/"),
            Regex("\\b(wipefs|blkdiscard)\\b"),
            Regex("rm\\s+(-\\S*\\s+)*\\.\\s*$")
        )
        if (blocked.any { it.containsMatchIn(norm) })
            return Danger.BLOCKED to "这条会毁系统，已拒绝"
        val heads = segmentHeads(cmd)
        for (h in heads) {
            dangerHeads[h]?.let { return Danger.CONFIRM to it }
        }
        val confirmPatterns = listOf(
            Regex("\\bfind\\b[^;|&]*(-delete|-exec)"),
            Regex("\\bxargs\\b[^;|&]*\\brm\\b"),
            Regex("\\bsed\\b[^;|&]*\\s-i"),
            Regex("\\b(pm|am)\\s+(uninstall|clear|disable|force-stop)"),
            Regex("\\bsettings\\s+put\\b"),
            Regex("\\btar\\b[^;|&]*\\s-?x"),
            Regex("\\bunzip\\b[^;|&]*\\s-o\\b"),
            Regex("(^|[^>])>\\s*\\S"),
            Regex("\\bmv\\b[^;|&]*\\s-f\\b"),
            Regex("\\bcp\\b[^;|&]*\\s-f\\b"),
            Regex("\\bln\\b[^;|&]*\\s-\\S*f"),
            // 命令替换/反引号里藏的命令段头扫描看不见，走确认
            Regex("\\$\\(|`"),
            Regex("\\bawk\\b[^;|&]*system\\s*\\("),
            Regex("\\btee\\b"),
            // 下载写到指定路径会覆盖已有文件，走确认
            Regex("\\b(curl|wget|download)\\b[^;|&]*(\\s-o\\s|\\s--output)"),
            Regex("\\b(cp|mv)\\b[^;|&]*\\s/(sdcard|storage|data)/")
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
        if (isDownload(trimmed)) return download(ctx, trimmed, cwd, onProgress, session)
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
        if ("ping" in heads && !Regex("\\s-c\\s").containsMatchIn(effective))
            effective = effective.replace(Regex("(^|[;&|]\\s*)ping(\\s|$)"),
                "$1ping -c 4$2")
        if ("top" in heads && !Regex("\\s-[nb]\\b").containsMatchIn(effective))
            effective = effective.replace(Regex("(^|[;&|]\\s*)top(\\s|$)"),
                "$1top -n 1$2")
        if ("logcat" in heads &&
            !Regex("\\s-[dtT]\\b").containsMatchIn(effective))
            effective = effective.replace(Regex("(^|[;&|]\\s*)logcat(\\s|$)"),
                "$1logcat -d$2")
        return try {
            val proc = ProcessBuilder("/system/bin/sh", "-c", effective)
                .directory(if (cwd.isDirectory) cwd else ctx.filesDir)
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = ctx.filesDir.absolutePath
                    environment()["TMPDIR"] = ctx.cacheDir.absolutePath
                    environment()["PATH"] =
                        "/system/bin:/system/xbin:/vendor/bin:" +
                            (environment()["PATH"] ?: "")
                }.start()
            session.proc = proc
            // 边跑边读，输出再多也不堵死
            val buf = StringBuilder()
            val reader = Thread {
                runCatching {
                    proc.inputStream.bufferedReader().use { r ->
                        val chunk = CharArray(4096)
                        while (true) {
                            val n = r.read(chunk)
                            if (n < 0) break
                            synchronized(buf) {
                                if (buf.length < 60000) buf.append(chunk, 0, n)
                            }
                        }
                    }
                }
            }
            reader.start()
            val done = proc.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!done) {
                proc.destroyForcibly()
                reader.join(com.xlm.aperiolite.core.ShellTimeouts.READER_JOIN_ERR_MS)
                session.proc = null
                return Result(false, synchronized(buf) { buf.toString() }
                    .take(4000) +
                    "\n超时（" + timeoutSec + " 秒）已停，可调大超时再跑")
            }
            reader.join(com.xlm.aperiolite.core.ShellTimeouts.READER_JOIN_TINY_MS)
            session.proc = null
            if (session.cancelled) return Result(false, "已停止")
            val out = synchronized(buf) { buf.toString() }.take(6000)
            val code = proc.exitValue()
            when {
                code == 0 -> Result(true, out.ifBlank { "(无输出)" })
                code == 127 -> Result(false, out.ifBlank {
                    "本机没有这个命令" } +
                    "\n内置终端只有系统自带命令，装 Termux 后选 Termux 能跑更多")
                else -> Result(false, out.ifBlank { "没跑通" } +
                    "\n[退出码 " + code + "]")
            }
        } catch (e: Exception) {
            session.proc = null
            Result(false, "启动失败：" +
                ErrorText.of(e, "本机终端不可用"))
        }
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> bytes.toString() + " B"
    }

    private fun fileNameFromUrl(url: String): String {
        val raw = url.substringBefore('?').substringBefore('#')
            .substringAfterLast('/').ifEmpty { "download.bin" }
        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }
            .getOrDefault(raw)
        return decoded.replace(Regex("[/\\\\:*?\"<>|]"), "_")
            .ifBlank { "download.bin" }
    }

    /** curl/wget/download 内置下载：默认存系统下载目录，报进度和结果。 */
    private fun download(
        ctx: Context, cmd: String, cwd: File,
        onProgress: (String) -> Unit, session: Session
    ): Result {
        val tokens = tokenize(cmd)
        val head = tokens.firstOrNull() ?: return Result(false, "没输入命令")
        var url = ""
        var outName: String? = null
        var remoteName = head == "wget" || head == "download"
        var headOnly = false
        val headers = mutableListOf<Pair<String, String>>()
        var i = 1
        while (i < tokens.size) {
            val t = tokens[i]
            when {
                t == "-o" || t == "--output" || t == "-O" && head == "wget" -> {
                    outName = tokens.getOrNull(i + 1); i += 2
                }
                t.startsWith("-o") && t.length > 2 -> { outName = t.drop(2); i++ }
                t.startsWith("-O") && head == "wget" && t.length > 2 -> {
                    outName = t.drop(2); i++
                }
                t == "-O" || t == "--remote-name" -> { remoteName = true; i++ }
                t == "-I" || t == "--head" -> { headOnly = true; i++ }
                t == "-H" || t == "--header" -> {
                    tokens.getOrNull(i + 1)?.let { h ->
                        val k = h.substringBefore(':').trim()
                        val v = h.substringAfter(':', "").trim()
                        if (k.isNotEmpty()) headers += k to v
                    }
                    i += 2
                }
                t.startsWith("--header=") -> {
                    val h = t.removePrefix("--header=")
                    val k = h.substringBefore(':').trim()
                    val v = h.substringAfter(':', "").trim()
                    if (k.isNotEmpty()) headers += k to v
                    i++
                }
                t.startsWith("-") -> i++ // -L -s -q -k 等直接忽略
                url.isEmpty() -> { url = t; i++ }
                head == "download" && outName == null -> { outName = t; i++ }
                else -> i++
            }
        }
        if (url.isEmpty()) return Result(false,
            "说清网址，如 curl https://example.com/a.zip -O")
        if (!url.startsWith("http://") && !url.startsWith("https://"))
            return Result(false, "只支持 http/https 网址，未下载")
        val client = SharedHttp.base.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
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
                    // curl 不带 -o/-O：内容打到终端
                    val bytes = body.byteStream().use { input ->
                        val acc = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(16384)
                        while (acc.size() < 200000) {
                            val n = input.read(chunk)
                            if (n < 0) break
                            acc.write(chunk, 0, n)
                        }
                        acc.toByteArray()
                    }
                    val text = String(bytes, Charsets.UTF_8)
                    val binary = text.count { it.code < 9 || it.code in 14..31 }
                    session.call = null
                    return if (binary > text.length / 20 + 10)
                        Result(true, "这是二进制文件（" + fmtSize(total) +
                            "），加 -O 存到下载目录")
                    else Result(true, text.take(6000))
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
                    runCatching { sink.close() }
                    mediaUri?.let { runCatching {
                        ctx.contentResolver.delete(it, null, null) } }
                    targetFile?.delete()
                    return Result(false, "文件超过 2GB，未下载")
                }
                try {
                sink.use { out ->
                    body.byteStream().use { input ->
                        val chunk = ByteArray(65536)
                        while (true) {
                            if (session.cancelled) throw InterruptedException("已停止")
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
                        ctx.contentResolver.delete(it, null, null) } }
                    targetFile?.delete()
                    throw e
                }
                if (total > 0 && written != total) {
                    mediaUri?.let { runCatching {
                        ctx.contentResolver.delete(it, null, null) } }
                    targetFile?.delete()
                    return Result(false, "下载没下完整，未保存，再试一次")
                }
                mediaUri?.let { uri ->
                    val done = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    runCatching { ctx.contentResolver.update(uri, done, null, null) }
                }
                session.call = null
                val where = when {
                    explicitPath -> targetFile?.absolutePath ?: saveName
                    mediaUri != null -> "下载/" + saveName
                    else -> targetFile?.absolutePath ?: saveName
                }
                Result(true, "已下载到 " + where + "（" + fmtSize(written) + "）")
            }
        } catch (e: InterruptedException) {
            session.call = null
            Result(false, "已停止下载")
        } catch (e: Exception) {
            session.call = null
            if (session.cancelled) Result(false, "已停止下载")
            else Result(false, "下载失败：" +
                    ErrorText.of(e, "检查网络和网址"))
        }
    }
}
