package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.Context
import android.os.Build
import android.content.Intent
import android.net.Uri
import android.os.Environment
import com.xlm.aperiolite.core.AtomicFileStore
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 内置插件包（原 BuiltinPlugins.registerAll 内 listOf 元素逐个抽出，顺序不变）：textcrypto, filezip, displayctl, pomodoro, lifecalc, notifdigest, storageadvice

internal fun builtinPackTextcrypto(): Pair<PluginManifest, Plugin> =
    builtinPack("textcrypto", "文本加密", listOf(
        SimpleTool("加密文字", "text_encrypt",
            "用口令加密一段文字（本机 AES，口令丢了找不回）",
            listOf("加密文字", "加密这段")) { _, t ->
            val m = cachedRegexBuiltinPlugins56.find(t)
            if (m == null) ToolResult(false,
                if ("口令" !in t)
                    "没加密：还缺口令，告诉我口令就加密"
                else "没加密：还缺要加密的话，把话发我就行")
            else try {
                val salt = ByteArray(16).also {
                    java.security.SecureRandom().nextBytes(it) }
                val iv = ByteArray(12).also {
                    java.security.SecureRandom().nextBytes(it) }
                val spec = javax.crypto.spec.PBEKeySpec(
                    m.groupValues[1].toCharArray(), salt, 100_000, 256)
                val keyBytes = javax.crypto.SecretKeyFactory
                    .getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).encoded
                val cipher = javax.crypto.Cipher
                    .getInstance("AES/GCM/NoPadding")
                cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,
                    javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                    javax.crypto.spec.GCMParameterSpec(128, iv))
                val ct = cipher.doFinal(
                    m.groupValues[2].trim().toByteArray(Charsets.UTF_8))
                val packed = android.util.Base64.encodeToString(
                    salt + iv + ct, android.util.Base64.NO_WRAP)
                ToolResult(true, "密文（口令丢了找不回，自己记好口令）：\n" +
                    "AP2ENC1:" + packed)
            } catch (_: Exception) {
                ToolResult(false, "加密失败，未生成密文")
            }
        },
        SimpleTool("解密文字", "text_decrypt",
            "用口令解密 AP2ENC1 密文",
            listOf("解密文字", "解密这段")) { _, t ->
            val m = cachedRegexBuiltinPlugins57
                .find(t)
            if (m == null) ToolResult(false,
                if ("口令" !in t)
                    "没解密：还缺口令，告诉我口令就解密"
                else "没解密：还缺密文，把密文发我就行")
            else try {
                val raw = android.util.Base64.decode(
                    m.groupValues[2].removePrefix("AP2ENC1:"),
                    android.util.Base64.NO_WRAP)
                if (raw.size <= 28) throw IllegalArgumentException("short")
                val salt = raw.copyOfRange(0, 16)
                val iv = raw.copyOfRange(16, 28)
                val ct = raw.copyOfRange(28, raw.size)
                val spec = javax.crypto.spec.PBEKeySpec(
                    m.groupValues[1].toCharArray(), salt, 100_000, 256)
                val keyBytes = javax.crypto.SecretKeyFactory
                    .getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).encoded
                val cipher = javax.crypto.Cipher
                    .getInstance("AES/GCM/NoPadding")
                cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                    javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                    javax.crypto.spec.GCMParameterSpec(128, iv))
                ToolResult(true, "原文：\n" + String(
                    cipher.doFinal(ct), Charsets.UTF_8))
            } catch (_: Exception) {
                ToolResult(false, "解密失败：口令不对或密文不完整")
            }
        }))

internal fun builtinPackFilezip(): Pair<PluginManifest, Plugin> =
    builtinPack("filezip", "文件压缩", listOf(
        // 解压放前面：「解压缩文件」含「压缩文件」，先匹配解压
        SimpleTool("解压文件", "file_unzip",
            "把下载目录里的 zip 解压到同名文件夹",
            listOf("解压文件", "解压缩文件")) action@{ ctx, t ->
            val kw = t.replace("解压缩文件", "").replace("解压文件", "")
                .trim().trim('：', ':', ' ')
            val dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS)
            val listed = dir.listFiles()
                ?: return@action ToolResult(false,
                    "读不了下载目录：去设置→权限开「文件访问」再试")
            val src = listed.filter {
                it.isFile && it.extension.lowercase() == "zip" &&
                    (kw.isEmpty() || kw.lowercase() in it.name.lowercase())
            }.maxByOrNull { it.lastModified() }
                ?: return@action ToolResult(false,
                    "下载目录没找到 zip 文件" +
                        if (kw.isNotEmpty()) "（带「" + kw + "」）" else "")
            val outDir = File(dir, src.nameWithoutExtension)
            if (outDir.exists() && !outDir.isDirectory)
                return@action ToolResult(false,
                    "下载目录里已有同名文件「" + outDir.name +
                        "」，不是文件夹，未解压；先改名或移走它")
            // 先解到临时文件夹核完，再移入目标：中途失败
            // 删临时残缺，原有同名文件一个不动
            val tempDir = File(dir, "." + outDir.name +
                ".tmp-" + System.nanoTime())
            try {
                if (!tempDir.mkdirs())
                    throw IllegalStateException("mkdir")
                val base = tempDir.canonicalPath
                var count = 0; var total = 0L
                java.util.zip.ZipInputStream(
                    java.io.FileInputStream(src)).use { zip ->
                    var e = zip.nextEntry
                    while (e != null) {
                        if (++count > 500)
                            throw IllegalStateException("too many")
                        val target = File(tempDir, e.name)
                        // 防压缩包路径穿越，不写到文件夹外
                        if (!target.canonicalPath.startsWith(
                                base + File.separator) &&
                            target.canonicalPath != base)
                            throw IllegalStateException("path")
                        if (e.isDirectory) {
                            if (!target.exists() &&
                                !target.mkdirs())
                                throw IllegalStateException("mkdir")
                        } else {
                            target.parentFile?.mkdirs()
                            var written = 0L
                            java.io.FileOutputStream(target).use { out ->
                                val buf = ByteArray(8192)
                                while (true) {
                                    val n = zip.read(buf)
                                    if (n < 0) break
                                    total += n; written += n
                                    if (total > 200L * 1024 * 1024)
                                        throw IllegalStateException("big")
                                    out.write(buf, 0, n)
                                }
                            }
                            if (e.size >= 0 && written != e.size)
                                throw IllegalStateException("size")
                        }
                        zip.closeEntry(); e = zip.nextEntry
                    }
                }
                if (count == 0) {
                    tempDir.delete()
                    ToolResult(false,
                        "这个 zip 是空的或已损坏：" + src.name +
                            "，未解压")
                } else if (!outDir.exists()) {
                    if (AtomicFileStore
                            .renameNoOverwrite(tempDir, outDir) &&
                        outDir.isDirectory)
                        ToolResult(true, "已解压 " + src.name +
                            "（" + count + " 项）到下载目录/" +
                            outDir.name)
                    else {
                        tempDir.walkBottomUp()
                            .forEach { runCatching { it.delete() }.onFailure { AppLog.swallowed("BuiltinPacksDevice", it) } }
                        ToolResult(false,
                            "解压内容移入目标文件夹失败，" +
                                "残缺文件已清理，未解压")
                    }
                } else {
                    // 目标已存在：逐个移入，同名覆盖要计数明说
                    var moved = 0; var overwritten = 0
                    val failed = mutableListOf<String>()
                    val tempFiles = tempDir.walkTopDown()
                        .filter { it.isFile }.toList()
                    for (tf in tempFiles) {
                        val rel = tf.relativeTo(tempDir).path
                        val target = File(outDir, rel)
                        target.parentFile?.mkdirs()
                        val tfLen = tf.length()
                        val existed = target.exists()
                        val okMove = if (!existed)
                            AtomicFileStore
                                .renameNoOverwrite(tf, target) &&
                                target.exists()
                        else {
                            // 覆盖也走临时+备份换名，失败旧文件还在
                            val staging = File(
                                target.parentFile,
                                "." + target.name + ".tmp-" +
                                    System.nanoTime())
                            copyVerified(tf, staging) &&
                                replaceWithTemp(staging, target)
                                    .also {
                                        if (!it) runCatching {
                                            staging.delete() }.onFailure { AppLog.swallowed("BuiltinPacksDevice", it) }
                                    }
                        }
                        if (okMove && target.length() == tfLen) {
                            moved++
                            if (existed) overwritten++
                            runCatching { tf.delete() }.onFailure { AppLog.swallowed("BuiltinPacksDevice", it) }
                        } else failed += rel
                    }
                    // 清临时目录（失败的残留留在临时目录里明说）
                    tempDir.walkBottomUp().forEach {
                        if (it.isDirectory) runCatching { it.delete() }.onFailure { AppLog.swallowed("BuiltinPacksDevice", it) }
                    }
                    when {
                        failed.isNotEmpty() -> ToolResult(false,
                            "只解压移入 " + moved + "/" +
                                tempFiles.size + " 个文件到下载目录/" +
                                outDir.name +
                                (if (overwritten > 0)
                                    "，其中覆盖了 " + overwritten +
                                        " 个同名旧文件" else "") +
                                "；失败：" +
                                failed.take(5).joinToString("、") +
                                (if (tempDir.exists())
                                    "；没移入的还在临时文件夹 " +
                                        tempDir.name + " 里"
                                else ""))
                        else -> ToolResult(true,
                            "已解压 " + src.name + "（" + count +
                                " 项）到下载目录/" + outDir.name +
                                if (overwritten > 0)
                                    "，其中覆盖了 " + overwritten +
                                        " 个同名旧文件"
                                else "")
                    }
                }
            } catch (_: Exception) {
                tempDir.walkBottomUp()
                    .forEach { runCatching { it.delete() }.onFailure { AppLog.swallowed("BuiltinPacksDevice", it) } }
                ToolResult(false,
                    "解压失败，压缩包可能损坏或过大；" +
                        if (tempDir.exists())
                            "残缺文件还在临时文件夹 " + tempDir.name +
                                " 里清不掉，原有文件没动"
                        else "残缺文件已清理，原有文件没动")
            }
        },
        SimpleTool("压缩文件", "file_zip",
            "把下载目录里的文件打包成 zip",
            listOf("压缩文件", "打包文件")) action@{ ctx, t ->
            if (t.trim().startsWith("解"))
                return@action ToolResult(false,
                    "这是解压不是压缩，没办成；告诉我解压哪个文件就行")
            val kw = t.replace("压缩文件", "").replace("打包文件", "")
                .trim().trim('：', ':', ' ')
            if (kw.isEmpty()) return@action ToolResult(false,
                "没压缩：还没说压哪个文件，告诉我文件名就行")
            val dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS)
            val listed = dir.listFiles()
                ?: return@action ToolResult(false,
                    "读不了下载目录：去设置→权限开「文件访问」再试")
            val src = listed.filter {
                it.isFile && it.extension.lowercase() != "zip" &&
                    kw.lowercase() in it.name.lowercase()
            }.maxByOrNull { it.lastModified() }
                ?: return@action ToolResult(false,
                    "下载目录没找到带「" + kw + "」的文件")
            val outFile = File(dir, src.nameWithoutExtension + ".zip")
            val hadOld = outFile.exists()
            // 先写临时 zip 并回读校验，再顶替旧 zip：
            // 失败时旧 zip 不被截断、残缺临时文件清掉
            val temp = File(dir, "." + outFile.name + ".tmp-" +
                System.nanoTime())
            try {
                val srcLen = src.length()
                java.util.zip.ZipOutputStream(
                    java.io.FileOutputStream(temp)).use { zip ->
                    zip.putNextEntry(
                        java.util.zip.ZipEntry(src.name))
                    java.io.FileInputStream(src).use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                // 回读校验：条目在、大小对、内容能完整读出（CRC）
                var verified = false
                java.util.zip.ZipFile(temp).use { zf ->
                    val entry = zf.getEntry(src.name)
                    if (entry != null && entry.size == srcLen) {
                        var read = 0L
                        zf.getInputStream(entry).use { input ->
                            val buf = ByteArray(65536)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                read += n
                            }
                        }
                        verified = read == srcLen &&
                            src.length() == srcLen
                    }
                }
                if (!verified) throw IllegalStateException("verify")
                if (!replaceWithTemp(temp, outFile))
                    throw IllegalStateException("replace")
                ToolResult(true, "已打包 " + src.name + " → " +
                    outFile.name + "（" + (outFile.length() / 1024) +
                    "KB），在下载目录" +
                    if (hadOld) "，覆盖了原来的同名 zip" else "")
            } catch (_: Exception) {
                runCatching { temp.delete() }.onFailure { AppLog.swallowed("BuiltinPacksDevice", it) }
                ToolResult(false, "打包失败，未生成新 zip" +
                    if (hadOld) "，原来的同名 zip 还在，没被动过"
                    else "")
            }
        }))

internal fun builtinPackDisplayctl(): Pair<PluginManifest, Plugin> =
    builtinPack("displayctl", "亮度勿扰", listOf(
        SimpleTool("屏幕亮度", "screen_brightness", "调屏幕亮度百分比",
            listOf("屏幕亮度", "亮度调到", "亮度调大", "亮度调小",
                "亮度调高", "亮度调低")) action@{ ctx, t ->
            val pct = cachedRegexBuiltinPlugins40.find(t)?.groupValues?.get(1)
                ?.toIntOrNull() ?: run {
                    val cur = runCatching {
                        android.provider.Settings.System.getInt(
                            ctx.contentResolver,
                            android.provider.Settings.System
                                .SCREEN_BRIGHTNESS) * 100 / 255
                    }.getOrDefault(50)
                    when {
                        listOf("调大", "调高", "大一点", "高一点",
                            "亮一点").any { it in t } -> cur + 20
                        listOf("调小", "调低", "小一点", "低一点",
                            "暗一点").any { it in t } -> cur - 20
                        else -> return@action ToolResult(false,
                            "没调亮度：还没说调到多少，告诉我数值就行")
                    }
                }
            if (!android.provider.Settings.System.canWrite(ctx)) {
                try {
                    ctx.startActivity(Intent(
                        android.provider.Settings
                            .ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + ctx.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    ToolResult(false, "还没给「修改系统设置」权限：" +
                        "已打开授权页，打开后回来再说一次，未调亮度")
                } catch (_: Exception) {
                    ToolResult(false, "授权页打不开，未调亮度")
                }
            } else try {
                val cr = ctx.contentResolver
                val targetPct = pct.coerceIn(1, 100)
                val targetVal = (targetPct * 255 / 100)
                    .coerceAtLeast(1)
                val modeOk = android.provider.Settings.System
                    .putInt(cr,
                        android.provider.Settings.System
                            .SCREEN_BRIGHTNESS_MODE,
                        android.provider.Settings.System
                            .SCREEN_BRIGHTNESS_MODE_MANUAL)
                val valueOk = android.provider.Settings.System
                    .putInt(cr,
                        android.provider.Settings.System
                            .SCREEN_BRIGHTNESS, targetVal)
                if (!modeOk || !valueOk) ToolResult(false,
                    "系统拒绝写入亮度设置，未调亮度")
                else {
                    // 回读核对：写成功不等于真生效
                    val actualMode = android.provider.Settings
                        .System.getInt(cr,
                            android.provider.Settings.System
                                .SCREEN_BRIGHTNESS_MODE, -1)
                    val actualVal = android.provider.Settings
                        .System.getInt(cr,
                            android.provider.Settings.System
                                .SCREEN_BRIGHTNESS, -1)
                    val actualPct = actualVal * 100 / 255
                    if (actualMode == android.provider.Settings
                            .System.SCREEN_BRIGHTNESS_MODE_MANUAL &&
                        actualVal == targetVal)
                        ToolResult(true, "亮度已调到 " + targetPct +
                            "%（手动亮度，自动亮度已关）")
                    else ToolResult(false,
                        "想把亮度调到 " + targetPct +
                            "%，实际是 " +
                            (if (actualVal >= 0)
                                actualPct.toString() + "%"
                            else "读不到") +
                            (if (actualMode != android.provider
                                    .Settings.System
                                    .SCREEN_BRIGHTNESS_MODE_MANUAL)
                                "，且还是自动亮度" else "") +
                            "，未调到目标")
                }
            } catch (_: Exception) {
                ToolResult(false, "亮度没调上，没办成")
            }
        },
        SimpleTool("勿扰蓝牙开关", "dnd_bluetooth",
            "开关勿扰模式/蓝牙（蓝牙关闭走系统设置）",
            listOf("打开勿扰", "关闭勿扰", "打开蓝牙", "关闭蓝牙"))
        action@{ ctx, t ->
            when {
                "勿扰" in t -> {
                    val nm = ctx.getSystemService(
                        Context.NOTIFICATION_SERVICE)
                        as android.app.NotificationManager
                    if (!nm.isNotificationPolicyAccessGranted) {
                        try {
                            ctx.startActivity(Intent(
                                android.provider.Settings
                                    .ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            ToolResult(false, "还没给勿扰权限：" +
                                "已打开授权页，允许 Aperio 后再说一次，未开关")
                        } catch (_: Exception) {
                            ToolResult(false, "授权页打不开，没办成")
                        }
                    } else try {
                        val on = "打开" in t ||
                            t.trim().startsWith("开")
                        nm.setInterruptionFilter(if (on)
                            android.app.NotificationManager
                                .INTERRUPTION_FILTER_PRIORITY
                        else android.app.NotificationManager
                            .INTERRUPTION_FILTER_ALL)
                        // 回读当前过滤状态核对真开关了
                        Thread.sleep(200)
                        val now = nm.currentInterruptionFilter
                        val isOn = now != android.app
                            .NotificationManager
                            .INTERRUPTION_FILTER_ALL &&
                            now != android.app.NotificationManager
                                .INTERRUPTION_FILTER_UNKNOWN
                        if (isOn == on) ToolResult(true,
                            (if (on) "勿扰已打开" else "勿扰已关闭") +
                                "")
                        else ToolResult(false,
                            "已请求" + (if (on) "打开" else "关闭") +
                                "勿扰，但状态还是" +
                                (if (isOn) "开着" else "关着") +
                                "，未开关成功")
                    } catch (_: Exception) {
                        ToolResult(false, "勿扰没开关成功，没办成")
                    }
                }
                "蓝牙" in t && "设置" !in t &&
                    ("打开" in t || t.trim().startsWith("开")) -> try {
                    val adapter = (ctx.getSystemService(
                        Context.BLUETOOTH_SERVICE)
                        as? android.bluetooth.BluetoothManager)?.adapter
                    if (adapter == null)
                        ToolResult(false, "这台手机没蓝牙")
                    else if (adapter.isEnabled)
                        ToolResult(true, "蓝牙本来就开着")
                    else {
                        ctx.startActivity(Intent(
                            android.bluetooth.BluetoothAdapter
                                .ACTION_REQUEST_ENABLE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        ToolResult(false,
                            "蓝牙还没开：已弹出系统开启确认，" +
                                "点允许后才算开，未完成")
                    }
                } catch (_: Exception) {
                    ToolResult(false, "蓝牙开启弹窗打不开，没办成")
                }
                else -> try {
                    // 新系统不许应用直接关蓝牙，诚实跳设置手动关
                    ctx.startActivity(Intent(
                        android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    ToolResult(false,
                        "蓝牙还没关：新系统不让应用直接关，" +
                            "已打开蓝牙设置，手动关一下，未完成")
                } catch (_: Exception) {
                    ToolResult(false, "蓝牙设置打不开，没办成")
                }
            }
        }))

internal fun builtinPackPomodoro(): Pair<PluginManifest, Plugin> =
    builtinPack("pomodoro", "番茄计时", listOf(SimpleTool("番茄计时",
        "pomodoro_timer", "计时/番茄钟，到点通知提醒（不是闹钟）",
        listOf("番茄钟", "开始计时", "计时提醒我")) action@{ ctx, t ->
        if ("闹钟" in t) return@action ToolResult(false,
            "闹钟功能已去掉，未设置；要计时就告诉我几分钟")
        val mins = cachedRegexBuiltinPlugins58.find(t)
            ?.groupValues?.get(1)?.toIntOrNull()
            ?: if ("番茄钟" in t) 25 else null
        if (mins == null || mins !in 1..180)
            return@action ToolResult(false,
                "没开始计时：还没说几分钟，告诉我分钟数就行（1-180分钟）")
        val am = ctx.getSystemService(Context.ALARM_SERVICE)
            as? android.app.AlarmManager
            ?: return@action ToolResult(false, "系统定时服务不可用，未计时")
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
            return@action ToolResult(false,
                "准时提醒权限没开，计时没设上。请在系统设置→应用→" +
                    "Aperio→闹钟和提醒里打开")
        // 复用提醒的到点通知通路（同一接收器/清单），不另造一套。
        // 先存清单并回读核对，再设定时；任一步失败都回滚，
        // 不出现「闹钟设了但清单没存」还报没设上/已设上的错位
        val at = System.currentTimeMillis() + mins * 60_000L
        val code = ReminderStore.uniqueCode(ctx)
        var saved = false
        var fire: android.app.PendingIntent? = null
        var alarmSet = false
        try {
            saved = ReminderStore.add(ctx, at, "计时结束",
                mins.toString() + " 分钟到了", code)
            if (!saved) throw IllegalStateException("save")
            fire = android.app.PendingIntent.getBroadcast(
                ctx, code,
                Intent(ctx, AlarmReceiver::class.java)
                    .putExtra("title", "计时结束")
                    .putExtra("at", at)
                    .putExtra("code", code)
                    .putExtra("label", mins.toString() + " 分钟到了"),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    android.app.PendingIntent.FLAG_IMMUTABLE)
            am.setExactAndAllowWhileIdle(
                android.app.AlarmManager.RTC_WAKEUP, at, fire)
            alarmSet = true
            val warn = if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED)
                "。但通知权限还没给，到点可能不弹" else ""
            ToolResult(true, "开始计时 " + mins + " 分钟，" +
                SimpleDateFormat("HH:mm", Locale.CHINA)
                    .format(Date(at)) + " 到点提醒" + warn)
        } catch (_: Exception) {
            val pending = fire
            if (alarmSet && pending != null) runCatching {
                am.cancel(pending); pending.cancel()
            }.onFailure { AppLog.swallowed("BuiltinPacksDevice", it) }
            if (saved) runCatching { ReminderStore.remove(ctx, at, code) }.onFailure { AppLog.swallowed("BuiltinPacksDevice", it) }
            ToolResult(false,
                "计时没设上（已回滚，不会到点乱响），检查提醒权限")
        }
    }))

internal fun builtinPackLifecalc(): Pair<PluginManifest, Plugin> =
    builtinPack("lifecalc", "生活计算", listOf(SimpleTool("生活计算",
        "life_calc", "BMI/油耗/房贷月供",
        listOf("算BMI", "算bmi", "算油耗", "房贷月供"),
        Risk.SAFE) action@{ _, t ->
        fun num(p: String) = Regex(p).find(t)?.groupValues?.get(1)
            ?.toDoubleOrNull()
        fun fmt(v: Double, d: Int = 1) =
            String.format(Locale.CHINA, "%." + d + "f", v)
        when {
            "油耗" in t -> {
                val km = num("(\\d+(?:\\.\\d+)?)\\s*公里")
                val liter = num("(\\d+(?:\\.\\d+)?)\\s*升")
                if (km == null || liter == null || km <= 0)
                    ToolResult(false, if (km == null || km <= 0)
                        "没算成：还缺跑了多少公里，告诉我公里数就行"
                    else "没算成：还缺用了多少升油，告诉我升数就行")
                else ToolResult(true, "百公里油耗约 " +
                    fmt(liter / km * 100) + " 升")
            }
            "房贷" in t -> {
                val wan = num("(\\d+(?:\\.\\d+)?)\\s*万")
                val yuan = num("(\\d+(?:\\.\\d+)?)\\s*元")
                val years = num("(\\d+)\\s*年")?.toInt()
                val rate = num("(\\d+(?:\\.\\d+)?)\\s*%")
                val principal = wan?.times(10000) ?: yuan
                if (principal == null || years == null ||
                    rate == null || years !in 1..50)
                    ToolResult(false, when {
                        principal == null ->
                            "没算成：还缺贷款金额，告诉我贷多少就行"
                        years == null ->
                            "没算成：还缺贷几年，告诉我年限就行"
                        years !in 1..50 ->
                            "没算成：年限要在 1 到 50 年之间"
                        else ->
                            "没算成：还缺年利率，告诉我利率就行"
                    })
                else {
                    val r = rate / 100 / 12
                    val n = years * 12
                    val monthly = if (r == 0.0) principal / n
                    else principal * r * Math.pow(1 + r, n.toDouble()) /
                        (Math.pow(1 + r, n.toDouble()) - 1)
                    ToolResult(true, "等额本息月供约 " +
                        fmt(monthly, 0) + " 元（本金 " +
                        fmt(principal / 10000, 0) + " 万，" + years +
                        " 年，年利率 " + rate + "%；总利息约 " +
                        fmt((monthly * n - principal) / 10000) +
                        " 万，银行实际以合同为准）")
                }
            }
            else -> {
                val hRaw = num("身高\\s*(\\d+(?:\\.\\d+)?)")
                val w = num("体重\\s*(\\d+(?:\\.\\d+)?)")
                if (hRaw == null || w == null || hRaw <= 0)
                    ToolResult(false, if (hRaw == null || hRaw <= 0)
                        "没算成：还缺身高，告诉我身高就行"
                    else "没算成：还缺体重，告诉我体重就行")
                else {
                    val h = if (hRaw > 3) hRaw / 100 else hRaw
                    val bmi = w / (h * h)
                    val level = when {
                        bmi < 18.5 -> "偏瘦"
                        bmi < 24 -> "正常"
                        bmi < 28 -> "超重"
                        else -> "肥胖"
                    }
                    ToolResult(true, "BMI " + fmt(bmi) + "（" + level +
                        "，中国成人标准仅供参考）")
                }
            }
        }
    }))

// 生态再补一批：只读分析/本地处理为主，不新增权限/依赖，
// 写操作（朗读出声）走确认；失败明说，不拿空结果冒充
internal fun builtinPackNotifdigest(): Pair<PluginManifest, Plugin> =
    builtinPack("notifdigest", "通知摘要", listOf(SimpleTool("通知摘要",
        "notification_digest", "按应用汇总最近通知条数和最新一条",
        listOf("通知摘要", "通知汇总", "谁发了通知"),
        Risk.SAFE) { ctx, t ->
        if (!ApNotificationListener.running)
            ToolResult(false,
                "通知读取没开，先去设置→权限开启，未读取")
        else {
            var kw = t
            listOf("通知摘要", "通知汇总", "谁发了通知")
                .forEach { kw = kw.replace(it, "") }
            kw = kw.trim().trim('：', ':', ' ')
            if (kw in listOf("一下", "看看", "看一下")) kw = ""
            val pm = ctx.packageManager
            fun label(pkg: String) = runCatching {
                pm.getApplicationLabel(
                    pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
            val all = ApNotificationListener.snapshot()
            val groups = all.groupBy { it.first }
                .map { (pkg, list) -> Triple(label(pkg), list.size,
                    list.first()) }
                .filter { kw.isEmpty() || kw in it.first }
                .sortedByDescending { it.second }
            val shownCount = groups.sumOf { it.second }
            val scopeNote = "（只统计本应用保存的最近通知，" +
                "最多50条" +
                (if (all.size >= 50) "，已满，更早的没算" else "") +
                "）"
            when {
                all.isEmpty() -> ToolResult(true,
                    "最近没有通知，没什么可汇总的" + scopeNote)
                groups.isEmpty() -> ToolResult(true,
                    "保存的最近 " + all.size + " 条通知里没有「" +
                        kw + "」的" + scopeNote)
                else -> ToolResult(true, "通知摘要（" +
                    (if (kw.isEmpty())
                        "最近 " + all.size + " 条"
                    else "带「" + kw + "」的 " + shownCount +
                        " 条，保存的最近共 " + all.size + " 条") +
                    "，" + groups.size + " 个应用）" + scopeNote +
                    "：\n" +
                    groups.joinToString("\n") { g ->
                        val latest = listOf(
                            g.third.second, g.third.third)
                            .filter { it.isNotBlank() }
                            .joinToString(" ")
                        g.first + " " + g.second + " 条，最新：" +
                            latest.take(80) +
                            if (latest.length > 80) "…" else ""
                    } + "\n看原文说「最近通知」")
            }
        }
    }))

internal fun builtinPackStorageadvice(): Pair<PluginManifest, Plugin> =
    builtinPack("storageadvice", "存储清理", listOf(SimpleTool(
        "存储清理", "storage_advice",
        "扫描手机存储分类报告（缓存/临时/空文件/大文件/最近文件/按类型），" +
            "用户说清除手机垃圾/清理缓存时真删缓存临时空文件并核实回执，" +
            "大文件和最近文件只列不删。清理垃圾、扫描手机文件都用这个，" +
            "不要拿整句去搜文件名",
        listOf("清除手机垃圾", "清理手机垃圾", "扫描手机文件",
            "存储概览", "大文件排行", "哪些文件占空间"),
        Risk.SAFE) { ctx, t -> runStorageCleanup(ctx, t) }))
