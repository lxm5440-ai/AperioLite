package com.xlm.aperiolite

import com.xlm.aperiolite.core.AtomicFileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 全项目统一原子存盘（2026-12-23 自 Data/CrashLog/BuiltinFileOps/
 * BrowserAutomation/WorkflowTools/PluginFileIo/WorkspaceFiles/
 * CheckpointJournal/ImageEditEnhance/FileOfficeTools/NodeServer
 * 各自手写版抽取）：每种原语义一条用例，写一半失败旧文件原样
 * 保留、不留临时残留、不假报成功。
 */
class AtomicFileStoreTest {

    private fun tempDir(): File =
        Files.createTempDirectory("ap2-atomic").toFile()

    private fun residue(dir: File): List<String> =
        dir.listFiles()?.map { it.name }
            ?.filter { ".tmp" in it || ".bak-" in it } ?: emptyList()

    @Test fun atomicMoveWritesAndOverwritesNoResidue() {
        val dir = tempDir()
        val dest = File(dir, "chat.json")
        assertTrue(AtomicFileStore.writeText(dest, "第一版"))
        assertEquals("第一版", dest.readText(Charsets.UTF_8))
        // Data/CrashLog 语义：fsync + 目录落盘
        assertTrue(AtomicFileStore.writeBytes(
            dest, "第二版".toByteArray(Charsets.UTF_8),
            AtomicFileStore.Options(fsync = true, syncDir = true)))
        assertEquals("第二版", dest.readText(Charsets.UTF_8))
        assertTrue(residue(dir).isEmpty())
    }

    @Test fun parentAutoCreatedAndNullParentFails() {
        val dir = tempDir()
        val dest = File(dir, "a/b/c.txt")
        assertTrue(AtomicFileStore.writeText(dest, "深目录"))
        assertEquals("深目录", dest.readText(Charsets.UTF_8))
        var noted = false
        assertFalse(AtomicFileStore.writeText(File("relative.txt"), "x",
            AtomicFileStore.Options(onFailure = { noted = true })))
        // 父目录为空直接 false，不记失败原因（Data 原语义）
        assertFalse(noted)
    }

    @Test fun failurePreservesOldAndNotesReason() {
        val dir = tempDir()
        val blocker = File(dir, "blocker").apply { writeText("占位") }
        val dest = File(blocker, "child.txt") // 父级是文件，写不进去
        var noted: Exception? = null
        assertFalse(AtomicFileStore.writeText(dest, "新内容",
            AtomicFileStore.Options(onFailure = { noted = it })))
        assertTrue(noted != null)
        assertEquals("占位", blocker.readText(Charsets.UTF_8))
    }

    @Test fun rethrowPropagatesForCallerWording() {
        val dir = tempDir()
        val blocker = File(dir, "blocker").apply { writeText("占位") }
        try {
            AtomicFileStore.writeText(File(blocker, "child.txt"), "x",
                AtomicFileStore.Options(rethrow = true))
            fail("应把异常抛回调用方")
        } catch (_: Exception) {
            // WorkspaceFiles/PluginFileIo 靠它保留原失败话术
        }
    }

    @Test fun backupSwapVerifyLengthHiddenTmp() {
        // BuiltinFileOps 语义：隐藏临时文件 + 核长度 + 备份轮换
        val dir = tempDir()
        val dest = File(dir, "user.txt").apply { writeText("旧内容") }
        val ok = AtomicFileStore.writeBytes(
            dest, "新内容更长一些".toByteArray(Charsets.UTF_8),
            AtomicFileStore.Options(
                verifyLength = true, hiddenTmp = true,
                replaceMode = AtomicFileStore.ReplaceMode.BACKUP_SWAP))
        assertTrue(ok)
        assertEquals("新内容更长一些", dest.readText(Charsets.UTF_8))
        assertTrue(residue(dir).isEmpty())
        assertEquals(listOf("user.txt"),
            dir.listFiles()?.map { it.name })
    }

    @Test fun fixedTmpBakRotationKeepsBackup() {
        // WorkflowTools 语义：固定 .tmp/.bak，成功后 .bak 保留作回退源
        val dir = tempDir()
        val main = File(dir, "plans.json")
        val opts = AtomicFileStore.Options(
            fsync = true,
            replaceMode = AtomicFileStore.ReplaceMode.BACKUP_SWAP,
            fixedTmpFile = File(main.path + ".tmp"),
            backupFile = File(main.path + ".bak"),
            keepBackup = true)
        assertTrue(AtomicFileStore.writeText(main, "v1", opts))
        assertEquals("v1", main.readText(Charsets.UTF_8))
        assertFalse(File(main.path + ".bak").exists())
        assertTrue(AtomicFileStore.writeText(main, "v2", opts))
        assertEquals("v2", main.readText(Charsets.UTF_8))
        assertEquals("v1",
            File(main.path + ".bak").readText(Charsets.UTF_8))
        assertFalse(File(main.path + ".tmp").exists())
    }

    @Test fun fixedBakRestoredWhenSaveFailsAndMainMissing() {
        // 上次崩在轮换中间：主文件没了、.bak 还在，这次保存又失败，
        // 把 .bak 挪回主文件，不让数据凭空消失（Workflow 原语义）
        val dir = tempDir()
        val main = File(dir, "plans.json")
        File(main.path + ".bak").writeText("旧数据", Charsets.UTF_8)
        val ok = AtomicFileStore.writeText(main, "新数据",
            AtomicFileStore.Options(
                replaceMode = AtomicFileStore.ReplaceMode.BACKUP_SWAP,
                fixedTmpFile = File(dir, "no-such-dir/x.tmp"),
                backupFile = File(main.path + ".bak"),
                keepBackup = true))
        assertFalse(ok)
        assertEquals("旧数据", main.readText(Charsets.UTF_8))
    }

    @Test fun renameOnlyDirectWriteFallback() {
        // BrowserAutomation/WorkspaceFiles/CheckpointJournal 语义
        val dir = tempDir()
        val dest = File(dir, "cmd.json").apply { writeText("旧") }
        assertTrue(AtomicFileStore.writeText(dest, "新命令",
            AtomicFileStore.Options(
                replaceMode = AtomicFileStore.ReplaceMode.RENAME_ONLY,
                fallback = AtomicFileStore.Fallback.DIRECT_WRITE)))
        assertEquals("新命令", dest.readText(Charsets.UTF_8))
        assertTrue(residue(dir).isEmpty())
    }

    @Test fun renameOnlyCopyOverwriteVerifyLength() {
        // ImageEditEnhance 语义：核长度 + 改名失败复制覆盖
        val dir = tempDir()
        val dest = File(dir, "draft.jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3)) }
        val bytes = ByteArray(1024) { (it % 251).toByte() }
        assertTrue(AtomicFileStore.writeBytes(dest, bytes,
            AtomicFileStore.Options(
                verifyLength = true,
                replaceMode = AtomicFileStore.ReplaceMode.RENAME_ONLY,
                fallback = AtomicFileStore.Fallback.COPY_OVERWRITE)))
        assertTrue(dest.readBytes().contentEquals(bytes))
        assertTrue(residue(dir).isEmpty())
    }

    @Test fun renameOnlyNoFallbackToDirectoryFailsClean() {
        // 目标是非空目录：改名顶替不了、无兜底，报失败且不毁目标
        val dir = tempDir()
        val destDir = File(dir, "target").apply {
            mkdirs(); File(this, "keep.txt").writeText("保留") }
        assertFalse(AtomicFileStore.writeText(destDir, "x",
            AtomicFileStore.Options(
                replaceMode = AtomicFileStore.ReplaceMode.RENAME_ONLY)))
        assertEquals("保留",
            File(destDir, "keep.txt").readText(Charsets.UTF_8))
        assertTrue(residue(dir).isEmpty())
    }

    @Test fun replaceTempAbsentPresentAndMissingTemp() {
        val dir = tempDir()
        val dest = File(dir, "out.txt")
        val t1 = File(dir, "t1").apply { writeText("一") }
        assertTrue(AtomicFileStore.replaceTemp(t1, dest))
        assertEquals("一", dest.readText(Charsets.UTF_8))
        val t2 = File(dir, "t2").apply { writeText("二") }
        assertTrue(AtomicFileStore.replaceTemp(t2, dest))
        assertEquals("二", dest.readText(Charsets.UTF_8))
        // 临时文件丢了：备份轮换失败把旧文件挪回，不丢数据
        assertFalse(AtomicFileStore.replaceTemp(
            File(dir, "missing"), dest))
        assertEquals("二", dest.readText(Charsets.UTF_8))
        assertTrue(residue(dir).isEmpty())
    }

    @Test fun replaceTempDirectRenameFirst() {
        // FileOfficeTools 语义：先直接改名覆盖
        val dir = tempDir()
        val dest = File(dir, "doc.txt").apply { writeText("旧") }
        val tmp = File(dir, ".doc.txt.ap2tmp-1").apply {
            writeText("新") }
        assertTrue(AtomicFileStore.replaceTemp(
            tmp, dest, tryDirectRenameFirst = true))
        assertEquals("新", dest.readText(Charsets.UTF_8))
        assertTrue(residue(dir).isEmpty())
    }

    @Test fun moveAtomicOverPlaceholderAndFailure() {
        // NodeServer 上传落盘：原子移动覆盖 uniqueFile 占位空文件
        val dir = tempDir()
        val dest = File(dir, "upload.bin").apply { createNewFile() }
        val tmp = File(dir, "part.tmp").apply {
            writeBytes(byteArrayOf(9, 8, 7)) }
        assertTrue(AtomicFileStore.moveAtomic(tmp, dest))
        assertTrue(dest.readBytes()
            .contentEquals(byteArrayOf(9, 8, 7)))
        // 临时文件丢了、目标还在：报失败不毁目标
        assertFalse(AtomicFileStore.moveAtomic(
            File(dir, "missing"), dest))
        assertTrue(dest.readBytes()
            .contentEquals(byteArrayOf(9, 8, 7)))
    }

    @Test fun moveAtomicReplaceOverwritesOldModel() {
        // 模型 .part 转正：明确顶替旧文件，失败报 false
        val dir = tempDir()
        val dest = File(dir, "model.gguf").apply { writeText("旧") }
        val part = File(dir, "model.gguf.part").apply {
            writeText("新模型") }
        assertTrue(AtomicFileStore.moveAtomicReplace(part, dest))
        assertEquals("新模型", dest.readText(Charsets.UTF_8))
        assertFalse(part.exists())
        assertFalse(AtomicFileStore.moveAtomicReplace(
            File(dir, "missing.part"), dest))
        assertEquals("新模型", dest.readText(Charsets.UTF_8))
    }

    @Test fun renameNoOverwriteKeepsExisting() {
        val dir = tempDir()
        val src = File(dir, "a.txt").apply { writeText("甲") }
        val dest = File(dir, "b.txt").apply { writeText("乙") }
        // 目标已存在：不顶掉，两边原样
        assertFalse(AtomicFileStore.renameNoOverwrite(src, dest))
        assertEquals("甲", src.readText(Charsets.UTF_8))
        assertEquals("乙", dest.readText(Charsets.UTF_8))
        val free = File(dir, "c.txt")
        assertTrue(AtomicFileStore.renameNoOverwrite(src, free))
        assertFalse(src.exists())
        assertEquals("甲", free.readText(Charsets.UTF_8))
    }

    @Test fun concurrentWritesSameDestAllSucceed() {
        val dir = tempDir()
        val dest = File(dir, "shared.json")
        val pool = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(8)
        val failures = java.util.concurrent.atomic.AtomicInteger(0)
        repeat(8) { t ->
            pool.execute {
                repeat(50) { i ->
                    if (!AtomicFileStore.writeText(
                            dest, "t$t-$i")) failures.incrementAndGet()
                }
                latch.countDown()
            }
        }
        assertTrue(latch.await(30, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(0, failures.get())
        assertTrue(dest.readText(Charsets.UTF_8)
            .matches(Regex("t\\d-\\d+")))
        assertTrue(residue(dir).isEmpty())
    }
}
