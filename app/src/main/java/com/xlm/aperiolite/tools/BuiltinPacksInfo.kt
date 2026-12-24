package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.Context
import android.os.Environment
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.voice.CustomVoiceClient
import com.xlm.aperiolite.voice.CustomVoiceNotice
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

// 内置插件包（原 BuiltinPlugins.registerAll 内 listOf 元素逐个抽出，顺序不变）：qrdecode, textdigest, dateinterval, randomdecide, filehash, imageinfo, encode

internal fun builtinPackQrdecode(): Pair<PluginManifest, Plugin> =
    builtinPack("qrdecode", "二维码识别", listOf(SimpleTool("识别二维码",
        "qr_decode", "识别最近一张图片（或带关键词）里的二维码/条形码",
        listOf("识别二维码", "图片里的二维码", "扫图片二维码",
            "识别条形码"), Risk.SAFE) action@{ _, t ->
        var kw = t
        listOf("识别二维码", "图片里的二维码", "扫图片二维码",
            "识别条形码").forEach { kw = kw.replace(it, "") }
        kw = kw.trim().trim('：', ':', ' ')
        val roots = listOf(
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES),
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DCIM),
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
                    (kw.isEmpty() ||
                        kw.lowercase() in f.name.lowercase()))
                    candidates += f
                else if (f.isDirectory && depth < 2) scan(f, depth + 1)
            }
        }
        roots.forEach { scan(it, 0) }
        val src = candidates.maxByOrNull { it.lastModified() }
            ?: return@action ToolResult(false, when {
                !readable ->
                    "读不了图片目录：去设置→权限开「文件访问」再试"
                unreadable > 0 ->
                    "有 " + unreadable + " 处图片目录读不了，没扫全，" +
                        "不能确定有没有图片"
                else -> "没找到图片" +
                    (if (kw.isNotEmpty()) "（带「" + kw + "」）"
                    else "") + "（只扫了图片/DCIM/下载目录前几层）"
            })
        var bmp: android.graphics.Bitmap? = null
        try {
            val bounds = android.graphics.BitmapFactory.Options()
                .apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(src.path, bounds)
            if (bounds.outWidth <= 0) return@action ToolResult(false,
                "这张图片读不出来：" + src.name)
            var sample = 1
            while (bounds.outWidth / sample > 1600 ||
                bounds.outHeight / sample > 1600) sample *= 2
            bmp = android.graphics.BitmapFactory.decodeFile(src.path,
                android.graphics.BitmapFactory.Options()
                    .apply { inSampleSize = sample })
                ?: return@action ToolResult(false,
                    "这张图片解码失败：" + src.name)
            val bmpVal = bmp ?: return@action ToolResult(false,
                "这张图片解码失败：" + src.name)
            val pixels = IntArray(bmpVal.width * bmpVal.height)
            bmpVal.getPixels(pixels, 0, bmpVal.width, 0, 0,
                bmpVal.width, bmpVal.height)
            val source = com.google.zxing.RGBLuminanceSource(
                bmpVal.width, bmpVal.height, pixels)
            val hints = mapOf(
                com.google.zxing.DecodeHintType.TRY_HARDER to true,
                com.google.zxing.DecodeHintType.POSSIBLE_FORMATS to
                    listOf(com.google.zxing.BarcodeFormat.QR_CODE,
                        com.google.zxing.BarcodeFormat.DATA_MATRIX,
                        com.google.zxing.BarcodeFormat.AZTEC,
                        com.google.zxing.BarcodeFormat.CODE_128,
                        com.google.zxing.BarcodeFormat.EAN_13,
                        com.google.zxing.BarcodeFormat.EAN_8))
            val reader = com.google.zxing.MultiFormatReader()
            fun tryDecode(
                s: com.google.zxing.LuminanceSource) = try {
                reader.decode(com.google.zxing.BinaryBitmap(
                    com.google.zxing.common.HybridBinarizer(s)),
                    hints)
            } catch (_: Exception) { null }
            val result = tryDecode(source)
                ?: tryDecode(source.invert())
            if (result == null) ToolResult(false,
                "「" + src.name + "」里没识别到二维码/条形码，" +
                    "换张清楚点的图或带关键词指定图片")
            else ToolResult(true, "「" + src.name + "」识别到" +
                result.barcodeFormat.name + "：\n" +
                result.text.take(2000) +
                (if (result.text.length > 2000)
                    "\n…（内容共 " + result.text.length +
                        " 字，只显示前2000字）" else "") +
                (if (unreadable > 0)
                    "\n（另有 " + unreadable +
                        " 处目录读不了，只在能读的目录里找的）"
                else "") +
                (if (result.text.startsWith("http"))
                    "\n要打开就说「读链接 " + result.text.take(200) +
                        "」，没自动打开" else ""))
        } catch (_: Exception) {
            ToolResult(false, "二维码识别失败：" + src.name)
        } finally {
            bmp?.recycle()
        }
    }))

internal fun builtinPackTextdigest(): Pair<PluginManifest, Plugin> =
    builtinPack("textdigest", "文本摘要朗读", listOf(
        SimpleTool("本地摘要", "local_summary",
            "本地抽句摘要，不联网不走模型",
            listOf("本地摘要", "摘要这段", "总结这段文字"),
            Risk.SAFE) { _, t ->
            var body = t
            listOf("本地摘要", "摘要这段", "总结这段文字")
                .forEach { body = body.replace(it, "") }
            body = body.trim().trim('：', ':', ' ')
            if (body.length < 120) ToolResult(false,
                "文字太短不用摘要（" + body.length +
                    " 字），把长文发我就行")
            else {
                val sentences = body.replace("\r", "")
                    .split(cachedRegexBuiltinPlugins59)
                    .map { it.trim() }.filter { it.length >= 4 }
                if (sentences.size <= 3) ToolResult(true,
                    "只有 " + sentences.size + " 句，不用摘要：\n" +
                        sentences.joinToString("\n"))
                else {
                    // 抽句：双字词频越高的句子越像主题句
                    val freq = mutableMapOf<String, Int>()
                    sentences.forEach { s ->
                        s.filter { it.isLetterOrDigit() }
                            .windowed(2).forEach { bg ->
                                freq[bg] = (freq[bg] ?: 0) + 1 }
                    }
                    val scored = sentences.mapIndexed { i, s ->
                        val score = s.filter {
                            it.isLetterOrDigit() }.windowed(2)
                            .sumOf { (freq[it] ?: 1) - 1 } /
                            Math.sqrt(s.length.toDouble())
                        i to score
                    }
                    val keep = minOf(6, maxOf(2,
                        sentences.size / 3))
                    val picked = scored
                        .sortedByDescending { it.second }
                        .take(keep).map { it.first }.sorted()
                    val out = picked.joinToString("\n") {
                        sentences[it] }
                    ToolResult(true, "本地抽句摘要（原文 " +
                        body.length + " 字→" + out.length +
                        " 字，不联网；是抽原句不是改写）：\n" + out)
                }
            }
        },
        SimpleTool("朗读文字", "read_aloud",
            "朗读一段文字（前600字）；选了自定义声音走它，失败明说并回退系统声",
            listOf("朗读这段", "念一下这段", "读出这段文字"))
        action@{ ctx, t ->
            var body = t
            listOf("朗读这段", "念一下这段", "读出这段文字")
                .forEach { body = body.replace(it, "") }
            body = body.trim().trim('：', ':', ' ')
            if (body.isEmpty()) return@action ToolResult(false,
                "没朗读：把要朗读的文字发我就行")
            val speakText = body.take(600)
            var fallbackNote = ""
            val customVoice =
                CustomVoiceClient.selected(ctx)
            if (customVoice != null) {
                val voiceSp0 = ctx.getSharedPreferences(
                    "lite", Context.MODE_PRIVATE)
                val rate0 = voiceSp0.getFloat(
                    "ap1_tts_rate", 1.15f).coerceIn(0.7f, 1.8f)
                val vol0 = voiceSp0.getFloat(
                    "ap1_tts_volume", 1f).coerceIn(0.2f, 1f)
                val synth = CustomVoiceClient
                    .synthesizeSelected(ctx, customVoice,
                        speakText, rate0)
                if (synth.ok) {
                    val started =
                        java.util.concurrent.CountDownLatch(1)
                    val playErr = java.util.concurrent.atomic
                        .AtomicReference("")
                    CustomVoiceClient.playBytes(
                        ctx, synth.audio!!, vol0,
                        onStart = { started.countDown() },
                        onDone = { },
                        onError = { err ->
                            playErr.set(err)
                            started.countDown()
                        })
                    val began = started.await(10,
                        java.util.concurrent.TimeUnit.SECONDS)
                    if (began && playErr.get().isEmpty()) {
                        return@action ToolResult(true,
                            "已开始用自定义声音「" +
                                customVoice.name + "」朗读（" +
                                speakText.length + " 字" +
                                (if (body.length > 600)
                                    "，只读前600字" else "") + "）")
                    }
                    fallbackNote = playErr.get()
                        .ifEmpty { "自定义声音没确认开始出声" }
                } else fallbackNote = synth.problem
                CustomVoiceNotice.show(fallbackNote +
                    "，已改用系统声音朗读")
                fallbackNote += "，已改用系统声音朗读。"
            }
            // 系统朗读启动段串行：并发两次朗读不再互掐/关错引擎
            ReadAloudTtsGate.serial {
                val latch = java.util.concurrent.CountDownLatch(1)
                val okRef = java.util.concurrent.atomic.AtomicBoolean(false)
                val errRef = java.util.concurrent.atomic
                    .AtomicReference("")
                var engine: android.speech.tts.TextToSpeech? = null
                try {
                    // 关旧引擎先摘引用再关，只关自己摘下的那台
                    val previous = readAloudTts
                    readAloudTts = null
                    previous?.shutdown()
                    engine = android.speech.tts.TextToSpeech(
                        ctx.applicationContext) { status ->
                        if (status !=
                            android.speech.tts.TextToSpeech.SUCCESS) {
                            errRef.set("系统语音引擎没起来")
                            latch.countDown()
                        } else {
                            val lang = runCatching {
                                engine?.setLanguage(Locale.CHINA)
                            }.getOrNull()
                            if (lang == null || lang ==
                                android.speech.tts.TextToSpeech
                                    .LANG_MISSING_DATA || lang ==
                                android.speech.tts.TextToSpeech
                                    .LANG_NOT_SUPPORTED) {
                                errRef.set("本机缺中文语音包，朗读不了")
                                latch.countDown()
                            } else {
                                engine?.setOnUtteranceProgressListener(
                                    object : android.speech.tts
                                        .UtteranceProgressListener() {
                                        override fun onStart(id: String?) {
                                            // 真开始出声才算朗读成功，
                                            // speak 入队成功不算
                                            okRef.set(true)
                                            latch.countDown()
                                        }
                                        override fun onDone(id: String?) {
                                            if (!okRef.get()) {
                                                okRef.set(true)
                                                latch.countDown()
                                            }
                                            ReadAloudTtsGate.serial {
                                                engine?.shutdown()
                                                if (readAloudTts === engine)
                                                    readAloudTts = null
                                            }
                                        }
                                        @Deprecated("旧回调")
                                        override fun onError(id: String?) {
                                            if (!okRef.get()) {
                                                errRef.set("朗读出错")
                                                latch.countDown()
                                            }
                                            ReadAloudTtsGate.serial {
                                                engine?.shutdown()
                                                if (readAloudTts === engine)
                                                    readAloudTts = null
                                            }
                                        }
                                    })
                                // 与通话播报同一套声音设置：
                                // 默认语速 1.15，调过就按调的
                                val voiceSp = ctx.getSharedPreferences(
                                    "lite", android.content.Context
                                        .MODE_PRIVATE)
                                runCatching {
                                    engine?.setSpeechRate(
                                        voiceSp.getFloat(
                                            "ap1_tts_rate", 1.15f)
                                            .coerceIn(0.7f, 1.8f))
                                    engine?.setPitch(
                                        voiceSp.getFloat(
                                            "ap1_tts_pitch", 1f)
                                            .coerceIn(0.7f, 1.4f))
                                    val wantVoice = voiceSp.getString(
                                        "ap1_tts_voice", "").orEmpty()
                                    if (wantVoice.isNotBlank()) {
                                        engine?.voices
                                            ?.firstOrNull {
                                                it.name == wantVoice
                                            }?.let { engine?.voice = it }
                                    }
                                }.onFailure { AppLog.swallowed("BuiltinPacksInfo", it) }
                                val voiceParams =
                                    android.os.Bundle().apply {
                                        putFloat(
                                            android.speech.tts
                                                .TextToSpeech.Engine
                                                .KEY_PARAM_VOLUME,
                                            voiceSp.getFloat(
                                                "ap1_tts_volume", 1f)
                                                .coerceIn(0.2f, 1f))
                                    }
                                val r = engine?.speak(speakText,
                                    android.speech.tts.TextToSpeech
                                        .QUEUE_FLUSH, voiceParams,
                                    "ap2-read")
                                if (r != android.speech.tts.TextToSpeech
                                        .SUCCESS) {
                                    errRef.set("语音引擎拒绝朗读")
                                    latch.countDown()
                                }
                            }
                        }
                    }
                    readAloudTts = engine
                } catch (_: Exception) {
                    return@action ToolResult(false,
                        "朗读启动失败，未朗读")
                }
                val finished = latch.await(6,
                    java.util.concurrent.TimeUnit.SECONDS)
                when {
                    !finished -> {
                        // 可能只是引擎迟迟没回调开始：不掐掉，
                        // 但也不能报已朗读
                        ToolResult(false,
                            fallbackNote +
                                "已交给语音引擎，但没确认开始出声，" +
                                "不能确定朗读了；没声音就再试一次")
                    }
                    okRef.get() -> ToolResult(true, fallbackNote +
                        "已开始朗读（" +
                        speakText.length + " 字" +
                        (if (body.length > 600) "，只读前600字" else "") +
                        "，已收到开始出声的确认）")
                    else -> {
                        // 只关本次建的引擎，不误关后来那次的
                        if (readAloudTts === engine) {
                            engine?.shutdown()
                            readAloudTts = null
                        }
                        ToolResult(false, fallbackNote +
                            errRef.get().ifEmpty { "朗读失败" } +
                            "，未朗读")
                    }
                }
            }
        }))

internal fun builtinPackDateinterval(): Pair<PluginManifest, Plugin> =
    builtinPack("dateinterval", "日期间隔", listOf(SimpleTool("日期间隔",
        "date_interval", "两个日期相隔几天/N天后或前是几号",
        listOf("日期间隔", "相隔几天", "相隔多少天", "天后是几号",
            "天前是几号"), Risk.SAFE) { _, t ->
        val weekNames = listOf("一", "二", "三", "四", "五", "六", "日")
        fun show(d: java.time.LocalDate) = d.toString() + "（星期" +
            weekNames[d.dayOfWeek.value - 1] + "）"
        try {
            val dates = mutableListOf<java.time.LocalDate>()
            var rest = t
            cachedRegexBuiltinPlugins60
                .findAll(t).forEach { m ->
                    dates += java.time.LocalDate.of(
                        m.groupValues[1].toInt(),
                        m.groupValues[2].toInt(),
                        m.groupValues[3].toInt())
                    rest = rest.replace(m.value, " ")
                }
            if (dates.size < 2) {
                val year = java.time.LocalDate.now().year
                cachedRegexBuiltinPlugins48.findAll(rest)
                    .forEach { m ->
                        dates += java.time.LocalDate.of(year,
                            m.groupValues[1].toInt(),
                            m.groupValues[2].toInt())
                    }
            }
            val offset = cachedRegexBuiltinPlugins61.find(t)
            when {
                dates.size >= 2 -> {
                    val days = java.time.temporal.ChronoUnit.DAYS
                        .between(dates[0], dates[1])
                    ToolResult(true, show(dates[0]) + " 到 " +
                        show(dates[1]) + " 相隔 " +
                        Math.abs(days) + " 天（约 " +
                        (Math.abs(days) / 7) + " 周余 " +
                        (Math.abs(days) % 7) + " 天）")
                }
                offset != null -> {
                    val n = offset.groupValues[1].toLong()
                    val base = dates.firstOrNull()
                        ?: java.time.LocalDate.now()
                    val target = if (offset.groupValues[2] == "后")
                        base.plusDays(n) else base.minusDays(n)
                    ToolResult(true, show(base) + " " + n + " 天" +
                        offset.groupValues[2] + "是 " + show(target))
                }
                else -> ToolResult(false,
                    "没算成：没认出要算的日期，告诉我两个日期，" +
                        "或告诉我从哪天起加减多少天")
            }
        } catch (_: Exception) {
            ToolResult(false, "没算成：日期没认准，告诉我两个日期就行")
        }
    }))

internal fun builtinPackRandomdecide(): Pair<PluginManifest, Plugin> =
    builtinPack("randomdecide", "随机决定", listOf(SimpleTool("随机决定",
        "random_decide", "在几个选项里随机选一个/抛硬币",
        listOf("帮我选一个", "随机选一个", "替我决定", "抛硬币",
            "扔硬币"), Risk.SAFE) { _, t ->
        if ("硬币" in t) {
            val side = if (java.security.SecureRandom()
                    .nextBoolean()) "正面" else "反面"
            ToolResult(true, "抛硬币结果：" + side)
        } else {
            var rest = t
            listOf("帮我选一个", "随机选一个", "替我决定")
                .forEach { rest = rest.replace(it, "") }
            rest = rest.trim().trim('：', ':', ' ')
            if ("：" in rest || ":" in rest)
                rest = rest.substringAfterLast("：")
                    .substringAfterLast(":")
            val options = rest.split(cachedRegexBuiltinPlugins62)
                .map { it.trim().trim('。', '？', '?', '！', '!') }
                .filter { it.isNotEmpty() }.distinct()
            if (options.size < 2) ToolResult(false,
                "没选成：选项还不够，至少告诉我两个选项")
            else {
                val pick = options[java.security.SecureRandom()
                    .nextInt(options.size)]
                ToolResult(true, "在「" +
                    options.joinToString(" / ") +
                    "」里随机选了：" + pick)
            }
        }
    }))

internal fun builtinPackFilehash(): Pair<PluginManifest, Plugin> =
    builtinPack("filehash", "文件校验", listOf(SimpleTool("文件校验",
        "file_hash", "算下载目录里文件的 MD5/SHA-256，可比对校验值",
        listOf("文件哈希", "校验文件", "算文件指纹", "文件校验值"),
        Risk.SAFE) action@{ _, t ->
        val expected = cachedRegexBuiltinPlugins63
            .find(t)?.value?.lowercase().orEmpty()
        var kw = t.replace(expected, "")
        listOf("文件哈希", "校验文件", "算文件指纹", "文件校验值",
            "SHA-256", "sha-256", "SHA256", "sha256", "MD5", "md5")
            .forEach { kw = kw.replace(it, "") }
        kw = kw.trim().trim('：', ':', ' ')
        if (kw.isEmpty()) return@action ToolResult(false,
            "没校验：还没说校验哪个文件，告诉我文件名就行" +
                "（可把官方校验值一起发我比对）")
        val dir = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS)
        val listed = dir.listFiles()
            ?: return@action ToolResult(false,
                "读不了下载目录：去设置→权限开「文件访问」再试")
        val matches = listed.filter {
            it.isFile && kw.lowercase() in it.name.lowercase() }
        val src = matches.maxByOrNull { it.lastModified() }
            ?: return@action ToolResult(false,
                "下载目录没找到带「" + kw + "」的文件")
        try {
            val md5 = java.security.MessageDigest.getInstance("MD5")
            val sha = java.security.MessageDigest
                .getInstance("SHA-256")
            java.io.FileInputStream(src).use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md5.update(buf, 0, n); sha.update(buf, 0, n)
                }
            }
            fun hex(bytes: ByteArray) = bytes.joinToString("") {
                String.format(Locale.CHINA, "%02x", it) }
            val md5Hex = hex(md5.digest())
            val shaHex = hex(sha.digest())
            val verdict = when {
                expected.isEmpty() -> ""
                expected == md5Hex || expected == shaHex ->
                    "\n和你给的校验值一致，文件没损坏"
                else -> "\n和你给的校验值不一致，文件可能损坏或不是同一个版本"
            }
            ToolResult(true, src.name + "（" +
                (src.length() / 1024) + "KB" +
                (if (matches.size > 1) "，同名匹配 " + matches.size +
                    " 个，算的最新一个" else "") +
                "）\nMD5：" + md5Hex + "\nSHA-256：" + shaHex +
                verdict)
        } catch (_: Exception) {
            ToolResult(false, "文件校验没算完：" + src.name)
        }
    }))

internal fun builtinPackImageinfo(): Pair<PluginManifest, Plugin> =
    builtinPack("imageinfo", "图片信息", listOf(SimpleTool("图片信息",
        "image_info", "最近一张图片（或带关键词）的尺寸/大小/拍摄信息",
        listOf("图片信息", "照片信息"), Risk.SAFE) action@{ _, t ->
        var kw = t
        listOf("图片信息", "照片信息")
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
                    listOf("jpg", "jpeg", "png", "webp", "bmp",
                        "gif") &&
                    (kw.isEmpty() ||
                        kw.lowercase() in f.name.lowercase()))
                    candidates += f
                else if (f.isDirectory && depth < 2 &&
                    f.name != "Aperio") scan(f, depth + 1)
            }
        }
        roots.forEach { scan(it, 0) }
        val src = candidates.maxByOrNull { it.lastModified() }
            ?: return@action ToolResult(false, when {
                !readable ->
                    "读不了图片目录：去设置→权限开「文件访问」再试"
                unreadable > 0 ->
                    "有 " + unreadable + " 处图片目录读不了，没扫全，" +
                        "不能确定有没有图片"
                else -> "没找到图片" +
                    (if (kw.isNotEmpty()) "（带「" + kw + "」）"
                    else "") + "（只扫了相册/DCIM/下载目录前几层）"
            })
        val bounds = android.graphics.BitmapFactory.Options()
            .apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(src.path, bounds)
        if (bounds.outWidth <= 0) return@action ToolResult(false,
            "这张图片读不出来：" + src.name)
        var w = bounds.outWidth; var h = bounds.outHeight
        var exifText = ""
        if (src.extension.lowercase() in listOf("jpg", "jpeg")) {
            runCatching {
                val exif = android.media.ExifInterface(src.path)
                val orient = exif.getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION, 1)
                if (orient == 6 || orient == 8) {
                    val tmp = w; w = h; h = tmp
                }
                val shot = exif.getAttribute(
                    android.media.ExifInterface
                        .TAG_DATETIME_ORIGINAL).orEmpty()
                val make = exif.getAttribute(
                    android.media.ExifInterface.TAG_MAKE).orEmpty()
                val model = exif.getAttribute(
                    android.media.ExifInterface.TAG_MODEL).orEmpty()
                if (shot.isNotEmpty())
                    exifText += "，拍摄于 " + shot
                val device = listOf(make, model)
                    .filter { it.isNotBlank() }
                    .joinToString(" ").trim()
                if (device.isNotEmpty())
                    exifText += "，设备 " + device
            }.onFailure { AppLog.swallowed("BuiltinPacksInfo", it) }
        }
        fun gcd(a: Int, b: Int): Int =
            if (b == 0) a else gcd(b, a % b)
        val g = gcd(w, h).coerceAtLeast(1)
        val sizeText = if (src.length() >= 1024 * 1024)
            String.format(Locale.CHINA, "%.2fMB",
                src.length() / 1048576.0)
        else (src.length() / 1024).toString() + "KB"
        ToolResult(true, src.name + "：" + w + "×" + h + "（" +
            String.format(Locale.CHINA, "%.1f",
                w.toLong() * h / 1_000_000.0) + " 百万像素，比例 " +
            (w / g) + ":" + (h / g) + "），" + sizeText + "，" +
            (bounds.outMimeType ?: "格式未知") + "，修改于 " +
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
                .format(Date(src.lastModified())) + exifText +
            if (unreadable > 0)
                "（另有 " + unreadable +
                    " 处目录读不了，只在能读的目录里找的）"
            else "")
    }))

// 生态再补一批（v0.53.83）：编码/时间/文本/颜色/图片格式/
// 传感器/公网IP/域名解析，全部真实现，不新增权限/依赖；
// 只读类 SAFE，写相册走默认闸门，失败明说不冒充
internal fun builtinPackEncode(): Pair<PluginManifest, Plugin> =
    builtinPack("encode", "编码工具", listOf(SimpleTool("编码解码",
        "encode_decode", "Base64/URL 编解码、JSON 格式化校验",
        listOf("Base64编码", "Base64解码", "base64编码", "base64解码",
            "URL编码", "URL解码", "url编码", "url解码",
            "JSON格式化", "json格式化", "格式化JSON", "格式化json"),
        Risk.SAFE) action@{ _, t ->
        val lower = t.lowercase()
        var body = t
        listOf("Base64编码", "Base64解码", "base64编码", "base64解码",
            "URL编码", "URL解码", "url编码", "url解码",
            "JSON格式化", "json格式化", "格式化JSON", "格式化json")
            .forEach { body = body.replace(it, "") }
        body = body.trim().trim('：', ':', ' ')
        if (body.isEmpty()) return@action ToolResult(false,
            "没处理：还没给我要编码、解码或格式化的内容，把内容发我就行")
        try {
            when {
                "json" in lower -> {
                    val out = if (body.startsWith("["))
                        JSONArray(body).toString(2)
                    else JSONObject(body).toString(2)
                    ToolResult(true, "JSON 校验通过，格式化后：\n" +
                        out.take(4000) +
                        if (out.length > 4000) "\n…（太长只显示前4000字）" else "")
                }
                "base64" in lower && "解码" in t -> {
                    val decoded = String(
                        java.util.Base64.getMimeDecoder()
                            .decode(body.replace(cachedRegexBuiltinPlugins64, "")),
                        Charsets.UTF_8)
                    ToolResult(true, "Base64 解码结果：\n" +
                        decoded.take(4000) +
                        if (decoded.length > 4000)
                            "\n…（共 " + decoded.length +
                                " 字，只显示前4000字）" else "")
                }
                "base64" in lower -> ToolResult(true,
                    "Base64 编码结果：\n" + java.util.Base64.getEncoder()
                        .encodeToString(body.toByteArray(Charsets.UTF_8)))
                "url" in lower && "解码" in t -> ToolResult(true,
                    "URL 解码结果：\n" +
                        java.net.URLDecoder.decode(body, "UTF-8"))
                else -> ToolResult(true, "URL 编码结果：\n" +
                    URLEncoder.encode(body, "UTF-8"))
            }
        } catch (_: Exception) {
            ToolResult(false, "没处理成：内容格式不对，未输出")
        }
    }))
