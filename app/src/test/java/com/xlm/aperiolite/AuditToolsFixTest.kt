package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.MediaGen
import com.xlm.aperiolite.data.ContextualSave
import com.xlm.aperiolite.data.ModelRoles
import com.xlm.aperiolite.data.RoleCandidate
import com.xlm.aperiolite.tools.BrowserClickTool
import com.xlm.aperiolite.tools.CodePlugin
import com.xlm.aperiolite.tools.CodePluginStore
import com.xlm.aperiolite.tools.CodePluginTool
import com.xlm.aperiolite.tools.GateDecision
import com.xlm.aperiolite.tools.OpenAppTool
import com.xlm.aperiolite.tools.PcControlTools
import com.xlm.aperiolite.tools.PluginFileTool
import com.xlm.aperiolite.tools.ReminderTool
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.defaultTools
import com.xlm.aperiolite.tools.gateDecision
import com.xlm.aperiolite.tools.isNaturalDraw
import com.xlm.aperiolite.tools.isNaturalTranslate
import com.xlm.aperiolite.tools.isNaturalVideo
import com.xlm.aperiolite.tools.mediaGenPrompt
import com.xlm.aperiolite.tools.modelCallBlockReason
import com.xlm.aperiolite.tools.parseRelativeReminderMinutes
import com.xlm.aperiolite.tools.parseSmsCompose
import com.xlm.aperiolite.tools.paymentConfirmNeeded
import com.xlm.aperiolite.tools.pickUniqueIndex
import com.xlm.aperiolite.tools.toolFromModelCall
import com.xlm.aperiolite.tools.workflowDangerReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审计高优先修复回归：直达优先级/误触发、模型硬闸门、付款确认等。 */
class AuditToolsFixTest {

    private fun fakeTool(nameEn: String, risk: Risk,
                         vararg keys: String): Tool = object : Tool {
        override val name = nameEn
        override val nameEn = nameEn
        override val description = ""
        override val paramsSchema = "{}"
        override val risk = risk
        override fun match(text: String) = keys.any { it in text }
        override fun describe(text: String) = nameEn
        override fun run(ctx: Context, text: String) =
            ToolResult(true, nameEn)
    }

    @Test fun contentHeadBeatsSafeSubstring() {
        val tools = listOf(
            fakeTool("system_status", Risk.SAFE, "电量"),
            fakeTool("datetime", Risk.SAFE, "现在几点"),
            fakeTool("translate_text", Risk.CONFIRM, "翻译"),
            fakeTool("web_search", Risk.SAFE, "搜索"),
            fakeTool("pc_type_text", Risk.CONFIRM, "在电脑上打字"),
            fakeTool("pc_status", Risk.SAFE, "电脑", "电量"),
            fakeTool("set_reminder", Risk.CONFIRM, "提醒我"))
        assertEquals("translate_text",
            DirectRouter.route("翻译电量", tools)?.nameEn)
        // 搜索结果必须回到 Agent 工具循环交给模型归纳，
        // DirectRouter 不直接执行 web_search。
        assertNull(DirectRouter.route("搜索现在几点", tools))
        assertEquals("pc_type_text",
            DirectRouter.route("在电脑上打字 电量", tools)?.nameEn)
        assertEquals("set_reminder",
            DirectRouter.route("明天7点提醒我查电量", tools)?.nameEn)
        assertEquals("system_status",
            DirectRouter.route("电量多少", tools)?.nameEn)
    }

    @Test fun questionAndNegationDoNotDirectAction() {
        val tools = listOf(
            fakeTool("open_camera", Risk.CONFIRM, "拍照"),
            fakeTool("media_control", Risk.CONFIRM, "下一首"),
            fakeTool("system_status", Risk.SAFE, "电量"))
        assertNull(DirectRouter.route("拍照吗", tools))
        assertNull(DirectRouter.route("能不能下一首", tools))
        assertNull(DirectRouter.route("不要拍照", tools))
        assertEquals("system_status",
            DirectRouter.route("电量多少吗", tools)?.nameEn)
        assertEquals("open_camera",
            DirectRouter.route("拍照", tools)?.nameEn)
    }

    @Test fun modelCallNegationQuestionHardGate() {
        val tools = defaultTools()
        assertNull(toolFromModelCall(tools, "open_app",
            "{\"app\":\"微信\"}", "不要打开微信"))
        assertTrue(modelCallBlockReason("不要打开微信", "open_app")
            .isNotEmpty())
        // 请求式祈使是请模型办（模型为主新口径）：模型
        // 已选工具时闸门放行；窄直达不抢答另见
        // DirectRouterNarrow20261224Test
        assertEquals("open_app", toolFromModelCall(tools, "open_app",
            "{\"app\":\"微信\"}", "能不能打开微信")?.first?.nameEn)
        assertEquals("open_app", toolFromModelCall(tools, "open_app",
            "{\"app\":\"微信\"}", "打开微信吗")?.first?.nameEn)
        assertNull(toolFromModelCall(tools, "open_app", "{}",
            "不要打开微信"))
        assertNull(toolFromModelCall(tools, "screen", "{}",
            "不要看屏幕"))
        assertEquals("open_app", toolFromModelCall(tools, "open_app",
            "{\"app\":\"微信\"}", "打开微信")?.first?.nameEn)
        // 停止词只看首句：粘贴模板正文的「不要旁白」是内容约束，
        // 不是用户叫停（2026-12-21 视频分镜模板误拦回归）
        val template = "# AP 视频工坊 · 指令分镜模板\n" +
            "用途：写剧本时照这个填。不要旁白独白，别转脸，不要编剧情。"
        assertTrue(modelCallBlockReason(template, "video_make")
            .isEmpty())
        assertEquals("open_app", toolFromModelCall(tools, "open_app",
            "{\"app\":\"微信\"}",
            "打开微信。不要旁白，不要独白")?.first?.nameEn)
        // 首句否定仍硬拦，后面再说做也不放行
        assertTrue(modelCallBlockReason("不要打开微信。打开微信",
            "open_app").isNotEmpty())
        assertNull(toolFromModelCall(tools, "open_app",
            "{\"app\":\"微信\"}", "不要打开微信。打开微信"))
        // 混合指令按分句拦：肯定分句放行、被否定那件拦
        // （2026-12-24 指令理解批，原整句一票否决已改）
        assertTrue(modelCallBlockReason("打开微信，不要删除文件",
            "open_app").isEmpty())
        assertTrue(modelCallBlockReason("打开微信，不要删除文件",
            "delete_files").isNotEmpty())
        // 疑问只看首句：模板正文的「是否/能不能」是内容不误拦
        val qTemplate = "# AP 视频工坊 · 指令分镜模板\n" +
            "检查是否竖屏、台词能不能念完、是不是一段一句。"
        assertTrue(modelCallBlockReason(qTemplate, "video_make")
            .isEmpty())
        // 长文本不算疑问：指令+剧本内容交给模型执行
        val longCmd = "能不能按这个剧本制作视频：" +
            "画面竖屏雪夜城墙少女望向远方等待剑光落下，".repeat(6) +
            "台词只有一句喊名字"
        assertTrue(longCmd.length > 120)
        assertTrue(modelCallBlockReason(longCmd, "video_make")
            .isEmpty())
        // 疑问不硬拦模型（2026-12-24 用户定死）：问
        // 状态/问方式后面带下令，模型自己判断直接办
        // 还是先答，闸门不再一票否决动作工具
        assertTrue(modelCallBlockReason("微信能打开吗。打开微信",
            "open_app").isEmpty())
        assertTrue(modelCallBlockReason("怎么打开微信。打开微信",
            "open_app").isEmpty())
        // 命令在首句、疑问在后面：放行首句那件
        assertEquals("open_app", toolFromModelCall(tools, "open_app",
            "{\"app\":\"微信\"}",
            "打开微信。能不能顺便看看消息")?.first?.nameEn)
    }

    @Test fun paymentKeywordsNeedConfirm() {
        val click = BrowserClickTool()
        assertTrue(paymentConfirmNeeded(click, "网页点击付款"))
        assertTrue(paymentConfirmNeeded("pc_mouse", "电脑鼠标点击支付"))
        assertEquals(GateDecision.NEED_CONFIRM,
            gateDecision(click, "网页点击 立即购买"))
        assertFalse(paymentConfirmNeeded(click,
            "网页点击 付款（确认付款）"))
        assertFalse(paymentConfirmNeeded(click, "网页点击 登录"))
        assertEquals(GateDecision.RUN_DIRECT,
            gateDecision(click, "网页点击 登录"))
    }

    @Test fun generationNoConfirmNaturalPhrasing() {
        // 用户 2026-12-21：生成不要确认、不要固定句式
        for (name in listOf("generate_image", "generate_video",
                "generate_image_ref", "video_make",
                "video_lipsync")) {
            val t = fakeTool(name, Risk.CONFIRM, "生成")
            assertEquals(GateDecision.RUN_DIRECT, gateDecision(t))
            assertEquals(GateDecision.RUN_DIRECT,
                gateDecision(t, "生成 国风美女"))
            assertFalse(paymentConfirmNeeded(name, "生成 国风美女"))
        }
        // 真付款仍确认
        assertTrue(paymentConfirmNeeded("browser_click", "点击付款"))
        assertFalse(paymentConfirmNeeded("pc_mouse", "点击下单"))
        // 自然说法直达
        assertEquals("generate_video",
            DirectRouter.naturalMediaGenTool("来个国风美女视频"))
        assertEquals("generate_video",
            DirectRouter.naturalMediaGenTool("把这段做成视频"))
        assertEquals("generate_video",
            DirectRouter.naturalMediaGenTool(
                "把这段做成视频：竹林细雨美女撑伞回眸"))
        assertEquals("generate_video",
            DirectRouter.naturalMediaGenTool("照这个画面来一段"))
        assertEquals("generate_image",
            DirectRouter.naturalMediaGenTool("照这个画面来一张"))
        assertEquals("generate_image",
            DirectRouter.naturalMediaGenTool("来个国风美女图"))
        assertEquals("generate_image",
            DirectRouter.naturalMediaGenTool("把这段画成图"))
        assertTrue(isNaturalVideo("来个国风美女视频"))
        assertTrue(isNaturalDraw("来个国风美女图"))
        // 讨论/提问/日常不误触发
        assertNull(DirectRouter.naturalMediaGenTool(
            "怎么生成视频"))
        assertNull(DirectRouter.naturalMediaGenTool(
            "生成视频的原理是什么"))
        assertNull(DirectRouter.naturalMediaGenTool("看个视频"))
        assertNull(DirectRouter.naturalMediaGenTool("来个电话"))
        assertNull(DirectRouter.naturalMediaGenTool("来个笑话"))
        assertNull(DirectRouter.naturalMediaGenTool(
            "不要生成视频"))
        assertNull(DirectRouter.naturalMediaGenTool(
            "做视频赚钱怎么样"))
        // 提示词剥自然头尾
        assertEquals("国风美女",
            mediaGenPrompt("来个国风美女视频", true))
        assertEquals("竹林细雨美女撑伞回眸",
            mediaGenPrompt("把这段做成视频：竹林细雨美女撑伞回眸",
                true))
        assertEquals("国风美女",
            mediaGenPrompt("来个国风美女图", false))
    }

    @Test fun workflowDangerUnattended() {
        val del = fakeTool("delete_files", Risk.CONFIRM, "删除")
        val term = fakeTool("terminal", Risk.CONFIRM, "终端")
        val sms = fakeTool("sms_compose", Risk.CONFIRM, "短信")
        val browser = fakeTool("browser_click", Risk.CONFIRM, "网页")
        val status = fakeTool("system_status", Risk.SAFE, "电量")
        // 定时与手动都维持原有口径：普通工具不额外加白名单/确认门槛。
        assertTrue(workflowDangerReason(del, "删除文件 a.txt", false)
            .isEmpty())
        assertTrue(workflowDangerReason(term, "终端执行 ls", false)
            .isEmpty())
        assertTrue(workflowDangerReason(sms, "发短信给10086", false)
            .isEmpty())
        assertTrue(workflowDangerReason(browser, "网页点击 提交订单",
            false).isNotEmpty())
        assertTrue(workflowDangerReason(status, "电量", false).isEmpty())
        assertTrue(workflowDangerReason(del, "删除文件 a.txt", true)
            .isEmpty())
        assertTrue(workflowDangerReason(browser, "网页点击 付款", true)
            .isNotEmpty())
    }

    @Test fun smsSeparatedNumberAndBody() {
        assertEquals("13800138000" to "晚上见",
            parseSmsCompose("发短信给138 0013 8000 晚上见"))
        assertEquals("13800138000" to "晚上7点见",
            parseSmsCompose("发短信给138-0013-8000：晚上7点见"))
        assertEquals("10086" to "余额100",
            parseSmsCompose("发短信给10086 余额100"))
        assertEquals("10086" to "",
            parseSmsCompose("发短信给10086"))
        assertNull(parseSmsCompose("发短信给张三"))
    }

    @Test fun pickUniqueMultiHit() {
        val labels = listOf("买菜", "买菜做饭", "交电费")
        assertEquals(0, pickUniqueIndex(labels, "1"))
        assertEquals(2, pickUniqueIndex(labels, "交电费"))
        // 精确命中一条优先于包含命中多条
        assertEquals(0, pickUniqueIndex(labels, "买菜"))
        assertEquals(-2, pickUniqueIndex(labels, "买"))
        assertEquals(-1, pickUniqueIndex(labels, "不存在"))
        assertEquals(-2, pickUniqueIndex(listOf("官网", "官网"), "官网"))
    }

    @Test fun pluginExportQuestionNoTrigger() {
        val tool = PluginFileTool()
        assertTrue(tool.match("导出全部插件到文件"))
        assertFalse(tool.match("导出全部插件到文件吗"))
        // 同类疑问尾巴一并守：？/行不行不是零歧义命令
        assertFalse(tool.match("导出全部插件到文件？"))
        assertFalse(tool.match("导出全部插件到文件行不行"))
        assertFalse(tool.match("导出插件有什么用"))
        assertFalse(tool.match("能不能导出全部插件到文件"))
        assertFalse(tool.match("不要导出全部插件到文件"))
    }

    @Test fun codePluginGenericTriggerAndBridgeObfuscation() {
        val generic = CodePluginTool(CodePlugin(
            id = "s1", name = "测试脚本",
            matchWords = listOf("打开"),
            code = "// @permissions log\n" +
                "exports.run=function(p,h){return 'x'}"))
        assertFalse(generic.match("打开微信"))
        assertTrue(generic.match("运行测试脚本"))
        val specific = CodePluginTool(CodePlugin(
            id = "s2", name = "天气脚本",
            matchWords = listOf("查天气脚本"),
            code = "// @permissions log\n" +
                "exports.run=function(p,h){return 'x'}"))
        assertTrue(specific.match("查天气脚本"))
        assertTrue(CodePluginStore.touchesBridgeObfuscated(
            "var b=globalThis['AP2'+'Host'];"))
        assertTrue(CodePluginStore.touchesBridgeObfuscated(
            "var b=window['AP2Host'];"))
        assertTrue(CodePluginStore.touchesBridgeObfuscated(
            "x.constructor.constructor('return this')()"))
        assertFalse(CodePluginStore.touchesBridgeObfuscated(
            "exports.run=function(p,host){host.log('hi');return 'x'}"))
        assertTrue("http_get" in CodePluginStore.detectedPermissions(
            "host['http'+'Get']('https://example.com')"))
    }

    @Test fun naturalPhrases() {
        assertTrue(OpenAppTool().match("把微信打开"))
        assertFalse(OpenAppTool().match("把微信打开吗"))
        assertEquals(10, parseRelativeReminderMinutes("10分钟后提醒我喝水"))
        assertEquals(30, parseRelativeReminderMinutes("半小时后叫我"))
        assertEquals(120, parseRelativeReminderMinutes("两小时后提醒我"))
        assertNull(parseRelativeReminderMinutes("明天提醒我"))
        assertTrue(ReminderTool().match("10分钟后提醒我喝水"))
        assertTrue(isNaturalTranslate("翻译hello"))
        assertTrue(isNaturalTranslate("把hello翻译成中文"))
        assertFalse(isNaturalTranslate("翻译软件哪个好"))
        assertTrue(isNaturalDraw("画猫"))
        assertTrue(isNaturalDraw("画个猫"))
        assertFalse(isNaturalDraw("画家是谁"))
        assertFalse(isNaturalDraw("画画技巧"))
        // 真机截图：口语生图说法没命中、模型假装生成
        assertTrue(isNaturalDraw("来个蜡笔小新带墨镜啊"))
        assertTrue(isNaturalDraw("生成一张猫的图片"))
        assertTrue(isNaturalDraw("来一张壁纸 山水"))
        assertTrue(isNaturalDraw("给我来个机器人拿着花"))
        assertFalse(isNaturalDraw("来个笑话"))
        assertFalse(isNaturalDraw("来个电话"))
        assertFalse(isNaturalDraw("生成图片怎么做"))
        assertTrue(isNaturalVideo("生成个视频海边日落"))
        assertTrue(isNaturalVideo("来一段猫跳舞的视频"))
        assertTrue(isNaturalVideo("拍个短视频 海浪"))
        assertFalse(isNaturalVideo("看视频"))
        assertFalse(isNaturalVideo("视频会议几点"))
        assertEquals("蜡笔小新带墨镜",
            mediaGenPrompt("来个蜡笔小新带墨镜啊", false))
        assertEquals("猫", mediaGenPrompt("生成一张猫的图片", false))
        assertEquals("海边日落",
            mediaGenPrompt("生成个视频海边日落", true))
    }

    @Test fun videoScenePromptDirectAndEmptyArgFallback() {
        // 真机：粘贴画面提示词不含触发词，模型空参反复失败
        val scene = "画面：二十五岁国风美女，丹凤眼柳叶眉，" +
            "桃花树下转身轻笑，电影柔光，竖屏9:16 | 角色：你来了"
        assertTrue(DirectRouter.isVideoScenePrompt(scene))
        assertTrue(DirectRouter.isVideoScenePrompt(
            "生成视频\n画面：竹林细雨，美女撑伞回眸"))
        assertTrue(DirectRouter.isVideoScenePrompt(
            "帮我生成\n二十五岁国风美女，红金汉服，" +
                "桃花树下转身轻笑，电影柔光，竖屏9:16"))
        assertEquals(2, DirectRouter.videoSceneLineCount(
            "画面：城墙少女 | 青槐：李扶摇！\n画面：雪夜提灯"))
        // 讨论提示词/生成文字活不直达生成
        assertFalse(DirectRouter.isVideoScenePrompt(
            "这段画面：美女回眸，怎么改更好"))
        assertFalse(DirectRouter.isVideoScenePrompt(
            "生成一篇文章讲国风美女和汉服文化，电影柔光"))
        assertFalse(DirectRouter.isVideoScenePrompt("画面：猫"))
        // 提示词剥画面标签，台词保留
        assertEquals("竹林细雨，美女撑伞回眸",
            mediaGenPrompt("画面：竹林细雨，美女撑伞回眸", true))
        assertEquals("竹林细雨，美女撑伞回眸",
            mediaGenPrompt("生成视频\n画面：竹林细雨，美女撑伞回眸",
                true))
        // 模型空参/填 prompt 字段都兜底，不报参数没给清；
        // 原话不含触发词也全文作 text（内容型工具）
        val tools = listOf(
            fakeTool("generate_video", Risk.CONFIRM, "生成视频"),
            fakeTool("delete_files", Risk.CONFIRM, "删除"))
        assertEquals(scene, toolFromModelCall(tools,
            "generate_video", "{}", scene)?.second)
        assertEquals("海边日落", toolFromModelCall(tools,
            "generate_video", "{\"prompt\":\"海边日落\"}",
            scene)?.second)
        // 动作工具空参乱调仍不拿原话硬塞
        assertNull(toolFromModelCall(tools, "delete_files",
            "{}", scene))
        // 多段剧本不拆成多件直达
        assertTrue(DirectRouter.routeAll(
            "画面：城墙少女 | 青槐：李扶摇！\n画面：雪夜提灯",
            tools).isEmpty())
    }

    @Test fun pcQuestionNoTrigger() {
        val tools = PcControlTools.tools()
        fun routed(text: String) =
            DirectRouter.route(text, tools)?.nameEn
        assertNull(routed("电脑关机了吗"))
        assertNull(routed("电脑重启了吗"))
        assertNull(routed("不要锁屏电脑"))
        assertEquals("pc_status", routed("电脑在线吗"))
        assertEquals("pc_control", routed("锁屏电脑"))
    }

    @Test fun videoToolOptimization() {
        // v0.53.167：默认竖屏真传参、3D国漫自动补词、先图后视频
        assertEquals("720x1280",
            com.xlm.aperiolite.core.MediaGen.videoSize("国风美女回眸"))
        assertEquals("1280x720",
            com.xlm.aperiolite.core.MediaGen.videoSize("横屏海边"))
        val e = com.xlm.aperiolite.core.MediaGen
            .enhancePrompt("国风美女桃花树下回眸", true)
        assertTrue("3D国漫漫剧风" in e && "精致五官" in e)
        assertTrue("竖屏9:16" in e && "无黑边" in e)
        val real = com.xlm.aperiolite.core.MediaGen
            .enhancePrompt("真人美女回眸", true)
        assertTrue("3D国漫" !in real)
        val land = com.xlm.aperiolite.core.MediaGen
            .enhancePrompt("海边日落", true)
        assertTrue("3D国漫" !in land)
        assertTrue(com.xlm.aperiolite.core.MediaGen
            .wantsImageFirst("国风美女视频"))
        assertTrue(!com.xlm.aperiolite.core.MediaGen
            .wantsImageFirst("不要先图，国风美女视频"))
        assertTrue(!com.xlm.aperiolite.core.MediaGen
            .wantsImageFirst("海边日落视频"))
        val long = com.xlm.aperiolite.core.MediaGen
            .enhancePrompt("国风美女" + "桃花".repeat(400), true)
        assertTrue(long.length <= 512 && "3D国漫" in long)
    }

    @Test fun referenceImageEditRequiresKnownEditEndpoint() {
        val support = com.xlm.aperiolite.data.MediaGenSupport
        assertTrue(support.supportsReferenceImageEdit(
            "https://api.openai.com/v1", "gpt-image-1"))
        assertFalse(support.supportsReferenceImageEdit(
            "https://api.openai.com/v1", "dall-e-3"))
        assertFalse(support.supportsReferenceImageEdit(
            "https://example.com/v1", "gpt-image-1"))
    }

    @Test fun mediaAutoPickBestQuality() {
        // v0.53.168：按现有模型自动选最好，flash/lite 不能
        // 排在同族正档前面；档位明示免费档
        val sup = com.xlm.aperiolite.data.MediaGenSupport
        assertTrue(sup.qualityScore("cogvideox-3", true) >
            sup.qualityScore("cogvideox-flash", true))
        assertTrue(sup.qualityScore("cogvideox-2", true) >
            sup.qualityScore("cogvideox-flash", true))
        assertTrue(sup.qualityScore(
            "doubao-seedance-1-0-pro-250528", true) >
            sup.qualityScore(
                "doubao-seedance-1-0-lite-t2v-250428", true))
        assertTrue(sup.qualityScore("kling-v2-1", true) >
            sup.qualityScore("cogvideox-flash", true))
        assertTrue(sup.qualityScore("veo-3.1-generate-preview",
            true) > sup.qualityScore("veo-2.0-generate-001", true))
        assertTrue(sup.qualityScore("sora-2-pro", true) >
            sup.qualityScore("sora-2", true))
        assertTrue(sup.qualityScore("cogview-4", false) >
            sup.qualityScore("cogview-3-flash", false))
        assertTrue(sup.qualityScore("gpt-image-1", false) >
            sup.qualityScore("cogview-3-flash", false))
        assertEquals("免费档",
            sup.qualityLabel("cogvideox-flash", true))
        assertEquals("低档", sup.qualityLabel(
            "doubao-seedance-1-0-lite-t2v-250428", true))
        // 日期串不能把低档顶成高分
        assertTrue(sup.qualityScore(
            "doubao-seedance-1-0-lite-t2v-250428", true) < 76)
    }

    @Test fun contextualToggleAndInternalHint() {
        // 去规则化瘦身：省略开关不再规则承接，整句放行
        // 模型靠状态摘要理解；失败恢复内部提示不外露
        val hist = listOf("打开手电筒",
            "【直达执行·手电筒】手电筒打开了")
        assertNull(DirectRouter.contextualToggleText("关闭", hist))
        assertNull(DirectRouter.contextualToggleText("关了它", hist))
        assertNull(DirectRouter.contextualToggleText("打开", hist))
        assertNull(DirectRouter.contextualToggleText("关掉",
            listOf("打开蓝牙", "蓝牙已打开")))
        assertNull(DirectRouter.contextualToggleText("关闭",
            listOf("今天天气怎么样", "晴天")))
        assertNull(DirectRouter.contextualToggleText("别关", hist))
        assertNull(DirectRouter.contextualToggleText("关了吗", hist))
        assertNull(DirectRouter.contextualToggleText(
            "关闭微信", hist))
        val fail = listOf(Triple("手电筒", false,
            "说清「打开手电筒」还是「关闭手电筒」" +
                "\n【失败恢复】这件没办成：改对参数只重试一次；" +
                "向用户明说没办成，禁止声称已完成。"))
        val userText = com.xlm.aperiolite.tools
            .formatToolQueueResults(fail)
        assertTrue("失败恢复" !in userText &&
            "禁止声称" !in userText)
        val modelText = com.xlm.aperiolite.tools
            .formatToolQueueResults(fail, forModel = true)
        assertTrue("【失败恢复】" in modelText)
    }

    @Test fun contextualSaveAndFastChat() {
        val prev = "用法：把代码存成美女.html\n```html\n<html>hi</html>\n```\n先说清楚"
        val direct = ContextualSave.directText(
            "你给我保存为html文件", prev)
        assertTrue(direct!!.startsWith("写文件 美女.html："))
        assertTrue("<html>hi</html>" in direct)
        assertTrue("先说清楚" !in direct)
        assertNull(ContextualSave.directText("保存联系人", prev))
        assertNull(ContextualSave.directText("怎么保存为html文件", prev))
        assertNull(ContextualSave.directText("保存上一条", ""))
        fun cand(id: String, model: String) = RoleCandidate(
            id, id, "https://api.example.com/v1", model, true)
        val slow = cand("a", "glm-5.4")
        val fast = cand("b", "glm-4.7-flash")
        assertEquals("b", ModelRoles.pickFastChat(
            listOf(slow, fast), "a")?.id)
        // 当前已是快档不抢用户选择
        assertNull(ModelRoles.pickFastChat(listOf(slow, fast), "b"))
        // 纯聊天不抢支持工具的慢模型
        assertNull(ModelRoles.pickFastChat(
            listOf(slow, cand("c", "glm-4-flash")), "a"))
    }

    @Test fun auditNaturalUnderstanding() {
        assertNull(DirectRouter.contextualToggleText(
            "关闭这个", listOf("打开手电筒")))
        assertTrue(ContextualSave.isIntent("保存"))
        assertTrue(ContextualSave.isIntent("存一下"))
        assertNull(DirectRouter.contextualRepeatText(
            "再来一次", listOf("打开微信")))
        assertTrue(ModelRoles.speedScore("gemini-2.5-pro") < 70)
        assertTrue(ModelRoles.speedScore("glm-4.7-flash") >= 70)
        // 请求式疑问是办事不是提问；疑问不硬拦模型
        // （死守卫已删），模型闸门一律放行
        assertTrue(modelCallBlockReason(
            "能不能帮我打开微信", "open_app").isEmpty())
        assertTrue(modelCallBlockReason(
            "可以把灯关了吗", "flashlight").isEmpty())
        assertTrue(modelCallBlockReason(
            "微信是什么", "open_app").isEmpty())
        // 直达防抢答窄形状仍认问状态形状 defer 给模型
        assertTrue(DirectRouter.isDirectQuestionShape("微信能打开吗"))
        // 视频版式否定优先、时长抓生成档
        assertEquals(MediaGen.Aspect.LANDSCAPE,
            MediaGen.aspectOf("不要竖屏，要横屏"))
        assertEquals(10, MediaGen.durationOf(
            "3秒后她回头，生成10秒视频"))
    }
}
