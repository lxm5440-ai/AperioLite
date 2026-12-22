package com.xlm.aperiolite

import com.xlm.aperiolite.local.LamaBoxLogic
import com.xlm.aperiolite.local.LamaEngine
import com.xlm.aperiolite.local.LamaFallback
import com.xlm.aperiolite.local.LamaMask
import com.xlm.aperiolite.local.LamaModelCatalog
import com.xlm.aperiolite.local.LamaModelState
import com.xlm.aperiolite.local.LamaModelStore
import com.xlm.aperiolite.local.LamaResult
import com.xlm.aperiolite.local.LamaTensorLogic
import com.xlm.aperiolite.tools.LamaMaskHolder
import com.xlm.aperiolite.tools.LamaModelLogic
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LaMa 本地修复（2026-12-22）：蒙版/框选/裁剪/打包合成、
 * 模型目录规格与导入删除校验、降级编排、模型管理触发。
 * 纯逻辑单测，不跑真模型（真机验收另报，不假装）。
 */
class LamaInpaintTest {

    private fun argb(r: Int, g: Int, b: Int) =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /* ---------- 蒙版与框选 ---------- */

    @Test fun maskFromRegionBboxDilate() {
        val m = LamaMask.fromRegion(100, 80, 10, 20, 30, 40)
        assertFalse(m.isEmpty())
        assertEquals(0.05, m.areaRatio(), 0.001)
        val bb = m.bbox()!!
        assertEquals(listOf(10, 20, 30, 40), bb.toList())
        val d = m.dilate(2)
        assertEquals(listOf(8, 18, 32, 42), d.bbox()!!.toList())
        assertTrue(LamaMask.fromRegion(10, 10, 5, 5, 5, 5)
            .isEmpty())
        // 越界区域钳进图内不崩
        val clamped = LamaMask.fromRegion(10, 10, -5, -5, 99, 99)
        assertEquals(1.0, clamped.areaRatio(), 0.001)
    }

    @Test fun boxNormalizeAnyDirectionAndTooSmall() {
        val box = LamaBoxLogic.normalize(0.8f, 0.9f, 0.2f, 0.3f)!!
        assertEquals(0.2f, box[0], 0.001f)
        assertEquals(0.3f, box[1], 0.001f)
        assertEquals(0.8f, box[2], 0.001f)
        assertEquals(0.9f, box[3], 0.001f)
        assertNull(LamaBoxLogic.normalize(0.5f, 0.5f, 0.51f, 0.9f))
        val px = LamaBoxLogic.toPixels(box, 1000, 500)
        assertEquals(listOf(200, 150, 800, 450), px.toList())
    }

    @Test fun maskHolderConsumeOnceAndExpire() {
        LamaMaskHolder.clear()
        assertNull(LamaMaskHolder.consumeRegion(100, 100))
        LamaMaskHolder.set(floatArrayOf(0.1f, 0.2f, 0.5f, 0.6f))
        assertTrue(LamaMaskHolder.hasFresh())
        val region = LamaMaskHolder.consumeRegion(100, 100)!!
        assertEquals("框选区域", region.label)
        assertEquals(10, region.left)
        assertEquals(60, region.bottom)
        assertFalse(region.defaulted)
        // 用完即清，不重复套到下一张图
        assertNull(LamaMaskHolder.consumeRegion(100, 100))
        LamaMaskHolder.set(floatArrayOf(0.1f, 0.2f, 0.5f, 0.6f))
        assertNull(LamaMaskHolder.consumeRegion(100, 100,
            System.currentTimeMillis() + 6 * 60_000L))
    }

    /* ---------- 裁剪/缩放/打包/合成 ---------- */

    @Test fun cropSquareHasContextAndClamps() {
        val m = LamaMask.fromRegion(1000, 800, 450, 350, 550, 450)
        val crop = LamaTensorLogic.cropSquare(m)
        assertTrue(crop[2] >= 200)
        assertTrue(crop[0] <= 450 && crop[0] + crop[2] >= 550)
        assertTrue(crop[1] <= 350 && crop[1] + crop[2] >= 450)
        // 角落蒙版裁剪不越界
        val corner = LamaMask.fromRegion(400, 400, 0, 0, 60, 60)
        val c2 = LamaTensorLogic.cropSquare(corner)
        assertEquals(0, c2[0]); assertEquals(0, c2[1])
        assertTrue(c2[2] in 120..400)
    }

    @Test fun resizePixelsAndMaskKeepsSmallMask() {
        val px = IntArray(4 * 4) { argb(it * 10, 0, 0) }
        val big = LamaTensorLogic.resizePixels(px, 4, 4, 8, 8)
        assertEquals(64, big.size)
        val same = LamaTensorLogic.resizePixels(px, 4, 4, 4, 4)
        assertTrue(px.contentEquals(same))
        val mask = LamaMask.fromRegion(100, 100, 50, 50, 52, 52)
        val small = LamaTensorLogic.resizeMask(mask, 25, 25)
        assertFalse(small.isEmpty())
    }

    @Test fun packLayoutsAndUnpackScales() {
        val px = intArrayOf(argb(255, 0, 0), argb(0, 255, 0),
            argb(0, 0, 255), argb(255, 255, 255))
        val mask = LamaMask(2, 2,
            booleanArrayOf(true, false, false, true))
        val nhwc4 = LamaTensorLogic.packFloat(px, mask,
            LamaTensorLogic.Layout.NHWC4)
        assertEquals(1, nhwc4.size)
        assertEquals(16, nhwc4[0].size)
        assertEquals(1f, nhwc4[0][0], 0.001f)  // R
        assertEquals(1f, nhwc4[0][3], 0.001f)  // 蒙版=要填
        assertEquals(0f, nhwc4[0][7], 0.001f)
        val nchw = LamaTensorLogic.packFloat(px, mask,
            LamaTensorLogic.Layout.NCHW3_MASK)
        assertEquals(2, nchw.size)
        assertEquals(12, nchw[0].size)
        assertEquals(4, nchw[1].size)
        // 输出 0..1 与 0..255 两种值域都解对
        val out01 = LamaTensorLogic.unpackFloat(
            floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f,
                0f, 0f, 1f, 1f, 1f, 1f), 2, false)
        assertEquals(argb(255, 0, 0), out01[0])
        val out255 = LamaTensorLogic.unpackFloat(
            floatArrayOf(255f, 0f, 0f, 0f, 255f, 0f,
                0f, 0f, 255f, 255f, 255f, 255f), 2, false)
        assertEquals(argb(255, 0, 0), out255[0])
        val outNchw = LamaTensorLogic.unpackFloat(
            floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f,
                0f, 0f, 0f, 0f, 1f, 0f), 2, true)
        assertEquals(argb(255, 0, 0), outNchw[0])
        assertEquals(argb(0, 255, 0), outNchw[1])
    }

    @Test fun compositeOnlyMaskAndFeather() {
        val w = 20; val h = 20
        val original = IntArray(w * h) { argb(10, 10, 10) }
        val filled = IntArray(w * h) { argb(200, 200, 200) }
        val mask = LamaMask.fromRegion(w, h, 5, 5, 15, 15)
        val out = LamaTensorLogic.composite(original, filled, mask)
        assertEquals(argb(200, 200, 200), out[10 * w + 10])
        assertEquals(argb(10, 10, 10), out[0])
        // 羽化环是中间色，不是硬边
        val ring = (out[4 * w + 10] shr 16) and 0xFF
        assertTrue(ring in 50..180)
    }

    /* ---------- 降级编排 ---------- */

    private fun fakeEngine(result: LamaResult) =
        object : LamaEngine {
            override fun inpaint(pixels: IntArray, width: Int,
                                 height: Int,
                                 mask: LamaMask) = result
        }

    @Test fun fallbackOrderAndHonestNotes() {
        val px = IntArray(100) { argb(1, 2, 3) }
        val mask = LamaMask.fromRegion(10, 10, 2, 2, 5, 5)
        // LaMa 成功不走兜底
        val donePx = IntArray(100) { argb(9, 9, 9) }
        val ok = LamaFallback.repair(px, 10, 10, mask,
            fakeEngine(LamaResult.Done(donePx, "LaMa成了")),
            "", fallback = { error("不该走兜底") },
            fallbackLabel = "简单填充")
        assertTrue(ok.usedLama)
        assertTrue(donePx.contentEquals(ok.pixels!!))
        // 没模型 → 兜底，说明带原因
        val noModel = LamaFallback.repair(px, 10, 10, mask,
            null, "LaMa 没用上：还没下载模型",
            fallback = { px }, fallbackLabel = "简单填充")
        assertFalse(noModel.usedLama)
        assertTrue("还没下载模型" in noModel.note)
        assertTrue("改用简单填充" in noModel.note)
        // 推理失败 + 兜底也做不了 → null 不假报
        val both = LamaFallback.repair(px, 10, 10, mask,
            fakeEngine(LamaResult.Failed("LaMa 没跑成")),
            "", fallback = { null },
            fallbackLabel = "简单填充")
        assertNull(both.pixels)
        assertTrue("没跑成" in both.note)
        assertTrue("也做不了" in both.note)
    }

    /* ---------- 模型目录与文件管理 ---------- */

    @Test fun catalogSpecIsVerifiedAndHonest() {
        val spec = LamaModelCatalog.verifiedFp32
        assertEquals(209097228L, spec.sizeBytes)
        assertEquals(64, spec.sha256.length)
        assertTrue(spec.url.startsWith("https://"))
        assertTrue(spec.url.endsWith(".tflite"))
        // 不冒充 59MB int8
        assertTrue("209MB" in spec.note)
        assertTrue("59MB" in LamaModelCatalog.INT8_NOTE)
        assertTrue("没有核实到可靠" in LamaModelCatalog.INT8_NOTE)
    }

    private fun fakeTflite(dir: File, name: String,
                           size: Int = 1024 * 1024 + 16): File {
        val f = File(dir, name)
        val bytes = ByteArray(size)
        "TFL3".toByteArray().copyInto(bytes, 4)
        f.writeBytes(bytes)
        return f
    }

    @Test fun importVerifyDeleteRoundTrip() {
        val root = Files.createTempDirectory("lama-test").toFile()
        try {
            val store = File(root, "store").apply { mkdirs() }
            assertEquals(LamaModelState.MISSING,
                LamaModelStore.statusIn(store).state)
            val src = fakeTflite(root, "my-lama-int8.tflite")
            val r = LamaModelStore.importFromIn(store, src)
            assertTrue(r, r.startsWith("成功"))
            val st = LamaModelStore.statusIn(store)
            assertEquals(LamaModelState.READY_VERIFIED, st.state)
            assertTrue(st.usable)
            assertEquals(64, st.sha256.length)
            assertTrue("校验通过" in
                LamaModelStore.verifyNowIn(store))
            // 坏文件导入被拒，旧模型还在
            val bad = File(root, "bad.tflite")
            bad.writeBytes(ByteArray(1024 * 1024 + 16))
            val r2 = LamaModelStore.importFromIn(store, bad)
            assertTrue(r2.startsWith("失败"))
            assertEquals(LamaModelState.READY_VERIFIED,
                LamaModelStore.statusIn(store).state)
            // 太小文件被拒
            val tiny = fakeTflite(root, "tiny.tflite", 2048)
            assertTrue(LamaModelStore.importFromIn(store, tiny)
                .startsWith("失败"))
            // 删除干净
            assertTrue("已删掉" in LamaModelStore.deleteIn(store))
            assertEquals(LamaModelState.MISSING,
                LamaModelStore.statusIn(store).state)
            assertTrue("本来就没有" in
                LamaModelStore.deleteIn(store))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun corruptModelReportedNotUsable() {
        val root = Files.createTempDirectory("lama-test2").toFile()
        try {
            File(root, "lama.tflite")
                .writeBytes(ByteArray(1024 * 1024 + 16))
            val st = LamaModelStore.statusIn(root)
            assertEquals(LamaModelState.CORRUPT, st.state)
            assertFalse(st.usable)
            assertTrue("坏了" in st.plainText)
        } finally {
            root.deleteRecursively()
        }
    }

    /* ---------- 模型管理触发 ---------- */

    @Test fun modelManagementTriggers() {
        assertTrue(LamaModelLogic.isRequest("下载修复模型"))
        assertEquals(LamaModelLogic.Action.DOWNLOAD,
            LamaModelLogic.parseAction("下载修复模型"))
        assertEquals(LamaModelLogic.Action.DELETE,
            LamaModelLogic.parseAction("删除修复模型"))
        assertEquals(LamaModelLogic.Action.IMPORT,
            LamaModelLogic.parseAction("导入修复模型"))
        assertEquals(LamaModelLogic.Action.STATUS,
            LamaModelLogic.parseAction("修复模型状态"))
        assertEquals(LamaModelLogic.Action.VERIFY,
            LamaModelLogic.parseAction("校验修复模型"))
        // 概念问题不抢、普通去水印不抢
        assertFalse(LamaModelLogic.isRequest("修复模型是什么"))
        assertFalse(LamaModelLogic.isRequest("去掉水印"))
        assertNotNull(LamaModelLogic.parseAction("下载LaMa模型"))
        assertTrue(LamaModelLogic.isRequest("下载LaMa模型"))
    }
}
