package com.xlm.aperiolite.data

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexModelRoles1 by lazy { Regex("[^a-z0-9.]+") }
private val cachedRegexModelRoles2 by lazy { Regex("glm-[5-9]") }
private val cachedRegexModelRoles3 by lazy { Regex("gpt-[5-9]") }

/**
 * 功能模型绑定：翻译/看图/总结/选工具这类「活」指定用哪份模型配置，
 * 不用每次手动切当前模型。借鉴 LiteLLM/OpenRouter 的逻辑别名做法
 * （应用只认角色名，角色再映射到具体配置），但按 AP2 单人使用收窄：
 * - 确定性顺序，不做权重/负载均衡：绑定了就用绑定的，没绑定按
 *   本文件写死的自动规则选，选谁一眼能说清，不随机花额度；
 * - 能力过滤（对应 OpenRouter require_parameters 的思路）：实测
 *   判 ✕ 的能力不选，纯聊天模型不绑选工具、选工具专用模型不绑
 *   翻译/总结/看图，生成/嵌入类不冒充聊天；
 * - 绑定失效明说不静默：绑定的配置被删/没密钥/地址不是 https/
 *   能力不合时，Resolution.note 写清原因并退回自动选；自动选
 *   也没有时 candidate=null + note 说明缺什么，绝不假装已绑定。
 *
 * 本文件是纯逻辑（不碰 Android/网络/密钥解密）：Store 把配置
 * 转成 [RoleCandidate]（hasKey 只看加密串在不在）喂进来，
 * 界面和各条真链路（选工具路由/一次性总结翻译）共用同一判定，
 * 不各写一套。绑定本身只存 profileId，密钥仍只在配置里加密存。
 */
enum class ModelRole(val key: String, val label: String) {
    TRANSLATE("translate", "翻译"),
    VISION("vision", "看图"),
    SUMMARY("summary", "总结"),
    TOOL_PICK("tool_pick", "选工具");

    companion object {
        fun fromKey(key: String): ModelRole? =
            values().firstOrNull { it.key == key.trim().lowercase() }
    }
}

/** 一份配置在角色判定眼里的样子：能力状态是 ModelCapabilities 的
 *  yes/no/partial/unknown 原值，hasKey 只表示填了密钥（不解密）。 */
data class RoleCandidate(
    val id: String, val name: String, val baseUrl: String,
    val model: String, val hasKey: Boolean,
    val chatState: String = ModelCapabilities.UNKNOWN,
    val toolsState: String = ModelCapabilities.UNKNOWN,
    val visionState: String = ModelCapabilities.UNKNOWN
) {
    val label: String get() = model.ifBlank { name }
    val isToolOnly: Boolean get() =
        ModelToolSupport.isToolOnlyModel(baseUrl, model)

    /** 生成/嵌入/语音类模型：不能当聊天嘴巴，也不能选工具。 */
    val isNonChatModel: Boolean get() {
        val m = model.trim().lowercase()
        if (m.isEmpty()) return false
        if (MediaGenSupport.isImageModel(m) ||
            MediaGenSupport.isVideoModel(m)) return true
        return listOf("embedding", "rerank", "whisper", "tts",
            "text-embedding").any { it in m }
    }

    /** 能当聊天嘴巴：不是选工具专用/生成嵌入类，实测没判聊天✕。 */
    val isChatCandidate: Boolean get() =
        !isToolOnly && !isNonChatModel &&
            chatState != ModelCapabilities.NO

    /** 工具判定：实测优先，其次模型名（与主聊天同一口径）。 */
    val toolVerdict: ModelToolSupport.Verdict get() = when (toolsState) {
        ModelCapabilities.YES -> ModelToolSupport.Verdict.SUPPORTED
        ModelCapabilities.NO -> ModelToolSupport.Verdict.UNSUPPORTED
        else -> ModelToolSupport.verdict(model, null)
    }
}

object ModelRoles {

    enum class Source { BOUND, AUTO, NONE }

    /**
     * 一次角色解析结果。[candidate] 为空表示这活现在没模型能干，
     * [note] 明说为什么；[modelOverride] 非空时实际请求用这个
     * 模型名而不是配置里填的（自动翻译借智谱密钥走免费
     * glm-4-flash，与圈选翻译旧行为一致，不悄悄花贵模型额度）。
     */
    data class Resolution(
        val role: ModelRole,
        val candidate: RoleCandidate?,
        val source: Source,
        val note: String = "",
        val modelOverride: String = ""
    ) {
        val effectiveModel: String
            get() = modelOverride.ifBlank { candidate?.model.orEmpty() }

        /** 给界面/过程记录看的一行话：谁干这活、为什么是它。 */
        fun statusText(): String {
            val c = candidate
            val head = role.label + "模型："
            return when {
                c == null -> head + "未配好" +
                    if (note.isEmpty()) "" else "（$note）"
                source == Source.BOUND ->
                    head + c.label + "（已绑定）" +
                        if (note.isEmpty()) "" else "；$note"
                else -> head + effectiveModel + "（自动选）" +
                    if (note.isEmpty()) "" else "；$note"
            }
        }
    }

    // ---- 绑定存取编码：role=profileId;role=profileId ----
    // profileId 是本机生成的 p<毫秒>[_序号]，只认安全字符集；
    // 坏条目逐条丢，不让一串坏数据把全部绑定陪葬。

    private val ID_RE = Regex("[A-Za-z0-9_-]{1,80}")

    fun encode(bindings: Map<ModelRole, String>): String =
        ModelRole.values().mapNotNull { role ->
            val id = bindings[role]?.trim().orEmpty()
            if (ID_RE.matches(id)) role.key + "=" + id else null
        }.joinToString(";")

    fun decode(raw: String?): Map<ModelRole, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = linkedMapOf<ModelRole, String>()
        raw.split(';').forEach { part ->
            val kv = part.split('=', limit = 2)
            if (kv.size != 2) return@forEach
            val role = ModelRole.fromKey(kv[0]) ?: return@forEach
            val id = kv[1].trim()
            if (ID_RE.matches(id)) out[role] = id
        }
        return out
    }

    /**
     * 这份配置能不能绑这个角色；能返回空串，不能返回人话原因。
     * 绑定入口和解析失效判定共用，绑的时候拦下的和后来失效的
     * 说法一致。只看形状/能力/有没有密钥，不发请求、不解密。
     */
    fun ineligibleReason(role: ModelRole, c: RoleCandidate): String {
        if (c.model.isBlank()) return "这份配置还没填模型名"
        if (!HostGuard.isHttpsUrl(c.baseUrl))
            return "这份配置的接口地址不是 https，带密钥不能发"
        if (!c.hasKey) return "这份配置还没填密钥"
        return when (role) {
            ModelRole.TOOL_PICK -> when {
                c.isNonChatModel ->
                    "生成/嵌入类模型不能选工具"
                c.toolVerdict ==
                    ModelToolSupport.Verdict.UNSUPPORTED ->
                    "这个模型不支持工具调用（纯聊天），不能选工具；" +
                        "选 ScaleDown toolcall 或支持工具的模型"
                else -> ""
            }
            ModelRole.VISION -> when {
                c.isToolOnly -> "选工具专用模型看不了图"
                c.isNonChatModel -> "生成/嵌入类模型看不了图"
                c.visionState == ModelCapabilities.NO ->
                    "这个模型实测看图✕，不能绑看图"
                c.chatState == ModelCapabilities.NO ->
                    "这个模型实测聊天✕，不能绑看图"
                else -> ""
            }
            ModelRole.TRANSLATE, ModelRole.SUMMARY -> when {
                c.isToolOnly ->
                    "选工具专用模型只回工具选择，不能" + role.label
                c.isNonChatModel ->
                    "生成/嵌入类模型不能" + role.label
                c.chatState == ModelCapabilities.NO ->
                    "这个模型实测聊天✕，不能" + role.label
                else -> ""
            }
        }
    }

    /**
     * 用户明确指定（绑定/面板单独选）时的不合格判定：
     * 实测判✕只是某次探测的结果，模型名/中转变了就可能
     * 过时，用户明确指定就照用、真不行接口会明说失败；
     * 只有结构上干不了（没密钥/非 https/选工具专用/
     * 生成嵌入类/纯聊天选工具）才拦。自动选仍用
     * [ineligibleReason] 严格过滤，不自动征用判✕的。
     */
    fun explicitIneligibleReason(role: ModelRole,
                                 c: RoleCandidate): String =
        ineligibleReason(role, c.copy(
            chatState = ModelCapabilities.UNKNOWN,
            toolsState = ModelCapabilities.UNKNOWN,
            visionState = ModelCapabilities.UNKNOWN))

    /**
     * 解析一个角色现在该用哪份配置。
     * 顺序写死：绑定可用就用绑定 → 绑定失效明说原因并自动选 →
     * 没绑定直接自动选。自动规则按角色（见 [autoPick]），
     * 都是免费/当前优先，不新花没交代过的额度。
     */
    fun resolve(
        role: ModelRole,
        candidates: List<RoleCandidate>,
        currentId: String,
        boundId: String?
    ): Resolution {
        val bound = boundId?.trim().orEmpty()
        if (bound.isNotEmpty()) {
            val hit = candidates.firstOrNull { it.id == bound }
            if (hit == null) {
                return autoOrNone(role, candidates, currentId,
                    "绑定的配置已不存在（可能被删了），已退回自动选")
            }
            val why = explicitIneligibleReason(role, hit)
            if (why.isEmpty()) {
                // 绑定照用；实测曾判✕的在 note 里明说，
                // 不静默、也不拿旧探测结果否掉用户指定
                val probeWhy = ineligibleReason(role, hit)
                return Resolution(role, hit, Source.BOUND,
                    if (probeWhy.isEmpty()) ""
                    else "实测曾判不合（" + probeWhy +
                        "），按你的绑定照用")
            }
            return autoOrNone(role, candidates, currentId,
                "绑定的「" + hit.label + "」现在不能用：" + why +
                    "，已退回自动选")
        }
        return autoOrNone(role, candidates, currentId, "")
    }

    private fun autoOrNone(
        role: ModelRole, candidates: List<RoleCandidate>,
        currentId: String, boundNote: String
    ): Resolution {
        val auto = autoPick(role, candidates, currentId)
        if (auto != null) {
            val (cand, override) = auto
            return Resolution(role, cand, Source.AUTO,
                boundNote, override)
        }
        val missing = when (role) {
            ModelRole.TRANSLATE ->
                "还没配智谱密钥（自动翻译只走智谱免费 glm-4-flash），" +
                    "或在模型配置里给翻译绑定一份聊天模型"
            ModelRole.TOOL_PICK ->
                "没有选工具模型：配一份 ScaleDown toolcall 自动配对，" +
                    "或给选工具绑定一份支持工具的模型"
            ModelRole.VISION ->
                "没有能看图的模型配置（当前配置实测看图✕或" +
                    "不能聊天），给看图绑定一份多模态模型"
            ModelRole.SUMMARY ->
                "没有能聊天的模型配置，先在模型配置里配好一份"
        }
        return Resolution(role, null, Source.NONE,
            listOf(boundNote, missing)
                .filter { it.isNotEmpty() }.joinToString("；"))
    }

    /**
     * 未绑定时的自动选（返回配置 + 可选模型名覆盖）。
     * - 翻译：只自动用智谱免费 glm-4-flash（借已配智谱密钥，
     *   与圈选翻译旧行为一致）；没智谱不自动拿当前贵模型翻，
     *   明说缺什么——想用 Claude/Gemini 翻就明确绑定。
     * - 选工具：只自动用选工具专用模型（ScaleDown toolcall，
     *   现有自动配对）；不自动征用普通聊天模型逐句选工具
     *   花额度，想用就明确绑定。
     * - 总结：当前慢且已有明显更快配置时借快模型（不切换
     *   当前配置），当前已快则尊重当前；当前不能聊天
     *   （如正选中 toolcall）借第一份能聊天的。
     * - 看图：实测看图✓优先，其次当前（没判✕且像多模态），
     *   再其次像多模态的第一份；都不像就不猜，返回空明说。
     */
    fun autoPick(
        role: ModelRole, candidates: List<RoleCandidate>,
        currentId: String
    ): Pair<RoleCandidate, String>? {
        val usable = candidates.filter {
            ineligibleReason(role, it).isEmpty()
        }
        if (usable.isEmpty()) return null
        return when (role) {
            ModelRole.TRANSLATE -> usable
                .firstOrNull { HostGuard.isZhipu(it.baseUrl) }
                ?.let { it to "glm-4-flash" }
            ModelRole.TOOL_PICK -> usable
                .firstOrNull { it.id == currentId && it.isToolOnly }
                ?.let { it to "" }
                ?: usable.firstOrNull { it.isToolOnly }
                    ?.let { it to "" }
            ModelRole.SUMMARY ->
                (pickFastChat(candidates, currentId)
                    ?.let { f -> usable.firstOrNull { it.id == f.id } }
                    ?: usable.firstOrNull { it.id == currentId }
                    ?: usable.firstOrNull())?.let { it to "" }
            ModelRole.VISION -> {
                val proven = usable.filter {
                    it.visionState == ModelCapabilities.YES
                }
                val likely = usable.filter { looksVision(it) }
                (proven.firstOrNull { it.id == currentId }
                    ?: proven.firstOrNull()
                    ?: likely.firstOrNull { it.id == currentId }
                    ?: likely.firstOrNull()
                    // 名字认不出的新多模态/中转别名：当前
                    // 配置没被实测判✕就先让它真试一次，
                    // 不凭名字清单断定看不了图；真不支持
                    // 接口会明说失败，不假装已看图
                    ?: usable.firstOrNull {
                        it.id == currentId })?.let { it to "" }
            }
        }
    }

    /**
     * 聊天速度分（只按模型名形状，不发请求）：flash/turbo/
     * mini/lite/haiku 是快档，pro/max/opus/reasoner/大代次
     * 旗舰（如 glm-5.4，2026-12-21 真机首字 15.7 秒）是慢档。
     * 日常聊天自动选快只在明显更快时换，不抢用户已选的快模型。
     */
    fun speedScore(model: String): Int {
        val m = model.trim().lowercase()
        if (m.isEmpty()) return 0
        var score = 50
        val tokens = m.split(cachedRegexModelRoles1).toSet()
        if (listOf("flash", "turbo", "mini", "lite", "fast",
                "haiku", "air", "small").any { it in tokens ||
                m.contains("-" + it) }) score += 35
        if ("glm-4.7-flash" in m || "glm-4-flash" in m) score += 10
        if ("doubao-seed" in m && "turbo" in m) score += 10
        if (listOf("pro", "max", "opus", "reasoner", "thinking",
                "ultra", "large").any { it in tokens ||
                m.contains("-" + it) }) score -= 25
        if (cachedRegexModelRoles2.containsMatchIn(m) &&
            !listOf("flash", "turbo", "mini", "lite", "air", "fast")
                .any { it in tokens || m.contains("-" + it) }) score -= 20
        if (cachedRegexModelRoles3.containsMatchIn(m) &&
            "mini" !in m && "nano" !in m) score -= 10
        if ("claude" in m && "haiku" !in m) score -= 10
        return score.coerceIn(0, 100)
    }

    /**
     * 日常聊天自动选快：当前已是快档就尊重用户不换；当前慢
     * 且已有配置明显更快（差 >=25 且本身 >=70）才借它说话，
     * 不切换当前配置。纯聊天模型不抢支持工具的当前模型，
     * 免得快了却办不了事；生成/嵌入/toolcall 不选。
     */
    fun pickFastChat(candidates: List<RoleCandidate>,
                     currentId: String): RoleCandidate? {
        // 尊重用户所选模型：禁止按模型名猜速度、在后台偷偷降级成 glm-4-flash 等弱模型。
        return null
        val usable = candidates.filter {
            it.isChatCandidate && it.model.isNotBlank() &&
                it.hasKey && HostGuard.isHttpsUrl(it.baseUrl) &&
                !listOf("glm-4v", "vision", "-vl", "vl-")
                    .any { v -> v in it.model.lowercase() }
        }
        val current = usable.firstOrNull { it.id == currentId }
            ?: return null
        val curScore = speedScore(current.model)
        if (curScore >= 70) return null
        val best = usable.filter { it.id != currentId }
            .filter {
                current.toolVerdict ==
                    ModelToolSupport.Verdict.UNSUPPORTED ||
                    it.toolVerdict !=
                        ModelToolSupport.Verdict.UNSUPPORTED
            }
            .maxByOrNull { speedScore(it.model) } ?: return null
        return if (speedScore(best.model) >= 70 &&
            speedScore(best.model) - curScore >= 25) best else null
    }

    /** 模型名像不像多模态（预计口径，与能力徽章的看图预计同源思路）。 */
    fun looksVision(c: RoleCandidate): Boolean {
        if (c.visionState == ModelCapabilities.YES) return true
        if (c.visionState == ModelCapabilities.NO) return false
        val m = c.model.trim().lowercase()
        // 名字形状扩围（2026-12-23 真机：配了多模态也认
        // 不出、报没有能看图的配置）：glm 各代 v 版
        // （glm-4v/4.5v/4.6v…）、qwen 各代 vl、国产 vl/
        // vision 家族都认；实测判✕上面已先拦，不误选
        if (Regex("glm-\\d+(\\.\\d+)?v").containsMatchIn(m))
            return true
        if (Regex("qwen[\\d.]*-?vl").containsMatchIn(m))
            return true
        return listOf("vision", "-vl", "vl-", "vl_", "_vl",
            "gpt-4o", "gpt-5", "claude", "gemini",
            "doubao-seed", "llama-4", "pixtral", "minicpm-v",
            "minicpm-o", "internvl", "deepseek-vl", "mimo-vl",
            "step-1v", "step-1o", "yi-vision", "ernie-vl",
            "hunyuan-vision", "spark-vision", "kimi-vl",
            "moonshot-v1-8k-vision", "multimodal", "omni")
            .any { it in m }
    }
}
