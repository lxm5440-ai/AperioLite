package com.xlm.aperiolite

import com.xlm.aperiolite.core.AutoToolRouter
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelProfile
import com.xlm.aperiolite.data.ModelRole
import com.xlm.aperiolite.data.ModelRoles
import com.xlm.aperiolite.data.ModelToolSupport
import com.xlm.aperiolite.data.RoleCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 功能模型绑定 + 自动路由接原生协议的纯逻辑回归：
 * 绑定优先/失效明说退自动/未绑定自动选（免费与当前优先，
 * 不自动征用贵模型），选工具绑 Claude/Gemini 原生也能配对，
 * 原生选工具响应解析不执行半截调用。
 */
class ModelRolesTest {

    private fun cand(
        id: String, base: String, model: String, hasKey: Boolean = true,
        chat: String = ModelCapabilities.UNKNOWN,
        tools: String = ModelCapabilities.UNKNOWN,
        vision: String = ModelCapabilities.UNKNOWN
    ) = RoleCandidate(id, id, base, model, hasKey, chat, tools, vision)

    private val zhipu = cand("p1",
        "https://open.bigmodel.cn/api/paas/v4/", "glm-4.7-flash")
    private val pureChat = cand("p2",
        "https://open.bigmodel.cn/api/paas/v4/", "glm-4-flash")
    private val claude = cand("p3",
        "https://api.anthropic.com/v1", "claude-sonnet-5-5")
    private val gemini = cand("p4",
        "https://generativelanguage.googleapis.com/v1beta",
        "gemini-3.8-flash")
    private val toolcall = cand("p5",
        "https://api.scaledown.ai/v1", "toolcall")
    private val all = listOf(zhipu, pureChat, claude, gemini, toolcall)

    @Test fun bindingEncodeDecodeRoundTripAndDropsBad() {
        val map = mapOf(ModelRole.TRANSLATE to "p123",
            ModelRole.TOOL_PICK to "p456_2")
        assertEquals(map, ModelRoles.decode(ModelRoles.encode(map)))
        // 坏条目逐条丢，好的留；未知角色不认
        assertEquals(mapOf(ModelRole.SUMMARY to "p9"),
            ModelRoles.decode("summary=p9;nope=p1;translate=;bad"))
        assertTrue(ModelRoles.decode("").isEmpty())
        assertTrue(ModelRoles.decode(null).isEmpty())
    }

    @Test fun boundWinsAndInvalidBoundFallsBackWithNote() {
        val bound = ModelRoles.resolve(ModelRole.SUMMARY, all,
            currentId = "p1", boundId = "p3")
        assertEquals(ModelRoles.Source.BOUND, bound.source)
        assertEquals("p3", bound.candidate?.id)

        // 绑的配置被删：明说 + 退回自动选（当前）
        val deleted = ModelRoles.resolve(ModelRole.SUMMARY, all,
            currentId = "p1", boundId = "pGone")
        assertEquals(ModelRoles.Source.AUTO, deleted.source)
        assertEquals("p1", deleted.candidate?.id)
        assertTrue(deleted.note.contains("已不存在"))

        // 绑的没密钥：明说原因 + 退自动
        val noKey = ModelRoles.resolve(ModelRole.SUMMARY,
            listOf(zhipu, claude.copy(hasKey = false)),
            currentId = "p1", boundId = "p3")
        assertEquals(ModelRoles.Source.AUTO, noKey.source)
        assertTrue(noKey.note.contains("没填密钥"))

        // 纯聊天绑选工具、toolcall 绑翻译：能力不合，明说退自动
        val purePick = ModelRoles.resolve(ModelRole.TOOL_PICK, all,
            currentId = "p1", boundId = "p2")
        assertEquals("p5", purePick.candidate?.id)
        assertTrue(purePick.note.contains("不支持工具"))
        val toolTranslate = ModelRoles.resolve(ModelRole.TRANSLATE,
            all, currentId = "p1", boundId = "p5")
        assertEquals(ModelRoles.Source.AUTO, toolTranslate.source)
        assertTrue(toolTranslate.note.contains("只回工具选择"))
    }

    @Test fun autoTranslateOnlyFreeZhipuUnlessBound() {
        // 未绑定：借智谱密钥走免费 glm-4-flash，不用配置里的贵模型
        val auto = ModelRoles.resolve(ModelRole.TRANSLATE, all,
            currentId = "p3", boundId = null)
        assertEquals(ModelRoles.Source.AUTO, auto.source)
        assertEquals("glm-4-flash", auto.effectiveModel)
        // 没智谱：不自动征用当前 Claude 翻译，明说缺什么
        val none = ModelRoles.resolve(ModelRole.TRANSLATE,
            listOf(claude, gemini), currentId = "p3", boundId = null)
        assertNull(none.candidate)
        assertTrue(none.note.contains("智谱"))
        // 明确绑定 Claude 翻译：用它自己的模型
        val bound = ModelRoles.resolve(ModelRole.TRANSLATE,
            listOf(claude, gemini), currentId = "p4", boundId = "p3")
        assertEquals("claude-sonnet-5-5", bound.effectiveModel)
    }

    @Test fun autoToolPickOnlyToolOnlyUnlessBound() {
        // 未绑定：只自动用 toolcall，不征用 Claude 逐句选工具
        val auto = ModelRoles.resolve(ModelRole.TOOL_PICK,
            listOf(pureChat, claude), currentId = "p2", boundId = null)
        assertNull(auto.candidate)
        assertTrue(auto.note.contains("ScaleDown"))
        val withToolcall = ModelRoles.resolve(ModelRole.TOOL_PICK,
            all, currentId = "p2", boundId = null)
        assertEquals("p5", withToolcall.candidate?.id)
        // 绑定 Gemini 选工具：可用（原生协议在 pick 层接）
        val bound = ModelRoles.resolve(ModelRole.TOOL_PICK, all,
            currentId = "p2", boundId = "p4")
        assertEquals(ModelRoles.Source.BOUND, bound.source)
        assertEquals("p4", bound.candidate?.id)
    }

    @Test fun autoSummaryFastBorrowAndVisionProvenFirst() {
        // 当前是慢旗舰且已有明显更快的配置：总结借快模型
        // 说话（v0.53.169 定），不切换当前配置
        val summary = ModelRoles.resolve(ModelRole.SUMMARY, all,
            currentId = "p3", boundId = null)
        assertEquals("p1", summary.candidate?.id)
        // 当前已是快档：尊重当前，不借
        val currentFast = ModelRoles.resolve(ModelRole.SUMMARY,
            all, currentId = "p1", boundId = null)
        assertEquals("p1", currentFast.candidate?.id)
        // 当前正选中 toolcall：总结借第一份能聊天的，不拿 toolcall 总结
        val borrowed = ModelRoles.resolve(ModelRole.SUMMARY, all,
            currentId = "p5", boundId = null)
        assertEquals("p1", borrowed.candidate?.id)

        val proven = cand("p6", "https://api.deepseek.com/v1",
            "deepseek-chat", vision = ModelCapabilities.YES)
        val vision = ModelRoles.resolve(ModelRole.VISION,
            listOf(claude, proven), currentId = "p3", boundId = null)
        assertEquals("p6", vision.candidate?.id)
        // 名字认不出多模态：当前配置没判✕就先让它真试
        // （新模型/中转别名不凭名字清单断定看不了）
        val tryCurrent = ModelRoles.resolve(ModelRole.VISION,
            listOf(zhipu, pureChat), currentId = "p1", boundId = null)
        assertEquals("p1", tryCurrent.candidate?.id)
        // 当前实测看图✕、又没别的候选：明说没配好
        val noVision = ModelRoles.resolve(ModelRole.VISION,
            listOf(zhipu.copy(visionState =
                ModelCapabilities.NO)),
            currentId = "p1", boundId = null)
        assertNull(noVision.candidate)
        assertTrue(noVision.note.contains("看图"))
    }

    // ---- 自动路由配对（resolveFrom）----

    private fun profile(c: RoleCandidate) = ModelProfile(
        c.id, c.name, c.baseUrl, c.model, "", "auto",
        caps = ModelCapabilities(chat = c.chatState,
            tools = c.toolsState, vision = c.visionState,
            checkedAt = 1L))

    private fun route(
        currentId: String, boundRouterId: String? = null,
        verdict: ModelToolSupport.Verdict =
            ModelToolSupport.Verdict.UNKNOWN,
        candidates: List<RoleCandidate> = all
    ) = AutoToolRouter.resolveFrom(candidates.map { profile(it) },
        currentId, verdict,
        hasKey = { id -> candidates.first { it.id == id }.hasKey },
        boundRouterId = boundRouterId)

    @Test fun routerAutoPairingUnchanged() {
        // 纯聊天 + toolcall：自动配对（旧行为）
        val paired = route("p2",
            verdict = ModelToolSupport.Verdict.UNSUPPORTED)
        assertEquals("p2", paired?.chat?.profile?.id)
        assertEquals("p5", paired?.router?.profile?.id)
        assertEquals(false, paired?.routerBound)
        // 当前 Claude 自己支持工具：不配对、不多发请求
        assertNull(route("p3",
            verdict = ModelToolSupport.Verdict.SUPPORTED))
        // 当前选中 toolcall：借纯聊天模型说话
        val borrowed = route("p5",
            verdict = ModelToolSupport.Verdict.SUPPORTED)
        assertEquals("p5", borrowed?.router?.profile?.id)
        assertEquals("p2", borrowed?.chat?.profile?.id)
    }

    @Test fun routerBoundNativePairsAndSelfBoundDoesNotDoubleSend() {
        // 绑 Claude 选工具 + 纯聊天说话：原生路由器配对成立
        val boundClaude = route("p2", boundRouterId = "p3",
            verdict = ModelToolSupport.Verdict.UNSUPPORTED)
        assertEquals("p3", boundClaude?.router?.profile?.id)
        assertEquals("p2", boundClaude?.chat?.profile?.id)
        assertEquals(true, boundClaude?.routerBound)
        // 绑 Gemini 选工具 + 聊天模型自己也支持工具：明确绑定照走
        val boundGemini = route("p1", boundRouterId = "p4",
            verdict = ModelToolSupport.Verdict.SUPPORTED)
        assertEquals("p4", boundGemini?.router?.profile?.id)
        assertEquals("p1", boundGemini?.chat?.profile?.id)
        // 绑的正好是当前 Claude 且它自己能选工具：不配对免双发
        assertNull(route("p3", boundRouterId = "p3",
            verdict = ModelToolSupport.Verdict.SUPPORTED))
    }

    @Test fun routerInvalidBindingFallsBackToAutoWithNote() {
        // 绑的被删：退回 ScaleDown 自动配对，note 明说
        val deleted = route("p2", boundRouterId = "pGone",
            verdict = ModelToolSupport.Verdict.UNSUPPORTED)
        assertEquals("p5", deleted?.router?.profile?.id)
        assertTrue(deleted?.bindingNote?.contains("已不存在") == true)
        assertTrue(deleted?.statusText()?.contains("已不存在") == true)
        // 绑了纯聊天模型选工具：能力不合，退自动 + 明说
        val pure = route("p2", boundRouterId = "p2",
            verdict = ModelToolSupport.Verdict.UNSUPPORTED)
        assertEquals("p5", pure?.router?.profile?.id)
        assertTrue(pure?.bindingNote?.contains("不支持工具") == true)
    }

    // ---- 原生选工具响应解析 ----

    @Test fun nativePickParsesAnthropicAndGeminiCalls() {
        val anthropic = AutoToolRouter.parseNativePick(
            """{"type":"message","stop_reason":"tool_use","content":""" +
                """[{"type":"tool_use","id":"t1","name":"open_app",""" +
                """"input":{"name":"微信"}}]}""", anthropic = true)
        assertTrue(anthropic is AutoToolRouter.Pick.Tools)
        assertEquals("open_app",
            (anthropic as AutoToolRouter.Pick.Tools).calls[0].first)
        assertTrue(anthropic.calls[0].second.contains("微信"))

        val gemini = AutoToolRouter.parseNativePick(
            """{"candidates":[{"finishReason":"STOP","content":""" +
                """{"role":"model","parts":[{"functionCall":""" +
                """{"name":"web_search","args":{"query":"天气"}}}]}}]}""",
            anthropic = false)
        assertTrue(gemini is AutoToolRouter.Pick.Tools)
        assertEquals("web_search",
            (gemini as AutoToolRouter.Pick.Tools).calls[0].first)
    }

    @Test fun nativePickNoToolAndTruncationDegradeExplicitly() {
        // 选「不用工具」/只回文字：直接聊天，不算失败
        assertEquals(AutoToolRouter.Pick.NoTool,
            AutoToolRouter.parseNativePick(
                """{"type":"message","stop_reason":"tool_use","content":""" +
                    """[{"type":"tool_use","id":"t1",""" +
                    """"name":"no_tool_needed","input":{}}]}""",
                anthropic = true))
        assertEquals(AutoToolRouter.Pick.NoTool,
            AutoToolRouter.parseNativePick(
                """{"candidates":[{"finishReason":"STOP","content":""" +
                    """{"role":"model","parts":[{"text":"你好"}]}}]}""",
                anthropic = false))
        // 截断的调用不执行，明说降级（两家原生层都清掉半截调用）
        val truncatedA = AutoToolRouter.parseNativePick(
            """{"type":"message","stop_reason":"max_tokens","content":""" +
                """[{"type":"tool_use","id":"t1","name":"open_app",""" +
                """"input":{}}]}""", anthropic = true)
        assertTrue(truncatedA is AutoToolRouter.Pick.Failed)
        val truncatedG = AutoToolRouter.parseNativePick(
            """{"candidates":[{"finishReason":"MAX_TOKENS","content":""" +
                """{"role":"model","parts":[{"functionCall":""" +
                """{"name":"open_app","args":{}}}]}}]}""",
            anthropic = false)
        assertTrue(truncatedG is AutoToolRouter.Pick.Failed)
        // 看不懂的返回：明说失败，不冒充不用工具/已执行
        assertTrue(AutoToolRouter.parseNativePick("not json",
            anthropic = true) is AutoToolRouter.Pick.Failed)
    }
}
