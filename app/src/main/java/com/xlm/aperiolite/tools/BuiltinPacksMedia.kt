package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.Context
import android.provider.MediaStore
import android.content.Intent
import android.os.Environment
import com.xlm.aperiolite.core.AtomicFileStore
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.data.HostGuard
import okhttp3.Request
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 内置插件包（原 BuiltinPlugins.registerAll 内 listOf 元素逐个抽出，顺序不变）：media, screenshot, webread, files, settings, calendar

internal fun builtinPackMedia(): Pair<PluginManifest, Plugin> =
    builtinPack("media", "音乐控制", listOf(SimpleTool("音乐控制", "media_control",
        "暂停/继续/下一首/上一首当前音乐",
        listOf("暂停音乐", "继续播放", "下一首", "上一首", "播放音乐",
            "停止播放", "停掉音乐")) { ctx, t ->
        val am = ctx.getSystemService(Context.AUDIO_SERVICE)
            as android.media.AudioManager
        val code = when {
            "下一首" in t -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
            "上一首" in t -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "暂停" in t || "停止" in t || "停掉" in t ->
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE
            "播放" in t || "继续" in t ->
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY
            else -> -1
        }
        if (code < 0) ToolResult(false,
            "没听清要暂停、继续、下一首还是上一首，没办成，告诉我哪个就行")
        else if (!am.isMusicActive &&
            code != android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
            ToolResult(false, "现在没在放音乐，没办成")
        else {
            val wasActive = am.isMusicActive
            am.dispatchMediaKeyEvent(android.view.KeyEvent(
                android.view.KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(android.view.KeyEvent(
                android.view.KeyEvent.ACTION_UP, code))
            when (code) {
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    runCatching { Thread.sleep(400) }.onFailure { AppLog.swallowed("BuiltinPacksMedia", it) }
                    if (!am.isMusicActive)
                        ToolResult(true, "音乐已暂停")
                    else ToolResult(false,
                        "已发送暂停键，但音乐还在放，" +
                            "没暂停成，去播放器里暂停")
                }
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY ->
                    if (wasActive) ToolResult(true,
                        "音乐本来就在放，已发送继续播放")
                    else {
                        runCatching { Thread.sleep(600) }.onFailure { AppLog.swallowed("BuiltinPacksMedia", it) }
                        if (am.isMusicActive) ToolResult(true,
                            "音乐已开始播放")
                        else ToolResult(false,
                            "已发送播放键，但没检测到音乐在放，" +
                                "确认不了播起来了；" +
                                "先打开音乐应用选好歌再试")
                    }
                else -> ToolResult(true,
                    "已发送" +
                        (if (code ==
                            android.view.KeyEvent.KEYCODE_MEDIA_NEXT)
                            "下一首" else "上一首") +
                        "键，切没切以播放器为准")
            }
        }
    }))

internal fun builtinPackScreenshot(): Pair<PluginManifest, Plugin> =
    builtinPack("screenshot", "截屏保存", listOf(SimpleTool("截屏保存", "screenshot_save",
        "截当前屏存到相册 Aperio 文件夹（通道择优）",
        listOf("截屏保存", "保存截屏", "截图保存", "截个屏",
                "截屏", "截图")) { ctx, _ ->
        if (com.xlm.aperiolite.core.ChannelPolicy.bestShellChannel() == null)
            com.xlm.aperiolite.core.ChannelPolicy.tryRestoreRoot(ctx)
        val bytes = com.xlm.aperiolite.core.ChannelPolicy
            .captureScreenPng()?.second
        if (bytes == null || bytes.isEmpty()) ToolResult(false,
            "截不了屏：根/Shizuku 任一去设置→权限开启，未保存")
        else try {
            val name = "Aperio-" + SimpleDateFormat("MMdd-HHmmss",
                Locale.CHINA).format(Date()) + ".png"
            val saved = saveBytesPublic(ctx,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_PICTURES, "Aperio", name,
                "image/png", bytes)
            ToolResult(true, "截屏已存到相册 Aperio 文件夹：" +
                saved.name + "（" + (saved.size / 1024) +
                "KB）")
        } catch (_: Exception) { ToolResult(false, "截屏没存上，检查存储权限") }
    }))

private val readUrlRecent404 = java.util.concurrent.ConcurrentHashMap<String, Long>()

internal fun builtinPackWebread(): Pair<PluginManifest, Plugin> =
    builtinPack("webread", "读链接", listOf(SimpleTool("读链接", "read_url",
        "打开链接读正文摘录，不跳浏览器",
        listOf("读链接", "打开链接读"), Risk.SAFE) { _, t ->
        val url = cachedRegexBuiltinPlugins43
            .find(t)?.value.orEmpty()
        if (url.isEmpty()) ToolResult(false, "没读成：还没给我链接，把链接发我就行")
        else try {
            // SSRF 私网闸门：字面量（含整数/十六进制写法）
            // 与域名解析都查；跳转手动跟、每跳复查，防
            // 公网链接 302 跳进路由器/局域网
            fun publicOk(u: String): Boolean {
                val uri = runCatching { java.net.URI(u) }
                    .getOrNull() ?: return false
                val scheme = uri.scheme?.lowercase()
                if (scheme != "http" && scheme != "https")
                    return false
                if (!uri.userInfo.isNullOrEmpty()) return false
                val host = uri.host.orEmpty()
                return host.isNotEmpty() &&
                    !HostGuard.resolvesToPrivate(host)
            }
            if (!publicOk(url)) throw SecurityException()
            val client = sharedHttp.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false).build()
            // 短时 404 熔断：避免模型在同一轮里反复原样请求已 404 的地址
            val nowMs = System.currentTimeMillis()
            val prevFailAt = readUrlRecent404[url]
            if (prevFailAt != null && nowMs - prevFailAt < 15_000L) {
                return@SimpleTool ToolResult(
                    false,
                    "链接刚才已返回 404，已跳过重复请求。请检查路径/分支/大小写或换用其他来源，不要原样重试。"
                )
            }
            var cur = url
            var code = 0
            var raw = ""
            var contentType = ""
            var hops = 0
            while (true) {
                val req = Request.Builder().url(cur)
                    .header("User-Agent", "Mozilla/5.0 Aperio")
                    .build()
                val loc = client.newCall(req).execute().use { r ->
                    code = r.code
                    contentType = r.header("Content-Type").orEmpty().lowercase()
                    if (code in 300..399) {
                        r.header("Location")
                    } else {
                        // 限读 512KB,不全量进内存
                        val bytes = r.body?.byteStream()
                            ?.use { input ->
                                val buf = ByteArray(512 * 1024)
                                var total = 0
                                while (total < buf.size) {
                                    val n = input.read(buf, total,
                                        buf.size - total)
                                    if (n < 0) break
                                    total += n
                                }
                                buf.copyOf(total)
                            } ?: ByteArray(0)
                        raw = String(bytes, Charsets.UTF_8)
                        null
                    }
                }
                if (loc == null) break
                if (++hops > 3) { code = 0; break }
                cur = runCatching {
                    java.net.URI(cur).resolve(loc).toString()
                }.getOrDefault("")
                if (!publicOk(cur)) throw SecurityException()
            }
            if (code == 404) {
                readUrlRecent404[url] = nowMs
                if (readUrlRecent404.size > 32) {
                    val staleKeys = readUrlRecent404.entries
                        .filter { nowMs - it.value >= 15_000L }.map { it.key }
                    staleKeys.forEach { readUrlRecent404.remove(it) }
                }
                ToolResult(
                    false,
                    "链接打不开（404）：请检查路径/分支/大小写，不要原样重试；若是 GitHub 文件，请确认完整文件路径。"
                )
            } else if (code !in 200..299) {
                ToolResult(false, "链接打不开（" + code + "）")
            } else {
                readUrlRecent404.remove(url)
                val lowerUrl = cur.lowercase().substringBefore('?').substringBefore('#')
                val isPlainCode = "text/plain" in contentType ||
                    "application/json" in contentType ||
                    "raw.githubusercontent.com" in lowerUrl ||
                    listOf(".kt", ".java", ".py", ".js", ".ts", ".json", ".xml", ".md", ".txt", ".yml", ".yaml", ".gradle", ".kts")
                        .any { lowerUrl.endsWith(it) }
                val text = if (isPlainCode) {
                    // 纯文本/源码保留完整行号、缩进和重复符号（不做 HTML 清洗或 distinct 去重）
                    raw.replace("\r\n", "\n").trimEnd()
                } else {
                    raw
                        .replace(cachedRegexBuiltinPlugins44, " ")
                        .replace(cachedRegexBuiltinPlugins45, " ")
                        .replace(cachedRegexBuiltinPlugins46, "\n")
                        .replace(cachedRegexBuiltinPlugins37, " ")
                        .replace("&amp;", "&").replace("&lt;", "<")
                        .replace("&gt;", ">").replace("&quot;", "\"")
                        .replace("&#39;", "'").replace("&nbsp;", " ")
                        .lines().map { it.trim() }.filter { it.length > 1 }
                        .distinct().joinToString("\n")
                }
                val limit = if (isPlainCode) 12_000 else 6_000
                if (text.isBlank()) ToolResult(false, "链接里没读到正文")
                else ToolResult(true, "链接正文：\n" +
                    text.take(limit) +
                    if (text.length > limit)
                        "\n…（正文共 " + text.length +
                            " 字，已显示前 " + limit + " 字）" else "")
            }
        } catch (_: SecurityException) { ToolResult(false,
            "内网/本机地址不读，没办成")
        } catch (_: Exception) { ToolResult(false, "读链接失败，检查网络") }
    }))

/** write_file 解析结果：name/content 缺哪个哪个为 null，失败只问缺的那个。 */
internal data class WriteFileArgs(val name: String?, val content: String?)

/** JSON 残片里取一个字符串字段并反转义，取不到返回 null。 */
private fun writeFileJsonField(s: String, key: String): String? {
    val m = Regex("\"" + key + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        .find(s) ?: return null
    val raw = m.groupValues[1]
    val sb = StringBuilder()
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c == '\\' && i + 1 < raw.length) {
            when (val n = raw[i + 1]) {
                'n' -> { sb.append('\n'); i += 2 }
                't' -> { sb.append('\t'); i += 2 }
                'r' -> { sb.append('\r'); i += 2 }
                'u' -> {
                    val hex = raw.substring(i + 2,
                        minOf(i + 6, raw.length))
                    val code = hex.toIntOrNull(16)
                    if (code != null && hex.length == 4) {
                        sb.append(code.toChar()); i += 6
                    } else { sb.append(n); i += 2 }
                }
                else -> { sb.append(n); i += 2 }
            }
        } else { sb.append(c); i++ }
    }
    return sb.toString()
}

/** 文件名后面的部分洗成内容：剥分隔符/目录词/填充词/外层引号。 */
private fun cleanWriteContent(rest: String): String {
    var c = rest.trim()
    val hadSep = c.firstOrNull() in
        listOf('：', ':', '，', ',', '、', ';', '；')
    c = c.trimStart('：', ':', '，', ',', '、', ';', '；',
        ' ', '\t', '\n', '\r')
    // 「备忘.txt 到下载目录：内容」目录词不是内容
    c = c.replace(Regex(
        "^(到|在)?(下载目录|文档目录|图片目录|视频目录|音乐目录|相册)" +
            "[里中]?\\s*[:：]?\\s*"), "")
    for (w in listOf("内容是", "内容为", "追加写入", "写上", "写入", "写进")) {
        if (c.startsWith(w)) {
            c = c.removePrefix(w).trimStart('：', ':', '，', ',',
                '、', ';', '；', ' ', '\t', '\n', '\r')
            break
        }
    }
    if (!hadSep) {
        // 空格分隔时的填充词，只在后面跟分隔符时剥，
        // 防把「写一封信」这类正文开头误剥
        for (w in listOf("追加", "加上", "写", "加")) {
            if (c.startsWith(w) && c.length > w.length &&
                c[w.length] in listOf(' ', '：', ':', '\t', '\n')) {
                c = c.removePrefix(w).trimStart('：', ':', ' ',
                    '\t', '\n', '\r')
                break
            }
        }
    }
    c = c.trim().removeSuffix("\"}").trim()
    if (c.length >= 2 &&
        ((c.first() == '「' && c.last() == '」') ||
            (c.first() == '"' && c.last() == '"') ||
            (c.first() == '\'' && c.last() == '\'')))
        c = c.substring(1, c.length - 1).trim()
    return c
}

/** 文件名前面的部分洗成内容（内容在前、文件名在后的说法）。 */
private fun cleanWriteHead(head: String): String {
    var h = head.trim().trimEnd('：', ':', '，', ',', '、', ' ')
    for (w in listOf("写入文件", "写到文件", "写文件", "保存文件",
        "新建文件")) {
        if (h.startsWith(w)) {
            h = h.removePrefix(w).trimStart('：', ':', '，', ',',
                '、', ' ', '\t', '\n', '\r')
            break
        }
    }
    for (w in listOf("请帮我", "帮我", "请", "把", "将")) {
        if (h.startsWith(w) && h.length > w.length) {
            h = h.removePrefix(w).trim()
            break
        }
    }
    // 尾巴上的动作词/目录词不是内容，剥两轮（如「保存到下载目录」）
    repeat(2) {
        for (w in listOf("追加写入到", "追加到", "保存到", "存到",
            "写进", "写入", "写到", "放到", "追加", "写",
            "下载目录里的", "下载目录里", "下载目录", "文档目录",
            "图片目录", "视频目录", "音乐目录", "相册里", "相册",
            "里的", "里", "中", "到")) {
            if (h.endsWith(w) && h.length > w.length) {
                h = h.removeSuffix(w).trim()
                    .trimEnd('：', ':', '，', ',', '、', ' ')
                break
            }
        }
    }
    if (h in listOf("写文件", "写入文件", "写到文件", "追加",
        "下载目录", "文档目录", "相册")) return ""
    return h.trim()
}

/**
 * 写文件参数解析（放宽）：模型转来的文本形状不一——没冒号空格分隔、
 * 换行分隔、内容在文件名前面、带 JSON 残片、文件名没扩展名、
 * 「文件名：x 内容：y」标注式——都尽量真写成，
 * 不因形状不对就失败、更不教用户换说法。
 * 追加/覆盖与目录判定仍由调用方按原话判，这里只拆文件名和内容。
 */
internal fun parseWriteFileArgs(raw: String): WriteFileArgs {
    var s = raw.trim()
    if (s.isEmpty()) return WriteFileArgs(null, null)
    if (s.startsWith("{")) {
        val textField = writeFileJsonField(s, "text")
        val contentField = writeFileJsonField(s, "content")
            ?: writeFileJsonField(s, "body")
        if (textField != null && textField.isNotBlank() &&
            contentField == null)
            return parseWriteFileArgs(textField)
        val jName = (if (contentField != null) textField else null)
            ?: writeFileJsonField(s, "name")
            ?: writeFileJsonField(s, "filename")
            ?: writeFileJsonField(s, "file")
            ?: writeFileJsonField(s, "path")
                ?.substringAfterLast('/')
        val jContent = contentField ?: textField
        if (jName != null || jContent != null)
            return WriteFileArgs(
                jName?.trim()?.ifEmpty { null },
                jContent?.trim()?.ifEmpty { null })
        s = s.trim('{', '}', '"', ' ')
    }
    s = s.trim().removeSuffix("\"}").trim()
    // 标注式：文件名：备忘.txt 内容：要写的话。
    // 标签前面已有带扩展名的文件名时不认标注，
    // 防把正文里的「名称：张三」误认成文件名
    val labelMatch = Regex("(?:文件名|名称)\\s*[:：]\\s*([^\\s，,；;]+)")
        .find(s)
    val firstFileAt = cachedRegexBuiltinPlugins47.find(s)
        ?.range?.first ?: Int.MAX_VALUE
    val labelName = labelMatch
        ?.takeIf { it.range.first < firstFileAt }
        ?.groupValues?.get(1)
    if (labelName != null) {
        val labelContent = Regex("内容\\s*[:：]\\s*([\\s\\S]+)")
            .find(s)?.groupValues?.get(1)?.let { cleanWriteContent(it) }
        return WriteFileArgs(labelName,
            labelContent?.ifEmpty { null })
    }
    // 带扩展名的文件名：优先扩展名和名字里都有字母/汉字的，
    // 防把内容里的版本号「版本1.2」误认成文件名（纯数字
    // 扩展名多半是版本号，真扩展名带字母）；没有这种候选
    // 再退回名字有字母的、最后第一个，不丢旧形状
    val candidates = cachedRegexBuiltinPlugins47.findAll(s).toList()
    val nameMatch = candidates.firstOrNull { m ->
        m.value.substringBeforeLast('.').any { it.isLetter() } &&
            m.value.substringAfterLast('.').any { it.isLetter() }
    } ?: candidates.firstOrNull { m ->
        m.value.substringBeforeLast('.').any { it.isLetter() }
    } ?: candidates.firstOrNull()
    if (nameMatch != null) {
        // 内容和文件名粘连（把明天开会写进备忘.txt）时，
        // 正则会把整串当文件名：按动作词切开，前面是内容
        var nameStart = nameMatch.range.first
        var name = nameMatch.value
        val baseName = name.substringBeforeLast('.')
        for (w in listOf("追加写入到", "追加到", "保存到", "写进",
            "写入", "写到", "存到", "放到", "目录里的", "目录里")) {
            val at = baseName.lastIndexOf(w)
            if (at > 0 && at + w.length < baseName.length) {
                nameStart += at + w.length
                name = name.substring(at + w.length)
                break
            }
        }
        val after = cleanWriteContent(
            s.substring(nameStart + name.length))
        if (after.isNotEmpty())
            return WriteFileArgs(name, after)
        val before = cleanWriteHead(s.substring(0, nameStart))
        return WriteFileArgs(name, before.ifEmpty { null })
    }
    // 没扩展名：剥命令词后按「名字：内容 / 名字 内容」拆
    var body = s
    var hadCommand = false
    for (w in listOf("追加写入文件", "写入文件", "写到文件", "写文件",
        "保存文件", "新建文件", "追加写入", "追加")) {
        if (body.startsWith(w)) {
            body = body.removePrefix(w).trimStart('：', ':', '，',
                ',', '、', ' ', '\t', '\n', '\r')
            hadCommand = true
            break
        }
    }
    if (body.isEmpty()) return WriteFileArgs(null, null)
    val quoted = Regex(
        "^[「《\"']([^」》\"']{1,40})[」》\"']\\s*[:：]?\\s*([\\s\\S]*)$")
        .find(body)
    if (quoted != null) {
        val qName = quoted.groupValues[1].trim()
        val qContent = cleanWriteContent(quoted.groupValues[2])
        return WriteFileArgs(
            if ('.' in qName) qName else qName + ".txt",
            qContent.ifEmpty { null })
    }
    val colon = Regex(
        "^([^\\s：:，。！？!?；;]{1,40})[:：]\\s*([\\s\\S]+)$")
        .find(body)
    if (colon != null) {
        val left = colon.groupValues[1].trim()
            .substringAfterLast('/')
        if (left.isNotEmpty() && left !in listOf("内容", "下载目录",
                "文档目录", "相册"))
            return WriteFileArgs(
                if ('.' in left) left else left + ".txt",
                cleanWriteContent(colon.groupValues[2])
                    .ifEmpty { null })
    }
    val spaceAt = body.indexOfFirst { it.isWhitespace() }
    if (spaceAt > 0) {
        val left = body.substring(0, spaceAt).trim()
            .trim('「', '」', '，', ',', '、')
        val right = cleanWriteContent(body.substring(spaceAt + 1))
        if (left.length in 1..20 && right.isNotEmpty() &&
            left.none { it in "，。！？!?；;" })
            return WriteFileArgs(
                if ('.' in left) left else left + ".txt", right)
    }
    // 只剩一段：短的当文件名问内容，长的当内容问文件名；
    // 带命令词时整段是内容（如「写文件：明天开会」剥完剩内容）
    return if (!hadCommand && body.length <= 20 &&
        body.none { it.isWhitespace() })
        WriteFileArgs(
            if ('.' in body) body else body + ".txt", null)
    else WriteFileArgs(null, cleanWriteContent(body).ifEmpty { null })
}

internal fun builtinPackFiles(): Pair<PluginManifest, Plugin> =
    builtinPack("files", "文件管理", listOf(
        SimpleTool("找文件", "find_file",
            "在手机存储里按名字或类型找文件，如找 apk 安装包、找文件 名字、最近下载",
            listOf("找文件", "下载目录有什么", "最近下载"), Risk.SAFE) action@{ ctx, t ->
            // 类型词：说 apk/安装包就按扩展名找全机，不只下载目录顶层
            val lower = t.lowercase()
            val ext = when {
                "apk" in lower || "安装包" in t -> "apk"
                "zip" in lower || "压缩包" in t -> "zip"
                "pdf" in lower -> "pdf"
                else -> ""
            }
            var kw = t.replace("找文件", "").replace("下载目录有什么", "")
                .replace("最近下载", "")
            if (ext.isNotEmpty()) kw = ""
            else kw = kw.trim().trim('：', ':', ' ')
            if (ext.isEmpty() && looksLikeSentenceKeyword(kw))
                return@action ToolResult(false,
                    "这句不像具体文件名，没按整句搜。" +
                        "告诉我具体文件名就找，想扫全盘也告诉我")
            val root = storageRoot()
            val download = downloadDir()
            if (root == null || !root.canRead()) {
                ToolResult(false,
                    "读不了手机存储：去设置→权限开「文件访问」再试")
            } else {
                // 与删文件共用同一套扫描边界，列得出的就删得掉
                val r = if (ext.isEmpty() && kw.isEmpty()) {
                    val kids = download?.listFiles()
                    if (kids == null)
                        ScanResult(emptyList(), false, false)
                    else ScanResult(
                        kids.filter { it.isFile }, false, true)
                } else discoverFiles(ctx, root,
                    if (ext.isNotEmpty()) setOf(ext) else emptySet(),
                    kw)
                val sorted = r.files.sortedByDescending {
                    it.lastModified() }
                val label = when {
                    ext.isNotEmpty() -> ext.uppercase() + " 文件"
                    kw.isNotEmpty() -> "带「" + kw + "」的文件"
                    else -> "最近下载"
                }
                if (sorted.isEmpty()) {
                    if (!r.readable || r.truncated) ToolResult(false,
                        "没扫完（读不了或文件太多），不能确定有没有" +
                            label + "，再试一次或说清目录")
                    else ToolResult(true,
                        (if (ext.isEmpty() && kw.isEmpty())
                            "下载目录里没有文件"
                        else "手机存储里没找到" + label +
                            "（应用私有目录没扫）"))
                } else ToolResult(true,
                    (if (r.truncated) "已扫到的有 " else "找到 ") +
                        sorted.size + " 个" + label +
                        "，最近的在前：\n" +
                        sorted.take(30).joinToString("\n") { f ->
                            f.name + "（" + fmtFileSize(f.length()) +
                                "）\n  " + relPath(f)
                        } + (if (sorted.size > 30)
                            "\n…还有 " + (sorted.size - 30) +
                                " 个没列" else "") +
                        (if (r.truncated)
                            "\n没扫完，可能还有漏的" else "") +
                        if (ext.isNotEmpty())
                            "\n要删就说「删除全部" + ext +
                                "」，我直接删" else "")
            }
        },
        SimpleTool("删文件", "delete_files",
            "删除手机存储里的文件：按类型批量删（如删除下载目录里全部apk安装包）、" +
                "按路径删（如删除 /Download/a.apk）、按名字删（如删除文件 报告.pdf）、" +
                "删带序号的重复下载副本（如删除下载目录里 AP2.apk 带序号的副本）。" +
                "用户刚列完文件说「全部删除」时，把范围写进 text，如「删除下载目录里全部apk」。" +
                "删文件用这个，不要把中文句子丢给终端，也不要在正文里仿冒直达标注假报已删",
            listOf("删除文件", "删掉文件", "删除安装包", "清理安装包",
                "删除apk", "删掉apk", "删除副本", "清理副本")) { ctx, t ->
            runDeleteFiles(ctx, t)
        },
        SimpleTool("列目录", "list_files",
            "列出手机存储某个目录里的文件，如列目录 下载目录、列出目录 /Download",
            listOf("列目录", "列出目录", "目录里有什么", "文件夹里有什么"),
            Risk.SAFE) { _, t ->
            val root = storageRoot()
            val dir = pathsInText(t).firstNotNullOfOrNull {
                resolveStoragePath(it) } ?: dirWordInText(t) ?: root
            if (root == null || dir == null || !dir.canRead())
                ToolResult(false,
                    "读不了这个目录：去设置→权限开「文件访问」再试")
            else if (!dir.isDirectory)
                ToolResult(false, relPath(dir) + " 不是目录")
            else {
                val listed = dir.listFiles()
                if (listed == null) ToolResult(false,
                    "读不了 " + relPath(dir) +
                        " 里面有什么，不能说它是空的")
                else {
                    val hidden = listed.count {
                        it.name.startsWith(".") }
                    val kids = listed
                        .filter { !it.name.startsWith(".") }
                        .sortedWith(compareByDescending<File> {
                            it.isDirectory }
                            .thenByDescending { it.lastModified() })
                    val hiddenNote = if (hidden > 0)
                        "（另有 " + hidden + " 个隐藏项没列）" else ""
                    if (kids.isEmpty()) ToolResult(true,
                        relPath(dir) +
                            if (hidden > 0)
                                " 里没有非隐藏项" + hiddenNote
                            else " 是空的")
                    else ToolResult(true,
                        relPath(dir) + " 里有 " + kids.size +
                            " 项" + hiddenNote + "：\n" +
                            kids.take(50).joinToString("\n") { f ->
                                if (f.isDirectory) "📁 " + f.name + "/"
                                else f.name + "（" +
                                    fmtFileSize(f.length()) + "）"
                            } + if (kids.size > 50)
                                "\n…还有 " + (kids.size - 50) +
                                    " 项没列" else "")
                }
            }
        },
        SimpleTool("读文件", "read_file",
            "读取手机存储里一个文本文件的内容，如读文件 报告.txt、读文件 /Download/a.txt",
            listOf("读文件", "读取文件", "查看文件内容", "看文件内容"),
            Risk.SAFE) { ctx, t ->
            val scan = locateFileScan(t, ctx)
            val f = scan.files.firstOrNull()
            if (ambiguousLocateText(scan) != null)
                ToolResult(false, ambiguousLocateText(scan)!!)
            else if (f == null) ToolResult(false,
                locateMissText(scan, "这个文件"))
            else if (!f.isFile) ToolResult(false,
                relPath(f) + " 不是文件，读不了内容")
            else {
                // 只读前 256KB：大文件全量进内存会爆，
                // 展示本就只取前 8000 字
                val bytes = runCatching {
                    f.inputStream().use { input ->
                        val buf = ByteArray(256 * 1024)
                        var total = 0
                        while (total < buf.size) {
                            val n = input.read(buf, total,
                                buf.size - total)
                            if (n < 0) break
                            total += n
                        }
                        buf.copyOf(total)
                    }
                }.getOrNull()
                when {
                    bytes == null -> ToolResult(false,
                        "读不了 " + relPath(f) + "，可能没权限")
                    bytes.take(4096).any { it == 0.toByte() } ->
                        ToolResult(false, relPath(f) +
                            " 不是文本文件，读不了内容（" +
                            fmtFileSize(f.length()) + "）")
                    else -> {
                        val text = String(bytes, Charsets.UTF_8)
                        val fileTruncated = f.length() > bytes.size
                        ToolResult(true, relPath(f) + " 内容：\n" +
                            text.take(8000) + when {
                                fileTruncated ->
                                    "\n…文件共 " +
                                        fmtFileSize(f.length()) +
                                        "，只读了前256KB、只显示前8000字，后面没读"
                                text.length > 8000 ->
                                    "\n…后面还有 " +
                                        (text.length - 8000) +
                                        " 字没显示"
                                else -> ""
                            })
                    }
                }
            }
        },
        SimpleTool("写文件", "write_file",
            "把内容写进手机存储的文件，如写文件 备忘.txt：内容；" +
                "说追加就追加，不说就覆盖；没写目录默认存下载目录",
            listOf("写文件", "写入文件", "写到文件")) { _, t ->
            val root = storageRoot()
            val args = parseWriteFileArgs(t)
            val name = args.name
            val content = args.content
            if (root == null) ToolResult(false,
                "没写成：读不到手机存储，检查文件访问权限")
            else if (name == null && content == null)
                ToolResult(false,
                    "没写成：还没说写进哪个文件、写什么内容，" +
                        "先告诉我文件名")
            else if (name == null) ToolResult(false,
                "没写成：内容有了，还没说写进哪个文件，" +
                    "告诉我文件名就写")
            else if (content == null) ToolResult(false,
                "没写成：还没说要写什么内容，告诉我内容就写进" +
                    name)
            else {
                val dir = dirWordInText(t) ?: downloadDir() ?: root
                // 只认和文件名对得上的路径，内容里提到的别的路径
                // 不能把文件写偏
                val f = pathsInText(t)
                    .mapNotNull { resolveStoragePath(it) }
                    .firstOrNull {
                        it.name == name ||
                            it.name == name.removeSuffix(".txt")
                    } ?: File(dir, name)
                val parent = f.parentFile
                when {
                    f.isDirectory -> ToolResult(false,
                        relPath(f) + " 是文件夹，写不进去，未写入")
                    parent != null && !parent.exists() &&
                        !parent.mkdirs() -> ToolResult(false,
                        "建不了目录 " + relPath(parent) + "，未写入")
                    "追加" in t ->
                        if (appendTextVerified(f, content))
                            ToolResult(true, "已追加写入 " +
                                relPath(f) + "（" +
                                fmtFileSize(f.length()) +
                                ")")
                        else ToolResult(false, "追加失败 " +
                            relPath(f) + "，原文件已恢复原长度")
                    atomicWriteText(f, content) ->
                        ToolResult(true, "已写入 " + relPath(f) +
                            "（" + fmtFileSize(f.length()) +
                            ")")
                    else -> ToolResult(false, "写不进去 " +
                        relPath(f) +
                        "，检查文件访问权限，原文件没动")
                }
            }
        },
        SimpleTool("移动文件", "move_file",
            "移动或重命名手机存储里的文件，如把 a.txt 移动到下载目录、" +
                "移动文件 /Download/a.txt 到 /Documents/",
            listOf("移动文件", "移走文件")) { ctx, t ->
            val scan = locateFileScan(t, ctx)
            val src = scan.files.firstOrNull()
            val destDir = pathsInText(t).mapNotNull {
                resolveStoragePath(it) }
                .firstOrNull { it != src && it.isDirectory }
                ?: dirWordInText(t)
            if (ambiguousLocateText(scan) != null)
                ToolResult(false, ambiguousLocateText(scan)!!)
            else if (src == null || !src.exists())
                ToolResult(false,
                    locateMissText(scan, "要移动的文件"))
            else if (destDir == null)
                ToolResult(false,
                    "没移动：还没说把 " + src.name +
                        " 移到哪，告诉我目标目录就行")
            else if (destDir.exists() && !destDir.isDirectory)
                ToolResult(false, relPath(destDir) +
                    " 不是文件夹，移动不了，未移动")
            else if (!destDir.exists() && !destDir.mkdirs())
                ToolResult(false, "建不了目标目录 " +
                    relPath(destDir) + "，未移动")
            else try {
                val dest = uniqueDest(destDir, src.name)
                val srcLen = if (src.isFile) src.length() else -1L
                // 先 rename；不成再复制，复制核长度+哈希
                // 通过了才删源，失败清残缺目标、源不动
                val renamed = AtomicFileStore
                    .renameNoOverwrite(src, dest)
                when {
                    renamed && dest.exists() && !src.exists() &&
                        (srcLen < 0 || dest.length() == srcLen) ->
                        ToolResult(true, "已移动到 " + relPath(dest))
                    renamed -> ToolResult(false,
                        "移动后对不上（目标 " + relPath(dest) +
                            "，源" +
                            (if (src.exists()) "还在" else "已不在") +
                            "），确认不了移动成功")
                    src.isDirectory -> ToolResult(false,
                        "文件夹跨目录移动失败，可能没权限，未移动")
                    !copyVerified(src, dest) -> ToolResult(false,
                        if (dest.exists())
                            "复制到目标时失败，残缺文件还在 " +
                                relPath(dest) + " 且清不掉；" +
                                "源文件没动，未移动"
                        else "复制到目标时失败，残缺文件已清理；" +
                            "源文件没动，未移动")
                    deleteOneFile(ctx, src) -> ToolResult(true,
                        "已移动到 " + relPath(dest) +
                            "（复制已核长度和哈希）")
                    else -> ToolResult(false, "已复制到 " +
                        relPath(dest) + "，但源文件删不掉，" +
                        "现在两处都有，未算移动成功")
                }
            } catch (_: Exception) {
                ToolResult(false, "移动失败，可能没权限，源文件未删")
            }
        },
        SimpleTool("复制文件", "copy_file",
            "复制手机存储里的文件到另一个目录，如把 a.txt 复制到下载目录",
            listOf("复制文件", "拷贝文件")) { ctx, t ->
            val scan = locateFileScan(t, ctx)
            val src = scan.files.firstOrNull()
            val destDir = pathsInText(t).mapNotNull {
                resolveStoragePath(it) }
                .firstOrNull { it != src && it.isDirectory }
                ?: dirWordInText(t)
            if (ambiguousLocateText(scan) != null)
                ToolResult(false, ambiguousLocateText(scan)!!)
            else if (src == null)
                ToolResult(false,
                    locateMissText(scan, "要复制的文件"))
            else if (!src.isFile)
                ToolResult(false, relPath(src) +
                    " 不是文件，复制不了，未复制")
            else if (destDir == null)
                ToolResult(false,
                    "没复制：还没说把 " + src.name +
                        " 复制到哪，告诉我目标目录就行")
            else if (destDir.exists() && !destDir.isDirectory)
                ToolResult(false, relPath(destDir) +
                    " 不是文件夹，复制不了，未复制")
            else if (!destDir.exists() && !destDir.mkdirs())
                ToolResult(false, "建不了目标目录 " +
                    relPath(destDir) + "，未复制")
            else {
                val dest = uniqueDest(destDir, src.name)
                if (copyVerified(src, dest) &&
                    dest.length() == src.length())
                    ToolResult(true, "已复制到 " + relPath(dest) +
                        "（" + fmtFileSize(dest.length()) +
                        "，已核长度和哈希）")
                else ToolResult(false,
                    if (dest.exists())
                        "复制失败，残缺文件还在 " + relPath(dest) +
                            " 且清不掉；源文件没动"
                    else "复制失败，可能没权限，残缺文件已清理，未复制")
            }
        },
        SimpleTool("新建文件夹", "make_directory",
            "在手机存储里新建文件夹，如新建文件夹 资料、" +
                "新建文件夹 /Download/资料；没写目录默认建在下载目录",
            listOf("新建文件夹", "创建文件夹", "新建目录",
                "创建目录", "建个文件夹")) { _, t ->
            val root = storageRoot()
            val byPath = pathsInText(t).firstNotNullOfOrNull {
                resolveStoragePath(it) }
            var name = t
            for (w in listOf("新建文件夹", "创建文件夹", "新建目录",
                "创建目录", "建个文件夹", "在下载目录", "下载目录里",
                "下载目录", "里", "的"))
                name = name.replace(w, "")
            name = name.trim().trim('：', ':', '，', ',', ' ',
                '「', '」')
            val dir = byPath ?: if (name.isNotEmpty() &&
                !name.contains('/') && root != null)
                File(dirWordInText(t) ?: downloadDir() ?: root, name)
            else null
            when {
                dir == null -> ToolResult(false,
                    "没建：还没说文件夹叫什么，告诉我名字就建")
                dir.isDirectory -> ToolResult(true,
                    relPath(dir) + " 这个文件夹已经有了")
                dir.exists() -> ToolResult(false,
                    relPath(dir) + " 已经有个同名文件，不是文件夹，" +
                        "没新建；换个名字或先处理这个文件")
                dir.mkdirs() && dir.isDirectory -> ToolResult(true,
                    "已新建文件夹 " + relPath(dir))
                else -> ToolResult(false,
                    "建不了 " + relPath(dir) +
                        "，检查文件访问权限，未新建")
            }
        },
        SimpleTool("文件信息", "file_info",
            "查手机存储里一个文件的大小、修改时间，如文件信息 报告.pdf",
            listOf("文件信息", "查看文件信息"), Risk.SAFE) { ctx, t ->
            val scan = locateFileScan(t, ctx)
            val f = scan.files.firstOrNull() ?: pathsInText(t)
                .firstNotNullOfOrNull { resolveStoragePath(it) }
            if (ambiguousLocateText(scan) != null)
                ToolResult(false, ambiguousLocateText(scan)!!)
            else if (f == null || !f.exists()) ToolResult(false,
                locateMissText(scan, "这个文件"))
            else {
                val time = SimpleDateFormat("yyyy-MM-dd HH:mm",
                    Locale.CHINA).format(Date(f.lastModified()))
                if (f.isDirectory) {
                    val kids = f.listFiles()
                    ToolResult(true,
                        relPath(f) + " 是文件夹，" +
                            (if (kids == null)
                                "里面读不了，项数不知道"
                            else "里面 " + kids.size + " 项" +
                                (kids.count {
                                    it.name.startsWith(".") }
                                    .takeIf { it > 0 }?.let {
                                        "（含 " + it + " 个隐藏项）"
                                    } ?: "")) +
                            "，修改于 " + time)
                }
                else ToolResult(true,
                    relPath(f) + "，" + fmtFileSize(f.length()) +
                        "，修改于 " + time)
            }
        },
        SimpleTool("查应用", "check_app", "查某个应用装没装",
            listOf("装了没", "有没有装"), Risk.SAFE) { ctx, t ->
            val name = appPossessionName(t).ifEmpty {
                t.replace("装了没", "").replace("有没有装", "")
                    .trim().trim('：', ':', ' ', '？', '?')
            }
            if (name.isEmpty()) ToolResult(false, "说清查哪个应用")
            else {
                val pm = ctx.packageManager
                val now = System.currentTimeMillis()
                val labels = appLabelCache?.takeIf {
                    now - it.first < 60_000 }?.second ?: run {
                    val all = runCatching {
                        pm.getInstalledApplications(0)
                    }.getOrNull()?.mapNotNull { app ->
                        runCatching {
                            pm.getApplicationLabel(app).toString()
                        }.getOrNull()
                    }?.distinct()
                    if (all != null) appLabelCache = now to all
                    all
                }
                if (labels == null) ToolResult(false,
                    "应用列表读不了，查不了装没装")
                else {
                val allHits = labels.filter {
                    name.lowercase() in it.lowercase()
                }
                val hits = allHits.take(8)
                if (hits.isEmpty()) ToolResult(false,
                    "在系统让本应用看到的应用列表里没找到带「" + name +
                        "」的：可能没装，也可能装了但系统没让" +
                        "本应用看到全部应用，不能确定没装")
                else ToolResult(true, "已装：" + hits.joinToString("、") +
                    (if (allHits.size > hits.size)
                        "（共匹配 " + allHits.size +
                            " 个，只列前8个）" else "") +
                    if (allHits.size == 1)
                        "。说「打开" + hits[0] + "」就能打开" else "")
                }
            }
        }))

internal fun builtinPackSettings(): Pair<PluginManifest, Plugin> =
    builtinPack("settings", "系统设置", listOf(SimpleTool("打开设置页", "open_settings",
        "打开 WiFi/蓝牙/显示/声音/电池等系统设置页",
        listOf("打开WiFi设置", "打开wifi设置", "打开WIFI设置",
            "打开蓝牙设置", "打开显示设置", "打开声音设置",
            "打开电池设置", "打开系统设置", "打开设置")) { ctx, t ->
        val lower = t.lowercase()
        val action = when {
            "wifi" in lower || "wi-fi" in lower ->
                android.provider.Settings.ACTION_WIFI_SETTINGS
            "蓝牙" in t -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
            "显示" in t -> android.provider.Settings.ACTION_DISPLAY_SETTINGS
            "声音" in t -> android.provider.Settings.ACTION_SOUND_SETTINGS
            "电池" in t -> android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
            "系统设置" in t || t.trim() == "打开设置" ->
                android.provider.Settings.ACTION_SETTINGS
            else -> ""
        }
        if (action.isEmpty()) ToolResult(false,
            "没听清打开哪个设置，未打开，告诉我是 WiFi、蓝牙还是系统设置")
        else try {
            openedIntentResult(ctx, "系统设置", Intent(action)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                "已打开系统设置")
        } catch (_: Exception) { ToolResult(false, "设置页打不开，没办成") }
    }))

internal fun builtinPackCalendar(): Pair<PluginManifest, Plugin> =
    builtinPack("calendar", "日程", listOf(
        SimpleTool("新建日程", "add_calendar",
            "打开系统日历新建日程，填好标题时间，确认再保存",
            listOf("新建日程", "加日程", "日历提醒")) { ctx, t ->
            val title = t.replace("新建日程", "").replace("加日程", "")
                .replace("日历提醒", "").trim().trim('：', ':', ' ')
            if (title.isEmpty()) ToolResult(false,
                "没建日程：还没说日程内容，告诉我什么时候做什么就建")
            else try {
                val cal = java.util.Calendar.getInstance()
                // 具体日期优先:12月20日;没写年份按今年,过了算明年
                val md = cachedRegexBuiltinPlugins48.find(title)
                if (md != null) {
                    val month = md.groupValues[1].toInt()
                    val day = md.groupValues[2].toInt()
                    val valid = runCatching {
                        java.time.LocalDate.of(
                            cal.get(java.util.Calendar.YEAR),
                            month, day)
                    }.isSuccess
                    if (!valid) throw IllegalArgumentException("date")
                    cal.set(java.util.Calendar.MONTH, month - 1)
                    cal.set(java.util.Calendar.DAY_OF_MONTH, day)
                    if (cal.timeInMillis <
                        System.currentTimeMillis() - 86400_000L)
                        cal.add(java.util.Calendar.YEAR, 1)
                } else when {
                    "后天" in title -> cal.add(
                        java.util.Calendar.DAY_OF_YEAR, 2)
                    "明天" in title -> cal.add(
                        java.util.Calendar.DAY_OF_YEAR, 1)
                }
                val hm = cachedRegexBuiltinPlugins49
                    .find(title)
                if (hm != null) {
                    var hour = hm.groupValues[1].toInt()
                    val minute = when (hm.groupValues[2]) {
                        "半" -> 30
                        "" -> 0
                        else -> hm.groupValues[2].toInt()
                    }
                    if (hour !in 0..23 || minute !in 0..59)
                        throw IllegalArgumentException("time")
                    // 下午/晚上/中午:1-11点按下午算
                    if (hour in 1..11 && listOf(
                            "下午", "晚上", "傍晚", "中午")
                            .any { it in title }) hour += 12
                    cal.set(java.util.Calendar.HOUR_OF_DAY, hour)
                    cal.set(java.util.Calendar.MINUTE, minute)
                }
                cal.set(java.util.Calendar.SECOND, 0)
                val intent = Intent(Intent.ACTION_INSERT).apply {
                    data = android.provider.CalendarContract.Events.CONTENT_URI
                    putExtra(android.provider.CalendarContract.Events.TITLE,
                        title)
                    putExtra(android.provider.CalendarContract
                        .EXTRA_EVENT_BEGIN_TIME, cal.timeInMillis)
                    putExtra(android.provider.CalendarContract
                        .EXTRA_EVENT_END_TIME, cal.timeInMillis + 3600_000)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                openedIntentResult(ctx, "日历新建", intent,
                    "已打开日历新建「" + title.take(40) +
                        "」，确认再保存")
            } catch (_: Exception) {
                ToolResult(false,
                    "日程没新建：日期/时间不对或日历打不开")
            }
        },
        SimpleTool("打开日历", "open_calendar", "打开系统日历",
            listOf("打开日历", "看日历")) { ctx, _ ->
            try {
                openedIntentResult(ctx, "日历",
                    Intent(Intent.ACTION_VIEW,
                        android.provider.CalendarContract.CONTENT_URI
                            .buildUpon().appendPath("time")
                            .appendPath(System.currentTimeMillis()
                                .toString()).build())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    "已打开日历")
            } catch (_: Exception) { ToolResult(false, "日历打不开") }
        }))
