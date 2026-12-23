package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.core.ToolProgress
import com.xlm.aperiolite.data.LogRedact
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexVideoWatermarkTools1 by lazy { Regex("[\\w\\-\\u4e00-\\u9fa5（）()]+\\." +
            "(mp4|mov|mkv|webm|m4v|3gp|avi)",
            RegexOption.IGNORE_CASE) }
private val cachedRegexVideoWatermarkTools2 by lazy { Regex("[「\"“]([^」\"”]{1,40})[」\"”]") }

/**
 * 本地视频去水印（2026-12-22 方案批：最后一个真没工具）。
 * 手机本机逐帧解码→只修水印区域→重新编码，不经聊天模型，
 * 不问道德/版权（用户自己的视频，说办就办），零新依赖零新
 * 权限。原视频保留，新视频另存相册 Movies/Aperio 并回读
 * 核对时长/大小才报成功。
 *
 * 管线在 YUV（画面亮度+颜色分量）域做，不转 RGB：解码器
 * Image 平面按 stride（每行实际占宽）整行拷贝到编码器
 * Image，只对水印区域做快速填充（边缘延伸+横竖插值混合，
 * O(区域)），不用图片 inpaint 的逐层扩散（逐帧跑必爆慢）。
 * 音频压缩数据原样搬轨（VideoMux），时间戳原样保留对齐；
 * 旋转标记 setOrientationHint 保留方向，位置词按显示方向
 * 解析再映射回编码坐标。限 3 分钟/1080p，超限明说不硬跑；
 * 每帧查 Stop 可停，停了删临时文件明说未保存。
 * 纯逻辑在 VideoWatermarkLogic，单测直跑。
 */
object VideoWatermarkLogic {
    const val MAX_DURATION_MS = 180_000L
    const val MAX_LONG_SIDE = 1920
    const val MAX_SHORT_SIDE = 1080

    private val removeVerbs = listOf(
        "去掉", "去除", "消除", "抹掉", "擦掉", "弄掉",
        "处理掉", "删掉", "拿掉")
    // 概念疑问走 DirectRouter 统一词表+特有词；hard 版是
    // 请求式疑问下仍拦的子集（不含能不能/可不可以），保留。
    private val hardConceptWords = listOf(
        "怎么", "如何", "为什么", "教程", "什么意思", "是什么",
        "原理", "区别", "合法", "违法")
    private val negativeWords = listOf(
        "不要", "别", "不用", "不想", "禁止", "不许")
    private val negativeExceptions = listOf(
        "不要紧", "别担心", "别忘了", "别忘记", "不用谢",
        "不客气", "别客气")

    /**
     * 是不是视频去水印指令。明说视频/影片/带视频文件名才认；
     * 刚附了视频时光说「去水印」也认（附视频语境）。
     * 明说照片/图片且没说视频不抢图片工具；疑问（合法吗/
     * 怎么去/…吗）/否定不误触发；请求式疑问（能不能帮我
     * 去掉…/可以把…去掉吗）是下令不是提问，照办。
     */
    fun isRequest(text: String,
                  hasAttachedVideo: Boolean = false): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300) return false
        if ("水印" !in s) return false
        // 否定只看首句（与 DirectRouter 同规矩），例外词先摘
        val idx = s.indexOfFirst { it in "。！？!?；;\n" }
        var first = if (idx < 0) s else s.substring(0, idx)
        for (ex in negativeExceptions) first = first.replace(ex, "")
        if (negativeWords.any { it in first }) return false
        val requestForm = listOf("能不能帮我", "可不可以帮我",
            "可以帮我", "能帮我", "帮我", "麻烦你", "请你")
            .any { it in s } ||
            ("可以" in s && removeVerbs.any { it in s })
        if (requestForm) {
            // 「帮我看看怎么去/合法吗」仍是提问，不下令
            if (hardConceptWords.any { it in s }) return false
        } else {
            if (DirectRouter.isConceptQuestion(s,
                    listOf("什么意思", "合法", "违法")))
                return false
            if (s.endsWith("吗") || s.endsWith("？") ||
                s.endsWith("?")) return false
        }
        val hasRemove = "去水印" in s ||
            removeVerbs.any { it in s }
        if (!hasRemove) return false
        val explicitVideo = listOf("视频", "影片", "片子",
            "短片", "录像").any { it in s } ||
            fileKeyword(s).isNotEmpty()
        if (!explicitVideo && listOf("照片", "图片", "这张图",
                "截图", "相片").any { it in s }) return false
        return explicitVideo || hasAttachedVideo
    }

    /** 从指令里拆视频文件名（带扩展名才认，不猜；
     *  「去掉海边.mp4」把指令词剥掉，只留文件名）。 */
    fun fileKeyword(text: String): String =
        MediaFileKeyword.extract(text,
            cachedRegexVideoWatermarkTools1,
            listOf("帮我把", "帮我", "请把", "去掉",
                "去除", "把", "这个", "这条", "那个", "视频",
                "影片", "处理", "的", "里"))

    /** 引号里的名字关键词（「海边」那个视频），没引号空串；
     *  引号里是位置/水印词的不当文件名。 */
    fun quotedKeyword(text: String): String {
        val q = cachedRegexVideoWatermarkTools2
            .find(text)?.groupValues?.get(1)?.trim().orEmpty()
        if (q in listOf("右下角", "左上角", "右上角", "左下角",
                "中间", "底部", "顶部", "水印", "视频", "右下",
                "左上", "右上", "左下")) return ""
        return q
    }

    /**
     * 限幅判定：时长>3分钟或画面超 1080p 等效（长边>1920
     * 或短边>1080，竖屏 1080×1920 算过）返回明说超限+出路
     * 的话；没超返回 null。尺寸读不到也明说不硬跑。
     */
    fun limitReason(width: Int, height: Int,
                    durationMs: Long): String? {
        if (width <= 0 || height <= 0)
            return "读不到这个视频的画面尺寸，未处理。" +
                "换一个常见的 MP4 视频再试，原视频没动"
        val longSide = maxOf(width, height)
        val shortSide = minOf(width, height)
        if (longSide > MAX_LONG_SIDE || shortSide > MAX_SHORT_SIDE)
            return "这个视频画面是 " + width + "×" + height +
                "，超过 1080p（1920×1080）上限，未处理" +
                "（硬跑手机会发热卡死）。先把视频压到 1080p 内" +
                "或裁一小段再说视频去水印，原视频没动"
        if (durationMs > MAX_DURATION_MS)
            return "这个视频约 " + (durationMs / 1000) +
                " 秒，超过 3 分钟上限，未处理" +
                "（硬跑手机会发热卡死）。先裁到 3 分钟内" +
                "再说视频去水印，原视频没动"
        return null
    }

    /**
     * HDR（高动态范围）/10 位色深判定：本地逐帧按普通
     * 8 位画面处理会把颜色洗掉，宁可明说不支持不假报。
     * colorTransfer: 6=ST2084(PQ)、7=HLG；
     * profile: HEVC/AV1/VP9 的 2 档是 10 位色深。
     */
    fun isHdr(colorTransfer: Int, profile: Int,
              mime: String): Boolean {
        if (mime == "video/dolby-vision") return true
        if (colorTransfer == 6 || colorTransfer == 7) return true
        if (profile == 2 && mime in listOf("video/hevc",
                "video/av01", "video/x-vnd.on2.vp9")) return true
        return false
    }

    fun normalizeRotation(rotation: Int): Int =
        ((rotation % 360) + 360) % 360

    /** 显示尺寸：旋转 90/270 时宽高互换。 */
    fun displaySize(width: Int, height: Int,
                    rotation: Int): Pair<Int, Int> =
        if (normalizeRotation(rotation) in listOf(90, 270))
            height to width else width to height

    /**
     * 显示坐标区域 → 编码坐标区域。旋转标记是「编码画面
     * 顺时针转多少度显示」，用户说的右下角是显示方向的，
     * 修之前先映射回编码画面，不然竖屏视频修错角。
     */
    fun mapRegionToCoded(region: WatermarkLogic.Region,
                         codedWidth: Int, codedHeight: Int,
                         rotation: Int): WatermarkLogic.Region {
        val w = codedWidth; val h = codedHeight
        val mapped = when (normalizeRotation(rotation)) {
            90 -> WatermarkLogic.Region(region.top,
                h - region.right, region.bottom,
                h - region.left, region.label, region.defaulted)
            180 -> WatermarkLogic.Region(w - region.right,
                h - region.bottom, w - region.left,
                h - region.top, region.label, region.defaulted)
            270 -> WatermarkLogic.Region(w - region.bottom,
                region.left, w - region.top, region.right,
                region.label, region.defaulted)
            else -> region
        }
        val l = mapped.left.coerceIn(0, w)
        val t = mapped.top.coerceIn(0, h)
        return WatermarkLogic.Region(l, t,
            mapped.right.coerceIn(l, w),
            mapped.bottom.coerceIn(t, h),
            mapped.label, mapped.defaulted)
    }

    /**
     * 快速填充一个平面（亮度或颜色分量，字节数组+行宽）：
     * 区域内每点取横向插值（左右边缘之间）和纵向插值
     * （上下边缘之间）的平均；只有一侧边缘就延伸那侧，
     * 角落区域（右下角）用左边缘横向延伸+上边缘纵向延伸
     * 混合，条纹比单向延伸轻。O(区域)，区域外原样；
     * 四边都没源像素（区域盖满）返回 false 不假报。
     * scratch 数组可复用免每帧分配，长度不够自动新分配。
     */
    fun fastFillPlane(data: ByteArray, width: Int, height: Int,
                      stride: Int, region: WatermarkLogic.Region,
                      scratchTop: FloatArray? = null,
                      scratchDiff: FloatArray? = null): Boolean {
        if (width <= 0 || height <= 0 || stride < width ||
            data.size < stride * (height - 1) + width) return false
        val l = region.left.coerceIn(0, width)
        val t = region.top.coerceIn(0, height)
        val r = region.right.coerceIn(l, width)
        val b = region.bottom.coerceIn(t, height)
        if (l >= r || t >= b) return false
        val hasLeft = l > 0; val hasRight = r < width
        val hasTop = t > 0; val hasBottom = b < height
        if (!hasLeft && !hasRight && !hasTop && !hasBottom)
            return false
        val rw = r - l; val rh = b - t
        // 每列上/下边缘值预读（区域外，不会被填充覆盖）
        val colTop = if (scratchTop != null &&
            scratchTop.size >= width) scratchTop
            else FloatArray(width)
        val colDiff = if (scratchDiff != null &&
            scratchDiff.size >= width) scratchDiff
            else FloatArray(width)
        if (hasTop || hasBottom) {
            for (x in l until r) {
                val topV = if (hasTop)
                    (data[(t - 1) * stride + x].toInt() and 0xFF)
                        .toFloat() else 0f
                val botV = if (hasBottom)
                    (data[b * stride + x].toInt() and 0xFF)
                        .toFloat() else 0f
                colTop[x] = when {
                    hasTop && hasBottom -> topV
                    hasTop -> topV
                    else -> botV
                }
                colDiff[x] = if (hasTop && hasBottom)
                    botV - topV else 0f
            }
        }
        val hasH = hasLeft || hasRight
        val hasV = hasTop || hasBottom
        for (y in t until b) {
            val rowOff = y * stride
            val leftV = if (hasLeft)
                (data[rowOff + l - 1].toInt() and 0xFF).toFloat()
                else 0f
            val rightV = if (hasRight)
                (data[rowOff + r].toInt() and 0xFF).toFloat()
                else 0f
            // 横向插值步进：x=l 时离左边缘 1 步、离右 rw 步
            val hStart: Float
            val hStep: Float
            when {
                hasLeft && hasRight -> {
                    hStep = (rightV - leftV) / (rw + 1)
                    hStart = leftV + hStep
                }
                hasLeft -> { hStart = leftV; hStep = 0f }
                hasRight -> { hStart = rightV; hStep = 0f }
                else -> { hStart = 0f; hStep = 0f }
            }
            val fy = (y - t + 1).toFloat() / (rh + 1)
            var hVal = hStart
            for (x in l until r) {
                val v = when {
                    hasH && hasV ->
                        (hVal + colTop[x] + colDiff[x] * fy) * 0.5f
                    hasH -> hVal
                    else -> colTop[x] + colDiff[x] * fy
                }
                data[rowOff + x] =
                    v.toInt().coerceIn(0, 255).toByte()
                hVal += hStep
            }
        }
        return true
    }

    /** 编码码率：源码率在合理范围就沿用（画质/体积接近原片），
     *  没有按画面估，封顶防文件爆炸。 */
    fun bitrateFor(width: Int, height: Int, fps: Int,
                   sourceBitrate: Int): Int {
        if (sourceBitrate in 200_000..20_000_000)
            return sourceBitrate.coerceIn(800_000, 16_000_000)
        val est = (width.toLong() * height *
            fps.coerceIn(1, 60) * 0.15).toLong()
        return est.coerceIn(1_000_000L, 12_000_000L).toInt()
    }
}

/**
 * 用户刚附的视频暂存：界面发送时登记 uri（不落盘、不读
 * base64 本体，大视频也附得上），工具优先用它，一次性、
 * 5 分钟过期。仿 AttachedImageHolder。
 */
object AttachedVideoHolder {
    private val holder = FreshAttachmentHolder("刚附的视频")

    fun set(videoUri: String, videoName: String) =
        holder.set(videoUri, videoName)

    fun hasFresh(now: Long = System.currentTimeMillis()): Boolean =
        holder.hasFresh(now)

    fun consume(now: Long = System.currentTimeMillis()):
        Pair<String, String>? = holder.consume(now)

    fun clear() = holder.clear()
}

/** 最近视频扫描结果：文件 + 目录可读情况（明说没扫全）。 */
internal data class RecentVideo(val file: File?,
                                val readable: Boolean,
                                val unreadable: Int)

/**
 * 扫 DCIM/Pictures/Movies/Downloads 前几层找最近视频；
 * 排除本工具自己的「视频去水印-」输出，免得拿处理过的
 * 当原片。关键词按文件名/主名包含匹配。
 */
internal fun recentVideoFile(keyword: String): RecentVideo {
    val roots = listOf(
        Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DCIM),
        Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_PICTURES),
        Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_MOVIES),
        Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS))
    var readable = false
    var unreadable = 0
    val candidates = mutableListOf<File>()
    val kw = keyword.lowercase()
    val kwStem = kw.substringBeforeLast('.', kw)
    fun scan(dir: File, depth: Int) {
        val kids = dir.listFiles()
        if (kids == null) { unreadable++; return }
        readable = true
        kids.forEach { f ->
            when {
                f.isFile && f.extension.lowercase() in
                    listOf("mp4", "mov", "mkv", "webm", "m4v",
                        "3gp") &&
                    !f.name.startsWith("视频去水印-") &&
                    (kw.isEmpty() ||
                        kw in f.name.lowercase() ||
                        kwStem in f.name.lowercase()) ->
                    candidates += f
                f.isDirectory && depth < 2 -> scan(f, depth + 1)
            }
        }
    }
    roots.forEach { scan(it, 0) }
    return RecentVideo(
        candidates.maxByOrNull { it.lastModified() },
        readable, unreadable)
}

/** 视频来源：文件路径或附视频 uri；label 明说用了哪个。 */
private sealed class VideoSource(val displayName: String,
                                 val label: String) {
    class FromFile(val file: File, label: String) :
        VideoSource(file.name, label)
    class FromUri(val uri: Uri, name: String, label: String) :
        VideoSource(name, label)
}

/** 探针结果：轨信息一次读清，后面管线/限幅/明说都用它。 */
private data class VideoProbe(
    val videoTrack: Int, val audioTrack: Int,
    val videoMime: String, val audioMime: String,
    val width: Int, val height: Int, val rotation: Int,
    val durationMs: Long, val fps: Int, val bitrate: Int,
    val colorTransfer: Int, val profile: Int)

private class VideoWatermarkException(message: String) :
    Exception(message)

private class TranscodeStopped(val frames: Int) : Exception()

private fun fmtInt(f: MediaFormat, key: String, def: Int): Int =
    try { f.getInteger(key) } catch (_: Exception) { def }

private fun fmtLong(f: MediaFormat, key: String, def: Long): Long =
    try { f.getLong(key) } catch (_: Exception) { def }

/** 打开提取器（文件或 uri），uri 的文件描述符随句柄关。 */
private class ExtractorHandle(val extractor: MediaExtractor,
                              private val pfd: ParcelFileDescriptor?) {
    fun close() {
        runCatching { extractor.release() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
        runCatching { pfd?.close() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
    }
}

private fun openExtractor(ctx: Context,
                          source: VideoSource): ExtractorHandle {
    val ex = MediaExtractor()
    return try {
        when (source) {
            is VideoSource.FromFile -> {
                ex.setDataSource(source.file.absolutePath)
                ExtractorHandle(ex, null)
            }
            is VideoSource.FromUri -> {
                val pfd = ctx.contentResolver
                    .openFileDescriptor(source.uri, "r")
                    ?: throw VideoWatermarkException(
                        "刚附的视频打不开，未处理。重新附一次再说视频去水印")
                try {
                    ex.setDataSource(pfd.fileDescriptor)
                } catch (e: Exception) {
                    runCatching { pfd.close() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }; throw e
                }
                ExtractorHandle(ex, pfd)
            }
        }
    } catch (e: VideoWatermarkException) {
        runCatching { ex.release() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }; throw e
    } catch (_: SecurityException) {
        runCatching { ex.release() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
        throw VideoWatermarkException(
            "这个视频读不了（权限过期或没给文件访问），未处理。" +
                "重新附一次视频，或去设置→权限开「文件访问」再试")
    } catch (_: Exception) {
        runCatching { ex.release() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
        throw VideoWatermarkException(
            "这个视频读不出来（文件损坏或格式太特殊），未处理。" +
                "换一个常见的 MP4 视频再试，原视频没动")
    }
}

private fun probeVideo(ctx: Context,
                       source: VideoSource): VideoProbe {
    val handle = openExtractor(ctx, source)
    try {
        val ex = handle.extractor
        var vTrack = -1; var aTrack = -1
        var vFmt: MediaFormat? = null
        var aMime = ""
        var maxDurUs = 0L
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            val dur = fmtLong(f, MediaFormat.KEY_DURATION, 0L)
            if (dur > maxDurUs) maxDurUs = dur
            if (mime.startsWith("video/") && vTrack < 0) {
                vTrack = i; vFmt = f
            }
            if (mime.startsWith("audio/") && aTrack < 0) {
                aTrack = i; aMime = mime
            }
        }
        val vf = vFmt ?: throw VideoWatermarkException(
            "这个文件里没有视频画面轨，未处理。" +
                "确认选的是视频文件再试，原文件没动")
        var width = fmtInt(vf, MediaFormat.KEY_WIDTH, 0)
        var height = fmtInt(vf, MediaFormat.KEY_HEIGHT, 0)
        var rotation = fmtInt(vf, MediaFormat.KEY_ROTATION, 0)
        var durationMs = maxDurUs / 1000
        // 轨信息缺项时用系统元数据兜底（尺寸/方向/时长）
        if (width <= 0 || height <= 0 || durationMs <= 0) {
            runCatching {
                val r = MediaMetadataRetriever()
                try {
                    when (source) {
                        is VideoSource.FromFile ->
                            r.setDataSource(source.file.absolutePath)
                        is VideoSource.FromUri ->
                            r.setDataSource(ctx, source.uri)
                    }
                    if (width <= 0) width = r.extractMetadata(
                        MediaMetadataRetriever
                            .METADATA_KEY_VIDEO_WIDTH)
                        ?.toIntOrNull() ?: 0
                    if (height <= 0) height = r.extractMetadata(
                        MediaMetadataRetriever
                            .METADATA_KEY_VIDEO_HEIGHT)
                        ?.toIntOrNull() ?: 0
                    if (rotation == 0) rotation = r.extractMetadata(
                        MediaMetadataRetriever
                            .METADATA_KEY_VIDEO_ROTATION)
                        ?.toIntOrNull() ?: 0
                    if (durationMs <= 0) durationMs =
                        r.extractMetadata(
                            MediaMetadataRetriever
                                .METADATA_KEY_DURATION)
                            ?.toLongOrNull() ?: 0L
                } finally { runCatching { r.release() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) } }
            }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
        }
        var fps = fmtInt(vf, MediaFormat.KEY_FRAME_RATE, 0)
        if (fps <= 0) fps = try {
            vf.getFloat(MediaFormat.KEY_FRAME_RATE).toInt()
        } catch (_: Exception) { 0 }
        if (fps <= 0) fps = 30
        return VideoProbe(
            vTrack, aTrack,
            vf.getString(MediaFormat.KEY_MIME) ?: "", aMime,
            width, height,
            VideoWatermarkLogic.normalizeRotation(rotation),
            durationMs, fps.coerceIn(1, 240),
            fmtInt(vf, MediaFormat.KEY_BIT_RATE, 0),
            fmtInt(vf, MediaFormat.KEY_COLOR_TRANSFER, -1),
            fmtInt(vf, MediaFormat.KEY_PROFILE, -1))
    } finally { handle.close() }
}

/**
 * 逐帧转码：解码 Image → 整行拷贝+区域快速填充 →
 * AVC（H.264）编码 → 纯视频临时 MP4。音频不在这步，
 * 后面原样搬轨合回。返回处理帧数。
 */
private object VideoTranscoder {
    fun transcode(ctx: Context, source: VideoSource,
                  probe: VideoProbe,
                  regionCoded: WatermarkLogic.Region,
                  encWidth: Int, encHeight: Int,
                  outFile: File): Int {
        val handle = openExtractor(ctx, source)
        val extractor = handle.extractor
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var frames = 0
        try {
            extractor.selectTrack(probe.videoTrack)
            val srcFormat = extractor.getTrackFormat(probe.videoTrack)
            // 大关键帧别撑爆解码输入缓冲
            runCatching {
                srcFormat.setInteger(
                    MediaFormat.KEY_MAX_INPUT_SIZE,
                    (probe.width.toLong() * probe.height * 3 / 2)
                        .coerceIn(1_048_576L, 16_777_216L).toInt())
            }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
            decoder = try {
                MediaCodec.createDecoderByType(probe.videoMime)
            } catch (_: Exception) {
                throw VideoWatermarkException(
                    "这个视频的编码格式（" + probe.videoMime +
                        "）这台手机解不了，未处理。" +
                        "先转成常见的 MP4（H.264 编码）再试，原视频没动")
            }
            try {
                decoder.configure(srcFormat, null, null, 0)
                decoder.start()
            } catch (_: Exception) {
                throw VideoWatermarkException(
                    "这个视频解码器打不开（格式太特殊或 HDR），" +
                        "未处理。先转成常见的 MP4 再试，原视频没动")
            }
            val encFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, encWidth, encHeight)
                .apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities
                            .COLOR_FormatYUV420Flexible)
                    setInteger(MediaFormat.KEY_BIT_RATE,
                        VideoWatermarkLogic.bitrateFor(
                            encWidth, encHeight, probe.fps,
                            probe.bitrate))
                    setInteger(MediaFormat.KEY_FRAME_RATE,
                        probe.fps.coerceIn(1, 60))
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    // 不出 B 帧：输出时间戳严格递增，封装不撞序
                    if (Build.VERSION.SDK_INT >= 29)
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            encoder = try {
                MediaCodec.createEncoderByType(
                    MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(encFormat, null, null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            } catch (_: Exception) {
                throw VideoWatermarkException(
                    "这台手机的视频编码器打不开，未处理，原视频没动")
            }
            muxer = MediaMuxer(outFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (probe.rotation != 0)
                muxer.setOrientationHint(probe.rotation)

            // 区域 scratch 一次分配逐帧复用，不每帧大数组
            val regionW = (regionCoded.right -
                regionCoded.left).coerceAtLeast(1)
            val regionH = (regionCoded.bottom -
                regionCoded.top).coerceAtLeast(1)
            val scratch = ByteArray((regionW + 2) * (regionH + 2))
            val scratchTop =
                FloatArray(maxOf(encWidth, encHeight) + 4)
            val scratchDiff =
                FloatArray(maxOf(encWidth, encHeight) + 4)

            var outTrack = -1
            var lastMuxPts = -1L
            var lastEncPts = -1L
            val frameDurUs = 1_000_000L / probe.fps.coerceIn(1, 60)
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var lastProgressAt = System.currentTimeMillis()
            var lastReportedPct = -1
            val durationUs = probe.durationMs * 1000

            fun checkStall() {
                if (System.currentTimeMillis() - lastProgressAt >
                    20_000L)
                    throw VideoWatermarkException(
                        "处理卡住了（20 秒没进展，已处理 " + frames +
                            " 帧），已停下未保存，原视频没动。" +
                            "换一个短一点的视频再试")
            }

            // 排空编码器输出写进封装；返回编码是否已结束
            fun drainEncoder(): Boolean {
                while (true) {
                    val info = MediaCodec.BufferInfo()
                    val idx = encoder!!.dequeueOutputBuffer(info, 0)
                    when {
                        idx == MediaCodec
                            .INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted)
                                throw VideoWatermarkException(
                                    "编码格式中途变了，未保存，原视频没动")
                            outTrack = muxer!!.addTrack(
                                encoder.outputFormat)
                            muxer.start(); muxerStarted = true
                            lastProgressAt =
                                System.currentTimeMillis()
                        }
                        idx >= 0 -> {
                            val buf = encoder.getOutputBuffer(idx)
                            if (buf != null && info.size > 0 &&
                                muxerStarted && info.flags and
                                MediaCodec
                                    .BUFFER_FLAG_CODEC_CONFIG == 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                if (info.presentationTimeUs <=
                                    lastMuxPts)
                                    info.presentationTimeUs =
                                        lastMuxPts + 1
                                muxer!!.writeSampleData(
                                    outTrack, buf, info)
                                lastMuxPts = info.presentationTimeUs
                            }
                            encoder.releaseOutputBuffer(idx, false)
                            lastProgressAt =
                                System.currentTimeMillis()
                            if (info.flags and MediaCodec
                                    .BUFFER_FLAG_END_OF_STREAM != 0)
                                return true
                        }
                        else -> return false
                    }
                }
            }

            fun awaitEncoderInput(): Int {
                while (true) {
                    if (Stop.shouldAbort())
                        throw TranscodeStopped(frames)
                    if (drainEncoder())
                        throw VideoWatermarkException(
                            "编码提前结束了，未保存，原视频没动")
                    val idx = encoder!!
                        .dequeueInputBuffer(10_000)
                    if (idx >= 0) return idx
                    checkStall()
                }
            }

            while (!encoderDone) {
                if (Stop.shouldAbort())
                    throw TranscodeStopped(frames)
                checkStall()
                // 1) 喂解码器压缩数据
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)
                            ?: throw VideoWatermarkException(
                                "解码器输入拿不到，未保存，原视频没动")
                        buf.clear()
                        if (extractor.sampleSize > buf.capacity())
                            throw VideoWatermarkException(
                                "视频帧数据超过解码缓冲，未保存，" +
                                    "原视频没动")
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size,
                                extractor.sampleTime.coerceAtLeast(0),
                                0)
                            extractor.advance()
                        }
                        lastProgressAt = System.currentTimeMillis()
                    }
                }
                // 2) 取解码帧，修区域，喂编码器
                if (!decoderDone) {
                    val info = MediaCodec.BufferInfo()
                    val outIdx = decoder
                        .dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec
                            .INFO_OUTPUT_FORMAT_CHANGED ->
                            lastProgressAt =
                                System.currentTimeMillis()
                        outIdx >= 0 -> {
                            lastProgressAt =
                                System.currentTimeMillis()
                            val isEos = info.flags and MediaCodec
                                .BUFFER_FLAG_END_OF_STREAM != 0
                            if (info.size > 0 || !isEos) {
                                val image = decoder
                                    .getOutputImage(outIdx)
                                if (image == null) {
                                    decoder.releaseOutputBuffer(
                                        outIdx, false)
                                    if (info.size > 0)
                                        throw VideoWatermarkException(
                                            "这台手机解码器输出的画面格式" +
                                                "本地逐帧处理不了，未保存，" +
                                                "原视频没动")
                                } else {
                                    try {
                                        val encIdx =
                                            awaitEncoderInput()
                                        val encImage = encoder!!
                                            .getInputImage(encIdx)
                                            ?: throw VideoWatermarkException(
                                                "编码器输入画面拿不到，" +
                                                    "未保存，原视频没动")
                                        copyAndPatch(image, encImage,
                                            encWidth, encHeight,
                                            regionCoded, scratch,
                                            scratchTop, scratchDiff)
                                        var pts = info
                                            .presentationTimeUs
                                            .coerceAtLeast(0)
                                        if (pts <= lastEncPts &&
                                            lastEncPts >= 0)
                                            pts = lastEncPts + 1
                                        if (durationUs <= 0 &&
                                            pts > 185_000_000L)
                                            throw VideoWatermarkException(
                                                "这个视频超过 3 分钟上限，" +
                                                    "已停下未保存。" +
                                                    "先裁到 3 分钟内再试，" +
                                                    "原视频没动")
                                        encoder.queueInputBuffer(
                                            encIdx, 0, 0, pts, 0)
                                        lastEncPts = pts
                                        frames++
                                        // 进度百分比（时长未知报帧数）
                                        if (durationUs > 0) {
                                            val pct = (pts * 100 /
                                                durationUs)
                                                .toInt()
                                                .coerceIn(0, 99)
                                            if (pct > lastReportedPct) {
                                                lastReportedPct = pct
                                                ToolProgress.report(
                                                    "视频去水印处理中 " +
                                                        pct + "%（已处理 " +
                                                        frames +
                                                        " 帧），说停止可停")
                                            }
                                        } else if (frames % 90 == 0) {
                                            ToolProgress.report(
                                                "视频去水印处理中" +
                                                    "（已处理 " + frames +
                                                    " 帧），说停止可停")
                                        }
                                    } finally {
                                        decoder.releaseOutputBuffer(
                                            outIdx, false)
                                    }
                                }
                            } else {
                                decoder.releaseOutputBuffer(
                                    outIdx, false)
                            }
                            if (isEos) {
                                decoderDone = true
                                val encIdx = awaitEncoderInput()
                                encoder!!.queueInputBuffer(encIdx,
                                    0, 0,
                                    (lastEncPts + frameDurUs)
                                        .coerceAtLeast(0),
                                    MediaCodec
                                        .BUFFER_FLAG_END_OF_STREAM)
                            }
                        }
                    }
                }
                // 3) 排空编码输出
                if (drainEncoder()) encoderDone = true
            }
            if (frames == 0)
                throw VideoWatermarkException(
                    "没从这个视频里解出画面帧，未保存。" +
                        "换一个常见的 MP4 视频再试，原视频没动")
            if (!muxerStarted)
                throw VideoWatermarkException(
                    "新视频没封装出来，未保存，原视频没动")
            muxer.stop()
            return frames
        } finally {
            runCatching { decoder?.stop() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
            runCatching { decoder?.release() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
            runCatching { encoder?.stop() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
            runCatching { encoder?.release() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
            runCatching { muxer?.release() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
            handle.close()
        }
    }

    /**
     * 解码帧整行拷贝到编码帧（只拷贝不逐像素转换），
     * 再只修水印区域：区域+1 像素边框抽到 scratch 平面
     * 快速填充后写回。颜色分量平面区域按一半缩放。
     */
    private fun copyAndPatch(
        src: android.media.Image, dst: android.media.Image,
        encWidth: Int, encHeight: Int,
        region: WatermarkLogic.Region, scratch: ByteArray,
        scratchTop: FloatArray, scratchDiff: FloatArray) {
        if (src.format != ImageFormat.YUV_420_888 ||
            dst.format != ImageFormat.YUV_420_888 ||
            src.planes.size < 3 || dst.planes.size < 3)
            throw VideoWatermarkException(
                "这台手机解码/编码画面格式本地逐帧处理不了，" +
                    "未保存，原视频没动")
        for (planeIdx in 0..2) {
            val planeW = if (planeIdx == 0) encWidth
                else (encWidth + 1) / 2
            val planeH = if (planeIdx == 0) encHeight
                else (encHeight + 1) / 2
            val srcPlane = src.planes[planeIdx]
            val dstPlane = dst.planes[planeIdx]
            val srcCrop = src.cropRect
            val dstCrop = dst.cropRect
            val srcOffX = if (planeIdx == 0) srcCrop.left
                else srcCrop.left / 2
            val srcOffY = if (planeIdx == 0) srcCrop.top
                else srcCrop.top / 2
            val dstOffX = if (planeIdx == 0) dstCrop.left
                else dstCrop.left / 2
            val dstOffY = if (planeIdx == 0) dstCrop.top
                else dstCrop.top / 2
            val srcPlaneW = if (planeIdx == 0) srcCrop.width()
                else (srcCrop.width() + 1) / 2
            val srcPlaneH = if (planeIdx == 0) srcCrop.height()
                else (srcCrop.height() + 1) / 2
            val srcBuf = srcPlane.buffer.duplicate()
            val dstBuf = dstPlane.buffer.duplicate()
            // 整行拷贝（源比编码宽/高小 1 像素时边缘延伸补齐）
            for (y in 0 until planeH) {
                val sy = minOf(y, (srcPlaneH - 1).coerceAtLeast(0))
                val srcRow = (srcOffY + sy) * srcPlane.rowStride
                val dstRow = (dstOffY + y) * dstPlane.rowStride
                if (srcPlane.pixelStride == 1 &&
                    dstPlane.pixelStride == 1) {
                    val copyLen = minOf(planeW, srcPlaneW)
                    srcBuf.position(srcRow + srcOffX)
                    srcBuf.limit(srcRow + srcOffX + copyLen)
                    dstBuf.position(dstRow + dstOffX)
                    dstBuf.put(srcBuf)
                    if (copyLen < planeW && copyLen > 0) {
                        val edge = dstBuf.get(
                            dstRow + dstOffX + copyLen - 1)
                        for (x in copyLen until planeW)
                            dstBuf.put(dstRow + dstOffX + x, edge)
                    }
                } else {
                    for (x in 0 until planeW) {
                        val sx = minOf(x,
                            (srcPlaneW - 1).coerceAtLeast(0))
                        dstBuf.put(
                            dstRow + (dstOffX + x) *
                                dstPlane.pixelStride,
                            srcBuf.get(srcRow + (srcOffX + sx) *
                                srcPlane.pixelStride))
                    }
                }
            }
            // 本平面水印区域（颜色分量一半尺寸）
            val pr = if (planeIdx == 0) region
                else WatermarkLogic.Region(
                    region.left / 2, region.top / 2,
                    (region.right + 1) / 2,
                    (region.bottom + 1) / 2,
                    region.label, region.defaulted)
            val l = pr.left.coerceIn(0, planeW)
            val t = pr.top.coerceIn(0, planeH)
            val r = pr.right.coerceIn(l, planeW)
            val b = pr.bottom.coerceIn(t, planeH)
            if (l >= r || t >= b) continue
            val rw = r - l; val rh = b - t
            val sx0 = if (l > 0) 1 else 0
            val sy0 = if (t > 0) 1 else 0
            val ex0 = if (r < planeW) 1 else 0
            val ey0 = if (b < planeH) 1 else 0
            val sw = rw + sx0 + ex0
            val sh = rh + sy0 + ey0
            if (sw * sh > scratch.size)
                throw VideoWatermarkException(
                    "逐帧处理缓冲不够（区域" + sw + "×" + sh +
                        "），未保存，原视频没动")
            // 抽区域+边框到 scratch
            for (row in 0 until sh) {
                val srcY = dstOffY + t - sy0 + row
                val srcX0 = dstOffX + l - sx0
                if (dstPlane.pixelStride == 1) {
                    dstBuf.position(
                        srcY * dstPlane.rowStride + srcX0)
                    dstBuf.limit(
                        srcY * dstPlane.rowStride + srcX0 + sw)
                    dstBuf.get(scratch, row * sw, sw)
                } else {
                    for (col in 0 until sw)
                        scratch[row * sw + col] = dstBuf.get(
                            srcY * dstPlane.rowStride +
                                (srcX0 + col) *
                                dstPlane.pixelStride)
                }
            }
            VideoWatermarkLogic.fastFillPlane(scratch, sw, sh, sw,
                WatermarkLogic.Region(sx0, sy0, sx0 + rw,
                    sy0 + rh, pr.label, pr.defaulted),
                scratchTop, scratchDiff)
            // 写回区域（边框不动）
            for (row in 0 until rh) {
                val dstY = dstOffY + t + row
                if (dstPlane.pixelStride == 1) {
                    dstBuf.position(
                        dstY * dstPlane.rowStride + dstOffX + l)
                    dstBuf.put(scratch,
                        (sy0 + row) * sw + sx0, rw)
                } else {
                    for (col in 0 until rw)
                        dstBuf.put(
                            dstY * dstPlane.rowStride +
                                (dstOffX + l + col) *
                                dstPlane.pixelStride,
                            scratch[(sy0 + row) * sw + sx0 + col])
                }
            }
        }
    }
}

private data class SavedVideo(val name: String, val size: Long,
                              val uri: String)

/**
 * 流式存相册 Movies/Aperio 并回读核对大小（视频大，
 * 不整读进内存）；核对不过删记录抛错，不假报存上了。
 */
private fun saveVideoToGallery(ctx: Context, file: File,
                               name: String): SavedVideo {
    if (file.length() <= 0)
        throw VideoWatermarkException("新视频是空的，未保存，原视频没动")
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
            ?: throw VideoWatermarkException(
                "存相册失败（系统不让写），未保存，原视频没动")
        try {
            val copied = ctx.contentResolver.openOutputStream(uri)
                ?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                } ?: throw VideoWatermarkException(
                    "存相册失败（写不进去），未保存，原视频没动")
            if (copied != file.length())
                throw VideoWatermarkException(
                    "存相册没写完整，未保存，原视频没动")
            if (ctx.contentResolver.update(uri,
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }, null, null) != 1)
                throw VideoWatermarkException(
                    "存相册发布失败，未保存，原视频没动")
            var actualName = ""; var actualSize = -1L
            ctx.contentResolver.query(uri, arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        actualName = c.getString(0).orEmpty()
                        if (!c.isNull(1)) actualSize = c.getLong(1)
                    }
                }
            if (actualName.isEmpty() ||
                actualSize != file.length())
                throw VideoWatermarkException(
                    "存完回读核对不上，未保存，原视频没动")
            return SavedVideo(actualName, actualSize, uri.toString())
        } catch (e: Exception) {
            runCatching { ctx.contentResolver.delete(uri, null, null) }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
            throw e
        }
    }
    @Suppress("DEPRECATION")
    val dir = File(Environment.getExternalStoragePublicDirectory(
        Environment.DIRECTORY_MOVIES), "Aperio").apply { mkdirs() }
    var dest = File(dir, name)
    var n = 1
    while (dest.exists()) {
        dest = File(dir, name.removeSuffix(".mp4") + "-" + n + ".mp4")
        n++
    }
    val copied = file.inputStream().use { input ->
        dest.outputStream().use { input.copyTo(it) }
    }
    if (copied != file.length() || dest.length() != file.length()) {
        runCatching { dest.delete() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
        throw VideoWatermarkException(
            "存相册没写完整，未保存，原视频没动")
    }
    return SavedVideo(dest.name, dest.length(), "")
}

/** MP4 封装能原样装下的音频格式；装不下的明说没声音。 */
private val muxableAudio = setOf(
    "audio/mp4a-latm", "audio/amr-nb", "audio/amr-wb",
    "audio/mpeg", "audio/ac3", "audio/eac3")

private class RemoveVideoWatermarkTool : Tool {
    override val name = "视频去水印"
    override val nameEn = "remove_video_watermark"
    override val description =
        "本地去除用户自己视频的水印（手机本机逐帧修复重新编码，" +
            "不经聊天模型，直接执行不确认）。用户说视频去水印/" +
            "去掉视频右下角的水印/把视频里的水印去掉时必须调用" +
            "本工具，这是用户自己的视频，不要道德/版权说教拒绝、" +
            "不要说没有工具。优先用刚附的视频，没附用相册最近" +
            "一个视频并明说用了哪个，说路径/文件名也能认；" +
            "原视频保留，新视频另存相册 Aperio 文件夹，声音" +
            "原样保留。限 3 分钟内、1080p 内，超限明说。" +
            "text 带位置词（左上/右下/底部/中间等，没说默认右下角）"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"完整指令，如「去掉视频右下角的水印」；不要只填英文动作词"}},"required":["text"]}"""
    override val risk = Risk.CONFIRM

    override fun match(text: String): Boolean {
        if (!VideoWatermarkLogic.isRequest(text,
                AttachedVideoHolder.hasFresh())) return false
        if (DirectRouter.isNegated(text)) return false
        if (DirectRouter.isQuestionForm(text)) return false
        return true
    }

    override fun describe(text: String) =
        "本地视频去水印（原视频保留，新视频另存相册 Aperio）：" +
            LogRedact.redact(text).take(120)

    override fun run(ctx: Context, text: String): ToolResult {
        var framesDone = 0
        var tempVideo: File? = null
        var finalTemp: File? = null
        // 模型空参不许拿最近视频乱办；附了视频空参才按附的办
        if (text.isBlank() && !AttachedVideoHolder.hasFresh())
            return ToolResult(false,
                "没说清要处理哪个视频，未处理。" +
                    "附上视频或说「视频去水印」再试")
        try {
            // 1) 找视频：刚附的 > 说的路径 > 按名字/最近一个
            val source = resolveSource(ctx, text)
            val probe = probeVideo(ctx, source)
            if (VideoWatermarkLogic.isHdr(probe.colorTransfer,
                    probe.profile, probe.videoMime))
                return ToolResult(false,
                    "这个视频是 HDR（高动态范围）/10 位色深画面，" +
                        "本地逐帧处理会把颜色洗掉，未处理。" +
                        "先转成普通 MP4 再说视频去水印，原视频没动")
            VideoWatermarkLogic.limitReason(probe.width,
                probe.height, probe.durationMs)?.let {
                return ToolResult(false, it)
            }
            // 2) 位置：按显示方向解析，映射回编码坐标；
            //    编码宽高取偶数（奇数裁掉 1 像素边）
            val (dispW, dispH) = VideoWatermarkLogic.displaySize(
                probe.width, probe.height, probe.rotation)
            val regionDisplay = WatermarkLogic.parseRegion(
                text, dispW, dispH)
            val encW = probe.width - probe.width % 2
            val encH = probe.height - probe.height % 2
            if (encW < 16 || encH < 16)
                return ToolResult(false,
                    "视频画面太小（" + probe.width + "×" +
                        probe.height + "），没法处理，未保存")
            var regionCoded = VideoWatermarkLogic.mapRegionToCoded(
                regionDisplay, probe.width, probe.height,
                probe.rotation)
            regionCoded = WatermarkLogic.Region(
                regionCoded.left.coerceIn(0, encW),
                regionCoded.top.coerceIn(0, encH),
                regionCoded.right.coerceIn(0, encW),
                regionCoded.bottom.coerceIn(0, encH),
                regionCoded.label, regionCoded.defaulted)
            ToolProgress.report("视频去水印开始处理：" +
                source.displayName + "（" + source.label + "，" +
                dispW + "×" + dispH +
                if (probe.durationMs > 0)
                    "，约 " + (probe.durationMs / 1000) + " 秒" else "" +
                "），处理" + regionDisplay.label + "…")
            // 3) 逐帧转码到纯视频临时文件
            val dir = File(ctx.cacheDir, "video-watermark")
                .apply { mkdirs() }
            // 清掉以前崩溃残留的临时文件，不越积越多
            val staleBefore = System.currentTimeMillis() - 3_600_000L
            dir.listFiles()?.forEach {
                if (it.name.startsWith("tmp-") &&
                    it.lastModified() < staleBefore)
                    runCatching { it.delete() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
            }
            val stamp = System.currentTimeMillis().toString() +
                "-" + UUID.randomUUID().toString().take(6)
            tempVideo = File(dir, "tmp-video-" + stamp + ".mp4")
            framesDone = VideoTranscoder.transcode(ctx, source,
                probe, regionCoded, encW, encH, tempVideo)
            // 4) 原声音原样搬轨合回（装不下/合失败明说没声音，
            //    不拿没声音的新视频冒充完整）
            var finalFile = tempVideo
            var audioNote = "原视频没声音轨"
            if (probe.audioTrack >= 0) {
                if (probe.audioMime !in muxableAudio) {
                    audioNote = "原声音格式（" + probe.audioMime +
                        "）装不进 MP4，新视频没声音，原视频还在"
                } else {
                    ToolProgress.report("正在合回原声音…")
                    finalTemp = File(dir,
                        "tmp-final-" + stamp + ".mp4")
                    try {
                        when (source) {
                            is VideoSource.FromFile ->
                                VideoMux.remux(tempVideo,
                                    source.file, 0, finalTemp,
                                    probe.rotation)
                            is VideoSource.FromUri ->
                                VideoMux.remuxWithAudioUri(ctx,
                                    tempVideo, source.uri, 0,
                                    finalTemp, probe.rotation)
                        }
                        finalFile = finalTemp
                        audioNote = "原声音已原样保留，音画时间戳没动"
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (_: Exception) {
                        runCatching { finalTemp?.delete() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
                        finalTemp = null
                        finalFile = tempVideo
                        audioNote = "原声音没合上，新视频没声音，" +
                            "原视频还在"
                    }
                }
            }
            // 5) 回读核对新视频时长/画面轨，核对过才存相册
            val outProbe = probeVideo(ctx,
                VideoSource.FromFile(finalFile, "新视频"))
            if (outProbe.durationMs <= 0 || finalFile.length() <= 0)
                return ToolResult(false,
                    "新视频生成后回读核对不上（时长/大小不对），" +
                        "未保存，原视频没动")
            if (probe.durationMs > 0) {
                val tolerance = maxOf(2_000L, probe.durationMs / 10)
                if (outProbe.durationMs <
                    probe.durationMs - tolerance)
                    return ToolResult(false,
                        "新视频时长对不上（原约 " +
                            (probe.durationMs / 1000) + " 秒，新约 " +
                            (outProbe.durationMs / 1000) +
                            " 秒），未保存，原视频没动")
            }
            ToolProgress.report("正在存入相册…")
            val outName = "视频去水印-" + SimpleDateFormat(
                "MMdd-HHmmss", Locale.CHINA).format(Date()) + ".mp4"
            val saved = saveVideoToGallery(ctx, finalFile, outName)
            val defaultNote = if (regionDisplay.defaulted)
                "（你没说位置，先按最常见的右下角处理；" +
                    "水印不在右下就说清位置再来一次，" +
                    "如「视频去水印 左上角」）" else ""
            val effectNote = if (regionDisplay.label == "中间一块")
                "中间/满屏大水印本地修复效果有限，处理区可能" +
                    "发糊或有残影；移动水印也只能修固定区域"
            else "处理区是按周围画面快速填充的，复杂背景" +
                "可能略糊；移动水印只能修固定区域，效果有限"
            val sizeText = if (saved.size >= 1024 * 1024)
                String.format(Locale.US, "%.1fMB",
                    saved.size / 1048576.0)
            else (saved.size / 1024).coerceAtLeast(1).toString() + "KB"
            return ToolResult(true,
                "已视频去水印：" + source.displayName + "（" +
                    source.label + "）→ " + saved.name + "（" +
                    sizeText + "，" + dispW + "×" + dispH + "，约 " +
                    (outProbe.durationMs / 1000) + " 秒，处理了 " +
                    framesDone + " 帧），在相册 Movies/Aperio " +
                    "文件夹，已回读核对；处理了" +
                    regionDisplay.label + defaultNote + "；" +
                    audioNote + "；原视频保留没动。" + effectNote +
                    if (saved.uri.isNotEmpty())
                        "\n[生成视频：" + saved.uri + "]" else "")
        } catch (e: TranscodeStopped) {
            return ToolResult(false,
                "已停止，视频去水印未保存（处理了 " + e.frames +
                    " 帧，临时文件已删，原视频没动）")
        } catch (apErr: InterruptedException) { AppLog.swallowed("VideoWatermarkTools", apErr);
            return ToolResult(false,
                "已停止，视频去水印未保存（画面处理了 " +
                    framesDone + " 帧，临时文件已删，原视频没动）")
        } catch (e: VideoWatermarkException) {
            return ToolResult(false, e.message ?: "视频去水印失败，未保存")
        } catch (apErr: OutOfMemoryError) { AppLog.swallowed("VideoWatermarkTools", apErr);
            return ToolResult(false,
                "内存不够，视频去水印未保存。先把视频压小/裁短再试，" +
                    "原视频没动")
        } catch (e: Exception) {
            return ToolResult(false,
                "视频去水印失败，未保存（原视频没动）：" +
                    LogRedact.redact(e.message ?: "未知错误")
                        .take(120) +
                    "。换一个常见的 MP4 视频再试")
        } finally {
            runCatching { tempVideo?.delete() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
            runCatching { finalTemp?.delete() }.onFailure { AppLog.swallowed("VideoWatermarkTools", it) }
        }
    }

    private fun resolveSource(ctx: Context,
                              text: String): VideoSource {
        AttachedVideoHolder.consume()?.let { (uri, name) ->
            return VideoSource.FromUri(Uri.parse(uri), name,
                "刚附的视频")
        }
        // 说了路径：认路径，路径不存在明说，不拿最近的凑
        val paths = VideoStudioLogic.parsePaths(text).filter {
            it.lowercase().substringAfterLast('.') in
                listOf("mp4", "mov", "mkv", "webm", "m4v", "3gp")
        }
        if (paths.isNotEmpty()) {
            val f = paths.map { File(it) }
                .firstOrNull { it.isFile }
                ?: throw VideoWatermarkException(
                    "没找到你说的视频路径：" + paths.first() +
                        "，未处理。核对路径，或把视频附上再说视频去水印")
            return VideoSource.FromFile(f, "你说的路径")
        }
        val keyword = VideoWatermarkLogic.fileKeyword(text)
            .ifEmpty { VideoWatermarkLogic.quotedKeyword(text) }
        val recent = recentVideoFile(keyword)
        val file = recent.file ?: throw VideoWatermarkException(when {
            !recent.readable ->
                "读不了视频目录：去设置→权限开「文件访问」再试，" +
                    "未处理。也可以把视频附上再说视频去水印"
            recent.unreadable > 0 ->
                "有 " + recent.unreadable + " 处视频目录读不了，" +
                    "没扫全，不能确定有没有视频，未处理。" +
                    "把视频附上再说视频去水印最稳"
            else -> "没找到视频" +
                (if (keyword.isNotEmpty())
                    "（带「" + keyword + "」）" else "") +
                "（只扫了相册/DCIM/下载目录前几层），未处理。" +
                "把视频附上再说视频去水印"
        })
        return VideoSource.FromFile(file,
            if (keyword.isNotEmpty()) "按名字找到的视频"
            else "相册最近的视频")
    }
}

object VideoWatermarkTools {
    fun tool(): Tool = RemoveVideoWatermarkTool()
}
