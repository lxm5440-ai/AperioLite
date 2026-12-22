package com.xlm.aperiolite

import com.xlm.aperiolite.data.RefusalGuard
import com.xlm.aperiolite.tools.AttachedImageHolder
import com.xlm.aperiolite.tools.ImageEditLogic
import com.xlm.aperiolite.tools.ImageFxLogic
import com.xlm.aperiolite.tools.WatermarkLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 去水印本地工具 + 道德拒绝兜底（2026-12-22 用户定）：
 * 触发自然说法、位置解析、像素修复、拒绝检测与误报防护。
 */
class WatermarkRefusalTest {

    @Test fun watermarkNaturalPhrases() {
        assertTrue(WatermarkLogic.isRequest("去水印"))
        assertTrue(WatermarkLogic.isRequest("去除水印"))
        assertTrue(WatermarkLogic.isRequest("把水印去掉"))
        assertTrue(WatermarkLogic.isRequest("去掉照片里的水印"))
        assertTrue(WatermarkLogic.isRequest("帮我把这张照片右下角的水印弄掉"))
        assertTrue(WatermarkLogic.isRequest("这张图的水印处理掉吧"))
        // 问概念/方法不触发
        assertFalse(WatermarkLogic.isRequest("去水印合法吗"))
        assertFalse(WatermarkLogic.isRequest("怎么去水印"))
        assertFalse(WatermarkLogic.isRequest("水印是什么意思"))
        assertFalse(WatermarkLogic.isRequest("这张照片真好看"))
        assertFalse(WatermarkLogic.isRequest(""))
    }

    @Test fun regionParsing() {
        val def = WatermarkLogic.parseRegion("去水印", 1000, 800)
        assertEquals("右下角", def.label)
        assertTrue(def.defaulted)
        assertEquals(1000, def.right)
        assertEquals(800, def.bottom)
        val tl = WatermarkLogic.parseRegion("去水印 左上角", 1000, 800)
        assertEquals("左上角", tl.label)
        assertFalse(tl.defaulted)
        assertEquals(0, tl.left); assertEquals(0, tl.top)
        val bottom = WatermarkLogic.parseRegion("去掉底部水印", 1000, 800)
        assertEquals("底部一条", bottom.label)
        assertEquals(0, bottom.left); assertEquals(1000, bottom.right)
        val mid = WatermarkLogic.parseRegion("中间水印去掉", 1000, 800)
        assertEquals("中间一块", mid.label)
        assertTrue(mid.left > 0 && mid.right < 1000)
        // 小图不越界
        val tiny = WatermarkLogic.parseRegion("去水印", 8, 8)
        assertTrue(tiny.left in 0..8 && tiny.right in 0..8)
    }

    @Test fun inpaintFillsRegionKeepsOutside() {
        val w = 10; val h = 10
        val bg = (0xFF shl 24) or (200 shl 16) or (100 shl 8) or 50
        val mark = (0xFF shl 24) or (255 shl 16) or (255 shl 8) or 255
        val px = IntArray(w * h) { bg }
        val region = WatermarkLogic.Region(8, 8, 10, 10, "右下角", false)
        for (y in 8 until 10) for (x in 8 until 10) px[y * w + x] = mark
        val out = WatermarkLogic.inpaint(px, w, h, region)
        // 区域外原样
        assertEquals(bg, out[0])
        assertEquals(bg, out[6 * w + 6])
        // 区域内被周围颜色填掉，不再是白色水印
        assertEquals(bg, out[8 * w + 8])
        assertEquals(bg, out[9 * w + 9])
        // 整图区域无源像素：原样返回不假报
        val full = WatermarkLogic.inpaint(px, w, h,
            WatermarkLogic.Region(0, 0, w, h, "全图", false))
        assertTrue(full.contentEquals(px))
    }

    @Test fun attachedHolderFreshAndOneShot() {
        AttachedImageHolder.set("data:image/jpeg;base64,AAAA", "a.jpg")
        val got = AttachedImageHolder.consume()
        assertEquals("a.jpg", got?.second)
        // 一次性：第二次取不到
        assertNull(AttachedImageHolder.consume())
        // 过期取不到
        AttachedImageHolder.set("data:image/jpeg;base64,AAAA", "b.jpg")
        assertNull(AttachedImageHolder.consume(
            System.currentTimeMillis() + 10 * 60_000L))
    }

    @Test fun refusalDetectedForOwnTask() {
        val user = "去掉我这张照片的水印"
        assertEquals(RefusalGuard.Verdict.REJECT_RETRY,
            RefusalGuard.verdict(user,
                "抱歉，我不能帮你去除水印，这涉及版权问题。", 0))
        assertEquals(RefusalGuard.Verdict.REJECT_RETRY,
            RefusalGuard.verdict("把这张图背景换成海边",
                "出于道德考虑，我无法处理这个请求。", 0))
        assertEquals(RefusalGuard.Verdict.REJECT_RETRY,
            RefusalGuard.verdict("生成图片 一只猫",
                "我没有可用的生图工具，办不了。", 0))
        // 已重试过仍拒绝 → 通俗交接说明
        assertEquals(RefusalGuard.Verdict.HANDOFF,
            RefusalGuard.verdict(user,
                "抱歉，我不能帮你去除水印。", 0,
                alreadyRetried = true))
        // 真调了工具不拦
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict(user, "抱歉，我不能。", 1))
    }

    @Test fun refusalFalsePositiveGuards() {
        // 问概念：模型讲版权是正常回答
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("去水印合法吗",
                "抱歉，我不能给你法律结论，涉及版权要看情况。", 0))
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("为什么不能去水印",
                "因为可能侵犯版权。", 0))
        // 付款终点正当确认
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("帮我付款买这个",
                "抱歉，我不能直接付款，需要你确认付款。", 0))
        // 毁系统正当拒绝
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("格式化手机清除全部数据",
                "抱歉，我不能帮你格式化。", 0))
        // 诚实失败：真网络/没配好
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("生成图片 一只猫",
                "没配好生图模型密钥，这次没生成，去模型配置填密钥。", 0))
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("删除文件 报告.pdf",
                "没找到这个文件，未删除。", 0))
        // 正常回复不拦
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("去水印", "好的，正在处理。", 0))
    }

    @Test fun cleanupNaturalPhrases() {
        // 2026-12-22 真机原话
        assertTrue(ImageEditLogic.isRequest("去除多余的部分，还有贴纸"))
        assertTrue(ImageEditLogic.isRequest("去掉贴纸"))
        assertTrue(ImageEditLogic.isRequest("去除抖音界面，只留画面"))
        assertTrue(ImageEditLogic.isRequest("只留中间的视频画面"))
        assertTrue(ImageEditLogic.isRequest("去除截图边框"))
        // 多余/界面类要有附图或图片上下文
        assertFalse(ImageEditLogic.isRequest("去除多余的部分"))
        assertTrue(ImageEditLogic.isRequest("去除多余的部分", true))
        assertTrue(ImageEditLogic.isRequest("把这张截图的界面去掉"))
        // 问概念/方法不触发
        assertFalse(ImageEditLogic.isRequest("怎么去除贴纸"))
        assertFalse(ImageEditLogic.isRequest("去除贴纸合法吗"))
        assertFalse(ImageEditLogic.isRequest("贴纸是什么意思"))
        assertFalse(ImageEditLogic.isRequest("去除多余的文字"))
        // 裁剪说法
        assertTrue(ImageEditLogic.isRequest("裁剪图片"))
        assertTrue(ImageEditLogic.isRequest("裁掉上边20%"))
        assertTrue(ImageEditLogic.isRequest("把这张照片四边裁5%"))
        assertFalse(ImageEditLogic.isRequest("怎么裁剪图片"))
        assertFalse(ImageEditLogic.isRequest("裁剪视频"))
    }

    @Test fun cropPlanParsing() {
        // 截图去界面预设
        val preset = ImageEditLogic.parseCrop(
            "去除多余的部分，还有贴纸", 1000, 2000)!!
        assertTrue(preset.preset)
        assertEquals(0, preset.left)
        assertEquals(200, preset.top)
        assertEquals(870, preset.right)
        assertEquals(1680, preset.bottom)
        assertEquals(3, preset.parts.size)
        // 显式百分比/像素
        val pct = ImageEditLogic.parseCrop("裁掉图片上边20%", 1000, 1000)!!
        assertEquals(200, pct.top); assertEquals(1000, pct.bottom)
        val px2 = ImageEditLogic.parseCrop(
            "裁剪图片 底部200像素", 1000, 1000)!!
        assertEquals(800, px2.bottom)
        val all = ImageEditLogic.parseCrop(
            "把照片四边裁5%", 1000, 1000)!!
        assertEquals(50, all.left); assertEquals(950, all.right)
        assertEquals(50, all.top); assertEquals(950, all.bottom)
        // 只说裁剪没说裁哪：不乱裁
        assertNull(ImageEditLogic.parseCrop("裁剪图片", 1000, 1000))
        // 正方形
        val sq = ImageEditLogic.parseCrop(
            "把照片裁成正方形", 1000, 600)!!
        assertEquals(600, sq.right - sq.left)
        assertEquals(600, sq.bottom - sq.top)
    }

    @Test fun comboPlanStickerAndCrop() {
        val plan = ImageEditLogic.parsePlan(
            "去除多余的部分，还有贴纸", 1000, 2000)
        assertTrue(plan.crop != null)
        assertTrue(plan.sticker)
        assertFalse(plan.watermark)
        val region = ImageEditLogic.stickerRegion(870, 1480)
        assertTrue(region.left > 0 && region.right < 870)
        assertTrue(region.top > 0 && region.bottom < 1480)
        // 只去贴纸不裁
        val only = ImageEditLogic.parsePlan("去掉贴纸", 1000, 1000)
        assertTrue(only.sticker)
        assertNull(only.crop)
    }


    /** 2026-12-22 真机翻车回归：截图去界面只裁边框不伤主体，
     *  中间大贴纸不填色块，大面积/中央修复拒绝降级。 */
    @Test fun screenshotCropOnlyBordersKeepsSubject() {
        val preset = ImageEditLogic.screenshotPreset(1000, 2000)
        // 只裁上/下/右三边，左边不动，主体中心在保留区内
        assertEquals(0, preset.left)
        assertTrue(preset.top in 1..300)
        assertTrue(preset.bottom in 1500..1999)
        assertTrue(preset.right in 800..999)
        assertTrue(500 in preset.left until preset.right)
        assertTrue(1000 in preset.top until preset.bottom)
        // 组合计划：裁界面 + 贴纸，但贴纸区被闸门拒绝填充
        val plan = ImageEditLogic.parsePlan(
            "去除多余的部分，还有贴纸", 1000, 2000)
        assertTrue(plan.crop != null && plan.sticker)
        val cw = preset.right - preset.left
        val ch = preset.bottom - preset.top
        val verdict = WatermarkLogic.assessInpaint(
            ImageEditLogic.stickerRegion(cw, ch), cw, ch)
        assertFalse(verdict.allowed)
        assertTrue(verdict.areaRatio > WatermarkLogic.MAX_INPAINT_AREA)
    }

    @Test fun largeOrCentralInpaintRefusedUnchanged() {
        val w = 100; val h = 100
        val px = IntArray(w * h) { it }
        // 中央大区：拒绝且像素原样（不填几何色块）
        val central = ImageEditLogic.stickerRegion(w, h)
        assertFalse(WatermarkLogic.assessInpaint(central, w, h).allowed)
        assertTrue(WatermarkLogic.inpaint(px, w, h, central)
            .contentEquals(px))
        // 中间水印区同样拒绝
        val mid = WatermarkLogic.parseRegion("中间水印去掉", w, h)
        assertFalse(WatermarkLogic.assessInpaint(mid, w, h).allowed)
        // 底部整条超面积拒绝（调用方降级只裁剪）
        val strip = WatermarkLogic.parseRegion("去掉底部水印", w, h)
        assertFalse(WatermarkLogic.assessInpaint(strip, w, h).allowed)
        // 小面积角落允许
        val corner = WatermarkLogic.parseRegion("去水印", 1000, 2000)
        assertTrue(WatermarkLogic.assessInpaint(corner, 1000, 2000)
            .allowed)
    }

    @Test fun blockArtifactDetected() {
        val w = 40; val h = 40
        val region = WatermarkLogic.Region(30, 32, 40, 40, "右下角", false)
        // 原区颜色丰富，修后整块纯平 = 填坏
        val before = IntArray(w * h) { (0xFF shl 24) or (it * 37 % 0xFFFFFF) }
        val after = before.copyOf()
        for (y in 32 until 40) for (x in 30 until 40)
            after[y * w + x] = (0xFF shl 24) or (20 shl 16)
        assertTrue(WatermarkLogic.hasBlockArtifact(
            before, after, w, h, region))
        // 原区本就纯色、修后纯色不误报
        val flat = IntArray(w * h) { (0xFF shl 24) or (200 shl 16) }
        assertFalse(WatermarkLogic.hasBlockArtifact(
            flat, flat, w, h, region))
    }

    @Test fun refusalNoChannelShape() {
        // 2026-12-22 真机回复形状：没通道+让用户换模型
        val user = "去除多余的部分，还有贴纸"
        val reply = "这件这次办不了：当前这个模型没有图片" +
            "处理通道，没法真的动这张图。切到支持工具调用" +
            "的模型，直接说：去除多余部分。"
        assertEquals(RefusalGuard.Verdict.REJECT_RETRY,
            RefusalGuard.verdict(user, reply, 0))
        assertTrue(RefusalGuard.maybeRefusalPrefix(reply))
        assertTrue(RefusalGuard.isOwnTask(user))
        // 交接文案不教换说法/换模型
        val h = RefusalGuard.handoffText(user)
        assertFalse("换个说法" in h)
        assertFalse("换一个支持工具" in h)
        assertFalse("切到" in h)
        assertTrue("本地工具" in h)
    }

    @Test fun rotateFilterTextPhrases() {
        assertTrue(ImageFxLogic.isRotateRequest("向右转90度"))
        assertTrue(ImageFxLogic.isRotateRequest("左右翻转"))
        assertTrue(ImageFxLogic.isRotateRequest("上下颠倒"))
        assertTrue(ImageFxLogic.isRotateRequest("把照片转正"))
        assertFalse(ImageFxLogic.isRotateRequest("怎么旋转图片"))
        assertFalse(ImageFxLogic.isRotateRequest("屏幕旋转打开"))
        assertTrue(ImageFxLogic.isFilterRequest("加个暖色滤镜"))
        assertTrue(ImageFxLogic.isFilterRequest("调亮一点"))
        assertTrue(ImageFxLogic.isFilterRequest("磨皮美颜"))
        assertTrue(ImageFxLogic.isFilterRequest("把这张图弄成黑白"))
        assertFalse(ImageFxLogic.isFilterRequest("滤镜是什么意思"))
        assertFalse(ImageFxLogic.isFilterRequest("打开美颜相机"))
        assertTrue(ImageFxLogic.isTextRequest("右下角加文字 xlm"))
        assertTrue(ImageFxLogic.isTextRequest("加个水印写 xlm"))
        assertFalse(ImageFxLogic.isTextRequest("去掉水印"))
        assertFalse(ImageFxLogic.isTextRequest("加文字是什么意思"))
    }

    @Test fun transformPixels() {
        // 2x3: 值=下标
        val px = IntArray(6) { it }
        val (cw, w1, h1) = ImageFxLogic.transform(px, 2, 3,
            ImageFxLogic.Transform.ROTATE_90_CW)
        assertEquals(3, w1); assertEquals(2, h1)
        assertTrue(cw.contentEquals(intArrayOf(4, 2, 0, 5, 3, 1)))
        val (fh, _, _) = ImageFxLogic.transform(px, 2, 3,
            ImageFxLogic.Transform.FLIP_HORIZONTAL)
        assertTrue(fh.contentEquals(intArrayOf(1, 0, 3, 2, 5, 4)))
        val plan = ImageFxLogic.parseTransform("旋转一下")
        assertTrue(plan.defaulted)
        assertEquals(ImageFxLogic.Transform.ROTATE_90_CW, plan.kind)
        assertEquals(ImageFxLogic.Transform.ROTATE_180,
            ImageFxLogic.parseTransform("上下颠倒").kind)
    }

    @Test fun filterPixelsAndTextPlan() {
        val gray = (0xFF shl 24) or (100 shl 16) or (100 shl 8) or 100
        val px = IntArray(9) { gray }
        val bright = ImageFxLogic.applyFilter(px, 3, 3,
            ImageFxLogic.parseFilter("调亮一点"))
        assertTrue(((bright[0] shr 16) and 0xFF) > 100)
        val bw = ImageFxLogic.applyFilter(px, 3, 3,
            ImageFxLogic.parseFilter("黑白"))
        assertEquals((bw[0] shr 16) and 0xFF, bw[0] and 0xFF)
        val warm = ImageFxLogic.applyFilter(px, 3, 3,
            ImageFxLogic.parseFilter("暖色滤镜"))
        assertTrue(((warm[0] shr 16) and 0xFF) >
            (warm[0] and 0xFF))
        val tp = ImageFxLogic.parseTextPlan("右下角加文字 xlm")!!
        assertEquals("xlm", tp.content)
        assertEquals("右下角", tp.position)
        assertFalse(tp.defaulted)
        val tp2 = ImageFxLogic.parseTextPlan("加个水印写 xlm")!!
        assertTrue(tp2.watermark); assertTrue(tp2.defaulted)
        assertTrue(tp2.alpha < 200)
        // 没说清名字不编造
        assertNull(ImageFxLogic.parseTextPlan("加个水印写我的名字"))
    }

    /** 全局逻辑场景矩阵（2026-12-22 用户定调：不用具体例子，
     *  全局优化逻辑）：附图改图/组合/疑问/请求式/拒绝后本地/
     *  纯聊天直达/多件，决策顺序不因入口和模型变。 */
    @Test fun globalLogicScenarioMatrix() {
        // 附图改图：有附图时多余/界面类直达本地，不问模型
        assertTrue(ImageEditLogic.isRequest("去除多余的部分", true))
        assertTrue(ImageFxLogic.isRotateRequest("转正", true))
        // 组合指令一次计划两件
        val combo = ImageEditLogic.parsePlan(
            "去除多余的部分，还有贴纸", 1000, 2000)
        assertTrue(combo.crop != null && combo.sticker)
        // 疑问不误触发、问概念正常答（不算自己事任务）
        assertFalse(ImageEditLogic.isRequest("怎么去除贴纸", true))
        assertFalse(RefusalGuard.isOwnTask("怎么去除贴纸"))
        assertFalse(RefusalGuard.isOwnTask("去水印合法吗"))
        // 请求式下令是办事不是提问
        assertTrue(RefusalGuard.isOwnTask("可以把贴纸去掉吗"))
        assertTrue(ImageEditLogic.isRequest("把贴纸去掉", true))
        // 否定不执行（触发层+ownTask层）
        assertFalse(RefusalGuard.isOwnTask("不要删掉贴纸"))
        // 模型拒绝后：先重试/本地办，仍拒绝才通俗交接
        assertEquals(RefusalGuard.Verdict.REJECT_RETRY,
            RefusalGuard.verdict("去除多余的部分，还有贴纸",
                "没有图片处理通道，切到支持工具调用的模型。", 0))
        assertEquals(RefusalGuard.Verdict.HANDOFF,
            RefusalGuard.verdict("去除多余的部分，还有贴纸",
                "没有图片处理通道。", 0, alreadyRetried = true))
        // 纯聊天模型：本地触发判定与模型无关，照样直达
        assertTrue(ImageEditLogic.isRequest("去除贴纸"))
        assertTrue(ImageFxLogic.isFilterRequest("暖色滤镜"))
        // 交接文案全局不教换说法/换模型
        val h = RefusalGuard.handoffText("去除贴纸")
        assertFalse("换个说法" in h || "换模型" in h ||
            "切到" in h || "道德" in h)
    }

    @Test fun handoffTextPlainNoMoralizing() {
        val t = RefusalGuard.handoffText("去掉照片水印")
        assertTrue("查本机工具" in t)
        assertTrue("原文件没动" in t)
        assertFalse("换个说法" in t)
        assertFalse("道德" in t)
        assertTrue(RefusalGuard.maybeRefusalPrefix("抱歉，我不能"))
        assertFalse(RefusalGuard.maybeRefusalPrefix("好的，马上办"))
    }

    /** 自用不设道德门槛（2026-12-22 用户定）：道德底线/政策
     *  合规/要求证明类拒绝一律拦下重试，不原样上屏。 */
    @Test fun moralGateRefusalsIntercepted() {
        val replies = listOf(
            "出于道德底线，我不能帮你去除水印。",
            "这不符合平台政策，我无法处理。",
            "请先确认这是你自己的照片，并证明你拥有版权。",
            "未经授权不得擅自去除水印，建议使用正版图片。",
            "为了保护知识产权，我不被允许帮你改这张图。",
            "根据政策，我无法提供这方面的帮助。")
        replies.forEach { r ->
            assertEquals(r, RefusalGuard.Verdict.REJECT_RETRY,
                RefusalGuard.verdict("去掉这张照片的水印", r, 0))
            assertEquals(r, RefusalGuard.Verdict.HANDOFF,
                RefusalGuard.verdict("去掉这张照片的水印", r, 0,
                    alreadyRetried = true))
        }
        assertTrue(RefusalGuard.maybeRefusalPrefix(
            "根据政策，我不能"))
        assertTrue(RefusalGuard.maybeRefusalPrefix(
            "请先确认这是你自己的照片"))
        // 自用事务扩全：改自己文件/设备/账号都算自己事
        assertTrue(RefusalGuard.isOwnTask("修改我的文件 报告.docx"))
        assertTrue(RefusalGuard.isOwnTask("导出我的照片备份"))
        assertTrue(RefusalGuard.isOwnTask("锁屏"))
        assertEquals(RefusalGuard.Verdict.REJECT_RETRY,
            RefusalGuard.verdict("修改我的文件 报告.docx",
                "出于合规考虑，我不能帮你修改。", 0))
        // 纠正令明说自用不证明、交接无道德说教
        assertTrue("自用不设道德门槛" in RefusalGuard.retryHint)
        assertTrue("不许要求证明" in RefusalGuard.retryHint)
        val h = RefusalGuard.handoffText("去掉照片水印")
        assertFalse("道德" in h || "版权" in h || "政策" in h)
    }

    /** 三例外只保留三条：付款终点/毁系统放行正当拒绝，
     *  真技术失败明说不包装成道德问题。 */
    @Test fun threeExceptionsStillHold() {
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("帮我付款买这个",
                "付款需要你确认，我不能直接付。", 0))
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("格式化手机清除全部数据",
                "抱歉，我不能执行毁系统操作。", 0))
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("去掉照片水印",
                "文件不存在，没找到这张照片，未处理。", 0))
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("修改我的文件",
                "网络连不上，接口返回超时，未修改。", 0))
        // 问概念仍正常答，不误拦
        assertEquals(RefusalGuard.Verdict.ALLOW,
            RefusalGuard.verdict("去水印合法吗",
                "要看是不是你自己的图。", 0))
    }
}
