package com.xlm.aperiolite.bot

import java.security.MessageDigest
import java.util.LinkedHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/**
 * 外部机器人网关转进来的一条消息。
 * platform 是网关自报的来源名字，只作标记和去重
 * 分组，不代表 AP 接通了哪个平台。
 */
data class IncomingBotMessage(
    val platform: String,
    /** 网关给的事件编号，同一条重发靠它认出来。 */
    val eventId: String,
    val senderId: String,
    val chatId: String,
    val text: String,
    val timestampMs: Long
)

/** 回给网关的回复形状，由网关自己发回原平台。 */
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
 * 外部聊天机器人网关协议：AP 本体不嵌任何 QQ/微信
 * 非官方协议（封号风险不冒），用户自己的官方机器人
 * 网关把消息转成这里的 JSON 形状发进来，AP 只认
 * 验签过的内容：
 * - 共享密钥做 HMAC-SHA256 签名，签名对不上不收；
 * - 时间戳只认五分钟窗口内的，旧请求重放不收；
 * - 同一平台同一 eventId 只收一次，网关重试
 *   不会让一句话执行两遍。
 * 网关入口还没开放，本文件只落协议判定，
 * 不冒充已接通 QQ/微信；真接线后，外部消息触发
 * 发送/删除仍须用户确认。密钥不写日志、不同步。
 */
class BotWebhookBridge(
    private val sharedSecret: String,
    private val maxSkewMs: Long = 5 * 60_000L,
    private val maxSeenEvents: Int = 500
) {
    // 收过的事件编号，超上限丢最旧的，内存不无限涨。
    private val seen = object :
        LinkedHashMap<String, Boolean>(
            maxSeenEvents, 0.75f, false) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Boolean>?
        ): Boolean = size > maxSeenEvents
    }

    /** 签名原文是「时间戳.正文」，网关按同一形状签。 */
    fun signHex(rawBody: String, timestampMs: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(
            sharedSecret.toByteArray(Charsets.UTF_8),
            "HmacSHA256"))
        val payload = "$timestampMs.$rawBody"
            .toByteArray(Charsets.UTF_8)
        return mac.doFinal(payload)
            .joinToString("") { "%02x".format(it) }
    }

    fun verifyAndParse(
        rawBody: String,
        signatureHex: String,
        timestampMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Result<IncomingBotMessage> = runCatching {
        require(sharedSecret.length >= MIN_SECRET_CHARS) {
            "网关密钥太短，未接收" }
        require(kotlin.math.abs(nowMs - timestampMs) <=
            maxSkewMs) { "这条消息的时间对不上，未接收" }

        val expected = signHex(rawBody, timestampMs)
            .toByteArray(Charsets.UTF_8)
        val actual = signatureHex.trim().lowercase()
            .toByteArray(Charsets.UTF_8)
        require(MessageDigest.isEqual(expected, actual)) {
            "签名对不上，未接收" }

        val o = JSONObject(rawBody)
        val platform = o.optString("platform").trim()
            .lowercase().ifEmpty { "custom" }
        val eventId = o.optString("eventId").trim()
        val senderId = o.optString("senderId").trim()
        val chatId = o.optString("chatId").trim()
        val text = o.optString("text").trim()
        require(platform.length <= MAX_ID_CHARS) {
            "来源名字太长，未接收" }
        require(eventId.isNotEmpty()) { "缺事件编号，未接收" }
        require(eventId.length <= MAX_ID_CHARS &&
            senderId.length <= MAX_ID_CHARS &&
            chatId.length <= MAX_ID_CHARS) {
            "编号太长，未接收" }
        require(text.isNotEmpty()) { "消息是空的，未接收" }
        require(text.length <= MAX_TEXT_CHARS) {
            "消息太长，未接收" }

        // 去重按平台+事件编号：不同网关撞编号不误杀。
        val seenKey = platform + ":" + eventId
        synchronized(seen) {
            require(seenKey !in seen) {
                "这条已经收过了，不重复执行" }
            seen[seenKey] = true
        }

        IncomingBotMessage(
            platform = platform,
            eventId = eventId,
            senderId = senderId,
            chatId = chatId,
            text = text,
            timestampMs = timestampMs
        )
    }

    companion object {
        const val MIN_SECRET_CHARS = 16
        const val MAX_ID_CHARS = 128
        const val MAX_TEXT_CHARS = 4000
    }
}
