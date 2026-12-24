package com.xlm.aperiolite

import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.ResultAudience
import com.xlm.aperiolite.tools.CodePreviewLogic
import com.xlm.aperiolite.tools.CodePreviewTool
import com.xlm.aperiolite.tools.ToolQueueItem
import com.xlm.aperiolite.tools.modelMetaMisuse
import com.xlm.aperiolite.tools.toolQueueItemsFromCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 代码预览（2026-12-23 真机：虚拟屏跑个烟花代码被模型
 * 乱调写文件空参+当前屏幕，内部过程整屏上屏）。
 * 意图直达、本地模板、乱调拦截、过程不上屏全固化。
 */
class CodePreviewTest {

    @Test
    fun fireworksRequestDirect() {
        // 真机原句
        assertTrue(CodePreviewLogic.isRequest("虚拟屏跑个烟花代码"))
        assertEquals("fireworks",
            CodePreviewLogic.effectOf("虚拟屏跑个烟花代码"))
        assertTrue(CodePreviewLogic.isRequest("跑个烟花代码"))
        assertTrue(CodePreviewLogic.isRequest("帮我写个雪花动画"))
        assertTrue(CodePreviewLogic.isRequest("预览屏来个星空效果"))
        assertTrue(CodePreviewLogic.isRequest("运行这段代码"))
        assertTrue(CodePreviewLogic.isRequest("烟花代码"))
        assertTrue(CodePreviewLogic.isRequest("能不能跑个爱心动画"))
        // 工具不干扰模型：不直达抢答，只进相关短名单
        // 供模型按需调用，用不用模型决定
        val tools = listOf(CodePreviewTool())
        assertEquals(null,
            DirectRouter.route("虚拟屏跑个烟花代码", tools))
        assertTrue(ModelShortlist.pick(
            "虚拟屏跑个烟花代码", tools).tools
            .any { it.nameEn == "code_preview" })
    }

    @Test
    fun notRequestShapes() {
        // 问概念/讨论/否定不直达
        assertFalse(CodePreviewLogic.isRequest("烟花代码怎么写"))
        assertFalse(CodePreviewLogic.isRequest("写代码能赚钱吗"))
        assertFalse(CodePreviewLogic.isRequest("不要跑烟花代码"))
        assertFalse(CodePreviewLogic.isRequest("帮我写代码"))
        assertFalse(CodePreviewLogic.isRequest("打开虚拟屏"))
        assertFalse(CodePreviewLogic.isRequest("虚拟屏"))
        assertFalse(CodePreviewLogic.isRequest("今天天气怎么样"))
        assertFalse(CodePreviewLogic.isRequest(""))
    }

    @Test
    fun templatesReal() {
        for ((effect, _) in CodePreviewLogic.EFFECTS) {
            val html = CodePreviewLogic.templateHtml(effect)
            assertTrue(effect, html.contains("<canvas"))
            assertTrue(effect, html.contains("requestAnimationFrame"))
            assertTrue(effect, html.contains("KIND='$effect'"))
            // 无外部资源，离线真跑
            assertFalse(effect, html.contains("http://"))
            assertFalse(effect, html.contains("https://"))
        }
        val plan = CodePreviewLogic.plan("虚拟屏跑个烟花代码")
        assertEquals("烟花", plan.title)
        assertTrue(plan.html.contains("boom"))
    }

    @Test
    fun pastedCodeRuns() {
        val html = "<html><body><canvas id=\"c\"></canvas>" +
            "<script>var x=1;</script></body></html>"
        assertTrue(CodePreviewLogic.isRequest("跑一下这段 $html"))
        assertEquals("custom",
            CodePreviewLogic.plan("预览 $html").effect)
        val js = "```js\nconst c=document.createElement" +
            "('canvas');function draw(){requestAnimationFrame" +
            "(draw)}draw();\n```\n跑一下"
        assertTrue(CodePreviewLogic.isRequest(js))
        assertTrue(CodePreviewLogic.plan(js).html
            .contains("createElement"))
    }

    @Test
    fun irrelevantCallsBlocked() {
        val u = "虚拟屏跑个烟花代码"
        // 真机乱调两件全拦
        assertTrue(CodePreviewLogic.isIrrelevantCall(
            "write_file", "{\"text\":\"虚拟屏跑个烟花代码\"}", u))
        assertTrue(CodePreviewLogic.isIrrelevantCall(
            "screen", "{\"text\":\"读当前屏幕\"}", u))
        assertTrue(modelMetaMisuse("write_file", "{}", u))
        assertTrue(modelMetaMisuse("screen", "{}", u))
        // 代码预览本身放行
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "code_preview", "{\"text\":\"$u\"}", u))
        // 写文件空参/整句当文件名同类拦，真写文件放行
        assertTrue(CodePreviewLogic.isIrrelevantCall(
            "write_file", "{}", "清除手机垃圾"))
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "write_file",
            "{\"text\":\"写文件 备忘.txt：明天开会\"}",
            "写文件 备忘.txt：明天开会"))
        // 没提屏幕读屏拦，真读屏放行
        assertTrue(CodePreviewLogic.isIrrelevantCall(
            "screen", "{}", "查一下电量"))
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "screen", "{}", "当前屏幕有什么"))
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "screen", "{}", "打开虚拟屏"))
        // 模型决定用不用：其余工具不拦，不干扰发挥
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "system_status", "{}", "虚拟屏跑个烟花代码，顺便查电量"))
        assertFalse(CodePreviewLogic.isIrrelevantCall(
            "web_search", "{}", "虚拟屏跑个烟花代码"))
    }

    @Test
    fun queueSubstitutesPreview() {
        // 模型乱调两件，队列只留一件代码预览真办原任务
        val items = toolQueueItemsFromCalls(
            listOf(CodePreviewTool()),
            listOf("write_file" to "{\"text\":\"虚拟屏跑个烟花代码\"}",
                "screen" to "{\"text\":\"读当前屏幕\"}"),
            "虚拟屏跑个烟花代码")
        assertEquals(1, items.size)
        val run = items[0] as ToolQueueItem.Run
        assertEquals("code_preview", run.tool.nameEn)
        assertEquals("虚拟屏跑个烟花代码", run.arg)
    }

    @Test
    fun internalProcessStripped() {
        val raw = "1. 「写文件」失败：这样说\n" +
            "过程共 9 步 · 用时 9.8秒\n" +
            "工具进度 1/2\n" +
            "✓ 2. 08:15:38 调用模型（deepseek）生成回复\n" +
            "耗时 9.5秒\n" +
            "模型决定调用 2 个工具：write_file、screen\n" +
            "（1/2）正在调用工具「当前屏幕」\n" +
            "工具执行完：成功 1 件，失败 1 件\n" +
            "已打开代码预览：烟花（点画面放一朵烟花，返回键关闭）"
        val shown = CodePreviewLogic.stripInternalProcess(raw)
        assertTrue(shown.contains("已打开代码预览：烟花"))
        assertFalse(shown.contains("过程共"))
        assertFalse(shown.contains("工具进度"))
        assertFalse(shown.contains("调用模型"))
        assertFalse(shown.contains("耗时"))
        assertFalse(shown.contains("模型决定调用"))
        assertFalse(shown.contains("工具执行完"))
        // 结果汇总上屏口径同剥
        assertFalse(ResultAudience.forScreen(raw)
            .contains("过程共"))
        // 正常结果不误伤
        assertEquals("电量 97%，可用存储约 40GB",
            CodePreviewLogic.stripInternalProcess(
                "电量 97%，可用存储约 40GB"))
    }

    @Test
    fun screenshotProcessStrippedToResult() {
        // 2026-12-23 真机截图原话形状：过程整屏上屏，
        // 底部折叠条却显示过程共9步。剥完只剩结果：
        // 写文件失败主体 + 当前屏幕元素列表（元素本身
        // 是结果，不按内容删），教格式子句不留
        val raw = "（1/2）正在修改文件（write_file），" +
            "参数：虚拟屏跑个烟花代码\n" +
            "工具「写文件」（write_file）失败：" +
            "这样说：「写文件 备忘.txt：要写的内容」\n" +
            "耗时 0.1秒\n" +
            "● 7. 08:15:47\n" +
            "（2/2）正在调用工具「当前屏幕」（screen），" +
            "参数：读当前屏幕\n" +
            "进行中 · 已 0.1秒\n" +
            "工具「当前屏幕」（screen）完成\n" +
            "过程共9步·展开\n" +
            "1. 「写文件」失败：" +
            "这样说：「写文件 备忘.txt：要写的内容」\n" +
            "2. 「当前屏幕」当前屏可操作元素" +
            "（说「点第N个」）：\n" +
            "#1 设置（按钮·右上）\n" +
            "#2 搜索框（输入框·顶部）"
        assertEquals(
            "1. 「写文件」失败\n" +
                "2. 「当前屏幕」当前屏可操作元素" +
                "（说「点第N个」）：\n" +
                "#1 设置（按钮·右上）\n" +
                "#2 搜索框（输入框·顶部）",
            ResultAudience.forScreen(raw))
        // 纯过程剥层同样不留过程行（教格式归统一入口）
        val stripped = CodePreviewLogic.stripInternalProcess(raw)
        for (gone in listOf("正在修改文件", "write_file",
                "耗时", "08:15:47", "正在调用工具",
                "进行中", "过程共", "参数："))
            assertFalse(gone, stripped.contains(gone))
        assertTrue(stripped.contains("#1 设置"))
    }

    @Test
    fun processVariantsStripped() {
        // 同类过程形状逐行固化：每行单独剥完应为空
        val lines = listOf(
            "直达调用工具「写文件」（write_file），参数：备忘",
            "直达命中禁止工具「删系统」（delete_system），拒绝执行",
            "直达命中：写文件",
            "调用工具「写文件」（write_file）",
            "调用「发送短信」（sms_send）付款需确认，等你确认",
            "调用「发送短信」（sms_send）是看过外部内容后" +
                "要发送/删除，等你确认（后面还有 1 个）",
            "等你确认：发送短信（后面还有 2 个）",
            "等你确认…",
            "付款需确认，等你确认",
            "正在汇总工具结果…",
            "调用聊天模型（deepseek）汇总工具结果组织回复",
            "汇总结果生成回复",
            "工具跑完：成功 1 件，失败 1 件，汇总结果交给下一步",
            "工具执行完：成功 1 件，失败 1 件",
            "工具执行完成",
            "（系统计数：成功 1 件，失败 0 件）",
            "系统计数：成功 1 件，失败 0 件",
            "准备逐个调用 2 个工具…",
            "准备调用 2 个工具：写文件（write_file）、" +
                "当前屏幕（screen）",
            "模型决定调用 2 个工具：write_file、screen",
            "选工具模型选中 2 个工具：write_file、screen",
            "选工具模型判断：这句不用工具，直接聊天",
            "短句闲聊跳过选工具模型（不问 toolcall，" +
                "省一次请求）：直接由聊天模型（glm）回答",
            "自动工具路由：先让选工具模型（toolcall）" +
                "判断要不要调用工具，聊天模型（glm）负责说话",
            "正在自动选工具（toolcall，最多等 12 秒）…",
            "参数有问题，精准重试一次：content（文字）",
            "下一步：工具跑完，汇总结果生成回复",
            "下一步：继续第 2/3 个工具，全部跑完再汇总",
            "● 第 7 步 · 执行工具 · 已用时 0.1秒",
            "过程 · 用时 1.0秒",
            "● 生成回复 · 已用时 4.0秒",
            "[工具观察·真结果] 以下工具已真正执行",
            "[状态] 删文件 status=partial",
            "🕐 08:15 · 过程共 9 步 · 用时 0.2秒",
            "✓ 2. 08:15:38 调用模型（deepseek）生成回复",
            "7. 08:15:47",
            "耗时：1分05秒",
            "用时 9.8秒",
            "（耗时 0.1秒）",
            "这步已 0.1秒",
            "进行中·已0.1秒",
            "进行中（已 1分05秒）",
            "（1/2）修改文件（write_file），参数：备忘",
            "修改文件（write_file），参数：备忘",
            "正在修改文件 · 0.1秒",
            "✓「写文件」完成（1/2）",
            "✗「写文件」失败（1/2），接着下一个",
            "工具「写文件」执行失败",
            "模型第一个字到了（等了 1.2 秒），正在生成回复…",
            "调用模型（deepseek）生成回复，等待模型第一个字…",
            "分析第 1/3 段",
            "第 1/3 段分析完成",
            "追问承接本地答：上一件卡点说明",
            "…过程太长，后面的步骤省略（已记 60 步）",
            "收到你的话（打字）",
            "工具进度 1/2",
            "展开 ›")
        for (line in lines)
            assertEquals(line, "",
                CodePreviewLogic.stripInternalProcess(line))
        // 独立参数行紧跟过程行是参数回显，一并剥
        assertEquals("已打开代码预览：烟花",
            CodePreviewLogic.stripInternalProcess(
                "（1/2）正在修改文件\n" +
                    "参数：虚拟屏跑个烟花代码\n" +
                    "已打开代码预览：烟花"))
        // 行内系统计数括注只删括注，同行结果保留
        assertEquals("已办好 2 件",
            CodePreviewLogic.stripInternalProcess(
                "已办好 2 件（系统计数：成功 2 件，失败 0 件）"))
    }

    @Test
    fun normalReplyNotStripped() {
        // 屏幕元素列表本身是结果，原样保留
        val elements = "当前屏可操作元素（说「点第N个」）：\n" +
            "#1 设置（按钮·右上）\n" +
            "#2 搜索框（输入框·顶部）\n" +
            "#3 耗时统计（文字·中部）"
        assertEquals(elements, ResultAudience.forScreen(elements))
        // 代码块里写了过程字样也是代码，一字不动
        val code = "这是烟花代码：\n" +
            "```js\n" +
            "// 耗时 0.1秒\n" +
            "const s = \"工具「写文件」（write_file）" +
            "失败：示例\";\n" +
            "console.log(\"进行中 · 已 0.1秒\");\n" +
            "```\n" +
            "跑起来是烟花效果。"
        assertEquals(code, ResultAudience.forScreen(code))
        // 普通失败说明保留原因主体
        val failure = "「写文件」失败：内容是空的，未写入。" +
            "把要写的内容发我就能直接办。"
        assertEquals(failure, ResultAudience.forScreen(failure))
        // 失败语境的教格式子句剥掉，主体和句号保留
        assertEquals("没听清改什么，未修改。",
            ResultAudience.forScreen(
                "没听清改什么，未修改。这样说：" +
                    "「把 报告.docx 里的「旧文字」替换成" +
                    "「新文字」」或「给 报告.docx 追加一段：" +
                    "要加的内容」"))
        // 直达标注内部标记不上屏，教格式照样剥干净
        assertEquals("",
            ResultAudience.forScreen(
                "【直达执行失败·写文件】这样说：" +
                    "「写文件 备忘.txt：要写的内容」"))
        // 问怎么用/功能清单的这样说是正常答复，不剥
        assertEquals("这样说：「打开手电筒」",
            ResultAudience.forScreen("这样说：「打开手电筒」"))
        val features = "系统状态：看电量和存储。\n" +
            "这样说：电量 / 系统状态"
        assertEquals(features, ResultAudience.forScreen(features))
        // 讲原理/讲参数/行程时刻不是过程行
        for (line in listOf(
                "调用模型的方法是先填密钥，再选模型。",
                "选工具模型是负责挑工具的，聊天模型负责说话。",
                "直达命中率是 90%，比绕路快。",
                "工具「写文件」（write_file）是用来把内容" +
                    "写进文件的。",
                "等你确认：要不要删这 3 个文件？",
                "汇总结果如下：成功 2 件，失败 0 件。",
                "这个接口的参数：\n参数：name 是名字，" +
                    "age 是年龄",
                "1. 08:15:47 从家里出发\n2. 09:00:00 到车站",
                "跑完 5 公里（耗时 30 分钟），比上次快。",
                "任务进行中，预计明天完成。"))
            assertEquals(line, line,
                ResultAudience.forScreen(line))
    }

    @Test
    fun internalJudgmentNeverOnScreen() {
        // 内部判断话术永不上屏（兜底）：裸句、带「x」
        // 未执行：包装、队列编号包装、直达失败标签全剥
        for (line in listOf(
                "这句是在问能不能/是不是，未执行",
                "这句是在问能不能，未执行",
                "这句是在问能不能/是不是",
                "你说了不要/别做这件事，未执行",
                "你说了不要/别做这件事",
                "「手电筒」未执行：" +
                    "这句是在问能不能/是不是，未执行",
                "「手电筒」未执行：" +
                    "你说了不要/别做这件事，未执行",
                "1. 「手电筒」失败：「手电筒」未执行：" +
                    "这句是在问能不能/是不是，未执行",
                "【直达执行失败·手电筒】" +
                    "这句是在问能不能/是不是，未执行",
                "判断为疑问句，未执行",
                "判定为否定句，未执行")) {
            assertEquals(line, "",
                CodePreviewLogic.stripInternalProcess(line))
            assertEquals(line, "",
                ResultAudience.forScreen(line))
        }
        // 混在结果里只删判定行/判定句，其余结果保留
        assertEquals(
            "2. 「当前屏幕」当前屏可操作元素" +
                "（说「点第N个」）：\n#1 设置（按钮·右上）",
            ResultAudience.forScreen(
                "1. 「手电筒」失败：「手电筒」未执行：" +
                    "这句是在问能不能/是不是，未执行\n" +
                    "2. 「当前屏幕」当前屏可操作元素" +
                    "（说「点第N个」）：\n" +
                    "#1 设置（按钮·右上）"))
        assertEquals("手电筒这次没打开。",
            ResultAudience.forScreen(
                "手电筒这次没打开。" +
                    "这句是在问能不能/是不是，未执行。"))
        assertEquals("没打开。要开就说开手电筒。",
            ResultAudience.forScreen(
                "没打开。你说了不要/别做这件事，未执行。" +
                    "要开就说开手电筒。"))
        // 真失败原因不是判定话术，主体保留
        for (line in listOf(
                "「写文件」未执行：内容是空的，" +
                    "把要写的内容发我就能直接办。",
                "「发送短信」未执行：还没确认收件人。",
                "他问这句是在问能不能，我说是的。",
                "「这句是在问能不能/是不是，未执行」" +
                    "是内部判断话术，不该上屏。"))
            assertEquals(line, line,
                ResultAudience.forScreen(line))
    }

    @Test
    fun verificationBracketTailStripped() {
        // 核实括号尾巴不上屏，主体结果保留
        assertEquals("手电筒已打开",
            ResultAudience.forScreen(
                "手电筒已打开（已收到状态确认）"))
        assertEquals("手电筒已打开",
            ResultAudience.forScreen(
                "【直达执行·手电筒】手电筒已打开" +
                    "（已收到状态确认）"))
        assertEquals("已复制到剪贴板",
            ResultAudience.forScreen(
                "已复制到剪贴板（已回读核对）"))
        // 括号里还有真信息只删尾巴一段
        assertEquals("已保存备忘.txt（123 字节）",
            ResultAudience.forScreen(
                "已保存备忘.txt（123 字节，已回读核对）"))
        assertEquals("亮度已调到 50%" +
                "（手动亮度，自动亮度已关）",
            ResultAudience.forScreen(
                "亮度已调到 50%（手动亮度，自动亮度已关，" +
                    "已回读核对）"))
        assertEquals("「报告」已复制到剪贴板，可以粘贴了",
            ResultAudience.forScreen(
                "「报告」已复制到剪贴板（已回读核对），" +
                    "可以粘贴了"))
        // 非括号的核实说明、带未提交的括号不动；
        // 代码块里的尾巴字样是代码，不动
        for (line in listOf(
                "写完后已回读核对，内容一致。",
                "页面正文没变化（填写已回读核对，未提交）。",
                "```\n已复制到剪贴板（已回读核对）\n```"))
            assertEquals(line, line,
                ResultAudience.forScreen(line))
    }
}
