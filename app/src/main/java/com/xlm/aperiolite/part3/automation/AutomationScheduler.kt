package com.xlm.aperiolite.part3.automation

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 自动化与定时任务调度系统（第三部分 · 模块二）：
 * - 支持 ONCE / DAILY / WEEKLY / MONTHLY / CONDITION 触发规则；
 * - 精确下一执行时间计算（含月末日期夹紧与时区）；
 * - 顺序多动作执行、暂停/恢复/取消、失败通知回调、执行历史；
 * - 本地原子持久化与重启后漏跑任务恢复发现。
 */
enum class ScheduleType { ONCE, DAILY, WEEKLY, MONTHLY, CONDITION }

enum class AutomationStatus { ACTIVE, PAUSED, COMPLETED, CANCELLED, FAILED }

data class ScheduleRule(
    val type: ScheduleType,
    val runAtMs: Long = 0L,
    val hour: Int = 9,
    val minute: Int = 0,
    val daysOfWeek: Set<Int> = setOf(1, 2, 3, 4, 5), // ISO 1=Mon .. 7=Sun
    val dayOfMonth: Int = 1,
    val conditionKey: String = "",
    val zoneId: String = "UTC"
)

data class AutomationAction(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val actionType: String,
    val paramsJson: String = "{}"
)

data class AutomationExecutionRecord(
    val runId: String = UUID.randomUUID().toString(),
    val taskId: String,
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val success: Boolean,
    val completedActions: Int,
    val totalActions: Int,
    val summary: String
)

data class AutomationTask(
    val taskId: String = UUID.randomUUID().toString(),
    val name: String,
    val rule: ScheduleRule,
    val actions: List<AutomationAction>,
    val status: AutomationStatus = AutomationStatus.ACTIVE,
    val nextRunAtMs: Long = 0L,
    val lastRunAtMs: Long = 0L,
    val failureCount: Int = 0,
    val progressPercent: Int = 0
)

interface AutomationActionExecutor {
    fun execute(action: AutomationAction): Result<String>
}

interface AutomationFailureNotifier {
    fun onTaskFailed(task: AutomationTask, reason: String)
}

object AutomationTemplates {
    fun morningBriefing(hour: Int = 8, minute: Int = 0, zoneId: String = "Asia/Shanghai"): AutomationTask =
        AutomationTask(
            name = "每日早间简报",
            rule = ScheduleRule(ScheduleType.DAILY, hour = hour, minute = minute, zoneId = zoneId),
            actions = listOf(
                AutomationAction(title = "读取今日日程", actionType = "calendar.list_today"),
                AutomationAction(title = "检查未读邮件", actionType = "mail.check_unread"),
                AutomationAction(title = "推送早间通知", actionType = "notification.send")
            )
        )

    fun weeklyBackup(dayOfWeek: Int = 7, hour: Int = 22, zoneId: String = "Asia/Shanghai"): AutomationTask =
        AutomationTask(
            name = "每周自动备份",
            rule = ScheduleRule(ScheduleType.WEEKLY, hour = hour, minute = 0, daysOfWeek = setOf(dayOfWeek), zoneId = zoneId),
            actions = listOf(
                AutomationAction(title = "打包本地数据", actionType = "backup.export"),
                AutomationAction(title = "上传至云盘", actionType = "drive.upload")
            )
        )
}

class AutomationScheduler(
    private val storageFile: File? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val failureNotifier: AutomationFailureNotifier? = null
) {
    private val tasks = ConcurrentHashMap<String, AutomationTask>()
    private val history = ArrayList<AutomationExecutionRecord>()

    fun computeNextRunAtMs(rule: ScheduleRule, afterMs: Long = clockMs()): Long {
        val zone = runCatching { ZoneId.of(rule.zoneId) }.getOrDefault(ZoneId.of("UTC"))
        val nowZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(afterMs), zone)
        val targetTime = LocalTime.of(rule.hour.coerceIn(0, 23), rule.minute.coerceIn(0, 59))
        return when (rule.type) {
            ScheduleType.ONCE -> rule.runAtMs
            ScheduleType.CONDITION -> 0L
            ScheduleType.DAILY -> {
                var candidate = nowZdt.toLocalDate().atTime(targetTime).atZone(zone)
                if (!candidate.toInstant().toEpochMilli().let { it > afterMs }) {
                    candidate = candidate.plusDays(1)
                }
                candidate.toInstant().toEpochMilli()
            }
            ScheduleType.WEEKLY -> {
                val allowed = rule.daysOfWeek.filter { it in 1..7 }.ifEmpty { listOf(1) }
                var found: ZonedDateTime? = null
                for (offset in 0..7) {
                    val d = nowZdt.toLocalDate().plusDays(offset.toLong())
                    if (d.dayOfWeek.value in allowed) {
                        val c = d.atTime(targetTime).atZone(zone)
                        if (c.toInstant().toEpochMilli() > afterMs) {
                            found = c
                            break
                        }
                    }
                }
                (found ?: nowZdt.plusWeeks(1)).toInstant().toEpochMilli()
            }
            ScheduleType.MONTHLY -> {
                val desiredDay = rule.dayOfMonth.coerceIn(1, 31)
                var ym = nowZdt.toLocalDate().withDayOfMonth(1)
                var candidate = ym.withDayOfMonth(desiredDay.coerceAtMost(ym.lengthOfMonth()))
                    .atTime(targetTime).atZone(zone)
                if (candidate.toInstant().toEpochMilli() <= afterMs) {
                    ym = ym.plusMonths(1)
                    candidate = ym.withDayOfMonth(desiredDay.coerceAtMost(ym.lengthOfMonth()))
                        .atTime(targetTime).atZone(zone)
                }
                candidate.toInstant().toEpochMilli()
            }
        }
    }

    fun upsertTask(task: AutomationTask): AutomationTask {
        val next = if (task.status == AutomationStatus.ACTIVE && task.nextRunAtMs <= 0L) {
            computeNextRunAtMs(task.rule)
        } else {
            task.nextRunAtMs
        }
        val saved = task.copy(nextRunAtMs = next)
        tasks[saved.taskId] = saved
        persist()
        return saved
    }

    fun deleteTask(taskId: String): Boolean {
        val ok = tasks.remove(taskId) != null
        if (ok) persist()
        return ok
    }

    fun pauseTask(taskId: String): AutomationTask? = setStatus(taskId, AutomationStatus.PAUSED)
    fun resumeTask(taskId: String): AutomationTask? = setStatus(taskId, AutomationStatus.ACTIVE)
    fun cancelTask(taskId: String): AutomationTask? = setStatus(taskId, AutomationStatus.CANCELLED)

    private fun setStatus(taskId: String, status: AutomationStatus): AutomationTask? {
        val cur = tasks[taskId] ?: return null
        val next = if (status == AutomationStatus.ACTIVE && cur.rule.type != ScheduleType.CONDITION) {
            computeNextRunAtMs(cur.rule)
        } else cur.nextRunAtMs
        val updated = cur.copy(status = status, nextRunAtMs = next)
        tasks[taskId] = updated
        persist()
        return updated
    }

    fun listTasks(status: AutomationStatus? = null): List<AutomationTask> =
        tasks.values.filter { status == null || it.status == status }
            .sortedBy { if (it.nextRunAtMs > 0L) it.nextRunAtMs else Long.MAX_VALUE }

    fun getHistory(taskId: String? = null): List<AutomationExecutionRecord> =
        synchronized(history) {
            history.filter { taskId == null || it.taskId == taskId }.reversed()
        }

    /** 查找重启后或到期尚未执行的活跃任务。 */
    fun findDueTasks(nowMs: Long = clockMs()): List<AutomationTask> =
        tasks.values.filter {
            it.status == AutomationStatus.ACTIVE &&
                it.rule.type != ScheduleType.CONDITION &&
                it.nextRunAtMs in 1..nowMs
        }.sortedBy { it.nextRunAtMs }

    /** 条件触发匹配任务。 */
    fun findTasksForCondition(conditionKey: String): List<AutomationTask> =
        tasks.values.filter {
            it.status == AutomationStatus.ACTIVE &&
                it.rule.type == ScheduleType.CONDITION &&
                it.rule.conditionKey.equals(conditionKey, ignoreCase = true)
        }

    /** 按顺序执行任务的多个动作，实时更新进度，失败时记录原因并触发通知回调。 */
    fun runTask(taskId: String, executor: AutomationActionExecutor): AutomationExecutionRecord? {
        val task = tasks[taskId] ?: return null
        if (task.status == AutomationStatus.CANCELLED) return null
        val start = clockMs()
        val total = task.actions.size.coerceAtLeast(1)
        var done = 0
        var errorMsg = ""
        for (action in task.actions) {
            val res = executor.execute(action)
            if (res.isSuccess) {
                done++
                val pct = ((done * 100.0) / total).toInt().coerceIn(0, 100)
                tasks[taskId] = (tasks[taskId] ?: task).copy(progressPercent = pct)
            } else {
                errorMsg = "动作「${action.title}」失败: ${res.exceptionOrNull()?.message ?: "未知错误"}"
                break
            }
        }
        val end = clockMs()
        val success = done == task.actions.size
        val nextStatus = when {
            !success -> AutomationStatus.FAILED
            task.rule.type == ScheduleType.ONCE -> AutomationStatus.COMPLETED
            else -> AutomationStatus.ACTIVE
        }
        val nextRun = if (nextStatus == AutomationStatus.ACTIVE && task.rule.type != ScheduleType.CONDITION) {
            computeNextRunAtMs(task.rule, afterMs = end)
        } else 0L
        val updated = task.copy(
            status = nextStatus,
            lastRunAtMs = end,
            nextRunAtMs = nextRun,
            failureCount = if (success) 0 else task.failureCount + 1,
            progressPercent = if (success) 100 else ((done * 100.0) / total).toInt()
        )
        tasks[taskId] = updated
        val record = AutomationExecutionRecord(
            taskId = taskId,
            startedAtMs = start,
            finishedAtMs = end,
            success = success,
            completedActions = done,
            totalActions = task.actions.size,
            summary = if (success) "全部 $done 个动作执行成功" else errorMsg
        )
        synchronized(history) {
            history += record
            if (history.size > 200) history.removeAt(0)
        }
        if (!success) {
            failureNotifier?.onTaskFailed(updated, errorMsg)
        }
        persist()
        return record
    }

    fun persist(): Result<Unit> = runCatching {
        val file = storageFile ?: return@runCatching
        file.parentFile?.mkdirs()
        val tArr = JSONArray()
        tasks.values.forEach { t ->
            val aArr = JSONArray()
            t.actions.forEach { a ->
                aArr.put(
                    JSONObject()
                        .put("id", a.id)
                        .put("title", a.title)
                        .put("actionType", a.actionType)
                        .put("paramsJson", a.paramsJson)
                )
            }
            val r = JSONObject()
                .put("type", t.rule.type.name)
                .put("runAtMs", t.rule.runAtMs)
                .put("hour", t.rule.hour)
                .put("minute", t.rule.minute)
                .put("daysOfWeek", JSONArray(t.rule.daysOfWeek.toList()))
                .put("dayOfMonth", t.rule.dayOfMonth)
                .put("conditionKey", t.rule.conditionKey)
                .put("zoneId", t.rule.zoneId)
            tArr.put(
                JSONObject()
                    .put("taskId", t.taskId)
                    .put("name", t.name)
                    .put("rule", r)
                    .put("actions", aArr)
                    .put("status", t.status.name)
                    .put("nextRunAtMs", t.nextRunAtMs)
                    .put("lastRunAtMs", t.lastRunAtMs)
                    .put("failureCount", t.failureCount)
                    .put("progressPercent", t.progressPercent)
            )
        }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        val payload = JSONObject().put("schemaVersion", 1).put("tasks", tArr).toString()
        tmp.writeText(payload, StandardCharsets.UTF_8)
        if (file.exists() && !file.delete()) {
            file.writeText(payload, StandardCharsets.UTF_8)
            tmp.delete()
            return@runCatching
        }
        if (!tmp.renameTo(file)) {
            file.writeText(payload, StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    fun load(): Int {
        val file = storageFile ?: return 0
        if (!file.isFile) return 0
        val root = runCatching { JSONObject(file.readText(StandardCharsets.UTF_8)) }.getOrNull() ?: return 0
        val arr = root.optJSONArray("tasks") ?: return 0
        var count = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ro = o.optJSONObject("rule") ?: continue
            val daysArr = ro.optJSONArray("daysOfWeek") ?: JSONArray()
            val days = (0 until daysArr.length()).map { daysArr.optInt(it) }.filter { it in 1..7 }.toSet()
            val aArr = o.optJSONArray("actions") ?: JSONArray()
            val actions = (0 until aArr.length()).mapNotNull { j ->
                val ao = aArr.optJSONObject(j) ?: return@mapNotNull null
                AutomationAction(
                    id = ao.optString("id").ifBlank { UUID.randomUUID().toString() },
                    title = ao.optString("title"),
                    actionType = ao.optString("actionType"),
                    paramsJson = ao.optString("paramsJson", "{}")
                )
            }
            val t = AutomationTask(
                taskId = o.optString("taskId"),
                name = o.optString("name"),
                rule = ScheduleRule(
                    type = runCatching { ScheduleType.valueOf(ro.optString("type")) }.getOrDefault(ScheduleType.DAILY),
                    runAtMs = ro.optLong("runAtMs", 0L),
                    hour = ro.optInt("hour", 9),
                    minute = ro.optInt("minute", 0),
                    daysOfWeek = days,
                    dayOfMonth = ro.optInt("dayOfMonth", 1),
                    conditionKey = ro.optString("conditionKey"),
                    zoneId = ro.optString("zoneId", "UTC")
                ),
                actions = actions,
                status = runCatching { AutomationStatus.valueOf(o.optString("status")) }.getOrDefault(AutomationStatus.ACTIVE),
                nextRunAtMs = o.optLong("nextRunAtMs", 0L),
                lastRunAtMs = o.optLong("lastRunAtMs", 0L),
                failureCount = o.optInt("failureCount", 0),
                progressPercent = o.optInt("progressPercent", 0)
            )
            if (t.taskId.isNotBlank()) {
                tasks[t.taskId] = t
                count++
            }
        }
        return count
    }
}
