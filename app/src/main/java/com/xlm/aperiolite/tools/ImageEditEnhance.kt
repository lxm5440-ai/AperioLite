package com.xlm.aperiolite.tools

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 改图增强四件（2026-12-22 本地攒批，自研重写不抄外部代码）：
 * 1) 截图固定栏按行/列像素特征检测边界，检测不到回退预设比例；
 * 2) 云端改图强度/对比档位接口预留——云端还没接，明说不假装；
 * 3) 最近一次改图计划记录，「按刚才那样处理这张」复用到新图；
 * 4) 改图草稿自动存/恢复（中间结果落应用私有目录，成功清掉）。
 * 本文件纯逻辑 + java.io.File 存取，单测直跑；Bitmap/Context
 * 薄封装在 ImageEditTools。
 */

/* ================= 1) 截图固定栏检测 ================= */

/**
 * 按行/列像素特征找截图顶栏/底栏/侧边按钮带边界，替代写死
 * 比例。固定栏的共同特征：整行/整列以同一背景色为主（图标
 * 文字只是稀疏点缀），相邻采样点颜色接近的占比（平坦度）高；
 * 视频/照片主体行平坦度明显低。算法自研：
 * - 每行/每列采样约 200 个点，算平坦度（相邻采样点最大通道
 *   差 ≤16 的占比）；
 * - 从边缘向内扫：连续平坦行构成固定栏，允许中间夹少量
 *   非平坦行（分隔线/图标行），但边缘第一行必须平坦；
 * - 每边有厚度上限（顶18%/底25%/右20%/左15%），扫到上限
 *   还平坦说明是纯色主体（天空/白墙/纯色图）不是固定栏，
 *   该边放弃不裁，防伤主体；
 * - 一边都没检测出 → 回退现有截图预设比例并明说；
 * - 只检测出一部分边 → 只裁检测出的边，没检测出的边不裁
 *   （宁可少裁，不拿预设比例硬切主体），结果里逐边明说。
 */
object ScreenshotBarDetector {
    /** 检测结果：保留区（像素，右/下开区间）+ 逐边说明。 */
    data class BarResult(
        val left: Int, val top: Int, val right: Int, val bottom: Int,
        val detectedSides: List<String>, val fallback: Boolean,
        val parts: List<String>, val confidence: Double)

    private const val FLAT_THRESHOLD = 0.70
    private const val FLAT_DIFF = 16

    private fun channelDiff(a: Int, b: Int): Int {
        val dr = abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
        val dg = abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
        val db = abs((a and 0xFF) - (b and 0xFF))
        return max(dr, max(dg, db))
    }

    /** 每行平坦度：采样点相邻颜色接近的占比。 */
    private fun rowFlatness(pixels: IntArray, w: Int, h: Int):
        DoubleArray {
        val step = max(1, w / 200)
        val out = DoubleArray(h)
        for (y in 0 until h) {
            var flat = 0; var total = 0; var prev = 0
            var hasPrev = false
            var x = 0
            while (x < w) {
                val p = pixels[y * w + x]
                // ARGB 像素带 alpha 时是负数，不能拿 prev>=0 当哨兵
                if (hasPrev) {
                    total++
                    if (channelDiff(p, prev) <= FLAT_DIFF) flat++
                }
                prev = p; hasPrev = true; x += step
            }
            out[y] = if (total == 0) 1.0 else flat.toDouble() / total
        }
        return out
    }

    /** 每列平坦度（侧边按钮带是竖条，按列算）。 */
    private fun colFlatness(pixels: IntArray, w: Int, h: Int):
        DoubleArray {
        val step = max(1, h / 200)
        val out = DoubleArray(w)
        for (x in 0 until w) {
            var flat = 0; var total = 0; var prev = 0
            var hasPrev = false
            var y = 0
            while (y < h) {
                val p = pixels[y * w + x]
                if (hasPrev) {
                    total++
                    if (channelDiff(p, prev) <= FLAT_DIFF) flat++
                }
                prev = p; hasPrev = true; y += step
            }
            out[x] = if (total == 0) 1.0 else flat.toDouble() / total
        }
        return out
    }

    /**
     * 从一条边向内扫固定栏厚度。flat 已按扫描顺序排好
     * （第 0 个是边缘行/列）。返回厚度（0=没检测出）与
     * 栏内平均平坦度（置信度参考）。
     */
    private fun scanEdge(flat: DoubleArray, limit: Int,
                         minThick: Int, gapTol: Int):
        Pair<Int, Double> {
        if (limit <= 0 || flat.isEmpty()) return 0 to 0.0
        if (flat[0] < FLAT_THRESHOLD) return 0 to 0.0
        var thickness = 0
        var gap = 0
        var flatSum = 0.0; var flatCount = 0
        val scan = min(limit, flat.size)
        for (i in 0 until scan) {
            if (flat[i] >= FLAT_THRESHOLD) {
                thickness = i + 1; gap = 0
                flatSum += flat[i]; flatCount++
            } else {
                gap++
                if (gap > gapTol) break
            }
        }
        if (thickness < minThick) return 0 to 0.0
        // 扫到上限仍平坦且上限外还平坦：纯色主体不是固定栏
        if (thickness >= scan && scan < flat.size &&
            flat[scan] >= FLAT_THRESHOLD) return 0 to 0.0
        val conf = if (flatCount == 0) 0.0
            else flatSum / flatCount
        return thickness to conf
    }

    fun detect(pixels: IntArray, width: Int, height: Int): BarResult {
        val w = width; val h = height
        fun fallback(): BarResult {
            val p = ImageEditLogic.screenshotPreset(w, h)
            return BarResult(p.left, p.top, p.right, p.bottom,
                emptyList(), true,
                listOf("没检测出固定栏边界，按预设比例裁（" +
                    p.parts.joinToString("、") + "）"), 0.0)
        }
        if (w < 32 || h < 32 || pixels.size < w * h) return fallback()
        val rows = rowFlatness(pixels, w, h)
        val cols = colFlatness(pixels, w, h)
        val rowGap = max(2, (h * 0.004).toInt())
        val colGap = max(2, (w * 0.004).toInt())
        val (top, topConf) = scanEdge(rows,
            (h * 0.18).toInt(), max(8, (h * 0.015).toInt()), rowGap)
        val (bottom, bottomConf) = scanEdge(
            rows.reversedArray(), (h * 0.25).toInt(),
            max(8, (h * 0.015).toInt()), rowGap)
        val (right, rightConf) = scanEdge(
            cols.reversedArray(), (w * 0.20).toInt(),
            max(8, (w * 0.025).toInt()), colGap)
        val (left, leftConf) = scanEdge(cols,
            (w * 0.15).toInt(), max(8, (w * 0.025).toInt()), colGap)
        val detected = mutableListOf<String>()
        if (top > 0) detected += "上边"
        if (bottom > 0) detected += "下边"
        if (right > 0) detected += "右边"
        if (left > 0) detected += "左边"
        if (detected.isEmpty()) return fallback()
        val keepL = left; val keepT = top
        val keepR = w - right; val keepB = h - bottom
        // 保底：裁完主体太小说明检测误判，回退预设不硬切
        if (keepR - keepL < w / 2 || keepB - keepT < h * 9 / 20)
            return fallback()
        fun pct(thick: Int, total: Int) =
            max(1, (thick * 100.0 / total).roundToInt())
        val parts = mutableListOf<String>()
        if (top > 0) parts += "上边约" + pct(top, h) +
            "%（按像素检测到顶栏边界）"
        if (bottom > 0) parts += "下边约" + pct(bottom, h) +
            "%（按像素检测到底栏边界）"
        if (right > 0) parts += "右边约" + pct(right, w) +
            "%（按像素检测到侧边按钮带边界）"
        if (left > 0) parts += "左边约" + pct(left, w) +
            "%（按像素检测到侧边按钮带边界）"
        val missed = listOf("上边" to top, "下边" to bottom,
            "右边" to right, "左边" to left).filter { it.second == 0 }
            .map { it.first }
        if (missed.isNotEmpty()) parts +=
            missed.joinToString("、") +
                "没检测出固定栏，没裁（怕伤主体；要裁就明说裁哪边多少）"
        val confs = listOf(topConf, bottomConf, rightConf, leftConf)
            .filter { it > 0 }
        val confidence = if (confs.isEmpty()) 0.0
            else confs.average()
        return BarResult(keepL, keepT, keepR, keepB,
            detected, false, parts, confidence)
    }

    /** 转成现有裁剪计划形状（preset=true 保持去界面命名）。 */
    fun toCropPlan(pixels: IntArray, width: Int, height: Int):
        ImageEditLogic.CropPlan {
        val r = detect(pixels, width, height)
        return ImageEditLogic.CropPlan(r.left, r.top, r.right,
            r.bottom, r.parts, true)
    }
}

/* ================= 2) 云端改图档位/对比（接口预留） ================= */

/**
 * 云端改图强度档位与结果对比的数据结构预留。云端改图还没
 * 接上（接哪家待用户定），这里只定义档位、请求、候选结果、
 * 对比挑选的形状和「未接」实现：调用必返回未接、明说没用
 * 云端，本地绝不拿本地效果冒充云端档位效果。接通后只需
 * 换一个 CloudImageEditor 实现，档位/对比形状不用改。
 */
enum class CloudEditStrength(val label: String, val hint: String) {
    LIGHT("轻", "尽量保留原图，只做小幅消除/修正"),
    STANDARD("标准", "消除和保留平衡，默认档"),
    STRONG("强", "大面积重绘消除，可能改变主体细节")
}

data class CloudEditRequest(
    val prompt: String,
    val strength: CloudEditStrength = CloudEditStrength.STANDARD,
    val sourceName: String = "",
    val createdAt: Long = 0L) {
    /** 请求自检：有问题列出来，不带病发给云端。 */
    fun problems(): List<String> {
        val out = mutableListOf<String>()
        if (prompt.isBlank()) out += "没说清要云端改什么"
        if (prompt.length > 500) out += "改图说明太长（超过500字）"
        if (sourceName.isBlank()) out += "没指定要改哪张图"
        return out
    }
}

/** 云端返回的一个候选结果（接通后由云端填充，本机不伪造）。 */
data class CloudEditCandidate(
    val id: String,
    val strength: CloudEditStrength,
    val resultName: String,
    val width: Int, val height: Int, val sizeBytes: Long,
    val note: String = "")

/**
 * 原图与候选结果的对比：可放多个档位候选，用户挑一个；
 * 没挑之前不算完成，挑不存在的 id 返回 null 不乱选。
 */
data class CloudEditComparison(
    val originalName: String,
    val candidates: List<CloudEditCandidate> = emptyList(),
    val pickedId: String? = null) {
    fun canCompare(): Boolean = candidates.isNotEmpty()
    fun picked(): CloudEditCandidate? =
        candidates.firstOrNull { it.id == pickedId }
    fun pick(id: String): CloudEditComparison? =
        if (candidates.any { it.id == id })
            copy(pickedId = id) else null
    fun summary(): String {
        if (candidates.isEmpty())
            return "还没有云端候选结果可对比（原图：" +
                originalName + "）"
        val list = candidates.joinToString("；") { c ->
            c.strength.label + "档 " + c.resultName + "（" +
                c.width + "×" + c.height + "）" +
                if (c.id == pickedId) "［已选］" else ""
        }
        return "原图 " + originalName + "，候选：" + list +
            if (pickedId == null) "。还没选定用哪张" else ""
    }
}

sealed class CloudEditResult {
    data class NotConnected(val notice: String) : CloudEditResult()
    data class Done(val candidate: CloudEditCandidate) :
        CloudEditResult()
    data class Failed(val reason: String) : CloudEditResult()
}

/** 云端改图接口（预留）：接通后实现 edit 真发请求。 */
interface CloudImageEditor {
    fun isConnected(): Boolean
    fun edit(request: CloudEditRequest): CloudEditResult
}

object CloudImageEditSpec {
    /** 云端还没接。接通时改这里并换实现，不许提前报已接。 */
    const val CONNECTED = false

    /**
     * 从说法里认强度档。默认要求带云端上下文（云端/在线改图），
     * 免得抢本地滤镜的「轻一点/强一点」；没说档位返回 null
     * 不擅自定档。
     */
    fun parseStrength(text: String,
                      requireCloudContext: Boolean = true):
        CloudEditStrength? {
        val s = text
        if (requireCloudContext &&
            listOf("云端", "在线改图", "云改图").none { it in s })
            return null
        return when {
            listOf("强档", "强度强", "强一点", "狠一点", "重度",
                "大力").any { it in s } -> CloudEditStrength.STRONG
            listOf("轻档", "强度轻", "轻一点", "淡一点", "轻度")
                .any { it in s } -> CloudEditStrength.LIGHT
            listOf("标准档", "标准强度", "中档").any { it in s } ->
                CloudEditStrength.STANDARD
            else -> null
        }
    }

    /** 未接明说：档位可先记下，但这次没用云端、本地不冒充。 */
    fun unavailableNotice(strength: CloudEditStrength? = null):
        String {
        val tier = if (strength != null)
            "你说的强度档（" + strength.label + "档：" +
                strength.hint + "）已记在改图计划里，" else ""
        return tier + "云端改图还没接上，这次没用云端，" +
            "本地处理不冒充云端效果；接通后可按轻/标准/强" +
            "三档出候选图对比再选"
    }
}

/** 未接实现：任何调用都明说未接，绝不假报云端成功。 */
object UnconnectedCloudImageEditor : CloudImageEditor {
    override fun isConnected(): Boolean = CloudImageEditSpec.CONNECTED
    override fun edit(request: CloudEditRequest): CloudEditResult {
        val problems = request.problems()
        if (problems.isNotEmpty())
            return CloudEditResult.Failed(
                problems.joinToString("；"))
        return CloudEditResult.NotConnected(
            CloudImageEditSpec.unavailableNotice(request.strength))
    }
}

/* ================= 3) 改图计划记录与复用 ================= */

enum class EditStepKind {
    /** 截图去界面：对新图重新检测固定栏边界再裁。 */
    CROP_BARS,
    /** 按比例裁边：参数 lf/tf/rf/bf 为保留区四边比例。 */
    CROP_FRACTION,
    /** 旋转/翻转：参数 kind=ImageFxLogic.Transform 名。 */
    TRANSFORM,
    /** 滤镜：参数 kind/strength。 */
    FILTER,
    /** 加文字：参数 content/position/alpha/scale。 */
    TEXT,
    /** 去水印：参数 label=位置词，复用时按新图尺寸重算区域。 */
    WATERMARK,
    /** 去贴纸：复用时同样先评估，本地填不了就明说跳过。 */
    STICKER,
    /** 云端强度档（预留）：只记录，复用时明说未接不执行。 */
    CLOUD_STRENGTH
}

data class EditStep(
    val kind: EditStepKind,
    val label: String,
    val params: Map<String, String> = emptyMap())

/**
 * 一次改图的完整计划（步骤+来源+时间），可序列化存文件，
 * 进程重启后「按刚才那样」仍可复用。编码自研：行式文本，
 * 字段 URL 编码防分隔符冲突；解码任何一处坏了返回 null
 * 不拿半截计划乱处理。
 */
data class EditPlanRecord(
    val steps: List<EditStep>,
    val sourceName: String,
    val createdAt: Long) {

    fun summary(): String =
        steps.joinToString(" → ") { it.label }

    fun describe(now: Long): String =
        "上次处理（" + sourceName + "，" +
            ageText(now, createdAt) + "）：" + summary()

    fun encode(): String {
        val sb = StringBuilder()
        sb.append("v1\n")
        sb.append(createdAt).append('\n')
        sb.append(enc(sourceName)).append('\n')
        for (step in steps) {
            sb.append(step.kind.name).append('\t')
                .append(enc(step.label))
            for ((k, v) in step.params.toSortedMap())
                sb.append('\t').append(enc(k)).append('=')
                    .append(enc(v))
            sb.append('\n')
        }
        return sb.toString()
    }

    companion object {
        fun ageText(now: Long, at: Long): String {
            val diff = (now - at).coerceAtLeast(0)
            return when {
                diff < 60_000 -> "刚刚"
                diff < 3_600_000 -> (diff / 60_000).toString() +
                    "分钟前"
                diff < 86_400_000 -> (diff / 3_600_000).toString() +
                    "小时前"
                else -> (diff / 86_400_000).toString() + "天前"
            }
        }

        fun decode(text: String): EditPlanRecord? {
            return try {
                val lines = text.lines()
                    .filter { it.isNotEmpty() }
                if (lines.size < 4 || lines[0] != "v1") return null
                val createdAt = lines[1].toLongOrNull() ?: return null
                val source = dec(lines[2])
                val steps = mutableListOf<EditStep>()
                for (line in lines.drop(3)) {
                    val fields = line.split('\t')
                    if (fields.size < 2) return null
                    val kind = EditStepKind.values()
                        .firstOrNull { it.name == fields[0] }
                        ?: return null
                    val params = mutableMapOf<String, String>()
                    for (f in fields.drop(2)) {
                        val eq = f.indexOf('=')
                        if (eq <= 0) return null
                        params[dec(f.substring(0, eq))] =
                            dec(f.substring(eq + 1))
                    }
                    steps += EditStep(kind, dec(fields[1]), params)
                }
                if (steps.isEmpty()) return null
                EditPlanRecord(steps, source, createdAt)
            } catch (_: Exception) { null }
        }
    }
}

private fun enc(s: String): String =
    URLEncoder.encode(s, "UTF-8")

private fun dec(s: String): String =
    URLDecoder.decode(s, "UTF-8")

/** 最近一次改图计划（内存一份，文件一份在 EditSessionStore）。 */
object LastEditPlan {
    @Volatile private var record: EditPlanRecord? = null

    @Synchronized
    fun remember(r: EditPlanRecord) { record = r }

    @Synchronized
    fun current(): EditPlanRecord? = record

    @Synchronized
    fun clear() { record = null }
}

/** 「按刚才那样处理这张」类说法判定（纯逻辑）。 */
object EditReuseLogic {
    private val conceptWords = listOf(
        "怎么", "如何", "为什么", "教程", "什么意思", "是什么",
        "原理", "区别")
    private val imageContext = listOf(
        "照片", "图片", "截图", "画面", "这张图", "图里", "这张")

    fun isReuseRequest(text: String,
                       hasAttached: Boolean = false): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300) return false
        if (conceptWords.any { it in s }) return false
        // 视频/文字/文件/代码的「按刚才那样」不抢图片复用
        if (listOf("视频", "文字", "文本", "段落", "文件", "代码",
                "文章").any { it in s } &&
            !imageContext.any { it in s }) return false
        val reusePhrase = listOf(
            "按刚才那样", "照刚才那样", "跟刚才一样", "和刚才一样",
            "按刚才的", "照刚才的", "照着刚才", "按上次那样",
            "照上次那样", "跟上次一样", "和上次一样", "按上次的",
            "照上次的", "同样的处理", "一样的处理", "同样处理",
            "按之前的处理", "跟之前一样处理", "照之前的处理")
            .any { it in s } ||
            (("刚才" in s || "上次" in s) &&
                ("一样" in s || "那样" in s))
        if (!reusePhrase) return false
        return hasAttached || imageContext.any { it in s } ||
            listOf("处理", "修", "改图", "裁", "滤镜", "去水印",
                "贴纸").any { it in s }
    }
}

/* ================= 4) 改图草稿自动存/恢复 ================= */

/** 草稿阶段：恢复时明说恢复的是哪一阶段，不冒充已处理。 */
enum class DraftStage(val label: String) {
    /** 取图后先暂存的原图（附图只在内存，意外退出靠它找回）。 */
    SOURCE("处理前的原图暂存，还没做处理步骤"),
    /** 处理完成、还没保存到相册的中间结果。 */
    PROCESSED("处理完成、还没保存到相册的中间结果")
}

data class EditDraft(
    val sourceName: String,
    val stage: DraftStage,
    val createdAt: Long,
    val updatedAt: Long,
    val width: Int,
    val height: Int,
    val planSummary: String) {

    fun encodeMeta(): String = listOf(
        "v1",
        "source=" + enc(sourceName),
        "stage=" + stage.name,
        "createdAt=" + createdAt,
        "updatedAt=" + updatedAt,
        "width=" + width,
        "height=" + height,
        "plan=" + enc(planSummary)).joinToString("\n")

    fun describe(now: Long): String =
        "草稿（" + sourceName + "，" +
            EditPlanRecord.ageText(now, updatedAt) + "存的，" +
            width + "×" + height + "）：" + stage.label +
            if (planSummary.isNotBlank())
                "；计划：" + planSummary else ""

    companion object {
        fun decodeMeta(text: String): EditDraft? {
            return try {
                val lines = text.lines().filter { it.isNotEmpty() }
                if (lines.isEmpty() || lines[0] != "v1") return null
                val map = mutableMapOf<String, String>()
                for (line in lines.drop(1)) {
                    val eq = line.indexOf('=')
                    if (eq <= 0) return null
                    map[line.substring(0, eq)] =
                        line.substring(eq + 1)
                }
                val stage = DraftStage.values()
                    .firstOrNull { it.name == map["stage"] }
                    ?: return null
                EditDraft(
                    sourceName = dec(map["source"] ?: return null),
                    stage = stage,
                    createdAt = map["createdAt"]?.toLongOrNull()
                        ?: return null,
                    updatedAt = map["updatedAt"]?.toLongOrNull()
                        ?: return null,
                    width = map["width"]?.toIntOrNull() ?: return null,
                    height = map["height"]?.toIntOrNull()
                        ?: return null,
                    planSummary = dec(map["plan"] ?: ""))
            } catch (_: Exception) { null }
        }
    }
}

/** 草稿恢复/清除说法判定（纯逻辑）。 */
object DraftLogic {
    /** 草稿保留上限：超过 7 天自动清，不拿陈年草稿糊弄。 */
    const val MAX_AGE_MS = 7L * 24 * 3600_000

    private val conceptWords = listOf(
        "怎么", "如何", "为什么", "教程", "什么意思", "是什么",
        "原理", "区别")

    fun isRestoreRequest(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300) return false
        if (conceptWords.any { it in s }) return false
        if (isClearRequest(s)) return false
        if (listOf("恢复草稿", "找回草稿", "草稿恢复", "把草稿找回来",
                "改图草稿", "恢复改图", "找回改图").any { it in s })
            return true
        // 「刚才改的图还在吗/能恢复吗」是真恢复请求，不是闲聊疑问
        val editedImage = listOf("改的图", "改好的图", "处理过的图",
            "刚才那张图", "上次改的").any { it in s }
        return editedImage &&
            listOf("恢复", "找回", "还在", "找回来").any { it in s }
    }

    fun isClearRequest(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300) return false
        if (conceptWords.any { it in s }) return false
        return listOf("删除草稿", "删掉草稿", "清掉草稿", "清除草稿",
            "把草稿删", "不要草稿", "草稿不要了").any { it in s }
    }
}

/**
 * 改图会话存取：最新一份草稿（图+元数据）与最近一次改图
 * 计划，存应用私有目录（调用方给目录）。写入先写临时文件
 * 再改名，意外退出不留半截文件；读时校验元数据与图片
 * 都在且非空，坏了/过期清掉返回 null 不假报可恢复。
 * 只留最新一份草稿：新改图覆盖旧草稿，成功保存后清掉。
 */
class EditSessionStore(private val dir: File) {
    private val draftImageFile = File(dir, "draft.jpg")
    private val draftMetaFile = File(dir, "draft.meta")
    private val lastPlanFile = File(dir, "last-plan.txt")

    private fun writeAtomic(target: File, bytes: ByteArray):
        Boolean {
        return try {
            dir.mkdirs()
            val tmp = File(dir, target.name + ".tmp")
            tmp.writeBytes(bytes)
            if (tmp.length() != bytes.size.toLong()) {
                tmp.delete(); return false
            }
            // 先覆盖重命名（不先删旧档，失败旧档还在）；
            // 重命名失败再复制覆盖，最后删临时文件
            var ok = tmp.renameTo(target)
            if (!ok) {
                try {
                    tmp.inputStream().use { ins ->
                        target.outputStream().use { outs ->
                            ins.copyTo(outs)
                        }
                    }
                    ok = target.length() == bytes.size.toLong()
                } catch (_: Exception) { ok = false }
                tmp.delete()
            }
            ok && target.length() == bytes.size.toLong()
        } catch (_: Exception) { false }
    }

    /** 存草稿：先图片后元数据，两样都落盘才算存好。 */
    @Synchronized
    fun saveDraft(draft: EditDraft, imageBytes: ByteArray): Boolean {
        if (imageBytes.isEmpty()) return false
        if (!writeAtomic(draftImageFile, imageBytes)) return false
        val metaOk = writeAtomic(draftMetaFile,
            draft.encodeMeta().toByteArray(Charsets.UTF_8))
        if (!metaOk) {
            // 元数据没写成清孤立图片，不留半份草稿
            try { draftImageFile.delete() } catch (_: Exception) {}
            try { draftMetaFile.delete() } catch (_: Exception) {}
        }
        return metaOk
    }

    /**
     * 读草稿：元数据可解、图片存在非空、未过期才返回；
     * 坏/过期顺手清掉。now 可注入便于单测。
     */
    @Synchronized
    fun loadDraft(now: Long = System.currentTimeMillis()):
        EditDraft? {
        return try {
            if (!draftMetaFile.isFile || !draftImageFile.isFile ||
                draftImageFile.length() == 0L) {
                clearDraft(); return null
            }
            val draft = EditDraft.decodeMeta(
                draftMetaFile.readText(Charsets.UTF_8))
            if (draft == null ||
                now - draft.updatedAt > DraftLogic.MAX_AGE_MS) {
                clearDraft(); return null
            }
            draft
        } catch (_: Exception) { null }
    }

    fun draftImage(): File = draftImageFile

    @Synchronized
    fun clearDraft() {
        try { draftImageFile.delete() } catch (_: Exception) {}
        try { draftMetaFile.delete() } catch (_: Exception) {}
    }

    @Synchronized
    fun saveLastPlan(record: EditPlanRecord): Boolean =
        writeAtomic(lastPlanFile,
            record.encode().toByteArray(Charsets.UTF_8))

    @Synchronized
    fun loadLastPlan(): EditPlanRecord? {
        return try {
            if (!lastPlanFile.isFile) return null
            EditPlanRecord.decode(
                lastPlanFile.readText(Charsets.UTF_8))
        } catch (_: Exception) { null }
    }
}
