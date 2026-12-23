package com.xlm.aperiolite.data

import com.xlm.aperiolite.core.AppExecutors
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
    /** 实际带工具上限：实测值优先，未测按工具能力给。
     *  审计放宽：测过支持工具的给 16、未测给 12（原 12/8
     *  漏召回明显，模型看不到工具就说办不了）；弱模型
     *  PARTIAL 仍 6，不拿弱模型冒险。 */
    fun effectiveMaxTools(): Int = when {
        tools == NO -> 0
        maxTools > 0 -> maxTools.coerceIn(1, 64)
        tools == YES -> 16
        tools == PARTIAL -> 6
        else -> 12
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

/** 恢复时解析出的一类账号（密钥仍是加密串）。 */
private data class ParsedAccount(val id: String, val server: String, val secretEnc: String)

/**
 * 恢复结果：成功与否 + 哪些密钥本机解不开、必须重填。
 * 备份里的密钥是原机 Keystore（系统保险柜）加密串，换机
 * 必然解不开；以前恢复只报「已一键恢复，密钥如失效请重填」，
 * 用户不知道哪几份失效、界面还把坏密文当已填密钥。恢复
 * 成功但有待重填项时必须逐项列出，不假成功。
 */
data class RestoreOutcome(
    val ok: Boolean,
    val needsRefill: List<String> = emptyList()
) {
    /** 给用户看的恢复结果话：待重填逐项列清并指路去哪填。 */
    fun message(): String = when {
        !ok -> "备份包校验失败，未覆盖本地数据"
        needsRefill.isEmpty() -> "已一键恢复，密钥在本机都能解开，不用重填"
        else -> "已恢复，但有 " + needsRefill.size +
            " 项密钥在本机解不开（换机恢复的加密串只能在原机解），" +
            "需要重新填写：" + needsRefill.joinToString("；") +
            "。去设置→模型配置/账号里逐项重填，填好前这些配置不能用"
    }
}

/** 一份密钥恢复后存什么、要不要重填（纯逻辑，可单测）。 */
internal data class SecretRestorePlan(
    val storedEnc: String, val needsRefill: Boolean)

/**
 * 密钥恢复决策：备份里没带密钥→不存、不算待重填（本来就
 * 没填）；带了且本机能解→原样存；带了但解不开→本机同项
 * 有可用密钥就保留本机的（重恢复不冲掉已重填的），没有
 * 就清掉坏密文并标待重填，绝不把解不开的密文存回去冒充
 * 已填。
 */
internal fun planSecretRestore(
    importedEnc: String, importedUsable: Boolean,
    localUsableEnc: String?
): SecretRestorePlan = when {
    importedEnc.isEmpty() -> SecretRestorePlan("", false)
    importedUsable -> SecretRestorePlan(importedEnc, false)
    !localUsableEnc.isNullOrEmpty() ->
        SecretRestorePlan(localUsableEnc, false)
    else -> SecretRestorePlan("", true)
}

private val VALID_ROLES = setOf("user", "assistant", "system")
private const val MAX_HISTORY_MSGS = 1000
internal const val MAX_MSG_CHARS = 20_000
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
internal fun capText(text: String, maxChars: Int): String {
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
                trace = it.trace.take(MAX_TRACE_CHARS),
                attachments = sanitizeAttachments(it.attachments),
                variants = sanitizeVariants(it.variants),
                variantIndex = it.currentVariantIndex()) }
        .map { it.alignVariant() }
    // 过程记录也占存盘体积，一并计入封顶，免得 500 条×6000 字撑爆存储
    var total = cleaned.sumOf { it.text.length + it.trace.length +
        it.variants.sumOf { v -> v.text.length + v.trace.length } +
        it.attachments.sumOf { a -> a.name.length + a.ref.length + 40 } }
    var start = 0
    while (start < cleaned.size - 1 && total > MAX_HISTORY_CHARS) {
        total -= cleaned[start].text.length + cleaned[start].trace.length +
            cleaned[start].variants.sumOf { v -> v.text.length + v.trace.length } +
            cleaned[start].attachments.sumOf {
                a -> a.name.length + a.ref.length + 40 }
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
        val atts = sanitizeAttachments(it.attachments)
        if (atts.isNotEmpty()) {
            val arr = JSONArray()
            atts.forEach { att ->
                arr.put(JSONObject()
                    .put("id", att.id).put("n", att.name)
                    .put("m", att.mime).put("s", att.sizeBytes)
                    .put("src", att.source).put("ref", att.ref)
                    .put("k", att.kind))
            }
            o.put("att", arr)
        }
        variantsToJson(it)?.let { arr ->
            o.put("var", arr).put("vi", it.currentVariantIndex())
        }
        a.put(o)
    }
    return a
}

/**
 * 从存盘 JSON 还原附件记录：att 数组坏项逐个跳过不整条陪葬；
 * 没有 att 的旧记录从正文标记迁移（大小未知记 0 不编数）。
 */
internal fun attachmentsFromJson(o: JSONObject,
                                 text: String): List<MsgAttachment> {
    val arr = o.optJSONArray("att")
    if (arr != null) {
        val out = mutableListOf<MsgAttachment>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val name = a.opt("n") as? String ?: continue
            out += MsgAttachment(
                id = (a.opt("id") as? String).orEmpty(),
                name = name,
                mime = (a.opt("m") as? String).orEmpty(),
                sizeBytes = a.optLong("s", 0L).coerceAtLeast(0L),
                source = (a.opt("src") as? String).orEmpty(),
                ref = (a.opt("ref") as? String).orEmpty(),
                kind = (a.opt("k") as? String).orEmpty())
        }
        val clean = sanitizeAttachments(out)
        if (clean.isNotEmpty()) return clean
    }
    return legacyAttachmentsFromText(text)
}

/** 从存盘 JSON 还原一条消息（含回复时间/过程/附件）；角色或正文坏了返回 null。 */
private fun msgFromJson(o: JSONObject): Msg? {
    val role = o.opt("r") as? String ?: return null
    val text = o.opt("t") as? String ?: return null
    if (role !in VALID_ROLES || text.isBlank()) return null
    val (vars, vi) = variantsFromJson(o)
    return Msg(role, text,
        at = o.optLong("at", 0L).coerceAtLeast(0L),
        trace = (o.opt("tr") as? String)?.take(MAX_TRACE_CHARS) ?: "",
        attachments = attachmentsFromJson(o, text),
        variants = vars, variantIndex = vi).alignVariant()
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
        private val chatIo = AppExecutors.newSerial("ap2-chat-io")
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
        // 模型用量累计互斥：网络回调线程记账、设置页读，
        // Store 多实例共用一把进程级锁，防并发记账互相覆盖
        private val usageLock = Any()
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
                // 队列满主线程拒绝不崩：迁移预热丢了下次读时再载
                runCatching {
                    chatIo.execute { runCatching { loadChatPages() } }
                }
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

    /**
     * 按供应商累计的真实词元用量（接口回的 usage 才记，
     * 见 ModelUsage）：只存本机、不进备份，设置→模型页展示。
     * 记账失败静默（用量是参考，不许拖垮聊天主通路）。
     */
    fun modelUsageList(): List<ProviderUsage> =
        ModelUsage.decode(str("model_usage_v1", ""))

    fun recordModelUsage(provider: String, baseUrl: String,
                         model: String, usage: TokenUsage?) {
        if (usage == null || usage.isEmpty) return
        runCatching {
            synchronized(usageLock) {
                val next = ModelUsage.record(
                    modelUsageList(), provider, baseUrl, model,
                    usage, System.currentTimeMillis())
                sp.edit().putString("model_usage_v1",
                    ModelUsage.encode(next)).apply()
            }
        }
    }

    /** 用量清零（设置页按钮）：只清本机累计，不影响供应商额度。 */
    fun clearModelUsage() {
        synchronized(usageLock) {
            sp.edit().remove("model_usage_v1").apply()
        }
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
        HostGuard.isAnthropic(base) -> "Anthropic Claude"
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
        out.distinctBy { it.id }.take(50)
    } catch (_: Exception) {
        // 配置串坏了留底，ensureProfiles 迁移覆盖前不把原配置丢光
        stashBadRaw("model_profiles", str("model_profiles", ""))
        emptyList()
    }

    /**
     * 写全部配置+当前，并把当前一份镜像回旧单配置键（旧版覆盖/
     * 旧备份仍读得到）。返回是否真存上：同步 commit 失败返回
     * false 并写 [saveErrorState] 明说未保存，入口不许再报成功；
     * 非密钥变更走 apply 异步落盘，内存已更新返回 true。
     */
    private fun saveProfiles(list: List<RawProfile>, currentId: String): Boolean =
        synchronized(profileLock) { saveProfilesLocked(list, currentId) }

    private fun saveProfilesLocked(list: List<RawProfile>, currentId: String): Boolean {
        val clean = list.distinctBy { it.id }.take(50)
        val cur = clean.firstOrNull { it.id == currentId } ?: clean.firstOrNull()
            ?: run {
                saveErrorState = "模型配置保存失败，未保存（配置为空）。"
                return false
            }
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
                    "模型配置保存失败，未保存，密钥可能没存上。" +
                        "检查存储后重新保存。"
                return false
            }
        } else e.apply()
        cachedProfiles = clean
        if (saveErrorState.startsWith("模型配置保存失败"))
            saveErrorState = ""
        return true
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

    /** 改当前配置，返回是否真存上（失败已写 saveErrorState 明说）。 */
    private fun updateCurrent(
        transform: (RawProfile) -> RawProfile
    ): Boolean =
        // 读-改-写整段同锁：只锁最后写入时，两处并发改配置
        // （界面改模型+后台记测试结果）会互相覆盖丢一份
        synchronized(profileLock) {
            val list = rawProfiles(); val cur = currentRaw()
            saveProfilesLocked(
                list.map { if (it.id == cur.id) transform(it) else it },
                cur.id)
        }

    fun profiles(): List<ModelProfile> = rawProfiles().map { it.pub() }

    /** 某份配置自己的密钥（测试非当前配置时用，不切换当前配置）。 */
    fun profileApiKey(id: String): String =
        decryptKey(rawProfiles().firstOrNull { it.id == id }?.keyEnc ?: "")

    /** 某份配置有没有填密钥（只看加密串在不在，不解密，配对判断/界面显示用）。 */
    fun profileHasKey(id: String): Boolean =
        rawProfiles().firstOrNull { it.id == id }?.keyEnc?.isNotEmpty() == true

    // ---- 功能模型绑定（翻译/看图/总结/选工具指定用哪份配置）----
    // 只存 role=profileId 映射（ModelRoles.encode），密钥不进绑定串；
    // 判定全在 ModelRoles 纯逻辑，这里只负责存取和把配置转候选。

    /** 当前全部角色绑定（角色 -> 配置 id）；没绑定的角色不在表里。 */
    fun modelRoleBindings(): Map<ModelRole, String> =
        ModelRoles.decode(str("model_role_bindings", ""))

    /**
     * 绑定/解绑一个角色。profileId 空=解绑（回到自动选）；
     * 非空必须配置存在且能力合这个角色，否则返回人话原因、
     * 原绑定不动。成功返回 null。绑定失效（后来删配置/清密钥）
     * 不在这里偷偷清，解析时明说并退回自动选（见 resolveModelRole）。
     */
    fun setModelRoleBinding(role: ModelRole, profileId: String?): String? =
        synchronized(profileLock) {
            val id = profileId?.trim().orEmpty()
            val next = modelRoleBindings().toMutableMap()
            if (id.isEmpty()) {
                next.remove(role)
            } else {
                val prof = profiles().firstOrNull { it.id == id }
                    ?: return@synchronized "这份模型配置不存在，未绑定"
                val why = ModelRoles.ineligibleReason(
                    role, roleCandidate(prof))
                if (why.isNotEmpty())
                    return@synchronized why + "，未绑定"
                next[role] = id
            }
            // 绑定是用户明确选择，同步落盘查结果，不假装存上了
            val ok = runCatching {
                sp.edit().putString("model_role_bindings",
                    ModelRoles.encode(next)).commit()
            }.getOrDefault(false)
            if (ok) null else "绑定保存失败，可能没存上，检查存储后重试"
        }

    private fun roleCandidate(p: ModelProfile): RoleCandidate =
        RoleCandidate(p.id, p.name, p.baseUrl, p.model,
            profileHasKey(p.id), p.caps.chat, p.caps.tools,
            p.caps.vision)

    /**
     * 解析一个角色现在用哪份配置（绑定优先、失效明说退自动、
     * 没绑定自动选，规则见 ModelRoles）。只看配置形状和有没有
     * 密钥，不解密、不发请求，界面每帧调用也便宜。
     */
    fun resolveModelRole(role: ModelRole): ModelRoles.Resolution =
        ModelRoles.resolve(role, profiles().map { roleCandidate(it) },
            currentProfile().id, modelRoleBindings()[role])

    /** 记录某份配置的测试结果，配置卡上显示成功/失败、时间和原因。 */
    fun recordProfileTest(id: String, ok: Boolean, msg: String): Boolean =
        synchronized(profileLock) { recordProfileTestLocked(id, ok, msg) }

    private fun recordProfileTestLocked(
        id: String, ok: Boolean, msg: String
    ): Boolean {
        val list = rawProfiles()
        if (list.none { it.id == id }) return false
        return saveProfiles(list.map {
            if (it.id == id) it.copy(
                testState = if (ok) "ok" else "fail",
                testAt = System.currentTimeMillis(), testMsg = msg.take(160)
            ) else it
        }, str("model_profile_current", ""))
    }

    /** 记录能力检测结果（工具/看图/思考/流式/上下文），配置卡和选模型都显示。 */
    fun recordProfileCapabilities(
        id: String, ok: Boolean, msg: String, caps: ModelCapabilities
    ): Boolean = synchronized(profileLock) {
        recordProfileCapabilitiesLocked(id, ok, msg, caps)
    }

    private fun recordProfileCapabilitiesLocked(
        id: String, ok: Boolean, msg: String, caps: ModelCapabilities
    ): Boolean {
        val list = rawProfiles()
        if (list.none { it.id == id }) return false
        return saveProfiles(list.map {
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
        if (!saveProfiles(list + r, r.id)) {
            saveErrorState = "新增模型配置未保存，检查存储后重试。"
            return null
        }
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
        if (!saveProfiles(list + copy, copy.id)) {
            saveErrorState = "复制模型配置未保存，检查存储后重试。"
            return null
        }
        return copy.pub()
    }

    fun switchProfile(id: String): Boolean =
        synchronized(profileLock) {
            val list = rawProfiles()
            if (list.none { it.id == id }) false
            else saveProfilesLocked(list, id)
        }

    /**
     * 删除一份配置（长按卡片/删除按钮共用，界面先二次确认）：
     * 只删这一份，不动其他配置和聊天记录；指向它的功能模型
     * 绑定一并清掉，不留失效绑定。删的是当前就自动切到另一份
     * 可用配置（判定见 ModelProfileDelete.pickNextId）；删光
     * 落一份全空的「未配置」占位。返回被删名和现在当前名，
     * 当前名为空串 = 已无配置回到未配置；配置不存在返回 null。
     */
    fun deleteProfile(id: String): Pair<String, String>? =
        synchronized(profileLock) { deleteProfileLocked(id) }

    private fun deleteProfileLocked(id: String): Pair<String, String>? {
        val list = rawProfiles()
        val target = list.firstOrNull { it.id == id } ?: return null
        // 只剩未配置占位本身：已经是未配置状态，没什么可删
        if (list.size == 1 &&
            ModelProfileDelete.isUnconfigured(target.pub())) return null
        val rest = list.filter { it.id != id }
        // 先存删后配置、存上了再清角色绑定：反过来配置没删成
        // 绑定先没了，用户白丢一份绑定。绑定清失败只留失效
        // 绑定（解析时明说退自动选），不把已删成的说成没删。
        val curId = str("model_profile_current", "")
        val (nextList, nextId) = if (rest.isEmpty()) {
            val blank = RawProfile(newProfileId(),
                ModelProfileDelete.UNCONFIGURED_NAME, "", "", "",
                ThinkingLevel.AUTO, "")
            listOf(blank) to blank.id
        } else {
            val nid = if (curId == id || rest.none { it.id == curId })
                ModelProfileDelete.pickNextId(rest.map { it.pub() }) { pid ->
                    rest.firstOrNull { it.id == pid }?.keyEnc
                        ?.isNotEmpty() == true
                } ?: rest.first().id
            else curId
            rest to nid
        }
        if (!saveProfiles(nextList, nextId)) {
            saveErrorState = "删除模型配置未保存，未删除，检查存储后重试。"
            return null
        }
        val bindings = modelRoleBindings()
        if (bindings.values.contains(id) &&
            !sp.edit().putString("model_role_bindings",
                ModelRoles.encode(bindings.filterValues { it != id }))
                .commit()) {
            saveErrorState = "配置已删除，但指向它的功能绑定没清掉；" +
                "用到时会明说并退回自动选。"
        }
        return target.name to
            if (rest.isEmpty()) "" else currentRaw().name
    }

    /**
     * 保存当前配置的名称/地址/模型/语音模型（密钥单独走 apiKey
     * 加密）。返回是否真存上，失败已写 saveErrorState 明说未保存。
     */
    fun updateCurrentProfile(
        name: String, base: String, modelName: String, voice: String
    ): Boolean = updateCurrent {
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
        set(v) { saveApiKey(v) }

    /** 存当前配置密钥，返回是否真存上；加密/落盘失败明说未保存。 */
    fun saveApiKey(v: String): Boolean =
        // 判变+写入同锁，防并发切换配置把密钥写到另一份上
        synchronized(profileLock) { setApiKeyLocked(v) }

    private fun setApiKeyLocked(v: String): Boolean {
            val value = v.trim()
            val changed = value != apiKey
            if (value.isEmpty()) {
                return updateCurrent {
                    it.copy(keyEnc = "",
                        testState = if (changed) "" else it.testState,
                        testAt = if (changed) 0L else it.testAt,
                        testMsg = if (changed) "" else it.testMsg,
                        caps = if (changed) "" else it.caps)
                }
            }
            val enc = SecretStore.encrypt(value)
            if (enc == null) {
                saveErrorState = "密钥加密失败，未保存，仍是旧密钥。"
                return false
            }
            return updateCurrent {
                it.copy(keyEnc = enc,
                    testState = if (changed) "" else it.testState,
                    testAt = if (changed) 0L else it.testAt,
                    testMsg = if (changed) "" else it.testMsg,
                    caps = if (changed) "" else it.caps)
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

    // ---- 可选搜索源密钥（Tavily / Google CSE）：加密存，
    // 没填就是没填，搜索工具明说不用、不假装有这个源。
    // Google CSE 还要搜索引擎 ID（cx），key 和 cx 缺一不可。
    private fun searchSecret(prefKey: String): String {
        val enc = str(prefKey, "")
        return if (enc.isEmpty()) ""
            else SecretStore.decrypt(enc) ?: ""
    }

    /** 存搜索密钥：空串=清除；加密/落盘失败返回 false，不落明文。 */
    private fun saveSearchSecret(prefKey: String, value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty())
            return commitSecret(sp.edit().remove(prefKey), "搜索密钥")
        val enc = SecretStore.encrypt(v) ?: return false
        return commitSecret(sp.edit().putString(prefKey, enc), "搜索密钥")
    }

    var searchTavilyKey: String
        get() = searchSecret("search_tavily_key_enc")
        set(v) { saveSearchSecret("search_tavily_key_enc", v) }

    fun saveSearchTavilyKey(v: String): Boolean =
        saveSearchSecret("search_tavily_key_enc", v)

    var searchGoogleKey: String
        get() = searchSecret("search_google_key_enc")
        set(v) { saveSearchSecret("search_google_key_enc", v) }

    fun saveSearchGoogleKey(v: String): Boolean =
        saveSearchSecret("search_google_key_enc", v)

    var searchGoogleCx: String
        get() = searchSecret("search_google_cx_enc")
        set(v) { saveSearchSecret("search_google_cx_enc", v) }

    fun saveSearchGoogleCx(v: String): Boolean =
        saveSearchSecret("search_google_cx_enc", v)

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

    /**
     * 系统助手面板（问当前屏幕）设置：模型默认跟随聊天当前
     * 配置（assistProfileId 空），可单独指定一份配置 id；
     * 思考默认快速（低思考，面板问答要快）；朗读默认开，
     * 面板里可关。判定/人话在 core/AssistScreen，面板层
     * 读写这里，不另开 prefs 文件。
     */
    var assistProfileId: String
        get() = str("assist_profile_id", "")
        set(v) {
            sp.edit().putString("assist_profile_id",
                v.trim().take(80)).apply()
        }
    var assistThinking: String
        get() = str("assist_thinking", ThinkingLevel.FAST).let {
            if (ThinkingLevel.all.any { t -> t.first == it }) it
            else ThinkingLevel.FAST
        }
        set(v) {
            sp.edit().putString("assist_thinking",
                if (ThinkingLevel.all.any { it.first == v }) v
                else ThinkingLevel.FAST).apply()
        }
    var assistReadAloud: Boolean
        get() = bool("assist_read_aloud", true)
        set(v) {
            sp.edit().putBoolean("assist_read_aloud", v).apply()
        }

    /** 播报声音：语速默认 1.15（比系统默认快一截，
     *  用户反馈说话慢）；音调/音量默认 1.0；声音名空=
     *  系统中文默认声。键名与朗读设置工具共用，
     *  SentenceSpeaker 每句现读，改完下一句生效。 */
    var ttsRate: Float
        get() = safeFloat("ap1_tts_rate", 1.15f, 0.7f, 1.8f)
        set(v) { putSafeFloat("ap1_tts_rate", v, 1.15f, 0.7f, 1.8f) }
    var ttsPitch: Float
        get() = safeFloat("ap1_tts_pitch", 1f, 0.7f, 1.4f)
        set(v) { putSafeFloat("ap1_tts_pitch", v, 1f, 0.7f, 1.4f) }
    var ttsVolume: Float
        get() = safeFloat("ap1_tts_volume", 1f, 0.2f, 1f)
        set(v) { putSafeFloat("ap1_tts_volume", v, 1f, 0.2f, 1f) }
    var ttsVoiceName: String
        get() = str("ap1_tts_voice", "")
        set(v) {
            sp.edit().putString("ap1_tts_voice",
                v.trim().take(160)).apply()
        }
    fun resetTtsVoice() {
        sp.edit().remove("ap1_tts_rate")
            .remove("ap1_tts_pitch")
            .remove("ap1_tts_volume")
            .remove("ap1_tts_voice")
            .remove("custom_voice_current").apply()
    }

    // ---- 用户自加在线声音：不预置清单，没选走系统默认声 ----
    // 密钥只存 Keystore 加密串，界面不回显；备份只带加密串。
    fun customVoices(): List<CustomVoiceProfile> =
        CustomVoices.decode(str("custom_voices", "[]"))

    fun selectedCustomVoiceId(): String =
        str("custom_voice_current", "")

    fun selectedCustomVoice(): CustomVoiceProfile? {
        val id = selectedCustomVoiceId()
        if (id.isEmpty()) return null
        return customVoices().firstOrNull { it.id == id }
    }

    fun selectCustomVoice(id: String): Boolean {
        val clean = id.trim()
        if (clean.isNotEmpty() &&
            customVoices().none { it.id == clean }) return false
        val ok = sp.edit().putString(
            "custom_voice_current", clean).commit()
        if (!ok) saveErrorState = "声音选择保存失败，未生效。检查存储后重试。"
        return ok
    }

    fun customVoiceApiKey(id: String): String {
        val enc = customVoices().firstOrNull { it.id == id }
            ?.keyEnc.orEmpty()
        return if (enc.isEmpty()) ""
        else SecretStore.decrypt(enc) ?: ""
    }

    /**
     * 新增/编辑一份自定义声音。plainKey 空且编辑旧份=不改密钥，
     * clearKey=true 才清掉；新填密钥加密失败明说未保存。
     * 返回人话结果，成功以「已保存」开头。
     */
    fun saveCustomVoice(
        id: String?, name: String, baseUrl: String,
        model: String, voice: String, plainKey: String,
        clearKey: Boolean, selectAfter: Boolean
    ): String {
        val list = customVoices()
        val old = id?.let { oid -> list.firstOrNull { it.id == oid } }
        if (id != null && old == null) return "这份声音已经不在了，未保存"
        if (old == null && list.size >= CustomVoices.MAX_PROFILES)
            return "自定义声音已满 " + CustomVoices.MAX_PROFILES +
                " 份，先删几份再加。未保存"
        val key = plainKey.trim()
        val hasKey = when {
            clearKey -> false
            key.isNotEmpty() -> true
            else -> old?.hasKey == true
        }
        val problem = CustomVoices.fieldProblem(
            name, baseUrl, model, voice, hasKey)
        if (problem.isNotEmpty()) return problem + "。未保存"
        val keyEnc = when {
            clearKey -> ""
            key.isEmpty() -> old?.keyEnc.orEmpty()
            else -> SecretStore.encrypt(key)
                ?: return "密钥加密保存失败，未保存，旧设置没动"
        }
        val now = System.currentTimeMillis()
        val item = CustomVoiceProfile(
            id = old?.id ?: ("cv-" + now + "-" +
                (name + baseUrl + voice).hashCode().toString(16)),
            name = name.trim().take(40),
            baseUrl = CustomVoices.normalizeBase(baseUrl),
            model = model.trim().take(100),
            voice = voice.trim().take(100),
            keyEnc = keyEnc,
            createdAt = old?.createdAt ?: now,
            updatedAt = now)
        val next = if (old == null) list + item
        else list.map { if (it.id == old.id) item else it }
        val editor = sp.edit().putString(
            "custom_voices", CustomVoices.encode(next))
        if (selectAfter) editor.putString(
            "custom_voice_current", item.id)
        if (!editor.commit()) {
            saveErrorState = "自定义声音保存失败，未生效。检查存储后重试。"
            return "自定义声音保存失败，未生效"
        }
        return "已保存声音「" + item.name + "」" +
            if (selectAfter) "，已设为当前声音" else ""
    }

    fun deleteCustomVoice(id: String): Boolean {
        val list = customVoices()
        if (list.none { it.id == id }) return false
        val editor = sp.edit().putString("custom_voices",
            CustomVoices.encode(list.filter { it.id != id }))
        if (selectedCustomVoiceId() == id)
            editor.putString("custom_voice_current", "")
        val ok = editor.commit()
        if (!ok) saveErrorState = "删除声音失败，未删除。检查存储后重试。"
        return ok
    }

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
        if (true) { // 外观图恒含备份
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
            .put("includeImages", true)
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

    /**
     * 明文兼容开关（默认关）：开着才接受旧客户端把连接码/设备
     * 令牌/邀请码原文放请求头（NodeServer 明文降级）。新客户端
     * 全走 LanAuth 签名，不需要开；只有连不上签名的旧电脑端/
     * 旧设备时才临时开，用完关掉。
     */
    var allowLegacyPlaintext: Boolean
        get() = bool("allow_legacy_plaintext", false)
        set(v) { sp.edit().putBoolean("allow_legacy_plaintext", v).apply() }

    /** 连接码最近一次生成/轮换时间（0=没记过），超 90 天提示轮换。 */
    var pcPairCodeRotatedAt: Long
        get() = runCatching { sp.getLong("pc_pair_code_rotated_at", 0L) }
            .getOrNull() ?: 0L
        set(v) { sp.edit().putLong("pc_pair_code_rotated_at", v).apply() }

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

    /** 离线唤醒计数（只记数字不记音频/正文）：真机调阈值
     *  的数据闭环，设置页唤醒区显示。命中=离线模型真唤醒，
     *  退回=离线引擎没起来切在线待命的次数。 */
    val wakeOfflineHits: Int get() = int("wake_offline_hits", 0)
    val wakeOfflineFallbacks: Int
        get() = int("wake_offline_fallbacks", 0)
    fun incWakeOfflineHit(keyword: String = "") {
        sp.edit().putInt("wake_offline_hits",
            wakeOfflineHits + 1)
            .putLong("wake_last_hit_at", System.currentTimeMillis())
            .putString("wake_last_keyword", keyword.take(16))
            .apply()
    }
    val wakeLastHitAt: Long get() = long("wake_last_hit_at", 0L)
    val wakeLastKeyword: String get() = str("wake_last_keyword", "")

    /** 新旧唤醒切换：开=离线模型待命（默认），关=旧在线
     *  确认待命。真机对比/离线异常时一键切回，不用等新版。 */
    var wakeOfflineEnabled: Boolean
        get() = bool("wake_offline_enabled", true)
        set(v) {
            sp.edit().putBoolean("wake_offline_enabled", v).apply()
        }

    /** 唤醒应答：默认开。只喊唤醒词没带指令时先语音答
     *  「在的，请说」再听指令；关了就只弹胶囊直接听。 */
    var wakeAckEnabled: Boolean
        get() = bool("wake_ack", true)
        set(v) { sp.edit().putBoolean("wake_ack", v).apply() }

    /** 唤醒提示音：默认关（用户被提示音连环响折腾过）；
     *  开了离线命中时短响一声，知道它听见了再说指令。 */
    var wakeHitToneEnabled: Boolean
        get() = bool("wake_hit_tone", false)
        set(v) { sp.edit().putBoolean("wake_hit_tone", v).apply() }
    fun incWakeOfflineFallback() {
        sp.edit().putInt("wake_offline_fallbacks",
            wakeOfflineFallbacks + 1).apply()
    }
    /** 三计数之三：命中后防重复窗压掉的次数。 */
    val wakeOfflineSuppressed: Int
        get() = int("wake_offline_suppressed", 0)
    fun incWakeOfflineSuppressed() {
        sp.edit().putInt("wake_offline_suppressed",
            wakeOfflineSuppressed + 1).apply()
    }

    /** 声纹档案（特征均值编码，见 WakeVoiceprint）：只存
     *  本机、不进备份导出（生物特征不外带）、不存录音。 */
    var wakeVoiceprintProfile: String
        get() = str("wake_voiceprint_profile", "")
        set(v) {
            sp.edit().putString("wake_voiceprint_profile",
                v.take(600)).apply()
        }

    /** 严格声纹：默认关（只记相似度不拦）；用户自己开
     *  才拦明显不像本人的唤醒，不确定照样放行。 */
    var wakeVoiceprintStrict: Boolean
        get() = bool("wake_voiceprint_strict", false)
        set(v) {
            sp.edit().putBoolean("wake_voiceprint_strict", v)
                .apply()
        }

    val wakeVoiceprintOwnerHits: Int
        get() = int("wake_vp_owner", 0)
    val wakeVoiceprintUncertainHits: Int
        get() = int("wake_vp_uncertain", 0)
    val wakeVoiceprintStrangerBlocked: Int
        get() = int("wake_vp_blocked", 0)
    /** 上次声纹相似度 ×100；-1=还没判过/没档案。 */
    val wakeVoiceprintLastScore: Int
        get() = int("wake_vp_last_score", -1)

    fun recordWakeVoiceprint(
        verdict: String, score: Double, blocked: Boolean,
    ) {
        val e = sp.edit()
            .putInt("wake_vp_last_score",
                if (score < 0) -1 else (score * 100).toInt())
        when {
            blocked -> e.putInt("wake_vp_blocked",
                wakeVoiceprintStrangerBlocked + 1)
            verdict == "OWNER" -> e.putInt("wake_vp_owner",
                wakeVoiceprintOwnerHits + 1)
            verdict == "UNCERTAIN" || verdict == "STRANGER" ->
                e.putInt("wake_vp_uncertain",
                    wakeVoiceprintUncertainHits + 1)
        }
        e.apply()
    }

    fun clearWakeVoiceprint() {
        sp.edit().remove("wake_voiceprint_profile")
            .putBoolean("wake_voiceprint_strict", false)
            .putInt("wake_vp_last_score", -1)
            .apply()
    }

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

    /** 直通加速心跳：上次探活成功时刻（条件请求 304 也算活）。 */
    var museRelayLastProbe: Long
        get() = runCatching { sp.getLong("muse_relay_last_probe", 0L) }
            .getOrNull() ?: 0L
        set(v) { sp.edit().putLong("muse_relay_last_probe", v).apply() }

    /** 已执行指令账本（防重复执行）：最近 200 条指令 id。 */
    fun executedCommandIds(): List<String> =
        str("ap_executed_ids", "").split(",").filter { it.isNotBlank() }
    fun markCommandExecuted(id: String) {
        val next = com.xlm.aperiolite.core.ExecutedLedger
            .add(executedCommandIds(), id)
        sp.edit().putString("ap_executed_ids", next.joinToString(","))
            .apply()
    }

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

    /** 用户手动开过的低频包：精简后默认关的包，手动开一次就记住，
     *  重启不被默认关闭冲掉（尊重已有选择）。 */
    fun pluginForceEnabled(): Set<String> =
        str("plugins_force_enabled", "").split(",")
            .filter { it.isNotBlank() }.toSet()
    fun setPluginForceEnabled(id: String, on: Boolean) {
        val s = pluginForceEnabled().toMutableSet()
        if (on) s += id else s -= id
        sp.edit().putString("plugins_force_enabled",
            s.joinToString(",")).apply()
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
        // 队列满主线程绝不自跑文件写：拒绝就明说未保存，
        // pending 计数照常回收，不假装排上了
        val started = java.util.concurrent.atomic.AtomicBoolean(false)
        runCatching {
        chatIo.execute {
            started.set(true)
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
        }.onFailure {
            if (!started.get()) {
                pendingChatWrites.decrementAndGet()
                saveErrorState = "聊天记录保存队列满，这次可能没存上；" +
                    "稍后再发一条或重开应用确认。"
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

    /** 返回是否排上保存；失败写 saveErrorState 明说，不静默吞。 */
    fun saveWorkPages(list: List<WorkPage>): Boolean {
        // 恢复中不写工作页，同 saveHistory 门闩
        if (!RestoreGate.canWrite()) return false
        return try {
            synchronized(dataLock) {
                if (cachedWorkPages == list) return true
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
            true
        } catch (e: Exception) {
            saveErrorState = "工作页保存失败，可能没存上（" +
                e.javaClass.simpleName + "），检查存储后重试。"
            false
        }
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
                    // 清空连轮转旧文件和旧版 sp 一起清，不许复活；
                    // 删不掉就如实报失败、快照不推进，免得下次
                    // 增量计算以为已清、旧日志又冒出来对不上
                    runCatching { cur.delete() }
                    runCatching { old.delete() }
                    if (cur.exists() || old.exists()) return false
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
                if (fresh.isEmpty()) {
                    lastTaskLogSnapshot = clean
                    return true
                }
                if (cur.length() > TASK_LOG_MAX_BYTES)
                    rotateTaskLogLocked()
                FileOutputStream(cur, true).use { out ->
                    out.write(taskLogLines(fresh)
                        .toByteArray(Charsets.UTF_8))
                    out.flush()
                    runCatching { out.fd.sync() }
                }
                // 快照在追加写成功之后才推进：以前先推进再写，
                // 写失败这批条目被当已存，下次增量算不出它们，
                // 永久丢且无声
                lastTaskLogSnapshot = clean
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

    // ---- 限定词：用户亲手定的短规矩，记忆界面里管 ----
    // 2026-12-18 用户定：预置清零、自己加。新装默认空清单；
    // 升级时清掉来源=预置的旧条目，用户自己加的保留。
    fun loadQualifiers(): List<Qualifier> =
        synchronized(memoryLock) { loadQualifiersLocked() }

    private fun loadQualifiersLocked(): List<Qualifier> {
        val raw = sp.getString("qualifiers", null)
        if (raw == null) {
            saveQualifiersLocked(emptyList())
            return emptyList()
        }
        val decoded = Qualifiers.decode(raw)
        val kept = Qualifiers.withoutPresets(decoded)
        if (kept.size != decoded.size) saveQualifiersLocked(kept)
        return kept
    }

    fun saveQualifiers(list: List<Qualifier>): Boolean =
        synchronized(memoryLock) { saveQualifiersLocked(list) }

    private fun saveQualifiersLocked(list: List<Qualifier>): Boolean {
        val ok = sp.edit()
            .putString("qualifiers", Qualifiers.encode(list)).commit()
        if (!ok) saveErrorState =
            "限定词保存失败，可能没存上。检查存储后重试。"
        return ok
    }

    /** 当前场景限定词注入文案（没适用的返回空）。 */
    fun qualifierHint(scope: QualifierScope, query: String = ""): String =
        Qualifiers.hintForModel(loadQualifiers(), scope, query)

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
    /** 返回是否排上保存；失败写 saveErrorState 明说，不静默吞。 */
    fun saveLearning(json: String): Boolean {
        return try {
            val a = JSONArray(json)
            val out = JSONArray()
            val start = maxOf(0, a.length() - 200)
            for (i in start until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                out.put(capJsonStrings(o, 500))
            }
            sp.edit().putString("task_learning", out.toString()).apply()
            true
        } catch (e: Exception) {
            saveErrorState = "任务学习记录保存失败，可能没存上（" +
                e.javaClass.simpleName + "）。"
            false
        }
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
        .put("ttsRate", ttsRate.toDouble())
        .put("ttsPitch", ttsPitch.toDouble())
        .put("ttsVolume", ttsVolume.toDouble())
        .put("ttsVoiceName", ttsVoiceName)
        // 自定义声音整套带走：密钥只带加密串，绝不带明文
        .put("customVoices", CustomVoices.encode(customVoices()))
        .put("customVoiceCurrent", selectedCustomVoiceId())
        .put("wakeSensitivity", wakeSensitivity)
        .put("wakeOfflineEnabled", wakeOfflineEnabled)
        .put("wakeAckEnabled", wakeAckEnabled)
        .put("wakeHitToneEnabled", wakeHitToneEnabled)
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
        // 功能模型绑定只带 role=profileId 映射，不带密钥
        .put("modelRoleBindings", str("model_role_bindings", ""))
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
        .put("pluginForceEnabled", JSONArray(pluginForceEnabled().toList()).toString())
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
        // 限定词整套带走（范围/重要程度/失效/开关/来源）；
        // 导入时降级为关着待用户确认，防坏备份塞规矩
        .put("qualifiers", Qualifiers.encode(loadQualifiersLocked()))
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
     * 坏文件/未来版本/地址不安全一律失败，不覆盖现有数据。
     * 覆盖语义：备份里没有的密钥和账号清掉旧的，免得新地址/新账号配旧密钥。
     * 返回 RestoreOutcome：换机解不开的密钥逐项列进 needsRefill，
     * 坏密文清掉不存，恢复成功也不假装密钥能用。
     */
    fun importBackup(json: String): RestoreOutcome {
        // 恢复门闩：抢不到说明已有恢复在跑，直接失败不并发覆盖；
        // 恢复期间 saveHistory/工具/自动备份都被门闩拦下，
        // 恢复前后 epoch 各推进一次，旧操作捕获的代次全部作废
        val token = RestoreGate.beginRestore()
            ?: return RestoreOutcome(false)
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

    private fun importBackupLocked(json: String): RestoreOutcome {
        var rollback: (() -> Unit)? = null
        var mutationStarted = false
        return try {
        if (json.length > 20_000_000) RestoreOutcome(false) else {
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
                RestoreOutcome(false) else {
                // 换机解不开、需重填的密钥逐项收集，恢复结果明说
                val needsRefill = mutableListOf<String>()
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
                                ?.take(MAX_TRACE_CHARS) ?: "",
                            attachments = attachmentsFromJson(m, text))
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
                                ?.take(MAX_TRACE_CHARS) ?: "",
                            attachments = attachmentsFromJson(m, text))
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
                                    ?.take(MAX_TRACE_CHARS) ?: "",
                                attachments = attachmentsFromJson(m, text))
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
                // 模型密钥跨机检测：备份带了密钥但本机解不开的，
                // 同 id 本机有可用密钥就保留（重恢复不冲掉已重填
                // 的），没有就清掉坏密文并列进待重填，界面不再
                // 把坏密文当已填、恢复结果也不假成功
                val localProfilesById = rawProfiles()
                    .associateBy { it.id }
                val cleanedProfiles = importedProfiles.map { prof ->
                    val localEnc = localProfilesById[prof.id]?.keyEnc
                        ?.takeIf {
                            it.isNotEmpty() &&
                                SecretStore.decrypt(it) != null
                        }
                    val plan = planSecretRestore(
                        prof.keyEnc,
                        prof.keyEnc.isNotEmpty() &&
                            SecretStore.decrypt(prof.keyEnc) != null,
                        localEnc)
                    if (plan.needsRefill) needsRefill +=
                        "模型配置「" + prof.name + "」的 API 密钥"
                    prof.copy(keyEnc = plan.storedEnc)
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
                val importedPluginForceEnabled =
                    importedIdSet("pluginForceEnabled")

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
                // 限定词：备份里有就整套换，没有（旧备份）保留本机。
                // 导入的一律先关着、标来源导入：备份包里的规矩不是
                // 用户在本机亲口定的，用户在记忆界面确认开启才生效，
                // 防坏备份塞「以后必须…」操纵模型（与记忆导入降级同理）
                val importedQualifiers = if (!o.has("qualifiers")) null
                else {
                    val raw = o.opt("qualifiers") as? String
                        ?: throw IllegalArgumentException("qualifiers")
                    if (raw.length > 200_000)
                        throw IllegalArgumentException("qualifiers")
                    Qualifiers.withoutPresets(
                        Qualifiers.decode(raw)).map {
                        it.copy(enabled = false,
                            source = QualifierSource.IMPORTED)
                    }
                }
                // 自定义声音：备份里有就整套换，没有（旧备份）保留本机。
                // 密钥只认加密串；跨机解不开时同 id 本机可用密钥保留，
                // 否则清掉逼重填，不把坏密文当能用。
                val importedVoices: Pair<List<CustomVoiceProfile>, String>? =
                    if (!o.has("customVoices")) null else {
                        val raw = o.opt("customVoices") as? String
                            ?: throw IllegalArgumentException("customVoices")
                        if (raw.length > 200_000)
                            throw IllegalArgumentException("customVoices")
                        val local = customVoices()
                        val parsed = CustomVoices.decode(raw).map { p ->
                            when {
                                p.keyEnc.isEmpty() -> p
                                !SecretStore.isValidFormat(p.keyEnc) ->
                                    throw IllegalArgumentException(
                                        "customVoices")
                                SecretStore.decrypt(p.keyEnc) != null -> p
                                else -> {
                                    val mine = local.firstOrNull {
                                        it.id == p.id }
                                    if (mine != null && mine.hasKey &&
                                        SecretStore.decrypt(
                                            mine.keyEnc) != null)
                                        p.copy(keyEnc = mine.keyEnc)
                                    else {
                                        needsRefill += "自定义声音「" +
                                            p.name + "」的密钥"
                                        p.copy(keyEnc = "")
                                    }
                                }
                            }
                        }
                        val want = o.optString(
                            "customVoiceCurrent", "").trim()
                        parsed to if (parsed.any { it.id == want })
                            want else ""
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

                val importedCurrent = cleanedProfiles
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
                        cleanedProfiles.forEach { r ->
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
                    .putFloat("ap1_tts_rate",
                        o.optDouble("ttsRate", 1.15).toFloat()
                            .let { if (it.isNaN() || it.isInfinite())
                                1.15f else it.coerceIn(0.7f, 1.8f) })
                    .putFloat("ap1_tts_pitch",
                        o.optDouble("ttsPitch", 1.0).toFloat()
                            .let { if (it.isNaN() || it.isInfinite())
                                1f else it.coerceIn(0.7f, 1.4f) })
                    .putFloat("ap1_tts_volume",
                        o.optDouble("ttsVolume", 1.0).toFloat()
                            .let { if (it.isNaN() || it.isInfinite())
                                1f else it.coerceIn(0.2f, 1f) })
                    .putString("ap1_tts_voice",
                        o.optString("ttsVoiceName", "").take(160))
                    .putInt("wake_sensitivity",
                        o.optInt("wakeSensitivity", 1).coerceIn(0, 2))
                    .putBoolean("wake_offline_enabled",
                        o.optBoolean("wakeOfflineEnabled", true))
                    .putBoolean("wake_ack",
                        o.optBoolean("wakeAckEnabled", true))
                    .putBoolean("wake_hit_tone",
                        o.optBoolean("wakeHitToneEnabled", false))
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
                // 账号令牌跨机检测：备份带了账号但令牌本机解不开、
                // 且本机同账号没有可用令牌可保留的，列进待重填
                //（下面写入时清掉坏密文，不冒充已登录）
                parsedAccts.forEach { (t, a) ->
                    val importedUsable = a.secretEnc.isNotEmpty() &&
                        SecretStore.decrypt(a.secretEnc) != null
                    val localKept = a.id.isNotEmpty() &&
                        sameAccountId(t, accountId(t), a.id) &&
                        accountConfigured(t)
                    if (a.id.isNotEmpty() && !importedUsable &&
                        !localKept) {
                        needsRefill +=
                            if (t == "github") "GitHub 账号令牌"
                            else t + " 账号令牌"
                    }
                }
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
                if (importedQualifiers != null) {
                    editor.putString("qualifiers",
                        Qualifiers.encode(importedQualifiers))
                }
                if (importedVoices != null) {
                    editor.putString("custom_voices",
                        CustomVoices.encode(importedVoices.first))
                        .putString("custom_voice_current",
                            importedVoices.second)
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
                // 功能模型绑定：备份里有就整套换（坏条目逐条丢，
                // 不因绑定串坏整包拒绝；指向不存在配置的绑定留着，
                // 解析时明说失效退自动选）；旧备份没有就保留本机
                if (o.has("modelRoleBindings")) {
                    val raw = o.opt("modelRoleBindings") as? String
                    editor.putString("model_role_bindings",
                        ModelRoles.encode(ModelRoles.decode(raw)))
                }
                if (importedPluginDisabled != null) {
                    editor.putString("plugins_disabled", importedPluginDisabled)
                }
                if (importedPluginRemoved != null) {
                    editor.putString("plugins_removed", importedPluginRemoved)
                }
                if (importedPluginForceEnabled != null) {
                    editor.putString("plugins_force_enabled",
                        importedPluginForceEnabled)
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
                RestoreOutcome(true, needsRefill.distinct())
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
            RestoreOutcome(false)
        }
    }
}
