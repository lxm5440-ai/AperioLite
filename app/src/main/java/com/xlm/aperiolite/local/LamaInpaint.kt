package com.xlm.aperiolite.local

import android.content.Context
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.SharedHttp
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * LaMa 本地修复（2026-12-22 用户定都加进去，精简精通做不透明说）。
 *
 * 核实结论（不编）：
 * - 常说的「59MB int8」是 ONNX 版（lama_512_int8.onnx），LiteRT
 *   跑不了 ONNX；公开 int8 .tflite 来源许可证不可靠（有的是
 *   专有模型派生），不内置下载地址，改用户自备 .tflite 导入校验。
 * - 已核实可下载：T8RIN/imagetoolbox-litert-models 的
 *   inpaint/lama/LaMa_dynamic.tflite，209,097,228 字节，SHA-256
 *   见目录，清单标 NHWC 单输入 [1,H,W,4]（RGB+蒙版）输出
 *   [1,H,W,3]、Android CPU 解释器测过。它是 fp32 大模型，
 *   下载前明说体积，不冒充 59MB int8。
 * - 推理库 LiteRT（原 TFLite）进包，见 app/build.gradle.kts
 *   评估注释；本层用反射调 Interpreter，库不在/模型不在/推理
 *   失败一律明说原因，调用方回退现有本地扩散填充，不假装能跑。
 * 纯逻辑（蒙版/裁剪/缩放/打包/合成/降级编排）不依赖 Android，
 * 单测直跑；Context 只出现在模型目录定位。
 */

/** 可下载模型规格：地址/大小/SHA-256 必须三件齐才进目录。 */
data class LamaModelSpec(
    val id: String, val name: String, val note: String,
    val sizeBytes: Long, val url: String, val fileName: String,
    val sha256: String
)

object LamaModelCatalog {
    /** 已核实公开来源的 fp32 动态尺寸版（大，明说）。 */
    val verifiedFp32 = LamaModelSpec(
        "lama-dynamic-fp32", "LaMa 本地修复模型（完整版）",
        "约209MB，下载一次、以后离线用；效果比简单填充好",
        209097228L,
        "https://huggingface.co/T8RIN/imagetoolbox-litert-models/resolve/main/inpaint/lama/LaMa_dynamic.tflite",
        "LaMa_dynamic.tflite",
        "5e50926514286c8bf762c82e16948241011724d301bb4a89f80ea3282d91d88b"
    )
    val downloadable = listOf(verifiedFp32)

    /** int8 说明：没有可靠公开 .tflite 地址，不编地址。 */
    const val INT8_NOTE =
        "小体积 int8 版没有核实到可靠的公开下载地址（常说的" +
            "59MB 是另一种格式，本地推理库跑不了），不乱给地址。" +
            "你有自己的 LaMa .tflite 模型文件（int8 的也行），" +
            "放进手机「下载」文件夹说「导入修复模型」，或在框选" +
            "修复界面点导入，校验通过就能用"
}

enum class LamaModelState {
    MISSING, READY_VERIFIED, READY_UNVERIFIED, CORRUPT
}

data class LamaModelStatus(
    val state: LamaModelState, val file: File?,
    val sizeBytes: Long, val sha256: String, val plainText: String
) {
    val usable: Boolean get() =
        state == LamaModelState.READY_VERIFIED ||
            state == LamaModelState.READY_UNVERIFIED
}

/**
 * 模型文件管理：按需下载（断点续传+大小+SHA-256 校验）、
 * 自备导入（格式头+大小+SHA-256 记录）、删除、状态。
 * 校验不过绝不改名成正式模型，不留半截冒充完成。
 */
object LamaModelStore {
    const val MIN_MODEL_BYTES = 1024L * 1024
    const val MAX_MODEL_BYTES = 600L * 1024 * 1024
    private const val META_NAME = "lama-model.meta"
    private val downloading = mutableSetOf<String>()

    fun dir(ctx: Context): File =
        File(ctx.filesDir, "lama-model").apply { mkdirs() }

    fun modelFileIn(dir: File): File? =
        dir.listFiles { f ->
            f.isFile && f.name.lowercase().endsWith(".tflite")
        }?.maxByOrNull { it.lastModified() }

    /** .tflite 格式头：偏移 4 处是 TFL3；大小在合理区间。 */
    fun isTflite(f: File): Boolean = try {
        if (!f.isFile || f.length() !in
            MIN_MODEL_BYTES..MAX_MODEL_BYTES) false
        else f.inputStream().use { input ->
            val head = ByteArray(8)
            input.read(head) == 8 &&
                head.copyOfRange(4, 8)
                    .contentEquals("TFL3".toByteArray())
        }
    } catch (_: Exception) { false }

    fun sha256(f: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }
    }

    private fun readMeta(dir: File): Map<String, String> = try {
        File(dir, META_NAME).takeIf { it.isFile }
            ?.readLines()?.mapNotNull { line ->
                val i = line.indexOf('=')
                if (i <= 0) null
                else line.substring(0, i) to line.substring(i + 1)
            }?.toMap() ?: emptyMap()
    } catch (_: Exception) { emptyMap() }

    private fun writeMeta(dir: File, source: String,
                          sha: String, size: Long, name: String) {
        try {
            File(dir, META_NAME).writeText(
                "source=$source\nsha256=$sha\nsize=$size\nname=$name\n")
        } catch (_: Exception) { }
    }

    /**
     * 状态（不每次重算 209MB 的哈希：下载/导入时已校验并记
     * 录，状态只核文件在不在、格式头、大小与记录对不对；
     * 要全量复核走 [verifyNow]）。
     */
    fun statusIn(dir: File): LamaModelStatus {
        val f = modelFileIn(dir)
            ?: return LamaModelStatus(LamaModelState.MISSING,
                null, 0, "",
                "还没下载本地修复模型。说「下载修复模型」下" +
                    "完整版（约209MB，一次下载离线用），或自备" +
                    "模型文件导入；没模型时去水印/去贴纸先用" +
                    "简单填充，复杂背景效果有限")
        if (!isTflite(f)) return LamaModelStatus(
            LamaModelState.CORRUPT, f, f.length(), "",
            "修复模型文件坏了或不是 .tflite 模型（" + f.name +
                "，" + sizeText(f.length()) +
                "），用不了。说「删除修复模型」删掉再重新" +
                "下载或导入；现在先用简单填充")
        val meta = readMeta(dir)
        val metaSha = meta["sha256"].orEmpty()
        val metaSize = meta["size"]?.toLongOrNull()
        return if (metaSha.length == 64 && metaSize == f.length())
            LamaModelStatus(LamaModelState.READY_VERIFIED, f,
                f.length(), metaSha,
                "本地修复模型已就绪：" + f.name + "（" +
                    sizeText(f.length()) +
                    "，下载/导入时已校验完整），去水印/去贴纸/" +
                    "框选消除会优先用它，离线能跑")
        else LamaModelStatus(LamaModelState.READY_UNVERIFIED, f,
            f.length(), "",
            "有修复模型文件：" + f.name + "（" +
                sizeText(f.length()) +
                "），但没有校验记录（可能是手动放进来的）。" +
                "能试着用，效果不对就删掉重新导入校验")
    }

    fun status(ctx: Context): LamaModelStatus = statusIn(dir(ctx))

    /** 全量复核：重算 SHA-256 与记录/目录规格比对。 */
    fun verifyNowIn(dir: File): String {
        val st = statusIn(dir)
        val f = st.file ?: return st.plainText
        if (!isTflite(f)) return st.plainText
        val sha = try { sha256(f) } catch (_: Exception) {
            return "校验时读不了模型文件，先用简单填充"
        }
        val spec = LamaModelCatalog.downloadable
            .firstOrNull { it.fileName == f.name }
        return when {
            spec != null && sha == spec.sha256 &&
                f.length() == spec.sizeBytes ->
                "校验通过：和公开来源记录的大小与 SHA-256 " +
                    "完全一致，模型完整"
            spec != null ->
                "校验没通过：文件和公开来源记录对不上，" +
                    "可能下坏了。删掉重新下载；现在先用简单填充"
            st.sha256.isNotEmpty() && sha == st.sha256 ->
                "校验通过：和导入时记录的 SHA-256 一致，模型完整"
            st.sha256.isNotEmpty() ->
                "校验没通过：文件和导入时记录对不上，可能" +
                    "损坏。删掉重新导入；现在先用简单填充"
            else -> {
                writeMeta(dir, "verify", sha, f.length(), f.name)
                "已算好校验值并记录（SHA-256 " +
                    sha.take(12) + "…），以后能核对有没有损坏"
            }
        }
    }

    fun sizeText(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(
            java.util.Locale.US, "%.1fGB", bytes / 1073741824.0)
        bytes >= 1024L * 1024 -> String.format(
            java.util.Locale.US, "%.0fMB", bytes / 1048576.0)
        else -> (bytes / 1024).toString() + "KB"
    }

    private fun moveAtomic(part: File, dest: File): Boolean = try {
        try {
            Files.move(part.toPath(), dest.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(part.toPath(), dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING)
        }
        true
    } catch (_: Exception) { false }

    /** 校验 .part 并转正；返回通俗结果，失败删坏文件不冒充。 */
    private fun finishPart(dir: File, part: File, destName: String,
                           source: String,
                           expectSize: Long?,
                           expectSha: String?): String {
        if (expectSize != null && part.length() != expectSize) {
            return "失败：文件大小对不上（下了" +
                sizeText(part.length()) + "，应该是" +
                sizeText(expectSize) +
                "），没启用。再下一次会接着下"
        }
        if (!isTflite(part)) {
            part.delete()
            return "失败：这不是 .tflite 模型文件或已损坏，" +
                "没启用。确认是 LaMa 的 .tflite 模型再导入"
        }
        val sha = try { sha256(part) } catch (_: Exception) {
            return "失败：校验时读不了文件，没启用，再试一次"
        }
        if (expectSha != null && sha != expectSha) {
            part.delete()
            return "失败：校验值对不上，文件可能下坏或被换过，" +
                "已删掉没启用。重新下载一次"
        }
        val dest = File(dir, destName)
        // 旧模型先留着，新文件转正成功后清掉其它 .tflite，
        // 不出现两个模型不知道用哪个
        if (!moveAtomic(part, dest))
            return "失败：存不进应用目录，没启用"
        dir.listFiles { f ->
            f.isFile && f.name.lowercase().endsWith(".tflite") &&
                f.name != dest.name
        }?.forEach { it.delete() }
        writeMeta(dir, source, sha, dest.length(), dest.name)
        return "成功：修复模型已就绪（" + dest.name + "，" +
            sizeText(dest.length()) +
            "，已校验完整），去水印/去贴纸/框选消除会优先用它"
    }

    /**
     * 下载（同步阻塞，调用方放后台线程）：断点续传、超大小
     * 立停、大小+SHA-256 双校验。失败明说，不留假完成。
     */
    fun downloadBlocking(ctx: Context, spec: LamaModelSpec,
                         onProgress: (Int) -> Unit = {}): String {
        synchronized(downloading) {
            if (!downloading.add(spec.fileName))
                return "正在下载这个模型，等它下完"
        }
        try {
            val dir = dir(ctx)
            val st = statusIn(dir)
            if (st.state == LamaModelState.READY_VERIFIED &&
                st.file?.name == spec.fileName)
                return "已经下好了，不用重复下载：" + st.plainText
            val part = File(dir, spec.fileName + ".part")
            val existing = if (part.exists() &&
                part.length() in 1 until spec.sizeBytes)
                part.length() else 0L
            return try {
                val client = SharedHttp.client(
                    connectSec = 20, readSec = 60)
                val req = Request.Builder().url(spec.url)
                if (existing > 0)
                    req.header("Range", "bytes=$existing-")
                client.newCall(req.build()).execute().use { r ->
                    if (!r.isSuccessful)
                        return@use "失败：下载源返回 " + r.code +
                            "，没下成。过会儿再说「下载修复模型」" +
                            "；现在先用简单填充"
                    val body = r.body
                        ?: return@use "失败：下载源没给文件，" +
                            "没下成；现在先用简单填充"
                    val resume = existing > 0 && r.code == 206
                    var done = if (resume) existing else 0L
                    var lastPct = -1
                    FileOutputStream(part, resume).use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(256 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                done += n
                                if (done > spec.sizeBytes) break
                                out.write(buf, 0, n)
                                val pct = (done * 100 /
                                    spec.sizeBytes).toInt()
                                    .coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                    when {
                        done > spec.sizeBytes -> {
                            part.delete()
                            "失败：下载到的文件比记录大，已删掉" +
                                "没启用，重新下载一次"
                        }
                        done != spec.sizeBytes ->
                            "失败：下载中断（下了约" +
                                (done * 100 / spec.sizeBytes) +
                                "%），再说一次「下载修复模型」" +
                                "会接着下；现在先用简单填充"
                        else -> finishPart(dir, part, spec.fileName,
                            "download", spec.sizeBytes, spec.sha256)
                    }
                }
            } catch (e: Exception) {
                AppLog.log("LaMa模型", "下载失败：" +
                    e.javaClass.simpleName)
                "失败：网络中断，再说一次「下载修复模型」会" +
                    "接着下；现在先用简单填充"
            }
        } finally {
            synchronized(downloading) {
                downloading.remove(spec.fileName)
            }
        }
    }

    /** 自备模型导入（文件）：复制+格式/大小校验+记 SHA-256。 */
    fun importFromIn(dir: File, src: File): String {
        if (!src.isFile) return "失败：找不到这个模型文件：" +
            src.name
        if (src.length() !in MIN_MODEL_BYTES..MAX_MODEL_BYTES)
            return "失败：文件大小不对（" +
                sizeText(src.length()) +
                "），LaMa 模型一般几十到两百多 MB，确认选对" +
                "文件再导入"
        dir.mkdirs()
        val destName = src.name.lowercase()
            .takeIf { it.endsWith(".tflite") }
            ?.let { src.name } ?: (src.name + ".tflite")
        val part = File(dir, destName + ".part")
        return try {
            src.inputStream().use { input ->
                FileOutputStream(part).use { out ->
                    input.copyTo(out)
                    out.flush()
                    runCatching { out.fd.sync() }
                }
            }
            finishPart(dir, part, destName, "import", null, null)
        } catch (_: Exception) {
            part.delete()
            "失败：导入时读不了文件，没启用，再试一次"
        }
    }

    fun importFrom(ctx: Context, src: File): String =
        importFromIn(dir(ctx), src)

    /** 自备模型导入（界面选文件给的流）：限大小，防写满。 */
    fun importFromStreamIn(dir: File, input: InputStream,
                           displayName: String): String {
        dir.mkdirs()
        val safe = displayName.substringAfterLast('/')
            .ifBlank { "lama-import.tflite" }
        val destName = if (safe.lowercase().endsWith(".tflite"))
            safe else "$safe.tflite"
        val part = File(dir, destName + ".part")
        return try {
            var total = 0L
            FileOutputStream(part).use { out ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_MODEL_BYTES) break
                    out.write(buf, 0, n)
                }
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (total > MAX_MODEL_BYTES) {
                part.delete()
                "失败：文件太大（超过" +
                    sizeText(MAX_MODEL_BYTES) +
                    "），不像 LaMa 模型，没导入"
            } else finishPart(dir, part, destName, "import",
                null, null)
        } catch (_: Exception) {
            part.delete()
            "失败：导入时读不了文件，没启用，再试一次"
        }
    }

    fun deleteIn(dir: File): String {
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.lowercase()
                    .endsWith(".tflite") ||
                    f.name.endsWith(".part") ||
                    f.name == META_NAME)) {
                if (f.delete()) removed++
            }
        }
        return if (removed > 0)
            "修复模型已删掉，腾出的空间已释放。之后去水印/" +
                "去贴纸先用简单填充，想用再说「下载修复模型」"
        else "本来就没有修复模型，不用删"
    }

    fun delete(ctx: Context): String = deleteIn(dir(ctx))
}

/* ---------------- 蒙版与像素纯逻辑 ---------------- */

/** 修复蒙版：true=要消除填补的像素。 */
class LamaMask(val width: Int, val height: Int,
               val cells: BooleanArray) {
    fun isEmpty(): Boolean = cells.none { it }
    fun areaRatio(): Double =
        if (cells.isEmpty()) 0.0
        else cells.count { it }.toDouble() / cells.size

    /** 边界框 [left,top,right,bottom)，空蒙版返回 null。 */
    fun bbox(): IntArray? {
        var l = width; var t = height; var r = -1; var b = -1
        for (y in 0 until height) for (x in 0 until width) {
            if (!cells[y * width + x]) continue
            if (x < l) l = x
            if (y < t) t = y
            if (x + 1 > r) r = x + 1
            if (y + 1 > b) b = y + 1
        }
        return if (r < 0) null else intArrayOf(l, t, r, b)
    }

    /** 向外扩 radius 像素（贴纸/水印边缘一起盖住）。 */
    fun dilate(radius: Int): LamaMask {
        if (radius <= 0) return LamaMask(width, height,
            cells.copyOf())
        val out = BooleanArray(cells.size)
        for (y in 0 until height) for (x in 0 until width) {
            if (!cells[y * width + x]) continue
            for (dy in -radius..radius)
                for (dx in -radius..radius) {
                    val nx = x + dx; val ny = y + dy
                    if (nx in 0 until width &&
                        ny in 0 until height)
                        out[ny * width + nx] = true
                }
        }
        return LamaMask(width, height, out)
    }

    companion object {
        fun fromRegion(width: Int, height: Int, left: Int,
                       top: Int, right: Int, bottom: Int): LamaMask {
            val cells = BooleanArray(max(0, width * height))
            val l = left.coerceIn(0, width)
            val t = top.coerceIn(0, height)
            val r = right.coerceIn(l, width)
            val b = bottom.coerceIn(t, height)
            for (y in t until b) for (x in l until r)
                cells[y * width + x] = true
            return LamaMask(width, height, cells)
        }
    }
}

/** 手拉框纯逻辑：归一化坐标（0..1）与像素区互转。 */
object LamaBoxLogic {
    /** 任意方向拖拽 → [l,t,r,b] 归一化并钳制；太小返回 null。 */
    fun normalize(x1: Float, y1: Float, x2: Float,
                  y2: Float): FloatArray? {
        val l = min(x1, x2).coerceIn(0f, 1f)
        val r = max(x1, x2).coerceIn(0f, 1f)
        val t = min(y1, y2).coerceIn(0f, 1f)
        val b = max(y1, y2).coerceIn(0f, 1f)
        if (r - l < 0.02f || b - t < 0.02f) return null
        return floatArrayOf(l, t, r, b)
    }

    /** 归一化框 → 像素区 [l,t,r,b)，至少 1 像素。 */
    fun toPixels(box: FloatArray, width: Int,
                 height: Int): IntArray {
        val l = (box[0] * width).toInt().coerceIn(0, width - 1)
        val t = (box[1] * height).toInt().coerceIn(0, height - 1)
        val r = (box[2] * width).toInt().coerceIn(l + 1, width)
        val b = (box[3] * height).toInt().coerceIn(t + 1, height)
        return intArrayOf(l, t, r, b)
    }
}

object LamaTensorLogic {
    const val MODEL_SIZE = 512

    /** 蒙版周围带上下文裁正方形：边长约蒙版 2 倍，钳进图内。 */
    fun cropSquare(mask: LamaMask): IntArray {
        val w = mask.width; val h = mask.height
        val bb = mask.bbox() ?: return intArrayOf(0, 0,
            min(w, h).coerceAtLeast(1))
        val bw = bb[2] - bb[0]; val bh = bb[3] - bb[1]
        var side = max(bw, bh) * 2
        side = side.coerceIn(min(128, min(w, h)), min(w, h))
        side = max(side, min(max(bw, bh), min(w, h)))
        val cx = (bb[0] + bb[2]) / 2; val cy = (bb[1] + bb[3]) / 2
        val l = (cx - side / 2).coerceIn(0, max(0, w - side))
        val t = (cy - side / 2).coerceIn(0, max(0, h - side))
        return intArrayOf(l, t, side)
    }

    /** 双线性缩放 ARGB 像素（裁剪区→模型尺寸、结果→原尺寸）。 */
    fun resizePixels(pixels: IntArray, w: Int, h: Int,
                     nw: Int, nh: Int): IntArray {
        if (w == nw && h == nh) return pixels.copyOf()
        val out = IntArray(nw * nh)
        for (y in 0 until nh) {
            val sy = (y + 0.5) * h / nh - 0.5
            val y0 = sy.toInt().coerceIn(0, h - 1)
            val y1 = min(y0 + 1, h - 1)
            val fy = (sy - y0).coerceIn(0.0, 1.0)
            for (x in 0 until nw) {
                val sx = (x + 0.5) * w / nw - 0.5
                val x0 = sx.toInt().coerceIn(0, w - 1)
                val x1 = min(x0 + 1, w - 1)
                val fx = (sx - x0).coerceIn(0.0, 1.0)
                fun ch(shift: Int): Int {
                    fun v(px: Int, py: Int) =
                        (pixels[py * w + px] shr shift) and 0xFF
                    val top = v(x0, y0) * (1 - fx) + v(x1, y0) * fx
                    val bot = v(x0, y1) * (1 - fx) + v(x1, y1) * fx
                    return (top * (1 - fy) + bot * fy)
                        .roundToInt().coerceIn(0, 255)
                }
                out[y * nw + x] = (0xFF shl 24) or
                    (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
            }
        }
        return out
    }

    /** 蒙版缩放：任一源像素命中就命中，不把小蒙版缩没。 */
    fun resizeMask(mask: LamaMask, nw: Int, nh: Int): LamaMask {
        if (mask.width == nw && mask.height == nh)
            return LamaMask(nw, nh, mask.cells.copyOf())
        val out = BooleanArray(nw * nh)
        for (y in 0 until nh) for (x in 0 until nw) {
            val sx0 = x * mask.width / nw
            val sx1 = max(sx0 + 1, (x + 1) * mask.width / nw)
            val sy0 = y * mask.height / nh
            val sy1 = max(sy0 + 1, (y + 1) * mask.height / nh)
            var hit = false
            outer@ for (sy in sy0 until min(sy1, mask.height)) {
                for (sx in sx0 until min(sx1, mask.width)) {
                    if (mask.cells[sy * mask.width + sx]) {
                        hit = true; break@outer
                    }
                }
            }
            out[y * nw + x] = hit
        }
        return LamaMask(nw, nh, out)
    }

    fun cropPixels(pixels: IntArray, w: Int, left: Int,
                   top: Int, side: Int): IntArray {
        val out = IntArray(side * side)
        for (y in 0 until side)
            System.arraycopy(pixels, (top + y) * w + left,
                out, y * side, side)
        return out
    }

    fun cropMask(mask: LamaMask, left: Int, top: Int,
                 side: Int): LamaMask {
        val cells = BooleanArray(side * side)
        for (y in 0 until side)
            System.arraycopy(mask.cells,
                (top + y) * mask.width + left,
                cells, y * side, side)
        return LamaMask(side, side, cells)
    }

    enum class Layout { NHWC4, NCHW4, NHWC3_MASK, NCHW3_MASK }

    /**
     * 打包模型输入（float，图 0..1、蒙版 1=要填）。
     * NHWC4/NCHW4 返回 1 份四通道；双输入返回 [图, 蒙版]，
     * 顺序由调用方按模型输入顺序调换。
     */
    fun packFloat(pixels: IntArray, mask: LamaMask,
                  layout: Layout): List<FloatArray> {
        val n = mask.width * mask.height
        fun r(i: Int) = ((pixels[i] shr 16) and 0xFF) / 255f
        fun g(i: Int) = ((pixels[i] shr 8) and 0xFF) / 255f
        fun b(i: Int) = (pixels[i] and 0xFF) / 255f
        fun m(i: Int) = if (mask.cells[i]) 1f else 0f
        return when (layout) {
            Layout.NHWC4 -> listOf(FloatArray(n * 4).also { a ->
                for (i in 0 until n) {
                    a[i * 4] = r(i); a[i * 4 + 1] = g(i)
                    a[i * 4 + 2] = b(i); a[i * 4 + 3] = m(i)
                }
            })
            Layout.NCHW4 -> listOf(FloatArray(n * 4).also { a ->
                for (i in 0 until n) {
                    a[i] = r(i); a[n + i] = g(i)
                    a[2 * n + i] = b(i); a[3 * n + i] = m(i)
                }
            })
            Layout.NHWC3_MASK -> listOf(
                FloatArray(n * 3).also { a ->
                    for (i in 0 until n) {
                        a[i * 3] = r(i); a[i * 3 + 1] = g(i)
                        a[i * 3 + 2] = b(i)
                    }
                },
                FloatArray(n) { m(it) })
            Layout.NCHW3_MASK -> listOf(
                FloatArray(n * 3).also { a ->
                    for (i in 0 until n) {
                        a[i] = r(i); a[n + i] = g(i)
                        a[2 * n + i] = b(i)
                    }
                },
                FloatArray(n) { m(it) })
        }
    }

    /**
     * 解包模型输出 → ARGB。输出值域自动判：最大值 >1.5 按
     * 0..255，否则按 0..1（两种 LaMa 导出都见过，不猜死）。
     */
    fun unpackFloat(values: FloatArray, size: Int,
                    nchw: Boolean): IntArray {
        val n = size * size
        val maxV = values.maxOrNull() ?: 0f
        val scale = if (maxV > 1.5f) 1f else 255f
        fun ch(v: Float) = (v * scale).roundToInt()
            .coerceIn(0, 255)
        val out = IntArray(n)
        for (i in 0 until n) {
            val r: Float; val g: Float; val b: Float
            if (nchw) {
                r = values[i]; g = values[n + i]
                b = values[2 * n + i]
            } else {
                r = values[i * 3]; g = values[i * 3 + 1]
                b = values[i * 3 + 2]
            }
            out[i] = (0xFF shl 24) or (ch(r) shl 16) or
                (ch(g) shl 8) or ch(b)
        }
        return out
    }

    /**
     * 合成：只换蒙版内像素，边缘 2 像素羽化过渡，蒙版外
     * 原图一像素不动（模型输出整图不能直接交，防色偏毁图）。
     */
    fun composite(original: IntArray, filled: IntArray,
                  mask: LamaMask): IntArray {
        val out = original.copyOf()
        val ring1 = mask.dilate(1)
        val ring2 = mask.dilate(2)
        for (i in out.indices) {
            val alpha = when {
                mask.cells[i] -> 1.0
                ring1.cells[i] -> 0.6
                ring2.cells[i] -> 0.3
                else -> 0.0
            }
            if (alpha == 0.0) continue
            if (alpha == 1.0) {
                out[i] = filled[i]; continue
            }
            fun blend(shift: Int): Int {
                val o = (original[i] shr shift) and 0xFF
                val f = (filled[i] shr shift) and 0xFF
                return (o * (1 - alpha) + f * alpha)
                    .roundToInt().coerceIn(0, 255)
            }
            out[i] = (0xFF shl 24) or (blend(16) shl 16) or
                (blend(8) shl 8) or blend(0)
        }
        return out
    }
}

/* ---------------- 引擎接口与降级编排 ---------------- */

sealed class LamaResult {
    data class Done(val pixels: IntArray, val note: String) :
        LamaResult()
    /** 没模型/没推理库：不是失败，是还没准备好，明说怎么办。 */
    data class Unavailable(val reason: String) : LamaResult()
    data class Failed(val reason: String) : LamaResult()
}

interface LamaEngine {
    fun inpaint(pixels: IntArray, width: Int, height: Int,
                mask: LamaMask): LamaResult
}

/**
 * 降级编排（纯逻辑可测）：先 LaMa，成不了回退现有本地
 * 填充；两边都成不了返回 null+两边原因，绝不假报成功。
 */
object LamaFallback {
    data class Outcome(val pixels: IntArray?, val note: String,
                       val usedLama: Boolean)

    fun repair(pixels: IntArray, width: Int, height: Int,
               mask: LamaMask, engine: LamaEngine?,
               unavailableReason: String,
               fallback: () -> IntArray?,
               fallbackLabel: String): Outcome {
        val lamaNote: String
        if (engine == null) {
            lamaNote = unavailableReason
        } else {
            when (val r = engine.inpaint(pixels, width, height,
                mask)) {
                is LamaResult.Done ->
                    return Outcome(r.pixels, r.note, true)
                is LamaResult.Unavailable -> lamaNote = r.reason
                is LamaResult.Failed -> lamaNote = r.reason
            }
        }
        val fb = try { fallback() } catch (_: Exception) { null }
        return if (fb != null) Outcome(fb,
            lamaNote + "；已改用" + fallbackLabel, false)
        else Outcome(null,
            lamaNote + "；" + fallbackLabel + "也做不了这处", false)
    }
}
