package com.xlm.aperiolite.tools

import android.content.Context
import android.graphics.Bitmap
import android.os.Environment
import android.provider.MediaStore
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.SessionScope
import com.xlm.aperiolite.data.LogRedact
import com.xlm.aperiolite.local.LamaBoxLogic
import com.xlm.aperiolite.local.LamaEngines
import com.xlm.aperiolite.local.LamaFallback
import com.xlm.aperiolite.local.LamaMask
import com.xlm.aperiolite.local.LamaModelCatalog
import com.xlm.aperiolite.local.LamaModelStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * LaMa 本地修复接线（2026-12-22）：去水印/去贴纸/框选消除
 * 优先 LaMa，成不了（没模型/下载失败/推理失败/检出色块）
 * 回退现有本地扩散填充并通俗说明原因；扩散也做不了的
 * （大面积/画面中间）明说，不拿色块凑数、不假报成功。
 * 模型管理工具：下载/导入/删除/状态/校验，说人话直达。
 */

/**
 * 手拉框暂存：框选界面选好的区域（归一化坐标）放这里，
 * 随后说去水印/去贴纸优先按框选区修；5 分钟过期、用完即清。
 */
object LamaMaskHolder {
    private const val FRESH_MS = 5 * 60_000L
    @Volatile private var box: FloatArray? = null
    @Volatile private var at: Long = 0L

    init {
        SessionScope.register("LamaMaskHolder") { clear() }
    }

    @Synchronized
    fun set(normalizedBox: FloatArray) {
        box = normalizedBox.copyOf()
        at = System.currentTimeMillis()
    }

    @Synchronized
    fun hasFresh(now: Long = System.currentTimeMillis()): Boolean =
        box != null && now - at in 0..FRESH_MS

    /** 取走框选区并换算成像素区域；没有/过期返回 null。 */
    @Synchronized
    fun consumeRegion(width: Int, height: Int,
                      now: Long = System.currentTimeMillis()):
        WatermarkLogic.Region? {
        val b = box; val t = at
        box = null; at = 0L
        if (b == null || now - t !in 0..FRESH_MS) return null
        val px = LamaBoxLogic.toPixels(b, width, height)
        return WatermarkLogic.Region(px[0], px[1], px[2], px[3],
            "框选区域", false)
    }

    @Synchronized
    fun clear() { box = null; at = 0L }
}

/** 只试 LaMa：成功给像素+说明，失败像素为 null+通俗原因。 */
internal data class LamaAttempt(val pixels: IntArray?,
                               val note: String)

internal fun tryLamaRepair(ctx: Context, pixels: IntArray,
                           width: Int, height: Int,
                           region: WatermarkLogic.Region):
    LamaAttempt {
    val mask = LamaMask.fromRegion(width, height, region.left,
        region.top, region.right, region.bottom)
    val (engine, reason) = LamaEngines.create(ctx)
    if (engine == null) return LamaAttempt(null, reason)
    val outcome = LamaFallback.repair(pixels, width, height,
        mask, engine, reason,
        fallback = { null }, fallbackLabel = "简单填充")
    val out = outcome.pixels
        ?: return LamaAttempt(null, outcome.note
            .removeSuffix("；简单填充也做不了这处"))
    // 色块自检同扩散填充：填坏丢弃，不把色块图交出去
    if (WatermarkLogic.hasBlockArtifact(pixels, out, width,
            height, region))
        return LamaAttempt(null,
            "LaMa 修复检出色块异常，已丢弃这份结果")
    return LamaAttempt(out, outcome.note)
}

/**
 * LaMa 优先、扩散填充兜底的统一修复入口。
 * 返回像素（null=两边都做不了）+逐项说明+是否用了 LaMa。
 */
internal fun repairWithLamaFallback(
    ctx: Context, pixels: IntArray, width: Int, height: Int,
    region: WatermarkLogic.Region
): Triple<IntArray?, String, Boolean> {
    val mask = LamaMask.fromRegion(width, height, region.left,
        region.top, region.right, region.bottom)
    val (engine, reason) = LamaEngines.create(ctx)
    val verdict = WatermarkLogic.assessInpaint(
        region, width, height)
    val outcome = LamaFallback.repair(pixels, width, height,
        mask, engine, reason,
        fallback = {
            if (!verdict.allowed) null
            else WatermarkLogic.repairChecked(
                pixels, width, height, region)
        },
        fallbackLabel = if (verdict.allowed)
            "简单填充（按周围颜色补，复杂背景可能略糊）"
        else "简单填充（" + verdict.reason + "）")
    val out = outcome.pixels
        ?: return Triple(null, outcome.note, false)
    if (outcome.usedLama &&
        WatermarkLogic.hasBlockArtifact(pixels, out, width,
            height, region)) {
        // LaMa 填坏：再试扩散填充，说明里讲清两步
        val fb = if (verdict.allowed)
            WatermarkLogic.repairChecked(
                pixels, width, height, region) else null
        return if (fb != null) Triple(fb,
            "LaMa 修复检出色块异常已丢弃；已改用简单填充" +
                "（按周围颜色补，复杂背景可能略糊）", false)
        else Triple(null,
            "LaMa 修复检出色块异常已丢弃；简单填充也做不了" +
                "这处（" + verdict.reason + "）", false)
    }
    return Triple(out, outcome.note, outcome.usedLama)
}

/** 框选界面用：对位图框选区修复（LaMa→扩散），不保存。 */
fun repairBitmapRegion(ctx: Context, bmp: Bitmap,
                       region: WatermarkLogic.Region):
    Pair<Bitmap?, String> {
    val w = bmp.width; val h = bmp.height
    val pixels = IntArray(w * h)
    bmp.getPixels(pixels, 0, w, 0, 0, w, h)
    val (out, note, _) = repairWithLamaFallback(
        ctx, pixels, w, h, region)
    if (out == null) return null to
        (note + "。未保存、原图没动")
    val outBmp = Bitmap.createBitmap(w, h,
        Bitmap.Config.ARGB_8888)
    outBmp.setPixels(out, 0, w, 0, 0, w, h)
    return outBmp to note
}

/** 保存操作的机器可判定结果，UI 不依赖提示文案判断成功。 */
data class LamaSaveResult(val success: Boolean, val message: String)

/** 框选界面用：保存修复结果到相册 Aperio 并回读核对。 */
fun saveLamaResult(ctx: Context, bmp: Bitmap): LamaSaveResult {
    val out = ByteArrayOutputStream()
    if (!bmp.compress(Bitmap.CompressFormat.JPEG, 92, out) ||
        out.size() == 0)
        return LamaSaveResult(false, "保存失败：图片生成不出来，未保存到相册（原图没动）")
    val name = "框选消除-" + SimpleDateFormat("MMdd-HHmmss",
        Locale.CHINA).format(Date()) + ".jpg"
    val saved = saveBytesPublic(ctx,
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        Environment.DIRECTORY_PICTURES, "Aperio", name,
        "image/jpeg", out.toByteArray())
        ?: return LamaSaveResult(false, "保存失败，未保存到相册（原图没动）")
    return LamaSaveResult(true, "已保存：" + saved.name + "（" +
        (saved.size / 1024) + "KB），在相册 Aperio 文件夹，" +
        "已回读核对；原图保留没动")
}

/* ---------------- 模型管理工具 ---------------- */

object LamaModelLogic {
    enum class Action { STATUS, DOWNLOAD, DELETE, IMPORT, VERIFY }

    private val conceptWords = listOf(
        "怎么", "如何", "为什么", "教程", "什么意思", "是什么",
        "原理", "区别")
    private val modelWords = listOf(
        "修复模型", "lama模型", "LaMa模型", "本地修复模型",
        "消除模型", "去水印模型", "修复的模型")

    /** 是不是在管 LaMa 模型（下载/删除/导入/状态/校验）。 */
    fun isRequest(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 300) return false
        if (conceptWords.any { it in s }) return false
        if (modelWords.any { it in s.lowercase() ||
                it in s }) return true
        return listOf("下载lama", "删除lama", "导入lama",
            "lama下载", "lama删除", "lama导入")
            .any { it in s.lowercase() }
    }

    fun parseAction(text: String): Action {
        val s = text
        return when {
            listOf("删", "移除", "卸载", "清掉").any { it in s } ->
                Action.DELETE
            listOf("导入", "自备", "我有模型", "装模型",
                "添加模型").any { it in s } -> Action.IMPORT
            listOf("校验", "检查完整", "核对").any { it in s } ->
                Action.VERIFY
            listOf("下载", "下模型", "装上", "获取").any { it in s } ->
                Action.DOWNLOAD
            else -> Action.STATUS
        }
    }
}

/** 在下载/图片目录找用户自备的 .tflite（优先名字带 lama）。 */
private fun findImportCandidate(): File? {
    val roots = listOf(
        Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS),
        Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_PICTURES),
        Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DCIM))
    val found = mutableListOf<File>()
    fun scan(dir: File, depth: Int) {
        val kids = dir.listFiles() ?: return
        kids.forEach { f ->
            when {
                f.isFile && f.name.lowercase()
                    .endsWith(".tflite") -> found += f
                f.isDirectory && depth < 2 -> scan(f, depth + 1)
            }
        }
    }
    roots.forEach { scan(it, 0) }
    return found.sortedWith(
        compareByDescending<File> {
            "lama" in it.name.lowercase()
        }.thenByDescending { it.lastModified() })
        .firstOrNull()
}

private class LamaModelTool : Tool {
    override val name = "本地修复模型"
    override val nameEn = "lama_model"
    override val description =
        "管理 LaMa 本地修复模型（去水印/去贴纸/框选消除用，" +
            "手机本机跑不上传）。用户说下载修复模型/导入修复" +
            "模型/删除修复模型/修复模型状态/校验修复模型时" +
            "必须调用，不要说没有工具。下载的是约209MB完整版" +
            "（一次下载离线用，下载前体积已在说明里）；" +
            "自备 .tflite 放下载文件夹可导入校验"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"完整指令，如「下载修复模型」或「删除修复模型」"}},"required":["text"]}"""
    override val risk = Risk.CONFIRM

    override fun match(text: String): Boolean {
        if (!LamaModelLogic.isRequest(text)) return false
        // 删除说法带否定词也算指令（不要修复模型了），
        // 其余过否定闸门（疑问交模型，不硬拦）
        if (LamaModelLogic.parseAction(text) ==
            LamaModelLogic.Action.DELETE) return true
        if (DirectRouter.isNegated(text)) return false
        return true
    }

    override fun describe(text: String) =
        "本地修复模型管理：" + LogRedact.redact(text).take(120)

    override fun run(ctx: Context, text: String): ToolResult {
        return try {
            when (LamaModelLogic.parseAction(text)) {
                LamaModelLogic.Action.STATUS -> {
                    val st = LamaModelStore.status(ctx)
                    ToolResult(true, st.plainText + "。" +
                        LamaModelCatalog.INT8_NOTE)
                }
                LamaModelLogic.Action.DOWNLOAD -> {
                    val spec = LamaModelCatalog.verifiedFp32
                    val r = LamaModelStore.downloadBlocking(
                        ctx, spec)
                    ToolResult(r.startsWith("成功") ||
                        r.startsWith("已经"), r + "。" +
                        LamaModelCatalog.INT8_NOTE)
                }
                LamaModelLogic.Action.DELETE -> ToolResult(true,
                    LamaModelStore.delete(ctx))
                LamaModelLogic.Action.VERIFY -> ToolResult(true,
                    LamaModelStore.verifyNowIn(
                        LamaModelStore.dir(ctx)))
                LamaModelLogic.Action.IMPORT -> {
                    val src = findImportCandidate()
                        ?: return ToolResult(false,
                            "没在「下载/图片」文件夹找到 " +
                                ".tflite 模型文件。把你的 LaMa " +
                                "模型文件（.tflite）放进手机" +
                                "「下载」文件夹，再说「导入" +
                                "修复模型」；或在框选修复界面" +
                                "点导入选文件")
                    val r = LamaModelStore.importFrom(ctx, src)
                    ToolResult(r.startsWith("成功"),
                        "找到 " + src.name + "。" + r)
                }
            }
        } catch (_: OutOfMemoryError) {
            ToolResult(false, "内存不够，模型管理没做成，再试一次")
        } catch (_: Exception) {
            ToolResult(false,
                "修复模型管理失败，没改动现有模型，再试一次")
        }
    }
}

internal fun lamaModelTool(): Tool = LamaModelTool()
