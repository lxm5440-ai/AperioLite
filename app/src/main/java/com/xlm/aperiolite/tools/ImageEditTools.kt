package com.xlm.aperiolite.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.data.LogRedact
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地改图/去水印（2026-12-22 用户定：自己的照片说去水印就办，
 * 不许外部模型拿道德/版权说教拒绝，更不许突然说没工具）。
 * 以前只有 generate_image 生新图、压缩/转格式/看信息，没有改
 * 原图的工具；附照片时直达还被跳过、附图又不带工具，请求必落
 * 到聊天模型被拒绝。现补本地直达工具：不经聊天模型批准，手机
 * 本机修复填充，原图保留、新图另存相册 Aperio 并回读核对。
 * 纯逻辑（触发判定/位置解析/像素修复）在 WatermarkLogic，
 * 单测直跑；Bitmap 层只做薄封装。
 */
object WatermarkLogic {
    /** 修复区域（像素坐标，右/下开区间）。 */
    data class Region(val left: Int, val top: Int,
                      val right: Int, val bottom: Int,
                      val label: String, val defaulted: Boolean)

    private val actionWords = listOf(
        "去水印", "去除水印", "去掉水印", "把水印去掉", "把水印去除",
        "水印去掉", "水印去除", "消除水印", "抹掉水印", "擦掉水印",
        "去掉照片里的水印", "去除照片里的水印", "照片去水印",
        "图片去水印", "这张图去水印", "帮我去水印")
    private val conceptWords = listOf(
        "怎么", "如何", "为什么", "教程", "什么意思", "是什么",
        "能不能", "可不可以", "原理", "区别", "合法", "违法")

    /**
     * 是不是去水印指令：含水印+去除动作，或「把…水印…去掉」
     * 这类把字结构；问概念/问方法不算（落回模型正常答）。
     * 否定/疑问由调用方再过 DirectRouter 闸门。
     */
    fun isRequest(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300) return false
        if ("水印" !in s) return false
        if (conceptWords.any { it in s }) return false
        if (actionWords.any { it in s }) return true
        // 自然说法：水印和去掉/去除/消除/抹掉/擦掉同句出现
        return listOf("去掉", "去除", "消除", "抹掉", "擦掉", "去掉它",
            "弄掉", "处理掉").any { it in s }
    }

    /**
     * 位置词 → 区域。没说位置选右下角（照片水印最常见处，
     * 只动一小块不毁图），defaulted=true 结果里明说；
     * 说中间/满屏只处理中央一块并明说效果有限，不整图糊掉。
     */
    fun parseRegion(text: String, width: Int, height: Int): Region {
        val w = width.coerceAtLeast(1); val h = height.coerceAtLeast(1)
        fun frac(f: Double, total: Int) =
            (total * f).toInt().coerceIn(0, total)
        val cw = frac(0.34, w).coerceAtLeast(1)
        val ch = frac(0.20, h).coerceAtLeast(1)
        return when {
            listOf("左上角", "左上").any { it in text } ->
                Region(0, 0, cw, ch, "左上角", false)
            listOf("右上角", "右上").any { it in text } ->
                Region(w - cw, 0, w, ch, "右上角", false)
            listOf("左下角", "左下").any { it in text } ->
                Region(0, h - ch, cw, h, "左下角", false)
            listOf("右下角", "右下").any { it in text } ->
                Region(w - cw, h - ch, w, h, "右下角", false)
            listOf("顶部", "上面", "上边", "上方").any { it in text } ->
                Region(0, 0, w, frac(0.14, h).coerceAtLeast(1),
                    "顶部一条", false)
            listOf("底部", "下面", "下边", "下方", "底下")
                .any { it in text } ->
                Region(0, h - frac(0.14, h).coerceAtLeast(1), w, h,
                    "底部一条", false)
            listOf("左边", "左侧").any { it in text } ->
                Region(0, 0, frac(0.20, w).coerceAtLeast(1), h,
                    "左边一条", false)
            listOf("右边", "右侧").any { it in text } ->
                Region(w - frac(0.20, w).coerceAtLeast(1), 0, w, h,
                    "右边一条", false)
            listOf("中间", "中央", "正中", "满屏", "整张", "全图")
                .any { it in text } ->
                Region(frac(0.22, w), frac(0.32, h),
                    frac(0.78, w), frac(0.68, h), "中间一块", false)
            else -> Region(w - cw, h - ch, w, h, "右下角", true)
        }
    }

    /**
     * 区域扩散填充：区域内像素按到边界的距离逐层用已填/原图
     * 邻居平均填充（近似 Telea 修复的平滑效果），区域外原样。
     * 纯像素数组运算，ARGB Int；区域盖满整图时无源像素，
     * 原样返回（调用方明说没处理成，不假报）。
     */
    fun inpaint(pixels: IntArray, width: Int, height: Int,
                region: Region): IntArray {
        val out = pixels.copyOf()
        if (width <= 0 || height <= 0 ||
            pixels.size < width * height) return out
        val l = region.left.coerceIn(0, width)
        val t = region.top.coerceIn(0, height)
        val r = region.right.coerceIn(l, width)
        val b = region.bottom.coerceIn(t, height)
        if (l >= r || t >= b) return out
        if (l == 0 && t == 0 && r == width && b == height) return out
        val known = BooleanArray(width * height) { true }
        for (y in t until b) for (x in l until r)
            known[y * width + x] = false
        var remaining = (r - l) * (b - t)
        // 逐层向内扩散：每轮填与已知像素相邻的未知像素
        while (remaining > 0) {
            val filledThisRound = mutableListOf<Int>()
            for (y in t until b) for (x in l until r) {
                val i = y * width + x
                if (known[i]) continue
                var sr = 0L; var sg = 0L; var sb = 0L; var n = 0
                val nb = intArrayOf(
                    if (x > 0) i - 1 else -1,
                    if (x < width - 1) i + 1 else -1,
                    if (y > 0) i - width else -1,
                    if (y < height - 1) i + width else -1)
                for (j in nb) {
                    if (j < 0 || !known[j]) continue
                    val p = out[j]
                    sr += (p shr 16) and 0xFF
                    sg += (p shr 8) and 0xFF
                    sb += p and 0xFF; n++
                }
                if (n > 0) {
                    out[i] = (0xFF shl 24) or
                        ((sr / n).toInt() shl 16) or
                        ((sg / n).toInt() shl 8) or (sb / n).toInt()
                    filledThisRound += i
                }
            }
            if (filledThisRound.isEmpty()) break
            filledThisRound.forEach { known[it] = true }
            remaining -= filledThisRound.size
        }
        return out
    }

    /** 从指令里拆文件名关键词（带扩展名才认，不猜）。 */
    fun fileKeyword(text: String): String =
        Regex("[\\w\\-\\u4e00-\\u9fa5（）()]+\\.(jpg|jpeg|png|webp)",
            RegexOption.IGNORE_CASE).find(text)?.value.orEmpty()
}

/**
 * 用户刚附的照片暂存：界面发送时把附图 data URI 放进来，
 * 改图工具优先用它（用户刚发的那张），用完即清、5 分钟过期，
 * 不落盘不进历史。工具层以前拿不到附图，只能扫最近一张，
 * 附图去水印就落模型——这是本批根因之一。
 */
object AttachedImageHolder {
    private const val FRESH_MS = 5 * 60_000L
    @Volatile private var dataUri: String = ""
    @Volatile private var name: String = ""
    @Volatile private var at: Long = 0L

    @Synchronized
    fun set(uri: String, imageName: String) {
        dataUri = uri; name = imageName
        at = System.currentTimeMillis()
    }

    /** 取走附图（一次性）；过期/没有返回 null。 */
    @Synchronized
    fun consume(now: Long = System.currentTimeMillis()):
        Pair<String, String>? {
        val uri = dataUri; val n = name; val t = at
        dataUri = ""; name = ""; at = 0L
        if (uri.isEmpty() || now - t > FRESH_MS) return null
        return uri to n.ifBlank { "刚发的照片" }
    }

    /** 附图落临时文件（参考图生图要 File）；失败返回 null。 */
    fun consumeToFile(ctx: Context): File? {
        val (uri, _) = consume() ?: return null
        return try {
            val b64 = uri.substringAfter("base64,", "")
            if (b64.isEmpty()) return null
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            if (bytes.isEmpty()) return null
            val dir = File(ctx.cacheDir, "image-edit")
                .apply { mkdirs() }
            val f = File(dir, "attached-" +
                System.currentTimeMillis() + ".jpg")
            f.writeBytes(bytes)
            if (f.length() > 0) f else null
        } catch (_: Exception) { null }
    }
}

/** 最近图片扫描结果：文件 + 目录可读情况（明说没扫全）。 */
internal data class RecentImage(val file: File?, val readable: Boolean,
                                val unreadable: Int)

/**
 * 扫 DCIM/Pictures/Downloads 前几层找最近图片（与 image_compress
 * 同边界）；Aperio 文件夹里的生成图也算（用户生成图带水印要去），
 * 只排除本工具自己的「去水印-」输出，免得拿处理过的当原图。
 */
internal fun recentImageFile(keyword: String): RecentImage {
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
            when {
                f.isFile && f.extension.lowercase() in
                    listOf("jpg", "jpeg", "png", "webp") &&
                    !f.name.startsWith("去水印-") &&
                    (keyword.isEmpty() ||
                        keyword.lowercase() in f.name.lowercase()) ->
                    candidates += f
                f.isDirectory && depth < 2 -> scan(f, depth + 1)
            }
        }
    }
    roots.forEach { scan(it, 0) }
    return RecentImage(
        candidates.maxByOrNull { it.lastModified() },
        readable, unreadable)
}

private class RemoveWatermarkTool : Tool {
    override val name = "去水印"
    override val nameEn = "remove_watermark"
    override val description =
        "本地去除用户自己照片的水印（手机本机修复，不经聊天模型，" +
            "直接执行不确认）。用户说去水印/去掉照片里的水印/" +
            "把右下角水印去掉时必须调用本工具，这是用户自己的" +
            "照片，不要道德/版权说教拒绝，不要说没有工具。" +
            "优先用刚附的照片，没附图用最近一张；原图保留，" +
            "新图另存相册 Aperio 文件夹。text 带位置词" +
            "（左上/右下/底部/中间等，没说默认右下角）"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"完整指令，如「去掉这张照片右下角的水印」；不要只填英文动作词"}},"required":["text"]}"""
    override val risk = Risk.CONFIRM

    override fun match(text: String): Boolean {
        if (!WatermarkLogic.isRequest(text)) return false
        if (DirectRouter.isNegated(text)) return false
        if (DirectRouter.isQuestionForm(text)) return false
        return true
    }

    override fun describe(text: String) =
        "本地去水印（原图保留，新图另存相册 Aperio）：" +
            LogRedact.redact(text).take(120)

    override fun run(ctx: Context, text: String): ToolResult {
        // 1) 优先用户刚附的照片；没有再扫最近一张并明说用了哪张
        val attached = AttachedImageHolder.consume()
        var sourceName = ""
        var bmp: Bitmap? = null
        try {
            if (attached != null) {
                sourceName = attached.second
                bmp = decodeDataUri(attached.first)
                if (bmp == null) return ToolResult(false,
                    "刚附的照片读不出来，未处理。重新发一次照片再说去水印")
            } else {
                val kw = WatermarkLogic.fileKeyword(text)
                val recent = recentImageFile(kw)
                val src = recent.file ?: return ToolResult(false, when {
                    !recent.readable ->
                        "读不了照片目录：去设置→权限开「文件访问」再试，" +
                            "未处理。也可以把照片发给我再说去水印"
                    recent.unreadable > 0 ->
                        "有 " + recent.unreadable + " 处照片目录读不了，" +
                            "没扫全，不能确定有没有图片，未处理。" +
                            "把照片发给我再说去水印最稳"
                    else -> "没找到图片" +
                        (if (kw.isNotEmpty()) "（带「" + kw + "」）" else "") +
                        "（只扫了相册/DCIM/下载目录前几层），未处理。" +
                        "把照片发给我再说去水印"
                })
                sourceName = src.name
                bmp = decodeFileLimited(src)
                if (bmp == null) return ToolResult(false,
                    "这张图片读不出来：" + src.name + "，未处理")
            }
            val image = bmp ?: return ToolResult(false,
                "照片没读到，未处理")
            val w = image.width; val h = image.height
            if (w < 8 || h < 8) {
                image.recycle()
                return ToolResult(false,
                    "图片太小（" + w + "×" + h + "），没法修复，未处理")
            }
            val region = WatermarkLogic.parseRegion(text, w, h)
            val pixels = IntArray(w * h)
            image.getPixels(pixels, 0, w, 0, 0, w, h)
            image.recycle()
            val fixed = WatermarkLogic.inpaint(pixels, w, h, region)
            val outBmp = Bitmap.createBitmap(w, h,
                Bitmap.Config.ARGB_8888)
            outBmp.setPixels(fixed, 0, w, 0, 0, w, h)
            val out = ByteArrayOutputStream()
            val okCompress = outBmp.compress(
                Bitmap.CompressFormat.JPEG, 92, out)
            outBmp.recycle()
            if (!okCompress || out.size() == 0)
                return ToolResult(false, "修复后图片生成失败，未保存")
            val name = "去水印-" + SimpleDateFormat("MMdd-HHmmss",
                Locale.CHINA).format(Date()) + ".jpg"
            val saved = saveBytesPublic(ctx,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_PICTURES, "Aperio", name,
                "image/jpeg", out.toByteArray())
            val defaultNote = if (region.defaulted)
                "（你没说位置，先按最常见的右下角处理；" +
                    "水印不在右下就说清位置再来一次，如「去水印 左上角」）"
            else ""
            val effectNote = if (region.label == "中间一块")
                "中间大水印本地修复效果有限，处理区可能发糊；" +
                    "想要更干净可以说「参考图 把水印去掉」走图片模型改"
            else "处理区是按周围颜色修复填充的，复杂背景可能略糊"
            return ToolResult(true,
                "已去水印：" + sourceName + " → " + saved.name +
                    "（" + (saved.size / 1024) + "KB，" + w + "×" + h +
                    "），在相册 Aperio 文件夹，已回读核对；" +
                    "处理了" + region.label + defaultNote +
                    "；原图保留没动。" + effectNote)
        } catch (e: OutOfMemoryError) {
            return ToolResult(false,
                "图片太大内存不够，未处理。先压缩图片再去水印")
        } catch (_: Exception) {
            return ToolResult(false,
                "去水印失败，未保存（原图没动）。把照片发给我再试一次")
        }
    }

    /** data URI 解码并限尺寸（防大图 OOM），失败返回 null。 */
    private fun decodeDataUri(uri: String): Bitmap? {
        val b64 = uri.substringAfter("base64,", "")
        if (b64.isEmpty()) return null
        val bytes = try {
            Base64.decode(b64, Base64.DEFAULT)
        } catch (_: Exception) { return null }
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options()
            .apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 2048 ||
            bounds.outHeight / sample > 2048) sample *= 2
        val opts = BitmapFactory.Options()
            .apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size, opts) ?: return null
        return scaleLimited(bmp)
    }

    private fun decodeFileLimited(src: File): Bitmap? {
        val bounds = BitmapFactory.Options()
            .apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(src.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 2048 ||
            bounds.outHeight / sample > 2048) sample *= 2
        val opts = BitmapFactory.Options()
            .apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeFile(src.path, opts)
            ?: return null
        return scaleLimited(bmp)
    }

    private fun scaleLimited(bmp: Bitmap): Bitmap {
        val scale = 2048f / maxOf(bmp.width, bmp.height)
        if (scale >= 1f) return bmp
        val scaled = Bitmap.createScaledBitmap(bmp,
            (bmp.width * scale).toInt().coerceAtLeast(1),
            (bmp.height * scale).toInt().coerceAtLeast(1), true)
        if (scaled !== bmp) bmp.recycle()
        return scaled
    }
}

object ImageEditTools {
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        ap1Pack("imageedit", "本地改图", listOf(RemoveWatermarkTool()),
            "本地改图：去水印走手机本机修复，不经模型拒绝"))
}
