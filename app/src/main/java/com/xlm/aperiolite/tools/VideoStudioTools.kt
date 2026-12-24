package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.MediaGen
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.core.ToolProgress
import com.xlm.aperiolite.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexVideoStudioTools1 by lazy { Regex("^(制作视频|做视频|视频一条龙|拍视频)") }
private val cachedRegexVideoStudioTools2 by lazy { Regex("^把.{0,40}?(?:做成|拍成|生成|弄成|变成)" +
            "(?:一)?(?:个|条|段)?(?:短视频|视频|影片|片子)[：:\\s]*") }
private val cachedRegexVideoStudioTools3 by lazy { Regex("^(?:照着|照|按着|按|根据)" +
                "(?:这个|这段|上面|刚才)?(?:画面|描述|提示词|样子)?.{0,4}?" +
                "(?:来|做|拍|生成|画(?!面))(?:一)?(?:个|条|段)?" +
                "(?:短视频|视频|影片|片子)?[：:\\s]*") }
private val cachedRegexVideoStudioTools4 by lazy { Regex("^([^：:]{1,12})[：:](.+)$") }
private val cachedRegexVideoStudioTools5 by lazy { Regex("(提前|延后|偏移|推迟)\\s*(-?\\d+(?:\\.\\d+)?)\\s*(毫秒|ms|秒|s)?") }
private val cachedRegexVideoStudioTools6 by lazy { Regex("(/[^\\s，,；;]+\\.(?:mp4|mov|webm|mkv|m4a|mp3|aac|wav))",
            RegexOption.IGNORE_CASE) }
private val cachedRegexVideoStudioTools7 by lazy { Regex("\\[生成视频：([^\\]]+)\\]") }
private val cachedRegexVideoStudioTools8 by lazy { Regex("台词[：:](.+)$", RegexOption.DOT_MATCHES_ALL) }

/**
 * 视频工坊插件（2026-12-21，用户：声音不同步、利用 AP 做视频）。
 *
 * 免费优先分工，明说不冒充：
 * - 生成画面：走已有 MediaGen 路由（智谱 cogvideo 有免费档；
 *   Gemini Veo 多半计费），没路由就明说，不假生成。
 * - 配音：系统 TTS 本地合成（免费、无密钥），逐句合成再编码 AAC。
 * - 音画对齐：本地重封装时给音频轨加时间偏移（提前/延后毫秒），
 *   这是修「声音不同步」的真手段，不需要任何接口。
 * - 口型对齐：真改嘴型要模型，本地跑不动；接 sync.so 免费档
 *   （每月 3 条、≤15 秒、无卡、带水印，2026-12 查证），
 *   密钥存本机 prefs「video_sync_key」，没密钥明说怎么领，
 *   不拿音画偏移冒充口型对齐。
 * - 拼接：本地 MediaExtractor+MediaMuxer 重封装拼接，
 *   格式不一致明说拒绝，不转码假装能拼。
 *
 * 所有成品存相册 Movies/Aperio 并回读校验大小，失败明说。
 */

/** 纯逻辑：剧本解析/偏移解析/路径解析，单测覆盖。 */
object VideoStudioLogic {
    data class Segment(val scene: String, val speaker: String,
        val line: String)

    /**
     * 剧本格式（每行一段）：
     *   画面：城墙上少女望着远方 | 青槐：李扶摇！
     *   青槐：李扶摇！            （没画面用台词当画面描述）
     *   城墙上少女喊人            （没冒号整行当画面+无台词）
     */
    fun parseScript(text: String): List<Segment> {
        var body = text.replace(cachedRegexVideoStudioTools1,
            "").trim().trim('：', ':', ' ')
        // 自然说法头：「把这段做成视频：」「照这个画面来一段」
        // 不是剧本一段，剥掉再解析
        body = body.replace(cachedRegexVideoStudioTools2, "")
            .replace(cachedRegexVideoStudioTools3, "")
            .trim()
        return body.lines().map { it.trim() }.filter { it.isNotEmpty() }
            .map { raw ->
                val parts = raw.split("|", "｜").map { it.trim() }
                var scene = ""
                var speaker = ""
                var line = ""
                for (p in parts) {
                    when {
                        p.startsWith("画面") ->
                            scene = p.removePrefix("画面")
                                .trim().trim('：', ':', ' ')
                        else -> {
                            val m = cachedRegexVideoStudioTools4
                                .matchEntire(p)
                            if (m != null) {
                                speaker = m.groupValues[1].trim()
                                line = m.groupValues[2].trim()
                            } else if (scene.isEmpty()) scene = p
                            else line = p
                        }
                    }
                }
                if (scene.isEmpty()) scene = line
                Segment(scene, speaker, line)
            }.filter { it.scene.isNotEmpty() || it.line.isNotEmpty() }
    }

    /** 「声音提前300毫秒」「延后0.5秒」「偏移-200ms」→ 毫秒（提前为负）。 */
    fun parseOffsetMs(text: String): Long {
        val m = cachedRegexVideoStudioTools5
            .find(text) ?: return 0L
        val v = m.groupValues[2].toDoubleOrNull() ?: return 0L
        val unit = m.groupValues[3]
        var ms = if (unit == "秒" || unit == "s") v * 1000 else v
        if (m.groupValues[1] == "提前") ms = -kotlin.math.abs(ms)
        if (m.groupValues[1] == "延后" || m.groupValues[1] == "推迟")
            ms = kotlin.math.abs(ms)
        return ms.toLong().coerceIn(-60_000, 60_000)
    }

    /** 从原话里抠本地文件路径（/storage/... 或 ~/... 展开由调用方）。 */
    fun parsePaths(text: String): List<String> =
        cachedRegexVideoStudioTools6.findAll(text)
            .map { it.value }.toList()

    /** 台词估时：中文约 4 字/秒，最少 2 秒，给生成时长参考。 */
    fun estimateSeconds(line: String): Int =
        maxOf(2, (line.length / 4.0).toInt() + 1)

    fun stripCommand(text: String, vararg cmds: String): String {
        var s = text.trim()
        for (c in cmds) s = s.removePrefix(c)
        return s.trim().trim('：', ':', ' ')
    }

    // ---- 流式/限长（修复批2）：大文件不整份进内存 ----

    /** sync.so 接口 JSON 上限：正常几 KB，256KB 绰绰有余。 */
    const val MAX_API_BYTES = 256L * 1024

    /**
     * 成品下载/分段拷贝/上传文件上限 512MB：口型对齐免费档
     * ≤15 秒、生成分段都是短视频，超了多半是地址错/文件选错，
     * 明说拒绝，不把存储和流量吃光。本地拼接/配音的自有
     * 文件不套这个上限（流式拷贝本就不进内存）。
     */
    const val MAX_TRANSFER_BYTES = 512L * 1024 * 1024

    /**
     * 一段视频剧本段数防失控顶（不是段数限制）：逐段
     * 生成逐段扣额度、每段数分钟，100 段已是极长任务；
     * 正常短剧几段到几十段远够不到。确认框明示总段数
     * （扣费确认例外），逐段进度汇报，用户停止即停，
     * 任一段失败停下明说已生成几段。
     */
    const val MAX_SEGMENTS = 100

    /** TTS wav 上限 200MB（PCM16 约 2.5 小时台词），防超长文本拖死编码。 */
    const val MAX_WAV_BYTES = 200L * 1024 * 1024

    /**
     * 限长流式拷贝：返回实际拷贝字节数；超过 [maxBytes]
     * 返回 -1 且超限那块不写入（调用方删残缺文件并明说）。
     */
    fun copyLimited(input: java.io.InputStream,
                    output: java.io.OutputStream,
                    maxBytes: Long): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return -1L
            output.write(buf, 0, n)
        }
        return total
    }

    /** WAV 头解析结果：data 段位置/长度（已按文件实际大小收口）。 */
    data class WavInfo(val channels: Int, val sampleRate: Int,
                       val bits: Int, val dataOff: Long,
                       val dataLen: Long)

    /**
     * 只读 WAV 头（随机访问跳 chunk，不整文件读进内存）：
     * 解析 RIFF chunk 找 fmt/data，不假设固定 44 字节头。
     * 文件太小/没有 data 段返回 null；fmt 缺失时用与旧实现
     * 一致的默认值（单声道/22050/16bit），由调用方再校验。
     */
    fun parseWavHeader(file: File): WavInfo? {
        if (!file.isFile || file.length() < 44) return null
        java.io.RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            fun le16At(off: Long): Int {
                raf.seek(off)
                val b0 = raf.read(); val b1 = raf.read()
                if (b0 < 0 || b1 < 0) return 0
                return b0 or (b1 shl 8)
            }
            fun le32At(off: Long): Long =
                le16At(off).toLong() or (le16At(off + 2).toLong() shl 16)
            var channels = 1; var sampleRate = 22050; var bits = 16
            var dataOff = -1L; var dataLen = 0L
            var pos = 12L
            val idBuf = ByteArray(4)
            while (pos + 8 <= fileLen) {
                raf.seek(pos)
                if (raf.read(idBuf) < 4) break
                val id = String(idBuf, Charsets.US_ASCII)
                val size = le32At(pos + 4)
                when (id) {
                    "fmt " -> {
                        channels = le16At(pos + 10)
                        sampleRate = le32At(pos + 12).toInt()
                        bits = le16At(pos + 22)
                    }
                    "data" -> { dataOff = pos + 8; dataLen = size }
                }
                if (size < 0) break
                pos += 8 + size + (size % 2)
            }
            if (dataOff < 0) return null
            dataLen = minOf(dataLen, fileLen - dataOff)
            return WavInfo(channels, sampleRate, bits, dataOff, dataLen)
        }
    }
}

object VideoStudioTools {
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        PluginManifest(
            "videostudio", "视频工坊", "1.0.0", 1, 1,
            essential = false,
            description = "生成/配音/音画对齐/口型对齐/拼接一条龙。" +
                "这样说：「制作视频 画面：城墙少女 | 青槐：李扶摇！」" +
                "「视频配音 /storage/.../a.mp4 台词：你好」" +
                "「音画对齐 /storage/.../a.mp4 声音提前300毫秒」" +
                "「拼接视频 /storage/.../a.mp4 /storage/.../b.mp4」" +
                "「口型对齐 /storage/.../a.mp4 /storage/.../a.m4a」。" +
                "配音/对齐/拼接本地免费；生成走已配模型路由" +
                "（智谱免费档优先）；口型走 sync.so 免费档需密钥。"
        ) to object : Plugin {
            override val name = "视频工坊"
            override fun tools() = VideoStudioTools.tools()
        }
    )

    fun tools(): List<Tool> = listOf(
        VideoMakeTool(), VideoDubTool(), VideoAlignTool(),
        VideoConcatTool(), VideoLipSyncTool()
    )

    // ---- 共用：存相册（回读校验，不假报） ----

    internal fun saveToGallery(ctx: Context, file: File): String? = try {
        val name = "Aperio-视频工坊-" +
            SimpleDateFormat("MMdd-HHmmss", Locale.CHINA).format(Date()) +
            "-" + UUID.randomUUID().toString().take(8) + ".mp4"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/Aperio")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("insert")
            try {
                val copied = ctx.contentResolver.openOutputStream(uri)
                    ?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    ?: throw IllegalStateException("write")
                if (copied != file.length())
                    throw IllegalStateException("copy")
                if (ctx.contentResolver.update(uri, ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }, null, null) != 1)
                    throw IllegalStateException("publish")
                var verified = false
                ctx.contentResolver.query(uri, arrayOf(
                    MediaStore.MediaColumns.SIZE), null, null, null)
                    ?.use { c ->
                        if (c.moveToFirst())
                            verified = c.getLong(0) == file.length()
                    }
                if (!verified) throw IllegalStateException("verify")
            } catch (e: Exception) {
                runCatching { ctx.contentResolver.delete(uri, null, null) }.onFailure { AppLog.swallowed("VideoStudioTools", it) }
                throw e
            }
            "$name\n[生成视频：$uri]"
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_MOVIES), "Aperio").apply { mkdirs() }
            val dest = File(dir, name)
            val copied = file.inputStream().use { input ->
                dest.outputStream().use { input.copyTo(it) }
            }
            if (copied != file.length()) {
                dest.delete(); throw IllegalStateException("copy")
            }
            dest.absolutePath
        }
    } catch (_: Exception) { null }

    internal fun workDir(ctx: Context): File =
        File(ctx.cacheDir, "video-studio").apply { mkdirs() }

    internal fun durationMs(file: File): Long {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            var max = 0L
            for (i in 0 until ex.trackCount) {
                val d = ex.getTrackFormat(i)
                    .getLong(MediaFormat.KEY_DURATION, 0L)
                if (d > max) max = d
            }
            max / 1000
        } catch (_: Exception) { 0L } finally { ex.release() }
    }
}

/** 重封装：视频轨原样拷贝，音频轨可换源/加偏移。返回时长毫秒。 */
internal object VideoMux {
    fun remux(video: File, audio: File?, offsetMs: Long,
        out: File, orientationHint: Int = 0): Long =
        remuxCore(video, audio?.let { f ->
            { MediaExtractor().apply {
                setDataSource(f.absolutePath) } }
        }, audio == null, offsetMs, out, orientationHint)

    /** 音频源是附视频 uri（视频去水印合回原声音用）。 */
    fun remuxWithAudioUri(ctx: Context, video: File,
        audioUri: Uri, offsetMs: Long, out: File,
        orientationHint: Int = 0): Long =
        remuxCore(video, {
            MediaExtractor().apply {
                setDataSource(ctx, audioUri, null) }
        }, false, offsetMs, out, orientationHint)

    private fun remuxCore(video: File,
        openAudio: (() -> MediaExtractor)?,
        useOrigAudio: Boolean, offsetMs: Long,
        out: File, orientationHint: Int): Long {
        val vEx = MediaExtractor()
        var aEx: MediaExtractor? = null
        val muxer = MediaMuxer(out.absolutePath,
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            vEx.setDataSource(video.absolutePath)
            var vTrack = -1
            var origAudio = -1
            for (i in 0 until vEx.trackCount) {
                val mime = vEx.getTrackFormat(i)
                    .getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/") && vTrack < 0) vTrack = i
                if (mime.startsWith("audio/") && origAudio < 0)
                    origAudio = i
            }
            require(vTrack >= 0) { "没有视频轨" }
            val outV = muxer.addTrack(vEx.getTrackFormat(vTrack))
            var outA = -1
            var aTrack = -1
            if (openAudio != null) {
                aEx = openAudio()
                for (i in 0 until aEx.trackCount) {
                    val mime = aEx.getTrackFormat(i)
                        .getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("audio/")) { aTrack = i; break }
                }
                require(aTrack >= 0) { "配音文件没有音频轨" }
                outA = muxer.addTrack(aEx.getTrackFormat(aTrack))
            } else if (useOrigAudio && origAudio >= 0) {
                outA = muxer.addTrack(vEx.getTrackFormat(origAudio))
                aTrack = origAudio
            }
            // 旋转标记保留方向（竖屏视频不歪），须在 start 前设
            if (orientationHint in listOf(90, 180, 270))
                muxer.setOrientationHint(orientationHint)
            muxer.start()
            val buf = ByteBuffer.allocate(1024 * 1024)
            val info = android.media.MediaCodec.BufferInfo()
            var maxPts = 0L
            // 视频轨
            vEx.selectTrack(vTrack)
            while (true) {
                if (Stop.shouldAbort()) throw InterruptedException("停止")
                val size = vEx.readSampleData(buf, 0)
                if (size < 0) break
                info.offset = 0; info.size = size
                info.presentationTimeUs = vEx.sampleTime
                info.flags = if (vEx.sampleFlags and
                    MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                    MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(outV, buf, info)
                if (info.presentationTimeUs > maxPts)
                    maxPts = info.presentationTimeUs
                vEx.advance()
            }
            // 音频轨（换源或原轨，统一加偏移，负时间戳丢弃）
            if (outA >= 0) {
                val src = aEx ?: vEx
                if (aEx == null) {
                    src.unselectTrack(vTrack)
                    src.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                }
                src.selectTrack(aTrack)
                while (true) {
                    if (Stop.shouldAbort()) throw InterruptedException("停止")
                    val size = src.readSampleData(buf, 0)
                    if (size < 0) break
                    val pts = src.sampleTime + offsetMs * 1000
                    if (pts >= 0) {
                        info.offset = 0; info.size = size
                        info.presentationTimeUs = pts
                        info.flags = 0
                        muxer.writeSampleData(outA, buf, info)
                        if (pts > maxPts) maxPts = pts
                    }
                    src.advance()
                }
            }
            muxer.stop()
            return maxPts / 1000
        } finally {
            runCatching { muxer.release() }.onFailure { AppLog.swallowed("VideoStudioTools", it) }
            vEx.release(); aEx?.release()
        }
    }

    /**
     * 拼接：逐段重封装到同一 muxer，时间戳顺延。
     * 各段视频编码/分辨率必须一致，不一致抛错明说（不转码）。
     */
    fun concat(inputs: List<File>, out: File): Long {
        require(inputs.size >= 2) { "至少两段" }
        val muxer = MediaMuxer(out.absolutePath,
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            var outV = -1; var outA = -1
            var baseUs = 0L
            var refMime = ""; var refW = 0; var refH = 0
            var started = false
            val buf = ByteBuffer.allocate(1024 * 1024)
            val info = android.media.MediaCodec.BufferInfo()
            for ((idx, file) in inputs.withIndex()) {
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(file.absolutePath)
                    var vT = -1; var aT = -1
                    for (i in 0 until ex.trackCount) {
                        val f = ex.getTrackFormat(i)
                        val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("video/") && vT < 0) vT = i
                        if (mime.startsWith("audio/") && aT < 0) aT = i
                    }
                    require(vT >= 0) { "第${idx + 1}段没有视频轨" }
                    val vf = ex.getTrackFormat(vT)
                    val mime = vf.getString(MediaFormat.KEY_MIME) ?: ""
                    val w = vf.getInteger(MediaFormat.KEY_WIDTH, 0)
                    val h = vf.getInteger(MediaFormat.KEY_HEIGHT, 0)
                    if (idx == 0) {
                        refMime = mime; refW = w; refH = h
                        outV = muxer.addTrack(vf)
                        if (aT >= 0) outA = muxer.addTrack(
                            ex.getTrackFormat(aT))
                        muxer.start(); started = true
                    } else {
                        require(mime == refMime && w == refW && h == refH) {
                            "第${idx + 1}段格式不一致（$mime ${w}x$h，" +
                                "首段 $refMime ${refW}x$refH），" +
                                "本地拼接不转码，先统一规格再拼"
                        }
                    }
                    var segMax = 0L
                    for ((track, outTrack) in
                        listOf(vT to outV, aT to outA)) {
                        if (track < 0 || outTrack < 0) continue
                        ex.selectTrack(track)
                        ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        while (true) {
                            if (Stop.shouldAbort())
                                throw InterruptedException("停止")
                            val size = ex.readSampleData(buf, 0)
                            if (size < 0) break
                            info.offset = 0; info.size = size
                            info.presentationTimeUs =
                                baseUs + ex.sampleTime
                            info.flags = if (ex.sampleFlags and
                                MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                                MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            muxer.writeSampleData(outTrack, buf, info)
                            if (ex.sampleTime > segMax)
                                segMax = ex.sampleTime
                            ex.advance()
                        }
                        ex.unselectTrack(track)
                    }
                    baseUs += segMax + 40_000 // 段间留一帧间隔防时间戳撞
                } finally { ex.release() }
            }
            if (started) muxer.stop()
            return baseUs / 1000
        } finally { runCatching { muxer.release() }.onFailure { AppLog.swallowed("VideoStudioTools", it) } }
    }
}

/** 系统 TTS 合成 wav → AAC(.m4a)，全本地免费。 */
internal object VideoDub {
    fun synthesize(ctx: Context, text: String, outWav: File): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        var tts: TextToSpeech? = null
        val initLatch = CountDownLatch(1)
        tts = TextToSpeech(ctx.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.CHINA
                tts?.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) {
                            ok = outWav.exists() && outWav.length() > 44
                            latch.countDown()
                        }
                        @Deprecated("deprecated")
                        override fun onError(id: String?) =
                            latch.countDown()
                        override fun onError(id: String?,
                            code: Int) = latch.countDown()
                    })
                val r = tts?.synthesizeToFile(text, null, outWav,
                    "ap-dub-" + UUID.randomUUID().toString().take(8))
                if (r != TextToSpeech.SUCCESS) latch.countDown()
            } else latch.countDown()
            initLatch.countDown()
        }
        val done = latch.await(120, TimeUnit.SECONDS)
        runCatching { tts?.shutdown() }.onFailure { AppLog.swallowed("VideoStudioTools", it) }
        return done && ok
    }

    /** wav(PCM16) → AAC m4a。解析 RIFF 头，不假设固定 44 字节。 */
    fun wavToAac(wav: File, outM4a: File): Boolean {
        // 流式（修复批2）：以前把 wav 整份读进内存，
        // 长台词的 PCM wav 能有几百 MB。现在只随机读头、
        // 编码时按块从文件喂，内存只占一块缓冲；超上限
        // 直接失败明说（调用方报配音合成失败），不拖死。
        if (wav.length() > VideoStudioLogic.MAX_WAV_BYTES)
            return false
        val header = VideoStudioLogic.parseWavHeader(wav)
            ?: return false
        val channels = header.channels
        val sampleRate = header.sampleRate
        if (header.bits != 16 || channels !in 1..2 ||
            sampleRate !in 8_000..192_000) return false
        val dataLen = header.dataLen
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }
        val codec = MediaCodec.createEncoderByType(
            MediaFormat.MIMETYPE_AUDIO_AAC)
        val muxer = MediaMuxer(outM4a.absolutePath,
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            codec.configure(format, null, null,
                MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            var track = -1; var started = false
            val info = MediaCodec.BufferInfo()
            var fed = 0L
            var inputDone = false; var outputDone = false
            val bytesPerFrame = 2 * channels
            val pcm = wav.inputStream().buffered()
            // 跳到 data 段（skip 可能少跳，循环补齐）
            var toSkip = header.dataOff
            while (toSkip > 0) {
                val skipped = pcm.skip(toSkip)
                if (skipped <= 0) break
                toSkip -= skipped
            }
            val chunkBuf = ByteArray(64 * 1024)
            try {
            while (!outputDone) {
                if (Stop.shouldAbort()) return false
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx)!!
                        buf.clear()
                        val want = minOf(buf.capacity().toLong(),
                            chunkBuf.size.toLong(),
                            dataLen - fed).toInt()
                        var chunk = 0
                        while (chunk < want) {
                            val n = pcm.read(chunkBuf, chunk,
                                want - chunk)
                            if (n < 0) break
                            chunk += n
                        }
                        if (chunk <= 0) {
                            codec.queueInputBuffer(idx, 0, 0,
                                fed * 1_000_000 /
                                    (sampleRate * bytesPerFrame),
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            buf.put(chunkBuf, 0, chunk)
                            codec.queueInputBuffer(idx, 0, chunk,
                                fed * 1_000_000 /
                                    (sampleRate * bytesPerFrame), 0)
                            fed += chunk
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start(); started = true
                    }
                    outIdx >= 0 -> {
                        val buf = codec.getOutputBuffer(outIdx)!!
                        if (info.size > 0 && started &&
                            info.flags and
                            MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            muxer.writeSampleData(track, buf, info)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)
                            outputDone = true
                    }
                }
            }
            if (started) muxer.stop()
            return started && outM4a.length() > 0
            } finally {
                runCatching { pcm.close() }
                    .onFailure { AppLog.swallowed("VideoStudioTools", it) }
            }
        } catch (apErr: Exception) { AppLog.swallowed("VideoStudioTools", apErr);
            return false
        } finally {
            runCatching { codec.stop() }.onFailure { AppLog.swallowed("VideoStudioTools", it) }; codec.release()
            runCatching { muxer.release() }.onFailure { AppLog.swallowed("VideoStudioTools", it) }
        }
    }
}

private abstract class StudioTool(
    override val name: String, override val nameEn: String,
    override val description: String, private val keys: List<String>,
    override val risk: Risk
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"结合上下文补全的完整指令，含剧本/文件路径/偏移量，不要只填英文动作词"}},"required":["text"]}"""
    override fun match(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty()) return false
        val head = s.removePrefix("请帮我").removePrefix("帮我")
            .removePrefix("请").trim()
        if (listOf("不要", "别", "不用").any { head.startsWith(it) })
            return false
        return keys.any { head.startsWith(it) }
    }
    override fun describe(text: String): String = description
}

/** 一条龙：分镜生成 → 逐句配音 → 音画对齐 → 拼接。可能扣生成额度。 */
private class VideoMakeTool : StudioTool(
    "制作视频", "video_make",
    "按剧本一条龙做视频：逐段生成画面、本地配音、音画对齐、" +
        "拼接成片存相册。剧本每行一段「画面：… | 角色：台词」。" +
        "生成走已配模型路由（可能扣额度，智谱免费档优先），" +
        "配音/对齐/拼接本地免费。用户要按剧本/小说章节做视频时调用",
    listOf("制作视频", "做视频", "视频一条龙", "拍视频", "做个短剧"),
    Risk.CONFIRM
) {
    // 多段「画面：…」剧本粘贴直达，不要求先写制作视频
    override fun match(text: String): Boolean {
        if (super.match(text)) return true
        val s = text.trim()
        if (listOf("不要", "别", "不用").any {
                s.startsWith(it) }) return false
        return DirectRouter.videoSceneLineCount(s) >= 2 ||
            DirectRouter.naturalMediaGenTool(s) == "video_make"
    }
    override fun describe(text: String): String {
        val segs = VideoStudioLogic.parseScript(text)
        return "按剧本做视频共 ${segs.size} 段：逐段生成画面" +
            "（可能扣生成额度）→ 本地配音 → 对齐拼接存相册。" +
            segs.take(3).joinToString("；") {
                it.scene.take(20) +
                    if (it.line.isNotEmpty()) "「${it.line.take(16)}」"
                    else ""
            }
    }

    override fun run(ctx: Context, text: String): ToolResult {
        val segs = VideoStudioLogic.parseScript(text)
        if (segs.isEmpty()) return ToolResult(false,
            "剧本为空。格式每行一段：画面：城墙少女 | 青槐：李扶摇！")
        if (segs.size > VideoStudioLogic.MAX_SEGMENTS)
            return ToolResult(false,
                "剧本 ${segs.size} 段超过防失控顶 " +
                    VideoStudioLogic.MAX_SEGMENTS +
                    " 段（生成逐段扣额度），未开始生成，" +
                    "拆开分批做即可")
        val route = MediaGen.pickRoute(Store(ctx), true)
            ?: return ToolResult(false, MediaGen.noRouteText(true))
        val dir = VideoStudioTools.workDir(ctx)
        val clips = mutableListOf<File>()
        try {
            for ((i, seg) in segs.withIndex()) {
                if (Stop.shouldAbort()) return ToolResult(false,
                    "已停止，未成片（已生成 ${clips.size} 段在相册）")
                ToolProgress.report(
                    "第 ${i + 1}/${segs.size} 段生成画面，自动选模型：" +
                        route.modelLabel() + "…")
                val prompt = seg.scene + "，竖版，约" +
                    VideoStudioLogic.estimateSeconds(seg.line) +
                    "秒，人物说话口型自然，无字幕"
                val outcome = MediaGen.generate(ctx, true, prompt)
                if (!outcome.ok) return ToolResult(false,
                    "第 ${i + 1}/${segs.size} 段生成失败，未成片" +
                        "（前面已生成 ${clips.size} 段在相册）：" +
                        outcome.text)
                val uri = cachedRegexVideoStudioTools7
                    .find(outcome.text)?.groupValues?.get(1)
                    ?: return ToolResult(false,
                        "第 ${i + 1} 段生成了但拿不到文件，未成片")
                val raw = File(dir, "seg$i-raw.mp4")
                val copied = ctx.contentResolver
                    .openInputStream(Uri.parse(uri))?.use { input ->
                        raw.outputStream().use { out ->
                            VideoStudioLogic.copyLimited(input, out,
                                VideoStudioLogic.MAX_TRANSFER_BYTES)
                        }
                    } ?: 0L
                if (copied < 0) {
                    raw.delete()
                    return ToolResult(false,
                        "第 ${i + 1} 段文件超过512MB，太大了未成片")
                }
                if (copied <= 0) return ToolResult(false,
                    "第 ${i + 1} 段文件读不出来，未成片")
                var clip = raw
                if (seg.line.isNotEmpty()) {
                    ToolProgress.report(
                        "第 ${i + 1}/${segs.size} 段配音…")
                    val wav = File(dir, "seg$i.wav")
                    val aac = File(dir, "seg$i.m4a")
                    if (!VideoDub.synthesize(ctx,
                            seg.line, wav) ||
                        !VideoDub.wavToAac(wav, aac)) {
                        return ToolResult(false,
                            "第 ${i + 1} 段配音合成失败，未成片" +
                                "（检查系统语音引擎）")
                    }
                    val dubbed = File(dir, "seg$i-dub.mp4")
                    VideoMux.remux(raw, aac, 0, dubbed)
                    clip = dubbed
                }
                clips += clip
            }
            ToolProgress.report("拼接成片…")
            val final = File(dir, "final-" +
                System.currentTimeMillis() + ".mp4")
            val durMs = if (clips.size == 1) {
                clips[0].copyTo(final, overwrite = true)
                VideoStudioTools.durationMs(final)
            } else VideoMux.concat(clips, final)
            val saved = VideoStudioTools.saveToGallery(ctx, final)
                ?: return ToolResult(false,
                    "成片做好了但没存上相册，检查存储权限")
            return ToolResult(true,
                "视频做好了：${segs.size} 段，约 ${durMs / 1000} 秒，" +
                    "用「${route.profileName}」${route.model} 生成画面、" +
                    "本地配音对齐拼接，存相册 Aperio 文件夹：$saved")
        } catch (e: InterruptedException) { AppLog.swallowed("VideoStudioTools", e);
            return ToolResult(false, "已停止，未成片")
        } catch (e: Exception) {
            return ToolResult(false,
                "制作失败，未成片：" + (e.message ?: "未知错误"))
        }
    }
}

/** 给已有视频换本地配音。 */
private class VideoDubTool : StudioTool(
    "视频配音", "video_dub",
    "给已有视频配本地语音：系统 TTS 合成台词、编码后换掉原声轨，" +
        "可带声音提前/延后毫秒对齐。免费无密钥。" +
        "说法：「视频配音 /storage/.../a.mp4 台词：你好」",
    listOf("视频配音", "给视频配音", "配音视频"),
    Risk.SAFE
) {
    override fun run(ctx: Context, text: String): ToolResult {
        val paths = VideoStudioLogic.parsePaths(text)
        val video = paths.firstOrNull { File(it).exists() }
            ?: return ToolResult(false,
                "没找到视频文件。说法：视频配音 /storage/.../a.mp4 台词：你好")
        val line = cachedRegexVideoStudioTools8
            .find(text)?.groupValues?.get(1)?.trim()
            ?: return ToolResult(false, "没写台词。加「台词：要说的话」")
        val dir = VideoStudioTools.workDir(ctx)
        val wav = File(dir, "dub.wav"); val aac = File(dir, "dub.m4a")
        val out = File(dir, "dubbed-" +
            System.currentTimeMillis() + ".mp4")
        return try {
            ToolProgress.report("合成配音…")
            if (!VideoDub.synthesize(ctx, line, wav) ||
                !VideoDub.wavToAac(wav, aac))
                return ToolResult(false,
                    "配音合成失败（检查系统语音引擎）")
            val offset = VideoStudioLogic.parseOffsetMs(text)
            VideoMux.remux(File(video), aac, offset, out)
            val saved = VideoStudioTools.saveToGallery(ctx, out)
                ?: return ToolResult(false, "配好了但没存上相册")
            ToolResult(true, "配音完成（本地语音" +
                if (offset != 0L) "，声音偏移 ${offset} 毫秒" else "" +
                "），存相册：$saved")
        } catch (e: Exception) {
            ToolResult(false, "配音失败：" + (e.message ?: "未知错误"))
        }
    }
}

/** 音画对齐：原声轨或外加音频整体提前/延后。 */
private class VideoAlignTool : StudioTool(
    "音画对齐", "video_align",
    "修声音不同步：把视频的声音整体提前/延后指定毫秒重新封装，" +
        "也可换一条音频轨再对齐。本地免费。" +
        "说法：「音画对齐 /storage/.../a.mp4 声音提前300毫秒」",
    listOf("音画对齐", "声音对齐", "对齐声音", "修声音不同步"),
    Risk.SAFE
) {
    override fun run(ctx: Context, text: String): ToolResult {
        val paths = VideoStudioLogic.parsePaths(text)
            .filter { File(it).exists() }
        val video = paths.firstOrNull {
            it.lowercase().endsWith(".mp4") ||
                it.lowercase().endsWith(".mov")
        } ?: return ToolResult(false,
            "没找到视频文件。说法：音画对齐 /storage/.../a.mp4 声音提前300毫秒")
        val audio = paths.firstOrNull { it != video }
        val offset = VideoStudioLogic.parseOffsetMs(text)
        if (offset == 0L && audio == null) return ToolResult(false,
            "没说偏移多少。加「声音提前300毫秒」或「延后0.5秒」")
        val out = File(VideoStudioTools.workDir(ctx),
            "aligned-" + System.currentTimeMillis() + ".mp4")
        return try {
            VideoMux.remux(File(video),
                audio?.let { File(it) }, offset, out)
            val saved = VideoStudioTools.saveToGallery(ctx, out)
                ?: return ToolResult(false, "对齐了但没存上相册")
            ToolResult(true,
                "音画对齐完成：声音" +
                    if (offset < 0) "提前 ${-offset} 毫秒"
                    else "延后 $offset 毫秒" +
                    "，存相册：$saved")
        } catch (e: Exception) {
            ToolResult(false, "对齐失败：" + (e.message ?: "未知错误"))
        }
    }
}

/** 拼接多段视频（格式须一致）。 */
private class VideoConcatTool : StudioTool(
    "拼接视频", "video_concat",
    "把多段视频按顺序拼成一条存相册，本地重封装不转码，" +
        "各段编码/分辨率须一致。说法：「拼接视频 路径1 路径2」",
    listOf("拼接视频", "视频拼接", "拼视频", "合并视频"),
    Risk.SAFE
) {
    override fun run(ctx: Context, text: String): ToolResult {
        val paths = VideoStudioLogic.parsePaths(text)
        val files = paths.map { File(it) }.filter { it.exists() }
        if (files.size < 2) return ToolResult(false,
            "至少给两段存在的视频路径。说法：拼接视频 /storage/.../a.mp4 /storage/.../b.mp4")
        val out = File(VideoStudioTools.workDir(ctx),
            "concat-" + System.currentTimeMillis() + ".mp4")
        return try {
            val durMs = VideoMux.concat(files, out)
            val saved = VideoStudioTools.saveToGallery(ctx, out)
                ?: return ToolResult(false, "拼好了但没存上相册")
            ToolResult(true,
                "拼接完成：${files.size} 段约 ${durMs / 1000} 秒，存相册：$saved")
        } catch (e: Exception) {
            ToolResult(false, "拼接失败：" + (e.message ?: "未知错误"))
        }
    }
}

/**
 * 口型对齐：sync.so 免费档（每月 3 条 ≤15 秒无卡带水印）。
 * 密钥存 prefs「video_sync_key」（设置页入口待补，见报告）；
 * 没密钥明说领取路径，不冒充。
 */
private class VideoLipSyncTool : StudioTool(
    "口型对齐", "video_lipsync",
    "真改嘴型对齐配音（sync.so 免费档每月3条≤15秒带水印，需密钥）。" +
        "说法：「口型对齐 /storage/.../a.mp4 /storage/.../a.m4a」。" +
        "没密钥时明说怎么领；只修时间差用「音画对齐」",
    listOf("口型对齐", "对齐口型", "嘴型对齐"),
    Risk.CONFIRM
) {
    override fun run(ctx: Context, text: String): ToolResult {
        val key = ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)
            .getString("video_sync_key", "")?.trim().orEmpty()
        if (key.isEmpty()) return ToolResult(false,
            "口型对齐还没密钥，没办成。sync.so 免费档每月 3 条、" +
                "每条≤15秒、无需绑卡、带水印：去 sync.so 注册后在" +
                " API Keys 页建密钥，填进 AP 设置（入口待补）再试。" +
                "只修声音时间差不用密钥，说「音画对齐 … 声音提前300毫秒」")
        val paths = VideoStudioLogic.parsePaths(text)
            .filter { File(it).exists() }
        val video = paths.firstOrNull {
            it.lowercase().endsWith(".mp4") }
            ?: return ToolResult(false, "没找到视频文件路径")
        val audio = paths.firstOrNull { it != video }
            ?: return ToolResult(false,
                "没找到配音音频路径（先用「视频配音」或给 m4a/mp3）")
        return try {
            ToolProgress.report("上传视频和配音到 sync.so…")
            val vAsset = uploadAsset(key, File(video), "video/mp4")
            val aAsset = uploadAsset(key, File(audio),
                if (audio.lowercase().endsWith(".mp3"))
                    "audio/mpeg" else "audio/mp4")
            val body = JSONObject()
                .put("model", "lipsync-2")
                .put("input", JSONArray()
                    .put(JSONObject().put("type", "video")
                        .put("assetId", vAsset))
                    .put(JSONObject().put("type", "audio")
                        .put("assetId", aAsset)))
            val created = api(key, "POST", "/v2/generate", body)
            val id = created.optString("id")
            if (id.isEmpty()) return ToolResult(false,
                "sync.so 没受理：" + created.toString().take(200))
            ToolProgress.report("口型对齐生成中…")
            val deadline = System.currentTimeMillis() + 10 * 60_000
            var outputUrl = ""
            while (System.currentTimeMillis() < deadline) {
                if (Stop.shouldAbort()) return ToolResult(false,
                    "已停止等待，任务 $id 还在 sync.so，稍后重查")
                Thread.sleep(10_000)
                val job = api(key, "GET", "/v2/generate/$id", null)
                when (job.optString("status")) {
                    "COMPLETED" -> {
                        outputUrl = job.optString("outputUrl"); break
                    }
                    "FAILED", "REJECTED" -> return ToolResult(false,
                        "口型对齐失败：" +
                            job.optString("error").ifEmpty { "服务端拒绝" })
                    "NO_OP" -> return ToolResult(false,
                        "没检测到人脸，嘴型没改（原片返回），未保存")
                }
            }
            if (outputUrl.isEmpty()) return ToolResult(false,
                "等了 10 分钟还没好，任务 $id 稍后重查")
            val out = File(VideoStudioTools.workDir(ctx),
                "lipsync-" + System.currentTimeMillis() + ".mp4")
            val req = Request.Builder().url(outputUrl).build()
            SharedHttp.client(SharedHttp.Timeouts.MEDIA_DOWNLOAD)
                .newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return ToolResult(false,
                        "成品下载失败 HTTP ${resp.code}")
                    val body = resp.body
                        ?: return ToolResult(false, "成品为空")
                    if (body.contentLength() >
                        VideoStudioLogic.MAX_TRANSFER_BYTES)
                        return ToolResult(false,
                            "成品超过512MB，太大了未保存")
                    val copied = body.byteStream().use { input ->
                        out.outputStream().use { output ->
                            VideoStudioLogic.copyLimited(input,
                                output,
                                VideoStudioLogic.MAX_TRANSFER_BYTES)
                        }
                    }
                    if (copied < 0) {
                        out.delete()
                        return ToolResult(false,
                            "成品超过512MB，太大了未保存")
                    }
                    if (copied <= 0) {
                        out.delete()
                        return ToolResult(false, "成品为空")
                    }
                }
            val saved = VideoStudioTools.saveToGallery(ctx, out)
                ?: return ToolResult(false, "对齐好了但没存上相册")
            ToolResult(true, "口型对齐完成，存相册：$saved")
        } catch (e: Exception) {
            ToolResult(false,
                "口型对齐失败：" + (e.message ?: "未知错误"))
        }
    }

    private fun api(key: String, method: String, path: String,
        body: JSONObject?): JSONObject {
        val builder = Request.Builder()
            .url("https://api.sync.so$path")
            .header("x-api-key", key)
        if (method == "POST") builder.post(
            (body?.toString() ?: "{}")
                .toRequestBody("application/json".toMediaType()))
        val resp = SharedHttp.client(SharedHttp.Timeouts.MEDIA)
            .newCall(builder.build()).execute()
        val (code, text) = resp.use {
            it.code to SharedHttp.limited(it,
                VideoStudioLogic.MAX_API_BYTES)
        }
        if (text == null) throw IllegalStateException(
            "sync.so 返回超过256KB，已丢弃未处理")
        if (code !in 200..299) throw IllegalStateException(
            "sync.so HTTP $code：" + text.take(160))
        return JSONObject(text.ifEmpty { "{}" })
    }

    /** 预签名上传 → 注册资产，返回 assetId（OpenAPI 2026-12 核对）。 */
    private fun uploadAsset(key: String, file: File,
        contentType: String): String {
        require(file.length() in 1..VideoStudioLogic
            .MAX_TRANSFER_BYTES) { "文件为空或超过512MB，未上传" }
        val up = api(key, "POST", "/v2/assets/upload", JSONObject()
            .put("fileName", file.name)
            .put("contentType", contentType)
            .put("size", file.length()))
        val uploadUrl = up.optString("uploadUrl")
        val url = up.optString("url")
        require(uploadUrl.isNotEmpty() && url.isNotEmpty()) {
            "拿不到上传地址" }
        // 流式上传：asRequestBody 按块读文件，不整份进内存
        val put = Request.Builder().url(uploadUrl)
            .put(file.asRequestBody(contentType.toMediaType()))
            .build()
        SharedHttp.client(SharedHttp.Timeouts.MEDIA_DOWNLOAD)
            .newCall(put).execute().use { resp ->
                require(resp.isSuccessful) {
                    "上传失败 HTTP ${resp.code}" }
            }
        val asset = api(key, "POST", "/v2/assets", JSONObject()
            .put("name", file.name)
            .put("url", url)
            .put("type",
                if (contentType.startsWith("video")) "VIDEO"
                else "AUDIO"))
        val id = asset.optString("id")
        require(id.isNotEmpty()) { "资产注册失败" }
        return id
    }
}
