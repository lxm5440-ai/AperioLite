package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.FollowUpLogic
import com.xlm.aperiolite.core.RecordEntryRouter
import com.xlm.aperiolite.tools.CodePlugin
import com.xlm.aperiolite.tools.CodePluginStore
import com.xlm.aperiolite.tools.CodePluginTool
import com.xlm.aperiolite.tools.SharedInboxLogic
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.capabilityWantAll
import com.xlm.aperiolite.tools.isDefaultOffBuiltin
import com.xlm.aperiolite.tools.isCapabilityListRequest
import com.xlm.aperiolite.tools.modelCallBlockReason
import com.xlm.aperiolite.tools.modelMetaMisuse
import com.xlm.aperiolite.tools.toolQueueItemsFromCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 2026-12-22 真机大病修复：填入登记回整屏能力清单、
 * 追问「？？接入app」不承接、内部排查上屏、口腔插件
 * 旧版包被拒。假名测试，不用真患者信息。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EntryFollowUpTest {

    // 真 Context（Robolectric），不拿 null 强转——Kotlin 非空类型会 NPE
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val description: String = "",
        override val risk: Risk = Risk.CONFIRM,
        val onRun: (String) -> ToolResult =
            { ToolResult(true, "已录入") }
    ) : Tool {
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":{}}"
        override fun match(text: String): Boolean = false
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            onRun(text)
    }

    private val oralPlugin = FakeTool(
        "口腔就诊登记", "script_0123456789abcdef",
        "口腔就诊登记直连：录入就诊记录")
    private val capability = FakeTool(
        "能力清单", "capability_list", risk = Risk.SAFE)
    private val tools = listOf(capability, oralPlugin)

    @Test fun fillInRoutesToPluginNotCapabilityList() {
        val text = "张三 男 44岁 左下6根管治疗 300元 填入口腔就诊登记工具"
        assertFalse(isCapabilityListRequest(text))
        val hit = DirectRouter.route(text, tools)
        assertNotNull(hit)
        assertEquals("口腔就诊登记", hit!!.name)
        assertEquals("script_0123456789abcdef", hit.nameEn)
    }

    @Test fun fillInShapesAndFieldOrder() {
        for (text in listOf(
            "把李四女6岁左上乳5拔乳牙80填入口腔登记",
            "填入口腔就诊登记：王五 35岁 右上1补牙200",
            "录入到口腔登记 赵六 12月10日全瓷冠3000欠1000",
            "300元 左下6根管治疗 张三44岁 记入口腔就诊登记",
            "张三44岁左下6根管治疗300登记到口腔登记",
            "把王五35岁右上1补牙200录入口腔就诊登记工具",
            "填入口腔登记：李四女6岁左上乳5拔乳牙80"
        )) {
            val hit = DirectRouter.route(text, tools)
            assertEquals(text, "口腔就诊登记", hit?.name)
        }
        // 疑问/讨论不直达
        assertNull(RecordEntryRouter.parse("怎么填入口腔登记"))
        assertNull(RecordEntryRouter.parse("填入口腔登记是什么意思"))
        // 泛目标不劫持
        assertNull(DirectRouter.route("把这段话填入表格", tools))
        assertNull(DirectRouter.route("把照片加到相册", tools))
    }

    @Test fun wrapperPassesContentOnlyAndReadsBack() {
        var received = ""
        val plugin = FakeTool("口腔就诊登记", "script_aaa",
            "录入就诊记录") { arg ->
            received = arg
            ToolResult(true, "已录入并验证")
        }
        val hit = DirectRouter.route(
            "张三 男 44岁 左下6根管治疗 300元 填入口腔就诊登记工具",
            listOf(plugin))!!
        val r = hit.run(ctx, "整句原话不该进插件")
        assertTrue(r.ok)
        assertTrue(received.contains("张三"))
        assertFalse(received.contains("填入"))
        assertTrue(r.text.contains("已填入「口腔就诊登记」"))
        assertTrue(r.text.contains("张三"))
    }

    @Test fun missingPluginSaysPlainlyWithWayOut() {
        val hit = DirectRouter.route(
            "张三 男 44岁 左下6根管治疗 300元 填入口腔就诊登记工具",
            listOf(capability))
        assertNotNull(hit)
        assertEquals("record_entry_missing", hit!!.nameEn)
        val r = hit.run(ctx, "")
        assertFalse(r.ok)
        assertTrue(r.text.contains("没装"))
        assertTrue(r.text.contains("插件"))
    }

    @Test fun missingContentAsksOnlyWhatsMissing() {
        val hit = DirectRouter.route("填入口腔就诊登记", tools)!!
        val r = hit.run(ctx, "")
        assertFalse(r.ok)
        assertTrue(r.text.contains("缺要填的信息"))
    }

    @Test fun realCapabilityQuestionStillWorks() {
        assertTrue(isCapabilityListRequest("你有什么功能"))
        assertTrue(isCapabilityListRequest("现在有哪些工具？"))
        assertTrue(isCapabilityListRequest("列出全部工具"))
        assertFalse(capabilityWantAll("你有什么功能"))
        assertTrue(capabilityWantAll("列出全部工具"))
        assertTrue(capabilityWantAll("详细列一下所有功能"))
    }

    @Test fun modelMetaMisuseInterceptedBackToTask() {
        val text = "张三 男 44岁 左下6根管治疗 300元 填入口腔就诊登记工具"
        assertTrue(modelMetaMisuse("capability_list", "{}", text))
        assertTrue(modelMetaMisuse("find_file",
            "{\"text\":\"$text\"}", text))
        assertTrue(modelMetaMisuse("check_app",
            "{\"text\":\"接入app\"}", "？？接入app"))
        // 真问/真查不误伤
        assertFalse(modelMetaMisuse("capability_list", "{}",
            "你有什么功能"))
        assertFalse(modelMetaMisuse("find_file",
            "{\"text\":\"报告文件\"}", "找一下报告文件"))
        assertFalse(modelMetaMisuse("check_app",
            "{\"text\":\"微信\"}", "微信装没装"))
        // 队列层：误调两件转回原任务一件真办，不上屏排查
        val items = toolQueueItemsFromCalls(tools, listOf(
            "capability_list" to "{}",
            "find_file" to "{\"text\":\"$text\"}",
            "capability_list" to "{}"
        ), text)
        assertEquals(1, items.size)
        val run = items[0] as ToolQueueItem.Run
        assertEquals("口腔就诊登记", run.tool.name)
    }

    @Test fun followUpInheritsPreviousTask() {
        val prev = "张三 男 44岁 左下6根管治疗 300元 填入口腔就诊登记工具"
        assertEquals(prev,
            FollowUpLogic.retryText("？？接入app", listOf(prev)))
        assertEquals(prev,
            FollowUpLogic.retryText("为什么没填进去", listOf(prev)))
        assertEquals(prev,
            FollowUpLogic.retryText("怎么没接入", listOf(prev)))
        assertNull(FollowUpLogic.retryText("打开微信", listOf(prev)))
        assertNull(FollowUpLogic.retryText("？？接入app",
            listOf("你有什么功能")))
        // 追问不是疑问句，不拦动作；问句守卫不教换说法
        assertFalse(DirectRouter.isQuestionForm("？？接入app"))
        assertTrue(DirectRouter.isQuestionForm("微信能打开吗"))
        val reason = modelCallBlockReason("微信能打开吗", "open_app")
        assertTrue(reason.isNotEmpty())
        assertFalse(reason.contains("直接说"))
        assertFalse(reason.contains("换说法"))
    }

    @Test fun codePluginNamePlusEntryVerbMatches() {
        val tool = CodePluginTool(CodePlugin(
            id = "oral1", name = "口腔就诊登记",
            description = "录入就诊记录",
            code = "// @permissions none\n" +
                "exports.run = function (p, h) { return 'ok'; };"))
        assertTrue(tool.match(
            "张三 44岁 左下6根管治疗300元 填入口腔就诊登记工具"))
        assertFalse(tool.match("今天天气怎么样"))
    }

    @Test fun pluginSlimDefaults() {
        // 常用默认开：改图/文件/搜索/电脑/登记相关
        for (id in listOf("imageedit", "files", "file_ops", "web",
            "pccontrol", "phone", "translate", "daily", "system",
            "mediagen", "videostudio", "ap1_app_manager"))
            assertFalse(id, isDefaultOffBuiltin(id))
        // 低频默认关收起（可展开一键开，不删功能）
        for (id in listOf("colorconv", "dns", "sensor", "pomodoro",
            "ap1_worldbook", "sshremote", "randomdecide"))
            assertTrue(id, isDefaultOffBuiltin(id))
        // 自加代码插件编号不在默认关名单，不受影响
        assertFalse(isDefaultOffBuiltin("com.aperio.oral_register.ap"))
    }

    @Test fun sharedFilePluginImportsAndAdvancedRejectedPlainly() {
        val code = """
            // @name 口腔就诊登记
            // @version 1.3.0
            // @description 直连录入
            // @match 口腔就诊登记
            // @permissions read_shared_file, write_shared_file
            exports.run = async function (params, host) {
              var r = host.readSharedFile("oral-inbox.json");
              if (!r.ok) return { ok: false, text: r.text };
              var w = host.writeSharedFile("oral-inbox.json", r.text);
              return { ok: w.ok, text: w.text };
            };
        """.trimIndent()
        assertEquals(
            listOf("read_shared_file", "write_shared_file"),
            CodePluginStore.detectedPermissions(code))
        val zip = ByteArrayOutputStream()
        ZipOutputStream(zip).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(("{\"toolpkg_id\":\"com.aperio.oral_register.ap\"," +
                "\"display_name\":{\"zh\":\"口腔就诊登记\"}," +
                "\"version\":\"1.3.0\",\"main\":\"main.js\"," +
                "\"permissions\":[\"read_shared_file\"," +
                "\"write_shared_file\"]}")
                .toByteArray(Charsets.UTF_8))
            z.closeEntry()
            z.putNextEntry(ZipEntry("main.js"))
            z.write(code.toByteArray(Charsets.UTF_8))
            z.closeEntry()
        }
        val (plugin, err) = CodePluginStore.parseImported(
            "口腔就诊登记插件-AP版.toolpkg", zip.toByteArray())
        assertEquals(err, "", err)
        assertNotNull(plugin)
        assertEquals("口腔就诊登记", plugin!!.name)
        // 旧版高级包拒收话术通俗、给新版出路、不甩内部术语
        val (bad, badErr) = CodePluginStore.parseImported(
            "old.js",
            ("// @permissions none\n" +
                "function registerToolPkg() { return true; }\n" +
                "exports.registerToolPkg = registerToolPkg;")
                .toByteArray(Charsets.UTF_8))
        assertNull(bad)
        assertTrue(badErr.contains("旧版"))
        assertTrue(badErr.contains("AP 版"))
        assertFalse(badErr.contains("ToolPkg"))
        assertFalse(badErr.contains("WASM"))
        assertFalse(badErr.contains("exports.run"))
    }

    @Test fun importSniffsContentNotSuffix() {
        // 下载时后缀被改：按内容认，不看后缀（真机反复拒收）
        val code = """
            // @name 改名插件
            // @version 1.0.0
            // @description 改后缀也能导入
            // @match 改名插件
            // @permissions none
            exports.run = async function (params, host) {
              return { ok: true, text: "好" };
            };
        """.trimIndent()
        // 1) 插件包改成 .bin：PK 魔数认包
        val zip = ByteArrayOutputStream()
        ZipOutputStream(zip).use { z ->
            z.putNextEntry(ZipEntry("manifest.json"))
            z.write(("{\"toolpkg_id\":\"com.example.renamed\"," +
                "\"display_name\":{\"zh\":\"改名插件\"}," +
                "\"version\":\"1.0.0\",\"main\":\"main.js\"," +
                "\"permissions\":[]}")
                .toByteArray(Charsets.UTF_8))
            z.closeEntry()
            z.putNextEntry(ZipEntry("main.js"))
            z.write(code.toByteArray(Charsets.UTF_8))
            z.closeEntry()
        }
        val (pkg, pkgErr) = CodePluginStore.parseImported(
            "oral-register.bin", zip.toByteArray())
        assertEquals(pkgErr, "", pkgErr)
        assertEquals("改名插件", pkg!!.name)
        // 2) JSON 代码包无后缀：{ 开头认代码包
        val json = "{\"name\":\"改名插件\",\"version\":\"1.0.0\"," +
            "\"code\":" + org.json.JSONObject.quote(code) + "}"
        val (jp, jsonErr) = CodePluginStore.parseImported(
            "oral-register", json.toByteArray(Charsets.UTF_8))
        assertEquals(jsonErr, "", jsonErr)
        assertEquals("改名插件", jp!!.name)
        // 3) 脚本改成 .zip：不是 PK 魔数就按脚本文本认
        val (sp, scriptErr) = CodePluginStore.parseImported(
            "oral-register.zip", code.toByteArray(Charsets.UTF_8))
        assertEquals(scriptErr, "", scriptErr)
        assertEquals("改名插件", sp!!.name)
        // 批量入口同样不看后缀：合集改名照常整批导入
        val many = CodePluginStore.parseImportedMany(
            "plugins.bin", ("[" + json + "]")
                .toByteArray(Charsets.UTF_8), emptyList())
        assertEquals(many.errors.toString(), 1, many.plugins.size)
    }

    @Test fun sharedInboxFailureKindsDistinguished() {
        // 权限缺失与对方没准备好必须分清，插件据此分别自救
        assertEquals("no-permission", SharedInboxLogic.failureKind(
            "Aperio 还没开「所有文件访问」 [shared:no-permission]"))
        assertEquals("not-found", SharedInboxLogic.failureKind(
            "对方应用还没准备好直连 [shared:not-found]"))
        assertEquals("", SharedInboxLogic.failureKind("已送达"))
    }

    @Test fun sharedInboxResolvesMediaStoreVariant() {
        val dir = Files.createTempDirectory("shared-inbox").toFile()
        try {
            // exact 不在、只有副本名时认副本，两边对齐同一份
            val variant = File(dir, "oral-inbox (1).json")
            variant.writeText("{}")
            assertEquals(variant,
                SharedInboxLogic.resolve(dir, "oral-inbox.json"))
            // exact 在时优先 exact
            val exact = File(dir, "oral-inbox.json")
            exact.writeText("{}")
            assertEquals(exact,
                SharedInboxLogic.resolve(dir, "oral-inbox.json"))
            // 都不在回 exact（上层报对方没准备好）
            exact.delete(); variant.delete()
            assertEquals(exact,
                SharedInboxLogic.resolve(dir, "oral-inbox.json"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun followUpRepeatedFailureNotVerbatim() {
        val fail = "没填入「口腔就诊登记」：还没连上"
        val prev = "【直达执行失败·口腔就诊登记】" + fail
        val shown = FollowUpLogic.escalateIfRepeated(prev, fail)
        assertTrue(shown.contains("自动重试"))
        assertTrue(shown != fail)
        // 不同结果不乱加话
        assertEquals("已录入", FollowUpLogic.escalateIfRepeated(
            prev, "已录入"))
    }
}
