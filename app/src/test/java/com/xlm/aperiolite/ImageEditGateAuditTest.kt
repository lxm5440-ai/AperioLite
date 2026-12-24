package com.xlm.aperiolite

import android.os.Environment
import android.provider.MediaStore
import com.xlm.aperiolite.core.ArgGapFill
import com.xlm.aperiolite.core.RepeatRunGuard
import com.xlm.aperiolite.core.TurnMaterial
import com.xlm.aperiolite.tools.DraftStage
import com.xlm.aperiolite.tools.EditDraft
import com.xlm.aperiolite.tools.EditSessionStore
import com.xlm.aperiolite.tools.ImageEditLogic
import com.xlm.aperiolite.tools.ImageEditTools
import com.xlm.aperiolite.tools.ScreenshotBarDetector
import com.xlm.aperiolite.tools.WatermarkLogic
import com.xlm.aperiolite.tools.saveBytesPublic
import com.xlm.aperiolite.tools.toolFromModelCall
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 修图闸门/空参/防重复穷尽审计（2026-12-22 本地攒批）：
 * 补 WatermarkRefusalTest / ImageEditEnhanceTest /
 * ApRouteRegressionTest 没盖的边界——闸门精确阈值、四角
 * 与四条、贴纸+水印组合一拒一放、色块检测 85% 临界、
 * 固定栏单边/过薄/恰到上限、模型空参各种空形状、90 秒
 * 防重复恰到窗与长内容误拦、保存空值不毁旧草稿。
 * 纯逻辑 + Robolectric Context（只验空字节在碰相册前
 * 就被拦，不真写相册）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImageEditGateAuditTest {

    private fun argb(r: Int, g: Int, b: Int) =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /* ---------- 1) 修复闸门精确边界 ---------- */

    @Test fun gateExactThresholds() {
        // 恰好 4% 面积 + 恰好 20% 高：放行（> 才拒）
        val exact = WatermarkLogic.Region(
            0, 800, 200, 1000, "左下角", false)
        val v = WatermarkLogic.assessInpaint(exact, 1000, 1000)
        assertTrue(v.allowed)
        assertEquals(0.04, v.areaRatio, 1e-9)
        // 高 1 像素：面积 4.02% 拒绝，理由说面积
        val over = WatermarkLogic.assessInpaint(
            WatermarkLogic.Region(0, 799, 200, 1000, "左下角",
                false), 1000, 1000)
        assertFalse(over.allowed)
        assertTrue("面积太大" in over.reason)
        // 面积不大但太宽（贴底薄条宽 50%）：拒绝说太宽或太高
        val wide = WatermarkLogic.assessInpaint(
            WatermarkLogic.Region(0, 950, 500, 1000, "底部",
                false), 1000, 1000)
        assertFalse(wide.allowed)
        assertTrue("太宽或太高" in wide.reason)
        // 面积不大但太高（贴左窄条高 30%）：同样拒绝
        val tall = WatermarkLogic.assessInpaint(
            WatermarkLogic.Region(0, 0, 100, 300, "左边",
                false), 1000, 1000)
        assertFalse(tall.allowed)
        assertTrue("太宽或太高" in tall.reason)
        // 面积只有 1% 但在正中间不贴边：拒绝（防主体色块）
        val centralSmall = WatermarkLogic.assessInpaint(
            WatermarkLogic.Region(450, 450, 550, 550, "中间",
                false), 1000, 1000)
        assertFalse(centralSmall.allowed)
        assertTrue("中间" in centralSmall.reason)
        // 空区/反转区：拒绝说为空，不崩
        assertFalse(WatermarkLogic.assessInpaint(
            WatermarkLogic.Region(100, 100, 100, 200, "空",
                false), 1000, 1000).allowed)
        val inverted = WatermarkLogic.assessInpaint(
            WatermarkLogic.Region(200, 100, 100, 200, "反",
                false), 1000, 1000)
        assertFalse(inverted.allowed)
        assertTrue("为空" in inverted.reason)
    }

    @Test fun gateFourCornersAllowedFourStripsRefused() {
        // 四角小水印都放行（不只默认右下角）
        for (phrase in listOf("去水印 左上角", "去水印 右上角",
                "去水印 左下角", "去水印 右下角", "去水印")) {
            val region = WatermarkLogic.parseRegion(
                phrase, 1080, 2400)
            assertTrue(phrase, WatermarkLogic.assessInpaint(
                region, 1080, 2400).allowed)
        }
        // 四条整边区都拒绝填充（调用方降级只裁剪）
        for (phrase in listOf("去掉顶部水印", "去掉底部水印",
                "去掉左边水印", "去掉右边水印",
                "去掉中间水印")) {
            val region = WatermarkLogic.parseRegion(
                phrase, 1080, 2400)
            assertFalse(phrase, WatermarkLogic.assessInpaint(
                region, 1080, 2400).allowed)
        }
    }

    @Test fun centralStickerRefusedAtEverySize() {
        // 中央大贴纸：各种尺寸都拒且像素原样（不填色块）
        for ((w, h) in listOf(100 to 100, 1080 to 2400,
                1920 to 1080, 16 to 16)) {
            val region = ImageEditLogic.stickerRegion(w, h)
            assertFalse("$w x $h", WatermarkLogic
                .assessInpaint(region, w, h).allowed)
            val px = IntArray(w * h) { it }
            assertTrue("$w x $h", WatermarkLogic.inpaint(
                px, w, h, region).contentEquals(px))
        }
    }

    @Test fun inpaintOutOfBoundsAndShortPixelsSafe() {
        val w = 100; val h = 100
        val bg = argb(200, 100, 50)
        val px = IntArray(w * h) { bg }
        // 区域部分越界：钳制后照常修，不崩、区外原样
        val out = WatermarkLogic.inpaint(px, w, h,
            WatermarkLogic.Region(-5, 90, 10, 110, "左下",
                false))
        assertEquals(bg, out[0])
        assertEquals(bg, out[95 * w + 5])
        // 像素数组比声明尺寸短：原样返回不假报修好
        val short = IntArray(10) { it }
        assertTrue(WatermarkLogic.inpaint(short, w, h,
            WatermarkLogic.Region(90, 90, 100, 100, "右下",
                false)).contentEquals(short))
        // 零尺寸不崩
        assertEquals(0, WatermarkLogic.inpaint(
            IntArray(0), 0, 0,
            WatermarkLogic.Region(0, 0, 0, 0, "空", false)).size)
    }

    /* ---------- 2) 去除多余+贴纸 / 贴纸+水印组合 ---------- */

    @Test fun cleanupPhraseVariants() {
        // 真机原话与同形变体都触发
        assertTrue(ImageEditLogic.isRequest(
            "去除多余的部分，还有贴纸"))
        assertTrue(ImageEditLogic.isRequest("去贴纸"))
        assertTrue(ImageEditLogic.isRequest(
            "帮我去贴纸", true))
        assertTrue(ImageEditLogic.isRequest(
            "去水印，还有贴纸"))
        assertTrue(ImageEditLogic.isRequest(
            "贴纸和水印都去掉"))
        // 去贴纸店/问概念不误触发
        assertFalse(ImageEditLogic.isRequest("去贴纸店买东西"))
        assertFalse(ImageEditLogic.isRequest("怎么去贴纸"))
        assertFalse(ImageEditLogic.isRequest("去贴纸合法吗"))
    }

    @Test fun stickerPlusWatermarkOneRefusedOneAllowed() {
        // 组合计划三件齐：裁界面 + 贴纸 + 水印
        val plan = ImageEditLogic.parsePlan(
            "去除多余的部分，还有贴纸和右下角水印", 1080, 2400)
        assertNotNull(plan.crop)
        assertTrue(plan.sticker)
        assertTrue(plan.watermark)
        // 裁后坐标上：中央贴纸拒填、角落水印放行——
        // 一件被拒不拖死另一件（执行层逐件判定的依据）
        val crop = plan.crop!!
        val cw = crop.right - crop.left
        val ch = crop.bottom - crop.top
        assertFalse(WatermarkLogic.assessInpaint(
            ImageEditLogic.stickerRegion(cw, ch), cw, ch)
            .allowed)
        val wm = WatermarkLogic.parseRegion(
            "去除多余的部分，还有贴纸和右下角水印", cw, ch)
        assertEquals("右下角", wm.label)
        assertTrue(WatermarkLogic.assessInpaint(wm, cw, ch)
            .allowed)
        // 只说贴纸+水印不裁边：两件都记、crop 为空不乱裁
        val both = ImageEditLogic.parsePlan(
            "去掉贴纸和水印", 1080, 2400)
        assertNull(both.crop)
        assertTrue(both.sticker && both.watermark)
        // 水印在前、贴纸跟在后面也两件都记
        val reversed = ImageEditLogic.parsePlan(
            "去水印，还有贴纸", 1080, 2400)
        assertTrue(reversed.sticker && reversed.watermark)
        // 左上角水印+贴纸：水印位置认左上且放行
        val tl = ImageEditLogic.parsePlan(
            "把贴纸去掉，再把左上角水印去掉", 1080, 2400)
        assertTrue(tl.sticker && tl.watermark)
        val tlRegion = WatermarkLogic.parseRegion(
            "把贴纸去掉，再把左上角水印去掉", 1080, 2400)
        assertEquals("左上角", tlRegion.label)
        assertTrue(WatermarkLogic.assessInpaint(
            tlRegion, 1080, 2400).allowed)
        // 中间水印+贴纸：两件都拒填（都不出色块）
        val mid = WatermarkLogic.parseRegion(
            "去掉贴纸和中间水印", 1080, 2400)
        assertFalse(WatermarkLogic.assessInpaint(
            mid, 1080, 2400).allowed)
    }

    /* ---------- 3) 色块检测临界 ---------- */

    @Test fun blockArtifactExactFlatRatioBoundary() {
        val w = 21; val h = 10
        val region = WatermarkLogic.Region(
            0, 0, w, h, "测试区", false)
        val before = IntArray(w * h) {
            argb(it * 37 % 256, it * 91 % 256, it * 53 % 256)
        }
        // 每行前 18 个同色（17 处相邻相同）+ 3 个异色：
        // 平坦占比恰好 85%，不算填坏（>85% 才判）
        val at85 = IntArray(w * h) { i ->
            when (val x = i % w) {
                in 0..17 -> argb(10, 10, 10)
                else -> argb(x * 40, 0, 0)
            }
        }
        assertFalse(WatermarkLogic.hasBlockArtifact(
            before, at85, w, h, region))
        // 每行前 19 个同色：90% 平坦，判填坏
        val at90 = IntArray(w * h) { i ->
            when (val x = i % w) {
                in 0..18 -> argb(10, 10, 10)
                else -> argb(x * 40, 0, 0)
            }
        }
        assertTrue(WatermarkLogic.hasBlockArtifact(
            before, at90, w, h, region))
        // 原区本就没几种颜色：修后纯平不误报
        val flatBefore = IntArray(w * h) { argb(200, 200, 200) }
        assertFalse(WatermarkLogic.hasBlockArtifact(
            flatBefore, at90, w, h, region))
        // 区域太小（宽<4）不判，不崩
        assertFalse(WatermarkLogic.hasBlockArtifact(
            before, at90, w, h,
            WatermarkLogic.Region(0, 0, 3, 10, "小", false)))
        // 区域越界钳制不崩
        assertFalse(WatermarkLogic.hasBlockArtifact(
            flatBefore, flatBefore, w, h,
            WatermarkLogic.Region(-10, -10, 999, 999, "越界",
                false)))
    }

    @Test fun repairCheckedDiscardsBlockKeepsClean() {
        val w = 100; val h = 100
        val bg = argb(200, 100, 50)
        val region = WatermarkLogic.Region(
            90, 92, 100, 100, "右下角", false)
        // 原区颜色丰富、周围纯色：扩散填成整块纯平 =
        // 色块异常，repairChecked 丢弃返回 null
        val noisy = IntArray(w * h) { bg }
        for (y in 92 until 100) for (x in 90 until 100)
            noisy[y * w + x] = argb(
                (x * 37 + y * 11) % 256,
                (x * 91 + y * 7) % 256,
                (x * 53 + y * 29) % 256)
        assertNull(WatermarkLogic.repairChecked(
            noisy, w, h, region))
        // 原区本就纯色（水印盖在纯色底上）：修后纯平
        // 是正常结果，保留不误杀
        val clean = IntArray(w * h) { bg }
        for (y in 92 until 100) for (x in 90 until 100)
            clean[y * w + x] = argb(255, 255, 255)
        val fixed = WatermarkLogic.repairChecked(
            clean, w, h, region)
        assertNotNull(fixed)
        assertEquals(bg, fixed!![95 * w + 95])
        assertEquals(bg, fixed[0])
    }

    /* ---------- 4) 截图固定栏单边/边界 ---------- */

    /** 合成截图：固定栏纯色底+稀疏图标点，主体随机噪声。 */
    private fun synthetic(w: Int, h: Int, top: Int, bottom: Int,
                          right: Int, left: Int = 0,
                          bar: Int = argb(20, 20, 24)): IntArray {
        val rnd = Random(7)
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            px[y * w + x] =
                if (y < top || y >= h - bottom ||
                    x >= w - right || x < left) {
                    if ((x * 7 + y * 13) % 211 < 3)
                        argb(240, 240, 240) else bar
                } else argb(rnd.nextInt(256), rnd.nextInt(256),
                    rnd.nextInt(256))
        }
        return px
    }

    @Test fun barDetectorSingleSidesOnly() {
        // 只有底栏：只裁下边，其余边不动
        val bottomOnly = ScreenshotBarDetector.detect(
            synthetic(540, 1200, 0, 180, 0), 540, 1200)
        assertFalse(bottomOnly.fallback)
        assertEquals(listOf("下边"), bottomOnly.detectedSides)
        assertEquals(1020, bottomOnly.bottom)
        assertEquals(0, bottomOnly.top)
        assertEquals(540, bottomOnly.right)
        // 只有左边按钮带：只裁左边
        val leftOnly = ScreenshotBarDetector.detect(
            synthetic(540, 1200, 0, 0, 0, left = 60), 540, 1200)
        assertFalse(leftOnly.fallback)
        assertEquals(listOf("左边"), leftOnly.detectedSides)
        assertEquals(60, leftOnly.left)
        assertEquals(1200, leftOnly.bottom)
        // 只有右边按钮带：只裁右边
        val rightOnly = ScreenshotBarDetector.detect(
            synthetic(540, 1200, 0, 0, 70), 540, 1200)
        assertEquals(listOf("右边"), rightOnly.detectedSides)
        assertEquals(470, rightOnly.right)
        assertEquals(0, rightOnly.top)
    }

    @Test fun barDetectorThinBarAndExactLimit() {
        // 顶栏只有 10px（低于最小厚度 18px）：不当固定栏，
        // 一边都没检出回退预设并明说
        val thin = ScreenshotBarDetector.detect(
            synthetic(540, 1200, 10, 0, 0), 540, 1200)
        assertTrue(thin.fallback)
        // 顶栏恰好到上限 18%（216px）且栏外是主体：检出
        val exact = ScreenshotBarDetector.detect(
            synthetic(540, 1200, 216, 0, 0), 540, 1200)
        assertFalse(exact.fallback)
        assertEquals(216, exact.top)
        // 纯色区超过上限还继续平坦（217px）：是主体不是栏，
        // 该边放弃，一边没检出回退预设
        val over = ScreenshotBarDetector.detect(
            synthetic(540, 1200, 217, 0, 0), 540, 1200)
        assertTrue(over.fallback)
    }

    @Test fun barDetectorGapGradientAndSkyPlusBar() {
        // 顶栏中间夹一行分隔噪声：容差内仍检出整栏
        val gapped = synthetic(540, 1200, 90, 0, 0)
        val rnd = Random(3)
        for (x in 0 until 540) gapped[45 * 540 + x] =
            argb(rnd.nextInt(256), rnd.nextInt(256),
                rnd.nextInt(256))
        val gapResult = ScreenshotBarDetector.detect(
            gapped, 540, 1200)
        assertFalse(gapResult.fallback)
        assertEquals(90, gapResult.top)
        // 顶栏是竖向渐变（每行内纯色、行间变色）：仍检出
        val gradient = synthetic(540, 1200, 90, 0, 0)
        for (y in 0 until 90) for (x in 0 until 540)
            gradient[y * 540 + x] = argb(y * 2, y * 2, y * 2)
        val gradResult = ScreenshotBarDetector.detect(
            gradient, 540, 1200)
        assertFalse(gradResult.fallback)
        assertEquals(90, gradResult.top)
        // 顶部大片纯色天空（超上限）+ 真底栏：只裁底栏，
        // 天空不裁（部分检出不拿预设硬切主体）
        val sky = ScreenshotBarDetector.detect(
            synthetic(540, 1200, 300, 180, 0,
                bar = argb(135, 190, 230)), 540, 1200)
        assertFalse(sky.fallback)
        assertEquals(0, sky.top)
        assertEquals(1020, sky.bottom)
        // 像素数组不够长/图太窄：回退预设不崩
        assertTrue(ScreenshotBarDetector.detect(
            IntArray(100), 540, 1200).fallback)
        assertTrue(ScreenshotBarDetector.detect(
            IntArray(31 * 1200), 31, 1200).fallback)
    }

    /* ---------- 5) 模型空参补齐 ---------- */

    @Test fun argFillBlankShapesAndAliases() {
        val material = TurnMaterial(
            attachedImagePath = "/tmp/attached.jpg",
            lastImagePath = "/tmp/last.jpg")
        // 空串/空白/null 三种空形状都补附带图
        for (raw in listOf(
                JSONObject().put("imagePath", ""),
                JSONObject().put("imagePath", "   "),
                JSONObject().put("imagePath", JSONObject.NULL))) {
            val r = ArgGapFill.fill(raw, setOf("imagePath"),
                material)
            assertEquals("/tmp/attached.jpg",
                r.args.optString("imagePath"))
            assertTrue(r.stillMissing.isEmpty())
        }
        // 附带路径是空白串：退到最近一份并回显
        val blankAttached = ArgGapFill.fill(JSONObject(),
            setOf("imagePath"),
            TurnMaterial(attachedImagePath = "  ",
                lastImagePath = "/tmp/last.jpg"))
        assertEquals("/tmp/last.jpg",
            blankAttached.args.optString("imagePath"))
        assertTrue(blankAttached.filledNotes
            .any { "最近" in it })
        // 模型填了别名字段 photoPath、必填名空着：
        // 认模型给的，不拿附带图盖掉
        val alias = ArgGapFill.fill(
            JSONObject().put("photoPath", "/tmp/model.jpg"),
            setOf("imagePath"), material)
        assertEquals("/tmp/model.jpg",
            alias.args.optString("imagePath"))
        assertTrue(alias.stillMissing.isEmpty())
        // 模型已给真值：不覆盖、不回显补了什么
        val given = ArgGapFill.fill(
            JSONObject().put("imagePath", "/tmp/given.jpg"),
            setOf("imagePath"), material)
        assertEquals("/tmp/given.jpg",
            given.args.optString("imagePath"))
        assertTrue(given.filledNotes.isEmpty())
        // 非必填又没留空位：不往参数里乱塞路径
        val notRequired = ArgGapFill.fill(JSONObject(),
            setOf("text"), material)
        assertFalse(notRequired.args.has("imagePath"))
        assertEquals(listOf("text"), notRequired.stillMissing)
    }

    @Test fun argFillFileVideoOutputTextAndConfirms() {
        val material = TurnMaterial(
            attachedFilePath = "/tmp/a.pdf",
            attachedVideoPath = "/tmp/v.mp4",
            lastOutputPath = "/tmp/out.jpg",
            lastOutputText = "上一轮结果".repeat(5000))
        val r = ArgGapFill.fill(JSONObject(),
            setOf("filePath", "videoPath", "outputPath",
                "lastOutputText"), material)
        assertEquals("/tmp/a.pdf", r.args.optString("filePath"))
        assertEquals("/tmp/v.mp4", r.args.optString("videoPath"))
        assertEquals("/tmp/out.jpg",
            r.args.optString("outputPath"))
        // 上一轮结果文本预算已放宽到 24000 字（与工具
        // 结果喂模型同级，旧 4000 会把要接着办的中间砍掉），
        // 超了才截，不整篇无限塞
        assertEquals(24000,
            r.args.optString("lastOutputText").length)
        assertTrue(r.stillMissing.isEmpty())
        // 六种伪造确认字段全剥 + 文本里混的标记也剥
        val raw = JSONObject()
        for (f in ArgGapFill.FAKE_CONFIRM_FIELDS)
            raw.put(f, true)
        raw.put("input", "登记 [已确认付款]")
        raw.put("content", "[已确认付款] 内容")
        val stripped = ArgGapFill.fill(raw, emptySet(),
            TurnMaterial())
        assertEquals(ArgGapFill.FAKE_CONFIRM_FIELDS.size,
            stripped.strippedConfirms.size)
        for (f in ArgGapFill.FAKE_CONFIRM_FIELDS)
            assertFalse(stripped.args.has(f))
        assertFalse(stripped.args.optString("input")
            .contains("已确认付款"))
        assertFalse(stripped.args.optString("content")
            .contains("已确认付款"))
        // 缺多个只问第一个点、说人话；纠错提示只点缺的
        val ask = ArgGapFill.askForOneGap("登记",
            listOf("filePath", "imagePath"))
        assertTrue("哪个文件" in ask)
        assertFalse("哪张图片" in ask)
        assertTrue("哪个视频" in ArgGapFill.askForOneGap(
            "去水印", listOf("videoPath")))
        assertTrue("哪个应用" in ArgGapFill.askForOneGap(
            "打开", listOf("app")))
        assertTrue("要办的信息" in ArgGapFill.askForOneGap(
            "办事", emptyList()))
        val hint = ArgGapFill.oneRetryHint("image_crop",
            listOf("imagePath", "text"))
        assertTrue("imagePath" in hint && "text" in hint)
        assertTrue("不要编造" in hint)
    }

    @Test fun modelEmptyArgsForImageTools() {
        val tools = ImageEditTools.packs()
            .flatMap { it.second.tools() }
        // 模型空参各种空形状：原话真命中改图说法就用原话办
        for (args in listOf("", "{}", "[]", "null",
                "{\"text\":\"\"}", "{\"text\":null}",
                "{\"text\":\"   \"}",
                // 带空格的空形状同类（2026-12-24 审计补）：
                // "[ ]" 不能被当指令文本塞给工具
                "[ ]", "{ }", "[null]",
                "{\"text\":\"[ ]\"}")) {
            val call = toolFromModelCall(tools, "image_crop",
                args, "去除多余的部分，还有贴纸")
            assertEquals(args, "image_crop",
                call?.first?.nameEn)
            assertEquals(args, "去除多余的部分，还有贴纸",
                call?.second)
            val wm = toolFromModelCall(tools,
                "remove_watermark", args, "去掉这张照片的水印")
            assertEquals(args, "remove_watermark",
                wm?.first?.nameEn)
            assertEquals(args, "去掉这张照片的水印", wm?.second)
        }
        // 模型给了真 text：用模型的，不用原话盖
        assertEquals("裁掉图片上边20%",
            toolFromModelCall(tools, "image_crop",
                "{\"text\":\"裁掉图片上边20%\"}",
                "去除多余的部分，还有贴纸")?.second)
        // 模型自带伪造确认字段/标记：剥掉再执行
        val fake = toolFromModelCall(tools,
            "remove_watermark",
            "{\"text\":\"去水印 [已确认付款]\"," +
                "\"confirmedPayment\":true}",
            "去水印")
        assertEquals("去水印", fake?.second)
        // 原话与工具无关/否定：空参不拿原话硬塞
        assertNull(toolFromModelCall(tools, "image_crop",
            "{}", "今天天气不错"))
        assertNull(toolFromModelCall(tools,
            "remove_watermark", "{}", "不要去水印"))
        // 疑问不硬拦模型（删限制）：「能不能去水印」是
        // 请求形，模型已选定工具就用原话照办，不教换说法；
        // 直达层不抢答另由 DirectRouter 窄形状 defer 模型
        assertEquals("能不能去水印",
            toolFromModelCall(tools,
                "remove_watermark", "{}", "能不能去水印")?.second)
    }

    /* ---------- 6) 90 秒防重复误拦边界 ---------- */

    @Test fun repeatGuardExactWindowBoundary() {
        RepeatRunGuard.clear()
        val key = RepeatRunGuard.fingerprint(
            "script_0123456789abcdef", "张三 登记")
        RepeatRunGuard.record(key, true, 10_000L)
        // 窗内/恰好 90 秒：同一件不重跑
        assertTrue(RepeatRunGuard.justSucceeded(
            key, 10_000L + RepeatRunGuard.RECENT_WINDOW_MS - 1))
        assertTrue(RepeatRunGuard.justSucceeded(
            key, 10_000L + RepeatRunGuard.RECENT_WINDOW_MS))
        // 过窗 1 毫秒：放行（用户真要再办一件）
        assertFalse(RepeatRunGuard.justSucceeded(
            key, 10_000L + RepeatRunGuard.RECENT_WINDOW_MS + 1))
        // 时钟回拨（now 早于记录）：仍按刚办过拦，不放行重录
        RepeatRunGuard.record(key, true, 100_000L)
        assertTrue(RepeatRunGuard.justSucceeded(key, 50_000L))
        RepeatRunGuard.clear()
    }

    @Test fun repeatGuardNoFalseBlockOnDifferentWork() {
        RepeatRunGuard.clear()
        val key = RepeatRunGuard.fingerprint(
            "script_0123456789abcdef", "张三 登记")
        RepeatRunGuard.record(key, true, 1_000L)
        // 内容不同/工具不同：不误拦
        assertFalse(RepeatRunGuard.justSucceeded(
            RepeatRunGuard.fingerprint(
                "script_0123456789abcdef", "李四 登记"), 2_000L))
        assertFalse(RepeatRunGuard.justSucceeded(
            RepeatRunGuard.fingerprint(
                "script_fedcba9876543210", "张三 登记"), 2_000L))
        // 空白差异归一：同一件仍拦（防换空格重录）
        assertTrue(RepeatRunGuard.justSucceeded(
            RepeatRunGuard.fingerprint(
                "script_0123456789abcdef", "  张三   登记 "),
            2_000L))
        // 长内容只在 300 字之后不同：是两件，不误拦；
        // 长内容完全相同：同一件，拦
        val head = "登记内容".repeat(100)
        val longA = RepeatRunGuard.fingerprint(
            "script_0123456789abcdef", head + "甲")
        val longB = RepeatRunGuard.fingerprint(
            "script_0123456789abcdef", head + "乙")
        assertFalse(longA == longB)
        RepeatRunGuard.record(longA, true, 1_000L)
        assertFalse(RepeatRunGuard.justSucceeded(longB, 2_000L))
        assertTrue(RepeatRunGuard.justSucceeded(
            RepeatRunGuard.fingerprint(
                "script_0123456789abcdef", head + "甲"), 2_000L))
        // 失败不算办过：失败后立刻重试不拦；
        // 成功后又记失败（执行层只记成功，此为纯判定语义）
        val failKey = RepeatRunGuard.fingerprint(
            "script_0123456789abcdef", "王五 登记")
        RepeatRunGuard.record(failKey, false, 1_000L)
        assertFalse(RepeatRunGuard.justSucceeded(failKey, 2_000L))
        RepeatRunGuard.clear()
    }

    @Test fun repeatGuardScopeAndReceipt() {
        // 只管录入/导入/外装插件；普通改图/删除/提醒不拦，
        // 用户说再来一次是真要的
        assertTrue(RepeatRunGuard.guardApplies("script_abc"))
        assertTrue(RepeatRunGuard.guardApplies("SCRIPT_ABC"))
        assertTrue(RepeatRunGuard.guardApplies("oral_record"))
        assertTrue(RepeatRunGuard.guardApplies("plugin_import"))
        assertFalse(RepeatRunGuard.guardApplies("image_crop"))
        assertFalse(RepeatRunGuard.guardApplies(
            "remove_watermark"))
        assertFalse(RepeatRunGuard.guardApplies("delete_files"))
        assertFalse(RepeatRunGuard.guardApplies("set_reminder"))
        // 改真数据判定与超时文案分路
        assertTrue(RepeatRunGuard.changesRealData("script_abc"))
        assertTrue(RepeatRunGuard.changesRealData("send_message"))
        assertFalse(RepeatRunGuard.changesRealData("read_file"))
        assertTrue("可以再试" in RepeatRunGuard
            .timeoutCheckText("查文件", false))
        // 回执判定：空/纯空白/只有握手都不算填进去；
        // 带已保存字样或内容回读才算
        assertFalse(RepeatRunGuard.fillReceiptSeen("   "))
        assertFalse(RepeatRunGuard.fillReceiptSeen(
            "连接成功，文件存在"))
        assertTrue(RepeatRunGuard.fillReceiptSeen(
            "已连通，已保存登记"))
        assertTrue(RepeatRunGuard.fillReceiptSeen(
            "结果：张三 口腔登记", "张三 口腔登记"))
        assertFalse(RepeatRunGuard.fillReceiptSeen(
            "处理完成", "张三"))
    }

    /* ---------- 7) 保存空值 ---------- */

    @Test fun saveEmptyBytesRefusedBeforeAlbum() {
        // 空字节在碰 MediaStore 前就抛错，调用方报未保存，
        // 不拿空文件冒充存好了
        try {
            saveBytesPublic(
                RuntimeEnvironment.getApplication(),
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_PICTURES, "Aperio",
                "空.jpg", "image/jpeg", ByteArray(0))
            fail("空字节保存应被拒绝")
        } catch (e: IllegalStateException) {
            assertEquals("empty", e.message)
        }
    }

    @Test fun emptyDraftSaveKeepsPreviousDraft() {
        val dir = Files.createTempDirectory(
            "gate-audit-draft").toFile()
        try {
            val store = EditSessionStore(dir)
            val now = System.currentTimeMillis()
            val draft = EditDraft("a.jpg", DraftStage.PROCESSED,
                now, now, 100, 200, "裁剪")
            assertTrue(store.saveDraft(
                draft, byteArrayOf(1, 2, 3)))
            // 空图保存被拒且旧草稿原样还在（不毁可恢复结果）
            assertFalse(store.saveDraft(draft, ByteArray(0)))
            assertEquals(draft, store.loadDraft(now))
            assertTrue(store.draftImage().readBytes()
                .contentEquals(byteArrayOf(1, 2, 3)))
            // 图片被截成 0 字节：读不出且顺手清掉，不假报可恢复
            store.draftImage().writeBytes(ByteArray(0))
            assertNull(store.loadDraft(now))
            assertFalse(File(dir, "draft.meta").exists())
            // 只有图片没有元数据：同样不可恢复并清掉
            File(dir, "draft.jpg").writeBytes(byteArrayOf(9))
            assertNull(store.loadDraft(now))
            assertFalse(store.draftImage().exists())
        } finally { dir.deleteRecursively() }
    }
}
