package com.xlm.aperiolite

import com.xlm.aperiolite.core.translateFailureText
import com.xlm.aperiolite.data.ModelRoles
import com.xlm.aperiolite.tools.isNaturalTranslate
import com.xlm.aperiolite.tools.translateSuccessText
import com.xlm.aperiolite.tools.translateToolParse
import com.xlm.aperiolite.ui.InPlaceTranslateLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 翻译走绑定后的纯逻辑回归：翻译文本工具的目标语言判定、
 * 成功/失败文案明说（不假成功），圈选翻译走不走绑定模型的
 * 路由判定（没绑定/绑智谱免费走原流式路，绑别的走绑定）。
 */
class TranslateRouteTest {

    @Test fun explicitTargetWinsAllFourLanguages() {
        assertEquals("hello" to "简体中文",
            translateToolParse("翻译成中文 hello"))
        assertEquals("你好世界" to "英文",
            translateToolParse("翻译成英文 你好世界"))
        // 日/韩明说时正文不许把「成日文」一起送去翻译
        assertEquals("你好" to "日文",
            translateToolParse("翻译成日文 你好"))
        assertEquals("你好" to "韩文",
            translateToolParse("翻译成韩文 你好"))
        // 「把…翻译成X」以句尾目标为准，正文里带别的语言词不抢
        assertEquals("hello" to "简体中文",
            translateToolParse("把hello翻译成中文"))
        assertEquals("你好" to "日文",
            translateToolParse("把你好翻译成日文"))
        assertEquals("hello" to "韩文",
            translateToolParse("把hello翻译成韩文"))
    }

    @Test fun autoTargetByHanRatio() {
        // 汉字过半译英文，否则译简体中文
        assertEquals("你好世界这是一个测试" to "英文",
            translateToolParse("翻译一下 你好世界这是一个测试"))
        assertEquals("hello world" to "简体中文",
            translateToolParse("翻译一下 hello world"))
        // 日文假名/韩文原文汉字占比低，自动译中文
        assertEquals("こんにちは世界" to "简体中文",
            translateToolParse("翻译这段 こんにちは世界"))
        assertEquals("안녕하세요" to "简体中文",
            translateToolParse("翻译一下 안녕하세요"))
    }

    @Test fun emptyBodyStaysEmptyForCallerToBlock() {
        assertEquals("" to "简体中文", translateToolParse("翻译一下"))
        assertEquals("" to "日文", translateToolParse("翻译成日文"))
        // 只说目标没正文不算自然翻译指令，不直达空转
        assertFalse(isNaturalTranslate("翻译成日文"))
        assertTrue(isNaturalTranslate("翻译成日文 你好"))
    }

    @Test fun successTextNotesTruncation() {
        assertEquals("译文（英文）：\nhello",
            translateSuccessText("英文", " hello ", 2))
        // 上限已放宽到 12000：7000 字全文译不加截断说明
        assertFalse(translateSuccessText("简体中文", "译文", 7000)
            .contains("只译了前"))
        val long = translateSuccessText("简体中文", "译文", 13000)
        assertTrue(long.startsWith("译文（简体中文）：\n译文"))
        assertTrue(long.contains("只译了前12000字"))
        assertTrue(long.contains("后面没译"))
    }

    @Test fun failureTextSaysReasonAndNotDone() {
        // 没返回/空原因：明说没返回，不假成功
        assertEquals("翻译失败：模型没返回译文，未翻译",
            translateFailureText(null))
        assertEquals("翻译失败：模型没返回译文，未翻译",
            translateFailureText("  "))
        // 没配密钥（自动选无智谱的解析说明）：原因原样 + 未翻译
        val noKey = translateFailureText(
            "还没配智谱密钥（自动翻译只走智谱免费 glm-4-flash），" +
                "或在模型配置里给翻译绑定一份聊天模型")
        assertTrue(noKey.startsWith("翻译失败：还没配智谱密钥"))
        assertTrue(noKey.endsWith("（未翻译）"))
        // 网络/模型没返回：原因保留
        assertTrue(translateFailureText(
            "连不上模型接口，检查网络或接口地址")
            .contains("检查网络"))
        assertTrue(translateFailureText(
            "模型没返回内容，换个说法或检查模型配置")
            .startsWith("翻译失败：模型没返回内容"))
        // 已停止也带失败前缀（圈选卡片靠前缀判失败）
        assertEquals("翻译失败：已停止（未翻译）",
            translateFailureText("已停止"))
        // 已写明未发送/未翻译的不重复补
        assertEquals("翻译失败：接口地址不是 https，密钥未发送；" +
            "把地址改成 https 再试",
            translateFailureText("接口地址不是 https，密钥未发送；" +
                "把地址改成 https 再试"))
        assertEquals("翻译失败：模型没返回译文，未翻译",
            translateFailureText("翻译失败：模型没返回译文，未翻译"))
    }

    @Test fun circleBoundRouteDecision() {
        val bound = ModelRoles.Source.BOUND
        // 绑了非智谱免费路：圈选/整页走绑定
        assertTrue(InPlaceTranslateLogic.useBoundRoute(bound,
            "https://api.anthropic.com/v1", "claude-sonnet-5-5"))
        assertTrue(InPlaceTranslateLogic.useBoundRoute(bound,
            "https://generativelanguage.googleapis.com/v1beta",
            "gemini-3.8-flash"))
        // 绑智谱但不是免费模型：也走绑定，不偷换成免费模型
        assertTrue(InPlaceTranslateLogic.useBoundRoute(bound,
            "https://open.bigmodel.cn/api/paas/v4/",
            "glm-4.7-flash"))
        // 绑的就是智谱免费：走原流式路，速度不退化
        assertFalse(InPlaceTranslateLogic.useBoundRoute(bound,
            "https://open.bigmodel.cn/api/paas/v4/", "glm-4-flash"))
        // 没绑定（自动选智谱免费）/没配好：原流式路，行为不变
        assertFalse(InPlaceTranslateLogic.useBoundRoute(
            ModelRoles.Source.AUTO,
            "https://open.bigmodel.cn/api/paas/v4/", "glm-4-flash"))
        assertFalse(InPlaceTranslateLogic.useBoundRoute(
            ModelRoles.Source.NONE, "", ""))
        // 冒充智谱域名不算免费路
        assertTrue(InPlaceTranslateLogic.useBoundRoute(bound,
            "https://open.bigmodel.cn.evil.example/v4/",
            "glm-4-flash"))
    }
}
