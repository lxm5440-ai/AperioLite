package com.xlm.aperiolite.part3.security

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 统一权限与安全中心（第三部分 · 模块六）：
 * - 连接器/设备独立授权与分级（READ_ONLY / STANDARD / SENSITIVE / CRITICAL）；
 * - 敏感操作一次性二次确认令牌（防绕过、短 TTL）；
 * - 带敏感信息脱敏的操作审计日志；
 * - AES-256-GCM 密钥安全存储封装（EncryptedSecretVault）；
 * - 异常行为告警（连续鉴权失败、越权尝试）。
 */
enum class PermissionTier { READ_ONLY, STANDARD, SENSITIVE, CRITICAL }

data class PermissionGrant(
    val subjectId: String, // 例如 "connector:gmail" 或 "device:pc-01"
    val scope: String,
    val tier: PermissionTier,
    val granted: Boolean,
    val updatedAtMs: Long
)

data class AuditLogEntry(
    val id: String = UUID.randomUUID().toString(),
    val actor: String,
    val action: String,
    val target: String,
    val allowed: Boolean,
    val tier: PermissionTier,
    val detail: String,
    val timestampMs: Long
)

data class ConfirmationToken(
    val token: String,
    val subjectId: String,
    val action: String,
    val expiresAtMs: Long
)

data class SecurityAnomaly(
    val subjectId: String,
    val reason: String,
    val count: Int,
    val detectedAtMs: Long
)

class EncryptedSecretVault(
    private val masterKeyBytes: ByteArray
) {
    private val rng = SecureRandom()
    private val storage = ConcurrentHashMap<String, String>()

    init {
        require(masterKeyBytes.size == 32) { "主密钥必须为 32 字节（AES-256）" }
    }

    fun putSecret(key: String, plainSecret: String) {
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(masterKeyBytes, "AES"), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plainSecret.toByteArray(StandardCharsets.UTF_8))
        val packed = Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(ct)
        storage[key] = packed
    }

    fun getSecret(key: String): String? {
        val packed = storage[key] ?: return null
        val parts = packed.split(':', limit = 2)
        if (parts.size != 2) return null
        return runCatching {
            val iv = Base64.getDecoder().decode(parts[0])
            val ct = Base64.getDecoder().decode(parts[1])
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(masterKeyBytes, "AES"), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    fun removeSecret(key: String): Boolean = storage.remove(key) != null

    fun listKeys(): Set<String> = storage.keys.toSet()

    companion object {
        fun generateMasterKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    }
}

class PermissionSecurityCenter(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val anomalyThreshold: Int = 3
) {
    private val grants = ConcurrentHashMap<String, PermissionGrant>()
    private val pendingConfirmations = ConcurrentHashMap<String, ConfirmationToken>()
    private val auditLog = ArrayList<AuditLogEntry>()
    private val failureCounters = ConcurrentHashMap<String, Int>()
    private val anomalies = ArrayList<SecurityAnomaly>()

    companion object {
        private val REDACT_PATTERNS = listOf(
            Regex("""sk-[A-Za-z0-9_\-]{10,}"""),
            Regex("""gh[pousr]_[A-Za-z0-9]{10,}"""),
            Regex("""(?i)(token|secret|password|apikey|api_key)\s*[:=]\s*\S+""")
        )

        fun redact(text: String): String {
            var out = text
            for (r in REDACT_PATTERNS) {
                out = out.replace(r, "[REDACTED]")
            }
            return out
        }
    }

    private fun grantKey(subjectId: String, scope: String): String = "$subjectId::$scope"

    fun grant(subjectId: String, scope: String, tier: PermissionTier): PermissionGrant {
        val g = PermissionGrant(subjectId, scope, tier, granted = true, updatedAtMs = clockMs())
        grants[grantKey(subjectId, scope)] = g
        recordAudit("user", "GRANT", "$subjectId:$scope", allowed = true, tier = tier, detail = "已授权")
        return g
    }

    fun revoke(subjectId: String, scope: String): Boolean {
        val key = grantKey(subjectId, scope)
        val cur = grants[key] ?: return false
        grants[key] = cur.copy(granted = false, updatedAtMs = clockMs())
        recordAudit("user", "REVOKE", "$subjectId:$scope", allowed = true, tier = cur.tier, detail = "已撤销授权")
        return true
    }

    fun isGranted(subjectId: String, scope: String): Boolean =
        grants[grantKey(subjectId, scope)]?.granted == true

    fun listGrants(subjectId: String? = null): List<PermissionGrant> =
        grants.values.filter { subjectId == null || it.subjectId == subjectId }
            .sortedBy { "${it.subjectId}:${it.scope}" }

    /** 为敏感/高危操作签发一次性二次确认令牌。 */
    fun issueConfirmation(subjectId: String, action: String, ttlMs: Long = 2 * 60 * 1000L): ConfirmationToken {
        val token = UUID.randomUUID().toString()
        val ct = ConfirmationToken(token, subjectId, action, clockMs() + ttlMs)
        pendingConfirmations[token] = ct
        return ct
    }

    /** 校验并消费二次确认令牌。 */
    fun consumeConfirmation(token: String, subjectId: String, action: String): Boolean {
        val ct = pendingConfirmations.remove(token) ?: run {
            recordFailure(subjectId, "二次确认令牌无效或已复用")
            return false
        }
        val ok = ct.subjectId == subjectId && ct.action == action && clockMs() <= ct.expiresAtMs
        if (!ok) {
            recordFailure(subjectId, "二次确认令牌不匹配或已过期")
        }
        return ok
    }

    fun recordAudit(
        actor: String,
        action: String,
        target: String,
        allowed: Boolean,
        tier: PermissionTier,
        detail: String
    ) {
        val entry = AuditLogEntry(
            actor = actor,
            action = action,
            target = target,
            allowed = allowed,
            tier = tier,
            detail = redact(detail).take(300),
            timestampMs = clockMs()
        )
        synchronized(auditLog) {
            auditLog += entry
            if (auditLog.size > 500) auditLog.removeAt(0)
        }
        if (!allowed) {
            recordFailure(target, "$action 被拒绝")
        }
    }

    private fun recordFailure(subjectId: String, reason: String) {
        val count = failureCounters.merge(subjectId, 1) { old, inc -> old + inc } ?: 1
        if (count >= anomalyThreshold) {
            synchronized(anomalies) {
                anomalies += SecurityAnomaly(subjectId, reason, count, clockMs())
            }
        }
    }

    fun getAuditLogs(limit: Int = 50): List<AuditLogEntry> =
        synchronized(auditLog) { auditLog.takeLast(limit.coerceIn(1, 500)).reversed() }

    fun getAnomalies(): List<SecurityAnomaly> =
        synchronized(anomalies) { anomalies.toList() }

    fun exportAuditJson(): String {
        val arr = JSONArray()
        getAuditLogs(500).forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("actor", e.actor)
                    .put("action", e.action)
                    .put("target", e.target)
                    .put("allowed", e.allowed)
                    .put("tier", e.tier.name)
                    .put("detail", e.detail)
                    .put("timestampMs", e.timestampMs)
            )
        }
        return JSONObject().put("schemaVersion", 1).put("auditLogs", arr).toString()
    }
}
