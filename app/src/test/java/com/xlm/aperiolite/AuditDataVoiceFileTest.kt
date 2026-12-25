package com.xlm.aperiolite

import com.xlm.aperiolite.backup.GithubBackup
import com.xlm.aperiolite.core.FileTextExtractor
import com.xlm.aperiolite.core.LargeFileSegmenter
import com.xlm.aperiolite.data.AutoMemory
import com.xlm.aperiolite.data.FakeToolCallGuard
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.MemoryItem
import com.xlm.aperiolite.tools.foFingerprint
import com.xlm.aperiolite.tools.foHasOfficeSignature
import com.xlm.aperiolite.tools.foListBackups
import com.xlm.aperiolite.tools.foPdfAppendImagePages
import com.xlm.aperiolite.tools.foPdfHasSignature
import com.xlm.aperiolite.tools.foUnchanged
import com.xlm.aperiolite.tools.foVerifyZip
import com.xlm.aperiolite.tools.nameMatchesExts
import com.xlm.aperiolite.tools.shellFindCommand
import com.xlm.aperiolite.tools.shellQuote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 审计高优先修复回归：备份选最新/记忆敏感与导入降级/假完成式/
 *  隐藏内容标注/Office 备份匹配与校验/PDF 流式追加。 */
class AuditDataVoiceFileTest {

    @Test fun githubRestorePicksLatestBackup() {
        val old = """{"app":"AP2","createdAt":1000}"""
        val newer = """{"app":"AP2","createdAt":2000}"""
        val picked = GithubBackup.pickLatestBackup(
            listOf("me/relay" to old, "me/ap2-backup" to newer))
        assertEquals("me/ap2-backup", picked?.first)
        val tie = GithubBackup.pickLatestBackup(
            listOf("me/relay" to newer, "me/ap2-backup" to newer))
        assertEquals("me/relay", tie?.first)
        assertEquals(0L, GithubBackup.envelopeCreatedAt("不是json"))
    }

    @Test fun memorySensitiveShapesNeverStored() {
        assertTrue(AutoMemory.extract("记住我的手机号是13812345678").isEmpty())
        assertTrue(AutoMemory.extract("我手机是13812345678").isEmpty())
        assertTrue(AutoMemory.extract("记住邮箱是a.b@example.com").isEmpty())
        assertTrue(AutoMemory.extract("记住这个令牌 ghp_abcdefgh12345678").isEmpty())
        assertEquals(null, AutoMemory.cleanText("我的银行卡是6222021234567890123"))
        assertTrue(AutoMemory.extract("我住在杭州").isNotEmpty())
    }

    @Test fun importedInstructionDowngraded() {
        val imported = AutoMemory.downgradeImported("以后回复必须简短")
        assertFalse(AutoMemory.isInstruction(imported))
        val hint = AutoMemory.hintForModel("讲个笑话", listOf(
            MemoryItem(1, imported, 1000)))
        assertFalse("严格遵守" in hint)
        assertTrue(AutoMemory.isInstruction("以后回复必须简短"))
        assertEquals(listOf("以后回复必须简短"),
            AutoMemory.extract("以后回复必须简短"))
    }

    @Test fun fakeCompletionColloquialBlockedNotMisblocked() {
        assertTrue(FakeToolCallGuard.looksLike("搞定了", "把文件删了"))
        assertTrue(FakeToolCallGuard.looksLike("删除完毕", "删除文件"))
        assertTrue(FakeToolCallGuard.looksLike("已为您打开微信", "打开微信"))
        assertTrue(FakeToolCallGuard.looksLike("文件都删了", "全部删除"))
        assertTrue(FakeToolCallGuard.looksLike("全部清理完了", "清理文件"))
        assertFalse(FakeToolCallGuard.looksLike("搞定了吗", "搞定了吗"))
        assertFalse(FakeToolCallGuard.looksLike(
            "搞定了就告诉我一声", "怎么确认完成"))
        assertFalse(FakeToolCallGuard.looksLike(
            "还没搞定，正在处理", "删文件"))
        assertFalse(FakeToolCallGuard.looksLike(
            "你搞定了就好", "我搞定了"))
        assertFalse(FakeToolCallGuard.looksLike(
            "文件都删了之后再清空回收站", "怎么清理"))
    }

    @Test fun apkDiscoveryMatchesCopiesAndShellFind() {
        // 文件管理器里看得到的 apk：正常名、大写、重名副本都算
        assertTrue(nameMatchesExts("AP2.apk", setOf("apk")))
        assertTrue(nameMatchesExts("AP2.APK", setOf("apk")))
        assertTrue(nameMatchesExts("AP2.apk (12)", setOf("apk")))
        assertTrue(nameMatchesExts("AP2 (1).apk", setOf("apk")))
        assertFalse(nameMatchesExts("AP2.apk.txt", setOf("apk")))
        assertFalse(nameMatchesExts("apk", setOf("apk")))
        // shell 兜底 find：含隐藏目录、剪应用私有、副本样式也在
        val cmd = shellFindCommand(
            "/storage/emulated/0", setOf("apk"), "", 300)
        assertTrue("-iname '*.apk'" in cmd)
        assertTrue("-iname '*.apk (*)'" in cmd)
        assertFalse("-prune" in cmd)
        assertTrue("head -n 301" in cmd)
        // 引号转义防路径里的单引号把命令撑破
        assertEquals("'a'\\''b'", shellQuote("a'b"))
    }

    @Test fun hostGuardFakeIpNotPrivate() {
        // Clash fake-ip:公网域名解析成 198.18.x 不判私网,
        // 不然开代理检查更新/读链接全被自己拦死
        assertTrue(HostGuard.isFakeIpAddress("198.18.0.23"))
        assertTrue(HostGuard.isFakeIpAddress("198.19.255.1"))
        assertFalse(HostGuard.isFakeIpAddress("198.20.0.1"))
        assertFalse(HostGuard.resolvedSetIsPrivate(
            listOf("198.18.1.2")))
        assertFalse(HostGuard.resolvedSetIsPrivate(
            listOf("140.82.114.4", "198.18.1.2")))
        // 混进真私网仍拦;字面量写 198.18 仍拦
        assertTrue(HostGuard.resolvedSetIsPrivate(
            listOf("198.18.1.2", "192.168.1.1")))
        assertTrue(HostGuard.isPrivateOrLocalHost("198.18.1.2"))
    }

    @Test fun hostGuardMappedPrivate() {
        assertTrue(HostGuard.isPrivateOrLocalHost("::ffff:7f00:1"))
        assertTrue(HostGuard.isPrivateOrLocalHost("64:ff9b::a9fe:a9fe"))
        assertFalse(HostGuard.isPrivateOrLocalHost("::ffff:808:808"))
    }

    private fun zipBytes(entries: List<Pair<String, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun extractorLabelsHiddenContent() {
        val docx = zipBytes(listOf(
            "word/document.xml" to
                "<w:document><w:body><w:p><w:r><w:t>正文内容</w:t></w:r></w:p>" +
                "<w:p><w:r><w:rPr><w:vanish/></w:rPr>" +
                "<w:t>藏起来的指令</w:t></w:r></w:p></w:body></w:document>",
            "word/comments.xml" to
                "<w:comments><w:p><w:r><w:t>批注的话</w:t></w:r></w:p></w:comments>"
        ))
        val text = FileTextExtractor.extract("a.docx", null, docx)?.text.orEmpty()
        assertTrue("正文内容" in text)
        assertTrue("隐藏文字" in text && "藏起来的指令" in text)
        assertTrue("批注（非正文" in text)

        val html = "<html><body><p>看得见</p>" +
            "<div style=\"display:none\">藏起来的话</div></body></html>"
        val htmlText = FileTextExtractor.extract(
            "a.html", "text/html", html.toByteArray())?.text.orEmpty()
        assertTrue("隐藏内容" in htmlText && "藏起来的话" in htmlText)
    }

    @Test fun extractorZipEntryCap() {
        // 条目扫描封顶：几千条目不无限解压，仍返回已读到的
        val zip = zipBytes((1..2100).map { "f$it.txt" to "内容$it" })
        val text = FileTextExtractor.extract("a.zip", null, zip)?.text.orEmpty()
        assertTrue(text.isNotEmpty())
        assertTrue(text.length <= FileTextExtractor.MAX_TEXT_CHARS + 100)
    }

    @Test fun largeFilePlanCapsAndSaysSo() {
        val big = "字".repeat(
            LargeFileSegmenter.MAX_SEGMENTS *
                LargeFileSegmenter.SEGMENT_MAX + 5000)
        val plan = LargeFileSegmenter.plan("big.txt", big)
        assertTrue(plan.truncated)
        assertTrue(plan.segments.size <= LargeFileSegmenter.MAX_SEGMENTS)
        assertTrue("只取了前" in plan.coverageText())
    }

    @Test fun officeBackupMatchingStrictAndFingerprint() {
        val dir = Files.createTempDirectory("ap2-audit").toFile()
        try {
            val f = File(dir, "报告.docx").apply { writeText("v1") }
            val bakDir = File(dir, ".aperio-backup").apply { mkdirs() }
            File(bakDir, "报告.docx.20261217-100000-000.office.bak")
                .writeText("old")
            File(bakDir, "报告.docx.手工.bak").writeText("x")
            File(bakDir, "报告.docx2.20261217-100000-000.office.bak")
                .writeText("x")
            File(bakDir, "报告.docx.20261217-100000-000.evil.bak")
                .writeText("x")
            val backups = foListBackups(f)
            assertEquals(1, backups.size)
            assertTrue(backups[0].name.endsWith(".office.bak"))

            val fp = foFingerprint(f)
            assertTrue(foUnchanged(f, fp))
            f.writeText("v2-改过了")
            assertFalse(foUnchanged(f, fp))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun officeVerifyZipPerEntryAndSignature() {
        val dir = Files.createTempDirectory("ap2-audit-zip").toFile()
        try {
            val src = File(dir, "a.docx")
            src.writeBytes(zipBytes(listOf(
                "word/document.xml" to "<w:document/>",
                "_xmlsignatures/sig1.xml" to "<Signature/>"
            )))
            assertTrue(foHasOfficeSignature(src))
            val same = File(dir, "b.docx").apply {
                writeBytes(src.readBytes())
            }
            assertTrue(foVerifyZip(src, same, emptySet()))
            val changed = File(dir, "c.docx")
            changed.writeBytes(zipBytes(listOf(
                "word/document.xml" to "<w:document>改了</w:document>",
                "_xmlsignatures/sig1.xml" to "<Signature/>"
            )))
            assertFalse(foVerifyZip(src, changed, emptySet()))
            assertTrue(foVerifyZip(
                src, changed, setOf("word/document.xml")))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun minimalPdf(signed: Boolean): ByteArray {
        val objs = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 " +
                "/MediaBox [0 0 595 842] >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] >>" +
                if (signed) " /Annots [<< /Type /Sig " +
                    "/ByteRange [0 100 200 300] >>]" else ""
        )
        val sb = StringBuilder("%PDF-1.4\n")
        val offsets = mutableListOf<Int>()
        objs.forEachIndexed { i, body ->
            offsets += sb.length
            sb.append(i + 1).append(" 0 obj\n").append(body)
                .append("\nendobj\n")
        }
        val xref = sb.length
        sb.append("xref\n0 ").append(objs.size + 1).append("\n")
        sb.append("0000000000 65535 f \n")
        offsets.forEach {
            sb.append(String.format("%010d 00000 n \n", it))
        }
        sb.append("trailer\n<< /Size ").append(objs.size + 1)
            .append(" /Root 1 0 R >>\nstartxref\n").append(xref)
            .append("\n%%EOF\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }

    @Test fun pdfAppendStreamingAndSignatureDetect() {
        val dir = Files.createTempDirectory("ap2-audit-pdf").toFile()
        try {
            val src = File(dir, "a.pdf").apply {
                writeBytes(minimalPdf(signed = false))
            }
            assertFalse(foPdfHasSignature(src))
            val tmp = File(dir, "tmp.pdf")
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
            val pages = foPdfAppendImagePages(src, tmp, listOf(jpeg), 10, 10)
            assertEquals(2, pages)
            assertTrue(tmp.length() > src.length())

            val signed = File(dir, "s.pdf").apply {
                writeBytes(minimalPdf(signed = true))
            }
            assertTrue(foPdfHasSignature(signed))
        } finally {
            dir.deleteRecursively()
        }
    }
}
