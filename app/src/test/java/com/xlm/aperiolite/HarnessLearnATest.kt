package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.AutoToolRouter
import com.xlm.aperiolite.core.DeviceStateSummary
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 外壳优化 A（2026-12-22 学习落地）：短名单总量预算、
 * 口语扩召回、否定降权、多意图保名额、零命中多样补位、
 * 重叠工具消歧注入、路由历史保头尾、重复调用去重。
 * 假名假数据。本地攒批，未构建未真机验。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HarnessLearnATest {

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val description: String = name,
        override val risk: Risk = Risk.CONFIRM
    ) : Tool {
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":{}}"
        override fun match(text: String): Boolean = false
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "已办")
    }

    private fun t(name: String, en: String, desc: String = name) =
        FakeTool(name, en, desc)

    private val tools = listOf(
        t("能力清单", "capability_list", "列出工具"),
        t("开应用", "open_app", "打开应用"),
        t("应用操作", "app_operate", "操作应用界面点击"),
        t("当前屏幕", "screen", "读当前屏幕"),
        t("联网搜索", "web_search", "搜索新闻网页"),
        t("找文件", "find_file", "查找文件"),
        t("读文件", "read_file", "读取文件内容"),
        t("写文件", "write_file", "保存写文件"),
        t("删文件", "delete_files", "删除文件"),
        t("系统状态", "system_status", "电量系统状态"),
        t("时间日期", "datetime", "现在几点日期"),
        t("翻译", "translate_text", "翻译文本"),
        t("记账", "ledger", "记账收支"),
        t("待办清单", "todo_list", "待办事项"),
        t("随手记", "quick_note", "随手记笔记"),
        t("提醒", "set_reminder", "定时提醒"),
        t("火车票", "train_12306", "火车票高铁车次"),
        t("存储清理", "storage_advice", "扫描存储清理缓存"),
        t("蓝牙管理", "bluetooth_manage", "蓝牙扫描连接配对"),
        t("音量", "volume", "音量调节"),
        t("屏幕亮度", "screen_brightness", "调屏幕亮度"),
        t("截屏保存", "screenshot_save", "截屏保存文件"),
        t("手电筒", "flashlight", "手电筒开关"),
        t("去水印", "remove_watermark", "图片去水印"),
        t("视频去水印", "remove_video_watermark", "视频去水印"),
        t("图片加字", "image_text", "图片加文字水印"),
        t("包裹助手", "parcel_helper", "快递查询物流跟踪"),
        t("口腔就诊登记", "script_0123456789abcdef",
            "口腔就诊登记直连录入就诊记录"))

    private fun names(text: String, pickLimit: Int = 14,
                      keep: Set<String> = emptySet()) =
        ModelShortlist.pick(text, tools, keep, pickLimit)
            .tools.map { it.nameEn }

    // ---- 总量预算：常驻骨架不再叠加超额 ----

    @Test fun totalBudgetRespected() {
        val def = ModelShortlist.pick("记账花了五十", tools)
        // 2026-12-24 默认预算 14->32，不再窄封顶漏召回
        assertTrue("默认总量<=32，实际" + def.tools.size,
            def.tools.size <= 32)
        assertTrue("ledger" in def.tools.map { it.nameEn })
        val weak = ModelShortlist.pick("记账花了五十", tools,
            pickLimit = 6)
        assertTrue("弱模型总量<=6，实际" + weak.tools.size,
            weak.tools.size <= 6)
        assertTrue("ledger" in weak.tools.map { it.nameEn })
        val heavy = ModelShortlist.pick("记账花了五十", tools,
            pickLimit = 20)
        assertTrue("重任务总量<=20，实际" + heavy.tools.size,
            heavy.tools.size <= 20)
    }

    @Test fun keepSurvivesSmallBudget() {
        val sel = names("继续填下一条", pickLimit = 6,
            keep = setOf("script_0123456789abcdef"))
        assertTrue(sel.size <= 6)
        assertTrue("script_0123456789abcdef" in sel)
    }

    // ---- 口语扩召回：没说工具名也对得上 ----

    @Test fun paraphraseRecall() {
        val cases = listOf(
            "耳机连不上没声音" to "bluetooth_manage",
            "手机满了没空间了" to "storage_advice",
            "屏幕太暗了有点刺眼" to "screen_brightness",
            "太吵了" to "volume",
            "截个图保存一下" to "screenshot_save",
            "快没电了" to "system_status")
        for ((text, expected) in cases) {
            val sel = names(text)
            assertTrue("「$text」应含 $expected，实际 $sel",
                expected in sel)
        }
    }

    @Test fun weakOnlyHitNotCrowdedOutBySkeleton() {
        // 只有说明词面弱命中的工具，小预算下不被骨架挤掉
        val sel = names("快递查询", pickLimit = 6)
        assertTrue("parcel_helper 应进短名单，实际 $sel",
            "parcel_helper" in sel)
    }

    // ---- 否定降权 ----

    @Test fun negationDemotesUnwantedTool() {
        val sel = names("不要删文件，帮我找合同文件",
            pickLimit = 6)
        assertTrue("find_file 应在，实际 $sel",
            "find_file" in sel)
        assertFalse("被否定的 delete_files 不该占位，实际 $sel",
            "delete_files" in sel)
        val sel2 = names("不是去水印，是给图片加水印",
            pickLimit = 6)
        assertTrue("image_text 应在，实际 $sel2",
            "image_text" in sel2)
        assertFalse("被否定的 remove_watermark 不该占位",
            "remove_watermark" in sel2)
    }

    // ---- 多意图保名额（无标点也切） ----

    @Test fun multiIntentWithoutPunctuation() {
        val sel = names("查高铁票再记账再清缓存",
            pickLimit = 6)
        for (expected in listOf("train_12306", "ledger",
            "storage_advice"))
            assertTrue("多意图应含 $expected，实际 $sel",
                expected in sel)
    }

    // ---- 零命中多样补位 ----

    @Test fun zeroHitDiverseFill() {
        val sel = ModelShortlist.pick("？", tools)
        val selNames = sel.tools.map { it.nameEn }
        // 2026-12-24 零命中补到 12 个多样候选（原只补3），
        // 模型自己选，不被短名单逼着误报办不了
        assertTrue(sel.tools.size <= 32)
        assertTrue(sel.pickedCount in 4..24)
        assertTrue("open_app" in selNames)
        assertFalse("capability_list" in selNames)
        val picked = sel.tools.filter {
            it.nameEn !in ModelShortlist.ALWAYS_SHOWN }
        val cats = picked.map {
            ModelShortlist.categoryOf(it) }.toSet()
        // 按分类轮流补：覆盖多个分类，不整屏同类噪声
        assertTrue("补位应覆盖多个分类，实际 $cats",
            cats.size >= 4)
    }

    // ---- widenOnce 取下一批，不滤骨架白占名额 ----

    @Test fun widenOnceNextBatchNoRepeat() {
        val base = ModelShortlist.pick("记账花了五十", tools,
            pickLimit = 6)
        val shown = base.tools.map { it.nameEn }.toSet()
        val extra = ModelShortlist.widenOnce("蓝牙耳机配对",
            tools, shown)
        assertTrue(extra.isNotEmpty())
        assertTrue(extra.none { it.nameEn in shown })
        assertTrue("bluetooth_manage" in
            extra.map { it.nameEn })
        // 骨架这轮没给过且对口时，放宽能补回来
        val extra2 = ModelShortlist.widenOnce("打开微信",
            tools, setOf("ledger"))
        assertTrue("open_app" in extra2.map { it.nameEn })
    }

    // ---- 重叠工具消歧注入 ----

    @Test fun disambiguationOnlyWhenOverlapping() {
        val overlapping = tools.filter {
            it.nameEn in setOf("remove_watermark",
                "remove_video_watermark", "image_text") }
        val body = AutoToolRouter.buildRequestBody(
            "router-model", overlapping, emptyList(), "去水印")
        val desc = body.getJSONArray("tools").toString()
        assertTrue("同场近义工具应带消歧：$desc",
            desc.contains("【消歧】"))
        assertTrue(desc.contains("只去视频水印"))
        val single = AutoToolRouter.buildRequestBody(
            "router-model",
            tools.filter { it.nameEn == "remove_watermark" },
            emptyList(), "去水印")
        assertFalse("单独出现不加消歧白占上下文",
            single.getJSONArray("tools").toString()
                .contains("【消歧】"))
    }

    // ---- 路由历史保头尾 + 连重复去重 ----

    @Test fun routerHistoryHeadTailAndDedupe() {
        // 路由历史截断已放宽到 800 字（原 500）：610 字
        // 不再截断、没有中间省略。造 1010 字才真触发保头尾
        val longText = "开头标记" + "内容".repeat(500) +
            "结尾结论标记"
        val history = listOf(
            Msg("assistant", longText),
            Msg("assistant", longText),
            Msg("user", "刚才那个呢"))
        val body = AutoToolRouter.buildRequestBody(
            "router-model",
            tools.filter { it.nameEn == "ledger" },
            history, "继续")
        val msgs = body.getJSONArray("messages")
        // system + assistant(去重后1) + user历史 + user本句
        assertEquals(4, msgs.length())
        val kept = msgs.getJSONObject(1).getString("content")
        assertTrue(kept.contains("开头标记"))
        assertTrue("结尾结论不能被截掉", kept.contains("结尾结论标记"))
        assertTrue(kept.contains("中间省略"))
    }

    // ---- 重复调用去重，同工具不同参数保留 ----

    @Test fun parsePickDedupesIdenticalCalls() {
        val raw = """{"choices":[{"message":{"tool_calls":[
            {"function":{"name":"ledger","arguments":"{}"}},
            {"function":{"name":"ledger","arguments":"{}"}},
            {"function":{"name":"ledger",
             "arguments":"{\"amount\":50}"}}]}}]}"""
        val pick = AutoToolRouter.parsePick(raw)
        assertTrue(pick is AutoToolRouter.Pick.Tools)
        assertEquals(2,
            (pick as AutoToolRouter.Pick.Tools).calls.size)
    }

    @Test fun parsePickRecoversExplicitTextualFunctionCall() {
        val raw = """{"choices":[{"message":{"content":
            "准备执行：{\"name\":\"ledger\",\"arguments\":{\"amount\":50}}"
        }}]}"""
        val pick = AutoToolRouter.parsePick(raw)
        assertTrue(pick is AutoToolRouter.Pick.Tools)
        val call = (pick as AutoToolRouter.Pick.Tools).calls.single()
        assertEquals("ledger", call.first)
        assertTrue(call.second.contains("50"))
        val plain = AutoToolRouter.parsePick(
            """{"choices":[{"message":{"content":"我会使用 ledger 工具"}}]}""")
        assertEquals(AutoToolRouter.Pick.NoTool, plain)
        val legacyContent =
            """{"function_call":{"name":"ledger","arguments":{"amount":50}}}"""
        val legacyRaw = org.json.JSONObject()
            .put("choices", org.json.JSONArray().put(
                org.json.JSONObject().put("message",
                    org.json.JSONObject().put("content", legacyContent))))
            .toString()
        val legacy = AutoToolRouter.parsePick(legacyRaw)
        assertTrue(legacy is AutoToolRouter.Pick.Tools)
        assertEquals("ledger",
            (legacy as AutoToolRouter.Pick.Tools).calls.single().first)
    }

    @Test fun routerBodyCarriesStateSummaryLine() {
        // 短句指代靠状态摘要：选工具请求系统段带状态行，
        // 不带「不要报工具名」原则行（与选工具职责冲突）
        DeviceStateSummary.record("flashlight", "手电筒",
            "打开手电筒", ok = true)
        try {
            val body = AutoToolRouter.buildRequestBody(
                "router-model",
                tools.filter { it.nameEn == "ledger" },
                emptyList(), "关闭")
            val system = body.getJSONArray("messages")
                .getJSONObject(0).getString("content")
            assertTrue(system, "[状态]" in system &&
                "打开手电筒" in system)
            assertFalse(DeviceStateSummary.PRINCIPLE in system)
        } finally {
            DeviceStateSummary.clear()
        }
    }
}
