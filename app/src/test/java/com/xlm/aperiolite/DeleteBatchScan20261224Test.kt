package com.xlm.aperiolite

import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.tools.ScanBatchState
import com.xlm.aperiolite.tools.ToolAntiLoop
import com.xlm.aperiolite.tools.isToolLoopNoProgress
import com.xlm.aperiolite.tools.scanStorageBatch
import com.xlm.aperiolite.tools.toolLoopObservation
import com.xlm.aperiolite.tools.toolLoopSignature
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 删 apk 循环 60 步回归（真机 2026-12-24）：扫描截断后
 * 「再说一次继续扫」+ 模型换说法重调从头扫，永远扫不完。
 * 工具内部必须分批续扫到真扫完；换说法签名必须相同。
 */
class DeleteBatchScan20261224Test {

    // 扫描查 Stop.shouldAbort：残留停止标记会让续扫直接停
    @Before fun resetStopBefore() { Stop.reset() }
    @After fun resetStopAfter() { Stop.reset() }

    @Test
    fun batchedScanResumesUntilDoneAndFindsAll() {
        val root = Files.createTempDirectory("ap-scan").toFile()
        try {
            // 深层 + 多目录 + 大量非 apk，模拟文件太多扫不完
            var apkCount = 0
            for (d in 0 until 10) {
                val dir = File(root, "dir$d/sub/deep").apply { mkdirs() }
                for (i in 0 until 50) File(dir, "f$i.txt").writeText("x")
                File(dir, "app$d.apk").writeText("x"); apkCount++
                File(dir, "app$d.apk (2)").writeText("x"); apkCount++
            }
            File(root, "top.apk").writeText("x"); apkCount++
            val state = ScanBatchState(root)
            val found = mutableListOf<File>()
            var guard = 0
            // 每批只扫 37 条，靠栈续扫，不从头来
            while (!state.done && guard++ < 1000) {
                found += scanStorageBatch(
                    root.canonicalFile, setOf("apk"), "", state,
                    batchEntries = 37, batchMs = 60000)
            }
            assertTrue("续扫必须扫完", state.done)
            assertTrue("必须分多批", state.batches > 1)
            assertEquals(apkCount, found.size)
            assertEquals(apkCount, found.map { it.absolutePath }
                .toSet().size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rephrasedBatchDeleteIsNoProgress() {
        val a = toolLoopSignature(listOf(
            "delete_files" to "扫描手机并删除全部apk文件"))
        val b = toolLoopSignature(listOf(
            "delete_files" to
                "删除手机存储里全部apk文件（包括下载目录、" +
                "Documents等所有文件夹里的apk）"))
        // 整机范围里举例的下载/Documents 不算缩小范围，
        // 与「扫描手机删除全部apk」同一签名
        assertEquals(a, b)
        // 同范围换说法必须相同
        val c = toolLoopSignature(listOf(
            "delete_files" to "把手机存储里的全部 apk 都删掉"))
        val d = toolLoopSignature(listOf(
            "delete_files" to "删除手机存储全部apk"))
        assertEquals(c, d)
        // 删的个数变了是真进展，不判无进展误杀；
        // 个数也没变才是绕圈
        assertFalse(isToolLoopNoProgress(
            c, "删了 71 个，没扫完", d, "删了 2 个，没扫完"))
        assertTrue(isToolLoopNoProgress(
            c, "失败：文件太多没扫完，未删除",
            d, "失败：文件太多没扫完，未删除"))
        // 具体文件名不归一，不误拦删不同文件
        val e = toolLoopSignature(listOf(
            "delete_files" to "删除 报告.pdf"))
        val f = toolLoopSignature(listOf(
            "delete_files" to "删除 合同.pdf"))
        assertTrue(e != f)
        assertTrue(a.isNotEmpty() && b.isNotEmpty())
    }

    @Test
    fun batchDeleteSynonymsShareSignature() {
        fun sig(arg: String) = toolLoopSignature(
            listOf("delete_files" to arg))
        // 全部/所有/都删/全删 同一个量词
        val all = sig("删除手机存储全部apk")
        assertEquals(all, sig("删除手机存储所有apk"))
        assertEquals(all, sig("把手机里的apk都删掉"))
        assertEquals(all, sig("全删手机存储的apk安装包"))
        assertEquals(all, sig("删除整个手机的apk"))
        // 旧包/旧安装包/旧的apk 同一个对象（没写 apk 也算批量）
        val old = sig("删除下载目录旧包")
        assertEquals(old, sig("删除下载目录旧安装包"))
        assertEquals(old, sig("删除下载目录里旧的apk"))
        assertEquals(old, sig("删除下载目录旧apk包"))
        // 只留最新说法归一
        assertEquals(sig("删除下载目录旧包只留最新"),
            sig("删除下载目录旧安装包保留最新版"))
        // 范围/类型真变签名必须不同，不误拦
        assertTrue(all != sig("删除下载目录全部apk"))
        assertTrue(all != sig("删除手机存储全部pdf"))
        assertTrue(old != sig("删除手机存储旧包"))
        assertTrue(old != all)
    }

    @Test
    fun scanIncompleteIsPartialNotDone() {
        // 成功+扫不全：partial + 不可重试，不判 done
        val obs = toolLoopObservation(listOf(Triple("删文件",
            true, "手机存储能扫到的范围里没有 apk 文件，" +
                "没什么可删的。本轮已自动分批扫完，" +
                "不要重复调用；扫不全的原因：应用私有目录读不了")))
        assertTrue("status=partial" in obs)
        assertTrue("retryable=false" in obs)
        assertFalse("status=done" in obs)
        // 失败但真删了一部分+扫不全：partial
        val obs2 = toolLoopObservation(listOf(Triple("删文件",
            false, "只删了 3/5 个 apk 文件；扫不全的原因：没权限")))
        assertTrue("status=partial" in obs2)
        // 失败且一个没删：failed，不拿 partial 冒充
        val obs3 = toolLoopObservation(listOf(Triple("删文件",
            false, "没扫完手机存储，未删除")))
        assertTrue("status=failed" in obs3)
        val obs4 = toolLoopObservation(listOf(Triple("删文件",
            false, "只删了 0/5 个 apk 文件；扫不全的原因：没权限")))
        assertTrue("status=failed" in obs4)
        // 真删干净：done
        val obs5 = toolLoopObservation(listOf(Triple("删文件",
            true, "已删除手机存储里 71 个 apk 文件")))
        assertTrue("status=done" in obs5)
    }

    @Test
    fun successDeletingZeroIsNotProgress() {
        assertFalse(ToolAntiLoop.madeProgress(
            "已删除 0 个 apk 文件"))
        assertFalse(ToolAntiLoop.madeProgress(
            "没有可删的旧安装包，没删任何文件。" +
                "不要重复调用；扫不全的原因：私有目录读不了"))
        assertTrue(ToolAntiLoop.madeProgress(
            "已删除 71 个 apk 文件，0 个失败"))
        // 成功删 0 原样重复 = 无进展，刹车必须触发
        val sig = toolLoopSignature(listOf(
            "delete_files" to "删除手机存储全部apk"))
        val zeroObs = toolLoopObservation(listOf(Triple(
            "删文件", true, "已删除 0 个 apk 文件，" +
                "没什么可删的。不要重复调用；" +
                "扫不全的原因：应用私有目录读不了")))
        assertTrue(isToolLoopNoProgress(sig, zeroObs, sig, zeroObs))
        // 真删个数在变/真删正数不是无进展，永不刹
        assertFalse(isToolLoopNoProgress(sig,
            "成功 1 件，失败 0 件。已删除 71 个",
            sig, "成功 1 件，失败 0 件。已删除 2 个"))
        assertFalse(isToolLoopNoProgress(sig,
            "成功 1 件，失败 0 件。已删除 71 个",
            sig, "成功 1 件，失败 0 件。已删除 71 个"))
        // 无真进展证据的通用成功原样重复同结果是空转
        // （2026-12-24 B 路：混合批/动作成功重复以前
        // 一律算进展永不刹），判无进展先明说
        val doneObs = "成功 1 件，失败 0 件。已切歌"
        assertTrue(isToolLoopNoProgress(sig, doneObs, sig, doneObs))
    }

    @Test
    fun observationTailObeysNoRepeatCall() {
        val obs = toolLoopObservation(listOf(Triple("删文件",
            true, "已分批扫完并删了 71 个 apk 文件；" +
                "扫不全的原因：私有目录读不了，" +
                "本轮到此为止，不要重复调用")))
        // 尾巴服从不要重复调用，不再催继续调用
        assertTrue("不要换个说法重调同一范围" in obs)
        assertFalse("还需要工具才继续调用" in obs)
        assertFalse("不要因为失败一次就停" in obs)
        // 普通失败尾巴不变，仍鼓励换方法
        val obs2 = toolLoopObservation(listOf(Triple(
            "联网搜索", false, "网络没通")))
        assertTrue("还需要工具才继续调用" in obs2)
    }

    @Test
    fun failureHintDoesNotEncourageRescanRetry() {
        val hint = ToolAntiLoop.failureHint(
            "只删了 0/5 个 apk 文件；扫不全的原因：没权限",
            "delete_files", "删文件")
        assertTrue("不要重复调用" in hint)
        assertTrue("禁止声称已删完" in hint)
        assertFalse("也可以原样再试" in hint)
        assertFalse("换个方法或缩小范围再试" in hint)
        // 非扫不全失败仍走通用分类提示
        assertTrue("权限" in ToolAntiLoop.failureHint("没权限删"))
    }
}
