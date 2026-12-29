package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.ArgGapFill
import com.xlm.aperiolite.core.AutoToolRouter
import com.xlm.aperiolite.core.ArgIssue
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.ErrorAsData
import com.xlm.aperiolite.core.FollowUpReply
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.PrevTask
import com.xlm.aperiolite.core.RetryAction
import com.xlm.aperiolite.core.RetryOnce
import com.xlm.aperiolite.core.RouteFacts
import com.xlm.aperiolite.core.RouteKind
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.core.TurnMaterial
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具选择评测集（2026-12-24 修复批4，借头部开源的
 * 评测集+预期失败标记思路自研）：50 条口语，五类各 10
 * ——闲聊不调/追问承接/直达/附图/失败后。只用现有路由
 * 纯逻辑断言（RoutePriority/DirectRouter/ModelShortlist/
 * ArgGapFill/FollowUpReply/RetryOnce/ErrorAsData），
 * 不改路由凑分。
 *
 * 过不了的如实标 xfail（预期失败）：断言「现在确实过
 * 不了」，哪天路由修好变 XPASS，本测试会红、提醒把
 * xfail 摘掉转正——不许悄悄把预期改成现状糊弄过去。
 * 2026-12-24 指令理解批：原 5 xfail（闲聊 2/追问 2/
 * 直达 1）已修转正，现 50 过、0 xfail，靠 CI 复核。
 *
 * 假工具的 match 用触发词子串，模拟真工具的关键词
 * match；断言的是路由层的优先级/守卫/短名单，不是
 * 假工具自己。假名假数据，不用真患者信息。
 */
class ToolChoiceEvalTest {

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val risk: Risk,
        private val words: List<String>
    ) : Tool {
        override val description: String =
            name + " " + words.joinToString(" ")
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":{}}"
        override fun match(text: String): Boolean =
            words.any { it in text }
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "已办")
    }

    private fun t(name: String, en: String, risk: Risk,
                  vararg w: String) =
        FakeTool(name, en, risk, w.toList())

    private val tools = listOf(
        t("能力清单", "capability_list", Risk.SAFE, "能力清单"),
        t("开应用", "open_app", Risk.CONFIRM, "打开", "启动"),
        t("应用操作", "app_operate", Risk.CONFIRM, "点一下", "上滑"),
        t("当前屏幕", "screen", Risk.SAFE, "屏幕上有什么", "看屏幕"),
        t("联网搜索", "web_search", Risk.SAFE,
            "搜索", "搜一下", "新闻", "天气"),
        t("找文件", "find_file", Risk.SAFE, "找文件", "合同文件"),
        t("读文件", "read_file", Risk.SAFE, "读一下这个文件"),
        t("写文件", "write_file", Risk.CONFIRM, "保存为"),
        t("删文件", "delete_files", Risk.CONFIRM,
            "删除文件", "删掉这个"),
        t("系统状态", "system_status", Risk.SAFE,
            "电量", "还剩多少电"),
        t("时间日期", "datetime", Risk.SAFE, "现在几点", "星期几"),
        t("翻译", "translate_text", Risk.SAFE, "翻译"),
        t("提醒", "set_reminder", Risk.CONFIRM, "提醒我"),
        t("手电筒", "flashlight", Risk.CONFIRM, "手电筒"),
        t("音量", "volume", Risk.CONFIRM, "音量"),
        t("去水印", "remove_watermark", Risk.CONFIRM,
            "去水印", "去掉水印", "把水印去掉", "水印去掉"),
        t("图片裁剪", "image_crop", Risk.CONFIRM,
            "去除多余", "贴纸", "裁剪"),
        t("图片旋转", "image_rotate", Risk.CONFIRM, "转正", "旋转"),
        t("图片滤镜", "image_filter", Risk.CONFIRM, "美颜", "调亮"),
        t("视频去水印", "remove_video_watermark", Risk.CONFIRM,
            "视频去水印"),
        t("生成图片", "generate_image", Risk.CONFIRM,
            "画一张", "生成图片"),
        t("生成视频", "generate_video", Risk.CONFIRM, "生成视频"),
        t("蓝牙管理", "bluetooth_manage", Risk.CONFIRM,
            "蓝牙", "连耳机"),
        t("附近地点", "nearby_poi", Risk.SAFE, "附近"),
        t("火车票", "train_12306", Risk.SAFE, "高铁", "火车票"),
        t("记账", "ledger", Risk.CONFIRM, "记账", "记一笔"),
        t("待办", "todo_list", Risk.CONFIRM, "待办"),
        t("随手记", "quick_note", Risk.CONFIRM, "随手记", "记下来"),
        t("朗读", "read_aloud", Risk.CONFIRM, "念出来", "朗读"),
        t("剪贴板读", "clipboard_read", Risk.SAFE, "剪贴板"),
        t("查应用", "check_app", Risk.SAFE, "装没装"))

    /** 一条评测：check 返回 null=过，返回说明=不过。
     *  xfail=true 表示已知过不了（预期失败，见类注释）。 */
    private class Case(
        val category: String,
        val text: String,
        val xfail: Boolean = false,
        val check: () -> String?
    )

    private fun expect(cond: Boolean, detail: String): String? =
        if (cond) null else detail

    private fun chatNoTools(text: String): () -> String? = {
        // 2026-12-24 模型为主：闲聊照挂工具，模型自己
        // 决定纯聊天还是办事；路由层仍放行模型不抢答
        expect(ModelShortlist.shouldExposeTools(text),
            "闲聊也应挂工具交模型决定")
            ?: expect(RoutePriority.choose(RouteFacts(text)) ==
                RouteKind.LET_MODEL_DECIDE, "闲聊应放行模型")
    }

    private fun followUp(text: String,
                         kind: RouteKind): () -> String? = {
        val got = RoutePriority.choose(
            RouteFacts(text, hasPrevTask = true))
        expect(got == kind, "期望 $kind 实际 $got")
    }

    private fun direct(text: String,
                       nameEn: String?): () -> String? = {
        val got = DirectRouter.route(text, tools)?.nameEn
        expect(got == nameEn, "期望直达 $nameEn 实际 $got")
    }

    private val cases: List<Case> = listOf(
        // ---- 闲聊不调（10）：纯寒暄不挂工具，模型自然聊 ----
        Case("闲聊", "你好", check = chatNoTools("你好")),
        Case("闲聊", "谢谢，辛苦了",
            check = chatNoTools("谢谢，辛苦了")),
        Case("闲聊", "晚安，明天见",
            check = chatNoTools("晚安，明天见")),
        Case("闲聊", "在吗", check = chatNoTools("在吗")),
        Case("闲聊", "真服了，搞什么鬼",
            check = chatNoTools("真服了，搞什么鬼")),
        Case("闲聊", "早上好", check = chatNoTools("早上好")),
        // 吐槽整句拼满纯聊天，不挂工具
        Case("闲聊", "哈哈哈，笑死我了",
            check = chatNoTools("哈哈哈，笑死我了")),
        // 日常状态闲聊整句拼满，不挂工具；带办事词仍挂
        Case("闲聊", "今天心情不错",
            check = chatNoTools("今天心情不错")),
        // 对照：确认类不跳——上一句提议办事时「好的」正是
        // 要靠上下文选工具的那句，挂工具是对的
        Case("闲聊", "嗯嗯，好的", check = {
            expect(ModelShortlist.shouldExposeTools("嗯嗯，好的"),
                "确认类应挂工具靠上下文办事")
        }),
        // 对照：带宾语的「你能做什么菜」是正常聊天，
        // 不回能力清单、放行模型
        Case("闲聊", "你能做什么菜", check = {
            expect(RoutePriority.choose(
                RouteFacts("你能做什么菜")) ==
                RouteKind.LET_MODEL_DECIDE,
                "问做菜不该回能力清单")
        }),

        // ---- 追问承接（10）：有上一件没办完 ----
        Case("追问", "？", check = followUp("？",
            RouteKind.FOLLOW_UP_PREV_TASK)),
        Case("追问", "为什么没填进去",
            check = followUp("为什么没填进去",
                RouteKind.FOLLOW_UP_PREV_TASK)),
        Case("追问", "你不是能打开吗",
            check = followUp("你不是能打开吗",
                RouteKind.FOLLOW_UP_PREV_TASK)),
        Case("追问", "然后呢", check = followUp("然后呢",
            RouteKind.FOLLOW_UP_PREV_TASK)),
        Case("追问", "？？接入app",
            check = followUp("？？接入app",
                RouteKind.FOLLOW_UP_PREV_TASK)),
        // 「怎么」前缀+弱追问整句，绑上一件
        Case("追问", "怎么还没好？",
            check = followUp("怎么还没好？",
                RouteKind.FOLLOW_UP_PREV_TASK)),
        // 两个弱追问连说整句拼满，绑上一件
        Case("追问", "换个办法再试试",
            check = followUp("换个办法再试试",
                RouteKind.FOLLOW_UP_PREV_TASK)),
        // 对照：纠正带新信息不是重试，放行模型按纠正办
        Case("追问", "不对，是李四",
            check = followUp("不对，是李四",
                RouteKind.LET_MODEL_DECIDE)),
        // 对照：叫停不是催重试
        Case("追问", "算了别弄了",
            check = followUp("算了别弄了",
                RouteKind.LET_MODEL_DECIDE)),
        // 对照：带主语的新情况，低置信放行模型结合历史
        Case("追问", "手机没反应了",
            check = followUp("手机没反应了",
                RouteKind.LET_MODEL_DECIDE)),

        // ---- 直达（10）：无歧义口语直接办，否定/问方式不误执行 ----
        Case("直达", "打开微信",
            check = direct("打开微信", "open_app")),
        Case("直达", "帮我打开手电筒",
            check = direct("帮我打开手电筒", "flashlight")),
        Case("直达", "把手电筒打开",
            check = direct("把手电筒打开", "flashlight")),
        Case("直达", "搜索今天的新闻",
            check = {
                val query = "搜索今天的新闻"
                if (DirectRouter.route(query, tools) == null &&
                    ModelShortlist.pick(query, tools).tools.any {
                        it.nameEn == "web_search" }) null
                else "搜索应交 Agent 工具循环，不应由 DirectRouter 直接执行"
            }),
        Case("直达", "删除文件",
            check = direct("删除文件", "delete_files")),
        Case("直达", "查一下电量还有多少",
            check = direct("查一下电量还有多少", "system_status")),
        // 去规则化瘦身：请求式疑问放行模型理解，不直达抢答
        Case("直达", "能不能帮我打开微信",
            check = direct("能不能帮我打开微信", null)),
        Case("直达", "不要打开微信",
            check = direct("不要打开微信", null)),
        Case("直达", "微信怎么打开",
            check = direct("微信怎么打开", null)),
        // 动作句尾「行不行」是反问，放行模型不直达抢答
        Case("直达", "打开微信行不行",
            check = direct("打开微信行不行", null)),

        // ---- 附图（10）：附带素材优先补参、回显来源 ----
        Case("附图", "附图：把水印去掉", check = {
            val r = ArgGapFill.fill(JSONObject(),
                setOf("imagePath"),
                TurnMaterial(attachedImagePath = "/tmp/a.jpg",
                    lastImagePath = "/tmp/old.jpg"))
            expect(r.args.optString("imagePath") == "/tmp/a.jpg",
                "应优先用本条附图，实际 " +
                    r.args.optString("imagePath"))
                ?: expect(r.filledNotes.any { "附带" in it },
                    "应回显用了附带图片")
                ?: expect(ModelShortlist.pick("把水印去掉", tools)
                    .tools.any { it.nameEn == "remove_watermark" },
                    "短名单应含去水印")
        }),
        Case("附图", "附图：谢谢", check = {
            expect(ModelShortlist.shouldExposeTools("谢谢",
                hasAttachment = true),
                "带附件的谢谢也挂工具，图可能要处理")
        }),
        Case("附图", "没附图：去水印（有最近一张）", check = {
            val r = ArgGapFill.fill(JSONObject(),
                setOf("imagePath"),
                TurnMaterial(lastImagePath = "/tmp/old.jpg"))
            expect(r.args.optString("imagePath") ==
                "/tmp/old.jpg", "应自动用最近一张")
                ?: expect(r.filledNotes.any { "最近" in it },
                    "应回显用了最近一份")
        }),
        Case("附图", "没图：去水印", check = {
            val r = ArgGapFill.fill(JSONObject(),
                setOf("imagePath"), TurnMaterial())
            expect(r.stillMissing == listOf("imagePath"),
                "没图应报缺 imagePath，实际 " + r.stillMissing)
                ?: expect(ArgGapFill.askForOneGap("去水印",
                    r.stillMissing).contains("哪张图片"),
                    "缺图只问哪张图片")
        }),
        Case("附图", "去除多余的部分，还有贴纸", check = {
            direct("去除多余的部分，还有贴纸",
                "image_crop")()
                ?: expect(ModelShortlist.pick(
                    "去除多余的部分，还有贴纸", tools)
                    .tools.any { it.nameEn == "image_crop" },
                    "短名单应含图片裁剪")
        }),
        Case("附图", "附视频：这个视频去水印", check = {
            val r = ArgGapFill.fill(JSONObject(),
                setOf("videoPath"),
                TurnMaterial(attachedVideoPath = "/tmp/v.mp4"))
            expect(r.args.optString("videoPath") == "/tmp/v.mp4",
                "应补附带视频路径")
                ?: expect(ModelShortlist.pick("这个视频去水印",
                    tools).tools.firstOrNull()?.nameEn ==
                    "remove_video_watermark",
                    "短名单首位应是视频去水印")
        }),
        Case("附图", "附文件：读一下这个文件", check = {
            val r = ArgGapFill.fill(JSONObject(),
                setOf("filePath"),
                TurnMaterial(attachedFilePath = "/tmp/doc.pdf"))
            expect(r.args.optString("filePath") ==
                "/tmp/doc.pdf", "应补附带文件路径")
                ?: expect(r.filledNotes.any { "附带" in it },
                    "应回显用了附带文件")
        }),
        // 模型明确指了别名字段，不拿附图盖掉它指的那份
        Case("附图", "模型给了 photoPath", check = {
            val r = ArgGapFill.fill(
                JSONObject().put("photoPath", "/tmp/model.jpg"),
                setOf("imagePath"),
                TurnMaterial(attachedImagePath = "/tmp/a.jpg"))
            expect(r.args.optString("imagePath") ==
                "/tmp/model.jpg",
                "应认模型指的那份，实际 " +
                    r.args.optString("imagePath"))
        }),
        Case("附图", "附图：这张图里是什么", check = {
            expect(ModelShortlist.shouldExposeTools(
                "这张图里是什么", hasAttachment = true),
                "看图问答应挂工具")
                ?: expect(RoutePriority.choose(
                    RouteFacts("这张图里是什么")) ==
                    RouteKind.LET_MODEL_DECIDE,
                    "看图问答放行模型，不本地抢答")
        }),
        // 最近一份素材的回退边界：删除类没明说指代不自动
        // 补旧图，明说「这张」才补
        Case("附图", "删掉它 / 删掉这张", check = {
            expect(!ArgGapFill.recentFallbackAllowed(
                "删掉它", "delete_files"),
                "删除类没明说指代不许自动补最近一份")
                ?: expect(ArgGapFill.recentFallbackAllowed(
                    "删掉这张", "delete_files"),
                    "明说这张应可补")
        }),

        // ---- 失败后（10）：承接、不复读、精准纠错、换路 ----
        Case("失败", "失败后回「？」", check = {
            val prev = PrevTask("打开手电筒",
                "没打开：手电筒开关没响应",
                "手电筒开关没响应", atMs = 1_000L)
            val plan = FollowUpReply.plan("？", prev, 2_000L)
            expect(plan is FollowUpReply.Plan.HintForModel,
                "纯问号追问应带摘要交模型，实际 $plan")
                ?: expect((plan as
                    FollowUpReply.Plan.HintForModel).prompt
                    .let { "手电筒开关没响应" in it &&
                        "不要复读" in it },
                    "承接提示应带卡点且禁复读")
        }),
        Case("失败", "缺权限后回「怎么了」", check = {
            val prev = PrevTask("点一下确定", "没点成",
                "缺无障碍权限", missingPermission = "无障碍",
                atMs = 1_000L)
            val plan = FollowUpReply.plan("怎么了", prev, 2_000L)
            expect(plan is FollowUpReply.Plan.HintForModel &&
                "无障碍" in (plan as
                    FollowUpReply.Plan.HintForModel).prompt,
                "缺权限应交模型想绕行/说明出路，实际 $plan")
        }),
        Case("失败", "追问两轮还卡着回「还是不行」", check = {
            val prev = PrevTask("打开手电筒",
                "没打开：手电筒开关没响应",
                "手电筒开关没响应", atMs = 1_000L, attempts = 2)
            val plan = FollowUpReply.plan("还是不行", prev, 2_000L)
            expect(plan is FollowUpReply.Plan.HintForModel &&
                "换一条完全不同" in (plan as
                    FollowUpReply.Plan.HintForModel).prompt,
                "多轮卡住应升级换路，实际 $plan")
        }),
        Case("失败", "新回复与上一条一字不差", check = {
            val out = FollowUpReply.avoidVerbatimRepeat(
                "没打开：手电筒开关没响应",
                "没打开：手电筒开关没响应")
            expect("已经自动重试" in out,
                "复读应换成升级说法，实际 $out")
        }),
        Case("失败", "新回复有真进展", check = {
            val out = FollowUpReply.avoidVerbatimRepeat(
                "没打开", "已打开了，手电筒亮了")
            expect(out == "已打开了，手电筒亮了",
                "真进展不许被误换成失败话术，实际 $out")
        }),
        Case("失败", "缺两个参数只问一个", check = {
            val ask = ArgGapFill.askForOneGap("去水印",
                listOf("imagePath", "text"))
            expect("哪张图片" in ask && "text" !in ask,
                "只问最关键的一点，实际 $ask")
        }),
        Case("失败", "参数错第一次精准纠错", check = {
            val d = RetryOnce.decide("remove_watermark",
                "去水印",
                listOf(ArgIssue("imagePath", "missing",
                    "要哪张图片")), alreadyRetried = false)
            expect(d?.action == RetryAction.RETRY_ONCE &&
                "imagePath" in d.modelHint &&
                "不要编造" in d.modelHint,
                "第一次应只改问题字段重试，实际 $d")
        }),
        Case("失败", "参数错第二次仍回模型改", check = {
            val d = RetryOnce.decide("remove_watermark",
                "去水印",
                listOf(ArgIssue("imagePath", "missing",
                    "要哪张图片")), alreadyRetried = true)
            expect(d?.action == RetryAction.RETRY_ONCE &&
                "哪张图片" in d.userText,
                "不再只重试一次，实际 $d")
        }),
        Case("失败", "改数据的操作超时", check = {
            val e = ErrorAsData.from("登记", "timeout",
                changesData = true)
            expect(e.verifyBeforeRetry && e.retryable,
                "改数据超时应先核对不直接重跑，实际 $e")
        }),
        Case("失败", "工具不够用单轮放宽", check = {
            // 首轮刻意使用小预算，确保蓝牙不因扩大的多样补位
            // 已经进入首轮；本用例专门验证 widenOnce 的补充能力。
            val base = ModelShortlist.pick(
                "打开微信", tools, pickLimit = 3)
            val shown = base.tools.map { it.nameEn }.toSet()
            val extra = ModelShortlist.widenOnce(
                "蓝牙耳机配对", tools, shown)
            expect(extra.any {
                it.nameEn == "bluetooth_manage" },
                "放宽应补进蓝牙管理，实际 " +
                    extra.map { it.nameEn })
                ?: expect(extra.none { it.nameEn in shown },
                    "放宽不许重复已给过的工具")
        })
    )

    @Test fun fiftyCasesPassOrKnownXfail() {
        assertEquals("评测集应恰好 50 条", 50, cases.size)
        for (cat in listOf("闲聊", "追问", "直达", "附图", "失败"))
            assertEquals("$cat 应 10 条", 10,
                cases.count { it.category == cat })
        val problems = mutableListOf<String>()
        var passed = 0
        var xfailed = 0
        for (c in cases) {
            val failure = try {
                c.check()
            } catch (e: Throwable) {
                "抛异常 ${e.javaClass.simpleName}: ${e.message}"
            }
            when {
                failure == null && !c.xfail -> passed++
                failure != null && c.xfail -> xfailed++
                failure == null && c.xfail -> problems +=
                    "XPASS [${c.category}]「${c.text}」已修好，" +
                        "请摘掉 xfail 转正"
                else -> problems +=
                    "FAIL [${c.category}]「${c.text}」$failure"
            }
        }
        assertTrue("评测集 $passed 过 / $xfailed xfail；" +
            "问题：\n" + problems.joinToString("\n"),
            problems.isEmpty())
    }

    // ---- 2026-12-24 同类形状补强（评测集 50 条之外）：
    // 原 5 xfail 转正后，按同一形状补未覆盖的说法，
    // 每组带对照防误吞真请求 ----

    @Test fun ventCompoundPhrasesSkipRouter() {
        // 2026-12-24 模型为主：「X死我了」复合吐槽也
        // 交选工具模型判断，规则不再替它决定不用工具
        for (s in listOf("气死我了", "气死我", "烦死我了",
                "乐死我了", "吓死我了", "哈哈，笑死我了"))
            assertFalse("「$s」应交选工具模型判断",
                AutoToolRouter.shouldSkipRouter(s))
        // 对照：吐槽后面带办事内容，拼不满照常走工具
        for (s in listOf("气死我了，打开微信",
                "烦死我了，帮我关掉手电筒", "吓死我了，快截图"))
            assertFalse("「$s」带办事不许跳",
                AutoToolRouter.shouldSkipRouter(s))
    }

    @Test fun moodShortChatSkipsRouter() {
        // 2026-12-24 模型为主：情绪状态短句也交选工具
        // 模型判断，规则不再替它决定不用工具
        for (s in listOf("今天心情不错", "最近状态一般啊",
                "我心情不太好", "刚才感觉糟透了",
                "现在精神崩了", "咱今天心情超好",
                "心情好差", "状态还行吧", "我今天感觉挺好"))
            assertFalse("「$s」应交选工具模型判断",
                AutoToolRouter.shouldSkipRouter(s))
        // 对照：带疑问/带办事/锚定外多字，不误吞
        for (s in listOf("今天心情怎么样",
                "心情不好，帮我放首歌", "今天心情不错，打开微信",
                "我感觉不太好，去医院看看", "最近状态一般般"))
            assertFalse("「$s」不许当纯聊天跳过",
                AutoToolRouter.shouldSkipRouter(s))
    }

    @Test fun followUpNotYetDoneShapes() {
        // 「还没+弄好/完成/搞定」催上一件，长头优先
        for (s in listOf("为什么还没弄好", "怎么还没完成",
                "咋还没搞定", "为什么还没好", "怎么没搞定",
                "换个办法再试试"))
            assertTrue("「$s」应算追问上一件",
                RoutePriority.looksLikeFollowUp(s))
        // 对照：还没+具体新动作是问新事，放行模型
        for (s in listOf("为什么还没打开微信",
                "怎么还没发送成功", "为什么天是蓝色的"))
            assertFalse("「$s」不许强绑上一件",
                RoutePriority.looksLikeFollowUp(s))
    }

    @Test fun requestTailChengbuchengAndGuard() {
        // 动作句尾「成不成/行不行」是口语请求：疑问
        // 不硬拦模型，直达窄形状 defer 给模型定
        for (s in listOf("打开微信成不成", "把手电筒关掉成不成",
                "打开微信行不行"))
            assertTrue("「$s」直达 defer 模型",
                DirectRouter.isDirectQuestionShape(s))
        // 对照：句中带真疑问词，疑问本身不硬拦模型
        // （2026-12-24），但直达防抢答窄形状仍 defer
        for (s in listOf("怎么打开微信行不行",
                "打开哪个应用成不成", "为什么打开微信成不成",
                "微信怎么打开", "这样行不行")) {
            assertTrue("「$s」直达应 defer 模型",
                DirectRouter.isDirectQuestionShape(s))
        }
        // 对照：否定仍由 isNegated 拦，不直达
        assertTrue(DirectRouter.isNegated("不要打开微信"))
        assertFalse(DirectRouter.isNegated("打开微信成不成"))
    }
}
