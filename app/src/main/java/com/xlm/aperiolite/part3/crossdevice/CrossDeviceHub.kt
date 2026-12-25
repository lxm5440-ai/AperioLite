package com.xlm.aperiolite.part3.crossdevice

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import com.xlm.aperiolite.core.AtomicFileWriter
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 跨设备协同核心模块（第三部分 · 模块一）：
 * - 在现有 DeviceLink / LanAuth / PcProtocol / SyncEnvelope 之上提供统一且可独立测试的协同管理层；
 * - 真实 HMAC-SHA256 二维码配对签名 + 一次性 nonce 防重放 + 过期校验；
 * - 真实 AES-256-GCM 消息/链接/任务加密信封 + SHA-256 文件分片完整性校验；
 * - 断线指数退避重连策略、远程授权撤销与本地原子持久化。
 */
enum class DevicePlatform { ANDROID, WINDOWS, MACOS, LINUX, WEB, UNKNOWN }

enum class DeviceLinkState { ONLINE, CONNECTING, OFFLINE, REVOKED }

data class PairedDeviceRecord(
    val deviceId: String,
    val displayName: String,
    val platform: DevicePlatform,
    val lanHost: String = "",
    val relayEndpoint: String = "",
    val sharedKeyBase64: String,
    val state: DeviceLinkState = DeviceLinkState.OFFLINE,
    val authorizedScopes: Set<String> = setOf("message", "link", "file", "task"),
    val pairedAtMs: Long = System.currentTimeMillis(),
    val lastSeenAtMs: Long = 0L,
    val reconnectAttempts: Int = 0
)

data class QrPairingPayload(
    val deviceId: String,
    val displayName: String,
    val platform: DevicePlatform,
    val lanHost: String,
    val nonce: String,
    val expiresAtMs: Long,
    val signatureBase64: String
) {
    fun toJson(): String = JSONObject()
        .put("v", 1)
        .put("deviceId", deviceId)
        .put("displayName", displayName)
        .put("platform", platform.name)
        .put("lanHost", lanHost)
        .put("nonce", nonce)
        .put("expiresAtMs", expiresAtMs)
        .put("sig", signatureBase64)
        .toString()

    companion object {
        fun fromJson(raw: String): QrPairingPayload? {
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val id = o.optString("deviceId").trim()
            val nonce = o.optString("nonce").trim()
            val sig = o.optString("sig").trim()
            if (id.isBlank() || nonce.isBlank() || sig.isBlank()) return null
            val plat = runCatching { DevicePlatform.valueOf(o.optString("platform")) }
                .getOrDefault(DevicePlatform.UNKNOWN)
            return QrPairingPayload(
                deviceId = id,
                displayName = o.optString("displayName").ifBlank { id },
                platform = plat,
                lanHost = o.optString("lanHost"),
                nonce = nonce,
                expiresAtMs = o.optLong("expiresAtMs", 0L),
                signatureBase64 = sig
            )
        }
    }
}

enum class SyncPayloadType { TEXT, LINK, TASK, FILE_META, FILE_CHUNK, CONTROL }

data class EncryptedDeviceEnvelope(
    val messageId: String,
    val fromDeviceId: String,
    val toDeviceId: String,
    val type: SyncPayloadType,
    val ivBase64: String,
    val cipherTextBase64: String,
    val sha256Hex: String,
    val sentAtMs: Long
) {
    fun toJson(): String = JSONObject()
        .put("messageId", messageId)
        .put("from", fromDeviceId)
        .put("to", toDeviceId)
        .put("type", type.name)
        .put("iv", ivBase64)
        .put("ct", cipherTextBase64)
        .put("sha256", sha256Hex)
        .put("sentAtMs", sentAtMs)
        .toString()

    companion object {
        fun fromJson(raw: String): EncryptedDeviceEnvelope? {
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val id = o.optString("messageId").trim()
            val iv = o.optString("iv").trim()
            val ct = o.optString("ct").trim()
            if (id.isBlank() || iv.isBlank() || ct.isBlank()) return null
            val type = runCatching { SyncPayloadType.valueOf(o.optString("type")) }
                .getOrDefault(SyncPayloadType.TEXT)
            return EncryptedDeviceEnvelope(
                messageId = id,
                fromDeviceId = o.optString("from"),
                toDeviceId = o.optString("to"),
                type = type,
                ivBase64 = iv,
                cipherTextBase64 = ct,
                sha256Hex = o.optString("sha256"),
                sentAtMs = o.optLong("sentAtMs", 0L)
            )
        }
    }
}

data class FileTransferManifest(
    val transferId: String,
    val fileName: String,
    val totalBytes: Long,
    val chunkSize: Int,
    val chunkHashes: List<String>
) {
    fun verifyChunk(index: Int, chunkBytes: ByteArray): Boolean {
        val expected = chunkHashes.getOrNull(index) ?: return false
        return sha256Hex(chunkBytes).equals(expected, ignoreCase = true)
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}

class CrossDeviceHub(
    private val localDeviceId: String,
    private val storageFile: File? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val rng = SecureRandom()
    private val devices = ConcurrentHashMap<String, PairedDeviceRecord>()
    // Replay protection is bounded and synchronized; invalid packets never consume entries.
    private val replayLock = Any()
    private val usedNonces = LinkedHashMap<String, Long>()
    private val seenMessageIds = LinkedHashMap<String, Long>()

    companion object {
        private const val GCM_TAG_BITS = 128
        private const val GCM_IV_BYTES = 12
        private const val DEFAULT_PAIR_TTL_MS = 5 * 60 * 1000L
        private const val MAX_REPLAY_ENTRIES = 4096
        private const val MESSAGE_REPLAY_TTL_MS = 24L * 60 * 60 * 1000L

        fun generateSharedKeyBase64(): String {
            val key = ByteArray(32)
            SecureRandom().nextBytes(key)
            return Base64.getEncoder().encodeToString(key)
        }

        fun hmacSha256Base64(keyBytes: ByteArray, message: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
            return Base64.getEncoder().encodeToString(mac.doFinal(message.toByteArray(StandardCharsets.UTF_8)))
        }

        fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))

        fun computeBackoffDelayMs(attempt: Int, baseMs: Long = 1_000L, maxMs: Long = 60_000L): Long {
            val safeAttempt = attempt.coerceIn(0, 10)
            val delay = baseMs * (1L shl safeAttempt)
            return delay.coerceAtMost(maxMs)
        }
    }

    private fun rememberNonce(nonce: String, expiresAtMs: Long, nowMs: Long): Boolean = synchronized(replayLock) {
        val iterator = usedNonces.entries.iterator()
        while (iterator.hasNext()) if (iterator.next().value <= nowMs) iterator.remove()
        if (usedNonces.containsKey(nonce)) return@synchronized false
        usedNonces[nonce] = expiresAtMs
        while (usedNonces.size > MAX_REPLAY_ENTRIES) usedNonces.remove(usedNonces.entries.first().key)
        true
    }

    private fun rememberMessageId(messageId: String, nowMs: Long): Boolean = synchronized(replayLock) {
        val cutoff = nowMs - MESSAGE_REPLAY_TTL_MS
        val iterator = seenMessageIds.entries.iterator()
        while (iterator.hasNext()) if (iterator.next().value <= cutoff) iterator.remove()
        if (seenMessageIds.containsKey(messageId)) return@synchronized false
        seenMessageIds[messageId] = nowMs
        while (seenMessageIds.size > MAX_REPLAY_ENTRIES) seenMessageIds.remove(seenMessageIds.entries.first().key)
        true
    }

    /** 生成带 HMAC-SHA256 签名与过期时间的二维码配对载荷。 */
    fun createPairingPayload(
        displayName: String,
        platform: DevicePlatform,
        lanHost: String,
        pairingSecretBase64: String,
        ttlMs: Long = DEFAULT_PAIR_TTL_MS
    ): QrPairingPayload {
        val nonce = UUID.randomUUID().toString()
        val expiresAt = clockMs() + ttlMs
        val signingInput = "$localDeviceId|$displayName|${platform.name}|$lanHost|$nonce|$expiresAt"
        val keyBytes = Base64.getDecoder().decode(pairingSecretBase64)
        val sig = hmacSha256Base64(keyBytes, signingInput)
        return QrPairingPayload(localDeviceId, displayName, platform, lanHost, nonce, expiresAt, sig)
    }

    /** 校验配对载荷签名、过期时间与一次性 nonce，通过后完成设备绑定。 */
    fun verifyAndPair(
        payload: QrPairingPayload,
        pairingSecretBase64: String,
        relayEndpoint: String = "",
        scopes: Set<String> = setOf("message", "link", "file", "task")
    ): Result<PairedDeviceRecord> {
        val now = clockMs()
        if (payload.expiresAtMs < now) {
            return Result.failure(SecurityException("配对二维码已过期"))
        }
        if (payload.nonce.isBlank()) {
            return Result.failure(IllegalArgumentException("配对 nonce 不能为空"))
        }
        val keyBytes = runCatching { Base64.getDecoder().decode(pairingSecretBase64) }
            .getOrElse { return Result.failure(IllegalArgumentException("配对密钥格式非法")) }
        val signingInput =
            "${payload.deviceId}|${payload.displayName}|${payload.platform.name}|${payload.lanHost}|${payload.nonce}|${payload.expiresAtMs}"
        val expectedSig = hmacSha256Base64(keyBytes, signingInput)
        if (!constantTimeEquals(expectedSig, payload.signatureBase64)) {
            return Result.failure(SecurityException("配对签名验证失败"))
        }
        // Consume nonce only after signature verification; check+insert is atomic.
        if (!rememberNonce(payload.nonce, payload.expiresAtMs, now)) {
            return Result.failure(SecurityException("检测到重放攻击：配对 nonce 已被使用"))
        }
        val rec = PairedDeviceRecord(
            deviceId = payload.deviceId,
            displayName = payload.displayName,
            platform = payload.platform,
            lanHost = payload.lanHost,
            relayEndpoint = relayEndpoint,
            sharedKeyBase64 = pairingSecretBase64,
            state = DeviceLinkState.ONLINE,
            authorizedScopes = scopes,
            pairedAtMs = now,
            lastSeenAtMs = now,
            reconnectAttempts = 0
        )
        devices[rec.deviceId] = rec
        persist()
        return Result.success(rec)
    }

    fun listDevices(): List<PairedDeviceRecord> =
        devices.values.sortedByDescending { it.lastSeenAtMs }

    fun getDevice(deviceId: String): PairedDeviceRecord? = devices[deviceId]

    fun updateLinkState(deviceId: String, state: DeviceLinkState): PairedDeviceRecord? {
        val cur = devices[deviceId] ?: return null
        if (cur.state == DeviceLinkState.REVOKED && state != DeviceLinkState.REVOKED) {
            return cur // 已撤销设备禁止静默恢复上线，必须重新配对
        }
        val now = clockMs()
        val updated = cur.copy(
            state = state,
            lastSeenAtMs = if (state == DeviceLinkState.ONLINE) now else cur.lastSeenAtMs,
            reconnectAttempts = when (state) {
                DeviceLinkState.ONLINE -> 0
                DeviceLinkState.OFFLINE -> cur.reconnectAttempts + 1
                else -> cur.reconnectAttempts
            }
        )
        devices[deviceId] = updated
        persist()
        return updated
    }

    /** 远程撤销设备授权（立即失效，不允许继续加解密通信）。 */
    fun revokeDevice(deviceId: String): Boolean {
        val cur = devices[deviceId] ?: return false
        devices[deviceId] = cur.copy(
            state = DeviceLinkState.REVOKED,
            authorizedScopes = emptySet(),
            lastSeenAtMs = clockMs()
        )
        persist()
        return true
    }

    /** 解绑并移除设备记录。 */
    fun unpairDevice(deviceId: String): Boolean {
        val removed = devices.remove(deviceId) != null
        if (removed) persist()
        return removed
    }

    /** 使用 AES-256-GCM 加密跨设备消息（文本/链接/任务/文件元信息）。 */
    fun encryptEnvelope(
        toDeviceId: String,
        type: SyncPayloadType,
        plainText: String
    ): Result<EncryptedDeviceEnvelope> {
        val target = devices[toDeviceId]
            ?: return Result.failure(NoSuchElementException("设备未配对: $toDeviceId"))
        if (target.state == DeviceLinkState.REVOKED) {
            return Result.failure(SecurityException("设备授权已撤销，禁止发送"))
        }
        val keyBytes = Base64.getDecoder().decode(target.sharedKeyBase64)
        val iv = ByteArray(GCM_IV_BYTES)
        rng.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        val plainBytes = plainText.toByteArray(StandardCharsets.UTF_8)
        val ct = cipher.doFinal(plainBytes)
        val hash = FileTransferManifest.sha256Hex(plainBytes)
        return Result.success(
            EncryptedDeviceEnvelope(
                messageId = UUID.randomUUID().toString(),
                fromDeviceId = localDeviceId,
                toDeviceId = toDeviceId,
                type = type,
                ivBase64 = Base64.getEncoder().encodeToString(iv),
                cipherTextBase64 = Base64.getEncoder().encodeToString(ct),
                sha256Hex = hash,
                sentAtMs = clockMs()
            )
        )
    }

    /** 解密并验签收到的跨设备信封（防重放 + 完整性 SHA-256 校验）。 */
    fun decryptEnvelope(envelope: EncryptedDeviceEnvelope): Result<String> {
        if (envelope.toDeviceId != localDeviceId) {
            return Result.failure(SecurityException("消息目标设备不匹配"))
        }
        if (envelope.messageId.isBlank()) {
            return Result.failure(IllegalArgumentException("消息 ID 不能为空"))
        }
        val sender = devices[envelope.fromDeviceId]
            ?: return Result.failure(SecurityException("未知来源设备: ${envelope.fromDeviceId}"))
        if (sender.state == DeviceLinkState.REVOKED) {
            return Result.failure(SecurityException("来源设备授权已撤销"))
        }
        return runCatching {
            val keyBytes = Base64.getDecoder().decode(sender.sharedKeyBase64)
            require(keyBytes.size == 32) { "AES-256 密钥长度非法" }
            val iv = Base64.getDecoder().decode(envelope.ivBase64)
            require(iv.size == GCM_IV_BYTES) { "AES-GCM IV 长度非法" }
            val ct = Base64.getDecoder().decode(envelope.cipherTextBase64)
            require(ct.size >= 16) { "AES-GCM 密文长度非法" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plainBytes = cipher.doFinal(ct)
            val actualHash = FileTransferManifest.sha256Hex(plainBytes)
            if (envelope.sha256Hex.isNotBlank() && !constantTimeEquals(actualHash, envelope.sha256Hex)) {
                throw SecurityException("消息完整性 SHA-256 校验失败")
            }
            // Only authenticated, integrity-checked messages enter the replay cache.
            if (!rememberMessageId(envelope.messageId, clockMs())) {
                throw SecurityException("检测到重复消息 ID: ${envelope.messageId}")
            }
            String(plainBytes, StandardCharsets.UTF_8)
        }
    }

    fun buildFileManifest(fileName: String, content: ByteArray, chunkSize: Int = 64 * 1024): FileTransferManifest {
        val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "transfer.bin" }
        val safeChunk = chunkSize.coerceIn(1024, 4 * 1024 * 1024)
        val hashes = ArrayList<String>()
        var offset = 0
        while (offset < content.size) {
            val end = (offset + safeChunk).coerceAtMost(content.size)
            hashes += FileTransferManifest.sha256Hex(content.copyOfRange(offset, end))
            offset = end
        }
        if (hashes.isEmpty()) hashes += FileTransferManifest.sha256Hex(ByteArray(0))
        return FileTransferManifest(UUID.randomUUID().toString(), safeName, content.size.toLong(), safeChunk, hashes)
    }

    fun persist(): Result<Unit> = runCatching {
        val file = storageFile ?: return@runCatching
        file.parentFile?.mkdirs()
        val arr = JSONArray()
        devices.values.forEach { d ->
            arr.put(
                JSONObject()
                    .put("deviceId", d.deviceId)
                    .put("displayName", d.displayName)
                    .put("platform", d.platform.name)
                    .put("lanHost", d.lanHost)
                    .put("relayEndpoint", d.relayEndpoint)
                    .put("sharedKeyBase64", d.sharedKeyBase64)
                    .put("state", d.state.name)
                    .put("authorizedScopes", JSONArray(d.authorizedScopes.toList()))
                    .put("pairedAtMs", d.pairedAtMs)
                    .put("lastSeenAtMs", d.lastSeenAtMs)
                    .put("reconnectAttempts", d.reconnectAttempts)
            )
        }
        val payload = JSONObject().put("schemaVersion", 1).put("devices", arr).toString()
        AtomicFileWriter.writeText(file, payload).getOrThrow()
    }

    fun load(): Int {
        val file = storageFile ?: return 0
        if (!file.isFile) return 0
        val root = runCatching { JSONObject(file.readText(StandardCharsets.UTF_8)) }.getOrNull() ?: return 0
        val arr = root.optJSONArray("devices") ?: return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("deviceId").trim()
            val key = o.optString("sharedKeyBase64").trim()
            if (id.isBlank() || key.isBlank()) continue
            val scopesArr = o.optJSONArray("authorizedScopes") ?: JSONArray()
            val scopes = (0 until scopesArr.length()).mapNotNull { j ->
                scopesArr.optString(j).takeIf { it.isNotBlank() }
            }.toSet()
            devices[id] = PairedDeviceRecord(
                deviceId = id,
                displayName = o.optString("displayName").ifBlank { id },
                platform = runCatching { DevicePlatform.valueOf(o.optString("platform")) }.getOrDefault(DevicePlatform.UNKNOWN),
                lanHost = o.optString("lanHost"),
                relayEndpoint = o.optString("relayEndpoint"),
                sharedKeyBase64 = key,
                state = runCatching { DeviceLinkState.valueOf(o.optString("state")) }.getOrDefault(DeviceLinkState.OFFLINE),
                authorizedScopes = scopes,
                pairedAtMs = o.optLong("pairedAtMs", 0L),
                lastSeenAtMs = o.optLong("lastSeenAtMs", 0L),
                reconnectAttempts = o.optInt("reconnectAttempts", 0)
            )
            count++
        }
        return count
    }
}
