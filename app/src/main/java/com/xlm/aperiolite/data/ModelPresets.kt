package com.xlm.aperiolite.data

import org.json.JSONObject

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexModelPresets1 by lazy { Regex("(^|[-_/])(o1|o3|o4)([-_]|$)") }

/** 供应商预设（AP1 式图标网格）：只填地址和模型建议，绝不填密钥。
 * group: common 常用 / relay 中转；icon 是网格里的简字标记。
 * needsModelList=true 的预设模型名故意留空：这家模型名核实
 * 不了/更新快，写死一个猜名只会让用户拿假名去撞接口；
 * 界面引导填好密钥后拉模型列表选真实 ID（保存可先只存
 * 地址+密钥，选好模型前明说不能聊天）。
 * note 是界面可见的一句说明（额度/定位等），选供应商网格和
 * 创建表单都显示；没说明就留空，不占位。 */
data class ModelPreset(val name: String, val baseUrl: String, val model: String,
    val keyUrl: String = "", val group: String = "common", val icon: String = "",
    val needsModelList: Boolean = false, val note: String = "")

object ModelPresets {
    val all = listOf(
        ModelPreset("智谱 GLM", "https://open.bigmodel.cn/api/paas/v4/", "glm-4.7-flash",
            "https://open.bigmodel.cn/usercenter/proj-mgmt/apikeys", icon = "智"),
        ModelPreset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat",
            "https://platform.deepseek.com/api_keys", icon = "D"),
        ModelPreset("豆包 · 火山方舟", "https://ark.cn-beijing.volces.com/api/v3",
            "doubao-seed-2-1-turbo-260628",
            "https://console.volcengine.com/ark/region:ark+cn-beijing/apiKey", icon = "火"),
        ModelPreset("OpenAI", "https://api.openai.com/v1", "", icon = "◎"),
        // Google Gemini 原生通道：AQ. Auth Key 走 x-goog-api-key +
        // generateContent，不走 OpenAI 兼容 Bearer（见 GeminiNative）
        ModelPreset("Google Gemini",
            "https://generativelanguage.googleapis.com/v1beta",
            "",
            "https://aistudio.google.com/apikey", icon = "G",
            needsModelList = true),
        // Anthropic 原生通道：x-api-key + anthropic-version +
        // /v1/messages，不走 OpenAI 兼容 Bearer（见 AnthropicNative）
        ModelPreset("Anthropic Claude", "https://api.anthropic.com/v1",
            "",
            "https://console.anthropic.com/settings/keys", icon = "C",
            needsModelList = true),
        ModelPreset("通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "qwen-plus", icon = "通"),
        ModelPreset("腾讯混元", "https://api.hunyuan.cloud.tencent.com/v1", "", icon = "腾"),
        ModelPreset("MiniMax", "https://api.minimaxi.com/v1", "", icon = "M"),
        ModelPreset("阶跃星辰", "https://api.stepfun.com/v1", "", icon = "阶"),
        ModelPreset("Mistral", "https://api.mistral.ai/v1", "", icon = "M"),
        ModelPreset("Groq", "https://api.groq.com/openai/v1", "", icon = "G"),
        ModelPreset("LongCat", "https://api.longcat.chat/openai/v1", "", icon = "L"),
        ModelPreset("Ollama Cloud", "https://ollama.com/v1", "", icon = "O"),
        // ScaleDown 是任务模型（分类/提取/摘要/压缩/选工具），不是通用聊天；
        // 默认 toolcall 只回一个工具选择，检测和测试都要带 tools，见 ModelToolSupport
        ModelPreset("ScaleDown", "https://api.scaledown.ai/v1", "toolcall",
            "https://www.scaledown.ai/auth", icon = "S"),
        // AMD 中国区 Token Factory：免费模型每日额度北京时间零点重置，
        // 模型池会变，默认 GLM-5.3-Flash，拉列表可换 DeepSeek/Qwen 等在线模型
        ModelPreset("AMD", "https://developer.amd.com.cn/radeon/api/v1",
            "GLM-5.3-Flash",
            "https://developer.amd.com.cn/radeon/tokenfactory", icon = "A"),
        ModelPreset("硅基流动", "https://api.siliconflow.cn/v1", "Qwen/Qwen3-8B",
            "https://cloud.siliconflow.cn/me/account/ak", group = "relay", icon = "硅"),
        ModelPreset("OpenRouter", "https://openrouter.ai/api/v1", "",
            group = "relay", icon = "⇄"),
        ModelPreset("NVIDIA", "https://integrate.api.nvidia.com/v1", "",
            group = "relay", icon = "N"),
        ModelPreset("无问芯穹", "", "", group = "relay", icon = "无"),
        ModelPreset("PPInfra", "https://api.ppinfra.com/v3/openai", "",
            group = "relay", icon = "P"),
        ModelPreset("Novita AI", "https://api.novita.ai/v3/openai", "",
            group = "relay", icon = "N"),
        // Inferaft 备线（2026-12-22 用户定）：免费额度每天 500 万
        // 词元、5 小时内最多 200 万，到 2027-03-30；只作备线，
        // 不抢主线。模型 deepseek-v4.1-flash 预填，密钥用户自填，
        // 绝不预填。工具支持按 deepseek-v4 族判定（见
        // ModelToolSupport.supportedHints），不误判纯聊天。
        ModelPreset("Inferaft · 备线", "https://inferaft.com/v1",
            "deepseek-v4.1-flash",
            "https://inferaft.com", group = "relay", icon = "I",
            note = "备线：免费每天 500 万词元，5 小时内最多 200 万，" +
                "到 2027-03-30；密钥自己填"),
        ModelPreset("自定义", "", "", group = "relay", icon = "＋")
    )
    /** 已有配置归到哪个供应商（顶部胶囊分组）：先按地址，再按名称。 */
    fun providerOf(name: String, baseUrl: String): String {
        val b = normalizeModelBaseUrl(baseUrl)
        // 已有自定义配置只要填的是 Google 地址（原生或兼容入口）
        // 就归到 Google Gemini，不用重建
        if (HostGuard.isGemini(b) ||
            name.contains("Gemini", ignoreCase = true)) {
            return "Google Gemini"
        }
        if (HostGuard.isAnthropic(b) ||
            name.contains("Anthropic", ignoreCase = true) ||
            name.contains("Claude", ignoreCase = true)) {
            return "Anthropic Claude"
        }
        all.firstOrNull { it.baseUrl.isNotEmpty() &&
            normalizeModelBaseUrl(it.baseUrl) == b }?.let { return it.name }
        all.firstOrNull { it.name != "自定义" &&
            (name.contains(it.name.substringBefore(" ·")) ||
             it.name.substringBefore(" ·").contains(name)) }?.let { return it.name }
        return name.ifBlank { "自定义" }
    }
    fun iconOf(provider: String): String =
        all.firstOrNull { it.name == provider }?.icon
            ?: provider.take(1).ifBlank { "＋" }

    /** 供应商的界面说明（额度/定位）；没有就空串，界面不显示。 */
    fun noteOf(provider: String): String =
        all.firstOrNull { it.name == provider }?.note.orEmpty()
}

/** 思考程度：自动/快速/标准/深入，按模型配置保存。 */
object ThinkingLevel {
    const val AUTO = "auto"; const val FAST = "fast"
    const val STANDARD = "standard"; const val DEEP = "deep"
    val all = listOf(AUTO to "自动", FAST to "快速", STANDARD to "标准", DEEP to "深入")
    fun normalize(v: String): String =
        if (all.any { it.first == v }) v else AUTO
    fun label(v: String): String = all.firstOrNull { it.first == v }?.second ?: "自动"
}

/**
 * 思考程度真实落到请求：只给已知支持的模型族传对应参数，不乱传。
 * 智谱 GLM-4.5+/豆包 Ark 用 thinking.type；Qwen3 用 enable_thinking+thinking_budget；
 * GPT-5/o 系列用 reasoning_effort。纯聊天/未知模型不传原生参数，
 * 只用系统提示差异（快速求简洁、深入先拆解核对）。
 */
object ThinkingSupport {
    enum class Kind { EFFORT, THINKING_TYPE, ENABLE_BUDGET, GEMINI, ANTHROPIC, NONE, UNKNOWN }

    fun kind(baseUrl: String, model: String): Kind {
        val m = model.trim().lowercase()
        if (m.isEmpty()) return Kind.UNKNOWN
        // ScaleDown 任务模型没有原生思考参数，toolcall 只回工具选择，别乱传被拒
        if (HostGuard.isScaleDown(baseUrl) ||
            m.startsWith("toolcall")) return Kind.NONE
        if (m in setOf("glm-4-flash", "glm-4v-flash", "glm-4.6v-flash") ||
            m.startsWith("glm-4v") || m.startsWith("glm-4.6v") ||
            listOf("embedding", "rerank", "whisper", "tts", "cogview", "cogvideo")
                .any { it in m }) return Kind.NONE
        if (HostGuard.isGemini(baseUrl) || m.startsWith("gemini"))
            return Kind.GEMINI
        if (HostGuard.isAnthropic(baseUrl) || m.startsWith("claude") ||
            "claude" in m)
            return Kind.ANTHROPIC
        if (HostGuard.isArk(baseUrl) || m.startsWith("doubao"))
            return Kind.THINKING_TYPE
        if (listOf("glm-4.5", "glm-4.6", "glm-4.7", "glm-5").any { it in m })
            return Kind.THINKING_TYPE
        if ("qwen3" in m || "qwq" in m) return Kind.ENABLE_BUDGET
        if ("gpt-5" in m ||
            cachedRegexModelPresets1.containsMatchIn(m)) return Kind.EFFORT
        return Kind.UNKNOWN
    }

    /** 给请求体加原生思考参数；返回要拼进系统提示的差异句（不支持时才有）。 */
    fun apply(body: JSONObject, baseUrl: String, model: String,
              level: String, learnedOff: Boolean): String {
        val lv = ThinkingLevel.normalize(level)
        if (lv == ThinkingLevel.AUTO) return ""
        if (!learnedOff) {
            when (kind(baseUrl, model)) {
                Kind.EFFORT, Kind.GEMINI -> {
                    // Gemini 原生通道会把 reasoning_effort 转成
                    // thinkingLevel/thinkingBudget；兼容入口也认这个参数
                    body.put("reasoning_effort", when (lv) {
                        ThinkingLevel.FAST -> "low"
                        ThinkingLevel.DEEP -> "high"
                        else -> "medium"
                    }); return ""
                }
                Kind.ANTHROPIC -> {
                    // 原生通道把 reasoning_effort 转 thinking budget；
                    // 快速档官方地址直接关思考，中转只认 effort 就给 low
                    when (lv) {
                        ThinkingLevel.FAST ->
                            if (HostGuard.isAnthropic(baseUrl))
                                body.put("thinking", JSONObject()
                                    .put("type", "disabled"))
                            else body.put("reasoning_effort", "low")
                        ThinkingLevel.DEEP ->
                            body.put("reasoning_effort", "high")
                        else -> body.put("reasoning_effort", "medium")
                    }
                    return ""
                }
                Kind.THINKING_TYPE -> {
                    body.put("thinking", JSONObject().put("type",
                        if (lv == ThinkingLevel.FAST) "disabled" else "enabled"))
                    // 标准/深入再叠提示差异，两档真有区别
                    return if (lv == ThinkingLevel.DEEP)
                        "回答前先拆解问题、核对关键事实和边界，再给完整结论；不确定就明说。"
                    else ""
                }
                Kind.ENABLE_BUDGET -> {
                    if (lv == ThinkingLevel.FAST) body.put("enable_thinking", false)
                    else {
                        body.put("enable_thinking", true)
                        body.put("thinking_budget",
                            if (lv == ThinkingLevel.DEEP) 16384 else 4096)
                    }
                    return ""
                }
                else -> Unit
            }
        }
        return when (lv) {
            ThinkingLevel.FAST -> "回答尽量简洁直接，先给结论，不展开无关细节。"
            ThinkingLevel.DEEP -> "回答前先拆解问题、核对关键事实和边界，再给完整结论；不确定就明说。"
            else -> ""
        }
    }

    /** 接口报错是不是在明确说思考参数不支持：是就自动停传重试一次，不盲重试。 */
    fun looksLikeThinkingUnsupported(code: Int, detail: String?): Boolean {
        if (code !in listOf(400, 404, 422)) return false
        val d = (detail ?: "").lowercase()
        if (d.isEmpty()) return false
        val keys = listOf("thinking", "reasoning_effort", "enable_thinking", "thinking_budget", "thinkinglevel", "thinkingconfig", "budget_tokens")
        if (keys.none { it in d }) return false
        return listOf("not supported", "unsupported", "unknown", "unrecognized",
            "unexpected", "invalid", "not allowed", "不支持").any { it in d }
    }
}
