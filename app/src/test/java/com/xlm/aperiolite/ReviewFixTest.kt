package com.xlm.aperiolite

import com.xlm.aperiolite.backup.GithubBackup
import com.xlm.aperiolite.core.Channel
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.core.ChannelState
import com.xlm.aperiolite.core.ChannelStatus
import com.xlm.aperiolite.core.Need
import com.xlm.aperiolite.core.AutoToolRouter
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelToolSupport
import org.json.JSONObject
import com.xlm.aperiolite.data.AutoMemory
import com.xlm.aperiolite.data.ContextualDelete
import com.xlm.aperiolite.data.FakeToolCallGuard
import com.xlm.aperiolite.data.MemoryItem
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.historyForModel
import com.xlm.aperiolite.data.msgTraceDurationMs
import com.xlm.aperiolite.data.msgTraceSteps
import com.xlm.aperiolite.tools.ToolAntiLoop
import com.xlm.aperiolite.tools.contextualDeleteText
import com.xlm.aperiolite.tools.oldPackageDeleteIndexes
import com.xlm.aperiolite.tools.defaultTools
import com.xlm.aperiolite.tools.isCapabilityListRequest
import com.xlm.aperiolite.tools.normalizeModelToolName
import com.xlm.aperiolite.tools.toolFromModelCall
import com.xlm.aperiolite.voice.HeardText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 外部评审 1/2/3/4 条纯逻辑回归：历史截断、命令通道、备份到期、流式判定。 */
class ReviewFixTest {

    @Test fun historyTruncationKeepsRecentAndDropsLeadingAssistant() {
        val msgs = (1..50).flatMap {
            listOf(Msg("user", "问$it"), Msg("assistant", "答$it"))
        }
        val out = historyForModel(msgs, maxMsgs = 30, maxChars = 100_000)
        assertTrue(out.size <= 30)
        assertEquals("user", out.first().role)
        assertEquals("答50", out.last().text)
    }

    @Test fun shellNeverFallsBackToAccessibility() {
        assertEquals(listOf(Channel.ROOT, Channel.SHIZUKU),
            ChannelPolicy.order(Need.SHELL))
        val onlyAccessibility = listOf(
            ChannelStatus(Channel.ACCESSIBILITY, ChannelState.READY, ""))
        val pick = ChannelPolicy.pick(Need.SHELL, onlyAccessibility)
        assertTrue(pick is ChannelPolicy.Pick.NeedGuide)
    }

    @Test fun shortGreetingSkipsToolRouterButActionDoesNot() {
        // 2026-12-24 模型为主：寒暄也交选工具模型判断，
        // 规则不再替模型决定这句不用工具
        assertFalse(AutoToolRouter.shouldSkipRouter("你好"))
        assertFalse(AutoToolRouter.shouldSkipRouter("谢谢你的帮助"))
        assertFalse(AutoToolRouter.shouldSkipRouter("在吗"))
        assertFalse(AutoToolRouter.shouldSkipRouter("帮我打开微信"))
        assertFalse(AutoToolRouter.shouldSkipRouter("今天天气怎么样"))
        assertFalse(AutoToolRouter.shouldSkipRouter("查一下附近酒店"))
    }

    @Test fun backupDueLogic() {
        val day = 24L * 60 * 60 * 1000
        assertFalse(GithubBackup.isDue(0, 0, 10 * day))
        assertTrue(GithubBackup.isDue(0, 7, 10 * day))
        assertFalse(GithubBackup.isDue(9 * day, 7, 10 * day))
        assertTrue(GithubBackup.isDue(1 * day, 7, 10 * day))
        assertTrue(GithubBackup.isDue(20 * day, 7, 10 * day)) // 未来时间视为到期
    }

    @Test fun replyTraceParsesAndStripsForModel() {
        val trace = "1000\t收到你的话\n2500\t调用工具「找文件」（find_file）" +
            "\nbad-line\n0\t坏时刻\n4000\t执行完成"
        val steps = msgTraceSteps(trace)
        assertEquals(3, steps.size)
        assertEquals(1000L, steps.first().first)
        assertEquals(3000L, msgTraceDurationMs(trace))
        assertEquals(0L, msgTraceDurationMs("1000\t只有一步"))
        // 过程只给用户看：喂模型的历史剥掉时间和过程
        val out = historyForModel(listOf(
            Msg("user", "找 apk", at = 1000L),
            Msg("assistant", "找到了", at = 4000L, trace = trace)))
        assertTrue(out.all { it.at == 0L && it.trace.isEmpty() })
        assertEquals("找到了", out.last().text)
    }

    @Test fun modelContextParsedFromMetadataShapes() {
        assertEquals(262144L, ModelCapabilities.contextFromJson(
            JSONObject("{\"context_length\":262144}")))
        assertEquals(131072L, ModelCapabilities.contextFromJson(
            JSONObject("{\"max_model_len\":\"131072\"}")))
        assertEquals(1048576L, ModelCapabilities.contextFromJson(
            JSONObject("{\"inputTokenLimit\":1048576}")))
        assertEquals(200000L, ModelCapabilities.contextFromJson(
            JSONObject("{\"top_provider\":{\"context_length\":200000}}")))
        // 输出上限不是上下文，不能冒充
        assertEquals(0L, ModelCapabilities.contextFromJson(
            JSONObject("{\"max_tokens\":8192}")))
        assertEquals(0L, ModelCapabilities.contextFromJson(JSONObject("{}")))
    }

    @Test fun heardTextFixesHomophonesAndPicksCandidate() {
        assertEquals("打开微信", HeardText.normalize("嗯，小欧小欧打卡威信"))
        assertEquals("打开抖音", HeardText.normalize("打开斗音"))
        assertEquals("全部删除 apk 安装包",
            HeardText.normalize("全部删掉 a p k 安转包"))
        assertEquals("去高德地图搜附近酒店",
            HeardText.normalize("那个去高得地图收一下附近酒店")
                .replace("搜一下", "搜"))
        // 正常聊天用词不乱改：打卡上班、全选文字
        assertEquals("打卡上班", HeardText.normalize("打卡上班"))
        assertEquals("全选文字", HeardText.normalize("全选文字"))
        // 候选：置信度接近时选命中命令词的一条
        assertEquals("打开微信", HeardText.pickBest(
            listOf("打开威信", "打开微信"), floatArrayOf(0.9f, 0.85f)))
    }

    @Test fun streamUnsupportedDetection() {
        assertTrue(ModelToolSupport.looksLikeStreamUnsupported(
            400, "Streaming is not supported for this model"))
        assertFalse(ModelToolSupport.looksLikeStreamUnsupported(
            400, "model not found"))
        assertFalse(ModelToolSupport.looksLikeStreamUnsupported(
            500, "stream not supported"))
    }

    @Test fun memoryInstructionAlwaysFed() {
        val memories = listOf(
            MemoryItem(1, "以后回复简短点", 1000),
            MemoryItem(2, "我住在杭州", 2000)
        )
        // 话题与指令无关，长期指令也要喂；无关事实不硬塞
        val hint = AutoMemory.hintForModel("讲个笑话", memories)
        assertTrue("以后回复简短点" in hint)
        assertTrue("以限定词为准" in hint)
        assertFalse("严格遵守" in hint)
        assertFalse("我住在杭州" in hint)
    }

    @Test fun memoryExtractAndSlots() {
        assertTrue(AutoMemory.extract("我女儿叫小花").isNotEmpty())
        assertTrue(AutoMemory.extract("我生日是3月5号").isNotEmpty())
        assertEquals("住址", AutoMemory.slotOf("我搬到上海了"))
        assertEquals("住址", AutoMemory.slotOf("我住在杭州"))
        assertEquals("称呼", AutoMemory.slotOf("以后叫我阿明"))
        assertEquals("喝酒", AutoMemory.negationSubject("我不再喝酒了"))
        assertTrue(AutoMemory.isInstruction("以后不要用英文"))
        assertTrue(AutoMemory.isInstruction("每次回答先给结论"))
        assertFalse(AutoMemory.isInstruction("我住在杭州"))
        // 个人忌口不是给助手的全局命令，避免常驻指令误分类
        assertFalse(AutoMemory.isInstruction("我不要吃辣"))
        assertFalse(AutoMemory.isInstruction("我不喜欢喝咖啡"))
    }

    @Test fun screenEmptyArgsAndCapabilityListNotUnknown() {
        val tools = defaultTools()
        // 截图原句必须直达能力清单，不让模型乱选 screen
        assertTrue(isCapabilityListRequest("你检查下现在有什么工具"))
        assertTrue(isCapabilityListRequest("现在有哪些工具？"))
        assertFalse(isCapabilityListRequest("这个工具怎么用"))
        val cap = toolFromModelCall(tools, "screen", "",
            "你检查下现在有什么工具")
        assertEquals("capability_list", cap?.first?.nameEn)
        // screen 是真工具：空参数/{} 默认读当前屏幕，不报不认识
        assertEquals("读当前屏幕",
            toolFromModelCall(tools, "screen", "", "看看屏幕")?.second)
        assertEquals("读当前屏幕",
            toolFromModelCall(tools, "screen", "{}", "看看屏幕")?.second)
        assertEquals("screen",
            toolFromModelCall(tools, "read_screen", "{}", "看看屏幕")
                ?.first?.nameEn)
        // 功能问法变体也直达真清单
        assertTrue(isCapabilityListRequest("你能干什么"))
        assertTrue(isCapabilityListRequest("列一下你的功能"))
        assertTrue(isCapabilityListRequest("现在能用哪些功能"))
        // 截图原句：带「所有/插件」也必须直达真清单，
        // 不能落模型编「只有 4 个、其余插件调不了」
        assertTrue(isCapabilityListRequest("检查所有工具插件"))
        assertTrue(isCapabilityListRequest("检查全部插件"))
        assertTrue(isCapabilityListRequest("工具插件都有哪些"))
        assertTrue(isCapabilityListRequest("插件都有哪些"))
        assertTrue(isCapabilityListRequest("把所有工具列出来"))
        assertFalse(isCapabilityListRequest("删除所有插件"))
        assertFalse(isCapabilityListRequest("这个插件怎么用"))
        assertEquals("capability_list",
            toolFromModelCall(tools, "screen", "{}",
                "检查所有工具插件")?.first?.nameEn)
        val falseScope = "我这边能真正调用的工具只有服务端本轮" +
            "提供给会话的 4 个。其余 119 个是 AP2 直达层的插件工具，" +
            "不在我这个中转接口的清单里，我调不了。"
        assertTrue(FakeToolCallGuard.looksLike(
            falseScope, "检查所有工具插件"))
        assertTrue(FakeToolCallGuard.sanitizeAssistantHistory(falseScope)
            .contains("同一份清单"))
        assertFalse(FakeToolCallGuard.looksLike(
            "不是只有 4 个，核心和插件工具都能调用",
            "检查所有工具插件"))
        // 真机截图：模型说生图/视频工具没挂进来，必须拦并纠正
        val falseMedia = "可以，生图能办。但按我当前接到的这份" +
            "接口清单，视频生成这条线路没挂进来——我没有可用的" +
            "视频生成工具，所以视频做不了，不骗你。"
        assertTrue(FakeToolCallGuard.hasFalseMediaScope(falseMedia))
        assertTrue(FakeToolCallGuard.looksLike(falseMedia, "生成视频"))
        assertTrue(FakeToolCallGuard.replacementFor(falseMedia)
            .contains("generate_video"))
        assertTrue(FakeToolCallGuard.sanitizeAssistantHistory(falseMedia)
            .contains("同一份清单"))
        // 没配好模型/额度是真话，不当假分层拦
        assertFalse(FakeToolCallGuard.hasFalseMediaScope(
            "还没配好生图模型，配好就能生成图片"))
        // 没调工具声称图已生成，假完成拦截
        assertTrue(FakeToolCallGuard.looksLike(
            "图片已生成好了，在相册里", "来个蜡笔小新带墨镜啊"))
        // 幻觉名归一：前缀/驼峰/连字符/中文名/别名；真对不上不冒充
        assertEquals("screen",
            normalizeModelToolName(tools, "functions.readScreen"))
        assertEquals("screen",
            normalizeModelToolName(tools, "current-screen"))
        assertEquals("capability_list",
            normalizeModelToolName(tools, "能力清单"))
        assertEquals("capability_list",
            normalizeModelToolName(tools, "listCapabilities"))
        assertEquals("", normalizeModelToolName(tools, "weather_magic"))
        assertEquals("capability_list",
            toolFromModelCall(tools, "weather_magic", "{}",
                "你有什么功能")?.first?.nameEn)
    }

    @Test fun stopMarkerNotFedBackToModel() {
        // 真机截图：历史里系统写的「已停止」原样喂回 glm-4-flash，
        // 它照着学、之后每句只回已停止。清洗后不能再带停止标记。
        assertTrue(FakeToolCallGuard.isStopOnlyReply("已停止"))
        assertTrue(FakeToolCallGuard.isStopOnlyReply("已停止。"))
        assertFalse(FakeToolCallGuard.isStopOnlyReply("任务已停止，原因是超时"))
        assertEquals("（上一条没有回复完。）",
            FakeToolCallGuard.sanitizeAssistantHistory("已停止"))
        assertEquals("答了一半",
            FakeToolCallGuard.sanitizeAssistantHistory("答了一半\n（已停止）"))
        assertEquals("答了一半",
            FakeToolCallGuard.sanitizeAssistantHistory(
                "答了一半\n（你中途补充，已合并处理）"))
        val out = historyForModel(listOf(
            Msg("user", "在吗"), Msg("assistant", "已停止"),
            Msg("user", "??")), maxMsgs = 30, maxChars = 100_000)
        assertTrue(out.none { it.text.trim() == "已停止" })
    }

    @Test fun fakeDirectLabelBlockedAndContextualDelete() {
        // 截图：模型没调工具却仿冒直达标注假报已删，必须拦
        assertTrue(FakeToolCallGuard.looksLike(
            "【直达执行·删文件】已删除 Download 目录里 12 个副本",
            "现在删"))
        // 用户问标注本身，模型也不许带标签回答（讨论场景照拦，
        // 防顺势仿冒）；变体标注（空格/冒号/半角/零宽）同样拦
        assertTrue(FakeToolCallGuard.looksLike(
            "【直达执行·删文件】是系统加的标注",
            "【直达执行】是什么意思"))
        assertTrue(FakeToolCallGuard.looksLike(
            "【直达执行 ： 删文件】已删除 3 个", "现在删"))
        assertTrue(FakeToolCallGuard.looksLike(
            "[直达执行·删文件]已删除 3 个", "现在删"))
        assertTrue(FakeToolCallGuard.looksLike(
            "【直\u200b达执行·删文件】已删除 3 个", "现在删"))
        // 无标注纯文字假报也拦；正常复述/教程不拦
        assertTrue(FakeToolCallGuard.looksLike("删好了", "现在删"))
        assertTrue(FakeToolCallGuard.looksLike(
            "已打开微信了", "打开微信"))
        assertFalse(FakeToolCallGuard.looksLike(
            "已打开微信后，点击右上角的加号", "微信怎么加好友"))
        // 历史里带标注的完成式降级未核实，不替它担保
        assertTrue(FakeToolCallGuard.sanitizeAssistantHistory(
            "【直达执行·删文件】已删除 3 个文件")
            .startsWith("（未核实"))
        // 短句删除意图扩围，普通聊天不误伤
        assertTrue(ContextualDelete.isShortIntent("好，删"))
        assertTrue(ContextualDelete.isShortIntent("把这些删了"))
        assertTrue(ContextualDelete.isShortIntent("上面那些全删"))
        assertFalse(ContextualDelete.isShortIntent("可以删吗"))
        assertFalse(ContextualDelete.isShortIntent("不要全删"))
        // 「现在删」带上文范围合成明确指令（带序号副本单独认）
        val prev = "要清理的话，需要按文件名匹配 `*.apk (*)` " +
            "这类带序号的重名副本，直接从 Download 目录删。" +
            "你说一句“删除 Download 里所有 AP2.apk 开头的文件”就行。" +
            "要不要连 `(11)` 那些一起删？"
        assertEquals("删除下载目录里AP2.apk 带序号的副本",
            contextualDeleteText("现在删", prev))
        assertEquals("删除下载目录里全部apk",
            contextualDeleteText("全部删除",
                "下载目录里有 22 个 apk，要删除全部apk吗？"))
        // 截图原句：清单+「删副本那步没动它们」+最后问全部这11个，
        // 「删除」指的是最后的全部 apk，不能回头按清单第一个
        // Alienation.apk 当副本前缀去删带序号副本
        assertEquals("删除下载目录里全部apk",
            contextualDeleteText("删除",
                "- Alienation.apk（59.0MB）\n- 小山日记.apk（13.0MB）\n" +
                    "上面那批是普通的 .apk 文件，删 AP2 副本那一步没动它们。" +
                    "要一起删就说“删除下载目录里全部这11个apk”。"))
        // 前缀只认和副本绑在一起的名字，清单里的普通 apk 不算
        assertEquals("删除下载目录里AP2.apk 带序号的副本",
            contextualDeleteText("现在删",
                "下载目录里有 Alienation.apk、AP2.apk (12)、" +
                    "AP2.apk (11) 这些带序号副本，要删除吗？"))
        // 多个前缀的副本就不带前缀，按范围删
        assertEquals("删除下载目录里带序号的副本",
            contextualDeleteText("现在删",
                "下载目录里有 AP2.apk (12) 和 Foo.apk (3) " +
                    "两个带序号副本，要删除吗？"))
        // 没上文/上文没提删除/已删完：不猜着删
        assertEquals(null, contextualDeleteText("现在删", null))
        assertEquals(null, contextualDeleteText("现在删", "今天天气不错"))
        assertEquals(null, contextualDeleteText("现在删",
            "【直达执行·删文件】已删除 12 个副本"))
        assertEquals(null, contextualDeleteText("你好", prev))
        // 2026-12-24 真机截图：纯旧包清单没带删除词，
        // 「清除」指这份清单；旧包只留最新不能全删
        val listing = "NowBar-v1.7-signed.apk（72KB）\n" +
            "NowBar-v1.6-signed.apk（72KB）\n" +
            "NowBar-S20U-v1.2-complete.zip（31KB）\n" +
            "NowBar-v1.0-signed.apk（40KB）\n…还有 84 项没列"
        assertTrue(ContextualDelete.isShortIntent("清除"))
        assertEquals("删除下载目录里旧安装包只留最新版",
            contextualDeleteText(
                ContextualDelete.canonical("清除"),
                "下载目录旧安装包（只留最新版）：\n" + listing))
        // 没写旧/最新标记的纯清单也承接，apk+zip 整份删
        assertEquals("删除下载目录里全部apk和zip",
            contextualDeleteText("全部删除", listing))
        // 动词在前语序同类：「删除全部/清除全部/清空全部」
        for (w in listOf("删除全部", "清除全部", "清理全部",
                "清空全部", "删全部", "全清", "清空", "清掉它们"))
            assertTrue(w, ContextualDelete.isShortIntent(w))
        assertFalse(ContextualDelete.isShortIntent("不要删除全部"))
        // 清除失败提示后说「删除全部」：跳过失败提示的举例，
        // 还认前面那份旧包清单，不合成全部apk删掉最新版
        val scope = ContextualDelete.prevScopeText(listOf(
            "下载目录旧安装包（只留最新版）：\n" + listing,
            "没删：还差要删什么，上一条里也取不出明确范围，" +
                "未执行。请说清要删哪个文件或哪一类文件" +
                "（如「删除下载目录全部apk」）。"))
        assertEquals("删除下载目录里旧安装包只留最新版",
            contextualDeleteText(
                ContextualDelete.canonical("删除全部"), scope))
        // 旧包分组：每组留最高版本，单件不删，1.10>1.9
        val names = listOf("NowBar-v3.2-signed.apk",
            "NowBar-v3.10-signed.apk", "NowBar-v3.9-signed.apk",
            "AP-v0.53.185-signed.apk", "Foo.apk", "Foo.apk (2)")
        assertEquals(setOf(0, 2, 5), oldPackageDeleteIndexes(
            names, names.indices.map { it.toLong() }))
        // 删71个没扫完后「继续删/继续扫/删除全部」承接同一
        // 范围，不判没重复删、不教换说法
        val partial = "【直达执行·删文件】删了已扫到的 71 个" +
            "旧安装包，腾出 900MB，但没扫完，可能还有漏的，" +
            "再说一次继续删"
        for (w in listOf("继续删", "继续扫", "接着删", "删除全部"))
            assertTrue(w, ContextualDelete.isShortIntent(w))
        val pScope = ContextualDelete.prevScopeText(listOf(partial))
        assertEquals("删除下载目录里旧安装包只留最新版",
            contextualDeleteText(
                ContextualDelete.canonical("继续删"), pScope))
        assertEquals("删除下载目录里旧安装包只留最新版",
            contextualDeleteText(
                ContextualDelete.canonical("继续扫"), pScope))
        assertEquals("删除下载目录里旧安装包只留最新版",
            contextualDeleteText(
                ContextualDelete.canonical("删除全部"), pScope))
        // 普通扫描语境「继续扫」不当删除
        assertEquals(null, contextualDeleteText("继续扫",
            "下载目录里有 22 个 apk，还没扫完"))
        // 部分成功/没扫完不喂防绕圈（照提示继续不被封）
        assertTrue(ToolAntiLoop.madeProgress(
            "删了已扫到的 71 个旧安装包，但没扫完"))
        assertTrue(ToolAntiLoop.madeProgress(
            "文件太多没扫完，未删除。再说一次继续扫"))
        assertFalse(ToolAntiLoop.madeProgress("删除失败，没权限"))
    }

    @Test fun ap1AntiLoopFailureHintAndFakeClaim() {
        // 防绕圈封锁已删，只留失败恢复提示分类 + 禁止假报成功
        assertTrue("权限" in ToolAntiLoop.failureHint("没权限删"))
        assertTrue("声称未验证的操作已完成" in
            ToolAntiLoop.failureHint("没找到文件"))
        // 无工具调用却声称已办成（带数字）拦；老实说没删不拦；
        // 真结果汇总豁免标记不拦
        assertTrue(FakeToolCallGuard.looksLike(
            "已删除 Download 里 12 个副本，共 712MB", "现在删"))
        assertFalse(FakeToolCallGuard.looksLike(
            "没删掉，文件不存在，未删除", "现在删"))
        // 真结果汇总解读豁免完成式，但不豁免仿冒标注
        assertFalse(FakeToolCallGuard.looksLike(
            "已删除 12 个副本，共 712MB", "现在删",
            allowClaim = true))
        assertTrue(FakeToolCallGuard.looksLike(
            "【直达执行·删文件】已删除 12 个", "现在删",
            allowClaim = true))
        assertFalse(FakeToolCallGuard.looksLike(
            "删除文件的方法是先找到它再点删除", "怎么删除文件"))
    }
}
