package com.xlm.aperiolite

import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.ModelPresets
import com.xlm.aperiolite.data.ModelToolSupport
import com.xlm.aperiolite.data.ModelUsage
import com.xlm.aperiolite.data.ModelPrice
import com.xlm.aperiolite.data.ProviderUsage
import com.xlm.aperiolite.data.TokenUsage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Inferaft 备线预设 + 用量费用展示单测（2026-12-22 攒批）：
 * 预设不填密钥、providerOf 归类、deepseek-v4.1-flash 不被
 * 误判纯聊天；usage 三种形状解析、流式合并防重复计数、
 * 按供应商累计、免费档标免费、单价没核实不编费用。
 */
class ModelUsageTest {

    @Test
    fun inferaftPresetPrefilledNoKeyWithNote() {
        val p = ModelPresets.all.first {
            it.baseUrl == "https://inferaft.com/v1" }
        assertEquals("Inferaft · 备线", p.name)
        assertEquals("deepseek-v4.1-flash", p.model)
        assertEquals("https://inferaft.com", p.keyUrl)
        assertEquals("relay", p.group)
        assertFalse(p.needsModelList)
        // 界面可见说明：免费额度/上限/到期/备线定位都在
        assertTrue(p.note.contains("备线"))
        assertTrue(p.note.contains("500 万"))
        assertTrue(p.note.contains("200 万"))
        assertTrue(p.note.contains("2027-03-30"))
        assertTrue(p.note.contains("密钥自己填"))
        assertEquals(p.note, ModelPresets.noteOf(p.name))
        // 其他预设没说明不占位
        assertEquals("", ModelPresets.noteOf("DeepSeek"))
        assertEquals("", ModelPresets.noteOf("不存在的供应商"))
    }

    @Test
    fun inferaftProviderOfByUrlAndName() {
        // 按地址归类：尾斜杠/完整 chat 地址都归到备线
        assertEquals("Inferaft · 备线", ModelPresets.providerOf(
            "随便起的名", "https://inferaft.com/v1"))
        assertEquals("Inferaft · 备线", ModelPresets.providerOf(
            "随便起的名", "https://inferaft.com/v1/"))
        assertEquals("Inferaft · 备线", ModelPresets.providerOf(
            "随便起的名",
            "https://inferaft.com/v1/chat/completions"))
        // 按名称归类
        assertEquals("Inferaft · 备线", ModelPresets.providerOf(
            "Inferaft备线", ""))
        // 不串到 DeepSeek（模型是 deepseek 族但供应商是 Inferaft）
        assertFalse(ModelPresets.providerOf(
            "Inferaft · 备线", "https://inferaft.com/v1") ==
            "DeepSeek")
        assertTrue(HostGuard.isInferaft("https://inferaft.com/v1"))
        assertFalse(HostGuard.isInferaft(
            "https://inferaft.com.evil.example/v1"))
        assertFalse(HostGuard.isInferaft(
            "https://evil.example/inferaft.com"))
    }

    @Test
    fun deepseekV41FlashNotPureChat() {
        // deepseek-v4 族支持工具，不被误判纯聊天
        assertEquals(ModelToolSupport.Verdict.SUPPORTED,
            ModelToolSupport.verdict("deepseek-v4.1-flash", null))
        assertTrue(ModelToolSupport.shouldSendTools(
            "https://inferaft.com/v1", "deepseek-v4.1-flash", null))
        assertTrue(ModelToolSupport.statusText(
            "deepseek-v4.1-flash", null).contains("自动开"))
        // 预计徽章工具档不是 ✕
        val badges = ModelToolSupport.guessBadges(
            "https://inferaft.com/v1", "deepseek-v4.1-flash")
        assertEquals("工具", badges[0].first)
        assertFalse(badges[0].second ==
            com.xlm.aperiolite.data.ModelCapabilities.NO)
    }

    @Test
    fun parseOpenAiUsage() {
        val u = ModelUsage.parse(JSONObject(
            """{"usage":{"prompt_tokens":100,""" +
            """"completion_tokens":50,"total_tokens":150}}"""))
        assertEquals(TokenUsage(100, 50, 150), u)
        // total 没给按输入+输出
        val u2 = ModelUsage.parse(JSONObject(
            """{"usage":{"prompt_tokens":10,""" +
            """"completion_tokens":5}}"""))
        assertEquals(TokenUsage(10, 5, 15), u2)
        // 没 usage / 全零 / 空都不记
        assertNull(ModelUsage.parse(JSONObject("""{"choices":[]}""")))
        assertNull(ModelUsage.parse(JSONObject(
            """{"usage":{"prompt_tokens":0,""" +
            """"completion_tokens":0,"total_tokens":0}}""")))
        assertNull(ModelUsage.parse(null))
    }

    @Test
    fun parseGeminiAndAnthropicUsage() {
        // Gemini：思考词元算进输出
        val g = ModelUsage.parse(JSONObject(
            """{"usageMetadata":{"promptTokenCount":200,""" +
            """"candidatesTokenCount":80,"thoughtsTokenCount":20,""" +
            """"totalTokenCount":300}}"""))
        assertEquals(TokenUsage(200, 100, 300), g)
        // Anthropic message_start：usage 在 message 里，
        // 缓存读写算进输入
        val a = ModelUsage.parse(JSONObject(
            """{"type":"message_start","message":{"usage":""" +
            """{"input_tokens":100,"cache_read_input_tokens":40,""" +
            """"cache_creation_input_tokens":10,""" +
            """"output_tokens":1}}}"""))
        assertEquals(TokenUsage(150, 1, 151), a)
        // Anthropic message_delta：只有累计输出
        val d = ModelUsage.parse(JSONObject(
            """{"type":"message_delta","usage":""" +
            """{"output_tokens":90}}"""))
        assertEquals(TokenUsage(0, 90, 90), d)
    }

    @Test
    fun mergeStreamTakesMaxNotSum() {
        // Gemini 累计片：取最大不相加
        val m = ModelUsage.mergeStream(
            TokenUsage(200, 30, 230), TokenUsage(200, 100, 300))
        assertEquals(TokenUsage(200, 100, 300), m)
        // Anthropic 输入/输出分片：拼齐
        val a = ModelUsage.mergeStream(
            TokenUsage(150, 1, 151), TokenUsage(0, 90, 90))
        assertEquals(TokenUsage(150, 90, 240), a)
        assertEquals(TokenUsage(1, 2, 3),
            ModelUsage.mergeStream(null, TokenUsage(1, 2, 3)))
        assertEquals(TokenUsage(1, 2, 3),
            ModelUsage.mergeStream(TokenUsage(1, 2, 3), null))
        assertNull(ModelUsage.mergeStream(null, null))
    }

    @Test
    fun recordAccumulatesByProvider() {
        var list = ModelUsage.record(emptyList(),
            "Inferaft · 备线", "https://inferaft.com/v1",
            "deepseek-v4.1-flash", TokenUsage(100, 50, 150), 1000)
        list = ModelUsage.record(list, "Inferaft · 备线",
            "https://inferaft.com/v1", "deepseek-v4.1-flash",
            TokenUsage(200, 100, 300), 2000)
        list = ModelUsage.record(list, "智谱 GLM",
            "https://open.bigmodel.cn/api/paas/v4/",
            "glm-4.7-flash", TokenUsage(10, 5, 15), 3000)
        assertEquals(2, list.size)
        // 按总词元降序，备线在前
        val inf = list[0]
        assertEquals("Inferaft · 备线", inf.provider)
        assertEquals(2L, inf.requests)
        assertEquals(300L, inf.promptTokens)
        assertEquals(150L, inf.completionTokens)
        assertEquals(450L, inf.totalTokens)
        assertEquals(2000L, inf.lastAt)
        // 编码/读回往返不丢
        assertEquals(list, ModelUsage.decode(
            ModelUsage.encode(list)))
        // 坏数据不崩
        assertTrue(ModelUsage.decode("不是JSON").isEmpty())
        assertTrue(ModelUsage.decode("").isEmpty())
        assertTrue(ModelUsage.decode(
            """[{"provider":"","total":10},""" +
            """{"provider":"X","total":-5}]""").isEmpty())
    }

    @Test
    fun freeTierAndCostText() {
        assertTrue(ModelUsage.isFreeTier(
            "Inferaft · 备线", "https://inferaft.com/v1"))
        assertTrue(ModelUsage.isFreeTier(
            "随便名", "https://inferaft.com/v1"))
        assertTrue(ModelUsage.isFreeTier("AMD",
            "https://developer.amd.com.cn/radeon/api/v1"))
        // 冒充域名不标免费
        assertFalse(ModelUsage.isFreeTier("随便名",
            "https://inferaft.com.evil.example/v1"))
        assertFalse(ModelUsage.isFreeTier("智谱 GLM",
            "https://open.bigmodel.cn/api/paas/v4/"))

        val free = ProviderUsage("Inferaft · 备线",
            "https://inferaft.com/v1", "deepseek-v4.1-flash",
            2, 300, 150, 450, 2000)
        assertEquals("免费（额度内）", ModelUsage.costText(free))
        assertTrue(ModelUsage.summaryLine(free)
            .contains("Inferaft · 备线"))
        assertTrue(ModelUsage.summaryLine(free).contains("免费"))

        // 单价没核实：明说未知，不编费用
        val paid = ProviderUsage("智谱 GLM",
            "https://open.bigmodel.cn/api/paas/v4/",
            "glm-4.7-flash", 1, 1000, 500, 1500, 1000)
        assertTrue(ModelUsage.costText(paid).contains("费用未知"))
        assertNull(ModelUsage.priceOf(paid.baseUrl, paid.model))

        // 估算纯逻辑：百万输入 2 元 + 百万输出 8 元
        val yuan = ModelUsage.estimateYuan(1_000_000, 500_000,
            ModelPrice(2.0, 8.0))
        assertEquals(6.0, yuan, 0.0001)
    }
}
