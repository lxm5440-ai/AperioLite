package com.xlm.aperiolite

import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.TaskLearning
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.data.MsgAttachment
import com.xlm.aperiolite.data.sanitizeAttachments
import com.xlm.aperiolite.tools.WorkspaceFiles
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 2026-12-17 晚全功能电脑模拟审计修复的回归单测。 */
class SimAuditFixTest {

    private fun fakeTool(nameEn: String, risk: Risk, key: String) =
        object : Tool {
            override val name = nameEn
            override val nameEn = nameEn
            override val description = nameEn
            override val paramsSchema = "{}"
            override val risk = risk
            override fun match(text: String) = key in text
            override fun describe(text: String) = text
            override fun run(ctx: Context, text: String) =
                ToolResult(true, "ok")
        }

    @Test fun questionSafeWriteToolNotDirect() {
        val tools = listOf(
            fakeTool("chat_manage", Risk.SAFE, "删除对话"),
            fakeTool("capability_list", Risk.SAFE, "有什么功能"))
        assertNull(DirectRouter.route("删除对话旧名吗", tools))
        assertEquals("chat_manage",
            DirectRouter.route("删除对话旧名", tools)?.nameEn)
        assertEquals("capability_list",
            DirectRouter.route("你有什么功能吗", tools)?.nameEn)
    }

    @Test fun cancelHeadNotDirect() {
        val tools = listOf(
            fakeTool("delete_files", Risk.CONFIRM, "删除文件"))
        assertNull(DirectRouter.route("取消删除文件报告", tools))
        assertNull(DirectRouter.route("先不删除文件了", tools))
        assertEquals("delete_files",
            DirectRouter.route("删除文件报告", tools)?.nameEn)
    }

    @Test fun workspaceSymlinkEscapeBlocked() {
        val root = Files.createTempDirectory("ws-root").toFile()
        val outside = Files.createTempDirectory("ws-out").toFile()
        try {
            File(outside, "secret-note.txt").writeText("区外内容XYZ")
            File(root, "a.txt").writeText("区内内容")
            val linkOk = runCatching {
                Files.createSymbolicLink(
                    File(root, "linkdir").toPath(), outside.toPath())
                true
            }.getOrDefault(false)
            if (linkOk) {
                val tree = WorkspaceFiles.tree(root)
                assertFalse(tree.text.contains("secret-note.txt"))
                val search = WorkspaceFiles.search(root, "区外内容XYZ")
                assertFalse(search.text.contains("命中"))
            }
            assertTrue(WorkspaceFiles.isSecretFile("id_ed25519"))
            assertTrue(WorkspaceFiles.isSecretFile("cert.p12"))
            assertTrue(WorkspaceFiles.isSecretFile(".envrc"))
            assertTrue(WorkspaceFiles.isSecretFile("secrets.yaml"))
            assertFalse(WorkspaceFiles.isSecretFile("notes.txt"))
        } finally {
            root.deleteRecursively(); outside.deleteRecursively()
        }
    }

    @Test fun attachmentBase64NotStored() {
        val big = "A".repeat(600)
        val out = sanitizeAttachments(listOf(
            MsgAttachment("1", "a.png", "image/png", 10, "picker",
                big, "image")))
        assertEquals(1, out.size)
        assertTrue(out[0].ref.startsWith("inline:"))
    }

    @Test fun experienceDisableSticky() {
        TaskLearning.restore(emptyList())
        // 同域注入后连续失败 2 次停用，再记新失败仍停用
        TaskLearning.record("delete_files", "删除文件甲", true,
            "已删除，已核对")
        TaskLearning.hintFor("删除文件", forModel = true)
        TaskLearning.record("delete_files", "删除文件乙", false,
            "失败")
        TaskLearning.hintFor("删除文件", forModel = true)
        TaskLearning.record("delete_files", "删除文件丙", false,
            "失败")
        TaskLearning.record("delete_files", "删除文件丁", false,
            "失败")
        val snap = TaskLearning.snapshot()
        assertTrue(snap.isNotEmpty())
        assertFalse(snap.last().enabled)
        TaskLearning.restore(emptyList())
    }
}
