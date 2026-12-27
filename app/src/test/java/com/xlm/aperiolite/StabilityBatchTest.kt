package com.xlm.aperiolite

import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.core.PluginRefreshSignal
import com.xlm.aperiolite.data.ModelPresets
import com.xlm.aperiolite.data.RestoreOutcome
import com.xlm.aperiolite.data.planSecretRestore
import com.xlm.aperiolite.tools.ESSENTIAL_BUILTIN_IDS
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.mcpCollectTools
import com.xlm.aperiolite.tools.mcpContentSummary
import com.xlm.aperiolite.tools.McpManager
import com.xlm.aperiolite.tools.shareCopyName
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 「稳」剩余子批单测：HTTP MCP 分页/非文本摘要、跨机恢复
 * 待重填、FileProvider 副本命名、Anthropic/Gemini 预设
 * 不写死模型名、essential 最小集且开关不锁死。
 */
class StabilityBatchTest {

    private fun page(vararg names: String, next: String? = null): JSONObject {
        val tools = JSONArray()
        names.forEach {
            tools.put(JSONObject().put("name", it)
                .put("description", "工具$it"))
        }
        val o = JSONObject().put("tools", tools)
        if (next != null) o.put("nextCursor", next)
        return o
    }

    @Test
    fun mcpToolsListPaginationMergedAndDeduped() {
        val cursors = mutableListOf<String?>()
        val merged = mcpCollectTools { cursor ->
            cursors += cursor
            when (cursor) {
                null -> page("a", "b", next = "c1")
                "c1" -> page("b", "c", next = "c2")
                else -> page("d")
            }
        }
        assertEquals(listOf(null, "c1", "c2"), cursors)
        val tools = merged.optJSONArray("tools")!!
        assertEquals(4, tools.length())
        assertEquals(
            listOf("a", "b", "c", "d"),
            (0 until tools.length()).map {
                tools.optJSONObject(it).optString("name")
            })
    }

    @Test
    fun mcpToolsListRepeatedCursorFailsExplicitly() {
        try {
            mcpCollectTools { page("a", next = "same") }
            fail("游标重复应抛错明说没列全")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("没列全"))
        }
    }

    @Test
    fun mcpToolsListTooManyPagesFailsExplicitly() {
        var n = 0
        try {
            mcpCollectTools(maxPages = 3) { page("t${n++}", next = "c$n") }
            fail("分页超上限应抛错明说没列全")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("没列全"))
        }
    }

    @Test
    fun mcpNonTextContentSummarizedNotDropped() {
        val secretB64 = "aGVsbG8td29ybGQtc2VjcmV0"
        val result = JSONObject()
            .put("content", JSONArray()
                .put(JSONObject().put("type", "text")
                    .put("text", "正文结果"))
                .put(JSONObject().put("type", "image")
                    .put("mimeType", "image/png")
                    .put("data", secretB64))
                .put(JSONObject().put("type", "audio")
                    .put("mimeType", "audio/wav")
                    .put("data", secretB64))
                .put(JSONObject().put("type", "resource")
                    .put("resource", JSONObject()
                        .put("uri", "file:///tmp/a.txt")
                        .put("mimeType", "text/plain")
                        .put("text", "资源正文")))
                .put(JSONObject().put("type", "resource_link")
                    .put("uri", "https://example.com/x")
                    .put("name", "链接名")
                    .put("mimeType", "text/html"))
                .put(JSONObject().put("type", "future_type")
                    .put("data", secretB64)
                    .put("extra", 1)))
            .put("structuredContent",
                JSONObject().put("count", 3))
        val out = mcpContentSummary(result)
        assertTrue(out.contains("正文结果"))
        assertTrue(out.contains("图片") && out.contains("image/png"))
        assertTrue(out.contains("音频") && out.contains("audio/wav"))
        assertTrue(out.contains("file:///tmp/a.txt"))
        assertTrue(out.contains("资源正文"))
        assertTrue(out.contains("资源链接") &&
            out.contains("https://example.com/x"))
        assertTrue(out.contains("future_type"))
        assertTrue(out.contains("结构化结果") && out.contains("\"count\":3"))
        // base64 原文绝不灌进结果
        assertFalse(out.contains(secretB64))
    }

    @Test
    fun mcpEmptyContentSummarizesBlank() {
        assertEquals("", mcpContentSummary(JSONObject()))
        assertEquals("", mcpContentSummary(
            JSONObject().put("content", JSONArray())))
    }

    @Test
    fun secretRestorePlanFourCases() {
        // 备份没带密钥：不存、不算待重填
        assertEquals("" to false,
            planSecretRestore("", false, null)
                .let { it.storedEnc to it.needsRefill })
        // 带了且本机能解：原样存
        assertEquals("enc" to false,
            planSecretRestore("enc", true, null)
                .let { it.storedEnc to it.needsRefill })
        // 解不开但本机同项有可用密钥：保留本机、不待重填
        assertEquals("local" to false,
            planSecretRestore("enc", false, "local")
                .let { it.storedEnc to it.needsRefill })
        // 解不开且本机没有：清掉坏密文、标待重填
        assertEquals("" to true,
            planSecretRestore("enc", false, null)
                .let { it.storedEnc to it.needsRefill })
    }

    @Test
    fun restoreOutcomeMessageListsRefillItems() {
        val msg = RestoreOutcome(true, listOf(
            "模型配置「智谱 GLM」的 API 密钥", "GitHub 账号令牌"))
            .message()
        assertTrue(msg.contains("2 项"))
        assertTrue(msg.contains("智谱 GLM"))
        assertTrue(msg.contains("GitHub 账号令牌"))
        assertTrue(msg.contains("重新填写"))
        assertTrue(RestoreOutcome(true).message()
            .contains("不用重填"))
        assertTrue(RestoreOutcome(false).message()
            .contains("未覆盖"))
    }

    @Test
    fun anthropicGeminiPresetsHaveNoHardcodedModel() {
        val gemini = ModelPresets.all.first { it.name == "Google Gemini" }
        val claude = ModelPresets.all.first { it.name == "Anthropic Claude" }
        assertEquals("", gemini.model)
        assertEquals("", claude.model)
        assertTrue(gemini.needsModelList)
        assertTrue(claude.needsModelList)
        // 地址/协议保留，拉列表靠它们
        assertEquals("https://generativelanguage.googleapis.com/v1beta",
            gemini.baseUrl)
        assertEquals("https://api.anthropic.com/v1", claude.baseUrl)
        // 旧的未核实假名不再出现在任何预设里
        assertTrue(ModelPresets.all.none {
            it.model == "gemini-3.8-flash" ||
                it.model == "claude-sonnet-5-5"
        })
    }

    @Test
    fun shareCopyNameSanitized() {
        assertEquals("123-report.pdf", shareCopyName("report.pdf", 123))
        assertEquals("123-a_b_c.txt", shareCopyName("a/b\\c.txt", 123))
        assertEquals("123-file", shareCopyName("...", 123))
        assertFalse(shareCopyName("../../etc/passwd", 1).contains("/"))
    }

    @Test
    fun essentialScopeMinimalAndSwitchNotLocked() {
        assertEquals(setOf("daily", "system"), ESSENTIAL_BUILTIN_IDS)
        // essential 只防删除，开关仍归用户
        val tool = object : Tool {
            override val name = "稳定批测试工具"
            override val nameEn = "stability_batch_probe"
            override val description = "测试"
            override val paramsSchema = "{}"
            override val risk = Risk.SAFE
            override fun match(text: String) = false
            override fun describe(text: String) = name
            override fun run(
                ctx: android.content.Context, text: String
            ) = ToolResult(true, "ok")
        }
        val manifest = PluginManifest(
            "stability_batch_probe_pack", "稳定批测试包",
            "1.0.0", 1, 1, essential = true)
        val plugin = object : Plugin {
            override val name = "稳定批测试包"
            override fun tools() = listOf(tool)
        }
        try {
            val initialTick = PluginRefreshSignal.tick
            PluginRegistry.setDeclaredManifests(listOf(manifest), hostVersionCode = 221)
            assertEquals(221, PluginRegistry.declaredHostVersionCode())
            assertEquals(manifest, PluginRegistry.declaredManifests().single())
            assertTrue(PluginRefreshSignal.tick > initialTick)
            val updatedManifest = manifest.copy(version = "2.0.0")
            var tick = PluginRefreshSignal.tick
            PluginRegistry.replaceDeclaredCodeManifests(listOf(updatedManifest))
            assertEquals("2.0.0", PluginRegistry.declaredManifests().single().version)
            assertTrue(PluginRefreshSignal.tick > tick)

            tick = PluginRefreshSignal.tick
            assertTrue(PluginRegistry.register(manifest, plugin, 221).ok)
            assertTrue(PluginRefreshSignal.tick > tick)
            tick = PluginRefreshSignal.tick
            PluginRegistry.setEnabled(manifest.id, true)
            assertTrue(PluginRegistry.isEnabled(manifest.id))
            assertTrue(PluginRefreshSignal.tick > tick)
            tick = PluginRefreshSignal.tick
            PluginRegistry.setEnabled(manifest.id, false)
            assertFalse(PluginRegistry.isEnabled(manifest.id))
            assertTrue(PluginRefreshSignal.tick > tick)
            PluginRegistry.setOnDemandEligible(setOf(manifest.id))
            assertTrue(PluginRegistry.isOnDemandEligible(manifest.id))
            tick = PluginRefreshSignal.tick
            // 即使包本来已关闭，用户再次手动关闭也必须撤销按需资格并刷新。
            PluginRegistry.setEnabled(manifest.id, false)
            assertFalse(PluginRegistry.isOnDemandEligible(manifest.id))
            assertTrue(PluginRefreshSignal.tick > tick)
            assertFalse(PluginRegistry.unregister(manifest.id).ok)
        } finally {
            PluginRegistry.clearAll()
        }
    }
    @Test
    fun pluginRegistrationFailureIsInspectableAndClearedOnSuccess() {
        PluginRegistry.clearAll()
        val manifest = PluginManifest(
            id = "bad_plugin_test", name = "测试插件", version = "1.0.0",
            apiVersion = 99, minHostVersionCode = 1
        )
        val plugin = object : Plugin {
            override val name = manifest.name
            override fun tools(): List<Tool> = emptyList()
        }
        PluginRegistry.setDeclaredManifests(listOf(manifest), 300)
        val failed = PluginRegistry.register(manifest, plugin, 300)
        assertFalse(failed.ok)
        assertTrue(PluginRegistry.registrationIssue(manifest.id)
            ?.contains("接口版本不兼容") == true)

        val corrected = manifest.copy(apiVersion = PluginRegistry.HOST_API)
        PluginRegistry.setDeclaredManifests(listOf(corrected), 300)
        assertTrue(PluginRegistry.register(corrected, plugin, 300).ok)
        assertEquals(null, PluginRegistry.registrationIssue(manifest.id))

        // 再次注册已运行包只是重复请求，不得污染其健康状态。
        assertFalse(PluginRegistry.register(corrected, plugin, 300).ok)
        assertEquals(null, PluginRegistry.registrationIssue(manifest.id))
        PluginRegistry.setDeclaredManifests(emptyList(), 300)
        assertEquals(null, PluginRegistry.registrationIssue(manifest.id))
    }

    @Test
    fun mcpInventoryStateExplainsDisabledUnverifiedFailedAndEmptyServers() {
        assertEquals("已停用", McpManager.inventoryState(
            false, 0L, "", 0))
        assertEquals("尚未验证", McpManager.inventoryState(
            true, 0L, "", 0))
        assertEquals("验证失败：连接超时", McpManager.inventoryState(
            true, 100L, "连接超时", 0))
        assertEquals("已验证·未发现工具", McpManager.inventoryState(
            true, 100L, "", 0))
        assertEquals("已验证·发现 3 个工具", McpManager.inventoryState(
            true, 100L, "", 3))
        assertEquals("验证失败：令牌错误", McpManager.inventoryState(
            true, 100L, "令牌错误", 5))
    }

    @Test
    fun mcpDeclaredRefreshPreservesBuiltinAndCodeInventories() {
        PluginRegistry.clearAll()
        val builtin = PluginManifest(
            id = "inventory_builtin", name = "内置", version = "1",
            apiVersion = 1, minHostVersionCode = 1, source = "内置"
        )
        val code = PluginManifest(
            id = "inventory_code", name = "用户代码", version = "1",
            apiVersion = 1, minHostVersionCode = 1, source = "粘贴代码"
        )
        val mcp = PluginManifest(
            id = "mcp_server_test", name = "MCP测试", version = "1",
            apiVersion = 1, minHostVersionCode = 1, source = "MCP远程"
        )
        PluginRegistry.setDeclaredManifests(listOf(builtin, code), 300)
        PluginRegistry.replaceDeclaredMcpManifests(listOf(mcp))
        assertEquals(setOf(builtin.id, code.id, mcp.id),
            PluginRegistry.declaredManifests().map { it.id }.toSet())
        // 更新用户代码插件清单不能把 MCP 声明清掉。
        PluginRegistry.replaceDeclaredCodeManifests(listOf(code.copy(version = "2")))
        assertEquals(setOf(builtin.id, code.id, mcp.id),
            PluginRegistry.declaredManifests().map { it.id }.toSet())
        assertEquals("2", PluginRegistry.declaredManifests()
            .first { it.id == code.id }.version)
        PluginRegistry.replaceDeclaredMcpManifests(emptyList())
        assertEquals(setOf(builtin.id, code.id),
            PluginRegistry.declaredManifests().map { it.id }.toSet())
    }

}
