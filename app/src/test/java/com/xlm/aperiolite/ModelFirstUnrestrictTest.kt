package com.xlm.aperiolite

import com.xlm.aperiolite.core.AnthropicNative
import com.xlm.aperiolite.core.CapabilityItem
import com.xlm.aperiolite.core.CapabilityScanner
import com.xlm.aperiolite.core.GeminiNative
import com.xlm.aperiolite.core.RealtimeFacts
import com.xlm.aperiolite.core.formatShellOutput
import com.xlm.aperiolite.data.AutoMemory
import com.xlm.aperiolite.data.MemoryItem
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelRole
import com.xlm.aperiolite.data.ModelRoles
import com.xlm.aperiolite.data.Qualifier
import com.xlm.aperiolite.data.QualifierScope
import com.xlm.aperiolite.data.QualifierSource
import com.xlm.aperiolite.data.Qualifiers
import com.xlm.aperiolite.data.RoleCandidate
import com.xlm.aperiolite.data.ThinkingLevel
import com.xlm.aperiolite.data.ThinkingSupport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-24 模型为主去束缚回归：提示词原则化不堆禁令、
 * 限定词只注入用户自加、绑定不被旧探测否掉、输出上限/
 * 工具结果截断不丢尾巴不静默。
 */
class ModelFirstUnrestrictTest {

    @Test fun capabilitySummaryIsPrincipleNotBanList() {
        val withTools = CapabilityScanner.summaryForModel(
            listOf(CapabilityItem("工具·网页搜索", true, "搜索")),
            canCallTools = true)
        assertTrue("闲聊" in withTools && "不必调工具" in withTools)
        assertFalse("禁止" in withTools)
        assertFalse("只能通过" in withTools)
        val noTools = CapabilityScanner.summaryForModel(
            emptyList(), canCallTools = false)
        assertTrue("能答的直接答" in noTools)
        assertFalse("不许" in noTools)
        assertFalse("不要列" in noTools)
        // 实时规矩压缩：原则在、长禁令不在
        assertTrue(RealtimeFacts.promptRule(true).length < 220)
        assertTrue(RealtimeFacts.promptRule(false).length < 220)
    }

    @Test fun presetQualifiersNeverInjected() {
        val preset = Qualifier("q1", "预置规矩不要注入",
            source = QualifierSource.PRESET, presetKey = "x")
        val mine = Qualifier("q2", "我自己加的规矩",
            source = QualifierSource.USER)
        val hint = Qualifiers.hintForModel(
            listOf(preset, mine), QualifierScope.CHAT, "你好")
        assertFalse("预置规矩" in hint)
        assertTrue("我自己加的规矩" in hint)
        assertEquals("", Qualifiers.hintForModel(
            listOf(preset), QualifierScope.CHAT, "你好"))
    }

    @Test fun qualifierAndMemoryTruncationIsExplicit() {
        val many = (1..40).map {
            Qualifier("q$it", "规矩第${it}条" + "长".repeat(90),
                source = QualifierSource.USER, createdAt = it.toLong())
        }
        val hint = Qualifiers.hintForModel(
            many, QualifierScope.CHAT, "你好")
        assertTrue("未带入" in hint)
        val mems = (1..8).map {
            MemoryItem(it.toLong(),
                "以后回复第${it}种风格" + "长".repeat(120),
                it.toLong())
        }
        assertTrue("未带入" in
            AutoMemory.hintForModel("讲个笑话", mems))
    }

    @Test fun boundOverridesStaleProbeButNotStructure() {
        val visionNo = RoleCandidate("p1", "p1",
            "https://api.example.com/v1", "some-vision-model",
            true, visionState = ModelCapabilities.NO)
        val bound = ModelRoles.resolve(ModelRole.VISION,
            listOf(visionNo), currentId = "p1", boundId = "p1")
        assertEquals(ModelRoles.Source.BOUND, bound.source)
        assertTrue("按你的绑定照用" in bound.note)
        // 自动选仍严格：判✕不自动征用
        val auto = ModelRoles.resolve(ModelRole.VISION,
            listOf(visionNo), currentId = "p1", boundId = null)
        assertEquals(null, auto.candidate)
        // 结构问题（没密钥）绑定也拦
        val noKey = ModelRoles.resolve(ModelRole.VISION,
            listOf(visionNo.copy(hasKey = false)),
            currentId = "p1", boundId = "p1")
        assertEquals(ModelRoles.Source.NONE, noKey.source)
    }

    @Test fun anthropicMaxTokensByGeneration() {
        assertEquals(4096,
            AnthropicNative.defaultMaxTokens("claude-3-opus-20240229"))
        assertEquals(8192,
            AnthropicNative.defaultMaxTokens("claude-3-5-sonnet-latest"))
        assertEquals(32768,
            AnthropicNative.defaultMaxTokens("claude-sonnet-4-5"))
        assertEquals(8192,
            AnthropicNative.defaultMaxTokens("some-alias"))
        val body = AnthropicNative.convertBody(JSONObject()
            .put("model", "claude-sonnet-4-5")
            .put("messages", JSONArray().put(JSONObject()
                .put("role", "user").put("content", "hi"))))
        assertEquals(32768, body.optInt("max_tokens"))
    }

    @Test fun anthropicToolResultKeepsTailAndThinking() {
        val long = "头".repeat(9000) + "尾巴结论"
        val body = AnthropicNative.convertBody(JSONObject()
            .put("model", "claude-sonnet-4-5")
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "user")
                    .put("content", "查一下"))
                .put(JSONObject().put("role", "assistant")
                    .put("content", JSONArray()
                        .put(JSONObject().put("type", "thinking")
                            .put("thinking", "想一想")
                            .put("signature", "sig123"))
                        .put(JSONObject().put("type", "text")
                            .put("text", "好")))
                    .put("tool_calls", JSONArray().put(JSONObject()
                        .put("id", "t1").put("type", "function")
                        .put("function", JSONObject()
                            .put("name", "web_search")
                            .put("arguments", "{}")))))
                .put(JSONObject().put("role", "tool")
                    .put("name", "web_search")
                    .put("tool_call_id", "t1")
                    .put("content", long))))
        val text = body.toString()
        assertTrue("尾巴结论" in text)
        assertTrue("中间省略" in text)
        assertTrue("sig123" in text)
        // 空正文被长度截断：明说，不冒充没返回
        val parsed = AnthropicNative.parseResponse(JSONObject(
            """{"stop_reason":"max_tokens","content":[]}"""))
        assertTrue("截断" in parsed.error)
    }

    @Test fun geminiSafetyCapAndEmptyTruncation() {
        val safety = GeminiNative.safetySettings()
        assertEquals(4, safety.length())
        for (i in 0 until safety.length())
            assertEquals("BLOCK_NONE",
                safety.getJSONObject(i).optString("threshold"))
        val long = "头".repeat(9000) + "尾巴结论"
        val body = GeminiNative.convertBody(JSONObject()
            .put("model", "gemini-2.5-flash")
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "user")
                    .put("content", "查"))
                .put(JSONObject().put("role", "assistant")
                    .put("content", "")
                    .put("tool_calls", JSONArray().put(JSONObject()
                        .put("id", "t1").put("type", "function")
                        .put("function", JSONObject()
                            .put("name", "web_search")
                            .put("arguments", "{}")))))
                .put(JSONObject().put("role", "tool")
                    .put("name", "web_search")
                    .put("tool_call_id", "t1")
                    .put("content", long))))
        assertTrue("尾巴结论" in body.toString())
        val parsed = GeminiNative.parseResponse(JSONObject(
            """{"candidates":[{"finishReason":"MAX_TOKENS",""" +
                """"content":{"parts":[]}}]}"""))
        assertTrue("截断" in parsed.error)
    }

    @Test fun geminiThinkingBudgetRaisesOutputCap() {
        val body = GeminiNative.convertBody(JSONObject()
            .put("model", "gemini-2.5-flash")
            .put("max_tokens", 512)
            .put("reasoning_effort", "high")
            .put("messages", JSONArray().put(JSONObject()
                .put("role", "user").put("content", "hi"))))
        val cfg = body.optJSONObject("generationConfig")
        // 512 正文额度 + 8192 思考预算，思考不吃光正文
        assertEquals(512 + 8192, cfg?.optInt("maxOutputTokens"))
    }

    @Test fun geminiUnsupportedImageDegradesNotFails() {
        val body = GeminiNative.convertBody(JSONObject()
            .put("model", "gemini-2.5-flash")
            .put("messages", JSONArray().put(JSONObject()
                .put("role", "user")
                .put("content", JSONArray()
                    .put(JSONObject().put("type", "text")
                        .put("text", "看图"))
                    .put(JSONObject().put("type", "image_url")
                        .put("image_url", JSONObject().put("url",
                            "data:image/bmp;base64,AAAA")))))))
        assertTrue("不支持这个格式" in body.toString())
    }

    @Test fun shellOutputKeepsHeadAndTail() {
        val full = "头".repeat(9000) + "尾巴报错"
        val out = formatShellOutput(full, false, 30000)
        assertTrue(out.startsWith("头"))
        assertTrue(out.endsWith("尾巴报错"))
        assertTrue("30000" in out)
        assertEquals("短输出",
            formatShellOutput("短输出", false, 9))
    }

    @Test fun fastThinkingHintNotBrevityOrder() {
        val hint = ThinkingSupport.apply(JSONObject(),
            "https://api.example.com/v1", "unknown-model",
            ThinkingLevel.FAST, learnedOff = false)
        assertFalse("简洁" in hint)
        assertTrue("篇幅按问题需要" in hint)
    }
}
