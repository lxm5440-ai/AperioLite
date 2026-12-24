package com.xlm.aperiolite

import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.tools.DeleteOutcome
import com.xlm.aperiolite.tools.ScanBatchState
import com.xlm.aperiolite.tools.canonicalKey
import com.xlm.aperiolite.tools.dedupeCanonical
import com.xlm.aperiolite.tools.deleteKeywordInText
import com.xlm.aperiolite.tools.deleteOutcomeNote
import com.xlm.aperiolite.tools.deleteScopeSpec
import com.xlm.aperiolite.tools.entryPresent
import com.xlm.aperiolite.tools.explicitFileNameCandidates
import com.xlm.aperiolite.tools.isDuplicateCopyRequest
import com.xlm.aperiolite.tools.isLatestOnlyNonPackage
import com.xlm.aperiolite.tools.isOldPackageRequest
import com.xlm.aperiolite.tools.scanStorageBatch
import com.xlm.aperiolite.tools.shellFindCommand
import com.xlm.aperiolite.tools.shellRecheckCommand
import com.xlm.aperiolite.tools.shellRecheckVerdict
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * delete 真删 P0 回归（2026-12-24）：shell 回查失败/中途停止
 * 未处理 chunk 不算 done、已不存在不计真删、canonical 去重、
 * 隐藏/符号链接漏扫声明、文件名/关键词完整分批扫描、
 * 全部+文件名不扩大类型批量、动词粘连、旧包不抢具体
 * 路径/非安装包、多目录范围与排除下载。
 */
class DeleteTrueDelete20261224Test {

    // 扫描查 Stop.shouldAbort：残留停止标记会让续扫直接停
    @Before fun resetStopBefore() { Stop.reset() }
    @After fun resetStopAfter() { Stop.reset() }

    @Test
    fun shellRecheckFailureNeverCountsDone() {
        // 回查成功且哨兵在末尾：只认报还剩序号之外的已删
        val (done, left) = shellRecheckVerdict(
            3, true, "2\n__AP_RECHECK_DONE__\n")
        assertEquals(setOf(0, 2), done)
        assertEquals(setOf(1), left)
        // 全部删没了：只有哨兵
        assertEquals(setOf(0, 1),
            shellRecheckVerdict(2, true,
                "__AP_RECHECK_DONE__").first)
        // 回查失败（空输出/报错）：整批未核实，一个都不算 done
        assertTrue(shellRecheckVerdict(3, false, "").first.isEmpty())
        assertTrue(shellRecheckVerdict(
            3, false, "根和 Shizuku 都没授权").first.isEmpty())
        // ok 但没哨兵（通道填充语/输出截断）：同样不算
        assertTrue(shellRecheckVerdict(3, true,
            "命令已结束（退出码 0），无输出").first.isEmpty())
        assertTrue(shellRecheckVerdict(3, true,
            "1\n__AP_RECHECK_DONE__\n…（输出没读全）")
            .first.isEmpty())
        // 回查命令：悬空链接也算还剩，序号不用路径
        val cmd = shellRecheckCommand("'/a b.apk' '/c.apk'")
        assertTrue("[ -L " in cmd)
        assertTrue("__AP_RECHECK_DONE__" in cmd)
    }

    @Test
    fun alreadyGoneAndUnverifiedNotCountedAsDone() {
        val note = deleteOutcomeNote(DeleteOutcome(
            done = 1, freed = 10, failed = emptyList(),
            stopped = false, alreadyGone = 2, unverified = 3))
        assertTrue("2 个本来就不存在" in note)
        assertTrue("3 个删没删没核实成功" in note)
        assertEquals("", deleteOutcomeNote(DeleteOutcome(
            1, 10, emptyList(), false)))
    }

    @Test
    fun canonicalDedupeAliasesButKeepsSymlinkEntry() {
        val root = Files.createTempDirectory("ap-dedupe").toFile()
        try {
            val real = File(root, "real").apply { mkdirs() }
            val apk = File(real, "a.apk").apply { writeText("x") }
            val aliasDir = File(root, "alias")
            val link = File(real, "link.apk")
            val dangling = File(real, "dangling.apk")
            val made = runCatching {
                Files.createSymbolicLink(
                    aliasDir.toPath(), real.toPath())
                Files.createSymbolicLink(link.toPath(), apk.toPath())
                Files.createSymbolicLink(
                    dangling.toPath(),
                    File(real, "nope.apk").toPath())
            }.isSuccess
            org.junit.Assume.assumeTrue(made)
            // 同一文件经别名目录出现：只算一个
            assertEquals(1, dedupeCanonical(listOf(
                apk, File(aliasDir, "a.apk"))).size)
            // 符号链接条目和目标是两个条目，不能去重掉
            assertEquals(2, dedupeCanonical(listOf(apk, link)).size)
            // 同一链接经别名目录出现：只算一个
            assertEquals(1, dedupeCanonical(listOf(
                link, File(aliasDir, "link.apk"))).size)
            assertTrue(canonicalKey(apk) != canonicalKey(link))
            // 悬空链接算存在，本来不存在的不算
            assertTrue(entryPresent(dangling))
            assertFalse(entryPresent(File(real, "gone.apk")))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun batchedScanDeclaresHiddenAndSymlinkSkips() {
        val root = Files.createTempDirectory("ap-skip").toFile()
        try {
            File(root, ".hidden").mkdirs()
            File(root, ".hidden/in.apk").writeText("x")
            val real = File(root, "real").apply { mkdirs() }
            File(real, "y.apk").writeText("x")
            File(root, ".top.apk").writeText("x")
            val made = runCatching {
                Files.createSymbolicLink(
                    File(root, "linkdir").toPath(), real.toPath())
            }.isSuccess
            org.junit.Assume.assumeTrue(made)
            val state = ScanBatchState(root)
            val hits = mutableListOf<File>()
            var guard = 0
            while (!state.done && guard++ < 100) {
                hits += scanStorageBatch(
                    root.canonicalFile, setOf("apk"), "", state,
                    batchEntries = 2, batchMs = 60000)
            }
            assertTrue(state.done)
            // 隐藏目录/符号链接目录没进必须计数声明，不能静默漏
            assertEquals(1, state.hiddenSkipped)
            assertEquals(1, state.symlinkSkipped)
            // 隐藏文件本身和普通文件照常命中
            assertEquals(setOf(".top.apk", "y.apk"),
                hits.map { it.name }.toSet())
            // 排除目录按要求跳过，不算漏扫
            val dl = File(root, "Download").apply { mkdirs() }
            File(dl, "d.apk").writeText("x")
            val state2 = ScanBatchState(root)
            val hits2 = mutableListOf<File>()
            guard = 0
            while (!state2.done && guard++ < 100) {
                hits2 += scanStorageBatch(
                    root.canonicalFile, setOf("apk"), "", state2,
                    batchEntries = 100, batchMs = 60000,
                    excludeCanonPaths =
                        setOf(dl.canonicalPath))
            }
            assertFalse(hits2.any { it.name == "d.apk" })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deleteScopeMultiDirAndExcludeDownload() {
        assertEquals(listOf("Documents"),
            deleteScopeSpec("删除Documents里全部apk").relDirs)
        assertEquals(listOf("DCIM", "Pictures"),
            deleteScopeSpec("删除相册里全部照片").relDirs)
        assertEquals(listOf("DCIM", "Pictures"),
            deleteScopeSpec("删除DCIM和Pictures全部照片").relDirs)
        assertEquals(listOf("Movies", "Music"),
            deleteScopeSpec("删除Movies和Music全部文件").relDirs)
        assertEquals(listOf("Download", "Documents"),
            deleteScopeSpec("删除下载目录和Documents全部apk")
                .relDirs)
        // 整个存储时目录只是举例，不缩小；排除下载单独生效
        val whole = deleteScopeSpec(
            "删除手机存储全部apk，包括下载目录所有文件夹")
        assertEquals(listOf(""), whole.relDirs)
        assertFalse(whole.excludeDownload)
        val excl = deleteScopeSpec("删除全部apk，排除下载目录")
        assertEquals(listOf(""), excl.relDirs)
        assertTrue(excl.excludeDownload)
        assertEquals(listOf("Documents"),
            deleteScopeSpec("删除Documents全部apk，排除下载")
                .relDirs)
        // 文件名里的 Music 不是目录；删除下载不误判排除
        assertEquals(listOf(""),
            deleteScopeSpec("删除Music.pdf").relDirs)
        assertFalse(deleteScopeSpec("删除下载目录全部apk")
            .excludeDownload)
        assertTrue(deleteScopeSpec("删除相册全部照片").specific)
        assertFalse(deleteScopeSpec("删除全部apk").specific)
    }

    @Test
    fun fileNameVerbGluedAndAllPlusName() {
        // 动词粘连：删除报告.pdf -> 报告.pdf，粘连形态留作候选
        val glued = explicitFileNameCandidates("删除报告.pdf")
        assertEquals("报告.pdf", glued?.primary)
        assertEquals(listOf("删除报告.pdf"), glued?.alternates)
        // 全部+文件名：删全部同名，不扩大成 pdf 类型批量
        assertEquals("报告.pdf",
            explicitFileNameCandidates("删除全部报告.pdf")?.primary)
        assertEquals("报告.pdf",
            explicitFileNameCandidates("全部报告.pdf")?.primary)
        // 全部.apk 是类型说法，不是具体文件
        assertNull(explicitFileNameCandidates("删除全部.apk文件"))
        assertNull(explicitFileNameCandidates("删除全部apk文件"))
        assertEquals("报告.pdf",
            explicitFileNameCandidates("删除下载目录报告.pdf")
                ?.primary)
        assertEquals("报告.pdf",
            explicitFileNameCandidates("删除Documents里的报告.pdf")
                ?.primary)
        assertEquals("报告.pdf",
            explicitFileNameCandidates("删除文件 报告.pdf")?.primary)
        // 带序号副本整名认
        assertEquals("报告 (1).pdf",
            explicitFileNameCandidates("删除报告 (1).pdf")?.primary)
        assertEquals("Foo.apk (2)",
            explicitFileNameCandidates("删除Foo.apk (2)")?.primary)
        // 版本号不是文件名
        assertNull(explicitFileNameCandidates("删除旧包v1.2"))
    }

    @Test
    fun oldPackageAndCopyBranchesDoNotSteal() {
        assertTrue(isOldPackageRequest(
            "删除下载目录旧安装包只留最新版"))
        assertTrue(isOldPackageRequest("删除旧apk只留最新"))
        // 具体路径/具体文件名/非安装包不抢
        assertFalse(isOldPackageRequest("删除/Download/旧包.apk"))
        assertFalse(isOldPackageRequest("删除旧包.pdf"))
        assertFalse(isOldPackageRequest("删除旧照片只留最新"))
        assertTrue(isLatestOnlyNonPackage("删除旧照片只留最新"))
        assertFalse(isLatestOnlyNonPackage(
            "删除旧安装包只留最新版"))
        // 副本：前缀模式放行，具体文件/路径/点名副本不抢
        assertTrue(isDuplicateCopyRequest(
            "删除下载目录里AP2.apk带序号副本"))
        assertFalse(isDuplicateCopyRequest("删除重复报告.pdf"))
        assertFalse(isDuplicateCopyRequest(
            "删除/Download/AP2.apk (2)副本"))
        assertFalse(isDuplicateCopyRequest(
            "删除Foo.apk (2)副本"))
    }

    @Test
    fun keywordStripsScopeAndVerb() {
        assertEquals("报告", deleteKeywordInText("删除相册里的报告"))
        assertEquals("报告",
            deleteKeywordInText("删除Documents里的报告"))
        assertEquals("报告", deleteKeywordInText("删报告"))
        assertEquals("报告",
            deleteKeywordInText("删除下载目录里的报告文件"))
    }

    @Test
    fun shellFindExcludesDownloadAndSeesSymlinks() {
        val cmd = shellFindCommand(
            "/storage/emulated/0", setOf("apk"), "", 300,
            listOf("/storage/emulated/0/Download"))
        assertTrue("! -path '/storage/emulated/0/Download'" in cmd)
        assertTrue("-type l" in cmd)
        assertTrue("-iname '*.apk'" in cmd)
    }
}
