package com.xlm.aperiolite

import com.xlm.aperiolite.tools.ScanBatchState
import com.xlm.aperiolite.tools.isToolLoopNoProgress
import com.xlm.aperiolite.tools.scanStorageBatch
import com.xlm.aperiolite.tools.toolLoopSignature
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 删 apk 循环 60 步回归（真机 2026-12-24）：扫描截断后
 * 「再说一次继续扫」+ 模型换说法重调从头扫，永远扫不完。
 * 工具内部必须分批续扫到真扫完；换说法签名必须相同。
 */
class DeleteBatchScan20261224Test {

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
        // 范围 token 不同（下载/documents）签名可不同；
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
}
