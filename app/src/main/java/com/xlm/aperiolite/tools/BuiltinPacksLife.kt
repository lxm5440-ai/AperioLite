package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.ErrorText
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.provider.MediaStore
import android.content.Intent
import android.os.Environment
import com.xlm.aperiolite.core.OneShotChat
import com.xlm.aperiolite.core.OneShotException
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.core.translateFailureText
import com.xlm.aperiolite.data.Store
import okhttp3.Request
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 内置插件包（原 BuiltinPlugins.registerAll 内 listOf 元素逐个抽出，顺序不变）：qr, ledger, countdown, texttools, quickopen, netspeed, deviceinfo, todo, habit, translate, mediagen

internal fun builtinPackQr(): Pair<PluginManifest, Plugin> =
    builtinPack("qr", "二维码生成", listOf(SimpleTool("生成二维码", "make_qr",
        "把文字/链接生成二维码图片存到相册 Aperio 文件夹",
        listOf("生成二维码", "做二维码")) { ctx, t ->
        val body = t.replace("生成二维码", "").replace("做二维码", "")
            .trim().trim('：', ':', ' ')
        if (body.isEmpty()) ToolResult(false,
            "说清内容，如「生成二维码 https://…」")
        else try {
            val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                body, com.google.zxing.BarcodeFormat.QR_CODE, 720, 720)
            val bmp = android.graphics.Bitmap.createBitmap(720, 720,
                android.graphics.Bitmap.Config.RGB_565)
            for (x in 0 until 720) for (y in 0 until 720)
                bmp.setPixel(x, y, if (matrix[x, y])
                    android.graphics.Color.BLACK
                    else android.graphics.Color.WHITE)
            val name = "二维码-" + SimpleDateFormat("MMdd-HHmmss",
                Locale.CHINA).format(Date()) + ".png"
            val out = java.io.ByteArrayOutputStream()
            val compressed = bmp.compress(
                android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            if (!compressed || out.size() == 0)
                throw IllegalStateException("compress")
            val saved = saveBytesPublic(ctx,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_PICTURES, "Aperio", name,
                "image/png", out.toByteArray())
            ToolResult(true, "二维码已存到相册 Aperio 文件夹：" +
                saved.name + "（已回读核对）")
        } catch (_: Exception) {
            ToolResult(false, "二维码没生成，内容可能太长")
        }
    }))

internal fun builtinPackLedger(): Pair<PluginManifest, Plugin> =
    builtinPack("ledger", "记账", listOf(SimpleTool("记账", "ledger",
        "记一笔账/看本月账本合计", listOf("记账", "看账本")) { ctx, t ->
        val f = File(ctx.filesDir, "ledger.txt")
        if ("看账本" in t) {
            val month = SimpleDateFormat("yyyy-MM", Locale.CHINA)
                .format(Date())
            val allLines = readLinesOrNull(f)
            if (allLines == null) ToolResult(false,
                "账本文件读不了，未读取（没动原文件）")
            else {
                val lines = allLines.filter { it.startsWith(month) }
                if (lines.isEmpty()) ToolResult(true, "本月还没有账")
                else {
                    val sum = lines.sumOf {
                        cachedRegexBuiltinPlugins50.find(it)
                            ?.groupValues?.get(1)?.toDoubleOrNull()
                            ?: 0.0 }
                    val unparsed = lines.count {
                        cachedRegexBuiltinPlugins50
                            .find(it) == null }
                    ToolResult(true, "本月共 " + lines.size +
                        " 笔，合计 " +
                        String.format(Locale.CHINA, "%.2f", sum) +
                        " 元" +
                        (if (unparsed > 0)
                            "（其中 " + unparsed +
                                " 笔金额读不出来，没算进合计）"
                        else "") + "：\n" +
                        lines.takeLast(15).joinToString("\n") +
                        if (lines.size > 15)
                            "\n（只列最近15笔）" else "")
                }
            }
        } else {
            val body = t.replace("记账", "").trim().trim('：', ':', ' ')
                .replace("\n", " ").replace("\r", " ")
            val amt = cachedRegexBuiltinPlugins51
                .findAll(body).lastOrNull()
                ?.groupValues?.get(1)?.toDoubleOrNull()
            if (body.isEmpty() || amt == null) ToolResult(false,
                "说清账目，如「记账 午饭35」")
            else {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm",
                    Locale.CHINA).format(Date())
                if (!appendTextVerified(f, stamp + " " +
                        body.take(80) + " " + amt + "\n"))
                    ToolResult(false,
                        "没记上，账本文件写失败（原账本没动）")
                else {
                    // 账本别无限长：超过 2000 行只留最近 1500 行；
                    // 原子写，清理失败原账本还在，要明说
                    val all = readLinesOrNull(f)
                    val trimOk = when {
                        all == null -> false
                        all.size > 2000 -> atomicWriteText(f,
                            all.takeLast(1500)
                                .joinToString("\n") + "\n")
                        else -> true
                    }
                    val note = (if (body.length > 80)
                        "（账目太长，只存前80字）" else "") +
                        if (all != null && all.size > 2000 && trimOk)
                            "（账本太长，已只留最近1500行）" else ""
                    if (!trimOk) ToolResult(false,
                        "已记账：" + body.take(40) + note +
                            "，但清理旧账失败，账没丢，" +
                            "账本会先留着全部记录")
                    else ToolResult(true,
                        "已记账：" + body.take(40) +
                            (if (body.length > 40) "…" else "") + note)
                }
            }
        }
    }))

internal fun builtinPackCountdown(): Pair<PluginManifest, Plugin> =
    builtinPack("countdown", "倒数日", listOf(SimpleTool("倒数日", "countdown",
        "记一个重要日子/看还有几天",
        listOf("倒数日", "还有几天到")) { ctx, t ->
        val f = File(ctx.filesDir, "countdown.txt")
        val dateM = cachedRegexBuiltinPlugins52
            .find(t)
        if (dateM != null) {
            val name = t.replace("倒数日", "")
                .replace(dateM.value, "").trim().trim('：', ':', ' ')
                .replace("|", " ").replace("\n", " ")
                .replace("\r", " ").trim()
                .ifEmpty { "重要日子" }
            val parsed = runCatching {
                java.time.LocalDate.of(
                    dateM.groupValues[1].toInt(),
                    dateM.groupValues[2].toInt(),
                    dateM.groupValues[3].toInt())
            }.getOrNull()
            if (parsed == null) ToolResult(false,
                "日期不对，如「倒数日 2027-01-01 元旦」")
            else {
                val date = parsed.toString()
                val existing = readLinesOrNull(f)
                if (existing == null) ToolResult(false,
                    "倒数日文件读不了，没敢覆盖写，未保存")
                else {
                    // 格式不对的旧行也原样留着，不顺手清掉
                    val kept = existing.filter {
                        it.isNotBlank() && !it.endsWith("|" + name)
                    }
                    if (atomicWriteText(f,
                            (kept + (date + "|" + name))
                                .joinToString("\n") + "\n"))
                        ToolResult(true,
                            "已记倒数日：" + name + " " + date)
                    else ToolResult(false,
                        "倒数日没存上，原文件没动")
                }
            }
        } else {
            val allLines = readLinesOrNull(f)
            if (allLines == null) ToolResult(false,
                "倒数日文件读不了，未读取")
            else {
            val lines = allLines.filter { "|" in it }
            val malformed = allLines.count {
                it.isNotBlank() && "|" !in it }
            if (lines.isEmpty()) ToolResult(true,
                "还没有倒数日，如「倒数日 2027-01-01 元旦」" +
                    if (malformed > 0)
                        "（另有 " + malformed +
                            " 行格式不对的旧记录没显示，也没删）"
                    else "")
            else {
                val today = java.time.LocalDate.now()
                val shown = lines.mapNotNull { line ->
                    val parts = line.split("|", limit = 2)
                    runCatching {
                        val d = java.time.LocalDate.parse(parts[0])
                        val days = java.time.temporal.ChronoUnit
                            .DAYS.between(today, d)
                        parts[1] + "（" + parts[0] + "）" + when {
                            days > 0 -> "还有 " + days + " 天"
                            days == 0L -> "就是今天"
                            else -> "已过 " + (-days) + " 天"
                        }
                    }.getOrNull()
                }
                if (shown.isEmpty()) ToolResult(false,
                    "倒数日记录格式不对，读不出来（原文件没动）")
                else ToolResult(true, shown.joinToString("\n") +
                    (if (shown.size < lines.size)
                        "\n（有 " + (lines.size - shown.size) +
                            " 条日期格式不对没显示，也没删）"
                    else "") +
                    if (malformed > 0)
                        "\n（另有 " + malformed +
                            " 行格式不对的旧记录没显示，也没删）"
                    else "")
            }
            }
        }
    }))

internal fun builtinPackTexttools(): Pair<PluginManifest, Plugin> =
    builtinPack("texttools", "文本工具", listOf(
        SimpleTool("字数统计", "word_count", "统计字数/行数",
            listOf("字数统计", "数一下字数"), Risk.SAFE) { _, t ->
            val body = t.replace("字数统计", "").replace("数一下字数", "")
                .trim().trim('：', ':', ' ')
            if (body.isEmpty()) ToolResult(false, "把文字发我")
            else ToolResult(true, "共 " + body.length + " 字，" +
                body.lines().size + " 行，不含空格 " +
                body.count { !it.isWhitespace() } + " 字")
        },
        SimpleTool("随机密码", "random_password",
            "生成随机密码并复制到剪贴板（不在聊天里显示明文）",
            listOf("随机密码", "生成密码")) { ctx, t ->
            val len = cachedRegexBuiltinPlugins53.find(t)?.groupValues?.get(1)
                ?.toIntOrNull()?.coerceIn(8, 32) ?: 16
            val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz" +
                "23456789!@#%*+-"
            val rnd = java.security.SecureRandom()
            val pwd = buildString {
                repeat(len) { append(chars[rnd.nextInt(chars.length)]) }
            }
            // 明文不进聊天历史/备份,只进剪贴板，并回读核对
            if (clipboardWriteVerified(ctx, pwd))
                ToolResult(true, "随机密码已生成并复制到剪贴板（" +
                    len + " 位，已回读核对，粘贴使用；" +
                    "不在聊天里显示）")
            else ToolResult(false,
                "随机密码已生成并尝试复制，但回读剪贴板对不上，" +
                    "不能确认剪贴板里就是它；先粘贴看看，" +
                    "不对就重新生成（明文不在聊天里显示）")
        },
        SimpleTool("随机数", "random_number", "抽一个随机数/掷骰子",
            listOf("随机数", "掷骰子", "抽个号"), Risk.SAFE) { _, t ->
            val max = cachedRegexBuiltinPlugins54.find(t)?.groupValues?.get(1)
                ?.toIntOrNull()?.coerceIn(2, 100000) ?: 6
            val v = java.security.SecureRandom().nextInt(max) + 1
            ToolResult(true, "1 到 " + max + " 抽中：" + v)
        }))

internal fun builtinPackQuickopen(): Pair<PluginManifest, Plugin> =
    builtinPack("quickopen", "快捷打开", listOf(
        SimpleTool("打开相机", "open_camera", "打开相机拍照",
            listOf("打开相机", "拍照")) { ctx, _ ->
            try {
                ctx.startActivity(Intent(
                    android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                ToolResult(true, "已打开相机")
            } catch (_: Exception) { ToolResult(false, "相机打不开") }
        },
        SimpleTool("打开相册", "open_gallery", "打开相册看照片",
            listOf("打开相册", "看相册")) { ctx, _ ->
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW,
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                ToolResult(true, "已打开相册")
            } catch (_: Exception) { ToolResult(false, "相册打不开") }
        },
        SimpleTool("打开下载目录", "open_downloads",
            "打开系统文件管理器的下载目录",
            listOf("打开下载目录", "打开文件管理器")) { ctx, _ ->
            try {
                ctx.startActivity(Intent(
                    android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                ToolResult(true, "已打开下载目录")
            } catch (_: Exception) {
                ToolResult(false, "文件管理器打不开")
            }
        }))

internal fun builtinPackNetspeed(): Pair<PluginManifest, Plugin> =
    builtinPack("netspeed", "网速测试", listOf(SimpleTool("网速测试", "net_speed",
        "测当前下载速度", listOf("网速测试", "测网速"), Risk.SAFE) { _, _ ->
        try {
            val req = Request.Builder()
                .url("https://www.bing.com/favicon.ico")
                .header("User-Agent", "Mozilla/5.0 Aperio").build()
            val t0 = System.nanoTime()
            var bytes = 0L
            // 连下 3 次小文件取总耗时，估个量级，不假装精确实测
            repeat(3) {
                sharedHttp.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful)
                        bytes += resp.body?.bytes()?.size ?: 0
                }
            }
            val sec = (System.nanoTime() - t0) / 1e9
            if (bytes == 0L || sec <= 0) ToolResult(false,
                "网速没测出来，检查网络")
            else ToolResult(true, "网络响应约 " +
                String.format(Locale.CHINA, "%.0f", sec * 1000 / 3) +
                " 毫秒/次，下载约 " +
                String.format(Locale.CHINA, "%.1f",
                    bytes * 8 / sec / 1000) + " Kbps（小文件估算）")
        } catch (_: Exception) {
            ToolResult(false, "网速测试失败，检查网络")
        }
    }))

internal fun builtinPackDeviceinfo(): Pair<PluginManifest, Plugin> =
    builtinPack("deviceinfo", "设备信息", listOf(SimpleTool("设备信息",
        "device_info", "型号、系统版本、屏幕和网络地址",
        listOf("设备信息", "手机型号", "安卓版本"), Risk.SAFE) { ctx, _ ->
        val dm = ctx.resources.displayMetrics
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        val ip = runCatching {
            val props = cm.getLinkProperties(cm.activeNetwork)
            props?.linkAddresses?.firstOrNull {
                it.address is java.net.Inet4Address
            }?.address?.hostAddress
        }.getOrNull().orEmpty()
        ToolResult(true, Build.MANUFACTURER + " " + Build.MODEL +
            "，Android " + Build.VERSION.RELEASE + "（API " +
            Build.VERSION.SDK_INT + "），屏幕 " + dm.widthPixels +
            "×" + dm.heightPixels +
            (if (ip.isNotEmpty()) "，IP " + ip else ""))
    }))

// 生态补齐批次：日常真好用、真实现、失败明说，不新增权限/依赖；
// 存储沿用随手记/记账的文件方式（filesDir 文本），不改 Store 结构
internal fun builtinPackTodo(): Pair<PluginManifest, Plugin> =
    builtinPack("todo", "待办清单", listOf(SimpleTool("待办清单", "todo_list",
        "加待办/看清单/完成/删除待办",
        listOf("加待办", "待办清单", "看待办", "完成待办", "删除待办")) action@{ ctx, t ->
        val f = File(ctx.filesDir, "todo.txt")
        val rawLines = readLinesOrNull(f)
            ?: return@action ToolResult(false,
                "待办文件读不了，未改动（没动原文件）")
        val malformed = rawLines.count {
            it.isNotBlank() && "|" !in it }
        fun save(list: List<Pair<String, String>>): Boolean {
            // 格式不对的旧行原样保留在文件尾，不顺手清掉
            val kept = rawLines.filter {
                it.isNotBlank() && "|" !in it }
            return atomicWriteText(f,
                (list.map { it.first + "|" + it.second } + kept)
                    .joinToString("\n") +
                    if (list.isEmpty() && kept.isEmpty()) ""
                    else "\n")
        }
        val items = rawLines.filter { "|" in it }.map {
            it.substringBefore("|") to it.substringAfter("|")
        }.toMutableList()
        fun pick(arg: String): Int =
            pickUniqueIndex(items.map { it.second }, arg)
        when {
            "完成待办" in t || "删除待办" in t -> {
                val arg = t.replace("完成待办", "").replace("删除待办", "")
                    .trim().trim('：', ':', ' ', '第', '条')
                if (arg.isEmpty()) return@action ToolResult(false,
                    "说清哪一条，如「完成待办1」或「删除待办 买菜」")
                val i = pick(arg)
                if (i == -2) return@action ToolResult(false,
                    "有几条待办都对上「" + arg + "」：" +
                        items.mapIndexed { idx, it ->
                            (idx + 1).toString() + "." + it.second
                        }.filter { arg in it }
                            .joinToString("、") +
                        "，分不清哪条，未改动；说编号，如「删除待办1」")
                if (i < 0) return@action ToolResult(false,
                    "没找到这条待办，未改动")
                if ("删除" in t) {
                    val gone = items.removeAt(i).second
                    if (save(items))
                        ToolResult(true, "已删除待办：" + gone)
                    else ToolResult(false,
                        "删除待办没存上，原清单没动")
                } else {
                    items[i] = "1" to items[i].second
                    if (save(items))
                        ToolResult(true, "已完成：" + items[i].second)
                    else ToolResult(false,
                        "完成待办没存上，原清单没动")
                }
            }
            "加待办" in t -> {
                val rawBody = t.replace("加待办", "").trim()
                    .trim('：', ':', ' ').replace("|", " ")
                val body = rawBody.take(120)
                if (body.isEmpty()) ToolResult(false,
                    "说清待办，如「加待办 明天交电费」")
                else {
                    items += "0" to body
                    if (save(items))
                        ToolResult(true, "已加待办（第" + items.size +
                            "条）：" + body +
                            if (rawBody.length > 120)
                                "（太长，只存前120字）" else "")
                    else ToolResult(false,
                        "待办没存上，原清单没动")
                }
            }
            else -> if (items.isEmpty()) ToolResult(true,
                "待办清单是空的，如「加待办 明天交电费」" +
                    if (malformed > 0)
                        "（另有 " + malformed +
                            " 行格式不对的旧记录没显示，也没删）"
                    else "")
            else ToolResult(true, "待办清单：\n" + items.mapIndexed { i, it ->
                (i + 1).toString() + ". " +
                    (if (it.first == "1") "☑ " else "☐ ") + it.second
            }.joinToString("\n") +
                if (malformed > 0)
                    "\n（另有 " + malformed +
                        " 行格式不对的旧记录没显示，也没删）"
                else "")
        }
    }))

internal fun builtinPackHabit(): Pair<PluginManifest, Plugin> =
    builtinPack("habit", "习惯打卡", listOf(SimpleTool("习惯打卡", "habit_check",
        "给习惯打卡/看连续天数", listOf("打卡", "看打卡记录")) action@{ ctx, t ->
        val f = File(ctx.filesDir, "habit.txt")
        val rawLines = readLinesOrNull(f)
            ?: return@action ToolResult(false,
                "打卡文件读不了，未改动（没动原文件）")
        val malformed = rawLines.count {
            it.isNotBlank() && "|" !in it }
        val map = LinkedHashMap<String, MutableSet<String>>()
        rawLines.filter { "|" in it }.forEach {
            map[it.substringBefore("|")] = it.substringAfter("|")
                .split(",").filter { d -> d.isNotBlank() }.toMutableSet()
        }
        fun save(): Boolean {
            val kept = rawLines.filter {
                it.isNotBlank() && "|" !in it }
            return atomicWriteText(f,
                (map.entries.map {
                    it.key + "|" + it.value.sorted().joinToString(",")
                } + kept).joinToString("\n") +
                    if (map.isEmpty() && kept.isEmpty()) "" else "\n")
        }
        val today = java.time.LocalDate.now()
        fun streak(days: Set<String>): Int {
            var d = if (today.toString() in days) today
                else today.minusDays(1)
            var n = 0
            while (d.toString() in days) { n++; d = d.minusDays(1) }
            return n
        }
        if ("看打卡" in t) {
            if (map.isEmpty()) ToolResult(true,
                "还没打过卡，如「打卡 跑步」" +
                    if (malformed > 0)
                        "（另有 " + malformed +
                            " 行格式不对的旧记录没显示，也没删）"
                    else "")
            else ToolResult(true, map.entries.joinToString("\n") {
                it.key + "：共打卡 " + it.value.size + " 天，连续 " +
                    streak(it.value) + " 天" +
                    if (today.toString() in it.value) "，今天已打"
                    else "，今天还没打"
            } + if (malformed > 0)
                "\n（另有 " + malformed +
                    " 行格式不对的旧记录没显示，也没删）" else "")
        } else {
            val rawName = t.replace("打卡", "").trim()
                .trim('：', ':', ' ').replace("|", " ")
            val name = rawName.take(30)
            if (name.isEmpty()) ToolResult(false,
                "说清打什么卡，如「打卡 跑步」")
            else {
                val days = map.getOrPut(name) { mutableSetOf() }
                if (today.toString() in days) ToolResult(true,
                    name + "今天已经打过卡了，连续 " + streak(days) + " 天")
                else {
                    days += today.toString()
                    if (save()) ToolResult(true,
                        name + "打卡成功，连续 " + streak(days) +
                            " 天，共 " + days.size + " 天" +
                            if (rawName.length > 30)
                                "（名字太长，只存前30字）" else "")
                    else ToolResult(false,
                        "打卡没存上，原记录没动")
                }
            }
        }
    }))

internal fun builtinPackTranslate(): Pair<PluginManifest, Plugin> =
    builtinPack("translate", "翻译文本", listOf(SimpleTool("翻译文本",
        "translate_text",
        "把文字译成中文/英文/日文/韩文（用翻译绑定模型，" +
            "没绑定自动智谱免费 glm-4-flash）",
        listOf("翻译成中文", "翻译成英文", "翻译成日文",
            "翻译成韩文", "翻译一下", "翻译这段"))
    action@{ ctx, t ->
        val (body, target) = translateToolParse(t)
        if (body.isEmpty()) return@action ToolResult(false,
            "把要翻译的文字发我，如「翻译一下 hello」")
        // 走 OneShotChat.translate 按翻译角色解析：绑了用
        // 绑定的，没绑自动智谱免费，不再自己找智谱档案手写
        // HTTP（原生协议/密钥闸门/失败文案都在那一条路里）。
        // 令牌照其他工具拿法：本任务绑定的优先，点停止能取消。
        try {
            val out = OneShotChat.translate(Store(ctx), body,
                target, Stop.boundToken() ?: Stop.token())
            if (out.isBlank()) ToolResult(false,
                translateFailureText(null))
            else ToolResult(true,
                translateSuccessText(target, out, body.length))
        } catch (e: OneShotException) {
            // 没配密钥/绑定失效/网络/模型没返回都明说原因，
            // 不假成功、也不悄悄换别的模型重翻
            ToolResult(false, translateFailureText(e.message))
        } catch (e: Exception) {
            ToolResult(false, translateFailureText(
                ErrorText.of(e, "检查网络再试")))
        }
    }))

internal fun builtinPackMediagen(store: Store): Pair<PluginManifest, Plugin> =
    builtinPack("mediagen", "生成图片视频", listOf(
        SimpleTool("生成图片", "generate_image",
            "真生成图片并显示在对话里、存相册。用户要画图/生图/" +
                "来一张图/壁纸/插画时必须调用本工具，不要只回描述词、" +
                "不要说没有生图工具（直接执行不确认，可能扣额度）",
            listOf("生成图片", "生成一张图", "生成一张", "生成图",
                "画一张", "画一幅", "画张", "画一个", "画一只",
                "画只", "画个", "帮我画", "给我画", "生图",
                "做一张图", "做张图", "来一张图", "来张图",
                "来个图", "整一张图", "生成壁纸", "画壁纸",
                "生成插画", "生成海报", "生成头像"),
            describeFn = { t ->
                val prompt = mediaGenPrompt(t, false)
                val route = com.xlm.aperiolite.core.MediaGen
                    .pickRoute(store, false)
                when {
                    prompt.isEmpty() ->
                        "还没说清画什么，未生成。说「生成图片 一只猫在窗边」" +
                            "（可带竖版/横版/壁纸）"
                    route == null ->
                        com.xlm.aperiolite.core.MediaGen.noRouteText(false)
                    else -> com.xlm.aperiolite.core.MediaGen
                        .describe(route, false, prompt)
                }
            }) { ctx, t ->
            val prompt = mediaGenPrompt(t, false)
            if (prompt.isEmpty()) ToolResult(false,
                "说清画什么，如「生成图片 一只猫在窗边」")
            else com.xlm.aperiolite.core.MediaGen
                .generate(ctx, false, prompt)
                .let { ToolResult(it.ok, it.text) }
        },
        SimpleTool("生成视频", "generate_video",
            "真生成视频并存相册。用户要生成/拍一段视频时必须" +
                "调用本工具，不要说视频工具没挂进来/没有视频工具" +
                "（直接执行不确认，可能扣额度；可停可续）",
            listOf("生成视频", "生成一段视频", "生成个视频",
                "生成短视频", "做个视频", "做一段视频",
                "做条视频", "做个短视频", "拍个视频",
                "拍一段视频", "拍个短视频", "来个视频",
                "来一段视频", "来条视频", "整一段视频",
                "生视频"),
            describeFn = { t ->
                val prompt = mediaGenPrompt(t, true)
                val pending = com.xlm.aperiolite.core.MediaGen
                    .pendingText(store.appContext())
                val route = com.xlm.aperiolite.core.MediaGen
                    .pickRoute(store, true)
                when {
                    pending.isNotEmpty() -> pending +
                        "\n接着等这条，不新建、不重复扣费。"
                    prompt.isEmpty() ->
                        "还没说清拍什么，未生成。说「生成视频 海边日落」" +
                            "（可带竖版/横版/几秒）"
                    route == null ->
                        com.xlm.aperiolite.core.MediaGen.noRouteText(true)
                    else -> com.xlm.aperiolite.core.MediaGen
                        .describe(route, true, prompt)
                }
            }) { ctx, t ->
            val prompt = mediaGenPrompt(t, true)
            if (prompt.isEmpty() &&
                com.xlm.aperiolite.core.MediaGen
                    .pendingText(ctx).isEmpty())
                ToolResult(false,
                    "说清拍什么，如「生成视频 海边日落，海浪拍岸」")
            else com.xlm.aperiolite.core.MediaGen
                .generate(ctx, true, prompt)
                .let { ToolResult(it.ok, it.text) }
        },
        SimpleTool("继续生成视频", "resume_video",
            "接着等上次没等完的视频任务，不重复提交扣费",
            listOf("继续生成视频", "查看生成视频", "视频生成好了吗",
                "视频好了吗", "接着生成视频"),
            Risk.SAFE,
            describeFn = {
                com.xlm.aperiolite.core.MediaGen
                    .pendingText(store.appContext())
                    .ifEmpty { "没有正在生成的视频" }
            }) { ctx, _ ->
            com.xlm.aperiolite.core.MediaGen.resumePending(ctx)
                .let { ToolResult(it.ok, it.text) }
        }))
