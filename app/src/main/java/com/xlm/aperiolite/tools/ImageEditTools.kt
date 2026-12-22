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

    /** 从指令里拆文件名关键词（带扩展名才认，不猜；
     *  「去掉海边.jpg」把指令词剥掉，只留文件名）。 */
    fun fileKeyword(text: String): String {
        var name = Regex(
            "[\\w\\-\\u4e00-\\u9fa5（）()]+\\.(jpg|jpeg|png|webp)",
            RegexOption.IGNORE_CASE).find(text)?.value.orEmpty()
        var changed = true
        while (changed) {
            changed = false
            for (p in listOf("帮我把", "帮我", "请把", "去掉",
                    "去除", "把", "这张", "这个", "那个", "照片",
                    "图片", "处理", "的", "里")) {
                if (name.startsWith(p) &&
                    name.length > p.length + 4) {
                    name = name.removePrefix(p); changed = true
                }
            }
        }
        return name
    }

    /**
     * 图片去水印指令：明说视频/刚附视频的归视频工具，
     * 图片工具不抢；无「视频」且附图时照常走图片工具。
     */
    fun isImageRequest(text: String,
                       hasAttachedVideo: Boolean = false): Boolean =
        isRequest(text) &&
            !VideoWatermarkLogic.isRequest(text, hasAttachedVideo)
}

/**
 * 本地裁剪/去界面/去贴纸（2026-12-22 真机验收失败补：用户附
 * 抖音截图说「去除多余的部分，还有贴纸」，只认去水印的直达
 * 没接住、本地又没裁剪工具，落回模型回「没有图片处理通道」
 * 长篇。现补自然说法触发+截图去界面预设裁剪+中间贴纸修复
 * 组合一次办完，纯逻辑可单测）。
 */
object ImageEditLogic {
    /** 裁剪保留区（像素，右/下开区间）+ 每边说明。 */
    data class CropPlan(val left: Int, val top: Int,
                        val right: Int, val bottom: Int,
                        val parts: List<String>,
                        val preset: Boolean)
    /** 组合计划：先裁剪（可空），再修贴纸/水印区（可空）。 */
    data class Plan(val crop: CropPlan?, val sticker: Boolean,
                    val watermark: Boolean)

    private val conceptWords = listOf(
        "怎么", "如何", "为什么", "教程", "什么意思", "是什么",
        "原理", "区别", "合法", "违法")
    private val removeVerbs = listOf(
        "去除", "去掉", "删掉", "删除", "清理", "抹掉", "擦掉",
        "弄掉", "处理掉", "拿掉", "去掉它")
    private val imageContext = listOf(
        "照片", "图片", "截图", "画面", "这张图", "图里", "图中")

    private fun concept(text: String) =
        conceptWords.any { it in text }

    /**
     * 去多余/贴纸/界面类指令。贴纸、抖音界面、只留画面这类
     * 本身就是改图说法；多余的部分/界面/边框/状态栏/导航栏
     * 要有附图或图片上下文才认，免得抢文字/文件编辑。
     */
    fun isCleanupRequest(text: String,
                         hasAttached: Boolean = false): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300 || concept(s)) return false
        if (listOf("文字", "文本", "段落", "文件", "代码")
                .any { it in s } &&
            !imageContext.any { it in s }) return false
        val remove = removeVerbs.any { it in s }
        if (remove && "贴纸" in s) return true
        if (remove && listOf("抖音界面", "截图边框", "截图界面",
                "视频界面").any { it in s }) return true
        if (listOf("只留中间", "只留画面", "只留视频",
                "只保留中间", "只保留画面", "只留这一块",
                "只要中间", "只要画面").any { it in s }) return true
        val ctx = hasAttached || imageContext.any { it in s }
        if (!ctx) return false
        if (remove && listOf("多余的部分", "多余部分", "多余的",
                "界面", "边框", "状态栏", "导航栏", "黑边",
                "白边", "操作栏", "按钮栏").any { it in s })
            return true
        return false
    }

    /** 裁剪类指令：裁剪/裁掉/切掉 + 图片或边/比例说法。 */
    fun isCropRequest(text: String,
                      hasAttached: Boolean = false): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300 || concept(s)) return false
        if (listOf("裁判", "裁员", "裁决", "裁缝").any { it in s })
            return false
        if (listOf("裁剪", "裁掉", "裁一下", "裁一裁", "切掉",
                "截掉", "裁").none { it in s }) return false
        if (listOf("视频", "音频", "录音", "文件").any { it in s } &&
            !imageContext.any { it in s }) return false
        return hasAttached || imageContext.any { it in s } ||
            listOf("上边", "下边", "左边", "右边", "顶部", "底部",
                "四边", "四周", "%", "％", "像素", "中间",
                "正方形", "方图").any { it in s } ||
            s.startsWith("裁剪") || s.startsWith("裁掉")
    }

    fun isRequest(text: String, hasAttached: Boolean = false) =
        isCleanupRequest(text, hasAttached) ||
            isCropRequest(text, hasAttached)

    /**
     * 截图去界面预设：裁顶部状态栏+导航约 10%、底部文案+
     * 导航约 16%、右侧操作栏约 13%，只留中间视频画面。
     * 比例保守，结果里逐边明说，不冒充精准识别界面元素。
     */
    fun screenshotPreset(width: Int, height: Int): CropPlan {
        val w = width.coerceAtLeast(1); val h = height.coerceAtLeast(1)
        val top = (h * 0.10).toInt()
        val bottom = (h * 0.16).toInt()
        val right = (w * 0.13).toInt()
        return CropPlan(0, top, w - right, h - bottom,
            listOf("上边约10%（状态栏和顶部导航）",
                "下边约16%（底部文案和导航）",
                "右边约13%（右侧操作栏）"), true)
    }

    /**
     * 解析裁剪说法：每边百分比/像素（「裁掉上面20%」
     * 「底部裁200像素」「四边裁5%」），没给数用默认
     * （单边10%、四边5%）；去界面/只留画面走截图预设；
     * 说正方形/方图居中裁方。解析不出返回 null 不乱裁。
     */
    fun parseCrop(text: String, width: Int, height: Int): CropPlan? {
        val w = width.coerceAtLeast(1); val h = height.coerceAtLeast(1)
        val s = text
        val presetWords = listOf("多余", "界面", "边框", "状态栏",
            "导航栏", "只留中间", "只留画面", "只留视频",
            "只保留中间", "只保留画面", "只要中间", "只要画面",
            "操作栏", "黑边", "白边")
        val explicitCrop = listOf("裁剪", "裁掉", "裁一下",
            "切掉", "截掉").any { it in s }
        if (!explicitCrop && presetWords.any { it in s })
            return screenshotPreset(w, h)
        if (listOf("正方形", "方图", "1:1", "1：1")
                .any { it in s }) {
            val side = minOf(w, h)
            val l = (w - side) / 2; val t = (h - side) / 2
            return CropPlan(l, t, l + side, t + side,
                listOf("居中裁成正方形"), false)
        }
        // 每边数值：数字+%或像素，归到最近的边词；无边词的
        // 数值归四边
        data class Amount(val value: Int, val percent: Boolean)
        val amounts = mutableMapOf<String, Amount>()
        val numRe = Regex("(\\d{1,4})\\s*(%|％|像素|px)")
        val sideWords = listOf(
            "top" to listOf("上边", "上面", "顶部", "上方", "上"),
            "bottom" to listOf("下边", "下面", "底部", "下方", "下"),
            "left" to listOf("左边", "左侧", "左"),
            "right" to listOf("右边", "右侧", "右"),
            "all" to listOf("四边", "四周", "每边", "周围"))
        for (m in numRe.findAll(s)) {
            val v = m.groupValues[1].toIntOrNull() ?: continue
            val pct = m.groupValues[2] in listOf("%", "％")
            if (pct && v !in 1..90) continue
            if (!pct && v !in 1..10000) continue
            val before = s.substring(
                maxOf(0, m.range.first - 8), m.range.first)
            val after = s.substring(m.range.last + 1,
                minOf(s.length, m.range.last + 9))
            var side = "all"
            var bestDist = Int.MAX_VALUE
            for ((name, words) in sideWords) for (word in words) {
                val bi = before.lastIndexOf(word)
                if (bi >= 0) {
                    val d = before.length - bi - word.length
                    if (d < bestDist) { bestDist = d; side = name }
                }
                val ai = after.indexOf(word)
                if (ai >= 0 && ai < bestDist) {
                    bestDist = ai; side = name
                }
            }
            amounts[side] = Amount(v, pct)
        }
        val mentioned = mutableSetOf<String>()
        for ((name, words) in sideWords)
            if (words.any { it in s }) mentioned += name
        if (amounts.isEmpty() && mentioned.isEmpty()) {
            // 只说裁剪没说裁哪：不乱裁，调用方明说
            return if (presetWords.any { it in s })
                screenshotPreset(w, h) else null
        }
        fun px(side: String, total: Int): Int {
            val a = amounts[side] ?: amounts["all"]
            ?: return if ("all" in mentioned ||
                side in mentioned)
                (total * if ("all" in mentioned &&
                    side !in mentioned) 0.05 else 0.10).toInt()
            else 0
            return if (a.percent) (total * a.value / 100.0).toInt()
            else a.value
        }
        fun note(side: String, label: String, total: Int): String? {
            val v = px(side, total)
            if (v <= 0) return null
            val a = amounts[side] ?: amounts["all"]
            return if (a != null && a.percent)
                label + a.value + "%（约" + v + "像素）"
            else if (a != null) label + v + "像素"
            else label + "约" +
                (if ("all" in mentioned && side !in mentioned)
                    "5%" else "10%") + "（约" + v + "像素）"
        }
        var l = px("left", w); var r = w - px("right", w)
        var t = px("top", h); var b = h - px("bottom", h)
        // 保底至少留中间一小块，不裁没
        if (r - l < w / 10) { l = minOf(l, w * 2 / 5); r = w - minOf(w - r, w * 2 / 5) }
        if (b - t < h / 10) { t = minOf(t, h * 2 / 5); b = h - minOf(h - b, h * 2 / 5) }
        val parts = listOfNotNull(
            note("top", "上边", h), note("bottom", "下边", h),
            note("left", "左边", w), note("right", "右边", w))
        if (parts.isEmpty()) return null
        return CropPlan(l.coerceIn(0, w), t.coerceIn(0, h),
            r.coerceIn(0, w), b.coerceIn(0, h), parts, false)
    }

    /** 组合解析：「去除多余的部分，还有贴纸」=裁界面+修贴纸。 */
    fun parsePlan(text: String, width: Int, height: Int): Plan {
        val sticker = "贴纸" in text &&
            removeVerbs.any { it in text }
        val watermark = WatermarkLogic.isRequest(text)
        val crop = if (isCleanupRequest(text, true) ||
            isCropRequest(text, true))
            parseCrop(text, width, height) else null
        return Plan(crop, sticker, watermark)
    }

    /** 中间贴纸修复区（裁剪后坐标）：中央一块，不整图糊。 */
    fun stickerRegion(width: Int, height: Int) =
        WatermarkLogic.Region(
            (width * 0.30).toInt(), (height * 0.36).toInt(),
            (width * 0.70).toInt(), (height * 0.64).toInt(),
            "中间贴纸区", false)
}

/**
 * 旋转/翻转、滤镜/美颜、加文字/水印（2026-12-22 用户批准
 * 同批补齐，视频去水印单独一批不做）。纯逻辑可单测，
 * Bitmap/Canvas 层薄封装；本地调色+轻度柔化明说哪种，
 * 不假装专业修图。
 */
object ImageFxLogic {
    private val conceptWords = listOf(
        "怎么", "如何", "为什么", "教程", "什么意思", "是什么",
        "原理", "区别", "合法", "违法")
    private fun concept(s: String) = conceptWords.any { it in s }
    private fun imageCtx(s: String, attached: Boolean) = attached ||
        listOf("照片", "图片", "截图", "画面", "这张图", "图里")
            .any { it in s }

    /* ---------- 旋转/翻转 ---------- */
    enum class Transform { ROTATE_90_CW, ROTATE_90_CCW, ROTATE_180,
        FLIP_HORIZONTAL, FLIP_VERTICAL }
    data class TransformPlan(val kind: Transform, val label: String,
                             val defaulted: Boolean)

    fun isRotateRequest(text: String,
                        hasAttached: Boolean = false): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300 || concept(s)) return false
        if (listOf("屏幕旋转", "旋转屏幕", "息屏", "自动旋转")
                .any { it in s }) return false
        if (listOf("左右翻转", "上下翻转", "水平翻转", "垂直翻转",
                "镜像翻转", "上下颠倒", "倒过来", "转正",
                "向右转", "向左转", "顺时针", "逆时针", "旋转",
                "翻转").any { it in s })
            return imageCtx(s, hasAttached) ||
                listOf("翻转", "转正", "颠倒", "向右转", "向左转",
                    "顺时针", "逆时针", "度").any { it in s }
        return false
    }

    fun parseTransform(text: String): TransformPlan {
        val s = text
        val deg = Regex("(\\d{2,3})\\s*度").find(s)
            ?.groupValues?.get(1)?.toIntOrNull()
        return when {
            listOf("左右翻转", "水平翻转", "镜像").any { it in s } ->
                TransformPlan(Transform.FLIP_HORIZONTAL,
                    "左右翻转", false)
            listOf("上下翻转", "垂直翻转").any { it in s } ->
                TransformPlan(Transform.FLIP_VERTICAL,
                    "上下翻转", false)
            listOf("上下颠倒", "倒过来", "颠倒").any { it in s } ||
                deg == 180 ->
                TransformPlan(Transform.ROTATE_180,
                    "旋转180度", false)
            listOf("向左转", "逆时针", "左转").any { it in s } ->
                TransformPlan(Transform.ROTATE_90_CCW,
                    "向左转90度", false)
            listOf("向右转", "顺时针", "右转", "转正")
                .any { it in s } || deg == 90 ->
                TransformPlan(Transform.ROTATE_90_CW,
                    "向右转90度", false)
            deg == 270 ->
                TransformPlan(Transform.ROTATE_90_CCW,
                    "向左转90度", false)
            else -> TransformPlan(Transform.ROTATE_90_CW,
                "向右转90度", true)
        }
    }

    /** 像素变换，返回新像素+新宽高。 */
    fun transform(pixels: IntArray, width: Int, height: Int,
                  kind: Transform): Triple<IntArray, Int, Int> {
        val w = width; val h = height
        fun at(x: Int, y: Int) = pixels[y * w + x]
        return when (kind) {
            Transform.FLIP_HORIZONTAL -> {
                val out = IntArray(w * h)
                for (y in 0 until h) for (x in 0 until w)
                    out[y * w + x] = at(w - 1 - x, y)
                Triple(out, w, h)
            }
            Transform.FLIP_VERTICAL -> {
                val out = IntArray(w * h)
                for (y in 0 until h) for (x in 0 until w)
                    out[y * w + x] = at(x, h - 1 - y)
                Triple(out, w, h)
            }
            Transform.ROTATE_180 -> {
                val out = IntArray(w * h)
                for (y in 0 until h) for (x in 0 until w)
                    out[y * w + x] = at(w - 1 - x, h - 1 - y)
                Triple(out, w, h)
            }
            Transform.ROTATE_90_CW -> {
                val out = IntArray(w * h)
                for (y in 0 until w) for (x in 0 until h)
                    out[y * h + x] = at(y, h - 1 - x)
                Triple(out, h, w)
            }
            Transform.ROTATE_90_CCW -> {
                val out = IntArray(w * h)
                for (y in 0 until w) for (x in 0 until h)
                    out[y * h + x] = at(w - 1 - y, x)
                Triple(out, h, w)
            }
        }
    }

    /* ---------- 滤镜/美颜 ---------- */
    enum class FilterKind { WARM, COOL, GRAY, BRIGHTEN, DARKEN,
        VIVID, BEAUTY, SOFT }
    data class FilterPlan(val kind: FilterKind, val label: String,
                          val strength: Double,
                          val strengthLabel: String)

    fun isFilterRequest(text: String,
                        hasAttached: Boolean = false): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300 || concept(s)) return false
        if (s.startsWith("打开") || s.startsWith("开启")) return false
        if (listOf("滤镜", "磨皮", "美颜", "暖色", "冷色",
                "调亮", "调暗", "提亮", "变亮", "变暗", "鲜艳")
                .any { it in s }) return true
        if ("黑白" in s && (imageCtx(s, hasAttached) ||
                listOf("加", "变", "调", "弄成").any { it in s }))
            return true
        return false
    }

    fun parseFilter(text: String): FilterPlan {
        val s = text
        val (strength, sLabel) = when {
            listOf("重一点", "强一点", "明显", "重度", "狠一点")
                .any { it in s } -> 1.6 to "重"
            listOf("轻一点", "淡一点", "轻度", "微微", "一点点")
                .any { it in s } -> 0.6 to "轻"
            else -> 1.0 to "中"
        }
        val (kind, label) = when {
            listOf("磨皮", "美颜").any { it in s } ->
                FilterKind.BEAUTY to "磨皮美颜（轻度柔化+提亮）"
            "黑白" in s -> FilterKind.GRAY to "黑白"
            listOf("暖色", "暖一点", "变暖").any { it in s } ->
                FilterKind.WARM to "暖色"
            listOf("冷色", "冷一点", "变冷").any { it in s } ->
                FilterKind.COOL to "冷色"
            listOf("调暗", "变暗", "暗一点").any { it in s } ->
                FilterKind.DARKEN to "调暗"
            listOf("鲜艳", "饱和", "色彩浓").any { it in s } ->
                FilterKind.VIVID to "鲜艳"
            listOf("柔和", "柔光", "梦幻").any { it in s } ->
                FilterKind.SOFT to "柔光"
            listOf("滤镜").any { it in s } &&
                listOf("调亮", "提亮", "变亮", "亮一点")
                    .none { it in s } ->
                FilterKind.WARM to "暖色滤镜（没说哪种，先按暖色）"
            else -> FilterKind.BRIGHTEN to "调亮"
        }
        return FilterPlan(kind, label, strength, sLabel)
    }

    private fun clamp(v: Double) = v.toInt().coerceIn(0, 255)

    /** 逐像素调色；美颜/柔光先 3x3 柔化再提亮。 */
    fun applyFilter(pixels: IntArray, width: Int, height: Int,
                    plan: FilterPlan): IntArray {
        val src = if (plan.kind == FilterKind.BEAUTY ||
            plan.kind == FilterKind.SOFT)
            boxBlur(pixels, width, height) else pixels
        val k = plan.strength
        val out = IntArray(pixels.size)
        for (i in pixels.indices) {
            val p = src[i]
            var r = (p shr 16) and 0xFF
            var g = (p shr 8) and 0xFF
            var b = p and 0xFF
            when (plan.kind) {
                FilterKind.WARM -> {
                    r = clamp(r + 18 * k); b = clamp(b - 18 * k)
                }
                FilterKind.COOL -> {
                    b = clamp(b + 18 * k); r = clamp(r - 14 * k)
                }
                FilterKind.GRAY -> {
                    val y = clamp(0.299 * r + 0.587 * g + 0.114 * b)
                    r = y; g = y; b = y
                }
                FilterKind.BRIGHTEN -> {
                    r = clamp(r + 24 * k); g = clamp(g + 24 * k)
                    b = clamp(b + 24 * k)
                }
                FilterKind.DARKEN -> {
                    r = clamp(r - 24 * k); g = clamp(g - 24 * k)
                    b = clamp(b - 24 * k)
                }
                FilterKind.VIVID -> {
                    val avg = (r + g + b) / 3.0
                    val f = 1 + 0.35 * k
                    r = clamp(avg + (r - avg) * f)
                    g = clamp(avg + (g - avg) * f)
                    b = clamp(avg + (b - avg) * f)
                }
                FilterKind.BEAUTY -> {
                    // 柔化后提亮+轻降饱和，本地轻度不假装专业
                    val avg = (r + g + b) / 3.0
                    r = clamp(avg + (r - avg) * 0.92 + 14 * k)
                    g = clamp(avg + (g - avg) * 0.92 + 14 * k)
                    b = clamp(avg + (b - avg) * 0.92 + 14 * k)
                }
                FilterKind.SOFT -> {
                    r = clamp(r + 10 * k); g = clamp(g + 10 * k)
                    b = clamp(b + 10 * k)
                }
            }
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    private fun boxBlur(pixels: IntArray, w: Int, h: Int): IntArray {
        if (w < 3 || h < 3) return pixels.copyOf()
        val out = pixels.copyOf()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            var sr = 0; var sg = 0; var sb = 0
            for (dy in -1..1) for (dx in -1..1) {
                val p = pixels[(y + dy) * w + x + dx]
                sr += (p shr 16) and 0xFF
                sg += (p shr 8) and 0xFF
                sb += p and 0xFF
            }
            // 与原图各半混合，保留细节不糊成一片
            val o = pixels[y * w + x]
            val r = (((o shr 16) and 0xFF) + sr / 9) / 2
            val g = (((o shr 8) and 0xFF) + sg / 9) / 2
            val b = ((o and 0xFF) + sb / 9) / 2
            out[y * w + x] = (0xFF shl 24) or
                (r shl 16) or (g shl 8) or b
        }
        return out
    }

    /* ---------- 加文字/水印 ---------- */
    data class TextPlan(val content: String, val position: String,
                        val defaulted: Boolean, val alpha: Int,
                        val sizeScale: Double, val watermark: Boolean)

    fun isTextRequest(text: String,
                      hasAttached: Boolean = false): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300 || concept(s)) return false
        // 去水印归 remove_watermark，不抢；给视频加文字本地
        // 没这工具，不拿最近图片冒充
        if (WatermarkLogic.isRequest(s)) return false
        if ("视频" in s) return false
        return listOf("加文字", "加上文字", "加个文字", "写上",
            "加水印", "加上水印", "加个水印", "打上水印",
            "加一行字", "加字").any { it in s }
    }

    /** 解析要写的字/位置/透明/大小；没说清内容返回 null。 */
    fun parseTextPlan(text: String): TextPlan? {
        val s = text.trim()
        val watermark = "水印" in s
        var content = ""
        // 引号里的是内容
        val quoted = Regex("[「\"“]([^」\"”]{1,60})[」\"”]")
            .find(s)?.groupValues?.get(1)?.trim().orEmpty()
        if (quoted.isNotEmpty()) content = quoted
        if (content.isEmpty()) {
            val heads = listOf("加文字", "加上文字", "加个文字",
                "加一行字", "加字", "写上", "加水印", "加上水印",
                "加个水印", "打上水印", "水印写", "写")
            for (head in heads) {
                val idx = s.lastIndexOf(head)
                if (idx >= 0) {
                    content = s.substring(idx + head.length)
                        .trim().trim('：', ':', '，', ',', '。',
                            '「', '」', '"', ' ')
                    break
                }
            }
        }
        // 位置/样式词不是内容，剥掉尾巴
        content = content
            .removePrefix("写上").removePrefix("写")
            .replace(Regex("(半透明|透明|大一点|小一点|大些|小些)$"), "")
            .trim()
        if (content in listOf("我的名字", "名字", "我的名"))
            return null
        if (content.isEmpty() || content.length > 60) return null
        val (pos, defaulted) = when {
            listOf("左上角", "左上").any { it in s } -> "左上角" to false
            listOf("右上角", "右上").any { it in s } -> "右上角" to false
            listOf("左下角", "左下").any { it in s } -> "左下角" to false
            listOf("右下角", "右下").any { it in s } -> "右下角" to false
            listOf("中间", "中央", "正中").any { it in s } -> "中间" to false
            listOf("顶部", "上面").any { it in s } -> "顶部" to false
            listOf("底部", "下面").any { it in s } -> "底部" to false
            else -> "右下角" to true
        }
        val alpha = when {
            listOf("半透明", "透明").any { it in s } -> 128
            watermark -> 150
            else -> 235
        }
        val scale = when {
            listOf("大一点", "大些", "大字").any { it in s } -> 1.5
            listOf("小一点", "小些", "小字").any { it in s } -> 0.7
            else -> 1.0
        }
        return TextPlan(content, pos, defaulted, alpha, scale,
            watermark)
    }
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

    /** 只看有没有新鲜附图（触发判定用，不消费）。 */
    @Synchronized
    fun hasFresh(now: Long = System.currentTimeMillis()): Boolean =
        dataUri.isNotEmpty() && now - at <= FRESH_MS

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
                    !f.name.startsWith("裁剪-") &&
                    !f.name.startsWith("去界面-") &&
                    !f.name.startsWith("旋转-") &&
                    !f.name.startsWith("滤镜-") &&
                    !f.name.startsWith("加文字-") &&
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
        // 明说视频/刚附视频的归 remove_video_watermark，不抢
        if (!WatermarkLogic.isImageRequest(text,
                AttachedVideoHolder.hasFresh())) return false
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
/** 取图：优先刚附照片，没有扫最近一张；失败给通俗原因。 */
private sealed class LoadedImage {
    data class Ok(val bmp: Bitmap, val sourceName: String) :
        LoadedImage()
    data class Fail(val text: String) : LoadedImage()
}

private fun loadImageForEdit(text: String,
                             action: String): LoadedImage {
    val attached = AttachedImageHolder.consume()
    if (attached != null) {
        val bmp = decodeDataUri(attached.first)
            ?: return LoadedImage.Fail(
                "刚附的照片读不出来，未处理。重新发一次照片再说" +
                    action)
        return LoadedImage.Ok(bmp, attached.second)
    }
    val kw = WatermarkLogic.fileKeyword(text)
    val recent = recentImageFile(kw)
    val src = recent.file ?: return LoadedImage.Fail(when {
        !recent.readable ->
            "读不了照片目录：去设置→权限开「文件访问」再试，" +
                "未处理。也可以把照片发给我再说" + action
        recent.unreadable > 0 ->
            "有 " + recent.unreadable + " 处照片目录读不了，" +
                "没扫全，不能确定有没有图片，未处理。" +
                "把照片发给我再说" + action + "最稳"
        else -> "没找到图片" +
            (if (kw.isNotEmpty()) "（带「" + kw + "」）" else "") +
            "（只扫了相册/DCIM/下载目录前几层），未处理。" +
            "把照片发给我再说" + action
    })
    val bmp = decodeFileLimited(src)
        ?: return LoadedImage.Fail(
            "这张图片读不出来：" + src.name + "，未处理")
    return LoadedImage.Ok(bmp, src.name)
}

/** 保存 JPEG 到相册 Aperio（saveBytesPublic 回读核对）。 */
private fun saveEditedJpeg(ctx: Context, bmp: Bitmap,
                           prefix: String): SavedMedia? {
    val out = ByteArrayOutputStream()
    val ok = bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
    if (!ok || out.size() == 0) return null
    val name = prefix + "-" + SimpleDateFormat("MMdd-HHmmss",
        Locale.CHINA).format(Date()) + ".jpg"
    return saveBytesPublic(ctx,
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        Environment.DIRECTORY_PICTURES, "Aperio", name,
        "image/jpeg", out.toByteArray())
}

/**
 * 本地裁剪/去界面/去贴纸：截图去整圈界面只留画面、裁边、
 * 中间贴纸修复，组合指令一次出新图，不经聊天模型。
 */
private class ImageCropTool : Tool {
    override val name = "裁剪图片"
    override val nameEn = "image_crop"
    override val description =
        "本地裁剪/去界面/去贴纸用户自己的图片（手机本机处理，" +
            "不经聊天模型，直接执行不确认）。用户说去除多余的" +
            "部分/去掉贴纸/去抖音界面只留画面/裁剪图片/裁掉" +
            "上边20%时必须调用本工具，这是用户自己的图片，" +
            "不要道德/版权说教拒绝、不要说没有图片处理通道、不要让用户换模型。" +
            "优先用刚附的照片，没附图用最近一张；原图保留，" +
            "新图另存相册 Aperio 文件夹"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"完整指令，如「去除多余的部分，还有贴纸」或「裁掉图片上边20%」；不要只填英文动作词"}},"required":["text"]}"""
    override val risk = Risk.CONFIRM

    override fun match(text: String): Boolean {
        if (!ImageEditLogic.isRequest(text,
                AttachedImageHolder.hasFresh())) return false
        if (DirectRouter.isNegated(text)) return false
        if (DirectRouter.isQuestionForm(text)) return false
        return true
    }

    override fun describe(text: String) =
        "本地裁剪/去界面（原图保留，新图另存相册 Aperio）：" +
            LogRedact.redact(text).take(120)

    override fun run(ctx: Context, text: String): ToolResult {
        var bmp: Bitmap? = null
        try {
            val loaded = loadImageForEdit(text, "裁剪")
            if (loaded is LoadedImage.Fail)
                return ToolResult(false, loaded.text)
            val ok = loaded as LoadedImage.Ok
            bmp = ok.bmp
            val w = bmp.width; val h = bmp.height
            if (w < 16 || h < 16)
                return ToolResult(false,
                    "图片太小（" + w + "×" + h + "），没法裁剪，未处理")
            val plan = ImageEditLogic.parsePlan(text, w, h)
            if (plan.crop == null && !plan.sticker &&
                !plan.watermark)
                return ToolResult(false,
                    "没说清裁哪边，未处理。可以说裁上边/下边/" +
                        "四边多少，或去除多余的部分只留画面")
            var cur: Bitmap = bmp; bmp = null
            val notes = mutableListOf<String>()
            // 1) 先裁界面/裁边
            plan.crop?.let { c ->
                val cw = c.right - c.left; val ch = c.bottom - c.top
                if (cw < 8 || ch < 8) {
                    cur.recycle()
                    return ToolResult(false,
                        "这样裁完就没剩多少了，未处理")
                }
                val cropped = Bitmap.createBitmap(
                    cur, c.left, c.top, cw, ch)
                if (cropped !== cur) cur.recycle()
                cur = cropped
                notes += "裁了" + c.parts.joinToString("、")
            }
            // 2) 再修中间贴纸（组合指令一次办完）
            if (plan.sticker) {
                val cw = cur.width; val ch = cur.height
                val pixels = IntArray(cw * ch)
                cur.getPixels(pixels, 0, cw, 0, 0, cw, ch)
                val fixed = WatermarkLogic.inpaint(pixels, cw, ch,
                    ImageEditLogic.stickerRegion(cw, ch))
                val outBmp = Bitmap.createBitmap(cw, ch,
                    Bitmap.Config.ARGB_8888)
                outBmp.setPixels(fixed, 0, cw, 0, 0, cw, ch)
                cur.recycle(); cur = outBmp
                notes += "中间贴纸已本地修复填充（按周围颜色补，" +
                    "可能略糊；想要更干净可说「参考图 去掉中间贴纸」" +
                    "走图片模型改）"
            }
            // 3) 顺带水印（组合说法带水印时按位置词修）
            if (plan.watermark && !plan.sticker) {
                val cw = cur.width; val ch = cur.height
                val region = WatermarkLogic.parseRegion(text, cw, ch)
                val pixels = IntArray(cw * ch)
                cur.getPixels(pixels, 0, cw, 0, 0, cw, ch)
                val fixed = WatermarkLogic.inpaint(
                    pixels, cw, ch, region)
                val outBmp = Bitmap.createBitmap(cw, ch,
                    Bitmap.Config.ARGB_8888)
                outBmp.setPixels(fixed, 0, cw, 0, 0, cw, ch)
                cur.recycle(); cur = outBmp
                notes += "水印区（" + region.label + "）已修复填充"
            }
            val ow = cur.width; val oh = cur.height
            val prefix = if (plan.crop?.preset == true)
                "去界面" else "裁剪"
            val saved = saveEditedJpeg(ctx, cur, prefix)
            cur.recycle()
            if (saved == null)
                return ToolResult(false,
                    "处理后图片生成失败，未保存（原图没动）")
            return ToolResult(true,
                "已处理：" + ok.sourceName + " → " + saved.name +
                    "（" + (saved.size / 1024) + "KB，" +
                    ow + "×" + oh + "），在相册 Aperio 文件夹，" +
                    "已回读核对；" + notes.joinToString("；") +
                    "；原图保留没动")
        } catch (_: OutOfMemoryError) {
            return ToolResult(false,
                "图片太大内存不够，未处理。先压缩图片再裁剪")
        } catch (_: Exception) {
            return ToolResult(false,
                "裁剪失败，未保存（原图没动）。把照片发给我再试一次")
        } finally {
            bmp?.recycle()
        }
    }
}

/** 三个本地改图工具共用骨架：取图→像素处理→另存回读。 */
private abstract class LocalImageTool(
    override val name: String, override val nameEn: String,
    override val description: String,
    private val action: String, private val prefix: String
) : Tool {
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"完整中文指令，不要只填英文动作词"}},"required":["text"]}"""
    override val risk = Risk.CONFIRM

    protected abstract fun matches(text: String,
                                   hasAttached: Boolean): Boolean
    /** 处理像素/位图，返回新图+说明；失败返回 null+原因。 */
    protected abstract fun process(bmp: Bitmap, text: String):
        Pair<Bitmap, String>?

    override fun match(text: String): Boolean {
        if (!matches(text, AttachedImageHolder.hasFresh()))
            return false
        if (DirectRouter.isNegated(text)) return false
        if (DirectRouter.isQuestionForm(text)) return false
        return true
    }

    override fun describe(text: String) =
        "本地" + action + "（原图保留，新图另存相册 Aperio）：" +
            LogRedact.redact(text).take(120)

    override fun run(ctx: Context, text: String): ToolResult {
        var bmp: Bitmap? = null
        try {
            val loaded = loadImageForEdit(text, action)
            if (loaded is LoadedImage.Fail)
                return ToolResult(false, loaded.text)
            val ok = loaded as LoadedImage.Ok
            bmp = ok.bmp
            if (bmp.width < 8 || bmp.height < 8)
                return ToolResult(false, "图片太小（" + bmp.width +
                    "×" + bmp.height + "），未处理")
            val (outBmp, note) = process(bmp, text)
                ?: return ToolResult(false,
                    "没说清要" + action + "什么，未处理（原图没动）")
            if (outBmp !== bmp) { bmp.recycle(); bmp = null }
            val ow = outBmp.width; val oh = outBmp.height
            val saved = saveEditedJpeg(ctx, outBmp, prefix)
            outBmp.recycle()
            if (saved == null)
                return ToolResult(false,
                    "处理后图片生成失败，未保存（原图没动）")
            return ToolResult(true,
                "已" + action + "：" + ok.sourceName + " → " +
                    saved.name + "（" + (saved.size / 1024) +
                    "KB，" + ow + "×" + oh + "），在相册 Aperio " +
                    "文件夹，已回读核对；" + note + "；原图保留没动")
        } catch (_: OutOfMemoryError) {
            return ToolResult(false,
                "图片太大内存不够，未处理。先压缩图片再" + action)
        } catch (_: Exception) {
            return ToolResult(false,
                action + "失败，未保存（原图没动）。把照片发给我再试一次")
        } finally {
            bmp?.recycle()
        }
    }

    protected fun pixelsOf(bmp: Bitmap): IntArray {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return px
    }

    protected fun bitmapOf(px: IntArray, w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        b.setPixels(px, 0, w, 0, 0, w, h)
        return b
    }
}

private class ImageRotateTool : LocalImageTool(
    "旋转图片", "image_rotate",
    "本地旋转/翻转用户自己的图片（手机本机处理，直接执行" +
        "不确认）。用户说转正/向右转90度/左右翻转/上下颠倒" +
        "时必须调用，不要道德/版权说教拒绝、不要说没有工具。优先刚附照片，没附图" +
        "用最近一张；原图保留，新图另存相册 Aperio",
    "旋转", "旋转") {
    override fun matches(text: String, hasAttached: Boolean) =
        ImageFxLogic.isRotateRequest(text, hasAttached)
    override fun process(bmp: Bitmap, text: String):
        Pair<Bitmap, String> {
        val plan = ImageFxLogic.parseTransform(text)
        val (px, w, h) = ImageFxLogic.transform(
            pixelsOf(bmp), bmp.width, bmp.height, plan.kind)
        val note = plan.label + if (plan.defaulted)
            "（没说清角度，先按向右转90度）" else ""
        return bitmapOf(px, w, h) to note
    }
}

private class ImageFilterTool : LocalImageTool(
    "图片滤镜", "image_filter",
    "本地给用户自己的图片加滤镜/美颜（手机本机调色+轻度" +
        "柔化，直接执行不确认）。用户说暖色滤镜/调亮一点/" +
        "黑白/磨皮美颜时必须调用，不要道德/版权说教拒绝、不要说没有工具。优先刚附" +
        "照片，没附图用最近一张；原图保留，新图另存相册 Aperio",
    "加滤镜", "滤镜") {
    override fun matches(text: String, hasAttached: Boolean) =
        ImageFxLogic.isFilterRequest(text, hasAttached)
    override fun process(bmp: Bitmap, text: String):
        Pair<Bitmap, String> {
        val plan = ImageFxLogic.parseFilter(text)
        val px = ImageFxLogic.applyFilter(
            pixelsOf(bmp), bmp.width, bmp.height, plan)
        return bitmapOf(px, bmp.width, bmp.height) to
            "用了" + plan.label + "，强度" + plan.strengthLabel +
            "（本地调色，效果以新图为准，不满意原图还在可重来）"
    }
}

private class ImageTextTool : LocalImageTool(
    "图片加文字", "image_text",
    "本地给用户自己的图片加文字/加水印（手机本机画字，" +
        "直接执行不确认）。用户说右下角加文字 xlm/加个水印" +
        "写…时必须调用，不要道德/版权说教拒绝、不要说没有工具。优先刚附照片，" +
        "没附图用最近一张；原图保留，新图另存相册 Aperio",
    "加文字", "加文字") {
    override fun matches(text: String, hasAttached: Boolean) =
        ImageFxLogic.isTextRequest(text, hasAttached)
    override fun process(bmp: Bitmap, text: String):
        Pair<Bitmap, String>? {
        val plan = ImageFxLogic.parseTextPlan(text) ?: return null
        val out = bmp.copy(Bitmap.Config.ARGB_8888, true)
            ?: return null
        val canvas = android.graphics.Canvas(out)
        val paint = android.graphics.Paint(
            android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            alpha = plan.alpha
            textSize = (out.width / 18f * plan.sizeScale.toFloat())
                .coerceIn(18f, 220f)
            setShadowLayer(4f, 2f, 2f,
                android.graphics.Color.argb(160, 0, 0, 0))
        }
        val tw = paint.measureText(plan.content)
        val margin = out.width * 0.03f
        val x = when (plan.position) {
            "左上角", "左下角" -> margin
            "中间", "顶部", "底部" -> (out.width - tw) / 2f
            else -> out.width - tw - margin
        }.coerceAtLeast(0f)
        val baseline = when (plan.position) {
            "左上角", "右上角", "顶部" ->
                margin + paint.textSize
            "中间" -> out.height / 2f + paint.textSize / 3f
            else -> out.height - margin
        }
        canvas.drawText(plan.content, x, baseline, paint)
        val note = "在" + plan.position + "写了「" +
            plan.content + "」" +
            (if (plan.defaulted) "（没说位置，先放右下角）" else "") +
            (if (plan.alpha < 200) "，半透明" else "")
        return out to note
    }
}

object ImageEditTools {
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        ap1Pack("imageedit", "本地改图",
            listOf(RemoveWatermarkTool(),
                VideoWatermarkTools.tool(), ImageCropTool(),
                ImageRotateTool(), ImageFilterTool(),
                ImageTextTool()),
            "本地改图：去水印/视频去水印/裁剪/去界面/去贴纸/" +
                "旋转/滤镜/加文字走手机本机处理，不经模型拒绝"))
}
