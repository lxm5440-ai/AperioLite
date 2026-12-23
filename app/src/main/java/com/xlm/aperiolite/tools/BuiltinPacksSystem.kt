package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.SharedHttp
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import android.os.Environment
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import okhttp3.Request
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

// 内置插件包（原 BuiltinPlugins.registerAll 内 listOf 元素逐个抽出，顺序不变）：timestamp, textclean, colorconv, imageconvert, sensor, publicip, dns, shizuku, root

internal fun builtinPackTimestamp(): Pair<PluginManifest, Plugin> =
    builtinPack("timestamp", "时间戳时区", listOf(SimpleTool("时间戳时区",
        "timestamp_tz", "时间戳与日期互转、世界主要城市时间",
        listOf("时间戳转换", "转换时间戳", "现在时间戳",
            "世界时间", "时区时间"), Risk.SAFE) action@{ _, t ->
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        when {
            "世界时间" in t || "时区时间" in t -> {
                val cities = listOf(
                    "北京" to "Asia/Shanghai", "东京" to "Asia/Tokyo",
                    "新加坡" to "Asia/Singapore", "伦敦" to "Europe/London",
                    "巴黎" to "Europe/Paris", "纽约" to "America/New_York",
                    "洛杉矶" to "America/Los_Angeles",
                    "悉尼" to "Australia/Sydney")
                val now = Date()
                ToolResult(true, "现在各地时间：\n" + cities.joinToString("\n") {
                    val f = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                    f.timeZone = java.util.TimeZone.getTimeZone(it.second)
                    it.first + " " + f.format(now)
                })
            }
            "现在时间戳" in t -> {
                val ms = System.currentTimeMillis()
                ToolResult(true, "现在时间戳：秒 " + (ms / 1000) +
                    "，毫秒 " + ms + "（" + fmt.format(Date(ms)) + "）")
            }
            else -> {
                val num = cachedRegexBuiltinPlugins65.find(t)?.value
                val dateText = cachedRegexBuiltinPlugins66
                    .find(t)?.value
                when {
                    num != null -> {
                        val ms = if (num.length == 10)
                            num.toLong() * 1000 else num.toLong()
                        val utc = SimpleDateFormat(
                            "yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                        utc.timeZone =
                            java.util.TimeZone.getTimeZone("UTC")
                        ToolResult(true, "时间戳 " + num + " = 本地 " +
                            fmt.format(Date(ms)) + "，UTC " +
                            utc.format(Date(ms)))
                    }
                    dateText != null -> {
                        val pattern = when {
                            dateText.count { it == ':' } == 2 ->
                                "yyyy-MM-dd HH:mm:ss"
                            ':' in dateText -> "yyyy-MM-dd HH:mm"
                            else -> "yyyy-MM-dd"
                        }
                        val d = runCatching {
                            SimpleDateFormat(pattern, Locale.CHINA)
                                .apply { isLenient = false }
                                .parse(dateText)
                        }.getOrNull()
                        if (d == null) ToolResult(false,
                            "日期不对，如「时间戳转换 2026-12-16 20:00」")
                        else ToolResult(true, dateText +
                            " 的时间戳：秒 " + (d.time / 1000) +
                            "，毫秒 " + d.time)
                    }
                    else -> ToolResult(false,
                        "这样说：「时间戳转换 1730000000」" +
                            "「时间戳转换 2026-12-16 20:00」" +
                            "「世界时间」")
                }
            }
        }
    }))

internal fun builtinPackTextclean(): Pair<PluginManifest, Plugin> =
    builtinPack("textclean", "文本整理", listOf(SimpleTool("文本整理",
        "text_clean", "行去重/排序/清理空行、提取链接邮箱手机号",
        listOf("文本去重", "行去重", "文本排序", "提取链接",
            "提取邮箱", "提取手机号", "清理文本"),
        Risk.SAFE) action@{ _, t ->
        var body = t
        listOf("文本去重", "行去重", "文本排序", "提取链接",
            "提取邮箱", "提取手机号", "清理文本")
            .forEach { body = body.replace(it, "") }
        body = body.trim().trim('：', ':', ' ')
        if (body.isEmpty()) return@action ToolResult(false,
            "把文字发我，如「文本去重：第一行\\n第二行」")
        when {
            "提取链接" in t -> {
                val hits = cachedRegexBuiltinPlugins67
                    .findAll(body).map { it.value }.distinct().toList()
                if (hits.isEmpty()) ToolResult(false, "没找到链接")
                else ToolResult(true, "找到 " + hits.size + " 个链接：\n" +
                    hits.take(30).joinToString("\n") +
                    if (hits.size > 30)
                        "\n…还有 " + (hits.size - 30) + " 个没列"
                    else "")
            }
            "提取邮箱" in t -> {
                val hits = cachedRegexBuiltinPlugins68
                    .findAll(body).map { it.value }.distinct().toList()
                if (hits.isEmpty()) ToolResult(false, "没找到邮箱")
                else ToolResult(true, "找到 " + hits.size + " 个邮箱：\n" +
                    hits.take(30).joinToString("\n") +
                    if (hits.size > 30)
                        "\n…还有 " + (hits.size - 30) + " 个没列"
                    else "")
            }
            "提取手机号" in t -> {
                val hits = cachedRegexBuiltinPlugins69
                    .findAll(body).map { it.value }.distinct().toList()
                if (hits.isEmpty()) ToolResult(false, "没找到手机号")
                else ToolResult(true, "找到 " + hits.size + " 个手机号：\n" +
                    hits.take(30).joinToString("\n") +
                    if (hits.size > 30)
                        "\n…还有 " + (hits.size - 30) + " 个没列"
                    else "")
            }
            "排序" in t -> {
                val lines = body.lines().map { it.trim() }
                    .filter { it.isNotEmpty() }.sorted()
                val joined = lines.joinToString("\n")
                ToolResult(true, "排序后 " + lines.size + " 行：\n" +
                    joined.take(4000) +
                    if (joined.length > 4000)
                        "\n…（共 " + joined.length +
                            " 字，只显示前4000字）" else "")
            }
            "去重" in t -> {
                val lines = body.lines().map { it.trim() }
                    .filter { it.isNotEmpty() }
                val dedup = lines.distinct()
                val joined = dedup.joinToString("\n")
                ToolResult(true, "去重后 " + dedup.size + " 行（去掉 " +
                    (lines.size - dedup.size) + " 行重复）：\n" +
                    joined.take(4000) +
                    if (joined.length > 4000)
                        "\n…（共 " + joined.length +
                            " 字，只显示前4000字）" else "")
            }
            else -> {
                val lines = body.lines().map { it.trim() }
                    .filter { it.isNotEmpty() }
                val joined = lines.joinToString("\n")
                ToolResult(true, "清理后 " + lines.size + " 行：\n" +
                    joined.take(4000) +
                    if (joined.length > 4000)
                        "\n…（共 " + joined.length +
                            " 字，只显示前4000字）" else "")
            }
        }
    }))

internal fun builtinPackColorconv(): Pair<PluginManifest, Plugin> =
    builtinPack("colorconv", "颜色换算", listOf(SimpleTool("颜色换算",
        "color_convert", "HEX/RGB/HSL 颜色值互转",
        listOf("颜色换算", "色值转换", "RGB转HEX", "HEX转RGB"),
        Risk.SAFE) action@{ _, t ->
        val hex = cachedRegexBuiltinPlugins70.find(t)
            ?.groupValues?.get(1)
        val rgb = cachedRegexBuiltinPlugins71
            .find(t)
        val (r, g, b) = when {
            hex != null -> Triple(
                hex.substring(0, 2).toInt(16),
                hex.substring(2, 4).toInt(16),
                hex.substring(4, 6).toInt(16))
            rgb != null -> Triple(
                rgb.groupValues[1].toInt(),
                rgb.groupValues[2].toInt(),
                rgb.groupValues[3].toInt())
            else -> return@action ToolResult(false,
                "这样说：「颜色换算 #3A7BD5」或「颜色换算 58,123,213」")
        }
        if (listOf(r, g, b).any { it !in 0..255 })
            return@action ToolResult(false, "RGB 每项要在 0 到 255")
        val rf = r / 255.0; val gf = g / 255.0; val bf = b / 255.0
        val max = maxOf(rf, gf, bf); val min = minOf(rf, gf, bf)
        val l = (max + min) / 2
        val d = max - min
        val s = if (d == 0.0) 0.0
            else if (l > 0.5) d / (2 - max - min) else d / (max + min)
        var h = when {
            d == 0.0 -> 0.0
            max == rf -> 60 * (((gf - bf) / d) % 6)
            max == gf -> 60 * ((bf - rf) / d + 2)
            else -> 60 * ((rf - gf) / d + 4)
        }
        if (h < 0) h += 360
        ToolResult(true, String.format(Locale.CHINA,
            "HEX #%02X%02X%02X，RGB %d,%d,%d，HSL %.0f°,%.0f%%,%.0f%%",
            r, g, b, r, g, b, h, s * 100, l * 100))
    }))

internal fun builtinPackImageconvert(): Pair<PluginManifest, Plugin> =
    builtinPack("imageconvert", "图片转格式", listOf(SimpleTool("图片转格式",
        "image_convert", "把最近一张图片转成 PNG/WebP 存到相册 Aperio 文件夹",
        listOf("图片转png", "图片转PNG", "图片转webp", "图片转WEBP",
            "转成png图片", "转成webp图片")) action@{ ctx, t ->
        val toWebp = "webp" in t.lowercase()
        var kw = t
        listOf("图片转png", "图片转PNG", "图片转webp", "图片转WEBP",
            "转成png图片", "转成webp图片")
            .forEach { kw = kw.replace(it, "") }
        kw = kw.trim().trim('：', ':', ' ')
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
                    listOf("jpg", "jpeg", "png", "webp", "bmp") &&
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
                    "读不了图片目录：去设置→权限开「文件访问」再试，未转换"
                unreadable > 0 ->
                    "有 " + unreadable + " 处图片目录读不了，没扫全，" +
                        "不能确定有没有图片，未转换"
                else -> "没找到图片" +
                    (if (kw.isNotEmpty()) "（带「" + kw + "」）"
                    else "") +
                    "（只扫了相册/DCIM/下载目录前几层），未转换"
            })
        var bmp: android.graphics.Bitmap? = null
        try {
            val bounds = android.graphics.BitmapFactory.Options()
                .apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(src.path, bounds)
            if (bounds.outWidth <= 0) return@action ToolResult(false,
                "这张图片读不出来：" + src.name)
            var sample = 1
            while (bounds.outWidth / sample > 4096 ||
                bounds.outHeight / sample > 4096) sample *= 2
            bmp = android.graphics.BitmapFactory.decodeFile(src.path,
                android.graphics.BitmapFactory.Options()
                    .apply { inSampleSize = sample })
                ?: return@action ToolResult(false,
                    "这张图片解码失败：" + src.name)
            val out = java.io.ByteArrayOutputStream()
            val format = if (toWebp) {
                if (Build.VERSION.SDK_INT >= 30)
                    android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
                else @Suppress("DEPRECATION")
                    android.graphics.Bitmap.CompressFormat.WEBP
            } else android.graphics.Bitmap.CompressFormat.PNG
            val bitmap = bmp ?: return@action ToolResult(false,
                "这张图片解码失败：" + src.name)
            if (!bitmap.compress(format, 90, out))
                return@action ToolResult(false, "转换失败，未保存")
            val ext = if (toWebp) "webp" else "png"
            val mime = if (toWebp) "image/webp" else "image/png"
            val name = "转换-" + SimpleDateFormat("MMdd-HHmmss",
                Locale.CHINA).format(Date()) + "." + ext
            if (out.size() == 0)
                return@action ToolResult(false, "转换失败，未保存")
            val saved = saveBytesPublic(ctx,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_PICTURES, "Aperio", name,
                mime, out.toByteArray())
            ToolResult(true, "已把 " + src.name + " 转成 " +
                ext.uppercase() + "：" + saved.name + "（" +
                (saved.size / 1024) +
                "KB），在相册 Aperio 文件夹，已回读核对" +
                if (unreadable > 0)
                    "（另有 " + unreadable +
                        " 处目录读不了，只在能读的目录里找的）"
                else "")
        } catch (_: Exception) {
            ToolResult(false, "图片转格式失败，未保存")
        } finally {
            bmp?.recycle()
        }
    }))

internal fun builtinPackSensor(): Pair<PluginManifest, Plugin> =
    builtinPack("sensor", "传感器", listOf(SimpleTool("传感器数据",
        "sensor_read", "指南针方向、气压、光线强度（本机传感器实测）",
        listOf("指南针", "气压多少", "光线强度", "传感器数据"),
        Risk.SAFE) action@{ ctx, t ->
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE)
            as android.hardware.SensorManager
        val wanted = listOf(
            android.hardware.Sensor.TYPE_ROTATION_VECTOR,
            android.hardware.Sensor.TYPE_ACCELEROMETER,
            android.hardware.Sensor.TYPE_MAGNETIC_FIELD,
            android.hardware.Sensor.TYPE_PRESSURE,
            android.hardware.Sensor.TYPE_LIGHT)
            .mapNotNull { sm.getDefaultSensor(it) }
        if (wanted.isEmpty()) return@action ToolResult(false,
            "这台手机没读到可用传感器")
        val values = java.util.concurrent.ConcurrentHashMap<Int, FloatArray>()
        val latch = java.util.concurrent.CountDownLatch(wanted.size)
        val thread = android.os.HandlerThread("aperio-sensor")
            .apply { start() }
        val listener = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(
                e: android.hardware.SensorEvent) {
                if (values.putIfAbsent(e.sensor.type,
                        e.values.copyOf()) == null) latch.countDown()
            }
            override fun onAccuracyChanged(
                s: android.hardware.Sensor?, a: Int) {}
        }
        try {
            wanted.forEach {
                sm.registerListener(listener, it,
                    android.hardware.SensorManager.SENSOR_DELAY_UI,
                    android.os.Handler(thread.looper))
            }
            latch.await(1800, TimeUnit.MILLISECONDS)
        } finally {
            sm.unregisterListener(listener)
            thread.quitSafely()
        }
        if (values.isEmpty()) return@action ToolResult(false,
            "传感器没返回数据，稍后再试")
        val parts = mutableListOf<String>()
        val rot = values[android.hardware.Sensor.TYPE_ROTATION_VECTOR]
        val acc = values[android.hardware.Sensor.TYPE_ACCELEROMETER]
        val mag = values[android.hardware.Sensor.TYPE_MAGNETIC_FIELD]
        var azimuth: Double? = null
        if (rot != null) {
            val matrix = FloatArray(9)
            android.hardware.SensorManager
                .getRotationMatrixFromVector(matrix, rot)
            val orient = FloatArray(3)
            android.hardware.SensorManager
                .getOrientation(matrix, orient)
            azimuth = Math.toDegrees(orient[0].toDouble())
        } else if (acc != null && mag != null) {
            val matrix = FloatArray(9)
            if (android.hardware.SensorManager.getRotationMatrix(
                    matrix, null, acc, mag)) {
                val orient = FloatArray(3)
                android.hardware.SensorManager
                    .getOrientation(matrix, orient)
                azimuth = Math.toDegrees(orient[0].toDouble())
            }
        }
        if (azimuth != null) {
            var deg = azimuth % 360
            if (deg < 0) deg += 360
            val dirs = listOf("北", "东北", "东", "东南",
                "南", "西南", "西", "西北")
            val dir = dirs[((deg + 22.5) / 45).toInt() % 8]
            parts += String.format(Locale.CHINA,
                "方向 %.0f°（%s，手机顶部朝向）", deg, dir)
        }
        val pressure = values[
            android.hardware.Sensor.TYPE_PRESSURE]?.firstOrNull()
        if (pressure != null) parts += String.format(
            Locale.CHINA, "气压 %.1f hPa", pressure)
        val light = values[
            android.hardware.Sensor.TYPE_LIGHT]?.firstOrNull()
        if (light != null) parts += String.format(
            Locale.CHINA, "光线 %.0f lux", light)
        // 哪项没测到明说：没这个传感器和有传感器没返回分开
        fun missing(type: Int, label: String): String? = when {
            type == android.hardware.Sensor.TYPE_ROTATION_VECTOR &&
                azimuth != null -> null
            type == android.hardware.Sensor.TYPE_PRESSURE &&
                pressure != null -> null
            type == android.hardware.Sensor.TYPE_LIGHT &&
                light != null -> null
            sm.getDefaultSensor(type) == null &&
                !(type == android.hardware.Sensor
                    .TYPE_ROTATION_VECTOR &&
                    sm.getDefaultSensor(android.hardware.Sensor
                        .TYPE_MAGNETIC_FIELD) != null) ->
                label + "没测到（这台没这个传感器）"
            else -> label + "没测到（传感器没返回数据）"
        }
        val missingParts = listOfNotNull(
            missing(android.hardware.Sensor.TYPE_ROTATION_VECTOR,
                "方向"),
            missing(android.hardware.Sensor.TYPE_PRESSURE, "气压"),
            missing(android.hardware.Sensor.TYPE_LIGHT, "光线"))
        val askedMissing = when {
            "指南针" in t && azimuth == null -> "方向"
            "气压" in t && pressure == null -> "气压"
            "光线" in t && light == null -> "光线"
            else -> ""
        }
        when {
            parts.isEmpty() -> ToolResult(false,
                "传感器数据不完整，没测出方向/气压/光线（" +
                    missingParts.joinToString("；") + "）")
            askedMissing.isNotEmpty() -> ToolResult(false,
                askedMissing + "没测到（" +
                    missingParts.joinToString("；") + "）" +
                    if (parts.isNotEmpty())
                        "；测到的有：" + parts.joinToString("，")
                    else "")
            else -> ToolResult(true, parts.joinToString("，") +
                if (missingParts.isNotEmpty())
                    "（" + missingParts.joinToString("；") + "）"
                else "")
        }
    }))

internal fun builtinPackPublicip(): Pair<PluginManifest, Plugin> =
    builtinPack("publicip", "公网IP", listOf(SimpleTool("公网IP",
        "public_ip", "查当前网络的公网 IP 地址",
        listOf("公网IP", "公网ip", "我的IP", "我的ip", "外网IP", "外网ip"),
        Risk.SAFE) action@{ _, _ ->
        for (url in listOf("https://api.ipify.org",
                "https://ifconfig.me/ip")) {
            val ip = runCatching {
                val req = Request.Builder().url(url)
                    .header("User-Agent", "Mozilla/5.0 Aperio").build()
                sharedHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) ""
                    else SharedHttp.limitedTruncate(resp, 1024).trim()
                }
            }.getOrDefault("")
            if (cachedRegexBuiltinPlugins72.matches(ip) &&
                ("." in ip || ":" in ip))
                return@action ToolResult(true, "当前公网 IP：" + ip +
                    "（走代理时这是代理出口地址）")
        }
        ToolResult(false, "公网 IP 没查到，检查网络再试")
    }))

internal fun builtinPackDns(): Pair<PluginManifest, Plugin> =
    builtinPack("dns", "域名解析", listOf(SimpleTool("域名解析",
        "dns_lookup", "解析域名对应的 IP 地址",
        listOf("域名解析", "DNS解析", "dns解析", "解析域名"),
        Risk.SAFE) action@{ _, t ->
        val domain = cachedRegexBuiltinPlugins73
            .find(t)?.groupValues?.get(1)?.lowercase()
            ?: return@action ToolResult(false,
                "这样说：「域名解析 example.com」")
        try {
            val addrs = java.net.InetAddress.getAllByName(domain)
                .mapNotNull { it.hostAddress }.distinct()
            if (addrs.isEmpty()) ToolResult(false,
                domain + " 没解析出地址")
            else ToolResult(true, domain + " 解析到 " +
                addrs.size + " 个地址：\n" +
                addrs.take(10).joinToString("\n"))
        } catch (_: Exception) {
            ToolResult(false, domain + " 解析失败，域名可能不存在或没网")
        }
    }))

internal fun builtinPackShizuku(): Pair<PluginManifest, Plugin> =
    builtinPack("shizuku", "Shizuku通道", listOf(SimpleTool("Shizuku命令",
        "shizuku_cmd", "用 Shizuku 执行命令（直接执行，仅用户明确要求时）",
        listOf("Shizuku执行", "shizuku执行"),
        describeFn = { t -> "Shizuku 执行：\n" + t
            .replace("Shizuku执行", "").replace("shizuku执行", "")
            .trim() }) { _, t ->
        val cmd = t.replace("Shizuku执行", "")
            .replace("shizuku执行", "").trim()
        if (cmd.isEmpty()) ToolResult(false, "说清命令，如「Shizuku执行 id」")
        else if (TerminalEngine.dangerOf(cmd).first ==
            TerminalEngine.Danger.BLOCKED)
            ToolResult(false, TerminalEngine.dangerOf(cmd).second)
        else {
            val (ok, out) = com.xlm.aperiolite.core.ShizukuChannel
                .runShell(cmd)
            ToolResult(ok, out)
        }
    }))

internal fun builtinPackRoot(): Pair<PluginManifest, Plugin> =
    builtinPack("root", "根通道", listOf(SimpleTool("根命令", "root_cmd",
        "用根权限执行命令（直接执行，仅用户明确要求时）",
        listOf("根执行", "用根执行"),
        describeFn = { t -> "根执行：\n" + t
            .replace("根执行", "").replace("用根执行", "").trim() }
    ) { ctx, t ->
        val cmd = t.replace("根执行", "").replace("用根执行", "").trim()
        if (cmd.isEmpty()) ToolResult(false, "说清命令，如「根执行 id」")
        else if (TerminalEngine.dangerOf(cmd).first ==
            TerminalEngine.Danger.BLOCKED)
            ToolResult(false, TerminalEngine.dangerOf(cmd).second)
        else {
            // 进程重启后 rootGranted 会丢：明确说根执行时后台验一次恢复
            com.xlm.aperiolite.core.ChannelPolicy.tryRestoreRoot(ctx)
            val (ok, out) = com.xlm.aperiolite.core.ChannelPolicy.runRoot(cmd)
            ToolResult(ok, out)
        } }))
