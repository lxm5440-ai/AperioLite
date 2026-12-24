package com.xlm.aperiolite.data

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexData1 by lazy { Regex("(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2}):(\\d{2})") }
internal val cachedRegexData2 by lazy { Regex("\\s+") }
internal val cachedRegexData3 by lazy { Regex("page_-?\\d+\\.json") }
internal val cachedRegexData4 by lazy { Regex("[A-Za-z0-9-]+") }
internal val cachedRegexData5 by lazy { Regex(
                                "(tool_support_|thinking_off_|stream_off_)" +
                                    "[0-9a-f]{32}") }

/**
 * 一条消息。at 是这条回复完成时刻（毫秒，0=旧记录没记，不编时间）；
 * trace 是这条回复的详细过程（每行「时刻毫秒\t这一步干了什么」，
 * 界面默认收起、点开才全展开），随消息存盘/备份，重启还在。
 * trace 只给用户看，绝不喂回模型（historyForModel 会剥掉）。
 *
 * @Immutable 约定（性能攒批）：字段全 val，attachments/variants
 * 按不可变 List 用——全仓核查无原地 add/remove/下标赋值，
 * 改内容一律 copy 换新列表；以后谁原地改列表，Compose 会
 * 误判参数没变跳过重组，气泡就不刷新了，禁止这么写。
 */
@Immutable
data class Msg(val role: String, val text: String,
    val at: Long = 0L, val trace: String = "",
    // 结构化附件记录（名称/类型/大小/来源/引用，本体不进历史）；
    // 旧记录没有时从正文标记迁移，见 Attachments.kt
    val attachments: List<MsgAttachment> = emptyList(),
    // 消息变体：同一回复多版，正文恒等于当前选中版，
    // 见 MessageVariants.kt；老数据为空=单版
    val variants: List<MsgVariant> = emptyList(),
    val variantIndex: Int = 0)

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
@Immutable
data class SidebarShortcut(
    val id: String, val title: String, val kind: String,
    val target: String, val arg: String = ""
)

/** 应用接入（AP1 式）：用户自选接入哪些应用，未接入 Aperio 不操作。
 * level: open 只打开 / window 可小窗 / operate 可按授权操作（滑动点击返回）。 */
@Immutable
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
@Immutable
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
@Immutable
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
 * context 按不可变 List 用（同 Msg 约定，改走 copy 换新列表）。
 */
@Immutable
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
    val m = cachedRegexData1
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
 * msgs 按不可变 List 用（同 Msg 约定，改走 copy 换新列表）。
 */
@Immutable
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
            ?.text?.replace(cachedRegexData2, " ")?.trim()
            ?.substringBefore("[附照片")?.trim().orEmpty()

    fun displayTitle(): String =
        title.trim().ifEmpty { firstLine().take(18) }.ifEmpty { "新对话" }
}

/** 一个模型接口配置（像 AP1 多配置）：密钥不在这里，只在 Store 内部加密串里。 */
@Immutable
data class ModelProfile(
    val id: String, val name: String, val baseUrl: String,
    val model: String, val voiceModel: String, val thinking: String,
    val testState: String = "", val testAt: Long = 0L, val testMsg: String = "",
    val caps: ModelCapabilities = ModelCapabilities()
)

/**
 * 长按删除模型配置的纯逻辑：删当前切到哪份、删光落到什么状态、
 * 删完怎么明说。Store 只负责落盘，判定全在这里可单测。
 * 删光不留空列表（全应用按「总有一份当前配置」写）：落一份
 * 地址/模型/密钥全空的「未配置」占位，聊天会因没填接口明说，
 * 用户点添加供应商或编辑就能重新配，不假装还有模型可用。
 */
object ModelProfileDelete {
    const val UNCONFIGURED_NAME = "未配置"

    /** 地址和模型都空 = 未配置占位（删光后落的那份）。 */
    fun isUnconfigured(p: ModelProfile): Boolean =
        p.baseUrl.isBlank() && p.model.isBlank()

    /**
     * 删当前后切到哪份：优先地址+模型+密钥齐全的可用配置，
     * 其次地址+模型齐全（可能免密钥），再不行剩下第一份；
     * 一份不剩返回 null（走未配置占位）。
     */
    fun pickNextId(
        rest: List<ModelProfile>, hasKey: (String) -> Boolean
    ): String? =
        rest.firstOrNull {
            it.baseUrl.isNotBlank() && it.model.isNotBlank() && hasKey(it.id)
        }?.id ?: rest.firstOrNull {
            it.baseUrl.isNotBlank() && it.model.isNotBlank()
        }?.id ?: rest.firstOrNull()?.id

    /**
     * 删完的人话提示。nextName 空 = 已无其他配置、回到未配置；
     * wasCurrent=false 时当前没变，只报删了哪份。
     */
    fun notice(deletedName: String, nextName: String,
               wasCurrent: Boolean): String = when {
        nextName.isEmpty() -> "已删除「" + deletedName +
            "」，现在没有模型配置了，点「添加供应商」重新配一份"
        wasCurrent -> "已删除「" + deletedName +
            "」，已自动切到「" + nextName + "」"
        else -> "已删除「" + deletedName + "」，当前配置不变"
    }
}

/**
 * 一份模型配置实测出的能力范围（AP1 式检测，点「测试」真发小请求测）。
 * 每项 yes 支持 / no 不支持 / partial 部分 / unknown 未证实；
 * checkedAt=0 表示还没检测过。结果真影响聊天：工具 no 就不带工具、
 * 思考 no 就不传原生参数、看图 no 附照片时提前明说。
 */
@Immutable
data class ModelCapabilities(
    val chat: String = UNKNOWN, val tools: String = UNKNOWN,
    val vision: String = UNKNOWN, val thinking: String = UNKNOWN,
    val stream: String = UNKNOWN, val contextTokens: Long = 0L,
    val checkedAt: Long = 0L, val note: String = "",
    // 生图/生视频：检测时不真生成（防扣费），按模型族/供应商判定为 △，
    // 第一次真生成成功回写 ✓、被接口明确拒绝回写 ✕
    val imageGen: String = UNKNOWN, val videoGen: String = UNKNOWN,
    // 能力标签（第一批）：这份配置一轮最多带几个工具、请求超时
    // 多少毫秒。0 = 未测/未定，按模型族给保守默认（见
    // effectiveMaxTools），不拿猜的当实测写回。
    val maxTools: Int = 0, val timeoutMs: Long = 0L
) {
    /**
     * 实际带工具上限（2026-12-24 与短名单同口径：默认
     * 32、重任务 heavy 48、模型说不够用 widen 64，与
     * ModelShortlist.DEFAULT_PICK_LIMIT/MAX_PICKED 对齐，
     * 不再默认 12/16 把真工具筛在名单外让模型误报办不
     * 了）。实测接口真上限（maxTools>0）永远尊重，heavy/
     * widen 也不突破——接口真带不了硬塞只会整轮报错，
     * 那是能力事实不是规则限制。PARTIAL 弱模型减半但
     * 同样随 heavy/widen 放宽；tools=NO 不带。
     */
    fun effectiveMaxTools(heavy: Boolean = false,
                          widen: Boolean = false): Int = when {
        tools == NO -> 0
        maxTools > 0 -> maxTools.coerceIn(1, 64)
        tools == PARTIAL -> when {
            widen -> 32; heavy -> 24; else -> 16 }
        widen -> 64
        heavy -> 48
        else -> 32
    }

    /** 实际请求超时：实测值优先，未测给 120 秒慢模型余量。 */
    fun effectiveTimeoutMs(): Long =
        if (timeoutMs > 0) timeoutMs.coerceIn(5_000L, 300_000L)
        else 120_000L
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
        .put("img", imageGen).put("vid", videoGen)
        .put("maxTools", maxTools).put("timeoutMs", timeoutMs)
        .toString()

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
                    videoGen = clean(o.optString("vid")),
                    maxTools = o.optInt("maxTools", 0)
                        .coerceIn(0, 64),
                    timeoutMs = o.optLong("timeoutMs", 0L)
                        .coerceIn(0L, 300_000L))
            } catch (_: Exception) { ModelCapabilities() }
        }
    }
}
