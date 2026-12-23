package com.xlm.aperiolite

import com.xlm.aperiolite.tools.SkillGithubInstall
import com.xlm.aperiolite.tools.parseMcpStdioAdd
import com.xlm.aperiolite.tools.parseMcpStdioCall
import com.xlm.aperiolite.tools.parseWriteFileArgs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-23 真机截图：write_file 失败回「这样说：「写文件
 * 备忘.txt：要写的内容」」教格式。固化两条规矩：
 * 1) 解析放宽，形状不一也真写成，不因没冒号就失败；
 * 2) 失败文案只问缺的那一个关键信息，不给句式模板。
 */
class WriteFileParseTest {

    private fun assertArgs(
        text: String, name: String?, content: String?
    ) {
        val a = parseWriteFileArgs(text)
        assertEquals("name of <$text>", name, a.name)
        assertEquals("content of <$text>", content, a.content)
    }

    @Test
    fun colonFormStillWorks() {
        assertArgs("写文件 备忘.txt：明天开会", "备忘.txt", "明天开会")
        assertArgs("写文件 备忘.txt:明天开会", "备忘.txt", "明天开会")
        // 内容里带冒号/时间不被截断
        assertArgs("写文件 备忘.txt：12:30 开会", "备忘.txt", "12:30 开会")
        assertArgs("写文件 备忘.txt 12:30开会", "备忘.txt", "12:30开会")
    }

    @Test
    fun noColonFormsWork() {
        // 空格分隔、换行分隔
        assertArgs("写文件 备忘.txt 明天开会", "备忘.txt", "明天开会")
        assertArgs("写文件 备忘.txt\n明天开会", "备忘.txt", "明天开会")
        // 内容在文件名前面
        assertArgs("把明天开会写进备忘.txt", "备忘.txt", "明天开会")
        assertArgs("明天开会保存到备忘.txt", "备忘.txt", "明天开会")
        // 填充词
        assertArgs("写文件 备忘.txt 内容是明天开会", "备忘.txt", "明天开会")
        assertArgs("写文件 备忘.txt 写上明天开会", "备忘.txt", "明天开会")
        // 目录词不是内容
        assertArgs("写文件 备忘.txt 到下载目录：明天开会",
            "备忘.txt", "明天开会")
        // 正文以「写」开头不误剥
        assertArgs("写文件 备忘.txt：写一封信", "备忘.txt", "写一封信")
    }

    @Test
    fun noExtensionFormsWork() {
        assertArgs("写文件 备忘：明天开会", "备忘.txt", "明天开会")
        assertArgs("写文件 备忘 明天开会", "备忘.txt", "明天开会")
        assertArgs("写文件「备忘」明天开会", "备忘.txt", "明天开会")
        assertArgs("文件名：备忘.txt 内容：明天开会",
            "备忘.txt", "明天开会")
    }

    @Test
    fun jsonResidueWorks() {
        assertArgs("""{"text":"写文件 备忘.txt：明天开会"}""",
            "备忘.txt", "明天开会")
        assertArgs("""{"name":"备忘.txt","content":"明天\n开会"}""",
            "备忘.txt", "明天\n开会")
        assertArgs("""{"path":"/Download/备忘.txt","body":"明天开会"}""",
            "备忘.txt", "明天开会")
    }

    @Test
    fun contentMentionsDoNotHijackName() {
        // 内容里的版本号不当文件名
        assertArgs("版本1.2的内容写进备忘.txt",
            "备忘.txt", "版本1.2的内容")
        // 正文里的「名称：」不当标注
        assertArgs("写文件 备忘.txt：名称：张三",
            "备忘.txt", "名称：张三")
        // 写代码以 } 结尾不剥
        assertArgs("写文件 a.kt：fun x() {}", "a.kt", "fun x() {}")
    }

    @Test
    fun missingPartsAreNullForSingleQuestion() {
        // 有文件名缺内容：只问内容
        assertArgs("写文件 备忘.txt", "备忘.txt", null)
        // 有内容缺文件名：只问文件名
        assertArgs("写文件：明天开会", null, "明天开会")
        // 都缺
        assertArgs("写文件", null, null)
        assertArgs("", null, null)
    }

    @Test
    fun failureTextsDoNotTeachFormat() {
        val texts = listOf(
            parseMcpStdioAdd("添加本地MCP 文件服务 sh /sdcard/s.sh")
                .error,
            parseMcpStdioAdd("添加本地MCP 命令：sh s.sh").error,
            parseMcpStdioCall("调用本地MCP 服务", "服务").error,
            parseMcpStdioCall("调用本地MCP 服务 echo 散字", "服务")
                .error,
            SkillGithubInstall.rejectReason("https://example.com/x"),
            SkillGithubInstall.rejectReason("随便说说"))
        for (t in texts) {
            assertTrue("error text present", !t.isNullOrBlank())
            assertFalse("no 这样说 in <$t>", "这样说" in t!!)
            assertFalse("no 格式： in <$t>", "格式：" in t)
            assertFalse("no 例：「 in <$t>", "例：「" in t)
            assertFalse("no 如「 in <$t>", "如「" in t)
            assertFalse("no 未执行 in <$t>", "未执行" in t)
        }
        // MCP 命令只能用户给的安全意思保留
        assertTrue(parseMcpStdioAdd(
            "添加本地MCP 文件服务 sh /sdcard/s.sh")
            .error!!.contains("只能由你给出"))
        assertNull(parseMcpStdioAdd(
            "添加本地MCP 文件服务 命令：sh /sdcard/s.sh").error)
    }
}
