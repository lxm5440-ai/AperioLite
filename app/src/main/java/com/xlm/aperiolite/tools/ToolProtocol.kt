package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.ArgIssue
import com.xlm.aperiolite.core.ArgNormalize
import com.xlm.aperiolite.core.ArgSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * 强类型工具协议（2026-12-23 技术点 3，本地攒批未构建）。
 *
 * 以前工具边界全是字符串：模型给的结构化参数在
 * parseModelCall 里压成一段文本，工具再各自用正则/子串
 * 猜字段；结果只有 (ok, text)，失败是超时还是缺权限、
 * 能不能重试，调用方只能再读一遍文字猜。猜错就是
 * 假报成功/重复执行/参数串位这类真机问题。
 *
 * 本协议在不推翻现有 200+ 工具的前提下把边界类型化：
 * - 参数：[ToolArgs] 是不可变的强类型字段表，值只有
 *   [ToolValue] 六种形状，取字段有类型安全的 getter，
 *   类型不对返回 null 不抛异常、不悄悄转义；
 * - 调用：[ToolCallRequest] 同时带强类型参数和旧文本
 *   （legacyText）。旧工具继续吃文本、行为一字不变；
 *   新工具覆写 Tool.runTyped 直接吃强类型参数；
 * - 结果：[ToolOutcome] 分成功/失败/已停止/被拒绝四态，
 *   失败带机器可读的 [ToolErrorCode] 与能不能重试，
 *   不再靠读文案猜。旧 [ToolResult] 与它无损互转
 *   （ok/text 原样保留），界面与汇总文案不变。
 *
 * 安全口径：
 * - 强类型参数只从 parseModelCall 归一后的参数表构建，
 *   模型自带的伪造付款确认字段在那一层已被剥掉，
 *   不会从强类型这条路漏回来；
 * - 转换有界：嵌套深度封顶，超深子树降为文本标记，
 *   恶意/异常的深层 JSON 不把转换打爆栈；
 * - toString 只报字段名不报值：参数里可能有路径、
 *   正文甚至密钥类内容，日志/异常里不许顺手带出去。
 */

/** 强类型参数值：只有这六种形状，没有 Any 裸奔。 */
sealed interface ToolValue {
    data class Text(val value: String) : ToolValue
    /** 整数统一 Long：JSON 数字 3 与 3.0 都归这里。 */
    data class IntVal(val value: Long) : ToolValue
    data class DoubleVal(val value: Double) : ToolValue
    data class Bool(val value: Boolean) : ToolValue
    data class ListVal(val items: List<ToolValue>) : ToolValue
    data class ObjectVal(val args: ToolArgs) : ToolValue
    data object Null : ToolValue
}

/**
 * 不可变的强类型参数表。构造时深拷贝，之后谁改
 * 原 JSONObject/Map 都不影响已发出的调用。
 */
class ToolArgs private constructor(
    private val fields: Map<String, ToolValue>
) {
    val keys: Set<String> get() = fields.keys
    val size: Int get() = fields.size
    fun isEmpty(): Boolean = fields.isEmpty()
    fun has(field: String): Boolean =
        fields[field] != null && fields[field] !is ToolValue.Null
    operator fun get(field: String): ToolValue? = fields[field]

    /** 文字字段：数字/开关填进文字字段时确定性转文字
     *  （与 ArgNormalize 的 TEXT 口径一致），对象/列表
     *  不硬转，返回 null 让调用方明说参数不对。 */
    fun text(field: String): String? = when (val v = fields[field]) {
        is ToolValue.Text -> v.value
        is ToolValue.IntVal -> v.value.toString()
        is ToolValue.DoubleVal -> v.value.toString()
        is ToolValue.Bool -> v.value.toString()
        else -> null
    }

    fun long(field: String): Long? = when (val v = fields[field]) {
        is ToolValue.IntVal -> v.value
        is ToolValue.DoubleVal ->
            v.value.takeIf { it == it.toLong().toDouble() }
                ?.toLong()
        is ToolValue.Text ->
            v.value.trim().replace(",", "").replace("，", "")
                .toLongOrNull()
        else -> null
    }

    fun int(field: String): Int? =
        long(field)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
            ?.toInt()

    fun double(field: String): Double? =
        when (val v = fields[field]) {
            is ToolValue.IntVal -> v.value.toDouble()
            is ToolValue.DoubleVal ->
                v.value.takeUnless { it.isNaN() || it.isInfinite() }
            is ToolValue.Text ->
                v.value.trim().replace(",", "").replace("，", "")
                    .toDoubleOrNull()
                    ?.takeUnless { it.isNaN() || it.isInfinite() }
            else -> null
        }

    fun bool(field: String): Boolean? =
        when (val v = fields[field]) {
            is ToolValue.Bool -> v.value
            is ToolValue.IntVal -> when (v.value) {
                1L -> true; 0L -> false; else -> null
            }
            is ToolValue.Text -> when (v.value.trim().lowercase()) {
                "true", "1", "yes", "on", "enabled", "是", "开", "打开", "启用", "开启" -> true
                "false", "0", "no", "off", "disabled", "否", "关", "关闭", "停用", "关掉" -> false
                else -> null
            }
            else -> null
        }

    /** 枚举字段：只认 allowed 圈内的值（大小写不敏感，
     *  返回圈内规范写法）；圈外返回 null，不悄悄换默认值
     *  ——换了就是办错事，宁可让调用方报参数问题。 */
    fun enumValue(field: String, allowed: List<String>): String? {
        val raw = text(field)?.trim() ?: return null
        return allowed.firstOrNull {
            it.equals(raw, ignoreCase = true) }
            // 模糊唯一命中（daily_repeat→daily）直接归一，
            // 与 ArgNormalize 同口径，不硬拦模型
            ?: allowed.filter { a ->
                val given = raw.lowercase()
                    .replace("-", "_").replace(" ", "_")
                val want = a.lowercase().replace("-", "_")
                given.contains(want) || want.contains(given)
            }.singleOrNull()
    }

    fun list(field: String): List<ToolValue>? =
        (fields[field] as? ToolValue.ListVal)?.items

    fun textList(field: String): List<String>? =
        // 数字/开关混在文字列表里转文字照用，不整表作废
        list(field)?.mapNotNull {
            when (it) {
                is ToolValue.Text -> it.value
                is ToolValue.IntVal -> it.value.toString()
                is ToolValue.DoubleVal -> it.value.toString()
                is ToolValue.Bool -> it.value.toString()
                else -> null
            }
        }

    fun obj(field: String): ToolArgs? =
        (fields[field] as? ToolValue.ObjectVal)?.args

    /** 按工具自己声明的规格校验：复用 ArgNormalize
     *  同一判定，不另写一套防漂移。只报问题不改值。 */
    fun validate(specs: List<ArgSpec>): List<ArgIssue> =
        if (specs.isEmpty()) emptyList()
        else ArgNormalize.normalize(toJSONObject(), specs).issues

    fun toJSONObject(): JSONObject {
        val out = JSONObject()
        for ((k, v) in fields) out.put(k, valueToJson(v))
        return out
    }

    override fun equals(other: Any?): Boolean =
        other is ToolArgs && fields == other.fields

    override fun hashCode(): Int = fields.hashCode()

    /** 只报字段名：参数值不进日志/异常文本。 */
    override fun toString(): String =
        "ToolArgs(keys=" + fields.keys.sorted().joinToString(",") + ")"

    companion object {
        val EMPTY: ToolArgs = ToolArgs(emptyMap())

        /** 从归一后的参数对象构建（parseModelCall 专用入口）。 */
        fun fromJSONObject(obj: JSONObject?): ToolArgs {
            if (obj == null || obj.length() == 0) return EMPTY
            return ToolArgs(jsonObjectToFields(obj, 0))
        }

        /** 从普通 Map 构建（直达/内部调用方用）。 */
        fun fromMap(map: Map<String, Any?>): ToolArgs {
            if (map.isEmpty()) return EMPTY
            return ToolArgs(map.mapValues { (_, v) ->
                anyToValue(v, 0)
            })
        }

        fun of(vararg pairs: Pair<String, Any?>): ToolArgs =
            fromMap(mapOf(*pairs))

        // 嵌套深度封顶：模型参数正常两三层封顶足够；
        // 超深的异常 JSON 降为文本标记，不递归爆栈，
        // 也不把整段深层内容原样塞给工具。
        private const val MAX_DEPTH = 16

        private fun jsonObjectToFields(
            obj: JSONObject, depth: Int
        ): Map<String, ToolValue> {
            val out = LinkedHashMap<String, ToolValue>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out[k] = jsonToValue(obj.opt(k), depth)
            }
            return out
        }

        private fun jsonToValue(v: Any?, depth: Int): ToolValue =
            when {
                v == null || v === JSONObject.NULL -> ToolValue.Null
                v is String -> ToolValue.Text(v)
                v is Boolean -> ToolValue.Bool(v)
                v is Int || v is Long -> ToolValue.IntVal(
                    (v as Number).toLong())
                v is Number -> {
                    val d = v.toDouble()
                    if (d == d.toLong().toDouble() &&
                        !d.isNaN() && !d.isInfinite()
                    ) ToolValue.IntVal(d.toLong())
                    else ToolValue.DoubleVal(d)
                }
                v is JSONObject ->
                    if (depth >= MAX_DEPTH)
                        ToolValue.Text("[嵌套太深，已截断]")
                    else ToolValue.ObjectVal(
                        ToolArgs(jsonObjectToFields(v, depth + 1)))
                v is JSONArray ->
                    if (depth >= MAX_DEPTH)
                        ToolValue.Text("[嵌套太深，已截断]")
                    else ToolValue.ListVal(
                        (0 until v.length()).map {
                            jsonToValue(v.opt(it), depth + 1)
                        })
                else -> ToolValue.Text(v.toString())
            }

        private fun anyToValue(v: Any?, depth: Int): ToolValue =
            when (v) {
                null -> ToolValue.Null
                is ToolValue -> v
                is String -> ToolValue.Text(v)
                is Boolean -> ToolValue.Bool(v)
                is Int, is Long, is Short, is Byte ->
                    ToolValue.IntVal((v as Number).toLong())
                is Number -> {
                    val d = v.toDouble()
                    if (d == d.toLong().toDouble() &&
                        !d.isNaN() && !d.isInfinite()
                    ) ToolValue.IntVal(d.toLong())
                    else ToolValue.DoubleVal(d)
                }
                is JSONObject -> jsonToValue(v, depth)
                is JSONArray -> jsonToValue(v, depth)
                is Map<*, *> ->
                    if (depth >= MAX_DEPTH)
                        ToolValue.Text("[嵌套太深，已截断]")
                    else ToolValue.ObjectVal(ToolArgs(
                        v.entries.associate { (k, value) ->
                            k.toString() to
                                anyToValue(value, depth + 1)
                        }))
                is Iterable<*> ->
                    if (depth >= MAX_DEPTH)
                        ToolValue.Text("[嵌套太深，已截断]")
                    else ToolValue.ListVal(
                        v.map { anyToValue(it, depth + 1) })
                else -> ToolValue.Text(v.toString())
            }

        private fun valueToJson(v: ToolValue): Any = when (v) {
            is ToolValue.Text -> v.value
            is ToolValue.IntVal -> v.value
            is ToolValue.DoubleVal -> v.value
            is ToolValue.Bool -> v.value
            is ToolValue.ListVal -> JSONArray().also { arr ->
                v.items.forEach { arr.put(valueToJson(it)) }
            }
            is ToolValue.ObjectVal -> v.args.toJSONObject()
            ToolValue.Null -> JSONObject.NULL
        }
    }
}

/**
 * 一次工具调用的强类型形状。[legacyText] 是旧工具吃
 * 的文本（parseModelCall 归一结果/用户原话），与以前
 * 逐字一致；[args] 是同一批参数的强类型版。
 * [stopToken] 由执行层注入（任务开始时领的 Stop 令牌），
 * 强类型工具内部可用 Stop.isStopped(stopToken) 自查。
 */
data class ToolCallRequest(
    val nameEn: String,
    val args: ToolArgs = ToolArgs.EMPTY,
    val legacyText: String = "",
    val stopToken: Long = 0L
) {
    // 参数值不进 toString（见 ToolArgs 口径）
    override fun toString(): String =
        "ToolCallRequest(nameEn=" + nameEn + ", args=" + args +
            ", legacyTextLen=" + legacyText.length +
            ", stopToken=" + stopToken + ")"
}

/** 失败分类（机器可读）：wire 名与 ErrorAsData 的
 *  code 一致，旧分类不另起一套。 */
enum class ToolErrorCode(val wire: String) {
    TIMEOUT("timeout"),
    PERMISSION("permission"),
    NOT_FOUND("not_found"),
    NETWORK("network"),
    INVALID_PARAM("invalid_param"),
    REFUSED("refused"),
    CANCELLED("cancelled"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(wire: String): ToolErrorCode =
            entries.firstOrNull { it.wire == wire } ?: UNKNOWN
    }
}

/**
 * 工具结果强类型四态。text 始终是给用户/模型看的
 * 原文案，与旧 ToolResult.text 逐字一致；四态与
 * 错误码是给代码分支用的，不上屏、不改话术。
 */
sealed interface ToolOutcome {
    val text: String
    val ok: Boolean get() = this is Success

    data class Success(
        override val text: String,
        /** 强类型工具可附带结构化数据给下一件用；
         *  旧工具为空，不影响文本结果。 */
        val data: ToolArgs = ToolArgs.EMPTY
    ) : ToolOutcome

    data class Failure(
        override val text: String,
        val code: ToolErrorCode = ToolErrorCode.UNKNOWN,
        val retryable: Boolean = true,
        /** 改真数据的失败可能已生效：重试前先核对。 */
        val verifyBeforeRetry: Boolean = false
    ) : ToolOutcome

    /** 用户停止/令牌作废：不是工具失败，不喂熔断、
     *  不当失败重试。 */
    data class Cancelled(override val text: String) : ToolOutcome

    /** 闸门拒绝（禁止操作/不可用/计划模式等）：
     *  根本没执行，与执行了但失败分开。 */
    data class Refused(
        override val text: String,
        val code: ToolErrorCode = ToolErrorCode.REFUSED
    ) : ToolOutcome

    fun toLegacy(): ToolResult = ToolResult(ok, text)

    companion object {
        /**
         * 旧结果升强类型：ok 原样成功；失败按
         * ErrorAsData 同一分类给错误码/可重试，
         * 已停止文案归 Cancelled 不算失败。
         * [changesData] 影响超时类能不能直接重试，
         * 与执行层现有口径一致。
         */
        fun fromLegacy(
            result: ToolResult,
            toolLabel: String,
            changesData: Boolean = false
        ): ToolOutcome {
            if (result.ok) return Success(result.text)
            if (result.text.startsWith("已停止"))
                return Cancelled(result.text)
            val err = com.xlm.aperiolite.core.ErrorAsData.from(
                toolLabel, result.text, changesData)
            return Failure(
                result.text,
                ToolErrorCode.fromWire(err.code),
                err.retryable,
                err.verifyBeforeRetry)
        }
    }
}
