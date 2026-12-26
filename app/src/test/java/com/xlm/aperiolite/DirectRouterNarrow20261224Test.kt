package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.tools.OpenAppTool
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 去规则化瘦身之一（2026-12-24）：DirectRouter 极窄
 * 白名单对照。模型为主、工具辅助——只有确定性形状
 * 直达（句首明确命令/填入/生成明确形状/只读明确
 * 查询/打开+精确应用名），带语境/省略/情绪/反问/
 * 多步复合一律放行模型。假工具 match 默认真命中，
 * 验的是候选白名单本身；开应用用真工具验形状。
 */
class DirectRouterNarrow20261224Test {

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val description: String = name,
        override val risk: Risk = Risk.CONFIRM,
        private val words: List<String> = emptyList()
    ) : Tool {
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":{}}"
        override fun match(text: String): Boolean =
            words.isEmpty() || words.any { it in text }
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "已办")
    }

    private val tools = listOf(
        FakeTool("能力清单", "capability_list", risk = Risk.SAFE),
        FakeTool("口腔就诊登记", "script_0123456789abcdef",
            "口腔就诊登记直连：录入就诊记录"),
        OpenAppTool(),
        FakeTool("手电筒", "flashlight"),
        FakeTool("音量", "volume"),
        FakeTool("无线开关", "wifi_switch"),
        FakeTool("勿扰蓝牙", "dnd_bluetooth"),
        FakeTool("截图", "screenshot_save"),
        FakeTool("相机", "open_camera"),
        FakeTool("系统状态", "system_status", risk = Risk.SAFE),
        FakeTool("时间日期", "datetime", risk = Risk.SAFE),
        FakeTool("联网搜索", "web_search", risk = Risk.SAFE),
        FakeTool("翻译", "translate_text"),
        FakeTool("去水印", "remove_watermark"),
        FakeTool("图片裁剪", "image_crop"),
        FakeTool("生成图片", "generate_image"),
        FakeTool("生成视频", "generate_video"),
        FakeTool("存储清理", "storage_advice", risk = Risk.SAFE),
        FakeTool("删文件", "delete_files"),
        FakeTool("对话管理", "chat_manage", risk = Risk.SAFE),
        // 子串会命中的工具：白名单外不许抢答
        FakeTool("附近地点", "nearby_poi", risk = Risk.SAFE,
            words = listOf("附近")),
        FakeTool("应用操作", "app_operate",
            words = listOf("上滑", "下滑")),
        FakeTool("媒体控制", "media_control",
            words = listOf("下一首")))

    private fun routed(text: String) =
        DirectRouter.route(text, tools)?.nameEn

    @Test fun narrowShapesStillDirect() {
        // 开关/截图/精确开应用
        assertEquals("flashlight", routed("打开手电筒"))
        assertEquals("flashlight", routed("关闭手电筒"))
        assertEquals("flashlight", routed("把手电筒打开"))
        // 把…关掉/名词+开关动词是单件本件动词在句尾，
        // 不是多步第二件（曾整类被多步判定误拦成死条目）
        assertEquals("flashlight", routed("把手电筒关掉"))
        assertEquals("flashlight", routed("把手电筒关闭"))
        assertEquals("flashlight", routed("手电筒打开"))
        assertEquals("flashlight", routed("手电筒关掉"))
        assertEquals("flashlight", routed("把灯关掉"))
        assertEquals("wifi_switch", routed("把WiFi关掉"))
        assertEquals("wifi_switch", routed("把无线关闭"))
        assertEquals("dnd_bluetooth", routed("把蓝牙关掉"))
        assertEquals("dnd_bluetooth", routed("把勿扰关掉"))
        // 取消静音是句首明确命令，不当叫停误拦
        assertEquals("volume", routed("取消静音"))
        assertEquals("screenshot_save", routed("截图"))
        assertEquals("open_camera", routed("拍照"))
        assertEquals("open_app", routed("打开微信"))
        assertEquals("open_app", routed("开启微信"))
        assertEquals("open_app", routed("启动微信"))
        assertEquals("open_app", routed("帮我打开微信"))
        assertEquals("open_app", routed("把微信打开"))
        // 只读明确查询（疑问尾巴也真查，不编数）
        assertEquals("system_status", routed("电量多少"))
        assertEquals("system_status", routed("电量多少吗"))
        assertEquals("system_status", routed("查一下电量还有多少"))
        assertEquals("datetime", routed("现在几点"))
        assertEquals("datetime", routed("现在几点？"))
        assertEquals("capability_list", routed("你能做什么"))
        // 搜索必须走 Agent 回传聊天模型总结，不能直贴 RSS 原文
        assertNull(routed("今天北京天气怎么样"))
        // 句首明确命令：改图/生成/清理/删除/内容型优先
        assertEquals("remove_watermark", routed("去水印"))
        assertEquals("remove_watermark", routed("去掉照片里的水印"))
        assertEquals("image_crop", routed("去除多余的部分，还有贴纸"))
        assertEquals("image_crop", routed("裁剪图片"))
        assertEquals("generate_image", routed("生成图片一只猫"))
        assertEquals("generate_video", routed("生成视频海边日落"))
        assertEquals("generate_video", routed("来个猫跳舞视频"))
        assertEquals("generate_video",
            routed("画面：二十五岁国风美女站在城墙上回眸"))
        assertEquals("storage_advice", routed("清理垃圾"))
        assertEquals("delete_files", routed("删除文件报告"))
        assertEquals("chat_manage", routed("删除对话旧名"))
        assertEquals("translate_text", routed("翻译电量"))
        assertNull(routed("搜索现在几点"))
        // 填入插件不被能力清单吞
        assertEquals("script_0123456789abcdef",
            routed("张三 男 44岁 左下6根管治疗 300元 填入口腔就诊登记工具"))
        assertEquals("script_0123456789abcdef",
            routed("能不能帮我填入口腔就诊登记：张三 44岁 根管300"))
    }

    @Test fun webSearchAlwaysReturnsThroughModelForSynthesis() {
        for (q in listOf(
                "搜索今天的AI新闻",
                "帮我搜GitHub今天热门项目",
                "今天北京天气怎么样",
                "查一下最新股价")) {
            assertNull(q, routed(q))
        }
    }

    @Test fun contextEmotionRhetoricalMultiStepGoToModel() {
        for (q in listOf(
                // 省略/语境承接：靠状态摘要+模型理解
                "上", "下", "上滑抖音", "关闭", "关掉", "再来一次",
                "继续",
                // 反问/疑问尾巴/请求式疑问
                "打开微信行不行", "打开微信吗", "能不能帮我打开微信",
                "能不能打开微信", "你不是能打开", "你不是能打开吗",
                "怎么打开微信", "拍照吗", "清理垃圾吗",
                "删除对话旧名吗",
                // 情绪/闲聊/催促
                "怎么还没好", "搞鸡毛", "今天心情不错",
                "真服了，搞什么鬼",
                // 子串命中不抢答
                "附近有酒店吗", "附近有什么酒店", "办事",
                // 否定/混合否定/叫停（取消静音除外，见上）
                "不要打开微信", "别打开微信",
                "不要打开微信，打开支付宝",
                "取消删除文件报告", "取消提醒",
                "先不删除文件了",
                // 多步复合：整句交模型拆解，不只办第一件
                "打开微信发消息给张三", "打开微信查电量",
                "打开手电筒然后打开微信", "打开微信，查电量",
                "把手电筒关掉打开微信", "手电筒打开，查电量",
                "截图打开微信"))
            assertNull(q, routed(q))
        // 真开应用工具本身认行不行尾巴，但窄直达层放行模型
        assertTrue(OpenAppTool().match("打开微信行不行"))
        assertNull(routed("打开微信行不行"))
    }

    @Test fun contextualRulesRetiredButGuardsKept() {
        val hist = listOf("打开手电筒", "上滑抖音")
        assertNull(DirectRouter.contextualToggleText("关闭", hist))
        assertNull(DirectRouter.contextualRepeatText("再来一次", hist))
        assertNull(DirectRouter.contextualDirectionText("下", hist))
        assertFalse(DirectRouter.isDirectionFollowUp("下"))
        assertFalse(DirectRouter.isDirectionFollowUp("上"))
        // 否定叫停保留（听懂用户，三例外不动）；疑问
        // 不硬拦模型（死守卫已删），直达防抢答窄形状
        // 只 defer 给模型
        assertTrue(DirectRouter.isNegated("不要打开微信"))
        assertFalse(DirectRouter.isNegated("别忘了打开微信"))
        assertTrue(DirectRouter.isDirectQuestionShape("微信能打开吗"))
        assertTrue(DirectRouter.isConceptQuestion("怎么打开微信"))
    }

    @Test fun routeAllOnlyNarrowParts() {
        val all = DirectRouter.routeAll("查电量，打开微信", tools)
        assertEquals(listOf("system_status", "open_app"),
            all.map { it.first.nameEn })
        // 有一段不在白名单（反问/子串抢答）整组不直达
        assertTrue(DirectRouter.routeAll(
            "打开微信行不行，查电量", tools).isEmpty())
        assertTrue(DirectRouter.routeAll(
            "上滑抖音，打开微信", tools).isEmpty())
        assertTrue(DirectRouter.routeAll(
            "附近有酒店吗，打开微信", tools).isEmpty())
    }
}
