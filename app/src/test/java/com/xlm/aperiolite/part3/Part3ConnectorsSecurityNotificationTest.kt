package com.xlm.aperiolite.part3

import com.xlm.aperiolite.part3.connectors.ConnectedAccount
import com.xlm.aperiolite.part3.connectors.ConnectorAuthState
import com.xlm.aperiolite.part3.connectors.ConnectorType
import com.xlm.aperiolite.part3.connectors.ExternalConnectorHub
import com.xlm.aperiolite.part3.notifications.BackgroundTaskRecord
import com.xlm.aperiolite.part3.notifications.BackgroundTaskState
import com.xlm.aperiolite.part3.notifications.NotificationCategory
import com.xlm.aperiolite.part3.notifications.NotificationPreferences
import com.xlm.aperiolite.part3.notifications.TaskNotificationCenter
import com.xlm.aperiolite.part3.security.EncryptedSecretVault
import com.xlm.aperiolite.part3.security.PermissionSecurityCenter
import com.xlm.aperiolite.part3.security.PermissionTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class Part3ConnectorsSecurityNotificationTest {

    @Test
    fun connectorHubCoversAll10ServicesPkceSsrfCrlfAndWebhookHmac() {
        var now = 1_700_000_000_000L
        val hub = ExternalConnectorHub(clockMs = { now })
        assertEquals(10, hub.supportedConnectors().size)

        // OAuth PKCE state 一次性消费
        val session = hub.startOAuthSession(ConnectorType.GMAIL)
        assertTrue(session.codeChallengeS256.isNotBlank())
        assertTrue(hub.consumeOAuthState(session.state).isSuccess)
        assertTrue(hub.consumeOAuthState(session.state).isFailure)
        assertFalse(ExternalConnectorHub.isOAuthSessionExpired(now, 10_000L, now + 9_999L))
        assertTrue(ExternalConnectorHub.isOAuthSessionExpired(now, 10_000L, now + 10_000L))
        assertTrue(ExternalConnectorHub.isOAuthSessionExpired(now, 10_000L, now - 1L))
        assertTrue(ExternalConnectorHub.isOAuthSessionExpired(now, 0L, now))

        // HTTPS + SSRF 拦截
        assertTrue(ExternalConnectorHub.validateOutboundUrl("https://api.github.com/user").isSuccess)
        assertTrue(ExternalConnectorHub.validateOutboundUrl("http://api.github.com/user").isFailure)
        assertTrue(ExternalConnectorHub.validateOutboundUrl("https://127.0.0.1/admin").isFailure)
        assertTrue(ExternalConnectorHub.validateOutboundUrl("https://192.168.1.1/status").isFailure)
        assertTrue(ExternalConnectorHub.validateOutboundUrl("http://127.0.0.1:8080/health", allowLocal = true).isSuccess)
        assertTrue(ExternalConnectorHub.validateOutboundUrlAsync("https://localhost/admin").get().isFailure)

        // CRLF 请求头注入拦截
        assertTrue(ExternalConnectorHub.sanitizeHeaders(mapOf("X-Test" to "ok\r\nBcc:evil")).isFailure)
        assertTrue(ExternalConnectorHub.sanitizeHeaders(mapOf("X-Test" to "ok")).isSuccess)

        // Webhook HMAC-SHA256 验签
        val body = """{"event":"push"}"""
        val secret = "webhook-secret-xyz"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val sigHex = mac.doFinal(body.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
        assertTrue(ExternalConnectorHub.verifyWebhookSignature(secret, body, "sha256=$sigHex"))
        assertFalse(ExternalConnectorHub.verifyWebhookSignature(secret, body, "sha256=deadbeef"))

        // 过期提醒
        val acc = hub.bindAccount(
            ConnectedAccount(
                connector = ConnectorType.OUTLOOK,
                accountLabel = "me@outlook.com",
                expiresAtMs = now + 2 * 60 * 60 * 1000L
            )
        ).getOrThrow()
        assertEquals(ConnectorAuthState.EXPIRING_SOON, hub.getAuthState(acc, now))
        assertEquals(1, hub.findExpiringOrExpiredAccounts(now).size)
        now += 3 * 60 * 60 * 1000L
        assertEquals(ConnectorAuthState.EXPIRED, hub.getAuthState(acc, now))
        assertTrue(hub.unbindAccount(acc.accountId))
    }

    @Test
    fun permissionSecurityCenterVaultAuditRedactionAndAnomalyDetection() {
        val vault = EncryptedSecretVault(EncryptedSecretVault.generateMasterKey())
        vault.putSecret("gmail_refresh", "super-secret-refresh-token")
        assertEquals("super-secret-refresh-token", vault.getSecret("gmail_refresh"))
        assertTrue(vault.removeSecret("gmail_refresh"))
        assertNull(vault.getSecret("gmail_refresh"))

        val sec = PermissionSecurityCenter(anomalyThreshold = 2)
        sec.grant("connector:gmail", "mail.send", PermissionTier.SENSITIVE)
        assertTrue(sec.isGranted("connector:gmail", "mail.send"))
        assertTrue(sec.revoke("connector:gmail", "mail.send"))
        assertFalse(sec.isGranted("connector:gmail", "mail.send"))

        // 二次确认令牌一次性消费
        val ct = sec.issueConfirmation("connector:gmail", "mail.send")
        assertTrue(sec.consumeConfirmation(ct.token, "connector:gmail", "mail.send"))
        assertFalse(sec.consumeConfirmation(ct.token, "connector:gmail", "mail.send"))

        // 审计日志自动脱敏
        sec.recordAudit("agent", "CALL", "connector:openai", allowed = false, tier = PermissionTier.CRITICAL, detail = "key=sk-1234567890abcdef")
        sec.recordAudit("agent", "CALL", "connector:openai", allowed = false, tier = PermissionTier.CRITICAL, detail = "token=abc123")
        val logs = sec.getAuditLogs()
        assertTrue(logs.all { !it.detail.contains("sk-1234567890abcdef") })
        assertTrue(sec.getAnomalies().isNotEmpty())
    }

    @Test
    fun taskNotificationCenterHandlesRetriesAndOvernightQuietHours() {
        // 23:30 Asia/Shanghai（处于 22:00 - 07:00 免打扰窗口）
        val lateNight = ZonedDateTime.of(2026, 12, 25, 23, 30, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
        val center = TaskNotificationCenter(clockMs = { lateNight })
        center.updatePreferences(
            NotificationPreferences(
                quietHoursEnabled = true,
                quietStartHour = 22,
                quietEndHour = 7,
                zoneId = "Asia/Shanghai"
            )
        )

        // 普通通知被免打扰静默，安全告警不受免打扰影响
        assertNull(center.postNotification(NotificationCategory.AUTOMATION, "定时任务", "已开始"))
        val alert = center.postNotification(NotificationCategory.SECURITY_ALERT, "异常登录", "发现未知设备尝试配对")
        assertNotNull(alert)
        assertEquals(1, center.unreadCount())
        assertTrue(center.markRead(alert!!.id))
        assertEquals(0, center.unreadCount())

        // 后台任务分类与失败重试
        center.upsertTask(
            BackgroundTaskRecord(
                taskId = "t-sync-1",
                title = "云盘同步",
                source = "sync",
                state = BackgroundTaskState.FAILED,
                logs = listOf("连接超时"),
                retryable = true
            )
        )
        assertEquals(1, center.listTasks(BackgroundTaskState.FAILED).size)
        val retried = center.requestRetry("t-sync-1")
        assertNotNull(retried)
        assertEquals(BackgroundTaskState.RUNNING, retried!!.state)
    }
}
