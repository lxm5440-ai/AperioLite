package com.xlm.aperiolite.part3.notifications

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 任务与通知中心（第三部分 · 模块七）：
 * - 统一汇总后台任务状态（RUNNING / COMPLETED / FAILED / CANCELLED）、详情日志与失败重试入口；
 * - 管理自动化失败通知、连接器异常通知、设备离线提醒、安全告警；
 * - 支持通知历史、未读计数、分类开关与免打扰时段（支持跨午夜如 22:00-07:00）。
 */
enum class BackgroundTaskState { RUNNING, COMPLETED, FAILED, CANCELLED }

data class BackgroundTaskRecord(
    val taskId: String,
    val title: String,
    val source: String, // "automation" | "sync" | "connector" | "agent"
    val state: BackgroundTaskState,
    val progressPercent: Int = 0,
    val logs: List<String> = emptyList(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val retryable: Boolean = false
)

enum class NotificationCategory {
    AUTOMATION,
    CONNECTOR_ALERT,
    DEVICE_OFFLINE,
    SECURITY_ALERT,
    SYSTEM_TASK
}

data class CenterNotification(
    val id: String = UUID.randomUUID().toString(),
    val category: NotificationCategory,
    val title: String,
    val body: String,
    val relatedTaskId: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val read: Boolean = false
)

data class NotificationPreferences(
    val enabledCategories: Set<NotificationCategory> = NotificationCategory.values().toSet(),
    val quietHoursEnabled: Boolean = false,
    val quietStartHour: Int = 22,
    val quietEndHour: Int = 7,
    val zoneId: String = "Asia/Shanghai"
) {
    fun isInQuietHours(nowMs: Long): Boolean {
        if (!quietHoursEnabled) return false
        val zone = runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.of("UTC"))
        val hour = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone).hour
        return if (quietStartHour <= quietEndHour) {
            hour in quietStartHour until quietEndHour
        } else {
            // 跨午夜免打扰窗口（例如 22:00 ~ 07:00）
            hour >= quietStartHour || hour < quietEndHour
        }
    }
}

class TaskNotificationCenter(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val tasks = ConcurrentHashMap<String, BackgroundTaskRecord>()
    private val notifications = ArrayList<CenterNotification>()
    private var preferences = NotificationPreferences()

    fun upsertTask(record: BackgroundTaskRecord) {
        tasks[record.taskId] = record.copy(updatedAtMs = clockMs())
    }

    fun appendTaskLog(taskId: String, line: String) {
        val cur = tasks[taskId] ?: return
        tasks[taskId] = cur.copy(
            logs = (cur.logs + line).takeLast(100),
            updatedAtMs = clockMs()
        )
    }

    fun listTasks(state: BackgroundTaskState? = null): List<BackgroundTaskRecord> =
        tasks.values.filter { state == null || it.state == state }
            .sortedByDescending { it.updatedAtMs }

    fun getTask(taskId: String): BackgroundTaskRecord? = tasks[taskId]

    /** 对失败或已取消且支持重试的任务触发重试状态切换。 */
    fun requestRetry(taskId: String): BackgroundTaskRecord? {
        val cur = tasks[taskId] ?: return null
        if (!cur.retryable || (cur.state != BackgroundTaskState.FAILED && cur.state != BackgroundTaskState.CANCELLED)) {
            return null
        }
        val retried = cur.copy(
            state = BackgroundTaskState.RUNNING,
            progressPercent = 0,
            logs = cur.logs + "已发起重试",
            updatedAtMs = clockMs()
        )
        tasks[taskId] = retried
        return retried
    }

    fun updatePreferences(newPrefs: NotificationPreferences) {
        preferences = newPrefs
    }

    fun getPreferences(): NotificationPreferences = preferences

    /**
     * 推送通知：
     * - 安全告警不受免打扰时段静音；
     * - 若该类别被关闭或处于免打扰时段，仍不抛出异常并返回 null（调用方可记录静默）。
     */
    fun postNotification(
        category: NotificationCategory,
        title: String,
        body: String,
        relatedTaskId: String? = null
    ): CenterNotification? {
        val now = clockMs()
        if (category != NotificationCategory.SECURITY_ALERT) {
            if (category !in preferences.enabledCategories) return null
            if (preferences.isInQuietHours(now)) return null
        }
        val n = CenterNotification(
            category = category,
            title = title,
            body = body,
            relatedTaskId = relatedTaskId,
            createdAtMs = now
        )
        synchronized(notifications) {
            notifications += n
            if (notifications.size > 300) notifications.removeAt(0)
        }
        return n
    }

    fun listNotifications(category: NotificationCategory? = null, unreadOnly: Boolean = false): List<CenterNotification> =
        synchronized(notifications) {
            notifications.filter {
                (category == null || it.category == category) && (!unreadOnly || !it.read)
            }.reversed()
        }

    fun unreadCount(): Int =
        synchronized(notifications) { notifications.count { !it.read } }

    fun markRead(notificationId: String): Boolean = synchronized(notifications) {
        val idx = notifications.indexOfFirst { it.id == notificationId }
        if (idx < 0) return false
        notifications[idx] = notifications[idx].copy(read = true)
        true
    }

    fun markAllRead() = synchronized(notifications) {
        for (i in notifications.indices) {
            notifications[i] = notifications[i].copy(read = true)
        }
    }
}
