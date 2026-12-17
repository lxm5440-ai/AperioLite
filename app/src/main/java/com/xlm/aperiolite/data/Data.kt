package com.xlm.aperiolite.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 一条消息。at 是这条回复完成时刻（毫秒，0=旧记录没记，不编时间）；
 * trace 是这条回复的详细过程（每行「时刻毫秒\t这一步干了什么」，
 * 界面默认收起、点开才全展开），随消息存盘/备份，重启还在。
 * trace 只给用户看，绝不喂回模型（historyForModel 会剥掉）。
 */
data class Msg(val role: String, val text: String,
    val at: Long = 0L, val trace: String = "")

/** 过程记录封顶：步数和字数都有限，免得长任务把历史撑爆。 */
const val MAX_TRACE_CHARS = 6_000

/** 解析过程记录成（时刻, 这一步）列表；坏行跳过，不整段陪葬。 */
fun msgTraceSteps(trace: String): List<Pair<Long, String>> =
    trace.lineSequence().mapNotNull { line ->
        val tab = line.indexOf('\t')
        if (tab <= 0) null else {
            val at = line.substring(0, tab).toLongOrNull()
            val what = line.substring(tab + 1).trim()
            if (at == null || at <= 0L || what.isEmpty()) null
            else at to what.take(300)
        }
    }.take(80).toList()

/** 过程总耗时毫秒（首步到末步）；不足两步返回 0。 */
fun msgTraceDurationMs(trace: String): Long {
    val steps = msgTraceSteps(trace)
    if (steps.size < 2) return 0L
    return (steps.last().first - steps.first().first).coerceAtLeast(0L)
}

/** 接口地址归一：基础地址或完整 /chat/completions 都只拼一次。 */
fun normalizeModelBaseUrl(raw: String): String {
    var clean = raw.trim().trimEnd('/')
    while (clean.endsWith("/chat/completions")) {
        clean = clean.removeSuffix("/chat/completions").trimEnd('/')
    }
    return clean
}

fun chatCompletionsUrl(raw: String): String =
    normalizeModelBaseUrl(raw) + "/chat/completions"

/** 侧边栏自定义快捷模块：应用小窗 / 脚本工具 / 一句命令，用户自己加删排序。 */
data class SidebarShortcut(
    val id: String, val title: String, val kind: String,
    val target: String, val arg: String = ""
)

/** 应用接入（AP1 式）：用户自选接入哪些应用，未接入 Aperio 不操作。
 * level: open 只打开 / window 可小窗 / operate 可按授权操作（滑动点击返回）。 */
data class ConnectedApp(val pkg: String, val label: String, val level: String)

/** 设备令牌有效期：配对/重连起 90 天，到期必须重新配对换新令牌。 */
const val DEVICE_TOKEN_TTL_MS = 90L * 24 * 60 * 60 * 1000

/** 主机端令牌哈希算法标识：旧版裸 sha256(令牌)，新版带域分隔。 */
object DeviceTokenHash {
    const val ALGO_LEGACY = "sha256"
    const val ALGO_DOMAIN_V2 = "sha256-domain-v2"
}

/** 设备互连：我连过的对方设备（令牌只存本机，配对时对方发的一次性换长期令牌）。
 *  expiresAt 是对方给的令牌到期时刻（0=旧配对没给，按未知处理，
 *  主机端到期会拒绝并明说重新配对）。toString 脱敏：日志/报错
 *  里打印 PeerDevice 不许带出令牌原文。 */
data class PeerDevice(
    val id: String, val name: String, val address: String,
    val token: String, val lastSeen: Long = 0,
    val expiresAt: Long = 0
) {
    override fun toString(): String =
        "PeerDevice(id=" + id + ", name=" + name + ", address=" +
            address + ", token=[已隐藏], lastSeen=" + lastSeen +
            ", expiresAt=" + expiresAt + ")"
}

/** 设备互连：连过我的设备（只存令牌哈希，权限按设备开关，可撤销）。
 *  tokenHashAlgo 标明哈希算法（旧数据没这字段按 sha256 兼容，
 *  验证成功后自动升级成带域分隔的新哈希）；expiresAt 到期时刻
 *  （0=旧数据没记，按 pairedAt+90 天算，pairedAt 也没有的
 *  首次验证成功时补记 now+90 天）。toString 不带哈希原文。 */
data class HostDevice(
    val id: String, val name: String, val tokenHash: String,
    val files: Boolean = true, val control: Boolean = true,
    val sync: Boolean = true, val pairedAt: Long = 0,
    val lastSeen: Long = 0,
    val tokenHashAlgo: String = DeviceTokenHash.ALGO_LEGACY,
    val expiresAt: Long = 0
) {
    /** 实际到期时刻：记了 expiresAt 用它，没记按配对时刻+90 天，
     *  都没有返回 0（未知，首次验证成功时补记）。 */
    fun effectiveExpiresAt(): Long = when {
        expiresAt > 0 -> expiresAt
        pairedAt > 0 -> pairedAt + DEVICE_TOKEN_TTL_MS
        else -> 0L
    }

    override fun toString(): String =
        "HostDevice(id=" + id + ", name=" + name +
            ", tokenHash=[已隐藏], algo=" + tokenHashAlgo +
            ", files=" + files + ", control=" + control +
            ", sync=" + sync + ", pairedAt=" + pairedAt +
            ", lastSeen=" + lastSeen + ", expiresAt=" + expiresAt + ")"
}

/**
 * 工作页：聊天长按转工作时带上下文新建，只住在工作区里，不是分组。
 * 创建时间以 epoch 毫秒 [createdAtMs] 为准（可排序/算时长）；
 * [createdAt] 是兼容旧版的显示字符串（「M月d日 HH:mm」），
 * 旧数据只有字符串时解析补出毫秒，新数据两份都存、降级旧版也能读。
 * 界面新建请用 [create]，显示请用 [createdAtText]。
 */
data class WorkPage(
    val id: Long,
    val title: String,
    val createdAt: String,
    val context: List<Msg>,
    val createdAtMs: Long = parseWorkCreatedAtMs(createdAt)
) {
    /** 显示用创建时间：优先按毫秒格式化，毫秒缺失退回旧字符串。 */
    fun createdAtText(): String =
        if (createdAtMs > 0L) formatWorkCreatedAt(createdAtMs)
        else createdAt

    companion object {
        /** 新建工作页：毫秒与显示字符串同源，不再各写一份对不上。 */
        fun create(id: Long, title: String, context: List<Msg>,
                   nowMs: Long = System.currentTimeMillis()): WorkPage =
            WorkPage(id, title, formatWorkCreatedAt(nowMs), context, nowMs)
    }
}

fun formatWorkCreatedAt(ms: Long): String =
    SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date(ms))

/**
 * 旧创建时间字符串 → epoch 毫秒。兼容：纯数字 epoch（秒/毫秒）、
 * 「yyyy-MM-dd HH:mm」「yyyy/M/d HH:mm」、「M月d日 HH:mm」
 * （无年份按今年，解析出未来超过一天说明是去年的，退一年）。
 * 解析不了返回 0，不编时间。
 */
fun parseWorkCreatedAtMs(raw: String,
                         nowMs: Long = System.currentTimeMillis()): Long {
    val s = raw.trim()
    if (s.isEmpty()) return 0L
    if (s.all { it.isDigit() }) {
        val v = s.toLongOrNull() ?: return 0L
        return when {
            v >= 100_000_000_000L -> v
            v >= 100_000_000L -> v * 1000L
            else -> 0L
        }
    }
    for (pattern in listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm",
        "yyyy/M/d HH:mm", "yyyy年M月d日 HH:mm")) {
        val d = runCatching {
            SimpleDateFormat(pattern, Locale.CHINA)
                .apply { isLenient = false }.parse(s)
        }.getOrNull()
        if (d != null) return d.time
    }
    val m = Regex("(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2}):(\\d{2})")
        .find(s) ?: return 0L
    val cal = Calendar.getInstance()
    cal.set(Calendar.MONTH, m.groupValues[1].toInt() - 1)
    cal.set(Calendar.DAY_OF_MONTH, m.groupValues[2].toInt())
    cal.set(Calendar.HOUR_OF_DAY, m.groupValues[3].toInt())
    cal.set(Calendar.MINUTE, m.groupValues[4].toInt())
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    if (cal.timeInMillis > nowMs + 24L * 3600 * 1000)
        cal.add(Calendar.YEAR, -1)
    return cal.timeInMillis
}

/** 存盘 JSON 一页 → (显示字符串, epoch毫秒)：新旧格式都认。 */
internal fun workCreatedPair(createdRaw: Any?,
                             createdMsRaw: Long): Pair<String, Long> {
    val str = (createdRaw as? String)?.take(50).orEmpty()
    val ms = when {
        createdMsRaw > 0L -> createdMsRaw
        str.isNotEmpty() -> parseWorkCreatedAtMs(str)
        else -> 0L
    }
    val display = when {
        str.isNotEmpty() && !str.all { it.isDigit() } -> str
        ms > 0L -> formatWorkCreatedAt(ms)
        else -> ""
    }
    return display to ms
}

/**
 * 对话页：一页一段对话，侧边栏一页一条（标题/首句/时间）。
 * title 空或 renamed=false 时标题按首句自动生成；用户重命名后
 * renamed=true，之后再聊也不覆盖。updatedAt 是最近一次保存时间。
 * 当前页的消息同时镜像在旧的 history 里，旧代码路径不用改。
 */
data class ChatPage(
    val id: Long,
    val title: String,
    val updatedAt: Long,
    val msgs: List<Msg>,
    val renamed: Boolean = false
) {
    /** 首句：第一条我说的，没有就第一条有内容的。 */
    fun firstLine(): String =
        (msgs.firstOrNull { it.role == "user" && it.text.isNotBlank() }
            ?: msgs.firstOrNull { it.text.isNotBlank() })
            ?.text?.replace(Regex("\\s+"), " ")?.trim()
            ?.substringBefore("[附照片")?.trim().orEmpty()

    fun displayTitle(): String =
        title.trim().ifEmpty { firstLine().take(18) }.ifEmpty { "新对话" }
}

/** 一个模型接口配置（像 AP1 多配置）：密钥不在这里，只在 Store 内部加密串里。 */
data class ModelProfile(
    val id: String, val name: String, val baseUrl: String,
    val model: String, val voiceModel: String, val thinking: String,
    val testState: String = "", val testAt: Long = 0L, val testMsg: String = "",
    val caps: ModelCapabilities = ModelCapabilities()
)

/**
 * 一份模型配置实测出的能力范围（AP1 式检测，点「测试」真发小请求测）。
 * 每项 yes 支持 / no 不支持 / partial 部分 / unknown 未证实；
 * checkedAt=0 表示还没检测过。结果真影响聊天：工具 no 就不带工具、
 * 思考 no 就不传原生参数、看图 no 附照片时提前明说。
 */
data class ModelCapabilities(
    val chat: String = UNKNOWN, val tools: String = UNKNOWN,
    val vision: String = UNKNOWN, val thinking: String = UNKNOWN,
    val stream: String = UNKNOWN, val contextTokens: Long = 0L,
    val checkedAt: Long = 0L, val note: String = "",
    // 生图/生视频：检测时不真生成（防扣费），按模型族/供应商判定为 △，
    // 第一次真生成成功回写 ✓、被接口明确拒绝回写 ✕
    val imageGen: String = UNKNOWN, val videoGen: String = UNKNOWN
) {
    val checked: Boolean get() = checkedAt > 0L

    fun badges(): List<Pair<String, String>> = listOf(
        "聊天" to chat, "工具" to tools, "看图" to vision,
        "思考" to thinking, "流式" to stream,
        "生图" to imageGen, "生视频" to videoGen)

    fun summary(): String {
        if (!checked) return "能力未检测"
        val base = badges().joinToString(" · ") { (label, state) ->
            label + mark(state)
        }
        return base + " · 上下文" +
            if (contextTokens > 0) contextText(contextTokens) else "?"
    }

    fun encode(): String = JSONObject()
        .put("chat", chat).put("tools", tools).put("vision", vision)
        .put("thinking", thinking).put("stream", stream)
        .put("ctx", contextTokens).put("at", checkedAt)
        .put("note", note.take(220))
        .put("img", imageGen).put("vid", videoGen).toString()

    companion object {
        const val YES = "yes"; const val NO = "no"
        const val PARTIAL = "partial"; const val UNKNOWN = "unknown"

        fun mark(state: String): String = when (state) {
            YES -> "✓"; NO -> "✕"; PARTIAL -> "△"; else -> "?"
        }

        fun contextText(tokens: Long): String = when {
            tokens >= 1_000_000 -> {
                val v = tokens / 100_000.0
                (if (v % 10.0 == 0.0) (v / 10).toInt().toString()
                 else (v / 10).toString()) + "M"
            }
            tokens >= 1000 -> (tokens / 1000).toString() + "K"
            else -> tokens.toString()
        }

        /**
         * 从 /models 单个模型元数据读上下文长度：各家字段名不一
         * （AMD/OpenRouter context_length、vLLM max_model_len、
         * Gemini inputTokenLimit、有的套在 top_provider/limits 里，
         * 还有的给字符串数字），全认；没有就 0，不编。
         */
        fun contextFromJson(o: JSONObject?): Long {
            if (o == null) return 0L
            val keys = listOf("context_length", "max_model_len",
                "context_window", "max_context_length", "contextLength",
                "max_context", "context_tokens", "max_input_tokens",
                "input_token_limit", "inputTokenLimit", "token_limit",
                "context")
            fun read(obj: JSONObject): Long {
                for (key in keys) {
                    val v = obj.opt(key) ?: continue
                    val n = when (v) {
                        is Number -> v.toLong()
                        is String -> v.trim().toLongOrNull() ?: 0L
                        else -> 0L
                    }
                    // 太小的不像上下文（多半是 max_tokens 输出上限），跳过
                    if (n >= 4096L) return n.coerceAtMost(100_000_000L)
                }
                return 0L
            }
            val direct = read(o)
            if (direct > 0) return direct
            for (nest in listOf("top_provider", "limits", "architecture",
                    "capabilities", "metadata")) {
                val sub = o.optJSONObject(nest) ?: continue
                val n = read(sub)
                if (n > 0) return n
            }
            return 0L
        }

        private fun clean(v: String?): String =
            if (v in setOf(YES, NO, PARTIAL, UNKNOWN)) v!! else UNKNOWN

        fun decode(raw: String?): ModelCapabilities {
            if (raw.isNullOrBlank()) return ModelCapabilities()
            return try {
                val o = JSONObject(raw)
                ModelCapabilities(
                    chat = clean(o.optString("chat")),
                    tools = clean(o.optString("tools")),
                    vision = clean(o.optString("vision")),
                    thinking = clean(o.optString("thinking")),
                    stream = clean(o.optString("stream")),
                    contextTokens = o.optLong("ctx", 0L)
                        .coerceIn(0L, 100_000_000L),
                    checkedAt = o.optLong("at", 0L).coerceAtLeast(0L),
                    note = o.optString("note").take(220),
                    imageGen = clean(o.optString("img")),
                    videoGen = clean(o.optString("vid")))
            } catch (_: Exception) { ModelCapabilities() }
        }
    }
}

/** 供应商预设（AP1 式图标网格）：只填地址和模型建议，绝不填密钥。
 * group: common 常用 / relay 中转；icon 是网格里的简字标记。 */
data class ModelPreset(val name: String, val baseUrl: String, val model: String,
    val keyUrl: String = "", val group: String = "common", val icon: String = "")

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
            "gemini-3.8-flash",
            "https://aistudio.google.com/apikey", icon = "G"),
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
    enum class Kind { EFFORT, THINKING_TYPE, ENABLE_BUDGET, GEMINI, NONE, UNKNOWN }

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
        if (HostGuard.isArk(baseUrl) || m.startsWith("doubao"))
            return Kind.THINKING_TYPE
        if (listOf("glm-4.5", "glm-4.6", "glm-4.7", "glm-5").any { it in m })
            return Kind.THINKING_TYPE
        if ("qwen3" in m || "qwq" in m) return Kind.ENABLE_BUDGET
        if ("gpt-5" in m ||
            Regex("(^|[-_/])(o1|o3|o4)([-_]|$)").containsMatchIn(m)) return Kind.EFFORT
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
        val keys = listOf("thinking", "reasoning_effort", "enable_thinking", "thinking_budget", "thinkinglevel", "thinkingconfig")
        if (keys.none { it in d }) return false
        return listOf("not supported", "unsupported", "unknown", "unrecognized",
            "unexpected", "invalid", "not allowed", "不支持").any { it in d }
    }
}

/** 恢复时解析出的一类账号（密钥仍是加密串）。 */
private data class ParsedAccount(val id: String, val server: String, val secretEnc: String)

private val VALID_ROLES = setOf("user", "assistant", "system")
private const val MAX_HISTORY_MSGS = 1000
private const val MAX_MSG_CHARS = 20_000
private const val MAX_HISTORY_CHARS = 900_000
private const val MAX_WORK_PAGES = 20
private const val MAX_CHAT_PAGES = 50
// 全部对话页总字数预算：以前 50 页 × 单页 90 万字理论 4500 万字
// 全塞一个 SP 字符串，每次存盘整串序列化、启动整串解析
private const val MAX_CHAT_TOTAL_CHARS = 6_000_000
// 单页封顶：当前页 history 仍按旧上限存，切走再切回只保留最近这些条
private const val MAX_CHAT_PAGE_MSGS = 500
private const val MAX_WORK_CONTEXT = 60

/** 不切碎表情等双字字符地取头。 */
private fun safeTake(text: String, count: Int): String {
    if (count <= 0) return ""
    if (text.length <= count) return text
    var end = count
    if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
    return text.substring(0, end)
}

/** 不切碎表情等双字字符地取尾。 */
private fun safeTakeLast(text: String, count: Int): String {
    if (count <= 0) return ""
    if (text.length <= count) return text
    var start = text.length - count
    if (start < text.length && Character.isLowSurrogate(text[start])) start++
    return text.substring(start)
}

/** 超长文本截头尾并明说截过，总长不超过 maxChars（含截断说明）。 */
private fun capText(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    val marker = "\n…（中间太长已截断）…\n"
    if (maxChars <= marker.length) return safeTake(text, maxChars)
    val budget = maxChars - marker.length
    val head = budget / 2
    return safeTake(text, head) + marker + safeTakeLast(text, budget - head)
}

/** 清洗消息列表：角色合法、非空、单条封顶、条数和总字数封顶，保留最近的连续一段。 */
private fun cleanMsgs(list: List<Msg>): List<Msg> {
    val cleaned = list
        .filter { it.role in VALID_ROLES && it.text.isNotBlank() }
        .takeLast(MAX_HISTORY_MSGS)
        .map { it.copy(text = capText(it.text, MAX_MSG_CHARS),
                at = it.at.coerceAtLeast(0L),
                trace = it.trace.take(MAX_TRACE_CHARS)) }
    // 过程记录也占存盘体积，一并计入封顶，免得 500 条×6000 字撑爆存储
    var total = cleaned.sumOf { it.text.length + it.trace.length }
    var start = 0
    while (start < cleaned.size - 1 && total > MAX_HISTORY_CHARS) {
        total -= cleaned[start].text.length + cleaned[start].trace.length
        start++
    }
    return cleaned.drop(start)
}

private fun msgsToJson(list: List<Msg>): JSONArray {
    val a = JSONArray()
    list.forEach {
        val o = JSONObject().put("r", it.role).put("t", it.text)
        if (it.at > 0L) o.put("at", it.at)
        if (it.trace.isNotBlank()) o.put("tr", it.trace.take(MAX_TRACE_CHARS))
        a.put(o)
    }
    return a
}

/** 从存盘 JSON 还原一条消息（含回复时间/过程）；角色或正文坏了返回 null。 */
private fun msgFromJson(o: JSONObject): Msg? {
    val role = o.opt("r") as? String ?: return null
    val text = o.opt("t") as? String ?: return null
    if (role !in VALID_ROLES || text.isBlank()) return null
    return Msg(role, text,
        at = o.optLong("at", 0L).coerceAtLeast(0L),
        trace = (o.opt("tr") as? String)?.take(MAX_TRACE_CHARS) ?: "")
}

/** API 密钥用 Android Keystore（系统保险柜）AES-GCM 加密存放，从第一天就不明文。 */
object SecretStore {
    private const val ALIAS = "ap2_api_key"

    private fun keyStore(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun generateKey(): SecretKey {
        // minSdk 28 起 StrongBox（独立安全芯片）可用：新生成密钥
        // 先试 StrongBox，本机没有/生成失败自动落回普通
        // AndroidKeyStore（TEE），不因芯片缺失存不了密钥。
        // 已有密钥不迁移（换 alias 会让旧密文解不开）
        fun build(strongBox: Boolean): SecretKey {
            val gen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(
                    KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
            if (strongBox) spec.setIsStrongBoxBacked(true)
            gen.init(spec.build())
            return gen.generateKey()
        }
        return try {
            build(true)
        } catch (_: Exception) {
            // StrongBoxUnavailableException 等：落回普通保险柜；
            // 半成品 alias 先清掉再生成，免得撞已有条目
            runCatching { keyStore().deleteEntry(ALIAS) }
            build(false)
        }
    }

    // 同步：首次并发调用可能重复生成同 alias 钥匙互相覆盖，
    // 已存密文就永久解不开了
    @Synchronized
    private fun key(): SecretKey {
        val ks = keyStore()
        val existing = try {
            ks.getKey(ALIAS, null) as? SecretKey
        } catch (_: UnrecoverableKeyException) {
            // 保险柜钥匙已损坏：旧密文谁也解不开，删掉重建，否则以后永远存不了新密钥
            runCatching { ks.deleteEntry(ALIAS) }
            null
        }
        if (existing != null) return existing
        if (runCatching { ks.containsAlias(ALIAS) }.getOrDefault(false)) {
            runCatching { ks.deleteEntry(ALIAS) }
        }
        return generateKey()
    }

    private fun encryptOnce(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ct = Base64.encodeToString(
            cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP
        )
        return "$iv:$ct"
    }

    /** 返回 "iv:cipher" Base64；失败返回 null（调用方明说，不静默明文）。 */
    fun encrypt(plain: String): String? = try {
        encryptOnce(plain)
    } catch (_: KeyPermanentlyInvalidatedException) {
        // 钥匙被系统作废（如锁屏方式变更）：旧密文已解不开，换新钥匙重试一次，
        // 不然用户重填密钥也永远存不进去
        try {
            runCatching { keyStore().deleteEntry(ALIAS) }
            encryptOnce(plain)
        } catch (_: Exception) {
            null
        }
    } catch (_: UnrecoverableKeyException) {
        try {
            runCatching { keyStore().deleteEntry(ALIAS) }
            encryptOnce(plain)
        } catch (_: Exception) {
            null
        }
    } catch (_: Exception) {
        null
    }

    fun decrypt(stored: String): String? = try {
        val parts = stored.split(":", limit = 2)
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) null else {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            // GCM 的 IV 固定 12 字节、密文至少含 16 字节校验码，形状不对直接判坏
            if (iv.size != 12 || ct.size < 17) null else {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                String(cipher.doFinal(ct), Charsets.UTF_8)
            }
        }
    } catch (_: Exception) {
        // 解不开（含换机、钥匙作废）一律当没有，界面提示重填，不倒英文错误
        null
    }

    /** 只查加密串形状对不对（恢复校验用），不代表本机能解开，换机仍需重填。 */
    fun isValidFormat(stored: String): Boolean = try {
        val parts = stored.split(":", limit = 2)
        parts.size == 2 &&
            Base64.decode(parts[0], Base64.NO_WRAP).size == 12 &&
            Base64.decode(parts[1], Base64.NO_WRAP).size >= 17
    } catch (_: Exception) {
        false
    }
}

class Store(ctx: Context) {
    // 模型配置进程内缓存：Store 到处新建、配置读得频繁（切换/刷新/发消息都读），
    // 以前每次读都把 JSON 重新解析一遍、密钥重新走 Keystore 解密，切换明显顿。
    // 缓存只存内存；saveProfiles/备份导入时同步更新或失效，不落盘、不外传。
    companion object {
        /**
         * 本机数据格式版本：0 = 旧版（对话页整份塞 SharedPreferences
         * chat_pages 一个字符串）；1 = 对话页拆 per-page 文件 +
         * index（见 loadChatPages）。旧数据无此键按 0 迁移到当前；
         * 存的版本比当前新（装回旧版应用）不降级覆盖版本号、
         * 不跑迁移，数据原样保留。备份带 schemaVersion 同理校验。
         */
        const val CURRENT_SCHEMA_VERSION = 1
        @Volatile private var schemaChecked = false
        @Volatile private var storedSchemaVersion = 0
        private val schemaLock = Any()
        // 对话页落盘 IO 线程：单线程串行，写序即提交序；
        // cache 同步更新保证 save 后 load 一致，文件慢慢写不卡界面
        private val chatIo = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ap2-chat-io").apply { isDaemon = true }
        }
        // 落盘代次：导入备份同步写文件时递增，之前排队的异步写
        // 全部作废，不许跑到导入后面把旧数据写回来
        private val chatIoGeneration = AtomicLong(0)
        // 排队中的异步写数量：冷读时有写在排队就不另排清理写，
        // 免得旧名册跑到新写后面把新页当孤儿删掉
        private val pendingChatWrites = AtomicInteger(0)
        // 对话页文件互斥：异步写/导入同步写/冷读文件不交错
        private val chatFileLock = Any()
        @Volatile private var cachedProfiles: List<RawProfile>? = null
        // 密钥缓存对合成单个不可变对象原子替换：以前 enc/plain 两个
        // 独立字段，多线程交错能拼出“enc 是 B、plain 是 A”，把 A 的
        // 密钥发到 B 地址
        @Volatile private var cachedKeyPair: Pair<String, String>? = null
        private val profileLock = Any()
        // 记忆全局锁：Store 到处新建，@Synchronized 只锁单个实例，
        // 延后提取/界面删除/备份导入并发时会互相覆盖、删掉的复活。
        // 所有记忆读写共用这一把进程级锁。
        private val memoryLock = Any()
        // 对话页 dirty 跟踪：异步落盘失败的页记在这里，下次 persist
        // 必须重写，不能因 cache 已是新值就当写成功了（重启丢页/
        // 删掉的页复活）。indexDirty 同理管名册。
        private val dirtyChatPages = mutableMapOf<Long, ChatPage>()
        @Volatile private var chatIndexDirty = false
        // 对话页名册日志（SP commit 同步落盘）：页文件异步写，
        // 进程被杀时靠它知道哪些页该在/当前页/标题，删掉的页
        // 不因旧页文件还在就复活，新页/改名也不丢。只在名册
        // 变化时 commit，纯消息保存不写。
        @Volatile private var lastChatJournal: String? = null
        fun invalidateProfileCache() {
            cachedProfiles = null; cachedKeyPair = null
            synchronized(dataLock) {
                cachedChatPages = null
                cachedHistoryRaw = null; cachedHistory = null
                cachedWorkRaw = null; cachedWorkPages = null
            }
        }
        // 对话页/历史/工作页解析缓存：以前每次 saveHistory 都把全部对话页
        // JSON 重新解析一遍再整串序列化写回，页越多越卡（且多在主线程）。
        // 对话页 cache 是进程内权威副本，写时同步更新、文件异步落盘，
        // save 后 load 一致；历史/工作页按存储原文指纹命中缓存。
        // 备份导入直写存储时 invalidateProfileCache 一并清掉/换新。
        private val dataLock = Any()
        @Volatile private var cachedChatPages: List<ChatPage>? = null
        @Volatile private var cachedHistoryRaw: String? = null
        @Volatile private var cachedHistory: List<Msg>? = null
        @Volatile private var cachedWorkRaw: String? = null
        @Volatile private var cachedWorkPages: List<WorkPage>? = null
        // 最近一次保存失败（空间不足/写盘失败）：进程内一份，
        // 界面轮询显示、用户点掉才清；成功保存对话后自动清。
        @Volatile var saveErrorState: String = ""
        // 任务日志文件互斥 + 上次保存快照（增量追加靠它算新条目；
        // Store 到处新建，状态必须放 companion 跨实例共享）
        private val taskLogLock = Any()
        @Volatile private var lastTaskLogSnapshot: List<String>? = null
        const val TASK_LOG_MAX_BYTES = 256L * 1024
        val ACCOUNT_TYPES = listOf("github")
        val CLOUD_AUTO_CHOICES = listOf(0, 1, 7, 30)
    }
    private val appCtx = ctx.applicationContext
    private val sp = ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)

    init {
        ensureSchemaMigration()
    }

    /**
     * schema 迁移入口（Store 构造时跑，进程内只查一次，之后
     * 构造 Store 零成本）：旧数据（无 schema_version，按 0）
     * 在 IO 线程触发对话页迁移到 per-page 文件，写成功才把
     * 版本号升到当前；版本比当前新不降级、不迁移、不覆盖。
     * 真正读对话页时 loadChatPages 也会走同一迁移，两边靠
     * dataLock/cache 汇合，不重复写。
     */
    private fun ensureSchemaMigration() {
        if (schemaChecked) return
        synchronized(schemaLock) {
            if (schemaChecked) return
            storedSchemaVersion = int("schema_version", 0)
            schemaChecked = true
            if (storedSchemaVersion < CURRENT_SCHEMA_VERSION) {
                chatIo.execute { runCatching { loadChatPages() } }
            }
        }
    }

    /** 迁移落盘成功后升版本号；已是当前/更新版本绝不降级覆盖。 */
    private fun stampSchemaVersion() {
        val stored = int("schema_version", 0)
        if (stored < CURRENT_SCHEMA_VERSION) {
            sp.edit().putInt("schema_version", CURRENT_SCHEMA_VERSION)
                .commit()
            storedSchemaVersion = CURRENT_SCHEMA_VERSION
        } else {
            storedSchemaVersion = stored
        }
    }

    /**
     * 原子写文件：同目录临时文件写满 + fsync + 改名替换，
     * 失败删临时文件、旧文件原样保留，不写一半毁旧数据。
     */
    private fun atomicWriteFile(dest: File, bytes: ByteArray): Boolean {
        val dir = dest.parentFile ?: return false
        return try {
            dir.mkdirs()
            val tmp = File(dir, dest.name + ".tmp." +
                System.nanoTime().toString(36) + "." +
                Thread.currentThread().id)
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                try {
                    Files.move(tmp.toPath(), dest.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING)
                } catch (_: Exception) {
                    Files.move(tmp.toPath(), dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING)
                }
                // 目录项也落盘，断电后改名不丢（不支持的设备忽略）
                runCatching {
                    FileInputStream(dir).use { it.fd.sync() }
                }
                true
            } catch (e: Exception) {
                tmp.delete()
                noteSaveFailure(dest, bytes.size, e)
                false
            }
        } catch (e: Exception) {
            noteSaveFailure(dest, bytes.size, e)
            false
        }
    }

    /** 工具确认卡等需要读本机状态时用，不暴露可变存储。 */
    fun appContext(): Context = appCtx

    // 存储里类型对不上（旧版残留/坏数据）时给默认值，不让读设置就崩
    /** 存盘 JSON 坏了先把原文留底再回空：下次保存覆盖前还有机会找回，不静默丢光。 */
    private fun stashBadRaw(key: String, raw: String) {
        if (raw.isBlank() || raw == "[]") return
        runCatching {
            val bakKey = key + "_bad_backup"
            if (sp.getString(bakKey, "") != raw) {
                sp.edit().putString(bakKey, raw.take(2_000_000)).apply()
            }
        }
    }

    private fun str(key: String, def: String): String =
        runCatching { sp.getString(key, def) }.getOrNull() ?: def

    private fun bool(key: String, def: Boolean): Boolean =
        runCatching { sp.getBoolean(key, def) }.getOrDefault(def)

    private fun int(key: String, def: Int): Int =
        runCatching { sp.getInt(key, def) }.getOrDefault(def)

    /** 密钥类写入一律 commit 并查结果：apply 异步落盘前进程被杀，
     *  密钥会丢或旧密钥残留；失败明说，不假装存上了。 */
    private fun commitSecret(
        editor: android.content.SharedPreferences.Editor, what: String
    ): Boolean {
        val ok = runCatching { editor.commit() }.getOrDefault(false)
        if (!ok) saveErrorState =
            what + "保存失败，可能没存上。检查存储后重新保存。"
        return ok
    }

    private fun long(key: String, def: Long): Long =
        runCatching { sp.getLong(key, def) }.getOrDefault(def)

    /** 界面区块收缩/展开状态：按区块记，重启还在。 */
    fun sectionExpanded(key: String, default: Boolean): Boolean =
        bool("section_expanded_" + key, default)

    fun setSectionExpanded(key: String, expanded: Boolean) {
        sp.edit().putBoolean("section_expanded_" + key, expanded).apply()
    }

    /** 最近一次保存失败的话（空=没失败）；界面显示后可清掉。 */
    val lastSaveError: String get() = saveErrorState

    fun clearLastSaveError() { saveErrorState = "" }

    private fun noteSaveFailure(dest: File, needBytes: Int,
                                e: Exception? = null) {
        val usable = runCatching {
            (dest.parentFile ?: appCtx.filesDir).usableSpace
        }.getOrDefault(Long.MAX_VALUE)
        val noSpace = e?.message?.contains("No space", true) == true ||
            usable < needBytes.toLong() * 2 + 1_000_000L
        saveErrorState = if (noSpace)
            "存储空间不足，刚才的内容可能没存上。清出空间后" +
                "再发一条或重开应用确认记录还在。"
        else "刚才保存失败，内容可能没存上。检查存储后" +
            "再发一条或重开应用确认记录还在。"
    }

    /** 首次启动三步引导看过/跳过没；设置里可重看（不改此标记）。 */
    var onboardingSeen: Boolean
        get() = bool("onboarding_seen", false)
        set(v) { sp.edit().putBoolean("onboarding_seen", v).apply() }

    /** 本机今日已确认生成的图片/视频次数（只记本机，不代表供应商额度）。 */
    fun mediaGenTodayCount(): Int {
        val today = java.text.SimpleDateFormat("yyyy-MM-dd",
            java.util.Locale.CHINA).format(java.util.Date())
        return if (str("media_gen_day", "") == today)
            int("media_gen_count", 0).coerceAtLeast(0) else 0
    }

    fun recordMediaGenToday(): Int {
        val today = java.text.SimpleDateFormat("yyyy-MM-dd",
            java.util.Locale.CHINA).format(java.util.Date())
        val n = mediaGenTodayCount() + 1
        sp.edit().putString("media_gen_day", today)
            .putInt("media_gen_count", n).apply()
        return n
    }

    /** 手机终端配置：方式 builtin 内置 / termux，超时秒，工作目录。 */
    var terminalMode: String
        get() = str("terminal_mode", "builtin").let {
            if (it == "termux") "termux" else "builtin" }
        set(v) { sp.edit().putString("terminal_mode",
            if (v == "termux") "termux" else "builtin").apply() }

    var terminalTimeoutSec: Int
        // 默认/上下限与 core/ShellTimeouts 常量表一致
        get() = int("terminal_timeout_sec", 15).coerceIn(3, 60)
        set(v) { sp.edit().putInt("terminal_timeout_sec",
            v.coerceIn(3, 60)).apply() }

    var terminalWorkDir: String
        get() = str("terminal_work_dir", "app").let {
            if (it in listOf("app", "termux_home", "download")) it else "app" }
        set(v) { sp.edit().putString("terminal_work_dir",
            if (v in listOf("app", "termux_home", "download")) v else "app")
            .apply() }

    init {
        // 旧版明文密钥迁移进 Keystore 后删除明文
        val plain = runCatching { sp.getString("key", null) }.getOrNull()
        if (!plain.isNullOrEmpty()) {
            if (str("key_enc", "").isNotEmpty()) {
                // 已有加密版，明文是更旧的残留，直接删，别拿旧密钥覆盖新密钥
                sp.edit().remove("key").commit()
            } else {
                // 加密失败就留着明文下次再迁，不为了删明文把密钥弄丢
                SecretStore.encrypt(plain)?.let { enc ->
                    sp.edit().putString("key_enc", enc).remove("key").commit()
                }
            }
        }
        // 单配置无损迁移成第一个多配置并设为当前（覆盖安装不丢地址/模型/密钥）
        ensureProfiles()
    }

    private fun cleanBaseUrl(raw: String): String = normalizeModelBaseUrl(raw)

    // ---- 多模型配置（像 AP1）：每份独立名称/地址/密钥/模型/语音模型/思考程度 ----
    private data class RawProfile(
        val id: String, val name: String, val baseUrl: String, val model: String,
        val voiceModel: String, val thinking: String, val keyEnc: String,
        val testState: String = "", val testAt: Long = 0L, val testMsg: String = "",
        val caps: String = ""
    ) {
        fun pub() = ModelProfile(id, name, baseUrl, model, voiceModel, thinking,
            testState, testAt, testMsg, ModelCapabilities.decode(caps))
    }

    private fun inferProfileName(base: String): String = when {
        HostGuard.isZhipu(base) -> "智谱"
        HostGuard.isArk(base) -> "豆包"
        HostGuard.isSiliconFlow(base) -> "硅基流动"
        HostGuard.hostMatches(base, "api.deepseek.com") -> "DeepSeek"
        HostGuard.isScaleDown(base) -> "ScaleDown"
        HostGuard.isAmd(base) -> "AMD"
        else -> "我的模型"
    }

    private fun parseProfiles(): List<RawProfile> =
        synchronized(profileLock) {
            cachedProfiles?.let { return@synchronized it }
            val parsed = parseProfilesUncached()
            if (parsed.isNotEmpty()) cachedProfiles = parsed
            parsed
        }

    private fun parseProfilesUncached(): List<RawProfile> = try {
        val a = JSONArray(str("model_profiles", "[]"))
        val out = mutableListOf<RawProfile>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val id = (o.opt("id") as? String)?.trim().orEmpty()
            if (id.isEmpty()) continue
            out += RawProfile(
                id,
                (o.opt("name") as? String)?.trim()?.take(40)?.ifEmpty { "模型配置" }
                    ?: "模型配置",
                cleanBaseUrl((o.opt("base") as? String) ?: ""),
                (o.opt("model") as? String)?.trim()?.take(100) ?: "",
                (o.opt("voice") as? String)?.trim()?.take(100) ?: "",
                ThinkingLevel.normalize((o.opt("thinking") as? String) ?: ""),
                (o.opt("keyEnc") as? String) ?: "",
                (o.opt("testState") as? String)?.takeIf { it == "ok" || it == "fail" } ?: "",
                o.optLong("testAt", 0L),
                (o.opt("testMsg") as? String)?.take(160) ?: "",
                (o.opt("caps") as? String)?.take(1000) ?: ""
            )
        }
        out.distinctBy { it.id }.take(20)
    } catch (_: Exception) {
        // 配置串坏了留底，ensureProfiles 迁移覆盖前不把原配置丢光
        stashBadRaw("model_profiles", str("model_profiles", ""))
        emptyList()
    }

    /** 写全部配置+当前，并把当前一份镜像回旧单配置键（旧版覆盖/旧备份仍读得到）。 */
    private fun saveProfiles(list: List<RawProfile>, currentId: String) =
        synchronized(profileLock) { saveProfilesLocked(list, currentId) }

    private fun saveProfilesLocked(list: List<RawProfile>, currentId: String) {
        val clean = list.distinctBy { it.id }.take(20)
        val cur = clean.firstOrNull { it.id == currentId } ?: clean.firstOrNull()
            ?: return
        val a = JSONArray()
        clean.forEach { r ->
            a.put(JSONObject().put("id", r.id).put("name", r.name)
                .put("base", r.baseUrl).put("model", r.model)
                .put("voice", r.voiceModel).put("thinking", r.thinking)
                .put("keyEnc", r.keyEnc).put("testState", r.testState)
                .put("testAt", r.testAt).put("testMsg", r.testMsg)
                .put("caps", r.caps))
        }
        val e = sp.edit().putString("model_profiles", a.toString())
            .putString("model_profile_current", cur.id)
            .putString("base", cur.baseUrl).putString("model", cur.model)
            .putString("voice_model", cur.voiceModel)
        if (cur.keyEnc.isNotEmpty()) e.putString("key_enc", cur.keyEnc)
        else e.remove("key_enc")
        e.remove("key")
        // 切换/改名/改模型这类非密钥变更走 apply 异步落盘，界面立刻响应；
        // 密钥集合有任何变化（新增带密钥的配置/复制/改/删掉带密钥的
        // 配置/切换导致 key_enc 镜像变化/冷启动无缓存）一律同步
        // commit 并查结果，防进程被杀丢密钥、旧密钥残留或镜像串号。
        val oldKeys = cachedProfiles?.associate { it.id to it.keyEnc }
        val secretChanged = oldKeys == null ||
            oldKeys != clean.associate { it.id to it.keyEnc } ||
            str("key_enc", "") != cur.keyEnc
        if (secretChanged) {
            if (!e.commit()) {
                // 没落盘就别更新缓存假装存上了，界面读回还是旧值
                saveErrorState =
                    "模型配置保存失败，密钥可能没存上。检查存储后重新保存。"
                return
            }
        } else e.apply()
        cachedProfiles = clean
    }

    /** 密钥解密缓存：同一份加密串只走一次 Keystore，切换来回不再重复解密。 */
    private fun decryptKey(enc: String): String {
        if (enc.isEmpty()) return ""
        cachedKeyPair?.takeIf { it.first == enc }?.let { return it.second }
        val plain = SecretStore.decrypt(enc) ?: ""
        // 解密失败不缓存：Keystore 一时抽风不能把密钥钉死成空到重启
        if (plain.isNotEmpty()) cachedKeyPair = enc to plain
        return plain
    }

    private fun ensureProfiles() {
        val list = parseProfiles()
        if (list.isNotEmpty()) {
            val curId = str("model_profile_current", "")
            if (list.none { it.id == curId }) saveProfiles(list, list.first().id)
            return
        }
        // 旧单配置（或全新安装默认值）迁移成第一份，密钥加密串原样带过来
        val base = cleanBaseUrl(str("base", "https://open.bigmodel.cn/api/paas/v4/"))
            .ifEmpty { "https://open.bigmodel.cn/api/paas/v4/" }
        val first = RawProfile(
            "p" + System.currentTimeMillis().toString(),
            inferProfileName(base), base,
            str("model", "glm-4-flash").trim().ifEmpty { "glm-4-flash" },
            str("voice_model", "").trim(),
            ThinkingLevel.AUTO, str("key_enc", "")
        )
        saveProfiles(listOf(first), first.id)
    }

    private fun rawProfiles(): List<RawProfile> {
        val list = parseProfiles()
        if (list.isNotEmpty()) return list
        ensureProfiles(); return parseProfiles()
    }

    private fun currentRaw(): RawProfile {
        val list = rawProfiles()
        return list.firstOrNull { it.id == str("model_profile_current", "") }
            ?: list.first()
    }

    private fun updateCurrent(transform: (RawProfile) -> RawProfile) {
        // 读-改-写整段同锁：只锁最后写入时，两处并发改配置
        // （界面改模型+后台记测试结果）会互相覆盖丢一份
        synchronized(profileLock) {
            val list = rawProfiles(); val cur = currentRaw()
            saveProfilesLocked(
                list.map { if (it.id == cur.id) transform(it) else it },
                cur.id)
        }
    }

    fun profiles(): List<ModelProfile> = rawProfiles().map { it.pub() }

    /** 某份配置自己的密钥（测试非当前配置时用，不切换当前配置）。 */
    fun profileApiKey(id: String): String =
        decryptKey(rawProfiles().firstOrNull { it.id == id }?.keyEnc ?: "")

    /** 某份配置有没有填密钥（只看加密串在不在，不解密，配对判断/界面显示用）。 */
    fun profileHasKey(id: String): Boolean =
        rawProfiles().firstOrNull { it.id == id }?.keyEnc?.isNotEmpty() == true

    /** 记录某份配置的测试结果，配置卡上显示成功/失败、时间和原因。 */
    fun recordProfileTest(id: String, ok: Boolean, msg: String) =
        synchronized(profileLock) { recordProfileTestLocked(id, ok, msg) }

    private fun recordProfileTestLocked(id: String, ok: Boolean, msg: String) {
        val list = rawProfiles()
        if (list.none { it.id == id }) return
        saveProfiles(list.map {
            if (it.id == id) it.copy(
                testState = if (ok) "ok" else "fail",
                testAt = System.currentTimeMillis(), testMsg = msg.take(160)
            ) else it
        }, str("model_profile_current", ""))
    }

    /** 记录能力检测结果（工具/看图/思考/流式/上下文），配置卡和选模型都显示。 */
    fun recordProfileCapabilities(
        id: String, ok: Boolean, msg: String, caps: ModelCapabilities
    ) = synchronized(profileLock) {
        recordProfileCapabilitiesLocked(id, ok, msg, caps)
    }

    private fun recordProfileCapabilitiesLocked(
        id: String, ok: Boolean, msg: String, caps: ModelCapabilities
    ) {
        val list = rawProfiles()
        if (list.none { it.id == id }) return
        saveProfiles(list.map {
            if (it.id == id) {
                // 生图/生视频 ✓ 是真生成成功的实证：重新检测的
                // guess（最高 △）不许把实证盖回去；明确拒绝 ✕
                // 才覆盖。模型换了 caps 本就会在改配置时清掉。
                val old = ModelCapabilities.decode(it.caps)
                val merged = caps.copy(
                    imageGen = if (old.imageGen ==
                            ModelCapabilities.YES &&
                        caps.imageGen != ModelCapabilities.NO)
                        ModelCapabilities.YES else caps.imageGen,
                    videoGen = if (old.videoGen ==
                            ModelCapabilities.YES &&
                        caps.videoGen != ModelCapabilities.NO)
                        ModelCapabilities.YES else caps.videoGen)
                it.copy(
                    testState = if (ok) "ok" else "fail",
                    testAt = System.currentTimeMillis(),
                    testMsg = msg.take(160),
                    caps = merged.encode()
                )
            } else it
        }, str("model_profile_current", ""))
    }

    /** 当前配置实测能力（没测过 checked=false）。 */
    fun currentCapabilities(): ModelCapabilities =
        ModelCapabilities.decode(currentRaw().caps)
    fun currentProfile(): ModelProfile = currentRaw().pub()

    private fun newProfileId(): String =
        "p" + System.currentTimeMillis().toString() + "_" +
            (rawProfiles().size + 1).toString()

    /** 按预设添加并切换过去（只填地址/模型建议，密钥留空用户自己填）。 */
    fun addProfile(preset: ModelPreset): ModelProfile? =
        synchronized(profileLock) { addProfileLocked(preset) }

    private fun addProfileLocked(preset: ModelPreset): ModelProfile? {
        val list = rawProfiles()
        if (list.size >= 20) return null
        val baseName = preset.name
        val name = if (list.none { it.name == baseName }) baseName
            else baseName + " " + (list.count { it.name.startsWith(baseName) } + 1)
        val r = RawProfile(newProfileId(), name, cleanBaseUrl(preset.baseUrl),
            preset.model, "", ThinkingLevel.AUTO, "")
        saveProfiles(list + r, r.id)
        return r.pub()
    }

    /** 复制一份（含已填密钥的加密串）并切换到副本，方便改地址/模型。 */
    fun duplicateProfile(id: String): ModelProfile? =
        synchronized(profileLock) { duplicateProfileLocked(id) }

    private fun duplicateProfileLocked(id: String): ModelProfile? {
        val list = rawProfiles()
        if (list.size >= 20) return null
        val src = list.firstOrNull { it.id == id } ?: return null
        // 副本多半要改模型，旧模型的实测能力不能带过去冒充
        val copy = src.copy(id = newProfileId(), name = (src.name + " 副本").take(40),
            testState = "", testAt = 0L, testMsg = "", caps = "")
        saveProfiles(list + copy, copy.id)
        return copy.pub()
    }

    fun switchProfile(id: String): Boolean =
        synchronized(profileLock) {
            val list = rawProfiles()
            if (list.none { it.id == id }) false
            else { saveProfilesLocked(list, id); true }
        }

    /**
     * 删除一份配置：至少保留一个（删到只剩一个返回 null 不删）。
     * 删的是当前就自动切到剩下第一份，返回被删名和现在当前名，界面明说。
     */
    fun deleteProfile(id: String): Pair<String, String>? =
        synchronized(profileLock) { deleteProfileLocked(id) }

    private fun deleteProfileLocked(id: String): Pair<String, String>? {
        val list = rawProfiles()
        if (list.size <= 1) return null
        val target = list.firstOrNull { it.id == id } ?: return null
        val rest = list.filter { it.id != id }
        val curId = str("model_profile_current", "")
        val nextId = if (curId == id) rest.first().id else curId
        saveProfiles(rest, nextId)
        return target.name to currentRaw().name
    }

    /** 保存当前配置的名称/地址/模型/语音模型（密钥单独走 apiKey 加密）。 */
    fun updateCurrentProfile(name: String, base: String, modelName: String, voice: String) {
        updateCurrent {
            val newBase = cleanBaseUrl(base)
            val newModel = modelName.trim().take(100)
            val changed = newBase != it.baseUrl || newModel != it.model
            it.copy(
                name = name.trim().take(40).ifEmpty { it.name },
                baseUrl = newBase,
                model = newModel,
                voiceModel = voice.trim().take(100),
                testState = if (changed) "" else it.testState,
                testAt = if (changed) 0L else it.testAt,
                testMsg = if (changed) "" else it.testMsg,
                caps = if (changed) "" else it.caps
            )
        }
    }

    var profileName: String
        get() = currentRaw().name
        set(v) { updateCurrent { it.copy(name = v.trim().take(40).ifEmpty { it.name }) } }

    /** 思考程度按当前模型配置保存，切换配置各记各的。 */
    var thinkingLevel: String
        get() = currentRaw().thinking
        set(v) { updateCurrent { it.copy(thinking = ThinkingLevel.normalize(v)) } }

    var baseUrl: String
        get() = currentRaw().baseUrl
        set(v) { updateCurrent {
            val nb = cleanBaseUrl(v)
            if (nb == it.baseUrl) it else it.copy(baseUrl = nb,
                testState = "", testAt = 0L, testMsg = "", caps = "")
        } }

    /** 当前配置的密钥，加密存；Keystore 不可用时不落明文、不动旧密钥，界面读回核对。 */
    var apiKey: String
        get() = decryptKey(currentRaw().keyEnc)
        set(v) {
            // 判变+写入同锁，防并发切换配置把密钥写到另一份上
            synchronized(profileLock) { setApiKeyLocked(v) }
        }

    private fun setApiKeyLocked(v: String) {
            val value = v.trim()
            val changed = value != apiKey
            if (value.isEmpty()) {
                updateCurrent {
                    it.copy(keyEnc = "",
                        testState = if (changed) "" else it.testState,
                        testAt = if (changed) 0L else it.testAt,
                        testMsg = if (changed) "" else it.testMsg,
                        caps = if (changed) "" else it.caps)
                }
            } else {
                val enc = SecretStore.encrypt(value)
                if (enc != null) updateCurrent {
                    it.copy(keyEnc = enc,
                        testState = if (changed) "" else it.testState,
                        testAt = if (changed) 0L else it.testAt,
                        testMsg = if (changed) "" else it.testMsg,
                        caps = if (changed) "" else it.caps)
                }
            }
    }

    var model: String
        get() = currentRaw().model
        set(v) { updateCurrent {
            val nm = v.trim().take(100)
            if (nm == it.model) it else it.copy(model = nm,
                testState = "", testAt = 0L, testMsg = "", caps = "")
        } }

    /** 当前配置的实时通话语音模型：用户自选，空=没配，走简易循环兜底并提示。 */
    var voiceModel: String
        get() = currentRaw().voiceModel
        set(v) { updateCurrent { it.copy(voiceModel = v.trim().take(100)) } }

    /** 本地模型：选用后聊天走本机推理，不走云端接口。 */
    var useLocalModel: Boolean
        get() = bool("use_local_model", false)
        set(v) { sp.edit().putBoolean("use_local_model", v).apply() }

    /** Muse 模型：选中后对话走云端中转给 Muse，不用填 API。 */
    var useMuseModel: Boolean
        get() = bool("use_muse_model", false)
        set(v) { sp.edit().putBoolean("use_muse_model", v).apply() }
    var localModelPath: String
        get() = str("local_model_path", "")
        set(v) { sp.edit().putString("local_model_path", v.trim()).apply() }
    var localModelName: String
        get() = str("local_model_name", "")
        set(v) { sp.edit().putString("local_model_name", v.trim().take(80)).apply() }

    // 思考参数被接口拒绝过就记住（按地址+模型），下次不再乱传
    private fun thinkingSupportKey(): String {
        val raw = baseUrl.trim().lowercase() + "|" + model.trim().lowercase()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return "thinking_off_" + digest.joinToString("") { "%02x".format(it) }.take(32)
    }
    fun thinkingLearnedOff(): Boolean =
        currentCapabilities().thinking == ModelCapabilities.NO ||
            (sp.contains(thinkingSupportKey()) &&
                runCatching { sp.getBoolean(thinkingSupportKey(), false) }
                    .getOrDefault(false))
    fun learnThinkingOff() {
        sp.edit().putBoolean(thinkingSupportKey(), true).apply()
    }

    // 接口明确拒绝流式就记住（按地址+模型），下次直接非流式，不再每次先撞一次 400
    private fun streamSupportKey(): String {
        val raw = baseUrl.trim().lowercase() + "|" + model.trim().lowercase()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return "stream_off_" + digest.joinToString("") { "%02x".format(it) }.take(32)
    }
    fun streamLearnedOff(): Boolean =
        sp.contains(streamSupportKey()) &&
            runCatching { sp.getBoolean(streamSupportKey(), false) }
                .getOrDefault(false)
    fun learnStreamOff() {
        sp.edit().putBoolean(streamSupportKey(), true).apply()
    }

    /** 自动播报开关：默认开，关了只看文字。 */
    var autoRead: Boolean
        get() = bool("auto_read", true)
        set(v) { sp.edit().putBoolean("auto_read", v).apply() }

    /** 提醒弹窗开关：默认开（到点全屏/横幅弹窗）；关了只发
     *  普通通知（仍响铃震动），不全屏、不横幅打扰。持久化，
     *  提醒到点时由 postReminderNotification 读。 */
    var reminderPopup: Boolean
        get() = bool("reminder_popup", true)
        set(v) { sp.edit().putBoolean("reminder_popup", v).apply() }

    /** 主题：sky 浅蓝 / cream 奶油 / mint 薄荷 / pink 粉。 */
    // 浮点设置防 NaN/无穷：坏值回默认，免得界面缩放直接崩
    private fun safeFloat(key: String, def: Float, min: Float, max: Float): Float {
        val v = runCatching { sp.getFloat(key, def) }.getOrDefault(def)
        return if (v.isNaN() || v.isInfinite()) def else v.coerceIn(min, max)
    }
    private fun putSafeFloat(key: String, v: Float, def: Float,
                             min: Float, max: Float) {
        sp.edit().putFloat(key,
            if (v.isNaN() || v.isInfinite()) def else v.coerceIn(min, max)).apply()
    }
    var chatFontScale: Float
        get() = safeFloat("chat_font_scale", 1f, 0.8f, 1.6f)
        set(v) { putSafeFloat("chat_font_scale", v, 1f, 0.8f, 1.6f) }
    var uiScale: Float
        get() = safeFloat("ui_scale", 1f, 0.85f, 1.3f)
        set(v) { putSafeFloat("ui_scale", v, 1f, 0.85f, 1.3f) }

    var theme: String
        get() = str("theme", "sky").ifEmpty { "sky" }
        set(v) { sp.edit().putString("theme", v.trim().take(20)).apply() }

    // ---- 外观自定义：壁纸式背景 + 头像，图片复制到应用目录，不依赖相册权限 ----
    /** unified 一张图统一用；separate 对话/侧边栏/设置分别用。 */
    var wallpaperMode: String
        get() = str("wallpaper_mode", "unified").takeIf { it in setOf("unified", "separate") }
            ?: "unified"
        set(v) { sp.edit().putString("wallpaper_mode",
            if (v == "separate") "separate" else "unified").apply() }
    var wallpaperBlur: Float
        get() = safeFloat("wallpaper_blur", 0f, 0f, 24f)
        set(v) { putSafeFloat("wallpaper_blur", v, 0f, 0f, 24f) }
    var wallpaperDim: Float
        get() = safeFloat("wallpaper_dim", 0.12f, 0f, 0.65f)
        set(v) { putSafeFloat("wallpaper_dim", v, 0.12f, 0f, 0.65f) }
    var appearanceInBackup: Boolean
        get() = true
        set(v) { sp.edit().putBoolean("appearance_in_backup", v).apply() }

    private fun appearanceDir(): File =
        File(appCtx.filesDir, "appearance").apply { mkdirs() }
    private fun appearanceKey(target: String): String? = when (target) {
        "all", "chat", "sidebar", "settings", "avatar", "userAvatar" -> "appearance_$target"
        else -> null
    }
    fun appearanceFile(target: String): File? {
        val key = appearanceKey(target) ?: return null
        val name = str(key, "").substringAfterLast('/').substringAfterLast('\\')
        if (name.isBlank() || name.contains("..")) return null
        return File(appearanceDir(), name).takeIf { it.isFile && it.length() > 0 }
    }
    /** 写入已裁剪压缩的图片；先写临时文件再换名，失败保留旧图。 */
    fun saveAppearanceImage(target: String, bytes: ByteArray): Boolean {
        val key = appearanceKey(target) ?: return false
        if (bytes.isEmpty() || bytes.size > 3_000_000) return false
        return try {
            val dir = appearanceDir()
            val name = target + "_" + System.currentTimeMillis() + ".jpg"
            val dest = File(dir, name)
            // 临时文件 + fsync + 原子改名，失败保留旧图
            if (!atomicWriteFile(dest, bytes)) return false
            val old = appearanceFile(target)
            if (!sp.edit().putString(key, name).commit()) {
                dest.delete(); return false
            }
            if (old != null && old.absolutePath != dest.absolutePath) old.delete()
            true
        } catch (_: Exception) { false }
    }
    fun clearAppearanceImage(target: String) {
        val key = appearanceKey(target) ?: return
        appearanceFile(target)?.delete()
        sp.edit().remove(key).apply()
    }
    fun clearAllAppearanceImages() {
        listOf("all", "chat", "sidebar", "settings", "avatar", "userAvatar")
            .forEach { clearAppearanceImage(it) }
    }
    private fun appearanceBackupJson(): JSONObject {
        val images = JSONObject()
        if (appearanceInBackup) {
            listOf("all", "chat", "sidebar", "settings", "avatar", "userAvatar").forEach { target ->
                appearanceFile(target)?.let { f ->
                    if (f.length() in 1..3_000_000) {
                        runCatching {
                            images.put(target, Base64.encodeToString(
                                f.readBytes(), Base64.NO_WRAP))
                        }
                    }
                }
            }
        }
        return JSONObject()
            .put("mode", wallpaperMode)
            .put("blur", wallpaperBlur.toDouble())
            .put("dim", wallpaperDim.toDouble())
            .put("includeImages", appearanceInBackup)
            .put("images", images)
    }

    /** 设备空间电脑端地址（局域网 IP:端口），只存本机。 */
    var pcAddress: String
        get() = str("pc_address", "")
        set(v) { sp.edit().putString("pc_address", v.trim().take(120)).apply() }

    /** 跨网连接码：请求带头校验；Keystore 加密存（旧明文自动迁移）。 */
    var pcPairCode: String
        get() {
            val enc = str("pc_pair_code_enc", "")
            if (enc.isNotEmpty()) return SecretStore.decrypt(enc) ?: ""
            val legacy = str("pc_pair_code", "")
            if (legacy.isNotEmpty()) pcPairCode = legacy
            return legacy
        }
        set(v) {
            val value = v.trim().take(32)
            if (value.isEmpty()) {
                commitSecret(sp.edit().remove("pc_pair_code_enc")
                    .remove("pc_pair_code"), "电脑连接码")
            } else SecretStore.encrypt(value)?.let {
                commitSecret(sp.edit().putString("pc_pair_code_enc", it)
                    .remove("pc_pair_code"), "电脑连接码")
            } ?: run { saveErrorState = "电脑连接码加密失败，未保存。" }
        }

    /** 电脑连接方式：lan 局域网直连（同网最快）/ remote 不同网：先点对点打洞，失败切云端中转。 */
    var pcLinkMode: String
        get() = str("pc_link_mode", "lan")
            .takeIf { it in setOf("lan", "remote") } ?: "lan"
        set(v) { sp.edit().putString("pc_link_mode", v).apply() }

    /** 电脑云端中转配对密钥：与 Muse 分开，Keystore 加密存本机。 */
    var pcRelaySecret: String
        get() = str("pc_relay_secret", "")
            .takeIf { it.isNotEmpty() }?.let { SecretStore.decrypt(it) } ?: ""
        set(v) {
            if (v.isEmpty())
                commitSecret(sp.edit().remove("pc_relay_secret"), "电脑中转密钥")
            else SecretStore.encrypt(v)?.let {
                commitSecret(sp.edit().putString("pc_relay_secret", it),
                    "电脑中转密钥")
            } ?: run { saveErrorState = "电脑中转密钥加密失败，未保存。" }
        }

    var pcRelayLastSync: Long
        get() = runCatching { sp.getLong("pc_relay_last_sync", 0L) }
            .getOrNull() ?: 0L
        set(v) { sp.edit().putLong("pc_relay_last_sync", v).apply() }

    var pcRelayStatus: String
        get() = str("pc_relay_status", "")
        set(v) { sp.edit().putString("pc_relay_status", v.take(80)).apply() }

    /** 电脑端最近心跳（云端队列里电脑写的），判断远程在线。 */
    var pcRemoteOnlineAt: Long
        get() = runCatching { sp.getLong("pc_remote_online_at", 0L) }
            .getOrNull() ?: 0L
        set(v) { sp.edit().putLong("pc_remote_online_at", v).apply() }

    /** 当前实际路线：lan 局域网直连 / p2p 点对点直连 / cloud 云端中转 / none 未连。只记实测结果。 */
    var pcRoute: String
        get() = str("pc_route", "none")
            .takeIf { it in setOf("lan", "p2p", "cloud", "none") } ?: "none"
        set(v) { sp.edit().putString("pc_route", v).apply() }

    var pcRouteLatencyMs: Long
        get() = runCatching { sp.getLong("pc_route_latency", -1L) }
            .getOrNull() ?: -1L
        set(v) { sp.edit().putLong("pc_route_latency", v).apply() }

    /** 电脑端能力清单（capabilities，逗号分隔 kind）：心跳/刷新时更新，
     *  设备空间快捷键只显示电脑真声明支持的，没拿到就不显示。 */
    var pcCapabilities: String
        get() = str("pc_capabilities", "")
        set(v) { sp.edit().putString("pc_capabilities", v.take(2000)).apply() }

    /** 电脑端程序版本（心跳/capabilities 带回），只显示不判断。 */
    var pcRemoteVersion: String
        get() = str("pc_remote_version", "")
        set(v) { sp.edit().putString("pc_remote_version", v.take(32)).apply() }

    // ---- 设备互连（手机/平板之间，陌生人凭临时邀请码连，见 core/DeviceLink） ----
    /** 本机互连身份：首次生成后不变，对方靠它认设备、重连不重复建条目。 */
    var deviceId: String
        get() = str("device_id", "").ifEmpty {
            val id = java.util.UUID.randomUUID().toString()
            sp.edit().putString("device_id", id).apply(); id
        }
        set(v) { sp.edit().putString("device_id", v.take(64)).apply() }

    /** 本机互连名字（对方看到的），空则界面用机型名。 */
    var deviceName: String
        get() = str("device_name", "")
        set(v) { sp.edit().putString("device_name", v.trim().take(32)).apply() }

    /** 临时邀请码：10 分钟有效、用一次作废，与电脑连接码分开，陌生人只给这个。 */
    var deviceInviteCode: String
        get() = str("device_invite_code", "")
        set(v) { sp.edit().putString("device_invite_code", v.take(16)).apply() }
    var deviceInviteExpiry: Long
        get() = runCatching { sp.getLong("device_invite_expiry", 0L) }
            .getOrNull() ?: 0L
        set(v) { sp.edit().putLong("device_invite_expiry", v).apply() }

    fun loadPeerDevices(): List<PeerDevice> = try {
        val a = JSONArray(str("peer_devices", "[]"))
        var sawPlaintext = false
        val list = (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id"); val addr = o.optString("address")
            // 令牌加密存 tokenEnc；旧版明文 token 读到即迁移（见下）
            val plain = o.optString("token")
            if (plain.isNotEmpty()) sawPlaintext = true
            val token = o.optString("tokenEnc").takeIf { it.isNotEmpty() }
                ?.let { SecretStore.decrypt(it) }
                ?: plain
            if (id.isEmpty() || addr.isEmpty() || token.isEmpty()) null
            else PeerDevice(id, o.optString("name").ifEmpty { "对方设备" },
                addr, token, o.optLong("lastSeen"),
                o.optLong("expiresAt"))
        }
        // 旧明文 load 即迁移：立刻整表加密重写，明文不留在存储里
        // 等下次保存。加密全成功才重写（savePeerDevices 加密失败
        // 会丢条目），失败就保留原文下次 load 再迁，不丢配对。
        if (sawPlaintext && list.isNotEmpty() &&
            list.all { SecretStore.encrypt(it.token) != null }) {
            savePeerDevices(list)
        }
        list
    } catch (_: Exception) { emptyList() }

    fun savePeerDevices(list: List<PeerDevice>) {
        val a = JSONArray()
        list.distinctBy { it.id }.take(20).forEach { d ->
            val enc = SecretStore.encrypt(d.token) ?: return@forEach
            a.put(JSONObject().put("id", d.id).put("name", d.name.take(32))
                .put("address", d.address.take(120)).put("tokenEnc", enc)
                .put("lastSeen", d.lastSeen)
                .put("expiresAt", d.expiresAt))
        }
        commitSecret(sp.edit().putString("peer_devices", a.toString()),
            "设备配对信息")
    }

    fun loadHostDevices(): List<HostDevice> = try {
        val a = JSONArray(str("host_devices", "[]"))
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id"); val hash = o.optString("tokenHash")
            if (id.isEmpty() || hash.isEmpty()) null
            else HostDevice(id, o.optString("name").ifEmpty { "对方设备" },
                hash, o.optBoolean("files", true),
                o.optBoolean("control", true), o.optBoolean("sync", true),
                o.optLong("pairedAt"), o.optLong("lastSeen"),
                // 旧数据没算法字段 = 裸 sha256，兼容读、验证后升级；
                // 不认识的算法原样保留，验证时按不匹配拒绝不猜
                o.optString("tokenHashAlgo")
                    .ifEmpty { DeviceTokenHash.ALGO_LEGACY },
                o.optLong("expiresAt"))
        }
    } catch (_: Exception) { emptyList() }

    fun saveHostDevices(list: List<HostDevice>) {
        val a = JSONArray()
        list.distinctBy { it.id }.take(20).forEach { d ->
            a.put(JSONObject().put("id", d.id).put("name", d.name.take(32))
                .put("tokenHash", d.tokenHash)
                .put("tokenHashAlgo", d.tokenHashAlgo)
                .put("files", d.files)
                .put("control", d.control).put("sync", d.sync)
                .put("pairedAt", d.pairedAt).put("lastSeen", d.lastSeen)
                .put("expiresAt", d.expiresAt))
        }
        sp.edit().putString("host_devices", a.toString()).apply()
    }

    /** Muse 连接方式：cloud 云端中转（默认免 VPN）/ lan 局域网直连。
     *  旧版本存的其它值读到按 lan 处理，不报错。 */
    var museLinkMode: String
        get() = when (str("muse_link_mode", "cloud")) {
            "lan", "tailscale" -> "lan"
            else -> "cloud"
        }
        set(v) {
            sp.edit().putString("muse_link_mode",
                if (v == "lan") "lan" else "cloud").apply()
        }

    /** 唤醒灵敏度：0 低（少误触发）/ 1 中 / 2 高（小声也能喊）。 */
    var wakeSensitivity: Int
        get() = int("wake_sensitivity", 1).coerceIn(0, 2)
        set(v) { sp.edit().putInt("wake_sensitivity", v.coerceIn(0, 2)).apply() }

    /**
     * 云端中转统一走 GitHub。旧版本存的其它 provider 读到直接忽略，
     * 不迁移、不报错；写入也一律落成 github，旧配对码扫进来不会跑偏。
     */
    var museRelayProvider: String
        get() = "github"
        set(v) { sp.edit().putString("muse_relay_provider", "github").apply() }

    /** GitHub 中转仓库：仓库名或 用户/仓库。 */
    var museRelayRepo: String
        get() = str("muse_relay_repo", "")
        set(v) { sp.edit().putString("muse_relay_repo", v.trim().take(120)).apply() }

    /** 云端中转配对密钥：Keystore 加密存本机，复制给 Muse 一次；云端只有密文。 */
    var museRelaySecret: String
        get() = str("muse_relay_secret", "")
            .takeIf { it.isNotEmpty() }?.let { SecretStore.decrypt(it) } ?: ""
        set(v) {
            if (v.isEmpty())
                commitSecret(sp.edit().remove("muse_relay_secret"), "中转配对密钥")
            else SecretStore.encrypt(v)?.let {
                commitSecret(sp.edit().putString("muse_relay_secret", it),
                    "中转配对密钥")
            } ?: run { saveErrorState = "中转配对密钥加密失败，未保存。" }
        }

    /**
     * 扫码连接带回的中转地址（https）：连接码里有就存这里，之后不用再填任何东西。
     * 地址本身可能带访问凭据，按密钥一样 Keystore 加密存本机，不进备份包。
     */
    var museRelayEndpoint: String
        get() = str("muse_relay_endpoint_enc", "")
            .takeIf { it.isNotEmpty() }?.let { SecretStore.decrypt(it) } ?: ""
        set(v) {
            val value = v.trim()
            if (value.isEmpty())
                commitSecret(sp.edit().remove("muse_relay_endpoint_enc"), "中转地址")
            else SecretStore.encrypt(value)?.let {
                commitSecret(sp.edit().putString("muse_relay_endpoint_enc", it),
                    "中转地址")
            } ?: run { saveErrorState = "中转地址加密失败，未保存。" }
        }

    /** 扫码连接带回的队列名：中转地址下区分不同队列，可空。 */
    var museRelayQueue: String
        get() = str("muse_relay_queue", "")
        set(v) { sp.edit().putString("muse_relay_queue", v.trim().take(80)).apply() }

    /**
     * 扫码连接带回的 GitHub 凭据（连接码走仓库中转时才有）：与用户自己填的
     * GitHub 账号分开存，扫码不覆盖已填令牌，已填的继续作兜底。加密存，不进备份包。
     */
    var museRelayUser: String
        get() = str("muse_relay_user", "")
        set(v) { sp.edit().putString("muse_relay_user", v.trim().take(80)).apply() }
    var museRelayToken: String
        get() = str("muse_relay_token_enc", "")
            .takeIf { it.isNotEmpty() }?.let { SecretStore.decrypt(it) } ?: ""
        set(v) {
            val value = v.trim()
            if (value.isEmpty())
                commitSecret(sp.edit().remove("muse_relay_token_enc"), "中转令牌")
            else SecretStore.encrypt(value)?.let {
                commitSecret(sp.edit().putString("muse_relay_token_enc", it),
                    "中转令牌")
            } ?: run { saveErrorState = "中转令牌加密失败，未保存。" }
        }

    var museRelayLastSync: Long
        get() = runCatching { sp.getLong("muse_relay_last_sync", 0L) }
            .getOrNull() ?: 0L
        set(v) { sp.edit().putLong("muse_relay_last_sync", v).apply() }

    var museRelayStatus: String
        get() = str("muse_relay_status", "")
        set(v) { sp.edit().putString("muse_relay_status", v.take(80)).apply() }

    /** 已删除的内置插件编号：删了重启不复活（必要插件不在此列，根本删不掉）。 */
    fun removedPlugins(): Set<String> =
        str("plugins_removed", "").split(",").filter { it.isNotBlank() }.toSet()
    fun setPluginRemoved(id: String, removed: Boolean) {
        val s = removedPlugins().toMutableSet()
        if (removed) s += id else s -= id
        sp.edit().putString("plugins_removed", s.joinToString(",")).apply()
    }

    /** 插件开关持久化：用户关掉的重启仍关，不被默认启用冲掉。 */
    fun pluginDisabled(): Set<String> =
        str("plugins_disabled", "").split(",").filter { it.isNotBlank() }.toSet()
    fun setPluginDisabled(id: String, disabled: Boolean) {
        val s = pluginDisabled().toMutableSet()
        if (disabled) s += id else s -= id
        sp.edit().putString("plugins_disabled", s.joinToString(",")).apply()
    }

    /** 旧版自加插件原始 JSON，只用于一次性转成代码插件，之后清空不再读。 */
    fun legacyPluginsJson(): String = str("plugins_custom", "[]")
    fun clearLegacyPlugins() {
        sp.edit().remove("plugins_custom").apply()
    }

    /** 用户代码插件（真 JS 代码），JSON 存本机；开关/删除状态另存，不复活。 */
    fun codePluginsJson(): String = str("plugins_code", "[]")
    fun saveCodePluginsJson(json: String) {
        sp.edit().putString("plugins_code", json).apply()
    }

    /** 旧插件转代码的一次性提示，界面显示后清掉。 */
    var scriptMigrationNotice: String
        get() = str("plugins_migration_notice", "")
        set(v) { sp.edit().putString("plugins_migration_notice", v.take(200)).apply() }

    /**
     * 模型工具调用自动判断，没有手动开关：
     * 已知纯聊天模型自动关、已知支持自动开、未知模型先带工具试，
     * 接口报错说不支持就自动关并记住（按接口地址+模型记），下次不再试错。
     */
    fun modelToolsAuto(): Boolean {
        // 清掉旧版手动开关残留，避免以后误读
        if (sp.contains("model_tools")) sp.edit().remove("model_tools").apply()
        return modelToolVerdict() != ModelToolSupport.Verdict.UNSUPPORTED
    }

    /** 当前请求模型的工具判定；实测能力优先于模型名猜测。
     *  临时语音模型不借用主模型的检测/学习结果。 */
    fun modelToolVerdict(modelOverride: String = ""): ModelToolSupport.Verdict {
        if (modelOverride.isNotBlank())
            return ModelToolSupport.verdict(modelOverride, null)
        return when (currentCapabilities().tools) {
            ModelCapabilities.YES -> ModelToolSupport.Verdict.SUPPORTED
            ModelCapabilities.NO -> ModelToolSupport.Verdict.UNSUPPORTED
            else -> ModelToolSupport.verdict(model, learnedToolSupport())
        }
    }

    private fun toolSupportKey(): String {
        // 用摘要（SHA-256）做键，避免短哈希撞车把 A 模型的学习结果用到 B 模型
        val raw = baseUrl.trim().lowercase() + "|" + model.trim().lowercase()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return "tool_support_" + digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    /** 学到的结果：true=支持，false=不支持，null=还没学到。 */
    fun learnedToolSupport(): Boolean? {
        val k = toolSupportKey()
        return if (sp.contains(k)) runCatching { sp.getBoolean(k, false) }.getOrNull()
        else null
    }

    fun learnToolSupport(supported: Boolean) {
        // 值没变不写盘：流式每成功一次都 apply() 是白写整个 SP 文件
        if (runCatching { sp.getBoolean(toolSupportKey(), !supported) }
                .getOrDefault(!supported) == supported) return
        sp.edit().putBoolean(toolSupportKey(), supported).apply()
    }

    fun loadNodeInbox(): JSONArray = try {
        JSONArray(str("node_inbox", "[]"))
    } catch (_: Exception) { JSONArray() }
    fun saveNodeInbox(arr: JSONArray) {
        val trimmed = JSONArray()
        val start = maxOf(0, arr.length() - 100)
        for (i in start until arr.length()) trimmed.put(arr.opt(i))
        val raw = trimmed.toString()
        if (raw != str("node_inbox", "[]")) {
            sp.edit().putString("node_inbox", raw).apply()
        }
    }

    fun loadPcQueue(): JSONArray = try {
        JSONArray(str("pc_queue", "[]"))
    } catch (_: Exception) { JSONArray() }
    fun savePcQueue(arr: JSONArray) {
        val trimmed = JSONArray()
        val start = maxOf(0, arr.length() - 100)
        for (i in start until arr.length()) trimmed.put(arr.opt(i))
        val raw = trimmed.toString()
        if (raw != str("pc_queue", "[]")) {
            sp.edit().putString("pc_queue", raw).apply()
        }
    }

    fun loadNodeTasks(): List<String> = try {
        val a = JSONArray(str("node_tasks", "[]"))
        (0 until a.length()).mapNotNull { a.opt(it) as? String }
    } catch (_: Exception) { emptyList() }
    fun saveNodeTasks(list: List<String>) {
        sp.edit().putString("node_tasks",
            JSONArray(list.takeLast(50)).toString()).apply()
    }

    fun loadFavorites(): List<String> = try {
        val a = JSONArray(str("favorites", "[]"))
        (0 until a.length()).mapNotNull { a.opt(it) as? String }
            .filter { it.isNotBlank() }
    } catch (_: Exception) { emptyList() }

    fun saveFavorites(list: List<String>) {
        sp.edit().putString("favorites",
            JSONArray(list.takeLast(200)).toString()).apply()
    }

    fun loadShortcuts(): List<SidebarShortcut> = try {
        val a = JSONArray(str("sidebar_shortcuts", "[]"))
        val out = mutableListOf<SidebarShortcut>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val id = o.optString("id").trim(); val title = o.optString("title").trim()
            val kind = o.optString("kind").trim(); val target = o.optString("target").trim()
            if (id.isEmpty() || title.isEmpty() || target.isEmpty() ||
                kind !in setOf("app", "script", "command")) continue
            out += SidebarShortcut(id.take(80), title.take(24), kind,
                target.take(300), o.optString("arg").trim().take(500))
        }
        out.distinctBy { it.id }.take(24)
    } catch (_: Exception) { emptyList() }

    fun saveShortcuts(list: List<SidebarShortcut>) {
        val a = JSONArray()
        list.distinctBy { it.id }.take(24).forEach { x ->
            a.put(JSONObject().put("id", x.id).put("title", x.title)
                .put("kind", x.kind).put("target", x.target).put("arg", x.arg))
        }
        sp.edit().putString("sidebar_shortcuts", a.toString()).apply()
    }

    fun loadConnectedApps(): List<ConnectedApp> = try {
        val a = JSONArray(str("connected_apps", "[]"))
        val out = mutableListOf<ConnectedApp>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val pkg = o.optString("pkg").trim(); val label = o.optString("label").trim()
            val level = o.optString("level").trim()
            if (pkg.isEmpty() || label.isEmpty() ||
                level !in setOf("open", "window", "operate")) continue
            out += ConnectedApp(pkg.take(160), label.take(40), level)
        }
        out.distinctBy { it.pkg }.take(60)
    } catch (_: Exception) { emptyList() }

    fun saveConnectedApps(list: List<ConnectedApp>) {
        val a = JSONArray()
        list.distinctBy { it.pkg }.take(60).forEach { x ->
            a.put(JSONObject().put("pkg", x.pkg).put("label", x.label)
                .put("level", x.level))
        }
        sp.edit().putString("connected_apps", a.toString()).apply()
    }

    fun connectedApp(pkg: String): ConnectedApp? =
        loadConnectedApps().firstOrNull { it.pkg == pkg }

    // ---- 恢复门闩（RestoreGate）给界面层的入口 ----
    // 界面恢复流程：下载/解密前 beginRestore() 抢门闩（null=
    // 已有恢复在跑，明说不并发），importBackup 后 endRestore(令牌)；
    // 发送消息前记 restoreEpoch()，回复落盘前 canWriteAfterRestore
    // 查代次，恢复过就丢弃旧回复不盖恢复后的历史。importBackup
    // 内部也会开门闩，同线程重入安全，界面不接也不会裸奔。
    fun beginRestore(): Long? = RestoreGate.beginRestore()
    fun endRestore(token: Long) = RestoreGate.endRestore(token)
    fun restoreEpoch(): Long = RestoreGate.capture()
    fun isRestoring(): Boolean = RestoreGate.isRestoring
    fun canWriteAfterRestore(capturedEpoch: Long): Boolean =
        RestoreGate.check(capturedEpoch)

    fun saveHistory(list: List<Msg>) {
        // 恢复中（非恢复线程）的保存直接丢弃：旧界面的历史
        // 不许盖掉正在恢复的数据
        if (!RestoreGate.canWrite()) return
        // 整段加锁：主界面/唤醒窗/工具回调并发存历史时串行落盘，不互相覆盖
        synchronized(dataLock) { saveHistoryLocked(list) }
    }

    /**
     * 带代次保存：发送时记的 epoch 与现在对不上（期间恢复过）
     * 就丢弃并返回 false，旧回复不盖恢复后的历史。
     */
    fun saveHistory(list: List<Msg>, capturedEpoch: Long): Boolean {
        if (!RestoreGate.check(capturedEpoch)) return false
        synchronized(dataLock) { saveHistoryLocked(list) }
        return true
    }

    private fun saveHistoryLocked(list: List<Msg>) {
        try {
            val clean = cleanMsgs(list)
            // 界面多处重复保存同一份消息：没变就不再整串序列化+同步对话页
            synchronized(dataLock) {
                if (cachedHistory == clean && cachedChatPages != null) return
            }
            val raw = msgsToJson(clean).toString()
            sp.edit().putString("history", raw).apply()
            synchronized(dataLock) {
                cachedHistoryRaw = raw; cachedHistory = clean
            }
            syncCurrentChatPage(clean)
            val usable = runCatching { appCtx.filesDir.usableSpace }
                .getOrDefault(Long.MAX_VALUE)
            if (usable in 1 until 2_000_000L) {
                saveErrorState = "存储空间快满了（剩不到 2MB），" +
                    "新对话可能存不上。先清出空间再继续聊。"
            } else if (saveErrorState.isNotEmpty() &&
                usable >= 10_000_000L) {
                // 空间恢复且这次保存走通，旧失败提示作废
                saveErrorState = ""
            }
        } catch (e: Exception) {
            noteSaveFailure(appCtx.filesDir, 0, e)
        }
    }

    /** 写 history 镜像并同步缓存，切页后缓存不许还停在上一页。 */
    private fun writeHistoryMirror(msgs: List<Msg>) {
        val clean = cleanMsgs(msgs)
        val raw = msgsToJson(clean).toString()
        sp.edit().putString("history", raw).apply()
        synchronized(dataLock) {
            cachedHistoryRaw = raw; cachedHistory = clean
        }
    }

    // ---- 对话页：侧边栏一页一条；当前页镜像 history，旧路径零改动 ----
    // 存盘拆 per-page 文件（filesDir/chat_pages/page_<id>.json +
    // index.json 名册）：改哪页只写哪页 + 小名册，不再每次保存把
    // 全部页整串序列化塞 SharedPreferences。落盘走 IO 线程异步，
    // cache 同步更新，save 后立刻 load 读到的就是新数据；文件
    // 写盘一律临时文件 + fsync + 原子改名，失败不毁旧文件。
    // 旧版 chat_pages 整串只在真旧数据（schema 0）时迁移读一次，
    // per-page 写成功后删除，不留复活入口。名册日志
    // （chat_index_journal，SP commit）是删页/改名/切页的提交点。

    var currentChatId: Long
        get() = long("chat_current", 0L)
        set(v) { sp.edit().putLong("chat_current", v).apply() }

    private fun chatPagesDir(): File =
        File(appCtx.filesDir, "chat_pages")
    private fun chatPageFile(id: Long): File =
        File(chatPagesDir(), "page_" + id + ".json")
    private fun chatIndexFile(): File =
        File(chatPagesDir(), "index.json")

    private fun chatPageToJson(pg: ChatPage): JSONObject =
        JSONObject().put("id", pg.id).put("title", pg.title.take(100))
            .put("updated", pg.updatedAt).put("renamed", pg.renamed)
            .put("msgs", msgsToJson(
                cleanMsgs(pg.msgs).takeLast(MAX_CHAT_PAGE_MSGS)))

    private fun chatPagesToJson(list: List<ChatPage>): JSONArray {
        val a = JSONArray()
        list.forEach { a.put(chatPageToJson(it)) }
        return a
    }

    private fun parseChatPageObj(o: JSONObject): ChatPage? {
        val id = o.optLong("id")
        if (id == 0L) return null
        val arr = o.optJSONArray("msgs") ?: JSONArray()
        val ms = mutableListOf<Msg>()
        for (j in 0 until arr.length()) {
            val m = arr.optJSONObject(j) ?: continue
            msgFromJson(m)?.let { ms += it }
        }
        return ChatPage(
            id,
            (o.opt("title") as? String)?.trim()?.take(100) ?: "",
            o.optLong("updated"),
            cleanMsgs(ms).takeLast(MAX_CHAT_PAGE_MSGS),
            o.optBoolean("renamed", false)
        )
    }

    /** 旧版整串 chat_pages 解析（迁移/备份兼容用）。 */
    private fun parseChatPages(raw: String): List<ChatPage> = try {
        val a = JSONArray(raw)
        val out = mutableListOf<ChatPage>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            parseChatPageObj(o)?.let { out += it }
        }
        out.distinctBy { it.id }
            .sortedByDescending { it.updatedAt }.take(MAX_CHAT_PAGES)
    } catch (_: Exception) {
        stashBadRaw("chat_pages", raw)
        emptyList()
    }

    /** 读一页文件；坏了改名 .bad 留底待找回，不让坏页拖垮全部。 */
    private fun readChatPageFile(f: File, expectId: Long): ChatPage? {
        if (!f.isFile) return null
        val page = try {
            if (f.length() > 16_000_000L) null
            else parseChatPageObj(JSONObject(f.readText(Charsets.UTF_8)))
                ?.takeIf { expectId == 0L || it.id == expectId }
        } catch (_: Exception) { null }
        if (page == null) {
            runCatching {
                val bad = File(f.parentFile, f.name + ".bad")
                if (bad.exists()) bad.delete()
                f.renameTo(bad)
            }
        }
        return page
    }

    /**
     * 从 per-page 文件读全部页，返回（页列表，名册里的当前页 id）；
     * 完全没有文件返回 null（走旧整串迁移）。名册坏了改名留底，
     * 改扫目录里的页文件恢复；名册在但页文件缺失/损坏只丢那页。
     * 调用方持 chatFileLock。
     */
    private fun readChatPagesFromFiles(): Pair<List<ChatPage>, Long>? {
        val dir = chatPagesDir()
        if (!dir.isDirectory) return null
        val index = chatIndexFile()
        if (index.isFile) {
            val parsed = try {
                val o = JSONObject(index.readText(Charsets.UTF_8))
                val idsArr = o.optJSONArray("ids") ?: JSONArray()
                val ids = mutableListOf<Long>()
                for (i in 0 until idsArr.length()) {
                    val id = idsArr.optLong(i)
                    if (id != 0L && id !in ids) ids += id
                }
                ids to o.optLong("current", 0L)
            } catch (_: Exception) { null }
            if (parsed != null) {
                val pages = parsed.first.mapNotNull { id ->
                    readChatPageFile(chatPageFile(id), id)
                }.sortedByDescending { it.updatedAt }
                    .take(MAX_CHAT_PAGES)
                return pages to parsed.second
            }
            runCatching {
                val bad = File(dir, "index.json.bad")
                if (bad.exists()) bad.delete()
                index.renameTo(bad)
            }
        }
        // 没名册（或名册坏了）：扫页文件恢复，不整份陪葬
        val files = dir.listFiles { f ->
            f.name.matches(Regex("page_-?\\d+\\.json"))
        } ?: return null
        if (files.isEmpty()) return null
        val pages = files.mapNotNull { f ->
            val id = f.name.removePrefix("page_")
                .removeSuffix(".json").toLongOrNull() ?: 0L
            readChatPageFile(f, id)
        }.distinctBy { it.id }
            .sortedByDescending { it.updatedAt }.take(MAX_CHAT_PAGES)
        return if (pages.isEmpty()) null else pages to 0L
    }

    /**
     * 把变动页 + 名册写盘（同步，调用方持 chatFileLock）：
     * 先写变动页文件、再写名册（名册是提交点）、最后删名册外
     * 的孤儿页文件（删页/裁页/崩溃残留）。任一步失败返回 false，
     * 已原子替换的页文件是完整新内容，旧名册仍指向可读的页。
     */
    private fun writeChatPagesFilesLocked(
        keptIds: List<Long>, changed: List<ChatPage>, cur: Long
    ): Boolean {
        for (pg in changed) {
            val ok = atomicWriteFile(chatPageFile(pg.id),
                chatPageToJson(pg).toString().toByteArray(Charsets.UTF_8))
            if (!ok) {
                // 写失败的页记 dirty，下次 persist 强制重写
                synchronized(dirtyChatPages) {
                    changed.forEach { dirtyChatPages[it.id] = it }
                }
                chatIndexDirty = true
                return false
            }
        }
        val indexObj = JSONObject()
            .put("schemaVersion", CURRENT_SCHEMA_VERSION)
            .put("current", cur)
            .put("ids", JSONArray().apply { keptIds.forEach { put(it) } })
        if (!atomicWriteFile(chatIndexFile(),
                indexObj.toString().toByteArray(Charsets.UTF_8))) {
            synchronized(dirtyChatPages) {
                changed.forEach { dirtyChatPages[it.id] = it }
            }
            chatIndexDirty = true
            return false
        }
        val keep = keptIds.toSet()
        chatPagesDir().listFiles { f ->
            f.name.matches(Regex("page_-?\\d+\\.json"))
        }?.forEach { f ->
            val id = f.name.removePrefix("page_")
                .removeSuffix(".json").toLongOrNull()
            if (id == null || id !in keep) f.delete()
        }
        synchronized(dirtyChatPages) {
            // 已写成功的 dirty 清掉；不在名册里的（删页）也清掉，
            // 孤儿文件上面已删，不许下次又把删掉的页写回来
            dirtyChatPages.keys.retainAll(keptIds.toSet())
            changed.forEach { pg ->
                if (dirtyChatPages[pg.id] == pg)
                    dirtyChatPages.remove(pg.id)
            }
        }
        chatIndexDirty = false
        // per-page 文件已是权威：旧整串 chat_pages 删除，
        // 以后页文件缺失/损坏也不许旧整串复活出已删对话
        if (sp.contains("chat_pages"))
            sp.edit().remove("chat_pages").commit()
        stampSchemaVersion()
        return true
    }

    /** 异步落盘排队：代次对不上（导入已同步写过）就作废不写。 */
    private fun enqueueChatPagesWrite(
        kept: List<ChatPage>, changed: List<ChatPage>, cur: Long
    ) {
        val gen = chatIoGeneration.get()
        val keptIds = kept.map { it.id }
        synchronized(dirtyChatPages) {
            changed.forEach { dirtyChatPages[it.id] = it }
        }
        chatIndexDirty = true
        pendingChatWrites.incrementAndGet()
        chatIo.execute {
            try {
                if (gen != chatIoGeneration.get()) return@execute
                synchronized(chatFileLock) {
                    if (gen != chatIoGeneration.get()) return@execute
                    try {
                        writeChatPagesFilesLocked(keptIds, changed, cur)
                    } catch (e: Exception) {
                        noteSaveFailure(chatPagesDir(), 0, e)
                    }
                }
            } finally {
                pendingChatWrites.decrementAndGet()
            }
        }
    }

    /** 导入备份同步写全部页文件，并作废之前排队的异步写。 */
    private fun writeChatPagesSync(
        pages: List<ChatPage>, cur: Long
    ): Boolean {
        chatIoGeneration.incrementAndGet()
        return synchronized(chatFileLock) {
            writeChatPagesFilesLocked(pages.map { it.id }, pages, cur)
        }
    }

    /**
     * 落盘对话页：去重、按最近排序封顶；空页只留当前页，不堆空壳。
     * cache 同步换新（save 后 load 一致），文件异步只写变动页
     * （与上次 cache 对比：新增/改动写文件，消失的删文件）。
     */
    private fun persistChatPages(list: List<ChatPage>): List<ChatPage> =
        synchronized(dataLock) {
            val cur = currentChatId
            var kept = list.distinctBy { it.id }
                .filter { it.msgs.isNotEmpty() || it.id == cur }
                .sortedByDescending { it.updatedAt }.take(MAX_CHAT_PAGES)
            // 总量超预算：从最旧的非当前页开始裁最旧消息，当前页不动
            var totalChars = kept.sumOf { pg ->
                pg.msgs.sumOf { it.text.length + it.trace.length } }
            if (totalChars > MAX_CHAT_TOTAL_CHARS) {
                kept = kept.map { pg ->
                    if (pg.id == cur || totalChars <= MAX_CHAT_TOTAL_CHARS) pg
                    else {
                        var msgs = pg.msgs
                        while (msgs.isNotEmpty() &&
                            totalChars > MAX_CHAT_TOTAL_CHARS) {
                            totalChars -= msgs.first().text.length +
                                msgs.first().trace.length
                            msgs = msgs.drop(1)
                        }
                        pg.copy(msgs = msgs)
                    }
                }.filter { it.msgs.isNotEmpty() || it.id == cur }
            }
            val prevById = cachedChatPages?.associateBy { it.id }
            val dirtyIds = synchronized(dirtyChatPages) {
                dirtyChatPages.keys.toSet()
            }
            // 上次没写成功的 dirty 页哪怕 cache 没变也必须重写
            val changed = if (prevById == null) kept
                else kept.filter {
                    prevById[it.id] != it || it.id in dirtyIds
                }
            cachedChatPages = kept
            // 名册日志 commit：删页/新页/改名/切页在进程被杀后
            // 也以它为准；纯消息变化名册没变，不重复 commit
            val journal = JSONObject()
                .put("ids", JSONArray().apply { kept.forEach { put(it.id) } })
                .put("current", cur)
                .put("titles", JSONObject().apply {
                    kept.forEach { pg ->
                        put(pg.id.toString(), JSONObject()
                            .put("t", pg.title).put("r", pg.renamed))
                    }
                }).toString()
            if (journal != lastChatJournal) {
                val ok = sp.edit().putLong("chat_current", cur)
                    .putString("chat_index_journal", journal).commit()
                if (ok) lastChatJournal = journal
                else saveErrorState =
                    "对话列表保存失败，删页/改名可能没存上。检查存储后重试。"
            } else {
                sp.edit().putLong("chat_current", cur).apply()
            }
            enqueueChatPagesWrite(kept, changed, cur)
            kept
        }

    /** 按名册日志组装页列表：日志 ids 顺序/标题为准，页内容
     *  取文件（或 dirty/cache），日志里有但文件没有的当前页
     *  用 history 镜像补，其余缺失页跳过。无日志返回 null。 */
    private fun applyChatJournal(
        filePages: List<ChatPage>?
    ): List<ChatPage>? {
        val raw = str("chat_index_journal", "")
        if (raw.isBlank()) return null
        lastChatJournal = raw
        return try {
            val o = JSONObject(raw)
            val idsArr = o.optJSONArray("ids") ?: return null
            val titles = o.optJSONObject("titles") ?: JSONObject()
            val byId = (filePages ?: emptyList()).associateBy { it.id }
            val dirty = synchronized(dirtyChatPages) {
                dirtyChatPages.toMap()
            }
            val cur = o.optLong("current", 0L)
            val out = mutableListOf<ChatPage>()
            for (i in 0 until idsArr.length()) {
                val id = idsArr.optLong(i)
                if (id == 0L || out.any { it.id == id }) continue
                val base = dirty[id] ?: byId[id] ?: if (id == cur) {
                    ChatPage(id, "", System.currentTimeMillis(),
                        loadHistory())
                } else continue
                val tObj = titles.optJSONObject(id.toString())
                out += if (tObj != null) base.copy(
                    title = tObj.optString("t", base.title).take(100),
                    renamed = tObj.optBoolean("r", base.renamed))
                else base
            }
            if (cur != 0L && out.any { it.id == cur } &&
                currentChatId != cur) {
                // 日志的当前页是 commit 过的，以它为准
                sp.edit().putLong("chat_current", cur).apply()
            }
            out.sortedByDescending { it.updatedAt }
                .take(MAX_CHAT_PAGES).ifEmpty { null }
        } catch (_: Exception) { null }
    }

    /**
     * 读对话页列表（最近在前）。顺序：cache → per-page 文件 →
     * 旧整串 chat_pages 迁移 → 旧 history 迁成第一页。
     * 当前页 id 无效就落到最近一页并同步 history 镜像。
     */
    fun loadChatPages(): List<ChatPage> = synchronized(dataLock) {
        val hit = cachedChatPages
        if (!hit.isNullOrEmpty()) {
            if (hit.any { it.id == currentChatId }) return@synchronized hit
            currentChatId = hit.first().id
            writeHistoryMirror(hit.first().msgs)
            return@synchronized hit
        }
        val fromFiles = synchronized(chatFileLock) {
            readChatPagesFromFiles()
        }
        // 名册日志优先于页文件目录：日志里没有的页是已删的，
        // 旧页文件还在也不复活；日志标题覆盖文件里的旧标题
        val journalPages = applyChatJournal(fromFiles?.first)
        if (journalPages != null && journalPages.isNotEmpty()) {
            val pages = journalPages
            cachedChatPages = pages
            val want = currentChatId.takeIf { id ->
                pages.any { it.id == id }
            } ?: pages.first().id
            if (want != currentChatId) {
                currentChatId = want
                writeHistoryMirror(pages.first { it.id == want }.msgs)
            }
            stampSchemaVersion()
            if (pendingChatWrites.get() == 0) {
                // 按日志重写名册清孤儿；dirty 页一并补写
                val dirty = synchronized(dirtyChatPages) {
                    dirtyChatPages.values.filter { d ->
                        pages.any { it.id == d.id }
                    }
                }
                enqueueChatPagesWrite(pages, dirty, want)
            }
            return@synchronized pages
        }
        if (fromFiles != null && fromFiles.first.isEmpty() &&
            chatIndexFile().isFile) {
            // 名册在但页文件全没了：已删/损坏就是没了，
            // 绝不回头读旧整串 chat_pages 把旧对话复活；
            // 只用 history 镜像保住当前页
            val hist = loadHistory()
            val page = ChatPage(
                id = maxOf(System.currentTimeMillis(), 1L),
                title = "", updatedAt = System.currentTimeMillis(),
                msgs = hist)
            currentChatId = page.id
            cachedChatPages = null
            return@synchronized persistChatPages(listOf(page))
        }
        if (fromFiles != null && fromFiles.first.isNotEmpty()) {
            val pages = fromFiles.first
            cachedChatPages = pages
            val cur = currentChatId
            val want = when {
                pages.any { it.id == cur } -> cur
                pages.any { it.id == fromFiles.second } -> fromFiles.second
                else -> pages.first().id
            }
            if (want != cur) {
                currentChatId = want
                writeHistoryMirror(pages.first { it.id == want }.msgs)
            }
            stampSchemaVersion()
            // 异步重写名册 + 清孤儿文件（名册恢复/删页残留）；
            // 有异步写排队时跳过，那个写本身就会更新名册清孤儿
            if (pendingChatWrites.get() == 0) {
                enqueueChatPagesWrite(pages, emptyList(), want)
            }
            return@synchronized pages
        }
        // 已迁移到 per-page（schema>=1）后旧整串只是残留，
        // 不再拿它迁移复活；只有真旧数据（schema 0）才读
        val raw = if (int("schema_version", 0) >= CURRENT_SCHEMA_VERSION)
            "" else str("chat_pages", "")
        val legacy = if (raw.isBlank()) emptyList()
            else parseChatPages(raw)
        if (legacy.isNotEmpty()) {
            // 旧整串迁移：cache 置空让 persist 把全部页写成文件；
            // 写成功后旧整串删除，不留复活入口
            if (legacy.none { it.id == currentChatId }) {
                currentChatId = legacy.first().id
                writeHistoryMirror(legacy.first().msgs)
            }
            cachedChatPages = null
            return@synchronized persistChatPages(legacy)
        }
        val hist = loadHistory()
        val page = ChatPage(
            id = maxOf(System.currentTimeMillis(), 1L),
            title = "", updatedAt = System.currentTimeMillis(),
            msgs = hist)
        currentChatId = page.id
        cachedChatPages = null
        persistChatPages(listOf(page))
    }

    /** history 保存时同步当前页：消息/时间/自动标题一起更新。 */
    private fun syncCurrentChatPage(clean: List<Msg>) {
        val pages = loadChatPages()
        val curId = currentChatId
        // 当前页消息没变就不重写（只差 updatedAt 不值得落盘）
        val cur = pages.firstOrNull { it.id == curId }
        if (cur != null && cur.msgs == clean.takeLast(MAX_CHAT_PAGE_MSGS)) return
        val now = System.currentTimeMillis()
        val updated = pages.map { pg ->
            if (pg.id != curId) pg else pg.copy(
                msgs = clean.takeLast(MAX_CHAT_PAGE_MSGS),
                updatedAt = now,
                title = if (pg.renamed) pg.title else "")
        }
        persistChatPages(updated)
    }

    /** 开新对话页：旧页留在列表里，新页成为当前页，history 清空。 */
    fun newChatPage(): ChatPage = synchronized(dataLock) {
        val pages = loadChatPages()
        val page = ChatPage(
            id = maxOf(System.currentTimeMillis(),
                (pages.maxOfOrNull { it.id } ?: 0L) + 1L),
            title = "", updatedAt = System.currentTimeMillis(),
            msgs = emptyList())
        currentChatId = page.id
        writeHistoryMirror(emptyList())
        persistChatPages(listOf(page) + pages)
        page
    }

    /** 切到某页：当前页 id 和 history 一起换，返回该页消息；页不存在返回 null。 */
    fun switchChatPage(id: Long): List<Msg>? = synchronized(dataLock) {
        val page = loadChatPages().firstOrNull { it.id == id }
            ?: return@synchronized null
        currentChatId = page.id
        writeHistoryMirror(page.msgs)
        page.msgs
    }

    /**
     * 删一页，返回（剩余列表，当前页）。删的是当前页就切到最近的
     * 另一页；一页不剩就开一页空的，界面永远有当前页。
     * 被删页的文件随 persist 的名册更新一并清掉。
     */
    fun deleteChatPage(id: Long): Pair<List<ChatPage>, ChatPage> =
        synchronized(dataLock) {
            val pages = loadChatPages().filter { it.id != id }
            if (id != currentChatId && pages.isNotEmpty()) {
                return@synchronized persistChatPages(pages) to
                    pages.first { it.id == currentChatId }
            }
            val next = pages.firstOrNull() ?: ChatPage(
                id = maxOf(System.currentTimeMillis(), 1L), title = "",
                updatedAt = System.currentTimeMillis(), msgs = emptyList())
            currentChatId = next.id
            writeHistoryMirror(next.msgs)
            persistChatPages(listOf(next) + pages) to next
        }

    /** 重命名一页（空名当没改）；改完标题不再被首句自动覆盖。 */
    fun renameChatPage(id: Long, title: String): List<ChatPage> =
        synchronized(dataLock) {
            val clean = title.replace(Regex("\\s+"), " ").trim().take(40)
            val pages = loadChatPages()
            if (clean.isEmpty()) return@synchronized pages
            persistChatPages(pages.map { pg ->
                if (pg.id == id) pg.copy(title = clean, renamed = true)
                else pg
            })
        }

    fun loadHistory(): List<Msg> {
        val raw = str("history", "[]")
        synchronized(dataLock) {
            val hit = cachedHistory
            if (hit != null && raw == cachedHistoryRaw) return hit
        }
        val parsed = parseHistory(raw)
        synchronized(dataLock) {
            cachedHistoryRaw = raw; cachedHistory = parsed
        }
        return parsed
    }

    private fun parseHistory(raw: String): List<Msg> = try {
        val a = JSONArray(raw)
        val out = mutableListOf<Msg>()
        // 一条坏了只跳过一条，不让整段历史陪葬（下次保存还会把空列表写回去永久丢）
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            msgFromJson(o)?.let { out += it }
        }
        cleanMsgs(out)
    } catch (_: Exception) {
        stashBadRaw("history", raw)
        emptyList()
    }

    fun saveWorkPages(list: List<WorkPage>) {
        // 恢复中不写工作页，同 saveHistory 门闩
        if (!RestoreGate.canWrite()) return
        try {
            synchronized(dataLock) {
                if (cachedWorkPages == list) return
            }
            val a = JSONArray()
            // 工作页最新在前，封顶取前 20；同 id 只留一份
            list.distinctBy { it.id }.take(MAX_WORK_PAGES).forEach { p ->
                a.put(
                    JSONObject().put("id", p.id)
                        .put("title", p.title.trim().take(100).ifEmpty { "工作页" })
                        .put("created", p.createdAtText().take(50))
                        .put("createdMs", if (p.createdAtMs > 0L)
                            p.createdAtMs
                            else parseWorkCreatedAtMs(p.createdAt))
                        .put(
                            "context",
                            msgsToJson(cleanMsgs(p.context).takeLast(MAX_WORK_CONTEXT))
                        )
                )
            }
            val raw = a.toString()
            sp.edit().putString("work_pages", raw).apply()
            synchronized(dataLock) {
                cachedWorkRaw = raw
                cachedWorkPages = list.distinctBy { it.id }.take(MAX_WORK_PAGES)
            }
        } catch (_: Exception) { }
    }

    fun loadWorkPages(): List<WorkPage> {
        val raw = str("work_pages", "[]")
        synchronized(dataLock) {
            val hit = cachedWorkPages
            if (hit != null && raw == cachedWorkRaw) return hit
        }
        val parsed = parseWorkPages(raw)
        synchronized(dataLock) {
            cachedWorkRaw = raw; cachedWorkPages = parsed
        }
        return parsed
    }

    private fun parseWorkPages(raw: String): List<WorkPage> = try {
        val a = JSONArray(raw)
        val out = mutableListOf<WorkPage>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val ctxArr = o.optJSONArray("context") ?: JSONArray()
            val ctx = mutableListOf<Msg>()
            for (j in 0 until ctxArr.length()) {
                val m = ctxArr.optJSONObject(j) ?: continue
                msgFromJson(m)?.let { ctx += it }
            }
            val (createdText, createdMs) =
                workCreatedPair(o.opt("created"), o.optLong("createdMs"))
            out += WorkPage(
                o.optLong("id"),
                (o.opt("title") as? String)?.trim()?.take(100)?.ifEmpty { "工作页" }
                    ?: "工作页",
                createdText,
                cleanMsgs(ctx).takeLast(MAX_WORK_CONTEXT),
                createdMs
            )
        }
        out.distinctBy { it.id }.take(MAX_WORK_PAGES)
    } catch (_: Exception) {
        stashBadRaw("work_pages", raw)
        emptyList()
    }

    /**
     * 任务日志存 filesDir/task_log.jsonl（一行一条 {"t":...}），
     * 不再塞 SharedPreferences 整串。内存里仍只留最近 100 条
     * （TaskLog 上限），文件靠增量追加攒历史，超过 256KB 轮转到
     * task_log.1.jsonl（只留一份旧的），总占用封顶约 512KB。
     * API 不变：save 传全量快照、load 返回最近 100 条。
     * [replace]=true 整份换掉（备份导入用），不走增量。
     */
    fun saveTaskLog(list: List<String>, replace: Boolean = false): Boolean {
        return try {
            val clean = list.filter { it.isNotBlank() }
                .map { LogRedact.redact(it).take(500) }.takeLast(100)
            synchronized(taskLogLock) {
                val cur = taskLogFile()
                val old = taskLogRotatedFile()
                if (clean.isEmpty()) {
                    // 清空连轮转旧文件和旧版 sp 一起清，不许复活
                    runCatching { cur.delete() }
                    runCatching { old.delete() }
                    sp.edit().remove("task_log").apply()
                    lastTaskLogSnapshot = emptyList()
                    return true
                }
                val last = lastTaskLogSnapshot
                if (replace || last == null) {
                    if (replace) runCatching { old.delete() }
                    val ok = atomicWriteFile(cur, taskLogLines(clean)
                        .toByteArray(Charsets.UTF_8))
                    if (ok) lastTaskLogSnapshot = clean
                    return ok
                }
                // 增量：快照 = (上次快照 + 新条目) 截尾 100，
                // 上次后缀与本次前缀的最大重叠之后就是新条目
                var overlap = minOf(last.size, clean.size)
                while (overlap > 0 &&
                    last.takeLast(overlap) != clean.take(overlap))
                    overlap--
                val fresh = clean.drop(overlap)
                lastTaskLogSnapshot = clean
                if (fresh.isEmpty()) return true
                if (cur.length() > TASK_LOG_MAX_BYTES)
                    rotateTaskLogLocked()
                FileOutputStream(cur, true).use { out ->
                    out.write(taskLogLines(fresh)
                        .toByteArray(Charsets.UTF_8))
                    out.flush()
                    runCatching { out.fd.sync() }
                }
                if (cur.length() > TASK_LOG_MAX_BYTES)
                    rotateTaskLogLocked()
            }
            true
        } catch (_: Exception) { false }
    }

    fun loadTaskLog(): List<String> = try {
        synchronized(taskLogLock) {
            val out = mutableListOf<String>()
            listOf(taskLogRotatedFile(), taskLogFile()).forEach { f ->
                if (f.isFile) {
                    f.readLines(Charsets.UTF_8).forEach { line ->
                        val t = runCatching {
                            JSONObject(line).opt("t") as? String
                        }.getOrNull() ?: line.trim()
                            .takeIf { it.isNotEmpty() && !it.startsWith("{") }
                        if (!t.isNullOrBlank()) out += LogRedact.redact(t).take(500)
                    }
                }
            }
            if (out.isEmpty()) {
                // 旧版 SharedPreferences 整串迁移到 jsonl，一次性
                val legacy = str("task_log", "[]")
                val a = runCatching { JSONArray(legacy) }
                    .getOrDefault(JSONArray())
                for (i in 0 until a.length()) {
                    (a.opt(i) as? String)?.takeIf { it.isNotBlank() }
                        ?.let { out += LogRedact.redact(it).take(500) }
                }
                if (out.isNotEmpty()) {
                    atomicWriteFile(taskLogFile(),
                        taskLogLines(out.takeLast(100))
                            .toByteArray(Charsets.UTF_8))
                    sp.edit().remove("task_log").apply()
                }
            } else if (sp.contains("task_log")) {
                // 文件已是权威，旧 sp 残留清掉防清空后复活
                sp.edit().remove("task_log").apply()
            }
            val result = out.takeLast(100)
            lastTaskLogSnapshot = result
            result
        }
    } catch (_: Exception) { emptyList() }

    private fun taskLogFile() = File(appCtx.filesDir, "task_log.jsonl")
    private fun taskLogRotatedFile() =
        File(appCtx.filesDir, "task_log.1.jsonl")

    private fun taskLogLines(entries: List<String>): String =
        entries.joinToString("") {
            JSONObject().put("t", it).toString() + "\n"
        }

    /** 轮转：当前文件改名 .1（旧 .1 丢弃），新日志从空文件续写。 */
    private fun rotateTaskLogLocked() {
        val cur = taskLogFile()
        val old = taskLogRotatedFile()
        runCatching { old.delete() }
        runCatching { cur.renameTo(old) }
    }

    // ---- 自动记忆：对话提取、本机存、相关时喂回、用户可看可删 ----
    /** 自动记忆开关：默认开；关了不再提取也不喂回，已记的保留可删。 */
    var autoMemory: Boolean
        get() = bool("auto_memory", true)
        set(v) {
            if (!sp.edit().putBoolean("auto_memory", v).commit())
                saveErrorState = "自动记忆开关保存失败，检查存储后重试。"
        }

    fun loadMemories(): List<MemoryItem> =
        synchronized(memoryLock) { loadMemoriesLocked() }

    private fun loadMemoriesLocked(): List<MemoryItem> = try {
        val a = JSONArray(str("memories", "[]"))
        val out = mutableListOf<MemoryItem>()
        // 一条坏了只跳过一条，不让整份记忆陪葬
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val text = o.opt("t") as? String ?: continue
            if (text.isNotBlank()) {
                out += MemoryItem(o.optLong("id"), text, o.optLong("at"))
            }
        }
        AutoMemory.cleanList(out)
    } catch (_: Exception) {
        stashBadRaw("memories", str("memories", ""))
        emptyList()
    }

    /** 保存记忆并确认落盘（commit 查结果）：延后提取队列靠它
     *  判断能不能删队列，假成功会把没记上的话也删掉。 */
    fun saveMemories(list: List<MemoryItem>): Boolean =
        synchronized(memoryLock) { saveMemoriesLocked(list) }

    private fun saveMemoriesLocked(list: List<MemoryItem>): Boolean = try {
        val a = JSONArray()
        AutoMemory.cleanList(list).forEach { m ->
            a.put(JSONObject().put("id", m.id).put("t", m.text).put("at", m.createdAt))
        }
        val ok = sp.edit().putString("memories", a.toString()).commit()
        if (!ok) saveErrorState =
            "记忆保存失败，可能没记上。检查存储后再说一次。"
        ok
    } catch (_: Exception) { false }

    // 删除墓碑：只存指纹，用户删过的记忆不被历史重扫复活
    private fun loadDeletedMemoryHashes(): MutableSet<String> = try {
        val a = JSONArray(str("memory_deleted", "[]"))
        val out = mutableSetOf<String>()
        for (i in 0 until a.length()) {
            (a.opt(i) as? String)?.takeIf { it.isNotBlank() }?.let { out += it }
        }
        out
    } catch (_: Exception) { mutableSetOf() }

    private fun saveDeletedMemoryHashes(hashes: Set<String>): Boolean = try {
        val a = JSONArray()
        hashes.toList().takeLast(300).forEach { a.put(it) }
        sp.edit().putString("memory_deleted", a.toString()).commit()
    } catch (_: Exception) { false }

    /**
     * 加入提取到的记忆并返回完整清单。
     * respectDeleted=true 是历史补提取：删过的绝不复活；
     * false 是用户刚亲口又说了一遍：以新话为准，重新记上。
     * 已有更完整的说法时不重复记；新说法更完整时替换旧的短说法。
     */
    fun addMemories(candidates: List<String>, respectDeleted: Boolean): List<MemoryItem> =
        addMemoriesChecked(candidates, respectDeleted) ?: loadMemories()

    /** 同 addMemories，但落盘失败返回 null（队列不删、稍后重试）。 */
    fun addMemoriesChecked(
        candidates: List<String>, respectDeleted: Boolean
    ): List<MemoryItem>? = synchronized(memoryLock) {
        val current = loadMemoriesLocked().toMutableList()
        val deleted = loadDeletedMemoryHashes()
        var changed = false
        var deletedChanged = false
        for (candidate in candidates) {
            val text = AutoMemory.cleanText(candidate) ?: continue
            val norm = AutoMemory.normalize(text)
            // 墓碑先查：历史重扫到删过的说法时，绝不能先删同槽位旧记忆再跳过
            val fp = AutoMemory.fingerprint(text)
            if (fp in deleted) {
                if (respectDeleted) continue
                deleted.remove(fp); deletedChanged = true
            }
            // 否定更新（我不再喝酒/戒了烟）：清掉与之矛盾的旧记忆
            val negSubject = AutoMemory.negationSubject(text)
            if (negSubject.length >= 2) {
                val stale = current.filter {
                    negSubject in it.text && it.text != text &&
                        AutoMemory.negationSubject(it.text).isEmpty()
                }
                if (stale.isNotEmpty()) { current.removeAll(stale); changed = true }
            }
            // 同槽位冲突（住址/名字/称呼/家人/生日…）新替旧，不并存喂模型
            val slot = AutoMemory.slotOf(text)
            if (slot != null) {
                val old = current.filter {
                    AutoMemory.slotOf(it.text) == slot && it.text != text
                }
                if (old.isNotEmpty()) { current.removeAll(old); changed = true }
            }
            if (current.any { AutoMemory.normalize(it.text).contains(norm) }) continue
            current.removeAll { norm.contains(AutoMemory.normalize(it.text)) }
            val nextId = maxOf(
                System.currentTimeMillis(),
                (current.maxOfOrNull { it.id } ?: 0L) + 1L
            )
            current += MemoryItem(nextId, text, System.currentTimeMillis())
            changed = true
        }
        val result = AutoMemory.cleanList(current)
        // 墓碑和记忆都要确认落盘，任一失败整批算没记上
        if (deletedChanged && !saveDeletedMemoryHashes(deleted))
            return@synchronized null
        if (changed && !saveMemoriesLocked(result))
            return@synchronized null
        result
    }

    /** 删除一条记忆（聊天历史不动），并记墓碑防历史重扫复活。 */
    fun deleteMemory(id: Long): List<MemoryItem> =
        synchronized(memoryLock) {
            val current = loadMemoriesLocked()
            val target = current.firstOrNull { it.id == id }
                ?: return@synchronized current
            val deleted = loadDeletedMemoryHashes()
            deleted += AutoMemory.fingerprint(target.text)
            // 墓碑先落盘再删记忆：顺序反了进程被杀会复活
            if (!saveDeletedMemoryHashes(deleted)) {
                saveErrorState = "删除记忆失败，未删除。检查存储后重试。"
                return@synchronized current
            }
            val result = current.filter { it.id != id }
            if (!saveMemoriesLocked(result)) {
                saveErrorState = "删除记忆失败，可能没删掉。检查存储后重试。"
                return@synchronized loadMemoriesLocked()
            }
            result
        }

    /** 清空全部记忆（聊天历史不动），全部记墓碑防复活。 */
    fun clearMemories(): List<MemoryItem> =
        synchronized(memoryLock) {
            val deleted = loadDeletedMemoryHashes()
            loadMemoriesLocked().forEach {
                deleted += AutoMemory.fingerprint(it.text)
            }
            if (!saveDeletedMemoryHashes(deleted) ||
                !saveMemoriesLocked(emptyList())) {
                saveErrorState = "清空记忆失败，可能没清掉。检查存储后重试。"
                return@synchronized loadMemoriesLocked()
            }
            emptyList()
        }

    // ---- 账号只留 GitHub：应用内能登录的就这一类 ----
    // GitHub（令牌，中转+云备份）。
    // 公开查询内置，不进账号列表。
    // 旧版本存的其它账号类型不在列表里：读不到、导不出、恢复时忽略，不报错。
    // 密钥一律 Keystore 加密存，不明文、不进日志。


    /** 账号标识格式对不对；空标识算没填，不算格式错。界面和恢复共用同一套判断。 */
    private fun accountIdValid(type: String, id: String): Boolean {
        if (id.isEmpty()) return true
        if (id.any { it.isWhitespace() }) return false
        return when (type) {
            "github" -> id.matches(Regex("[A-Za-z0-9-]+"))
            else -> false
        }
    }

    private fun sameAccountId(type: String, a: String, b: String): Boolean =
        a.equals(b, ignoreCase = true)

    /**
     * 保存账号。返回 false = 没保存（类型/格式不对或密钥加密失败），
     * 且不半写入：绝不出现新账号配旧密钥。密钥传空 = 不改已保存的，
     * 但标识换了人还留空，旧密钥不属于新账号，必须清掉逼重填。
     */
    fun saveAccount(type: String, identifier: String, server: String, secret: String?): Boolean =
        synchronized(profileLock) {
            saveAccountLocked(type, identifier, server, secret)
        }

    private fun saveAccountLocked(type: String, identifier: String, server: String, secret: String?): Boolean {
        if (type !in ACCOUNT_TYPES) return false
        val id = identifier.trim()
        if (!accountIdValid(type, id)) return false
        val cleanSecret = secret?.trim().orEmpty()
        // 先加密再动任何字段，加密失败整单不写
        val enc = if (cleanSecret.isEmpty()) null
        else SecretStore.encrypt(cleanSecret) ?: return false
        val e = sp.edit()
            .putString("acct_${type}_id", id)
            .putString("acct_${type}_server", server.trim().take(200))
        when {
            enc != null -> e.putString("acct_${type}_secret_enc", enc)
            !sameAccountId(type, accountId(type), id) ->
                e.remove("acct_${type}_secret_enc")
        }
        return e.commit()
    }

    fun accountId(type: String): String =
        if (type in ACCOUNT_TYPES) str("acct_${type}_id", "") else ""

    fun accountServer(type: String): String =
        if (type in ACCOUNT_TYPES) str("acct_${type}_server", "") else ""

    fun accountSecret(type: String): String =
        if (type in ACCOUNT_TYPES) {
            str("acct_${type}_secret_enc", "").takeIf { it.isNotEmpty() }
                ?.let { SecretStore.decrypt(it) } ?: ""
        } else ""

    fun accountConfigured(type: String): Boolean =
        accountId(type).isNotEmpty() && accountSecret(type).isNotEmpty()

    fun clearAccount(type: String) {
        if (type !in ACCOUNT_TYPES) return
        commitSecret(sp.edit().remove("acct_${type}_id")
            .remove("acct_${type}_server")
            .remove("acct_${type}_secret_enc"), "账号清除")
    }

    // ---- 云备份设置：自动周期 + 上次状态；备份密码加密存（自动备份要用）----
    var cloudAutoDays: Int
        get() = int("cloud_auto_days", 7).takeIf { it in CLOUD_AUTO_CHOICES } ?: 7
        set(v) {
            sp.edit().putInt(
                "cloud_auto_days", v.takeIf { it in CLOUD_AUTO_CHOICES } ?: 7
            ).apply()
        }
    var cloudLastAt: Long
        get() = long("cloud_last_at", 0L).coerceAtLeast(0L)
        set(v) { sp.edit().putLong("cloud_last_at", v.coerceAtLeast(0L)).apply() }
    var cloudLastStatus: String
        get() = str("cloud_last_status", "")
        set(v) { sp.edit().putString("cloud_last_status", v.take(200)).apply() }
    /**
     * 备份到 / 恢复自：muse 中转 / github / local 本地文件，分别记。
     * 空 = 还没选过，界面按现状给默认（已配对 Muse 优先，已填令牌走 GitHub，
     * 都没有默认 Muse 引导扫码）。
     */
    var backupTarget: String
        get() = str("backup_target", "")
            .takeIf { it in setOf("muse", "github", "local") } ?: ""
        set(v) { sp.edit().putString("backup_target", v).apply() }
    var restoreSource: String
        get() = str("restore_source", "")
            .takeIf { it in setOf("muse", "github", "local") } ?: ""
        set(v) { sp.edit().putString("restore_source", v).apply() }
    var backupPassword: String
        get() = str("backup_pw_enc", "").takeIf { it.isNotEmpty() }
            ?.let { SecretStore.decrypt(it) } ?: ""
        set(v) {
            val value = v.trim()
            if (value.isEmpty())
                commitSecret(sp.edit().remove("backup_pw_enc"), "备份密码")
            else SecretStore.encrypt(value)?.let {
                commitSecret(sp.edit().putString("backup_pw_enc", it), "备份密码")
            } ?: run {
                // 加密失败不动旧密码并明说，不假装已换新密码
                saveErrorState = "备份密码加密失败，未保存，仍是旧密码。"
            }
        }

    // ---- 任务学习记录持久化（JSON 字符串进出，核心不碰存储）----
    fun saveLearning(json: String) {
        try {
            val a = JSONArray(json)
            val out = JSONArray()
            val start = maxOf(0, a.length() - 200)
            for (i in start until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                out.put(capJsonStrings(o, 500))
            }
            sp.edit().putString("task_learning", out.toString()).apply()
        } catch (_: Exception) { }
    }

    fun loadLearning(): String = try {
        // 旧学习记录读出时逐条脱敏+封顶再给界面/备份用
        val a = JSONArray(str("task_learning", "[]"))
        val out = JSONArray()
        for (i in 0 until a.length()) {
            a.optJSONObject(i)?.let { out.put(capJsonStrings(it, 500)) }
        }
        out.toString()
    } catch (_: Exception) { "[]" }

    /** 把 JSON 对象里的字符串值封顶+脱敏，防一条超长记录撑爆
     *  存储和备份，学习记录里的密钥形状也不落盘原文。 */
    private fun capJsonStrings(o: JSONObject, maxChars: Int): JSONObject {
        val out = JSONObject()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = o.opt(k)
            out.put(k, if (v is String)
                LogRedact.redact(v).take(maxChars) else v)
        }
        return out
    }

    /** 本地备份导出：设置（不含明文密钥，只带加密串）+ 历史 + 工作页 + 任务日志。 */
    fun exportBackup(): String =
        // 与导入/配置/记忆同锁：导出的是某一时刻的完整快照，
        // 不导出半新半旧（恢复中途导出还会盖掉云端旧备份）
        synchronized(profileLock) {
            synchronized(memoryLock) { exportBackupLocked() }
        }

    private fun exportBackupLocked(): String {
        // 先迁移旧历史，备份里对话页和 history 才对得上；
        // 对话页从 cache 序列化（文件异步落盘中也一致），
        // 不再读旧整串 chat_pages（迁移后它只是备份兼容）
        val chatPages = loadChatPages()
        val backupObj = JSONObject()
        .put("app", "AP2").put("version", 1)
        .put("schemaVersion", CURRENT_SCHEMA_VERSION)
        .put("exportedAt", System.currentTimeMillis())
        .put("base", baseUrl).put("model", model)
        .put("voiceModel", voiceModel)
        .put("autoRead", autoRead)
        .put("keyEnc", str("key_enc", ""))
        // 多模型配置整套带走：密钥只带加密串，绝不带明文
        .put("modelProfiles", JSONArray().apply {
            rawProfiles().forEach { r ->
                put(JSONObject().put("id", r.id).put("name", r.name)
                    .put("base", r.baseUrl).put("model", r.model)
                    .put("voice", r.voiceModel).put("thinking", r.thinking)
                    .put("keyEnc", r.keyEnc).put("caps", r.caps))
            }
        })
        .put("currentProfileId", currentRaw().id)
        .put("history", str("history", "[]"))
        .put("chatPages", chatPagesToJson(chatPages).toString())
        .put("currentChatId", currentChatId)
        .put("workPages", str("work_pages", "[]"))
        // 任务日志导出脱敏版，不把旧日志里的密钥原文带进备份包
        .put("taskLog", JSONArray(loadTaskLog()).toString())
        .put("taskLearning", loadLearning())
        // 用户代码插件整套带走（代码本身，不含任何密钥）；开关/删除状态一并带
        .put("codePlugins", codePluginsJson())
        .put("pluginDisabled", JSONArray(pluginDisabled().toList()).toString())
        .put("pluginRemoved", JSONArray(removedPlugins().toList()).toString())
        // 记忆导出走清洗后的清单：敏感串/坏条目不进备份包
        .put("memories", JSONArray().apply {
            loadMemoriesLocked().forEach { m ->
                put(JSONObject().put("id", m.id)
                    .put("t", m.text).put("at", m.createdAt))
            }
        }.toString())
        .put("sidebarShortcuts", str("sidebar_shortcuts", "[]"))
        .put("connectedApps", str("connected_apps", "[]"))
        .put("memoryDeleted", str("memory_deleted", "[]"))
        .put("autoMemory", autoMemory)
        .put("reminderPopup", reminderPopup)
        .put("cloudAutoDays", cloudAutoDays)
        .put("backupTarget", backupTarget).put("restoreSource", restoreSource)
        .put("theme", theme).put("appearance", appearanceBackupJson())
        .put("pcAddress", pcAddress)
        .put("useLocalModel", useLocalModel)
        .put("localModelName", localModelName)
        .put("goalPlan", sp.getString("goal", "") ?: "")
        .put("workflowPlan", sp.getString("workflow", "") ?: "")
        .put("toolSupport", JSONObject().apply {
            // 模型工具支持的学习结果也带走，恢复后不用再试错一次；键是摘要，不含密钥
            sp.all.forEach { (k, v) ->
                if ((k.startsWith("tool_support_") ||
                        k.startsWith("thinking_off_") ||
                        k.startsWith("stream_off_")) && v is Boolean) put(k, v)
            }
        })
        .put("accounts", JSONObject().apply {
            ACCOUNT_TYPES.forEach { t ->
                put(t, JSONObject()
                    .put("id", accountId(t)).put("server", accountServer(t))
                    .put("secretEnc", str("acct_${t}_secret_enc", "")))
            }
        })
        return backupObj.toString()
    }

    /**
     * 导入本地备份：先把每段校验、清洗、封顶，全部过关才一次性写入；
     * 坏文件/未来版本/地址不安全一律返回 false，不覆盖现有数据。
     * 覆盖语义：备份里没有的密钥和账号清掉旧的，免得新地址/新账号配旧密钥。
     */
    fun importBackup(json: String): Boolean {
        // 恢复门闩：抢不到说明已有恢复在跑，直接失败不并发覆盖；
        // 恢复期间 saveHistory/工具/自动备份都被门闩拦下，
        // 恢复前后 epoch 各推进一次，旧操作捕获的代次全部作废
        val token = RestoreGate.beginRestore() ?: return false
        return try {
            // 与配置/记忆写入同锁：恢复整段不被并发改配置/加记忆
            // 插队覆盖，恢复完的数据就是备份里的数据
            synchronized(profileLock) {
                synchronized(memoryLock) { importBackupLocked(json) }
            }
        } finally {
            RestoreGate.endRestore(token)
        }
    }

    private fun importBackupLocked(json: String): Boolean {
        var rollback: (() -> Unit)? = null
        var mutationStarted = false
        return try {
        if (json.length > 20_000_000) false else {
            val o = JSONObject(json)
            // 版本比本机新说明格式可能变了，宁可明说失败也不瞎恢复
            val versionOk = !o.has("version") || o.optInt("version", 0) == 1
            // schemaVersion：旧备份没有按 0 兼容；比本机新说明格式
            // 可能变了，拒绝导入不降级覆盖；类型/负数不对也拒绝
            val schemaRaw = if (o.has("schemaVersion"))
                o.opt("schemaVersion") else 0
            val schemaOk = schemaRaw is Number &&
                schemaRaw.toDouble() == schemaRaw.toInt().toDouble() &&
                schemaRaw.toInt() in 0..CURRENT_SCHEMA_VERSION
            if (o.optString("app") != "AP2" || !versionOk || !schemaOk)
                false else {
                fun strictMsgs(key: String): List<Msg> {
                    val a = JSONArray(o.optString(key, "[]"))
                    val out = mutableListOf<Msg>()
                    for (i in 0 until a.length()) {
                        val m = a.getJSONObject(i)
                        val role = m.opt("r") as? String
                            ?: throw IllegalArgumentException(key)
                        val text = m.opt("t") as? String
                            ?: throw IllegalArgumentException(key)
                        if (role !in VALID_ROLES) throw IllegalArgumentException(key)
                        if (text.isNotBlank()) out += Msg(role, text,
                            at = m.optLong("at", 0L).coerceAtLeast(0L),
                            trace = (m.opt("tr") as? String)
                                ?.take(MAX_TRACE_CHARS) ?: "")
                    }
                    return cleanMsgs(out)
                }

                val history = strictMsgs("history")

                val workArr = JSONArray(o.optString("workPages", "[]"))
                val pages = mutableListOf<WorkPage>()
                for (i in 0 until workArr.length()) {
                    val p = workArr.getJSONObject(i)
                    val ctxArr = when {
                        !p.has("context") -> JSONArray()
                        else -> p.optJSONArray("context")
                            ?: throw IllegalArgumentException("workPages")
                    }
                    val ctx = mutableListOf<Msg>()
                    for (j in 0 until ctxArr.length()) {
                        val m = ctxArr.getJSONObject(j)
                        val role = m.opt("r") as? String
                            ?: throw IllegalArgumentException("workPages")
                        val text = m.opt("t") as? String
                            ?: throw IllegalArgumentException("workPages")
                        if (role !in VALID_ROLES) {
                            throw IllegalArgumentException("workPages")
                        }
                        if (text.isNotBlank()) ctx += Msg(role, text,
                            at = m.optLong("at", 0L).coerceAtLeast(0L),
                            trace = (m.opt("tr") as? String)
                                ?.take(MAX_TRACE_CHARS) ?: "")
                    }
                    val (createdText, createdMs) = workCreatedPair(
                        p.opt("created"), p.optLong("createdMs"))
                    pages += WorkPage(
                        p.optLong("id"),
                        (p.opt("title") as? String)?.trim()?.take(100)
                            ?.ifEmpty { "工作页" } ?: "工作页",
                        createdText,
                        cleanMsgs(ctx).takeLast(MAX_WORK_CONTEXT),
                        createdMs
                    )
                }
                val cleanPages = pages.distinctBy { it.id }.take(MAX_WORK_PAGES)

                // 对话页：新备份整套换；旧备份没有这一段，把 history
                // 迁成一页，恢复后侧边栏照样一页一条
                val importedChatPages: List<ChatPage>
                val importedChatId: Long
                if (o.has("chatPages")) {
                    val arr = JSONArray(o.optString("chatPages", "[]"))
                    if (arr.length() > MAX_CHAT_PAGES) {
                        throw IllegalArgumentException("chatPages")
                    }
                    val parsed = mutableListOf<ChatPage>()
                    for (i in 0 until arr.length()) {
                        val pg = arr.getJSONObject(i)
                        val msArr = pg.optJSONArray("msgs") ?: JSONArray()
                        val ms = mutableListOf<Msg>()
                        for (j in 0 until msArr.length()) {
                            val m = msArr.getJSONObject(j)
                            val role = m.opt("r") as? String
                                ?: throw IllegalArgumentException("chatPages")
                            val text = m.opt("t") as? String
                                ?: throw IllegalArgumentException("chatPages")
                            if (role !in VALID_ROLES) {
                                throw IllegalArgumentException("chatPages")
                            }
                            if (text.isNotBlank()) ms += Msg(role, text,
                                at = m.optLong("at", 0L).coerceAtLeast(0L),
                                trace = (m.opt("tr") as? String)
                                    ?.take(MAX_TRACE_CHARS) ?: "")
                        }
                        parsed += ChatPage(
                            pg.optLong("id"),
                            (pg.opt("title") as? String)?.trim()?.take(100)
                                ?: "",
                            pg.optLong("updated"),
                            cleanMsgs(ms).takeLast(MAX_CHAT_PAGE_MSGS),
                            pg.optBoolean("renamed", false))
                    }
                    val cleaned = parsed.filter { it.id != 0L }
                        .distinctBy { it.id }
                        .sortedByDescending { it.updatedAt }
                    importedChatPages = cleaned.ifEmpty {
                        listOf(ChatPage(1L, "", System.currentTimeMillis(),
                            history))
                    }
                    val want = o.optLong("currentChatId", 0L)
                    importedChatId =
                        if (importedChatPages.any { it.id == want }) want
                        else importedChatPages.first().id
                } else {
                    val only = ChatPage(
                        maxOf(System.currentTimeMillis(), 1L), "",
                        System.currentTimeMillis(), history)
                    importedChatPages = listOf(only)
                    importedChatId = only.id
                }
                // history 镜像当前页，两边永远一致
                val importedHistory = importedChatPages
                    .first { it.id == importedChatId }.msgs

                val logArr = JSONArray(o.optString("taskLog", "[]"))
                val logs = mutableListOf<String>()
                for (i in 0 until logArr.length()) {
                    val s = logArr.opt(i) as? String
                        ?: throw IllegalArgumentException("taskLog")
                    if (s.isNotBlank()) logs +=
                        LogRedact.redact(s).take(500)
                }

                val learnArr = JSONArray(o.optString("taskLearning", "[]"))
                val learning = JSONArray()
                val learnStart = maxOf(0, learnArr.length() - 200)
                for (i in learnStart until learnArr.length()) {
                    learning.put(capJsonStrings(learnArr.getJSONObject(i), 500))
                }

                // 地址不安全（非 https/没主机名/带空格）整包拒绝，不把用户导到明文接口
                val newBase = cleanBaseUrl(o.optString("base", ""))
                val baseOk = newBase.isEmpty() ||
                    (newBase.startsWith("https://") &&
                        newBase.removePrefix("https://").substringBefore("/")
                            .isNotEmpty() &&
                        newBase.none { it.isWhitespace() })
                if (!baseOk) throw IllegalArgumentException("base")
                val newModel = o.optString("model", "").trim().take(100)
                if (o.has("autoRead") && o.opt("autoRead") !is Boolean) {
                    throw IllegalArgumentException("autoRead")
                }

                // 密钥加密串形状不对 = 备份损坏，整包拒绝；形状对但换机解不开是另一回事
                val keyEnc = o.optString("keyEnc", "")
                if (keyEnc.isNotEmpty() && !SecretStore.isValidFormat(keyEnc)) {
                    throw IllegalArgumentException("keyEnc")
                }

                // 多模型配置：新备份整套换；旧备份只有单配置，迁移成第一份
                fun baseSafe(b: String): Boolean = b.isEmpty() ||
                    (b.startsWith("https://") &&
                        b.removePrefix("https://").substringBefore("/").isNotEmpty() &&
                        b.none { it.isWhitespace() })
                val importedProfiles: List<RawProfile>
                val importedCurrentId: String
                if (o.has("modelProfiles")) {
                    val arr = o.optJSONArray("modelProfiles")
                        ?: throw IllegalArgumentException("modelProfiles")
                    if (arr.length() == 0 || arr.length() > 20) {
                        throw IllegalArgumentException("modelProfiles")
                    }
                    val parsed = mutableListOf<RawProfile>()
                    for (i in 0 until arr.length()) {
                        val po = arr.optJSONObject(i)
                            ?: throw IllegalArgumentException("modelProfiles")
                        val pid = (po.opt("id") as? String)?.trim().orEmpty()
                        val pbase = cleanBaseUrl((po.opt("base") as? String) ?: "")
                        val pkey = (po.opt("keyEnc") as? String) ?: ""
                        if (pid.isEmpty() || !baseSafe(pbase) ||
                            (pkey.isNotEmpty() && !SecretStore.isValidFormat(pkey))) {
                            throw IllegalArgumentException("modelProfiles")
                        }
                        parsed += RawProfile(
                            pid,
                            (po.opt("name") as? String)?.trim()?.take(40)
                                ?.ifEmpty { "模型配置" } ?: "模型配置",
                            pbase,
                            (po.opt("model") as? String)?.trim()?.take(100) ?: "",
                            (po.opt("voice") as? String)?.trim()?.take(100) ?: "",
                            ThinkingLevel.normalize((po.opt("thinking") as? String) ?: ""),
                            pkey,
                            caps = ((po.opt("caps") as? String)?.take(1000) ?: "")
                                .let { raw ->
                                    // 坏的能力串不整包拒绝，丢掉重测即可
                                    if (ModelCapabilities.decode(raw).checked)
                                        raw else ""
                                }
                        )
                    }
                    importedProfiles = parsed.distinctBy { it.id }
                    val want = o.optString("currentProfileId", "")
                    importedCurrentId =
                        if (importedProfiles.any { it.id == want }) want
                        else importedProfiles.first().id
                } else {
                    val only = RawProfile(
                        "p" + System.currentTimeMillis().toString(),
                        inferProfileName(newBase.ifEmpty { baseUrl }),
                        newBase.ifEmpty { baseUrl },
                        newModel.ifEmpty { model },
                        o.optString("voiceModel", "").trim().take(100),
                        ThinkingLevel.AUTO, keyEnc
                    )
                    importedProfiles = listOf(only)
                    importedCurrentId = only.id
                }

                // 代码插件：新备份整套换（逐条校验，坏包整包拒绝）；
                // 旧备份没有这一段，保留本机代码插件不丢
                val importedCodePlugins = if (!o.has("codePlugins")) null else {
                    val arr = JSONArray(o.optString("codePlugins", "[]"))
                    if (arr.length() > 50) throw IllegalArgumentException("codePlugins")
                    val parsed = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val po = arr.optJSONObject(i)
                            ?: throw IllegalArgumentException("codePlugins")
                        val pid = po.optString("id").trim()
                        val pname = po.optString("name").trim()
                        val pcode = po.optString("code")
                        if (pid.isEmpty() || pname.isEmpty() || pcode.isBlank() ||
                            pcode.length > 200_000) {
                            throw IllegalArgumentException("codePlugins")
                        }
                        parsed += po.toString()
                    }
                    "[" + parsed.joinToString(",") + "]"
                }
                fun importedIdSet(key: String): String? {
                    if (!o.has(key)) return null
                    val arr = JSONArray(o.optString(key, "[]"))
                    val ids = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val id = arr.opt(i) as? String
                            ?: throw IllegalArgumentException(key)
                        if (id.isNotBlank()) ids += id.take(80)
                    }
                    return ids.distinct().joinToString(",")
                }
                val importedPluginDisabled = importedIdSet("pluginDisabled")
                val importedPluginRemoved = importedIdSet("pluginRemoved")

                // 侧边栏快捷模块：有就整套换并校验，旧备份没有就保留本机
                val importedShortcuts = if (!o.has("sidebarShortcuts")) null else {
                    val arr = JSONArray(o.optString("sidebarShortcuts", "[]"))
                    if (arr.length() > 24) throw IllegalArgumentException("sidebarShortcuts")
                    val parsed = mutableListOf<SidebarShortcut>()
                    for (i in 0 until arr.length()) {
                        val so = arr.optJSONObject(i)
                            ?: throw IllegalArgumentException("sidebarShortcuts")
                        val sid = so.optString("id").trim()
                        val stitle = so.optString("title").trim()
                        val skind = so.optString("kind").trim()
                        val starget = so.optString("target").trim()
                        if (sid.isEmpty() || stitle.isEmpty() || starget.isEmpty() ||
                            skind !in setOf("app", "script", "command")) {
                            throw IllegalArgumentException("sidebarShortcuts")
                        }
                        parsed += SidebarShortcut(sid.take(80), stitle.take(24), skind,
                            starget.take(300), so.optString("arg").trim().take(500))
                    }
                    parsed.distinctBy { it.id }
                }

                val importedConnected = if (!o.has("connectedApps")) null else {
                    val arr = JSONArray(o.optString("connectedApps", "[]"))
                    if (arr.length() > 60) throw IllegalArgumentException("connectedApps")
                    val parsed = mutableListOf<ConnectedApp>()
                    for (i in 0 until arr.length()) {
                        val co = arr.optJSONObject(i)
                            ?: throw IllegalArgumentException("connectedApps")
                        val cpkg = co.optString("pkg").trim()
                        val clabel = co.optString("label").trim()
                        val clevel = co.optString("level").trim()
                        if (cpkg.isEmpty() || clabel.isEmpty() ||
                            clevel !in setOf("open", "window", "operate")) {
                            throw IllegalArgumentException("connectedApps")
                        }
                        parsed += ConnectedApp(cpkg.take(160), clabel.take(40), clevel)
                    }
                    parsed.distinctBy { it.pkg }
                }

                // 账号：整段缺失或某类缺失都按覆盖语义清掉，不留旧账号配新数据
                val accts = when {
                    !o.has("accounts") -> null
                    else -> o.optJSONObject("accounts")
                        ?: throw IllegalArgumentException("accounts")
                }
                val parsedAccts = ACCOUNT_TYPES.associateWith { t ->
                    val a = accts?.optJSONObject(t)
                    if (a == null) {
                        if (accts != null && accts.has(t)) {
                            throw IllegalArgumentException("accounts")
                        }
                        ParsedAccount("", "", "")
                    } else {
                        val id = (a.opt("id") as? String)?.trim()
                            ?: if (a.has("id")) throw IllegalArgumentException("accounts")
                            else ""
                        val server = (a.opt("server") as? String)?.trim()?.take(200)
                            ?: if (a.has("server")) {
                                throw IllegalArgumentException("accounts")
                            } else ""
                        val secretEnc = (a.opt("secretEnc") as? String) ?: ""
                        if (!accountIdValid(t, id)) {
                            throw IllegalArgumentException("accounts")
                        }
                        if (secretEnc.isNotEmpty() &&
                            !SecretStore.isValidFormat(secretEnc)
                        ) throw IllegalArgumentException("accounts")
                        ParsedAccount(id, server, secretEnc)
                    }
                }

                // 工具支持学习结果：有就整套换，没有（旧备份）保留本机的，
                // 键含地址+模型摘要，留着不会配错模型
                val toolSupport = when {
                    !o.has("toolSupport") -> null
                    else -> o.optJSONObject("toolSupport")
                        ?: throw IllegalArgumentException("toolSupport")
                }
                if (toolSupport != null) {
                    val keys = toolSupport.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        // thinking_off_/stream_off_ 与 tool_support_
                        // 同为按地址+模型的学习结果，导出带了导入
                        // 必须认（以前只认 tool_support_，带思考
                        // 学习结果的备份整包恢复失败）
                        if (!k.matches(Regex(
                                "(tool_support_|thinking_off_|stream_off_)" +
                                    "[0-9a-f]{32}")) ||
                            toolSupport.opt(k) !is Boolean
                        ) throw IllegalArgumentException("toolSupport")
                    }
                }

                // 自动记忆：备份里有就整套换，没有（旧备份）保留本机的
                val importedMemories = if (!o.has("memories")) null else {
                    val memArr = JSONArray(o.optString("memories", "[]"))
                    val memOut = mutableListOf<MemoryItem>()
                    for (i in 0 until memArr.length()) {
                        val m = memArr.getJSONObject(i)
                        val text = m.opt("t") as? String
                            ?: throw IllegalArgumentException("memories")
                        if (text.isNotBlank()) {
                            memOut += MemoryItem(m.optLong("id"), text, m.optLong("at"))
                        }
                    }
                    // 导入的指令类记忆降级为普通事实：备份包里的
                    // 「以后必须…」不是用户在本机亲口交代的规矩，
                    // 不进常驻指令段，防坏备份塞指令操纵模型
                    AutoMemory.cleanList(memOut.map { m ->
                        if (AutoMemory.isInstruction(m.text))
                            m.copy(text = AutoMemory.downgradeImported(m.text))
                        else m
                    })
                }
                val importedDeleted = if (!o.has("memoryDeleted")) null else {
                    val delArr = JSONArray(o.optString("memoryDeleted", "[]"))
                    val delOut = mutableListOf<String>()
                    for (i in 0 until delArr.length()) {
                        val h = delArr.opt(i) as? String
                            ?: throw IllegalArgumentException("memoryDeleted")
                        if (h.isNotBlank()) delOut += h.take(64)
                    }
                    delOut.takeLast(300)
                }
                if (o.has("autoMemory") && o.opt("autoMemory") !is Boolean) {
                    throw IllegalArgumentException("autoMemory")
                }
                if (o.has("reminderPopup") &&
                    o.opt("reminderPopup") !is Boolean) {
                    throw IllegalArgumentException("reminderPopup")
                }

                // 外观：旧备份没有就保留本机；新备份校验图片后才换，坏图整包拒绝
                val importedAppearance = if (!o.has("appearance")) null else {
                    val ao = o.optJSONObject("appearance")
                        ?: throw IllegalArgumentException("appearance")
                    val include = ao.optBoolean("includeImages", true)
                    val imageObj = ao.optJSONObject("images") ?: JSONObject()
                    val parsedImages = mutableMapOf<String, ByteArray>()
                    if (include) {
                        listOf("all", "chat", "sidebar", "settings", "avatar", "userAvatar")
                            .forEach { target ->
                                if (imageObj.has(target)) {
                                    val raw = imageObj.opt(target) as? String
                                        ?: throw IllegalArgumentException("appearance")
                                    if (raw.length > 4_200_000) {
                                        throw IllegalArgumentException("appearance")
                                    }
                                    val bytes = try {
                                        Base64.decode(raw, Base64.NO_WRAP)
                                    } catch (_: Exception) {
                                        throw IllegalArgumentException("appearance")
                                    }
                                    val jpeg = bytes.size >= 3 &&
                                        bytes[0] == 0xFF.toByte() &&
                                        bytes[1] == 0xD8.toByte()
                                    val png = bytes.size >= 4 &&
                                        bytes[0] == 0x89.toByte() &&
                                        bytes[1] == 0x50.toByte()
                                    if (bytes.isEmpty() || bytes.size > 3_000_000 ||
                                        (!jpeg && !png)) {
                                        throw IllegalArgumentException("appearance")
                                    }
                                    parsedImages[target] = bytes
                                }
                            }
                    }
                    Triple(ao, include, parsedImages)
                }

                val importedCurrent = importedProfiles
                    .first { it.id == importedCurrentId }
                // 动本机数据前先拍快照：后面任一步失败（外观写图/
                // 对话页文件/SP commit/任务日志）都尽量回滚，
                // 不留一半新一半旧还报恢复失败让人猜现状
                val snapSp = sp.all.toMap()
                val snapChatPages = runCatching { loadChatPages() }
                    .getOrDefault(emptyList())
                val snapChatId = currentChatId
                val snapTaskLog = loadTaskLog()
                val snapAppearance = listOf(
                    "all", "chat", "sidebar", "settings",
                    "avatar", "userAvatar").associateWith { target ->
                    runCatching { appearanceFile(target)?.readBytes() }
                        .getOrNull()
                }
                rollback = {
                    val e = sp.edit().clear()
                    snapSp.forEach { (k, v) ->
                        when (v) {
                            is String -> e.putString(k, v)
                            is Boolean -> e.putBoolean(k, v)
                            is Int -> e.putInt(k, v)
                            is Long -> e.putLong(k, v)
                            is Float -> e.putFloat(k, v)
                            is Set<*> -> e.putStringSet(k,
                                v.filterIsInstance<String>().toSet())
                        }
                    }
                    e.commit()
                    lastChatJournal = snapSp["chat_index_journal"] as? String
                    if (snapChatPages.isNotEmpty())
                        writeChatPagesSync(snapChatPages, snapChatId)
                    saveTaskLog(snapTaskLog, replace = true)
                    snapAppearance.forEach { (target, bytes) ->
                        if (bytes == null) clearAppearanceImage(target)
                        else saveAppearanceImage(target, bytes)
                    }
                    invalidateProfileCache()
                    synchronized(dataLock) {
                        cachedChatPages = snapChatPages.ifEmpty { null }
                        cachedHistoryRaw = null; cachedHistory = null
                        cachedWorkRaw = null; cachedWorkPages = null
                    }
                }
                val importedJournal = JSONObject()
                    .put("ids", JSONArray().apply {
                        importedChatPages.forEach { put(it.id) }
                    })
                    .put("current", importedChatId)
                    .put("titles", JSONObject().apply {
                        importedChatPages.forEach { pg ->
                            put(pg.id.toString(), JSONObject()
                                .put("t", pg.title).put("r", pg.renamed))
                        }
                    }).toString()
                val editor = sp.edit()
                    .putString("chat_index_journal", importedJournal)
                    .putString("model_profiles", JSONArray().apply {
                        importedProfiles.forEach { r ->
                            put(JSONObject().put("id", r.id).put("name", r.name)
                                .put("base", r.baseUrl).put("model", r.model)
                                .put("voice", r.voiceModel)
                                .put("thinking", r.thinking)
                                .put("keyEnc", r.keyEnc).put("caps", r.caps))
                        }
                    }.toString())
                    .putString("model_profile_current", importedCurrentId)
                    .putString("base", importedCurrent.baseUrl)
                    .putString("model", importedCurrent.model)
                    .putString("voice_model", importedCurrent.voiceModel)
                    .putBoolean("auto_read", o.optBoolean("autoRead", true))
                    .putString("history",
                        msgsToJson(importedHistory).toString())
                    // 旧整串不写并清掉：本版以 per-page 文件+名册
                    // 日志为准，留着旧整串会在页文件损坏时复活
                    // 恢复前的旧对话
                    .remove("chat_pages")
                    .putLong("chat_current", importedChatId)
                    .putInt("schema_version", CURRENT_SCHEMA_VERSION)
                    .putString("work_pages", JSONArray().apply {
                        cleanPages.forEach { p ->
                            put(
                                JSONObject().put("id", p.id).put("title", p.title)
                                    .put("created", p.createdAtText())
                                    .put("createdMs", p.createdAtMs)
                                    .put("context", msgsToJson(p.context))
                            )
                        }
                    }.toString())
                    .remove("task_log")
                    .putString("task_learning", learning.toString())
                    .putInt(
                        "cloud_auto_days",
                        o.optInt("cloudAutoDays", 7)
                            .takeIf { it in CLOUD_AUTO_CHOICES } ?: 7
                    )
                if (importedCurrent.keyEnc.isNotEmpty()) {
                    editor.putString("key_enc", importedCurrent.keyEnc)
                } else editor.remove("key_enc")
                editor.remove("key")
                if (o.has("backupTarget")) editor.putString("backup_target",
                    o.optString("backupTarget", "")
                        .takeIf { it in setOf("muse", "github", "local") } ?: "")
                if (o.has("restoreSource")) editor.putString("restore_source",
                    o.optString("restoreSource", "")
                        .takeIf { it in setOf("muse", "github", "local") } ?: "")
                if (o.has("theme")) editor.putString("theme",
                    o.optString("theme", "sky").take(20).ifEmpty { "sky" })
                if (o.has("pcAddress")) editor.putString("pc_address",
                    o.optString("pcAddress", "").take(80))
                if (o.has("localModelName")) editor.putString("local_model_name",
                    o.optString("localModelName", "").take(80))
                // 本地模型文件不进备份包：换机没有文件就别假装已选用
                editor.putBoolean("use_local_model", false)
                if (o.has("goalPlan")) editor.putString("goal",
                    o.optString("goalPlan", "").take(2000))
                if (o.has("workflowPlan")) editor.putString("workflow",
                    o.optString("workflowPlan", "").take(2000))
                parsedAccts.forEach { (t, a) ->
                    editor.putString("acct_${t}_id", a.id)
                        .putString("acct_${t}_server", a.server)
                    val importedUsable = a.secretEnc.isNotEmpty() &&
                        SecretStore.decrypt(a.secretEnc) != null
                    when {
                        importedUsable ->
                            editor.putString("acct_${t}_secret_enc", a.secretEnc)
                        // 跨机备份的加密串本机解不开：本机已有可用凭据
                        // 且账号标识是同一个人就保留不冲掉；标识换了人
                        // 绝不把旧令牌配到新账号上，清掉逼重填
                        a.id.isNotEmpty() &&
                            sameAccountId(t, accountId(t), a.id) &&
                            accountConfigured(t) -> Unit
                        else -> editor.remove("acct_${t}_secret_enc")
                    }
                }
                if (importedMemories != null) {
                    editor.putString("memories", JSONArray().apply {
                        importedMemories.forEach { m ->
                            put(JSONObject().put("id", m.id)
                                .put("t", m.text).put("at", m.createdAt))
                        }
                    }.toString())
                }
                if (importedDeleted != null) {
                    editor.putString("memory_deleted", JSONArray().apply {
                        importedDeleted.forEach { put(it) }
                    }.toString())
                }
                if (o.has("autoMemory")) {
                    editor.putBoolean("auto_memory", o.optBoolean("autoMemory", true))
                }
                // 旧备份没有提醒弹窗开关：保留本机设置，不冲掉
                if (o.has("reminderPopup")) {
                    editor.putBoolean("reminder_popup",
                        o.optBoolean("reminderPopup", true))
                }
                if (importedShortcuts != null) {
                    editor.putString("sidebar_shortcuts", JSONArray().apply {
                        importedShortcuts.forEach { x ->
                            put(JSONObject().put("id", x.id).put("title", x.title)
                                .put("kind", x.kind).put("target", x.target)
                                .put("arg", x.arg))
                        }
                    }.toString())
                }
                if (importedConnected != null) {
                    editor.putString("connected_apps", JSONArray().apply {
                        importedConnected.forEach { x ->
                            put(JSONObject().put("pkg", x.pkg).put("label", x.label)
                                .put("level", x.level))
                        }
                    }.toString())
                }
                if (importedCodePlugins != null) {
                    editor.putString("plugins_code", importedCodePlugins)
                }
                if (importedPluginDisabled != null) {
                    editor.putString("plugins_disabled", importedPluginDisabled)
                }
                if (importedPluginRemoved != null) {
                    editor.putString("plugins_removed", importedPluginRemoved)
                }
                if (toolSupport != null) {
                    sp.all.keys.filter {
                        it.startsWith("tool_support_") ||
                            it.startsWith("thinking_off_") ||
                            it.startsWith("stream_off_")
                    }.forEach { editor.remove(it) }
                    val keys = toolSupport.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        editor.putBoolean(k, toolSupport.optBoolean(k))
                    }
                }
                if (importedAppearance != null) {
                    mutationStarted = true
                    val (ao, include, images) = importedAppearance
                    editor.putString("wallpaper_mode",
                        if (ao.optString("mode") == "separate") "separate" else "unified")
                        .putFloat("wallpaper_blur",
                            ao.optDouble("blur", 0.0).toFloat().coerceIn(0f, 24f))
                        .putFloat("wallpaper_dim",
                            ao.optDouble("dim", 0.12).toFloat().coerceIn(0f, 0.65f))
                        .putBoolean("appearance_in_backup", include)
                    if (include) {
                        // 备份明确包含图片时按备份状态整套换；缺哪张就清哪张
                        listOf("all", "chat", "sidebar", "settings", "avatar", "userAvatar")
                            .forEach { target ->
                                val bytes = images[target]
                                if (bytes == null) clearAppearanceImage(target)
                                else if (!saveAppearanceImage(target, bytes)) {
                                    throw IllegalArgumentException("appearance")
                                }
                            }
                    }
                }
                // 对话页文件同步写（并作废排队中的异步写），
                // 写失败整包拒绝，不留一半新一半旧
                mutationStarted = true
                if (!writeChatPagesSync(importedChatPages, importedChatId)) {
                    throw IllegalArgumentException("chatPages")
                }
                storedSchemaVersion = CURRENT_SCHEMA_VERSION
                // commit 结果必须查：以前不管成败都报恢复成功，
                // SP 没落盘时重启就变回旧数据还以为恢复好了
                if (!editor.commit()) {
                    throw IllegalStateException("commit")
                }
                lastChatJournal = importedJournal
                // 任务日志整份换成备份里的（jsonl 文件，不走增量）；
                // 写失败也算恢复没完全成功，回滚明说
                if (!saveTaskLog(logs, replace = true)) {
                    throw IllegalStateException("taskLog")
                }
                // 备份导入直写了存储，进程内缓存失效/换新；
                // 只清配置缓存会让历史/对话页/工作页还停在导入前的旧数据。
                // 对话页/历史 cache 直接换成导入值，save 后 load 一致
                invalidateProfileCache()
                synchronized(dataLock) {
                    cachedChatPages = importedChatPages
                    cachedHistory = importedHistory
                    cachedHistoryRaw =
                        msgsToJson(importedHistory).toString()
                    cachedWorkRaw = null; cachedWorkPages = null
                }
                true
            }
        }
        } catch (_: Exception) {
            if (mutationStarted) {
                // 已动过本机数据又失败：尽量回滚到恢复前，
                // 并明说，不假装没恢复也没说清现状
                runCatching { rollback?.invoke() }
                saveErrorState = "恢复失败：写入中途出错，已尽量回滚" +
                    "到恢复前的数据。请检查存储空间后重新恢复确认。"
            }
            false
        }
    }
}

/**
 * 发给模型的历史截取：最近 30 条且总字数封顶，越聊越贵/超长的问题在源头拦住。
 * 保留最近的连续一段（不跳段拼凑），最新一条单独超长就截头尾明说，
 * 同角色连发合并、开头不留没头没尾的助手回复，严格接口也不容易报错。
 */
fun historyForModel(list: List<Msg>, maxMsgs: Int = 400, maxChars: Int = 120_000): List<Msg> {
    if (maxMsgs <= 0 || maxChars <= 0) return emptyList()
    // 前导（上一段对话核心）永远优先保留，转换成用户引用发给模型，不被截断挤掉
    val preamble = list.filter {
        it.role == "system" && it.text.startsWith(ContextBudget.PREAMBLE_PREFIX)
    }.takeLast(1).map { Msg("user", it.text) }
    val preambleChars = preamble.sumOf { it.text.length }
    val filtered = list.filter {
        it.text.isNotBlank() && it.role in listOf("user", "assistant")
    }.takeLast(maxMsgs).map { m ->
        // 旧回复里把工具写成文字的假调用不能再喂回模型，否则它会照着续演；
        // 生成图片/视频的相册 URI 标记也剥掉，模型不需要也看不了本机地址。
        // 只清洗发给模型的历史，用户在界面里看到的原记录不动。
        val noMarker = m.text.replace(
            Regex("\\[生成(图片|视频)：[^\\]]+\\]"), "[已生成$1]")
        // 过程记录只给用户看：喂模型前剥掉时间和过程，不占上下文
        if (m.role == "assistant")
            m.copy(text = FakeToolCallGuard.sanitizeAssistantHistory(noMarker),
                at = 0L, trace = "")
        else m.copy(text = noMarker, at = 0L, trace = "")
    }.filter { it.text.isNotBlank() }
    // 同角色连发合并成一条（工具结果+回复、连发几句都常见）
    val merged = mutableListOf<Msg>()
    for (m in filtered) {
        val last = merged.lastOrNull()
        if (last != null && last.role == m.role) {
            merged[merged.size - 1] = last.copy(text = last.text + "\n\n" + m.text)
        } else merged += m
    }
    // 从最新往前装，装不下的旧消息整段舍掉，不跳过中间去捡更旧的
    val picked = mutableListOf<Msg>()
    // 前导占的额度先扣掉，装不下时宁可少带旧消息也不丢前导
    var remaining = (maxChars - preambleChars).coerceAtLeast(0)
    for (m in merged.asReversed()) {
        when {
            m.text.length <= remaining -> {
                picked.add(0, m)
                remaining -= m.text.length
            }
            picked.isEmpty() && remaining > 0 -> {
                picked += m.copy(text = capText(m.text, remaining))
                remaining = 0
            }
            else -> break
        }
    }
    // 开头是助手回复、后面还有用户消息时舍掉开头，免得严格接口拒收；
    // 只剩助手消息（续写场景）就保留
    while (picked.size > 1 && picked.first().role == "assistant") picked.removeAt(0)
    return preamble + picked
}


/**
 * 超长上下文预算：按模型上下文规模给发送额度（字数近似，中文一字约一 token 从严估，
 * 预留系统提示/工具/回复空间）。未知模型保守给小额度，免得接口直接拒收。
 * 到上限不静默截断了事：界面弹选择——核心导入工作区作前导，或重新新对话。
 */
object ContextBudget {
    const val PREAMBLE_PREFIX = "【前导·上一段对话核心】"

    fun limitChars(model: String): Int {
        val m = model.trim().lowercase()
        return when {
            m.isEmpty() -> 48_000
            "glm-5" in m || "1m" in m || "1000k" in m -> 500_000
            "doubao-seed" in m || "qwen3" in m || "kimi-k2" in m -> 160_000
            "glm-4.7" in m || "glm-4-long" in m || "moonshot-v1-128k" in m -> 120_000
            "glm-4" in m || "deepseek" in m || "qwen" in m ||
                "gpt-4" in m || "claude" in m || "gemini" in m -> 80_000
            else -> 48_000
        }
    }

    fun usageChars(msgs: List<Msg>): Int =
        msgs.filter { it.text.isNotBlank() && it.role in listOf("user", "assistant", "system") }
            .sumOf { it.text.length }

    /**
     * 已用 token 估算（顶部胶囊上下文环用）：中文/全角约一字
     * 一 token，英文/数字/符号约四字一 token，只算会喂模型
     * 的角色。估算不是接口回的真实用量，界面明说「约」；
     * 上限只认实测 contextTokens，未知不编百分比。
     */
    fun estimatedTokens(msgs: List<Msg>): Long {
        var cjk = 0L
        var other = 0L
        msgs.forEach { m ->
            if (m.text.isBlank() ||
                m.role !in listOf("user", "assistant", "system")
            ) return@forEach
            m.text.forEach { ch ->
                if (ch.code >= 0x2E80) cjk++ else other++
            }
        }
        return cjk + (other + 3) / 4
    }

    /** token 数简写：1234→1.2K、128000→128K、1048576→1M。 */
    fun tokenText(tokens: Long): String = when {
        tokens < 1000L -> tokens.toString()
        tokens < 1_000_000L -> {
            val v = tokens / 1000.0
            (if (v >= 100.0 || v % 1.0 == 0.0) v.toInt().toString()
             else "%.1f".format(java.util.Locale.US, v)) + "K"
        }
        else -> {
            val v = tokens / 1_000_000.0
            (if (v % 1.0 == 0.0) v.toInt().toString()
             else "%.1f".format(java.util.Locale.US, v)) + "M"
        }
    }

    fun ratio(msgs: List<Msg>, model: String): Float =
        usageChars(msgs).toFloat() / limitChars(model).toFloat()

    fun nearLimit(msgs: List<Msg>, model: String): Boolean = ratio(msgs, model) >= 0.85f
    fun atLimit(msgs: List<Msg>, model: String): Boolean = ratio(msgs, model) >= 1.0f

    fun usageText(msgs: List<Msg>, model: String): String {
        val pct = (ratio(msgs, model) * 100).toInt()
        return "上下文已用约 $pct%（超长上下文，上限按当前模型估算）"
    }

    /**
     * 本机自动提取当前对话核心作前导：不靠模型、不联网、立刻完成。
     * 只摘用户目标/要求、最近结论、未完成事项和自动记忆，敏感串不进前导。
     */
    fun corePreamble(msgs: List<Msg>, memories: List<String> = emptyList()): Msg {
        fun clip(t: String, n: Int): String {
            val one = t.replace(Regex("\\s+"), " ").trim()
            return if (one.length <= n) one else one.take(n) + "…"
        }
        val clean = msgs.filter {
            it.text.isNotBlank() && it.role in listOf("user", "assistant") &&
                !it.text.startsWith(PREAMBLE_PREFIX)
        }
        val users = clean.filter { it.role == "user" }
        val assistants = clean.filter { it.role == "assistant" }
        val sb = StringBuilder()
        sb.append(PREAMBLE_PREFIX).append("\n")
        sb.append("这是上一段超长对话自动提取的核心，作为本工作区对话的前导引用；")
        sb.append("后续接着办，不要假装记得前导之外的细节。\n")
        users.firstOrNull()?.let { sb.append("最初目标：").append(clip(it.text, 300)).append("\n") }
        val recentUsers = users.takeLast(6)
        if (recentUsers.isNotEmpty()) {
            sb.append("最近要求：\n")
            recentUsers.forEach { sb.append("- ").append(clip(it.text, 220)).append("\n") }
        }
        assistants.lastOrNull()?.let {
            sb.append("最近结论：").append(clip(it.text, 600)).append("\n")
        }
        val openHints = clean.takeLast(40).filter { m ->
            listOf("还没", "未完成", "下一步", "待", "继续", "不要", "必须")
                .any { m.text.contains(it) }
        }.takeLast(5)
        if (openHints.isNotEmpty()) {
            sb.append("未完成/约束：\n")
            openHints.forEach { sb.append("- ").append(clip(it.text, 200)).append("\n") }
        }
        val mem = memories.filter { it.isNotBlank() }.takeLast(10)
        if (mem.isNotEmpty()) {
            sb.append("已记住：\n")
            mem.forEach { sb.append("- ").append(clip(it, 160)).append("\n") }
        }
        sb.append("原对话共 ").append(clean.size).append(" 条，核心已导入工作区。")
        val text = sb.toString()
        return Msg("system", if (text.length <= 6000) text else text.take(6000) + "…")
    }
}

/**
 * 生图/生视频的模型族与供应商默认生成模型。
 * 聊天模型本身不能生图，但同一供应商账号通常能调它的生成模型
 * （如智谱密钥调 cogview-3-flash 免费生图、cogvideox-flash 免费生视频），
 * 所以能力按「这份配置的账号能不能生成」判定：模型本身是生成模型=✓预计，
 * 供应商有默认生成模型=△（检测不真生成防扣费，首次生成实证），
 * 都没有=?（不编，生成时明说没配）。
 */
object MediaGenSupport {
    private val imageHints = listOf(
        "cogview", "dall-e", "gpt-image", "seedream", "qwen-image",
        "wanx", "flux", "stable-diffusion", "kolors", "imagen",
        "image-gen", "text-to-image", "sdxl", "midjourney")
    private val videoHints = listOf(
        "cogvideo", "seedance", "kling", "runway", "sora", "veo",
        "wan2", "wanx-video", "hailuo", "minimax-video", "ltx-video",
        "text-to-video", "video-gen", "pika", "luma")

    fun isImageModel(model: String): Boolean {
        val m = model.trim().lowercase()
        return m.isNotEmpty() && imageHints.any { it in m }
    }

    fun isVideoModel(model: String): Boolean {
        val m = model.trim().lowercase()
        return m.isNotEmpty() && videoHints.any { it in m }
    }

    /** 这家供应商账号默认能调的生成模型（免费/便宜优先）；没有就 null，不乱猜。
     *  供应商只认 host 精确匹配，地址里含域名子串不算这家。 */
    fun providerDefault(baseUrl: String, video: Boolean): String? =
        when {
            HostGuard.isZhipu(baseUrl) ->
                if (video) "cogvideox-flash" else "cogview-3-flash"
            HostGuard.isOpenAi(baseUrl) ->
                if (video) "sora-2" else "gpt-image-1"
            HostGuard.isArk(baseUrl) ->
                if (video) "doubao-seedance-1-0-lite-t2v-250428"
                else "doubao-seedream-4-0-250828"
            HostGuard.isSiliconFlow(baseUrl) ->
                if (video) null else "Kwai-Kolors/Kolors"
            else -> null
        }

    /** 预计/检测判定：最高 △（模型名像生成模型、或账号可调默认
     *  生成模型），? 看不出来。✓ 只给真生成成功后回写的实证
     *  （MediaGen.recordOutcome），猜的永远不给 ✓。 */
    fun guess(baseUrl: String, model: String, video: Boolean): String = when {
        if (video) isVideoModel(model) else isImageModel(model) ->
            ModelCapabilities.PARTIAL
        providerDefault(baseUrl, video) != null -> ModelCapabilities.PARTIAL
        else -> ModelCapabilities.UNKNOWN
    }

    /** 这份配置实际生成时用的模型名：本身是生成模型就用它，否则用供应商默认。 */
    fun routeModel(baseUrl: String, model: String, video: Boolean): String? =
        when {
            if (video) isVideoModel(model) else isImageModel(model) ->
                model.trim()
            else -> providerDefault(baseUrl, video)
        }
}

/** 模型是否支持工具调用的自动判断。直达路由（第一层）永远不受影响。 */
object ModelToolSupport {
    enum class Verdict { SUPPORTED, UNSUPPORTED, UNKNOWN }

    // 已知纯聊天/非对话模型：不带工具，免得接口直接报错
    private val unsupportedExact = setOf(
        "glm-4-flash", "glm-4v-flash", "glm-4.6v-flash"
    )
    private val unsupportedPrefixes = listOf("glm-4v", "glm-4.6v")
    private val unsupportedHints = listOf(
        "embedding", "rerank", "whisper", "tts", "text-embedding",
        "cogview", "cogvideo", "stable-diffusion", "dall-e"
    )
    // 已知支持工具调用的模型族
    private val supportedHints = listOf(
        "glm-4.7", "glm-5", "glm-4-plus", "glm-4-long", "glm-4.5", "glm-4.6",
        "doubao-seed", "doubao-1.5", "doubao-pro", "doubao-lite",
        "qwen3", "qwen2.5", "qwen-plus", "qwen-max", "qwen-turbo", "qwq",
        "deepseek-chat", "deepseek-v3", "deepseek-v4", "deepseek-r1",
        "gpt-4", "gpt-5",
        "claude", "gemini", "kimi", "moonshot", "minimax", "abab",
        "ernie", "hunyuan", "spark", "step-", "yi-", "llama-3", "llama-4",
        "mistral", "grok", "command-r"
    )

    /**
     * 只回工具选择的专用模型（如 ScaleDown toolcall/toolcall-fast）：
     * 请求必须带非空 tools，不能聊天、看图答题或思考。
     * 检测/测试/拉列表自动识别都要带 tools 发，不能拿纯聊天请求判它不可用。
     */
    fun isToolOnlyModel(baseUrl: String, model: String): Boolean {
        val m = model.trim().lowercase()
        return m.startsWith("toolcall") &&
            (HostGuard.isScaleDown(baseUrl) || m == "toolcall")
    }

    /** 接口报错是不是在说「必须带 tools、只回工具选择」：是就带 tools 重测，
     *  不能当成地址/密钥/模型不对直接判失败（ScaleDown toolcall 实测 400 原文）。 */
    fun looksLikeToolsRequired(code: Int, detail: String?): Boolean {
        if (code !in listOf(400, 404, 422)) return false
        val d = (detail ?: "").lowercase()
        if (d.isEmpty()) return false
        return ("requires a non-empty" in d && "tools" in d) ||
            ("only respond with a tool" in d) ||
            ("tools" in d && "required" in d &&
                listOf("non-empty", "must", "missing", "provide")
                    .any { it in d }) ||
            ("必须" in d && "tools" in d)
    }

    /** 接口报错是不是在明确说流式不支持：是就关流式重试一次，不判模型不可用。 */
    fun looksLikeStreamUnsupported(code: Int, detail: String?): Boolean {
        if (code !in listOf(400, 404, 422)) return false
        val d = (detail ?: "").lowercase()
        return "stream" in d && listOf("not supported", "unsupported",
            "unknown", "unrecognized", "unexpected", "invalid",
            "not allowed", "不支持").any { it in d }
    }

    fun verdict(model: String, learned: Boolean?): Verdict {
        val m = model.trim().lowercase()
        if (m.isEmpty()) return Verdict.UNKNOWN
        // toolcall 专用模型必然支持（且只支持）工具选择，学到的「不支持」
        // 多半是以前没带 tools 测出来的假结果，不能压过它
        if (m.startsWith("toolcall")) return Verdict.SUPPORTED
        // 实测学到的「不支持」最优先：名字看着支持但接口拒绝过，就别每次重试浪费
        if (learned == false) return Verdict.UNSUPPORTED
        if (m in unsupportedExact || unsupportedPrefixes.any { m.startsWith(it) } ||
            unsupportedHints.any { it in m }
        ) return Verdict.UNSUPPORTED
        if (supportedHints.any { it in m }) return Verdict.SUPPORTED
        // o1/o3/o4 这类短名要整段对上，避免误伤名字里恰好含这几个字母的模型
        if (Regex("(^|[-_/])(o1|o3|o4)([-_]|$)").containsMatchIn(m)) return Verdict.SUPPORTED
        // 名字看不出来时用学到的结果；还没学到就先试（失败会自动关并记住）
        return if (learned == true) Verdict.SUPPORTED else Verdict.UNKNOWN
    }

    /** 是否在请求里带 tools：支持和未知都带（未知靠失败自动关兜底），纯聊天不带。 */
    fun shouldSendTools(baseUrl: String, model: String, learned: Boolean?): Boolean =
        verdict(model, learned) != Verdict.UNSUPPORTED

    /** 按模型名预计能力徽章：工具/看图/思考，? 表示名字看不出来、要实测。
     *  预计最高 △，✓ 只给真测/真生成成功的实证，不拿名字冒充。 */
    fun guessBadges(baseUrl: String, model: String):
        List<Pair<String, String>> {
        val m = model.trim().lowercase()
        val tools = when (verdict(model, null)) {
            Verdict.SUPPORTED -> ModelCapabilities.PARTIAL
            Verdict.UNSUPPORTED -> ModelCapabilities.NO
            Verdict.UNKNOWN -> ModelCapabilities.UNKNOWN
        }
        val visionHints = listOf("glm-4v", "glm-4.6v", "vision", "-vl", "vl-",
            "gpt-4o", "gpt-5", "claude", "gemini", "qwen2.5-vl", "qwen-vl",
            "doubao-seed", "llama-4", "pixtral", "minicpm-v")
        // toolcall 只回工具选择，看图/思考预计直接标✕，不显示 ? 误导
        val vision = when {
            isToolOnlyModel(baseUrl, model) -> ModelCapabilities.NO
            visionHints.any { it in m } -> ModelCapabilities.PARTIAL
            else -> ModelCapabilities.UNKNOWN
        }
        val thinking = when (ThinkingSupport.kind(baseUrl, model)) {
            ThinkingSupport.Kind.NONE -> ModelCapabilities.NO
            ThinkingSupport.Kind.UNKNOWN -> ModelCapabilities.UNKNOWN
            else -> ModelCapabilities.PARTIAL
        }
        return listOf("工具" to tools, "看图" to vision, "思考" to thinking,
            "生图" to MediaGenSupport.guess(baseUrl, model, false),
            "生视频" to MediaGenSupport.guess(baseUrl, model, true))
    }

    /** 按模型名预计能力一行字（拉模型列表时显示，点「检测」实测后以实测为准）。 */
    fun guessSummary(baseUrl: String, model: String): String =
        "预计 " + guessBadges(baseUrl, model).joinToString(" · ") {
            (label, state) -> label + ModelCapabilities.mark(state)
        }

    /** 设置页一行说明，让用户知道当前是自动开还是自动关，不用自己拨开关。 */
    fun statusText(model: String, learned: Boolean?): String = when (verdict(model, learned)) {
        Verdict.SUPPORTED -> "工具调用：自动开（当前模型支持）"
        Verdict.UNSUPPORTED -> "工具调用：自动关（当前模型纯聊天，直达工具照常用）"
        Verdict.UNKNOWN -> "工具调用：自动判断（先试，不支持会自动关）"
    }

    /**
     * 接口报错是不是在明确说工具不支持：是的话自动关掉重试一次，不盲重试其他错误。
     * 必须有「工具/函数 + 不支持」这类明确说法；普通参数错误（如模型名写错、
     * 工具参数形状不对）不能误判，否则会把工具永久关掉还掩盖真错误。
     */
    fun looksLikeToolsUnsupported(code: Int, detail: String?): Boolean {
        if (code !in listOf(400, 404, 422)) return false
        val d = (detail ?: "").lowercase()
        if (d.isEmpty()) return false
        val patterns = listOf(
            Regex("(tool|function)[^\\n]{0,60}(not supported|unsupported|does not support|isn't supported|not allowed|not available)"),
            Regex("(does not support|do not support|not support|unsupported)[^\\n]{0,60}(tool|function)"),
            Regex("(unknown|unrecognized|unexpected) (parameter|field|argument)[: ]+\"?(tools|tool_choice|functions)\"?"),
            Regex("(tools|tool_choice|functions) (is|are) not (a )?(valid|supported|allowed|recognized)"),
            Regex("不支持[^\\n]{0,20}(工具|函数)"),
            Regex("(工具|函数)[^\\n]{0,20}不支持")
        )
        return patterns.any { it.containsMatchIn(d) }
    }
}

/**
* 假工具调用拦截：纯聊天模型（或忽略 tools 的接口）会把「工具·网页搜索」
* 这类调用过程写进正文，看起来像在执行，其实什么都没跑、也没拿到结果。
* 这里只认明确的冒充形状；用户真在问工具原理/清单时不拦，
* 模型老实说「不能调用工具」也不拦。
*/
object FakeToolCallGuard {
    const val replacement: String =
        "这条回复只是把工具写成了文字，没有真正执行，也没有拿到结果。" +
        "请说直达触发词（如「搜索…」「打开…」「查看附近的酒店」），" +
        "或切换支持工具的模型再问。"

    const val falseToolScopeReplacement: String =
        "刚才那句工具范围说错了：核心工具和插件工具都在本机同一份" +
        "工具清单里，支持工具的模型都能真调用，不是只有核心几个。" +
        "问「检查所有工具插件」会直接列本机真清单。"

    private val toolMarker = Regex(
        "(?m)^\\s*[-*•]?\\s*工具[·:：]\\s*\\S+")
    private val textualCall = Regex(
        "(?is)(<tool_call>|\"tool_calls\"\\s*:|" +
        "\\{\\s*\"name\"\\s*:\\s*\"[a-z][a-z0-9_]*\"\\s*," +
        "\\s*\"arguments\"\\s*:)")
    private val fakeIntent = Regex(
        "(我需要使用|我将使用|我会使用|现在我将使用|我来使用|" +
        "正在调用|马上调用|我来调用|我将进行搜索|我来搜索一下|" +
        "正在搜索|正在查询)")
    // 直达标注是系统在工具真跑完后才加的，模型正文里
    // 出现必然是仿冒。变体也要认：空格/零宽/半角括号/冒号分隔、
    // 「直 达 执 行」拆字、失败标注。归一化时去掉全部空白和零宽
    // 字符再匹配；用户话里含「直达执行」也不整体放行——讨论这个
    // 标注时模型照样不许把标签写进正文冒充系统记录。
    private val directLabel = Regex(
        "[【\\[〔（(]直达执行(失败|有失败)?[^】\\]）)]{0,24}[】\\]）)]" +
        "|直达执行(失败)?[·:：]")
    private val directLabelStrip = Regex(
        "[【\\[〔（(]\\s*直\\s*达\\s*执\\s*行\\s*(失败|有失败)?" +
        "\\s*[·:：|｜\\-—/、,，]?[^】\\]）)]*[】\\]）)]")
    private val zeroWidth = Regex("[\\u200B-\\u200D\\uFEFF\\u2060]")
    // 模型曾把核心工具误说成「服务端本轮只给 4 个」，又把其余
    // 插件工具说成不在会话/中转接口里、调不了。实际 tools 参数
    // 给的是核心+已启用插件同一份清单；这类假分层正文要拦，
    // 历史里也要换成纠正说明，不能继续喂回去让它照着说。
    private val falseToolScope = Regex(
        "(只有|仅有|就只有|只能调用|能真正调用的工具只有|真正能调用的工具只有)" +
            "[^。！？\\n]{0,40}(4|四)\\s*个|" +
            "(其余|其他|剩下)[^。！？\\n]{0,30}(插件|工具)" +
            "[^。！？\\n]{0,50}(调不了|不能调用|无法调用|不在[^。！？\\n]{0,20}" +
            "(清单|接口|会话|中转)|直达层|没挂|未接入)|" +
            "(插件工具|插件)[^。！？\\n]{0,40}" +
            "(不在[^。！？\\n]{0,20}(清单|接口|会话|中转)|没挂|未接入|" +
            "调不了|不能调用|无法调用)")

    fun hasFalseToolScope(text: String): Boolean =
        falseToolScope.findAll(text).any { m ->
            val before = text.substring(
                maxOf(0, m.range.first - 12), m.range.first)
            // 「不是只有 4 个」是在纠正假说法，不拦
            listOf("不是", "并非", "不止", "不只有", "并非只有")
                .none { it in before }
        }

    fun replacementFor(text: String): String =
        if (hasFalseToolScope(text)) falseToolScopeReplacement
        else replacement

    /** 去零宽+全部空白后的紧凑形，只用于认仿冒标注。 */
    private fun compact(text: String): String =
        text.replace(zeroWidth, "").replace(Regex("\\s+"), "")

    fun hasDirectLabel(text: String): Boolean =
        directLabel.containsMatchIn(compact(text))

    /** 剥掉正文里的直达标注（含变体），其余原文保留。 */
    fun stripDirectLabels(text: String): String =
        text.replace(zeroWidth, "").replace(directLabelStrip, "")

    /** 系统给真直达结果加的标注：失败必须带失败字样，不与成功同形。 */
    fun directLabel(name: String, ok: Boolean): String =
        if (ok) "【直达执行·" + name + "】"
        else "【直达执行失败·" + name + "】"

    /** 队列标注按真实成败改写：有失败就不许只写「直达执行」。 */
    fun queueLabel(label: String, okCount: Int, failCount: Int): String =
        if (label.isEmpty() || failCount <= 0) label
    else label.replaceFirst("【直达执行·", "【直达执行·有失败·") +
        "（成功 " + okCount + " 件，失败 " + failCount + " 件）"

    /** 「前面 N 件」按成败分开报，失败件不许混进「已办完」。 */
    fun doneCountsText(results: List<Triple<String, Boolean, String>>):
    String {
        val real = results.filter { it.first.isNotEmpty()}
        if (real.isEmpty()) return ""
        val ok = real.count { it.second}
        val fail = real.size - ok
        return "前面成功 " + ok + " 件" +
            (if (fail > 0) "，失败 " + fail + " 件" else "") + "。"
    }

    // 无工具调用却声称已办成：用户刚让办事，模型正文直接
    // 「已删除…12 个」「删好了」「已发送微信」「已打开微信」。
    // 完成式扩到常见动作，但逐个匹配核上下文防误伤：否定
    // （未删除/没删）、假设（如果已打开…）、教程（已打开后点…）、
    // 复述他人（你已删除）、引用原话、问词义/翻译，都不拦。
    private val claimVerbs =
        "删除|删掉|清理|清除|打开|发送|发给|设好|设置好|设置|移动|" +
        "复制|保存到|保存|新建|创建|关闭|关掉|启动|拨打|提醒好|" +
        "下载好|安装好|卸载|改好|写好|记好"
    private val fakeClaim = Regex(
        "(已|已经)(为您|为你|帮您|帮你)?(" + claimVerbs + ")|" +
        "(删|清理|清除|发送|发|打开|关闭|设置|保存|移动|复制|" +
        "新建|创建|下载|安装)(好了|完了|成功了)|" +
        "(删除|发送|打开|清理|设置|保存)成功|" +
        // 口语完成式：搞定了/办好了/删除完毕/文件都删了/
        // 全部清理完了/删干净了——没调工具说这些同样是假报
        "(搞定|办好|弄好|处理好|办完|弄完|处理完)(了|啦)|" +
        "(删除|清理|清除|发送|打开|保存|设置|移动|复制|下载|" +
        "安装|卸载|关闭)(完毕|完成)|" +
        "(都|全都|全部)(删|清理|清除|打开|关)(了|完了|好了|掉)|" +
        "(删|清理)(光了|干净了)")
    private val claimDetail = Regex(
        "\\d+\\s*(个|项|条|MB|GB|KB|mb|gb|kb|%)|腾出|共\\s*\\d")
    private val userActionHints = listOf(
        "删", "清理", "清除", "打开", "发送", "发给", "发微信",
        "移动", "复制", "保存", "新建", "创建", "提醒", "设置",
        "关闭", "关掉", "启动", "拨", "下载", "安装", "卸载",
        "改", "写", "记", "全部", "都办", "办好", "搞定",
        "处理", "弄好", "办完")

    /** 正文里有没有「已办成」式声称（逐个匹配核上下文）。 */
    fun containsCompletionClaim(text: String, userText: String = ""):
    Boolean {
        val u = userText.trim()
        // 问词义/翻译/解释时复述完成式是正常回答
        if (listOf("什么意思", "翻译", "怎么读", "解释一下这句",
            "这句话").any { it in u}) return false
        // 问过去发生没有（上次删了吗）是查历史，不是让现在办事
        val askingPast = listOf("上次", "昨天", "之前", "刚才删",
            "有没有删", "删了没", "是否已", "是不是已")
        .any { it in u}
        val userAsked = userActionHints.any { it in u} &&!askingPast
        for (m in fakeClaim.findAll(text)) {
            // 用户原话里就有这句：多半在复述/讨论，不拦
            if (u.isNotEmpty() && m.value in u) continue
            val before = text.substring(
                maxOf(0, m.range.first - 16), m.range.first)
            val after = text.substring(m.range.last + 1,
                minOf(text.length, m.range.last + 9))
            // 否定/假设/引用/复述他人：不是声称自己办成了
            if (listOf("如果", "假如", "假设", "要是", "比如",
                    "例如", "所谓", "「", "“", "『")
                    .any { it in before } ||
                listOf("未", "没", "没有", "还没", "尚未", "无法", "不能",
                    "办不了", "未执行", "没有真正", "你", "他", "她",
                    "等", "等我", "等你")
                    .any { before.endsWith(it) })
                continue
            // 教程式「已打开微信后，点击…」不是声称已打开
            if (after.startsWith("后") || after.startsWith("之后") ||
                after.startsWith("的情况下") ||
                Regex("^.{0,6}(后|之后)[，,]").containsMatchIn(after))
                continue
            // 疑问/条件式不是声称办成：「搞定了吗」「搞定了就告诉我」
            // 「文件都删了的话…」是问句/假设，不拦
            if (after.startsWith("吗") || after.startsWith("么") ||
                after.startsWith("？") || after.startsWith("?") ||
                after.startsWith("就") || after.startsWith("的话") ||
                after.startsWith("再"))
                continue
            if (userAsked || m.range.first <= 12 ||
                claimDetail.containsMatchIn(text)) return true
        }
        return false
    }

    /**
    * [allowClaim] 只给「真工具结果汇总解读」用：复述已删除 N 个
    * 是真的，不按假声称拦；但仿冒直达标注照样拦，不整体放行。
    */
    fun looksLike(text: String, userText: String = "",
        allowClaim: Boolean = false): Boolean {
        if (text.isBlank()) return false
        val u = userText.trim()
        if (hasDirectLabel(text)) return true
        if (hasFalseToolScope(text)) return true
        if (!allowClaim && containsCompletionClaim(text, u)) return true
        // 用户真在问工具/能力本身，列清单或讲原理不是假调用
        if (listOf("工具", "功能", "能力").any { it in u} &&
            listOf("什么", "哪些", "清单", "能做", "原理", "怎么",
            "例子", "区别").any { it in u}) return false
        if (toolMarker.containsMatchIn(text) ||
            textualCall.containsMatchIn(text)) return true
        // 老实交代办不了的不是假调用
        if (listOf("不能调用工具", "无法调用工具", "没有真正调用",
            "办不了", "纯聊天模型").any { it in text}) return false
        return fakeIntent.containsMatchIn(text) &&
            ("工具" in text || "请稍等" in text)
    }

    /** 发给模型前清洗旧助手回复，断掉假调用的模仿链。 */
    fun sanitizeAssistantHistory(text: String): String {
        // 真直达结果的标注也剥掉再喂模型：标注格式留在历史里，
        // 模型会照着仿冒假报完成。剥标注保留正文；但无来源的
        // 「已删除 N 个」式正文降级未核实，不替它担保（真结果
        // 正文不毁，只加未核实前缀）；假形状整条替换。
        val hadLabel = hasDirectLabel(text)
        val noLabel = stripDirectLabels(text).trim()
        if (hasFalseToolScope(noLabel))
            return "（上一条关于工具范围的说法不准确，已纠正：" +
                "核心和插件工具都在同一份清单里，支持工具的模型" +
                "都能真调用；具体数量以本机能力清单为准。）"
        val lines = noLabel.lines()
        val markerLines = lines.count { toolMarker.containsMatchIn(it)}
        if (markerLines >= 2) {
            val kept = lines.filterNot { toolMarker.containsMatchIn(it)}
            .joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()
            return kept.ifBlank {
                "（上一条只是工具清单文字，没有真正调用工具。）"
            }
        }
        if (textualCall.containsMatchIn(noLabel) ||
            (toolMarker.containsMatchIn(noLabel) &&
            fakeIntent.containsMatchIn(noLabel)))
        return "（上一条只是把工具写成文字，没有真正调用，也没有拿到结果。）"
        if (containsCompletionClaim(noLabel) &&
            claimDetail.containsMatchIn(noLabel)) {
            return if (hadLabel)
            "（未核实：以下声称已办成，但没有可核对的工具结果来源）\n" +
                noLabel
            else "（上一条声称已办成，但没有真正调用工具，未核实。）"
        }
        if (hadLabel && containsCompletionClaim(noLabel))
        return "（未核实：以下声称已办成，但没有可核对的工具结果来源）\n" +
            noLabel
        if (looksLike(noLabel))
        return "（上一条只是把工具写成文字，没有真正调用，也没有拿到结果。）"
        return noLabel
    }
}

/**
* 短句确认删除的意图判断（主/通话/唤醒三处共用）：
* 「好删/删了它/把这些删了/上面那些全删」这类没范围的短句，
* 范围从上一条助手回复取（contextualDeleteText 合成真指令）。
* 这里只判意图和给规范说法；取不出范围/插件关闭时调用方必须
* 系统明说未执行，不许落回模型让它假报。否定（不要全删）不合成。
*/
object ContextualDelete {
    private val cleanRe = Regex("[\\s，。！？、,.!?~～]")
    private val intentRe = Regex(
        "^(好|好的|嗯|行|可以|那就)?(现在就|现在)?(把)?" +
        "(上面那些|上面这些|刚才那些|刚才这些|这些|那些|它们|它)?" +
        "(全部|全都|全|都)?(给我)?" +
        "(删|删除|删掉|清理|清除)(了|掉|吧|了它|了它们)?$|" +
        "^(删了它|删了它们|就删这些|就删那些|确认删除|确认删)$")

    fun isShortIntent(userText: String): Boolean {
        val clean = userText.trim().replace(cleanRe, "")
        if (clean.isEmpty() || clean.length > 12) return false
        // 否定不合成：「不要全删/别删/先别删/保留」走正常聊天
        if (listOf("不要", "别", "不用", "先不", "不删", "保留",
            "等等", "等一下").any { it in clean}) return false
        return intentRe.matches(clean)
    }

    /** 喂给 contextualDeleteText 的规范短句（它只认固定说法）。 */
    fun canonical(userText: String): String {
        val clean = userText.trim().replace(cleanRe, "")
        return if (listOf("全", "都", "这些", "那些", "它们")
        .any { it in clean}) "全部删除" else "删除"
    }

    /**
    * 上一条是直达失败时允许重试：剥掉标注把失败正文喂回去取
    * 范围；上一条是直达成功返回 null（已删过，不重复删）；
    * 不是直达结果原样返回。上一条明确说别删/不能删也返回
    * null，不拿模型散文里的范围硬删。
    */
    fun prevForRetry(lastAssistant: String?): String? {
        val prev = lastAssistant?.trim().orEmpty()
        if (prev.isEmpty()) return null
        if (listOf("不要删除", "别删", "不建议删", "不能删",
            "不要全删").any { it in prev}) return null
        if (!FakeToolCallGuard.hasDirectLabel(prev) &&
            !prev.startsWith("【直达执行")) return prev
        val body = FakeToolCallGuard.stripDirectLabels(prev).trim()
        val failed = listOf("失败", "未执行", "没删", "未删除",
            "无法", "不能", "报错", "没找到", "不存在", "已停止",
            "已取消", "没有返回结果").any { it in body}
        val succeeded = FakeToolCallGuard
        .containsCompletionClaim(body) ||
            listOf("已删除", "删好了", "删除完成", "清理完成")
        .any { it in body}
        return if (failed &&!succeeded) body else null
    }

    /** 短句删除没真执行时的系统明说（不落模型）。 */
    fun notExecutedText(lastAssistant: String?,
        pluginOff: Boolean): String {
        val prev = lastAssistant?.trim().orEmpty()
        return when {
            pluginOff ->
                "没删：删文件插件现在是关的，未执行。" +
                "去设置里打开文件管理插件，或说清要删哪个文件。"
            (FakeToolCallGuard.hasDirectLabel(prev) ||
                prev.startsWith("【直达执行")) &&
                prevForRetry(prev) == null ->
                "没重复删：上一条已经是直达执行结果，未再执行。" +
                "还要删别的请说清文件名或范围。"
            else ->
                "没删：这句没说清删什么，上一条里也取不出明确范围，" +
                "未执行。请说清要删哪个文件或哪类文件" +
                "（如「删除下载目录全部apk」）。"
        }
    }
}
