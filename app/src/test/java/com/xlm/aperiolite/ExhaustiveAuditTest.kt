package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgGapFill
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.RecordEntryRouter
import com.xlm.aperiolite.core.TurnMaterial
import com.xlm.aperiolite.tools.CodePluginStore
import com.xlm.aperiolite.tools.ExternalTaint
import com.xlm.aperiolite.tools.GateDecision
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.gateDecision
import com.xlm.aperiolite.tools.paymentConfirmNeeded
import com.xlm.aperiolite.tools.toolFromModelCall
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 穷尽审计批（本地攒批）：导入后缀/子包/权限自动补、
 * 填入未装插件、工具短名单漏召回、参数剥离、确认弹窗。
 * 假名假数据。真机/真模型效果不在单测范围，报告里明说。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExhaustiveAuditTest {

    // ExternalTaint 是进程单例（意图/批准/污染标记）：
    // 每例前后清掉，不让别的测试的真实时间意图污染本类
    @Before fun clearTaintBefore() { ExternalTaint.clear() }
    @After fun clearTaintAfter() { ExternalTaint.clear() }

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val description: String = "",
        override val risk: Risk = Risk.CONFIRM,
        val onRun: (String) -> ToolResult =
            { ToolResult(true, "已办") }
    ) : Tool {
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":{}}"
        override fun match(text: String): Boolean = false
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            onRun(text)
    }

    private fun zipOf(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, text) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun manifest(
        name: String = "测试插件",
        main: String = "main.js",
        permissions: String = "[]",
        extra: String = ""
    ): String =
        "{\"toolpkg_id\":\"com.example.test\",\"display_name\":" +
            "{\"zh\":\"$name\"},\"version\":\"1.0.0\",\"main\":" +
            "\"$main\",\"permissions\":$permissions$extra}"

    private val plainCode =
        "// @name 测试插件\n// @permissions none\n" +
            "exports.run = function (p, h) { return '好'; };"

    // ---- 导入：改后缀 / 无后缀 / 子包 ----

    @Test fun importSuffixVariants() {
        val pkg = zipOf(mapOf(
            "manifest.json" to manifest(),
            "main.js" to plainCode))
        // 插件包无后缀 / 大写 .BIN / 双后缀都按内容认
        for (fileName in listOf("plugin", "plugin.BIN",
                "plugin.toolpkg.json", "plugin.txt")) {
            val (p, err) = CodePluginStore.parseImported(
                fileName, pkg)
            assertNotNull("$fileName 应能导入: $err", p)
        }
        // 脚本无后缀 / 改 .bin
        for (fileName in listOf("script", "script.bin",
                "script.zip")) {
            val (p, err) = CodePluginStore.parseImported(
                fileName, plainCode.toByteArray(Charsets.UTF_8))
            assertNotNull("$fileName 应能导入: $err", p)
        }
        // JSON 代码包改 .bin
        val json = "{\"name\":\"测试插件\",\"version\":\"1.0.0\"," +
            "\"code\":" + JSONObject.quote(plainCode) + "}"
        val (jp, jerr) = CodePluginStore.parseImported(
            "plugin.bin", json.toByteArray(Charsets.UTF_8))
        assertNotNull("JSON 改后缀应能导入: $jerr", jp)
        // BOM 头脚本：@permissions 声明认得出，敏感调用不误判
        val bomCode = "\uFEFF// @name 联网插件\n" +
            "// @permissions http_get\n" +
            "exports.run = function (p, h) {" +
            " return h.httpGet('https://example.com'); };"
        val (bp, berr) = CodePluginStore.parseImported(
            "net.bin", bomCode.toByteArray(Charsets.UTF_8))
        assertNotNull("BOM 脚本应能导入: $berr", bp)
        // 空文件 / 只有清单没代码明说拒
        assertNull(CodePluginStore.parseImported(
            "x.bin", ByteArray(0)).first)
        val (mp, merr) = CodePluginStore.parseImported(
            "manifest.json",
            manifest().toByteArray(Charsets.UTF_8))
        assertNull(mp)
        assertTrue(merr.contains("没有代码"))
    }

    @Test fun importWrapperFolderAndMainPaths() {
        // 外层套一层文件夹
        val wrapped = zipOf(mapOf(
            "oral/manifest.json" to manifest(),
            "oral/main.js" to plainCode))
        val (p, err) = CodePluginStore.parseImported(
            "oral.bin", wrapped)
        assertNotNull("套文件夹的包应能导入: $err", p)
        // 入口在子目录 / .mjs
        val subMain = zipOf(mapOf(
            "manifest.json" to manifest(main = "src/main.mjs"),
            "src/main.mjs" to plainCode))
        val (p2, err2) = CodePluginStore.parseImported(
            "x.toolpkg", subMain)
        assertNotNull("子目录入口应能导入: $err2", p2)
        // 入口不在包里明说拒
        val missing = zipOf(mapOf(
            "manifest.json" to manifest(main = "nope.js"),
            "main.js" to plainCode))
        val (p3, err3) = CodePluginStore.parseImported(
            "x.toolpkg", missing)
        assertNull(p3)
        assertTrue(err3.contains("不在包里"))
    }

    @Test fun importSubpackages() {
        val subExtra = ",\"subpackages\":[" +
            "{\"entry\":\"packages/a.js\",\"id\":\"a\"}," +
            "{\"entry\":\"packages/b.js\",\"id\":\"b\"}]"
        val main = "exports.registerToolPkg = function ()" +
            " { return true; };"
        val ok = zipOf(mapOf(
            "manifest.json" to manifest(extra = subExtra),
            "main.js" to main,
            "packages/a.js" to
                "exports.do_a = function (p) { return {ok:true,message:'a'}; };",
            "packages/b.js" to
                "exports.do_b = function (p) { return {ok:true,message:'b'}; };"))
        val (p, err) = CodePluginStore.parseImported("old.bin", ok)
        assertNotNull("多子包应能导入: $err", p)
        assertTrue(p!!.code.contains("do_a"))
        assertTrue(p.code.contains("do_b"))
        // 子包缺一个：明说拒，不装半个
        val missing = zipOf(mapOf(
            "manifest.json" to manifest(extra = subExtra),
            "main.js" to main,
            "packages/a.js" to
                "exports.do_a = function (p) { return {ok:true}; };"))
        val (p2, err2) = CodePluginStore.parseImported(
            "old.bin", missing)
        assertNull("子包缺失应拒: $p2", p2)
        assertTrue(err2.contains("子包"))
        // 子包敏感调用没声明仍拦；清单声明了就导入并补代码头
        val sensitiveSub = mapOf(
            "main.js" to main,
            "packages/a.js" to
                "exports.do_a = function (p) { return host.httpGet('https://example.com'); };",
            "packages/b.js" to
                "exports.do_b = function (p) { return {ok:true}; };")
        val (p3, err3) = CodePluginStore.parseImported("old.bin",
            zipOf(sensitiveSub + ("manifest.json" to
                manifest(extra = subExtra))))
        assertNull("子包敏感没声明应拦: $err3", p3)
        val (p4, err4) = CodePluginStore.parseImported("old.bin",
            zipOf(sensitiveSub + ("manifest.json" to manifest(
                permissions = "[\"http_get\"]", extra = subExtra))))
        assertNotNull("清单声明后子包应能导入: $err4", p4)
        assertTrue(p4!!.code.contains("@permissions http_get"))
    }

    // ---- 导入：没声明权限自动补 / 敏感仍拦 ----

    @Test fun importPermissionAutoFillAndSensitiveBlock() {
        fun script(body: String, header: String = ""): ByteArray =
            ("// @name 测试脚本\n" + header +
                "exports.run = function (p, host) { $body };")
                .toByteArray(Charsets.UTF_8)
        // 没声明只用日志+时间：自动补 log, now
        val (p1, e1) = CodePluginStore.parseImported("a.js",
            script("host.log('x'); return host.now();"))
        assertNotNull("日志+时间应自动补导入: $e1", p1)
        assertTrue(p1!!.code.startsWith(
            "// @permissions log, now"))
        // 没声明只用时间：自动补 now
        val (p2, e2) = CodePluginStore.parseImported("a.js",
            script("return host.now();"))
        assertNotNull(e2, p2)
        assertTrue(p2!!.code.startsWith("// @permissions now"))
        // 声明 none 但只用日志：自动补，不拒收
        val (p3, e3) = CodePluginStore.parseImported("a.js",
            script("host.log('x'); return '好';",
                "// @permissions none\n"))
        assertNotNull("声明 none 只用日志应自动补: $e3", p3)
        assertTrue(p3!!.code.contains("@permissions log"))
        // 声明 log 漏 now（低风险）：自动补齐
        val (p4, e4) = CodePluginStore.parseImported("a.js",
            script("host.log('x'); return host.now();",
                "// @permissions log\n"))
        assertNotNull(e4, p4)
        assertTrue(p4!!.code.contains("@permissions log, now"))
        // 敏感没声明仍拦：直调 / 方括号 / 拼接混淆 / 声明不够
        for ((label, bytes) in listOf(
            "直调联网" to script(
                "return host.httpGet('https://example.com');"),
            "方括号联网" to script(
                "return host['httpGet']('https://example.com');"),
            "拼接联网" to script(
                "return host['http'+'Get']('https://example.com');"),
            "声明log用联网" to script(
                "return host.httpGet('https://example.com');",
                "// @permissions log\n"),
            "声明none用写文件" to script(
                "return host.writeFile('a.txt','x');",
                "// @permissions none\n"),
            "没声明开应用" to script(
                "return host.openApp('微信');"),
            "没声明读共享文件" to script(
                "return host.readSharedFile('a.json');"))) {
            val (p, err) = CodePluginStore.parseImported(
                "a.js", bytes)
            assertNull("$label 应拦: $p", p)
            assertTrue("$label 应明说原因: $err", err.isNotEmpty())
        }
        // 别名声明 network = http_get，认
        val (p5, e5) = CodePluginStore.parseImported("a.js",
            script("return host.httpGet('https://example.com');",
                "// @permissions network\n"))
        assertNotNull("别名声明应认: $e5", p5)
        // 未知权限明说拒
        val (p6, e6) = CodePluginStore.parseImported("a.js",
            script("return '好';", "// @permissions fly\n"))
        assertNull(p6)
        assertTrue(e6.contains("未知权限"))
        // 清单/JSON 声明敏感、代码头没写：导入并补代码头
        val netCode = "// @name 联网插件\n" +
            "exports.run = function (p, host) {" +
            " return host.httpGet('https://example.com'); };"
        val (p7, e7) = CodePluginStore.parseImported("x.bin",
            zipOf(mapOf(
                "manifest.json" to manifest(
                    permissions = "[\"http_get\"]"),
                "main.js" to netCode)))
        assertNotNull("清单声明应导入: $e7", p7)
        assertTrue(p7!!.code.contains("@permissions http_get"))
        val json = "{\"name\":\"联网插件\",\"version\":\"1.0.0\"," +
            "\"permissions\":[\"http_get\"],\"code\":" +
            JSONObject.quote(netCode) + "}"
        val (p8, e8) = CodePluginStore.parseImported(
            "x.bin", json.toByteArray(Charsets.UTF_8))
        assertNotNull("JSON 声明应导入: $e8", p8)
    }

    // ---- 填入：未装插件提示 / 泛目标不劫持 ----

    @Test fun fillInMissingPluginVariants() {
        val capability = FakeTool("能力清单", "capability_list",
            risk = Risk.SAFE)
        // 具体登记类目标没装插件：明说没装+出路，不落清单
        for (text in listOf(
            "张三 44岁 根管300 填入口腔就诊登记工具",
            "填入库存台账：螺丝 100个",
            "把午饭35填入记账工具",
            "存入库存登记 螺丝100个",
            "加到口腔登记 张三300元",
            "填入考勤名册：李四 今天到岗")) {
            val hit = DirectRouter.route(text, listOf(capability))
            assertNotNull("$text 应有明说占位", hit)
            assertEquals(text, "record_entry_missing", hit!!.nameEn)
            val r = hit.run(ctx, "")
            assertFalse(r.ok)
            assertTrue("$text 应明说没装: ${r.text}",
                r.text.contains("没装"))
            assertTrue(r.text.contains("插件"))
        }
        // 没内容也没插件：同样明说没装，不假报填了
        val hit = DirectRouter.route("填入口腔就诊登记",
            listOf(capability))!!
        assertEquals("record_entry_missing", hit.nameEn)
        // 泛目标/已知应用不劫持成没装插件
        for (text in listOf("把这段话填入表格", "记入备忘录 明天开会",
            "把照片加到相册", "填入日历 明天九点开会"))
            assertNull(text,
                RecordEntryRouter.route(text, listOf(capability)))
        // 否定/疑问不解析成填入
        for (text in listOf("不要把张三填入口腔登记",
            "怎么填入口腔登记", "填入口腔登记吗",
            "填入口腔登记是什么意思"))
            assertNull(text, RecordEntryRouter.parse(text))
    }

    @Test fun fillInPoliteHeadNotPollutingContent() {
        var received = ""
        val plugin = FakeTool("口腔就诊登记",
            "script_0123456789abcdef", "录入就诊记录") { arg ->
            received = arg
            ToolResult(true, "已录入")
        }
        for (text in listOf(
            "能不能帮我把张三44岁根管300填入口腔登记",
            "请把张三44岁根管300填入口腔登记",
            "帮我把张三44岁根管300填入口腔登记")) {
            received = ""
            val hit = DirectRouter.route(text, listOf(plugin))
            assertNotNull(text, hit)
            val r = hit!!.run(ctx, text)
            assertTrue("$text 应填成: ${r.text}", r.ok)
            assertTrue("$text 信息本体应以张三开头: $received",
                received.startsWith("张三"))
        }
        // 插件真失败：明说没填入，不假报成功
        val failing = FakeTool("口腔就诊登记",
            "script_0123456789abcdef", "录入就诊记录") {
            ToolResult(false, "对方没准备好")
        }
        val hit = DirectRouter.route(
            "张三44岁根管300填入口腔登记", listOf(failing))!!
        val r = hit.run(ctx, "")
        assertFalse(r.ok)
        assertTrue(r.text.contains("没填入"))
    }

    // ---- 短名单漏召回 ----

    @Test fun shortlistMultiClauseReserveAndCaps() {
        // 多意图：第一件事噪声工具再多，第二件事的工具保名额
        val noise = (1..8).map {
            FakeTool("高铁票查询$it", "train_noise_$it",
                "查高铁票车次时刻票价")
        }
        val ledger = FakeTool("记账", "ledger", "记账收支")
        val sel = ModelShortlist.pick(
            "查高铁票，顺便记账", noise + ledger, pickLimit = 3)
        assertTrue("多意图第二件工具应进短名单: " +
            sel.tools.map { it.nameEn },
            sel.tools.any { it.nameEn == "ledger" })
        // 实测上限给大时封顶 64（2026-12-24 原封顶32），
        // 40 个全给，不再被更小封顶吞
        val many = (1..40).map {
            FakeTool("登记工具$it", "reg_$it", "登记记录")
        }
        assertEquals(40, ModelShortlist.pick(
            "登记一下", many, pickLimit = 64).pickedCount)
        assertEquals(20, ModelShortlist.pick(
            "登记一下", many, pickLimit = 20).pickedCount)
        // 说明后半的触发说法也召回（原只看前 200 字）
        val deep = FakeTool("包裹助手", "parcel_helper",
            "说明".repeat(150) + "快递查询物流跟踪")
        val sel2 = ModelShortlist.pick(
            "快递查询", listOf(deep,
                FakeTool("无关", "unrelated", "完全无关")))
        assertTrue(sel2.tools.any { it.nameEn == "parcel_helper" })
        // 口语短句清缓存召回存储清理
        val storage = FakeTool("存储清理", "storage_advice",
            "扫描存储清理缓存")
        val sel3 = ModelShortlist.pick("清缓存",
            listOf(storage) + noise)
        assertTrue(sel3.tools.any {
            it.nameEn == "storage_advice" })
    }

    // ---- 参数剥离 / 结构化字段保留 ----

    @Test fun modelParamsPreservedAndConfirmStripped() {
        val plugin = FakeTool("口腔就诊登记",
            "script_0123456789abcdef", "录入")
        // 插件多字段整包保留；普通 confirmed 保留；
        // 付款确认变体字段剥掉
        val hit = toolFromModelCall(listOf(plugin),
            "script_0123456789abcdef",
            "{\"text\":\"张三\",\"amount\":300,\"confirmed\":true," +
                "\"payment_confirmed\":true}",
            "填入口腔登记")!!
        assertTrue(hit.second.contains("\"amount\":300"))
        assertTrue(hit.second.contains("\"confirmed\":true"))
        assertFalse(hit.second.contains("payment_confirmed"))
        // 普通工具附加字段拼回文本，paid 业务字段不丢
        val ledger = FakeTool("记账", "ledger", "记账")
        val hit2 = toolFromModelCall(listOf(ledger), "ledger",
            "{\"text\":\"午饭\",\"amount\":35,\"paid\":true}",
            "记账午饭35")!!
        assertTrue(hit2.second.contains("午饭"))
        assertTrue(hit2.second.contains("amount：35"))
        assertTrue(hit2.second.contains("paid：true"))
        // 记账内容里的付款标记是数据，不剥
        val hit3 = toolFromModelCall(listOf(ledger), "ledger",
            "{\"text\":\"[已确认付款] 午饭35\"}", "记账")!!
        assertTrue(hit3.second.contains("[已确认付款]"))
        // 外部 MCP 严格口径：嵌套/双重编码里的确认字段都剥
        val mcp = FakeTool("外部服务", "mcp_call", "MCP")
        val hit4 = toolFromModelCall(listOf(mcp), "mcp_call",
            "{\"arguments\":\"{\\\"text\\\":\\\"下单\\\"," +
                "\\\"confirmed\\\":true," +
                "\\\"nested\\\":{\\\"userConfirmed\\\":true}}\"}",
            "调用外部服务")!!
        assertFalse(hit4.second.contains("confirmed"))
        assertFalse(hit4.second.contains("userConfirmed"))
        // ArgGapFill：保留业务字段，剥付款确认变体（含嵌套）
        val filled = ArgGapFill.fill(
            JSONObject("{\"confirmed\":true,\"paid\":false," +
                "\"payment_confirmed\":true," +
                "\"nested\":{\"confirmedPayment\":true}}"),
            emptySet(), TurnMaterial())
        assertTrue(filled.args.has("confirmed"))
        assertTrue(filled.args.has("paid"))
        assertFalse(filled.args.has("payment_confirmed"))
        assertFalse(filled.args.getJSONObject("nested")
            .has("confirmedPayment"))
        assertTrue(filled.strippedConfirms.isNotEmpty())
    }

    // ---- 确认弹窗：三条例外保留，其余放开 ----

    @Test fun confirmationGateScope() {
        // 只查/只看付款信息不弹
        for ((tool, arg) in listOf(
            "browser_read" to "查订阅价格",
            "browser_click" to "点击购买记录",
            "browser_click" to "点击支付方式",
            "pc_files" to "付款记录.pdf",
            "mcp_call" to "查询红包活动规则",
            "browser_fill" to
                "{\"fields\":{\"q\":\"鞋\"},\"submit\":true}",
            "screen" to "付款页面有什么"))
            assertFalse("$tool $arg 不应弹确认",
                paymentConfirmNeeded(tool, arg))
        // 付款终点要弹（含应用内点击/终端命令）
        for ((tool, arg) in listOf(
            "browser_click" to "点击付款",
            "browser_click" to "立即购买",
            "pc_mouse" to "点击提交订单",
            "mcp_call" to "确认付款 300元",
            "screen" to "点击确认付款",
            "ui_operate" to "长按「确认支付」",
            "terminal" to "curl -X POST 下单购买",
            "browser_fill" to
                "{\"cardNumber\":\"6222\",\"submit\":true}"))
            assertTrue("$tool $arg 应弹确认",
                paymentConfirmNeeded(tool, arg))
        // 生成/用户自己的删除发送不弹
        val gen = FakeTool("生成图片", "generate_image")
        assertEquals(GateDecision.RUN_DIRECT,
            gateDecision(gen, "生成国风美女"))
        val del = FakeTool("删文件", "delete_files")
        assertEquals(GateDecision.RUN_DIRECT,
            gateDecision(del, "删除下载目录全部apk"))
        val sms = FakeTool("发短信", "sms")
        assertEquals(GateDecision.RUN_DIRECT,
            gateDecision(sms, "发送短信给张三"))
        // 禁止级拒绝不弹确认
        val blocked = FakeTool("毁系统", "wipe_system",
            risk = Risk.BLOCK)
        assertEquals(GateDecision.REFUSED,
            gateDecision(blocked, "格式化"))
        // 外部内容触发填表提交先确认；用户自己说提交豁免；
        // 没外部污染不确认
        assertTrue(ExternalTaint.needsConfirm("browser_fill",
            "{\"submit\":true}", "看看这个页面", tainted = true))
        assertFalse(ExternalTaint.needsConfirm("browser_fill",
            "{\"submit\":true}", "提交这个表单", tainted = true))
        assertFalse(ExternalTaint.needsConfirm("browser_fill",
            "{\"submit\":true}", "看看这个页面", tainted = false))
    }
}
