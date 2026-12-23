package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import com.xlm.aperiolite.core.SharedHttp
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.MediaStore
import android.os.Environment
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 内置插件包（原 BuiltinPlugins.registerAll 内 listOf 元素逐个抽出，顺序不变）：currency, calendarinfo, imagezip, usagestats, netinfo, bookmarks, quickreply

internal fun builtinPackCurrency(): Pair<PluginManifest, Plugin> =
    builtinPack("currency", "汇率换算", listOf(SimpleTool("汇率换算",
        "currency_convert", "实时汇率换算（公开免密钥接口）",
        listOf("汇率", "美元换", "人民币换", "日元换", "欧元换",
            "港币换", "英镑换", "韩元换"), Risk.SAFE) action@{ _, t ->
        val names = listOf("人民币" to "CNY", "美元" to "USD",
            "日元" to "JPY", "欧元" to "EUR", "港币" to "HKD",
            "英镑" to "GBP", "韩元" to "KRW", "澳元" to "AUD",
            "加元" to "CAD", "泰铢" to "THB", "新台币" to "TWD",
            "卢布" to "RUB", "越南盾" to "VND")
        val found = names.filter { it.first in t }
            .sortedBy { t.indexOf(it.first) }
        val amount = cachedRegexBuiltinPlugins55.find(t)
            ?.groupValues?.get(1)?.toDoubleOrNull() ?: 1.0
        if (found.isEmpty()) return@action ToolResult(false,
            "说清币种，如「100美元换人民币」或「美元汇率」")
        val from = found[0].second
        val to = when {
            found.size > 1 -> found[1].second
            from == "CNY" -> "USD"
            else -> "CNY"
        }
        if (from == to) return@action ToolResult(false,
            "两个币种一样，不用换算")
        fun fmt(v: Double) = if (v >= 100)
            String.format(Locale.CHINA, "%.2f", v)
        else String.format(Locale.CHINA, "%.4f", v)
            .trimEnd('0').trimEnd('.')
        // 主接口免密钥；挂了换备用接口，都挂明说，不拿旧价假装
        var rate: Double? = null; var dateNote = ""
        try {
            val req = Request.Builder()
                .url("https://open.er-api.com/v6/latest/" + from)
                .header("User-Agent", "Mozilla/5.0 Aperio").build()
            val (ok, body) = sharedHttp.newCall(req).execute().use {
                it.isSuccessful to SharedHttp.limitedTruncate(it, 256 * 1024) }
            if (ok) {
                val j = JSONObject(body)
                rate = j.optJSONObject("rates")?.optDouble(to)
                    ?.takeIf { it > 0 }
                dateNote = j.optString("time_last_update_utc")
                    .take(16)
            }
        } catch (e: Exception) { AppLog.swallowed("BuiltinPacksTools", e) }
        if (rate == null) try {
            val req = Request.Builder()
                .url("https://api.frankfurter.app/latest?from=" + from +
                    "&to=" + to)
                .header("User-Agent", "Mozilla/5.0 Aperio").build()
            val (ok, body) = sharedHttp.newCall(req).execute().use {
                it.isSuccessful to SharedHttp.limitedTruncate(it, 256 * 1024) }
            if (ok) {
                val j = JSONObject(body)
                rate = j.optJSONObject("rates")?.optDouble(to)
                    ?.takeIf { it > 0 }
                dateNote = j.optString("date")
            }
        } catch (e: Exception) { AppLog.swallowed("BuiltinPacksTools", e) }
        val r = rate ?: return@action ToolResult(false,
            "汇率没查到（接口没响应或离线），未换算，联网后再试")
        ToolResult(true, fmt(amount) + " " + from + " ≈ " +
            fmt(amount * r) + " " + to + "（1 " + from + " = " +
            fmt(r) + " " + to +
            (if (dateNote.isNotEmpty()) "，接口更新 " + dateNote else "") +
            "；银行实际价以柜台为准）")
    }))

internal fun builtinPackCalendarinfo(): Pair<PluginManifest, Plugin> =
    builtinPack("calendarinfo", "农历假期", listOf(
        SimpleTool("农历日期", "lunar_date", "查今天或某天的农历",
            listOf("今天农历", "农历几号", "查农历", "农历日期"),
            Risk.SAFE) { _, t ->
            try {
                val dm = cachedRegexBuiltinPlugins52
                    .find(t)
                val date = if (dm != null) java.time.LocalDate.of(
                    dm.groupValues[1].toInt(), dm.groupValues[2].toInt(),
                    dm.groupValues[3].toInt())
                else java.time.LocalDate.now()
                val cc = android.icu.util.ChineseCalendar()
                cc.timeInMillis = date.atStartOfDay(
                    java.time.ZoneId.systemDefault()).toInstant()
                    .toEpochMilli()
                val month = cc.get(android.icu.util.ChineseCalendar.MONTH)
                val day = cc.get(
                    android.icu.util.ChineseCalendar.DAY_OF_MONTH)
                val leap = cc.get(
                    android.icu.util.ChineseCalendar.IS_LEAP_MONTH) == 1
                val year = cc.get(
                    android.icu.util.ChineseCalendar.EXTENDED_YEAR) - 2637
                val months = listOf("正", "二", "三", "四", "五", "六",
                    "七", "八", "九", "十", "冬", "腊")
                val days = listOf("初一", "初二", "初三", "初四", "初五",
                    "初六", "初七", "初八", "初九", "初十", "十一", "十二",
                    "十三", "十四", "十五", "十六", "十七", "十八", "十九",
                    "二十", "廿一", "廿二", "廿三", "廿四", "廿五", "廿六",
                    "廿七", "廿八", "廿九", "三十")
                val stems = "甲乙丙丁戊己庚辛壬癸"
                val branches = "子丑寅卯辰巳午未申酉戌亥"
                val zodiac = listOf("鼠", "牛", "虎", "兔", "龙", "蛇",
                    "马", "羊", "猴", "鸡", "狗", "猪")
                val idx = ((year - 4) % 60 + 60) % 60
                ToolResult(true, date.toString() + " 农历" +
                    stems[idx % 10] + branches[idx % 12] + "年（" +
                    zodiac[idx % 12] + "年）" +
                    (if (leap) "闰" else "") + months[month] + "月" +
                    days[(day - 1).coerceIn(0, 29)])
            } catch (_: Exception) {
                ToolResult(false, "农历没算出来，日期如「查农历 2026-12-16」")
            }
        },
        SimpleTool("节假日倒数", "holiday_countdown",
            "下一个法定假期还有几天（内置2026年官方安排）",
            listOf("节假日", "下个假期", "法定假日", "假期还有几天"),
            Risk.SAFE) { _, _ ->
            // 2026 年为国务院办公厅公布安排；2027 只列固定日期，
            // 调休未公布，明说以官方为准，不编造
            val table = listOf(
                Triple("元旦", "2026-01-01", "2026-01-03"),
                Triple("春节", "2026-02-15", "2026-02-23"),
                Triple("清明节", "2026-04-04", "2026-04-06"),
                Triple("劳动节", "2026-05-01", "2026-05-05"),
                Triple("端午节", "2026-06-19", "2026-06-21"),
                Triple("中秋节", "2026-09-25", "2026-09-27"),
                Triple("国庆节", "2026-10-01", "2026-10-07"),
                Triple("元旦（2027，调休未公布）", "2027-01-01", "2027-01-01"),
                Triple("劳动节（2027，调休未公布）", "2027-05-01", "2027-05-01"),
                Triple("国庆节（2027，调休未公布）", "2027-10-01", "2027-10-01"))
            val today = java.time.LocalDate.now()
            val cur = table.firstOrNull {
                !today.isBefore(java.time.LocalDate.parse(it.second)) &&
                    !today.isAfter(java.time.LocalDate.parse(it.third)) }
            val next = table.firstOrNull {
                java.time.LocalDate.parse(it.second).isAfter(today) }
            when {
                cur != null -> ToolResult(true, "正在放" + cur.first +
                    "假（" + cur.second + " 至 " + cur.third + "）" +
                    if (next != null) "；下个假期" + next.first + " " +
                        next.second + "，还有 " +
                        java.time.temporal.ChronoUnit.DAYS.between(
                            today, java.time.LocalDate.parse(next.second)) +
                        " 天" else "")
                next != null -> ToolResult(true, "下个假期是" + next.first +
                    "，" + next.second + " 开始，还有 " +
                    java.time.temporal.ChronoUnit.DAYS.between(
                        today, java.time.LocalDate.parse(next.second)) +
                    " 天（放假至 " + next.third + "）")
                else -> ToolResult(false,
                    "内置假期表已过期（只到2027年固定日期），以官方公布为准")
            }
        }))

internal fun builtinPackImagezip(): Pair<PluginManifest, Plugin> =
    builtinPack("imagezip", "图片压缩", listOf(SimpleTool("压缩图片",
        "image_compress", "把最近一张照片压缩成 JPG 存到相册 Aperio 文件夹",
        listOf("压缩图片", "图片压缩", "图片转jpg", "图片转JPG"))
    action@{ ctx, t ->
        val kw = t.replace("压缩图片", "").replace("图片压缩", "")
            .replace("图片转jpg", "").replace("图片转JPG", "")
            .trim().trim('：', ':', ' ')
        val roots = listOf(
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DCIM),
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES),
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS))
        var readable = false
        var unreadable = 0
        val candidates = mutableListOf<File>()
        fun scan(dir: File, depth: Int) {
            val kids = dir.listFiles()
            if (kids == null) { unreadable++; return }
            readable = true
            kids.forEach { f ->
                if (f.isFile && f.extension.lowercase() in
                    listOf("jpg", "jpeg", "png", "webp") &&
                    (kw.isEmpty() || kw.lowercase() in f.name.lowercase()))
                    candidates += f
                else if (f.isDirectory && depth < 2 &&
                    f.name != "Aperio") scan(f, depth + 1)
            }
        }
        roots.forEach { scan(it, 0) }
        val src = candidates.maxByOrNull { it.lastModified() }
            ?: return@action ToolResult(false, when {
                !readable ->
                    "读不了照片目录：去设置→权限开「文件访问」再试，未压缩"
                unreadable > 0 ->
                    "有 " + unreadable + " 处照片目录读不了，没扫全，" +
                        "不能确定有没有图片，未压缩"
                else -> "没找到图片" +
                    (if (kw.isNotEmpty()) "（带「" + kw + "」）" else "") +
                    "（只扫了相册/DCIM/下载目录前几层）"
            })
        try {
            val bounds = android.graphics.BitmapFactory.Options()
                .apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(src.path, bounds)
            if (bounds.outWidth <= 0) return@action ToolResult(false,
                "这张图片读不出来：" + src.name)
            var sample = 1
            while (bounds.outWidth / sample > 1920 ||
                bounds.outHeight / sample > 1920) sample *= 2
            val opts = android.graphics.BitmapFactory.Options()
                .apply { inSampleSize = sample }
            var bmp = android.graphics.BitmapFactory
                .decodeFile(src.path, opts)
                ?: return@action ToolResult(false,
                    "这张图片解码失败：" + src.name)
            val scale = 1920f / maxOf(bmp.width, bmp.height)
            if (scale < 1f) {
                val scaled = android.graphics.Bitmap
                    .createScaledBitmap(bmp,
                        (bmp.width * scale).toInt().coerceAtLeast(1),
                        (bmp.height * scale).toInt().coerceAtLeast(1),
                        true)
                if (scaled !== bmp) { bmp.recycle(); bmp = scaled }
            }
            val out = java.io.ByteArrayOutputStream()
            val compressed = bmp.compress(
                android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
            val w = bmp.width; val h = bmp.height; bmp.recycle()
            if (!compressed || out.size() == 0)
                throw IllegalStateException("compress")
            val name = "压缩-" + SimpleDateFormat("MMdd-HHmmss",
                Locale.CHINA).format(Date()) + ".jpg"
            val saved = saveBytesPublic(ctx,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_PICTURES, "Aperio", name,
                "image/jpeg", out.toByteArray())
            ToolResult(true, "已压缩 " + src.name + "（" +
                (src.length() / 1024) + "KB）→ " + saved.name + "（" +
                (saved.size / 1024) + "KB，" + w + "×" + h +
                "），在相册 Aperio 文件夹，已回读核对" +
                if (unreadable > 0)
                    "（另有 " + unreadable +
                        " 处目录读不了，只在能读的目录里找的）"
                else "")
        } catch (_: Exception) {
            ToolResult(false, "图片压缩失败，未保存")
        }
    }))

internal fun builtinPackUsagestats(): Pair<PluginManifest, Plugin> =
    builtinPack("usagestats", "应用时长", listOf(SimpleTool("应用使用时长",
        "app_usage", "今天各应用用了多久（需开使用情况访问）",
        listOf("应用使用时长", "屏幕使用时间", "今天玩手机多久",
            "使用时长统计"), Risk.SAFE) { ctx, _ ->
        try {
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE)
                as android.app.usage.UsageStatsManager
            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
            }
            val stats = usm.queryUsageStats(
                android.app.usage.UsageStatsManager.INTERVAL_DAILY,
                cal.timeInMillis, System.currentTimeMillis())
            val byPkg = stats.filter {
                it.totalTimeInForeground > 60_000 &&
                    it.packageName != ctx.packageName
            }.groupBy { it.packageName }
                .mapValues { e -> e.value.sumOf {
                    it.totalTimeInForeground } }
                .entries.sortedByDescending { it.value }.take(8)
            if (byPkg.isEmpty()) ToolResult(false,
                "查不到使用时长：去系统设置→应用→特殊应用权限→" +
                    "使用情况访问，给 Aperio 打开再试")
            else {
                fun fmt(ms: Long): String {
                    val m = ms / 60000
                    return if (m >= 60) (m / 60).toString() + "小时" +
                        (m % 60) + "分钟" else m.toString() + "分钟"
                }
                val pm = ctx.packageManager
                val total = byPkg.sumOf { it.value }
                ToolResult(true, "今天屏幕使用约 " + fmt(total) +
                    "（前8个应用合计）：\n" + byPkg.joinToString("\n") {
                    val label = runCatching {
                        pm.getApplicationLabel(
                            pm.getApplicationInfo(it.key, 0)).toString()
                    }.getOrDefault(it.key)
                    label + " " + fmt(it.value) })
            }
        } catch (_: Exception) {
            ToolResult(false, "使用时长查不了，检查使用情况访问权限")
        }
    }))

internal fun builtinPackNetinfo(): Pair<PluginManifest, Plugin> =
    builtinPack("netinfo", "网络蓝牙信息", listOf(
        SimpleTool("WiFi信息", "wifi_info", "当前网络类型/IP/WiFi速率",
            listOf("WiFi信息", "wifi信息", "连的什么网", "网络信息"),
            Risk.SAFE) { ctx, _ ->
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            val caps = runCatching {
                cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            if (caps == null) ToolResult(true, "现在没联网")
            else {
                val type = when {
                    caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                    caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                    caps.hasTransport(
                        NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                    else -> "已联网"
                }
                val ip = runCatching {
                    cm.getLinkProperties(cm.activeNetwork)
                        ?.linkAddresses?.firstOrNull {
                            it.address is java.net.Inet4Address }
                        ?.address?.hostAddress }.getOrNull().orEmpty()
                var extra = ""
                if (type == "WiFi") {
                    val wm = ctx.applicationContext.getSystemService(
                        Context.WIFI_SERVICE)
                        as android.net.wifi.WifiManager
                    @Suppress("DEPRECATION")
                    val info = runCatching { wm.connectionInfo }
                        .getOrNull()
                    val ssid = info?.ssid?.trim('"').orEmpty()
                    extra = if (ssid.isNotEmpty() &&
                        ssid != "<unknown ssid>") "，名称 " + ssid
                    else "，名称系统不给（要定位权限，本应用没要）"
                    if (info != null && info.linkSpeed > 0)
                        extra += "，速率 " + info.linkSpeed + "Mbps"
                }
                ToolResult(true, "当前网络 " + type + extra +
                    if (ip.isNotEmpty()) "，IP " + ip else "")
            }
        },
        SimpleTool("蓝牙设备", "bluetooth_devices",
            "蓝牙开没开、已配对设备",
            listOf("蓝牙设备", "蓝牙连了什么", "已配对蓝牙"),
            Risk.SAFE) { ctx, _ ->
            val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE)
                as? android.bluetooth.BluetoothManager
            val adapter = bm?.adapter
            when {
                adapter == null -> ToolResult(false, "这台手机没蓝牙")
                !adapter.isEnabled -> ToolResult(true, "蓝牙现在关着")
                else -> try {
                    val bonded = adapter.bondedDevices.orEmpty()
                    if (bonded.isEmpty()) ToolResult(true,
                        "蓝牙开着，没有已配对设备")
                    else ToolResult(true, "蓝牙开着，已配对 " +
                        bonded.size + " 个：\n" +
                        bonded.joinToString("\n") {
                            runCatching { it.name }.getOrNull()
                                .orEmpty().ifEmpty { it.address } })
                } catch (_: SecurityException) {
                    ToolResult(false,
                        "系统不让读配对列表（蓝牙权限没给），只知道蓝牙开着")
                }
            }
        }))

internal fun builtinPackBookmarks(): Pair<PluginManifest, Plugin> =
    builtinPack("bookmarks", "网址收藏", listOf(SimpleTool("网址收藏",
        "bookmarks", "收藏网址/看收藏/打开收藏",
        listOf("收藏网址", "我的网址收藏", "打开收藏网址",
            "删网址收藏")) action@{ ctx, t ->
        val f = File(ctx.filesDir, "bookmarks.txt")
        val rawLines = readLinesOrNull(f)
            ?: return@action ToolResult(false,
                "收藏文件读不了，未改动（没动原文件）")
        val malformed = rawLines.count {
            it.isNotBlank() && "|" !in it }
        fun save(list: List<Pair<String, String>>): Boolean {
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
            pickUniqueIndex(items.map { it.first }, arg)
        when {
            "打开收藏网址" in t -> {
                val arg = t.replace("打开收藏网址", "").trim()
                    .trim('：', ':', ' ')
                val i = if (arg.isEmpty()) -1 else pick(arg)
                if (i == -2) ToolResult(false,
                    "有几个收藏都对上「" + arg +
                        "」，分不清打开哪个，未打开；" +
                        "先说「我的网址收藏」看编号")
                else if (i < 0) ToolResult(false,
                    "没找到这个收藏，先说「我的网址收藏」看编号")
                else openUrl(ctx, items[i].second,
                    "已打开收藏「" + items[i].first + "」",
                    "收藏链接打不开，未执行")
            }
            "删网址收藏" in t -> {
                val arg = t.replace("删网址收藏", "").trim()
                    .trim('：', ':', ' ')
                val i = if (arg.isEmpty()) -1 else pick(arg)
                if (i == -2) ToolResult(false,
                    "有几个收藏都对上「" + arg +
                        "」，分不清删哪个，未删；" +
                        "先说「我的网址收藏」看编号，说编号删")
                else if (i < 0) ToolResult(false, "没找到这个收藏，未删")
                else {
                    val gone = items.removeAt(i).first
                    if (save(items))
                        ToolResult(true, "已删收藏：" + gone)
                    else ToolResult(false,
                        "删收藏没存上，原收藏没动")
                }
            }
            "收藏网址" in t && "我的" !in t -> {
                val rest = t.replace("收藏网址", "").trim()
                    .trim('：', ':', ' ')
                val url = cachedRegexBuiltinPlugins43
                    .find(rest)?.value.orEmpty()
                if (url.isEmpty()) ToolResult(false,
                    "把链接发我，如「收藏网址 官网 https://…」")
                else {
                    val rawName = rest.replace(url, "").trim()
                        .replace("|", " ")
                    val name = rawName.take(30)
                        .ifEmpty { runCatching {
                            java.net.URI(url).host.orEmpty() }
                            .getOrDefault("网址") }
                    items.removeAll { it.second == url }
                    items += name to url
                    if (save(items))
                        ToolResult(true, "已收藏「" + name +
                            "」" + url +
                            truncSaveNote(rawName, 30,
                                "收藏名"))
                    else ToolResult(false,
                        "收藏没存上，原收藏没动")
                }
            }
            else -> if (items.isEmpty()) ToolResult(true,
                "还没收藏网址，如「收藏网址 官网 https://…」" +
                    if (malformed > 0)
                        "（另有 " + malformed +
                            " 行格式不对的旧记录没显示，也没删）"
                    else "")
            else ToolResult(true, "网址收藏：\n" +
                items.mapIndexed { i, it ->
                    (i + 1).toString() + ". " + it.first + " " + it.second
                }.joinToString("\n") +
                if (malformed > 0)
                    "\n（另有 " + malformed +
                        " 行格式不对的旧记录没显示，也没删）"
                else "")
        }
    }))

internal fun builtinPackQuickreply(): Pair<PluginManifest, Plugin> =
    builtinPack("quickreply", "快捷回复", listOf(SimpleTool("快捷回复",
        "quick_reply", "存常用回复模板，一句话复制到剪贴板",
        listOf("存回复模板", "我的回复模板", "快捷回复",
            "删回复模板")) action@{ ctx, t ->
        val f = File(ctx.filesDir, "quick-reply.txt")
        val rawLines = readLinesOrNull(f)
            ?: return@action ToolResult(false,
                "回复模板文件读不了，未改动（没动原文件）")
        val malformed = rawLines.count {
            it.isNotBlank() && "|" !in it }
        fun save(list: List<Pair<String, String>>): Boolean {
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
            pickUniqueIndex(items.map { it.first }, arg)
        when {
            "存回复模板" in t -> {
                val rest = t.replace("存回复模板", "").trim()
                    .trim('：', ':', ' ')
                val sep = rest.indexOfFirst { it in "：: " }
                if (sep <= 0) ToolResult(false,
                    "这样存：「存回复模板 地址：我家在…」")
                else {
                    val rawName = rest.substring(0, sep)
                        .trim().replace("|", " ")
                    val name = rawName.take(20)
                    val rawBody = rest.substring(sep + 1)
                        .trim().replace("|", " ")
                        .replace("\n", " ")
                    val body = rawBody.take(500)
                    if (body.isEmpty()) ToolResult(false,
                        "模板内容是空的，未存")
                    else {
                        items.removeAll { it.first == name }
                        items += name to body
                        if (save(items)) ToolResult(true,
                            "已存回复模板「" + name + "」" +
                                truncSaveNote(rawName, 20,
                                    "模板名") +
                                truncSaveNote(rawBody, 500,
                                    "模板内容"))
                        else ToolResult(false,
                            "模板没存上，原模板没动")
                    }
                }
            }
            "删回复模板" in t -> {
                val arg = t.replace("删回复模板", "").trim()
                    .trim('：', ':', ' ')
                val i = if (arg.isEmpty()) -1 else pick(arg)
                if (i == -2) ToolResult(false,
                    "有几个模板都对上「" + arg +
                        "」，分不清删哪个，未删；" +
                        "先说「我的回复模板」看编号，说编号删")
                else if (i < 0) ToolResult(false, "没找到这个模板，未删")
                else {
                    val gone = items.removeAt(i).first
                    if (save(items))
                        ToolResult(true, "已删模板：" + gone)
                    else ToolResult(false,
                        "删模板没存上，原模板没动")
                }
            }
            "我的回复模板" in t -> if (items.isEmpty())
                ToolResult(true, "还没存模板，如「存回复模板 地址：…」" +
                    if (malformed > 0)
                        "（另有 " + malformed +
                            " 行格式不对的旧记录没显示，也没删）"
                    else "")
            else ToolResult(true, "回复模板：\n" +
                items.mapIndexed { i, it ->
                    (i + 1).toString() + ". " + it.first + "：" +
                        it.second.take(40) +
                        if (it.second.length > 40) "…" else ""
                }.joinToString("\n") +
                if (malformed > 0)
                    "\n（另有 " + malformed +
                        " 行格式不对的旧记录没显示，也没删）"
                else "")
            else -> {
                val arg = t.replace("快捷回复", "").trim()
                    .trim('：', ':', ' ')
                val i = if (arg.isEmpty()) -1 else pick(arg)
                if (i == -2) ToolResult(false,
                    "有几个模板都对上「" + arg +
                        "」，分不清用哪个，未复制；" +
                        "先说「我的回复模板」看编号")
                else if (i < 0) ToolResult(false,
                    "没找到这个模板，先说「我的回复模板」看编号")
                else if (clipboardWriteVerified(ctx, items[i].second))
                    ToolResult(true, "模板「" + items[i].first +
                        "」已复制到剪贴板（已回读核对），" +
                        "去聊天里粘贴发送")
                else ToolResult(false,
                    "尝试复制模板「" + items[i].first +
                        "」，但回读剪贴板对不上，" +
                        "不能确认复制成功；粘贴看看，不对再试")
            }
        }
    }))
