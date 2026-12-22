package com.xlm.aperiolite

import com.xlm.aperiolite.tools.CloudEditCandidate
import com.xlm.aperiolite.tools.CloudEditComparison
import com.xlm.aperiolite.tools.CloudEditRequest
import com.xlm.aperiolite.tools.CloudEditResult
import com.xlm.aperiolite.tools.CloudEditStrength
import com.xlm.aperiolite.tools.CloudImageEditSpec
import com.xlm.aperiolite.tools.DraftLogic
import com.xlm.aperiolite.tools.DraftStage
import com.xlm.aperiolite.tools.EditDraft
import com.xlm.aperiolite.tools.EditPlanRecord
import com.xlm.aperiolite.tools.EditReuseLogic
import com.xlm.aperiolite.tools.EditSessionStore
import com.xlm.aperiolite.tools.ImageEditLogic
import com.xlm.aperiolite.tools.EditStep
import com.xlm.aperiolite.tools.EditStepKind
import com.xlm.aperiolite.tools.LastEditPlan
import com.xlm.aperiolite.tools.ScreenshotBarDetector
import com.xlm.aperiolite.tools.UnconnectedCloudImageEditor
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 改图增强四件（2026-12-22 本地攒批）：截图固定栏像素检测、
 * 云端档位/对比预留（未接明说）、改图步骤记录复用、草稿
 * 自动存恢复。纯逻辑单测，合成图验证检测边界。
 */
class ImageEditEnhanceTest {

    private fun argb(r: Int, g: Int, b: Int) =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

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

    /* ---------- 1) 固定栏检测 ---------- */

    @Test fun detectsTopBottomRightBars() {
        val px = synthetic(540, 1200, top = 90, bottom = 180,
            right = 70)
        val r = ScreenshotBarDetector.detect(px, 540, 1200)
        assertFalse(r.fallback)
        assertEquals(0, r.left)
        assertEquals(90, r.top)
        assertEquals(470, r.right)
        assertEquals(1020, r.bottom)
        assertEquals(listOf("上边", "下边", "右边"), r.detectedSides)
        assertTrue(r.parts.any { "检测到顶栏" in it })
        assertTrue(r.parts.any { "检测到底栏" in it })
        assertTrue(r.parts.any { "侧边按钮带" in it })
        assertTrue(r.confidence > 0.7)
    }

    @Test fun noBarsFallsBackToPreset() {
        val px = synthetic(540, 1200, 0, 0, 0)
        val r = ScreenshotBarDetector.detect(px, 540, 1200)
        assertTrue(r.fallback)
        assertTrue(r.detectedSides.isEmpty())
        // 现有预设：上10% 下16% 右13%
        assertEquals(120, r.top)
        assertEquals(1008, r.bottom)
        assertEquals(470, r.right)
        assertTrue(r.parts.any { "没检测出固定栏" in it })
    }

    @Test fun solidColorFallsBackNotCropAll() {
        val px = IntArray(540 * 1200) { argb(200, 200, 200) }
        val r = ScreenshotBarDetector.detect(px, 540, 1200)
        assertTrue(r.fallback)
    }

    @Test fun partialDetectionOnlyCropsDetectedSides() {
        // 只有顶栏：下边/右边没检测出就不裁，不拿预设硬切主体
        val px = synthetic(540, 1200, top = 80, bottom = 0,
            right = 0)
        val r = ScreenshotBarDetector.detect(px, 540, 1200)
        assertFalse(r.fallback)
        assertEquals(80, r.top)
        assertEquals(1200, r.bottom)
        assertEquals(540, r.right)
        assertTrue(r.parts.any { "没检测出固定栏，没裁" in it })
    }

    @Test fun thickPlainSkyNotTreatedAsBar() {
        // 顶部纯色 300px 超过顶栏上限 18%：是主体不是固定栏
        val px = synthetic(540, 1200, top = 300, bottom = 0,
            right = 0, bar = argb(135, 190, 230))
        val r = ScreenshotBarDetector.detect(px, 540, 1200)
        assertTrue(r.fallback)
    }

    @Test fun tinyImageFallsBack() {
        val r = ScreenshotBarDetector.detect(
            IntArray(16 * 16), 16, 16)
        assertTrue(r.fallback)
        val plan = ScreenshotBarDetector.toCropPlan(
            synthetic(540, 1200, 90, 180, 70), 540, 1200)
        assertTrue(plan.preset)
        assertEquals(90, plan.top)
    }

    /* ---------- 2) 云端档位/对比预留 ---------- */

    @Test fun cloudStrengthParsingNeedsCloudContext() {
        assertEquals(CloudEditStrength.STRONG,
            CloudImageEditSpec.parseStrength("云端改图强一点去贴纸"))
        assertEquals(CloudEditStrength.LIGHT,
            CloudImageEditSpec.parseStrength("在线改图轻档"))
        assertEquals(CloudEditStrength.STANDARD,
            CloudImageEditSpec.parseStrength("云端标准档"))
        // 没云端上下文不抢本地滤镜的轻/强说法
        assertNull(CloudImageEditSpec.parseStrength("滤镜强一点"))
        // 没说档位不擅自定档
        assertNull(CloudImageEditSpec.parseStrength("云端改图去贴纸"))
    }

    @Test fun cloudUnconnectedSaysSoNeverFakes() {
        assertFalse(CloudImageEditSpec.CONNECTED)
        assertFalse(UnconnectedCloudImageEditor.isConnected())
        val result = UnconnectedCloudImageEditor.edit(
            CloudEditRequest("去掉贴纸", CloudEditStrength.STRONG,
                "a.jpg", 1L))
        assertTrue(result is CloudEditResult.NotConnected)
        val notice = (result as CloudEditResult.NotConnected).notice
        assertTrue("还没接上" in notice)
        assertTrue("不冒充" in notice)
        assertTrue("强档" in notice)
        // 请求不全先报问题，不带病发
        val bad = UnconnectedCloudImageEditor.edit(
            CloudEditRequest("", CloudEditStrength.LIGHT, "", 0L))
        assertTrue(bad is CloudEditResult.Failed)
    }

    @Test fun cloudComparisonPickAndSummary() {
        val empty = CloudEditComparison("原图.jpg")
        assertFalse(empty.canCompare())
        assertTrue("还没有云端候选" in empty.summary())
        val cmp = CloudEditComparison("原图.jpg", listOf(
            CloudEditCandidate("c1", CloudEditStrength.LIGHT,
                "轻档.jpg", 100, 200, 1024),
            CloudEditCandidate("c2", CloudEditStrength.STRONG,
                "强档.jpg", 100, 200, 2048)))
        assertTrue(cmp.canCompare())
        assertNull(cmp.picked())
        assertTrue("还没选定" in cmp.summary())
        val picked = cmp.pick("c2")
        assertEquals("强档.jpg", picked?.picked()?.resultName)
        assertTrue("已选" in (picked?.summary() ?: ""))
        assertNull(cmp.pick("不存在的id"))
    }

    /* ---------- 3) 步骤记录与复用 ---------- */

    @Test fun reusePhrases() {
        assertTrue(EditReuseLogic.isReuseRequest(
            "按刚才那样处理这张", hasAttached = true))
        assertTrue(EditReuseLogic.isReuseRequest(
            "跟上次一样处理这张照片"))
        assertTrue(EditReuseLogic.isReuseRequest(
            "这张也按刚才那样", hasAttached = true))
        assertTrue(EditReuseLogic.isReuseRequest(
            "同样的处理给这张图"))
        // 不抢视频/文字/概念问答
        assertFalse(EditReuseLogic.isReuseRequest(
            "按刚才那样处理这个视频"))
        assertFalse(EditReuseLogic.isReuseRequest(
            "按刚才那样写这段文字"))
        assertFalse(EditReuseLogic.isReuseRequest(
            "怎么按刚才那样处理图片"))
        assertFalse(EditReuseLogic.isReuseRequest("处理这张照片"))
        assertFalse(EditReuseLogic.isReuseRequest(""))
    }

    @Test fun planRecordEncodeDecodeRoundTrip() {
        val record = EditPlanRecord(listOf(
            EditStep(EditStepKind.CROP_BARS, "去界面（检测固定栏）"),
            EditStep(EditStepKind.FILTER, "滤镜：暖色（强度中）",
                mapOf("kind" to "WARM", "strength" to "1.0")),
            EditStep(EditStepKind.TEXT, "加文字「a=b\tc」",
                mapOf("content" to "a=b\tc 抖音",
                    "position" to "右下角"))),
            "截图 01.jpg", 123456L)
        val decoded = EditPlanRecord.decode(record.encode())
        assertEquals(record, decoded)
        assertEquals("去界面（检测固定栏） → 滤镜：暖色（强度中）" +
            " → 加文字「a=b\tc」", record.summary())
        // 坏数据不拿半截计划乱处理
        assertNull(EditPlanRecord.decode(""))
        assertNull(EditPlanRecord.decode("v1\n不是数字\nx\ny"))
        assertNull(EditPlanRecord.decode(
            "v1\n1\nsrc\nUNKNOWN_KIND\t标签"))
        assertEquals("刚刚", EditPlanRecord.ageText(1000, 1000))
        assertEquals("5分钟前",
            EditPlanRecord.ageText(5 * 60_000L, 0))
        assertEquals("2天前",
            EditPlanRecord.ageText(2 * 86_400_000L, 0))
    }

    @Test fun lastEditPlanHolder() {
        LastEditPlan.clear()
        assertNull(LastEditPlan.current())
        val record = EditPlanRecord(listOf(
            EditStep(EditStepKind.TRANSFORM, "向右转90度",
                mapOf("kind" to "ROTATE_90_CW"))), "a.jpg", 1L)
        LastEditPlan.remember(record)
        assertEquals(record, LastEditPlan.current())
        LastEditPlan.clear()
        assertNull(LastEditPlan.current())
    }

    /* ---------- 4) 草稿存取 ---------- */

    @Test fun draftPhrases() {
        assertTrue(DraftLogic.isRestoreRequest("恢复草稿"))
        assertTrue(DraftLogic.isRestoreRequest("刚才改的图还在吗"))
        assertTrue(DraftLogic.isRestoreRequest("把草稿找回来"))
        assertTrue(DraftLogic.isClearRequest("清掉草稿"))
        assertTrue(DraftLogic.isClearRequest("不要草稿了"))
        // 清除不是恢复；概念问答不触发
        assertFalse(DraftLogic.isRestoreRequest("清掉草稿"))
        assertFalse(DraftLogic.isRestoreRequest("草稿是什么意思"))
        assertFalse(DraftLogic.isRestoreRequest("恢复聊天记录"))
    }

    @Test fun draftMetaRoundTrip() {
        val draft = EditDraft("截图.jpg", DraftStage.PROCESSED,
            100L, 200L, 540, 1200, "去界面 → 滤镜")
        assertEquals(draft, EditDraft.decodeMeta(draft.encodeMeta()))
        assertNull(EditDraft.decodeMeta("乱写的"))
        assertTrue("中间结果" in draft.describe(200L))
        val source = draft.copy(stage = DraftStage.SOURCE)
        assertTrue("原图暂存" in source.describe(200L))
    }

    @Test fun draftStoreSaveLoadClear() {
        val dir = Files.createTempDirectory("draft-test").toFile()
        try {
            val store = EditSessionStore(dir)
            assertNull(store.loadDraft())
            val now = System.currentTimeMillis()
            val draft = EditDraft("a.jpg", DraftStage.PROCESSED,
                now, now, 100, 200, "裁剪")
            val bytes = byteArrayOf(1, 2, 3, 4, 5)
            assertTrue(store.saveDraft(draft, bytes))
            assertEquals(draft, store.loadDraft(now))
            assertTrue(store.draftImage().readBytes()
                .contentEquals(bytes))
            // 空图不存
            assertFalse(store.saveDraft(draft, ByteArray(0)))
            store.clearDraft()
            assertNull(store.loadDraft(now))
            assertFalse(store.draftImage().exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun draftStoreRejectsCorruptAndExpired() {
        val dir = Files.createTempDirectory("draft-test2").toFile()
        try {
            val store = EditSessionStore(dir)
            val now = System.currentTimeMillis()
            // 元数据坏了：读不出且顺手清掉
            File(dir, "draft.jpg").writeBytes(byteArrayOf(1))
            File(dir, "draft.meta").writeText("坏的")
            assertNull(store.loadDraft(now))
            assertFalse(File(dir, "draft.jpg").exists())
            // 图片丢了：不可恢复
            val draft = EditDraft("a.jpg", DraftStage.SOURCE,
                now, now, 10, 10, "")
            assertTrue(store.saveDraft(draft, byteArrayOf(9)))
            store.draftImage().delete()
            assertNull(store.loadDraft(now))
            // 超过 7 天过期自动清
            val old = draft.copy(
                updatedAt = now - DraftLogic.MAX_AGE_MS - 1)
            assertTrue(store.saveDraft(old, byteArrayOf(9)))
            assertNull(store.loadDraft(now))
            assertFalse(store.draftImage().exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun lastPlanFileRoundTrip() {
        val dir = Files.createTempDirectory("plan-test").toFile()
        try {
            val store = EditSessionStore(dir)
            assertNull(store.loadLastPlan())
            val record = EditPlanRecord(listOf(
                EditStep(EditStepKind.CROP_FRACTION, "裁剪",
                    mapOf("lf" to "0.0", "tf" to "0.1",
                        "rf" to "0.87", "bf" to "0.84")),
                EditStep(EditStepKind.CLOUD_STRENGTH,
                    "云端改图强档（预留）",
                    mapOf("strength" to "STRONG"))),
                "b.jpg", 999L)
            assertTrue(store.saveLastPlan(record))
            assertEquals(record, store.loadLastPlan())
        } finally { dir.deleteRecursively() }
    }

    @Test fun stickerAndWatermarkBothPlanned() {
        val plan = ImageEditLogic.parsePlan(
            "去除多余的部分，还有贴纸和右下角水印", 1080, 2400)
        assertTrue(plan.sticker)
        assertTrue(plan.watermark)
    }

    @Test fun saveDraftMetaFailClearsOrphanImage() {
        val dir = Files.createTempDirectory("draft-fail").toFile()
        try {
            // meta 路径占成目录，写 meta 必失败
            java.io.File(dir, "draft.meta").mkdirs()
            val store = EditSessionStore(dir)
            val draft = EditDraft("a.jpg", DraftStage.SOURCE,
                1000L, 1000L, 100, 200, "去贴纸")
            assertFalse(store.saveDraft(draft, byteArrayOf(1, 2)))
            assertFalse(store.draftImage().exists())
        } finally { dir.deleteRecursively() }
    }
}
