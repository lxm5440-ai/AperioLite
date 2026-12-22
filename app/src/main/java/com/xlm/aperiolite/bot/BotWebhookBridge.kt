package com.xlm.aperiolite.bot

import org.json.JSONObject
import java.security.MessageDigest
import java.util.LinkedHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class IncomingBotMessage(
    val platform: String,     // 如 "qq_official" / "wecom" / "telegram" / "custom"
    val eventId: String,      // 幂等去重 ID
    val senderId: String,
    val chatId: String,
    val text: String,
    val timestampMs: Long
)

data class OutgoingBotReply(
    val chatId: String,
    val text: String,
    val replyToEventId: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("chatId", chatId)
        .put("text", text)
        .put("replyToEventId", replyToEventId)
}

/**
 * 外部聊天机器人统一 Webhook 协议桥。
 *
 * 安全与合规原则：
 * - AP 本体绝不嵌入任何 QQ/微信非官方协议库，避免封号与合规风险。
 * - 由用户自己的官方机器人网关/独立桥接器把消息转成标准 JSON 发到本接口。
 * - 强制 HMAC-SHA256 验签 + 时间窗防重放 + eventId 幂等去重。
 * 本批只落协议桥逻辑+单测，网关入口未开放（无入口不冒充
 * 已接通 QQ/微信）；外部消息触发发送/删除仍须用户确认。
 */
class BotWebhookBridge(
    private val sharedSecret: String,
    private val maxSkewMs: Long = 5 * 60_000L,
    private val maxSeenEvents: Int = 500
) {
    private val seen = object : LinkedHashMap<String, Boolean>(maxSeenEvents, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > maxSeenEvents
    }

    fun signHex(rawBody: String, timestampMs: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sharedSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val payload = "$timestampMs.$rawBody".toByteArray(Charsets.UTF_8)
        return mac.doFinal(payload).joinToString("") { "%02x".format(it) }
    }

    fun verifyAndParse(
        rawBody: String,
        signatureHex: String,
        timestampMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Result<IncomingBotMessage> = runCatching {
        require(sharedSecret.length >= 16) { "Webhook 密钥过短" }
        require(kotlin.math.abs(nowMs - timestampMs) <= maxSkewMs) { "请求时间戳超出允许窗口" }

        val expected = signHex(rawBody, timestampMs).toByteArray(Charsets.UTF_8)
        val actual = signatureHex.trim().lowercase().toByteArray(Charsets.UTF_8)
        require(MessageDigest.isEqual(expected, actual)) { "Webhook 签名校验失败" }

        val o = JSONObject(rawBody)
        val eventId = o.optString("eventId").trim()
        val text = o.optString("text").trim()
        require(eventId.isNotEmpty()) { "缺少 eventId" }
        require(text.isNotEmpty()) { "消息内容为空" }
        require(text.length <= 4000) { "消息太长，已拒绝" }
        require(eventId.length <= 128) { "eventId 太长" }

        synchronized(seen) {
            require(!seen.containsKey(eventId)) { "重复事件已忽略: $eventId" }
            seen[eventId] = true
        }

        IncomingBotMessage(
            platform = o.optString("platform", "custom"),
            eventId = eventId,
            senderId = o.optString("senderId"),
            chatId = o.optString("chatId"),
            text = text,
            timestampMs = timestampMs
        )
    }
}
