package com.xlm.aperiolite.backup

import com.xlm.aperiolite.core.AppLog

import org.json.JSONObject
import java.security.MessageDigest

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexJsonEnvelope1 by lazy { Regex("[0-9a-f]{64}") }

/**
 * 明文 JSON 信封（借鉴备份信封的设计，不抄云备份的加密层）：
 * 外层统一带 app/kind/version/createdAt/sha256，内层 payload
 * 是调用方自己的 JSON 对象。sha256 算的是 payload 的规范
 * 序列化（键排序后），导入时先验完整性再合并，文件被改过/
 * 损坏明说，不拿坏数据冒充导入成功。
 *
 * 与云备份信封（BackupCrypto）的区别：这里不加密、不带密码，
 * 只做格式标识 + 完整性校验，适合关注清单这类非敏感、
 * 用户可能想自己看/改的 JSON。手改过的清单 sha 对不上会
 * 被拦；调用方可以再接受无信封的裸 JSON 并明说未校验。
 */
object JsonEnvelope {
    const val APP = "AP2"
    const val VERSION = 1

    /** payload 对象 -> 带信封的 JSON 文本。 */
    fun seal(kind: String, payload: JSONObject,
             createdAt: Long = System.currentTimeMillis()): String =
        JSONObject()
            .put("app", APP)
            .put("kind", kind)
            .put("version", VERSION)
            .put("createdAt", createdAt)
            .put("sha256", sha256Hex(canonical(payload)))
            .put("payload", payload)
            .toString(2)

    data class Opened(
        val payload: JSONObject?,
        /** 失败原因（中文）；成功时为空。 */
        val error: String,
        /** 是否验过 sha256（旧/裸数据为 false，调用方明说）。 */
        val shaVerified: Boolean,
        val createdAt: Long = 0L
    )

    /**
     * 打开信封：格式不对/kind 不对/版本太新/sha 对不上都
     * 返回 payload=null + 中文原因，不静默降级。
     */
    fun open(text: String, kind: String): Opened {
        val o = try {
            JSONObject(text)
        } catch (apErr: Exception) { AppLog.swallowed("JsonEnvelope", apErr);
            return Opened(null, "文件不是 JSON，读不懂", false)
        }
        if (o.optString("app") != APP ||
            o.optString("kind") != kind ||
            !o.has("payload")) {
            return Opened(null,
                "这不是 Aperio 的「" + kind + "」信封文件", false)
        }
        if (o.optInt("version", 0) > VERSION) {
            return Opened(null,
                "文件版本太新（版本 " + o.optInt("version") +
                    "），先更新 Aperio", false)
        }
        val payload = o.optJSONObject("payload")
            ?: return Opened(null, "信封里没有内容（payload）", false)
        val sha = o.optString("sha256", "").trim().lowercase()
        if (sha.isEmpty()) {
            // 无校验字段的旧信封：放行但明说未校验
            return Opened(payload, "", false,
                o.optLong("createdAt", 0L))
        }
        if (!sha.matches(cachedRegexJsonEnvelope1) ||
            !MessageDigest.isEqual(
                sha256Hex(canonical(payload))
                    .toByteArray(Charsets.UTF_8),
                sha.toByteArray(Charsets.UTF_8))) {
            return Opened(null,
                "完整性校验对不上（文件损坏或被改过）", false)
        }
        return Opened(payload, "", true, o.optLong("createdAt", 0L))
    }

    /** 是否长得像本信封（导入时决定走信封还是裸 JSON）。 */
    fun looksLikeEnvelope(text: String, kind: String): Boolean =
        try {
            val o = JSONObject(text)
            o.optString("app") == APP &&
                o.optString("kind") == kind && o.has("payload")
        } catch (_: Exception) { false }

    /**
     * 规范序列化：对象键排序、数组保序，字符串用 JSONObject
     * 的引用转义。同一内容不同键序算出同一哈希。
     */
    internal fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> {
            val keys = value.keys().asSequence().toList().sorted()
            keys.joinToString(",", "{", "}") { k ->
                JSONObject.quote(k) + ":" +
                    canonical(value.opt(k))
            }
        }
        is org.json.JSONArray ->
            (0 until value.length()).joinToString(",", "[", "]") {
                canonical(value.opt(it))
            }
        is String -> JSONObject.quote(value)
        is Boolean, is Number -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    internal fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
