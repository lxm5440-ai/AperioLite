package com.xlm.aperiolite

import com.xlm.aperiolite.data.MsgAttachment
import com.xlm.aperiolite.data.attachmentLabel
import com.xlm.aperiolite.data.legacyAttachmentsFromText
import com.xlm.aperiolite.data.mergePendingAttachments
import com.xlm.aperiolite.data.sanitizeAttachments
import com.xlm.aperiolite.tools.WorkspaceFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 附件结构化记录 + 工作区文件树/读片段/精确替换改文件。 */
class AttachmentWorkspaceTest {

    @Test fun sanitizeCapsDedupesAndStripsBody() {
        val many = (1..15).map {
            MsgAttachment(name = "f$it.txt", mime = "text/plain",
                sizeBytes = it.toLong(), source = "extracted",
                ref = "extracted-text:10字")
        }
        assertEquals(10, sanitizeAttachments(many).size)
        val dup = sanitizeAttachments(listOf(many[0], many[0]))
        assertEquals(1, dup.size)
        // 本体误塞进 ref：只留 inline 引用，不把 base64 存进历史
        val body = sanitizeAttachments(listOf(MsgAttachment(
            name = "a.jpg", mime = "image/jpeg",
            ref = "data:image/jpeg;base64," + "A".repeat(500))))
        assertEquals("inline:image/jpeg", body[0].ref)
        // 坏名/坏 mime/负大小不崩
        val bad = sanitizeAttachments(listOf(
            MsgAttachment(name = "  "),
            MsgAttachment(name = "x.docx", mime = "不是mime",
                sizeBytes = -5, source = "乱填")))
        assertEquals(1, bad.size)
        assertTrue(bad[0].mime.contains("wordprocessingml"))
        assertEquals(0L, bad[0].sizeBytes)
        assertEquals("picker", bad[0].source)
    }

    @Test fun legacyMarkersMigrate() {
        val one = legacyAttachmentsFromText("看看\n[附照片：IMG_1.jpg]")
        assertEquals(1, one.size)
        assertEquals("image", one[0].kind)
        assertEquals("legacy", one[0].source)
        assertEquals(0L, one[0].sizeBytes)
        val multi = legacyAttachmentsFromText(
            "对比\n[附文件：a.pdf]\n[附视频：b.mp4]")
        assertEquals(2, multi.size)
        assertEquals("video", multi[1].kind)
        val analyzed = legacyAttachmentsFromText("分析文件「报告.docx」")
        assertEquals("报告.docx", analyzed[0].name)
        assertTrue(legacyAttachmentsFromText("普通聊天没附件").isEmpty())
    }

    @Test fun pendingMergeMultiFilesKeepImage() {
        var pending = listOf(MsgAttachment(
            name = "p.jpg", mime = "image/jpeg", kind = "image"))
        pending = mergePendingAttachments(pending, MsgAttachment(
            name = "a.txt", mime = "text/plain", source = "extracted"),
            emptySet())
        pending = mergePendingAttachments(pending, MsgAttachment(
            name = "b.txt", mime = "text/plain", source = "extracted"),
            emptySet())
        assertEquals(3, pending.size)
        // 新照片替旧照片，文件不动
        pending = mergePendingAttachments(pending, MsgAttachment(
            name = "p2.jpg", mime = "image/jpeg", kind = "image"),
            setOf("image"))
        assertEquals(listOf("a.txt", "b.txt", "p2.jpg"),
            pending.map { it.name })
        assertTrue(attachmentLabel(pending[0]).contains("a.txt"))
    }

    private fun tempWorkspace(): File {
        val root = Files.createTempDirectory("ap2-ws").toFile()
        File(root, "src").mkdirs()
        File(root, "src/Main.kt").writeText(
            (1..30).joinToString("\n") { "line$it" } + "\n")
        File(root, "README.md").writeText("# 项目\n关键词在这里\n")
        File(root, ".env").writeText("KEY=should-not-read\n")
        File(root, ".git").mkdirs()
        File(root, ".git/config").writeText("x")
        return root
    }

    @Test fun workspaceTreeReadSearch() {
        val root = tempWorkspace()
        try {
            val tree = WorkspaceFiles.tree(root)
            assertTrue(tree.ok)
            assertTrue(tree.text.contains("Main.kt"))
            assertTrue(tree.text.contains("跳过 1 个"))
            assertFalse(tree.text.contains("config"))
            val slice = WorkspaceFiles.readSlice(
                root, "src/Main.kt", 10, 5)
            assertTrue(slice.ok)
            assertTrue(slice.text.contains("共 30 行"))
            assertTrue(slice.text.contains("line10"))
            assertTrue(slice.text.contains("line14"))
            assertFalse(slice.text.contains("line15"))
            assertTrue(slice.text.contains("接着读"))
            val hit = WorkspaceFiles.search(root, "关键词")
            assertTrue(hit.ok && hit.text.contains("README.md:2"))
            // 密钥不读、逃逸不读
            assertFalse(WorkspaceFiles.readSlice(root, ".env").ok)
            assertFalse(WorkspaceFiles.readSlice(
                root, "../outside.txt").ok)
            assertNull(WorkspaceFiles.resolveIn(root, "../../etc"))
            val args = WorkspaceFiles.parseReadArgs(
                "工作区读 src/Main.kt 第10-40行")
            assertEquals("src/Main.kt", args.path)
            assertEquals(10, args.startLine)
            assertEquals(31, args.maxLines)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun workspaceEditExactOnceOnly() {
        val root = tempWorkspace()
        try {
            val ok = WorkspaceFiles.editExact(
                root, "README.md", "关键词在这里", "改好了")
            assertTrue(ok.ok)
            assertTrue(File(root, "README.md").readText()
                .contains("改好了"))
            assertTrue(ok.text.contains("新增 1 行"))
            // 找不到：不改
            val before = File(root, "README.md").readText()
            assertFalse(WorkspaceFiles.editExact(
                root, "README.md", "不存在的原文", "x").ok)
            assertEquals(before, File(root, "README.md").readText())
            // 多处命中：不猜不改
            File(root, "dup.txt").writeText("同\n同\n")
            val dup = WorkspaceFiles.editExact(
                root, "dup.txt", "同", "异")
            assertFalse(dup.ok)
            assertTrue(dup.text.contains("2 处"))
            assertEquals("同\n同\n", File(root, "dup.txt").readText())
            // 密钥/逃逸不改
            assertFalse(WorkspaceFiles.editExact(
                root, ".env", "KEY", "X").ok)
            assertFalse(WorkspaceFiles.editExact(
                root, "../x.txt", "a", "b").ok)
            val parsed = WorkspaceFiles.parseEditArgs(
                "工作区改文件 src/Main.kt\n<<<<<<<\nline1\n" +
                    "=======\nLINE1\n>>>>>>>")
            assertEquals("src/Main.kt", parsed?.path)
            assertEquals("line1", parsed?.oldText)
            assertEquals("LINE1", parsed?.newText)
            assertNull(WorkspaceFiles.parseEditArgs("工作区改文件"))
        } finally {
            root.deleteRecursively()
        }
    }
}
