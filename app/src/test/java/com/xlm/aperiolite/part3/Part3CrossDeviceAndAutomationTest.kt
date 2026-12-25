package com.xlm.aperiolite.part3

import com.xlm.aperiolite.part3.automation.AutomationAction
import com.xlm.aperiolite.part3.automation.AutomationActionExecutor
import com.xlm.aperiolite.part3.automation.AutomationFailureNotifier
import com.xlm.aperiolite.part3.automation.AutomationScheduler
import com.xlm.aperiolite.part3.automation.AutomationStatus
import com.xlm.aperiolite.part3.automation.AutomationTask
import com.xlm.aperiolite.part3.automation.AutomationTemplates
import com.xlm.aperiolite.part3.automation.ScheduleRule
import com.xlm.aperiolite.part3.automation.ScheduleType
import com.xlm.aperiolite.part3.crossdevice.CrossDeviceHub
import com.xlm.aperiolite.part3.crossdevice.DeviceLinkState
import com.xlm.aperiolite.part3.crossdevice.DevicePlatform
import com.xlm.aperiolite.part3.crossdevice.QrPairingPayload
import com.xlm.aperiolite.part3.crossdevice.SyncPayloadType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class Part3CrossDeviceAndAutomationTest {

    @Test
    fun crossDevicePairingEncryptDecryptReplayAndRevocation() {
        val dir = Files.createTempDirectory("aperiolite_part3_cd").toFile()
        try {
            var now = 1_700_000_000_000L
            val phoneStore = File(dir, "phone_devices.json")
            val pc = CrossDeviceHub("pc-1", clockMs = { now })
            val phone = CrossDeviceHub("phone-1", storageFile = phoneStore, clockMs = { now })

            val secret = CrossDeviceHub.generateSharedKeyBase64()
            val qr = pc.createPairingPayload("我的笔记本", DevicePlatform.WINDOWS, "192.168.1.20:8765", secret, ttlMs = 60_000L)
            val parsedQr = QrPairingPayload.fromJson(qr.toJson())!!

            // 无效签名不能消耗合法二维码 nonce。
            val forgedQr = parsedQr.copy(signatureBase64 = "forged-signature")
            assertTrue(phone.verifyAndPair(forgedQr, secret).isFailure)

            // 首次配对成功
            val paired = phone.verifyAndPair(parsedQr, secret)
            assertTrue(paired.isSuccess)
            assertEquals(DeviceLinkState.ONLINE, paired.getOrThrow().state)

            // 同一二维码重放攻击必须失败
            val replay = phone.verifyAndPair(parsedQr, secret)
            assertTrue(replay.isFailure)
            assertTrue(replay.exceptionOrNull() is SecurityException)

            // 双向配对后加密传输消息并防重放
            val phoneQr = phone.createPairingPayload("我的手机", DevicePlatform.ANDROID, "192.168.1.15:8765", secret)
            assertTrue(pc.verifyAndPair(phoneQr, secret).isSuccess)

            val env = pc.encryptEnvelope("phone-1", SyncPayloadType.LINK, "https://example.com/report").getOrThrow()
            // 完整性校验失败的伪造包不能占用合法 messageId。
            assertTrue(phone.decryptEnvelope(env.copy(sha256Hex = "00")).isFailure)
            val decrypted = phone.decryptEnvelope(env)
            assertEquals("https://example.com/report", decrypted.getOrThrow())
            // 同一消息 ID 重放必须被拒
            assertTrue(phone.decryptEnvelope(env).isFailure)

            // 文件分片 SHA-256 校验
            val data = "hello cross device transfer".toByteArray()
            val manifest = pc.buildFileManifest("report/../demo.txt", data, chunkSize = 1024)
            assertTrue(manifest.verifyChunk(0, data))
            assertFalse(manifest.verifyChunk(0, "tampered".toByteArray()))

            // 指数退避计算
            assertEquals(1_000L, CrossDeviceHub.computeBackoffDelayMs(0))
            assertEquals(4_000L, CrossDeviceHub.computeBackoffDelayMs(2))
            assertEquals(60_000L, CrossDeviceHub.computeBackoffDelayMs(10))

            // 远程撤销后禁止继续发送和静默恢复上线
            assertTrue(phone.revokeDevice("pc-1"))
            assertEquals(DeviceLinkState.REVOKED, phone.updateLinkState("pc-1", DeviceLinkState.ONLINE)?.state)
            assertTrue(phone.encryptEnvelope("pc-1", SyncPayloadType.TEXT, "blocked").isFailure)

            // 持久化重载验证
            val reloaded = CrossDeviceHub("phone-1", storageFile = phoneStore)
            assertEquals(1, reloaded.load())
            assertEquals(DeviceLinkState.REVOKED, reloaded.getDevice("pc-1")?.state)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun automationSchedulerComputesMonthEndRunsSequentiallyAndRecovers() {
        val dir = Files.createTempDirectory("aperiolite_part3_auto").toFile()
        try {
            val storeFile = File(dir, "automation.json")
            // 2024-01-31 10:00 UTC -> 下一月应夹紧到 2024-02-29（闰年）
            val jan31 = ZonedDateTime.of(2024, 1, 31, 10, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
            var now = jan31
            var failedReason = ""
            val scheduler = AutomationScheduler(
                storageFile = storeFile,
                clockMs = { now },
                failureNotifier = object : AutomationFailureNotifier {
                    override fun onTaskFailed(task: AutomationTask, reason: String) {
                        failedReason = reason
                    }
                }
            )

            val monthlyRule = ScheduleRule(ScheduleType.MONTHLY, hour = 9, minute = 0, dayOfMonth = 31, zoneId = "UTC")
            val nextMs = scheduler.computeNextRunAtMs(monthlyRule, afterMs = jan31)
            val nextZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nextMs), ZoneId.of("UTC"))
            assertEquals(2024, nextZdt.year)
            assertEquals(2, nextZdt.monthValue)
            assertEquals(29, nextZdt.dayOfMonth)

            // 模板任务顺序执行成功
            val briefing = scheduler.upsertTask(AutomationTemplates.morningBriefing(hour = 8, minute = 0, zoneId = "UTC"))
            val okRec = scheduler.runTask(briefing.taskId, object : AutomationActionExecutor {
                override fun execute(action: AutomationAction) = Result.success("done")
            })
            assertNotNull(okRec)
            assertTrue(okRec!!.success)
            assertEquals(3, okRec.completedActions)

            // 第二步失败应触发通知并标记 FAILED
            val failTask = scheduler.upsertTask(
                AutomationTask(
                    name = "失败测试任务",
                    rule = ScheduleRule(ScheduleType.CONDITION, conditionKey = "wifi_home"),
                    actions = listOf(
                        AutomationAction(title = "步骤1", actionType = "a1"),
                        AutomationAction(title = "步骤2", actionType = "a2")
                    )
                )
            )
            assertEquals(1, scheduler.findTasksForCondition("wifi_home").size)
            val failRec = scheduler.runTask(failTask.taskId, object : AutomationActionExecutor {
                override fun execute(action: AutomationAction) =
                    if (action.actionType == "a2") Result.failure(IllegalStateException("network down"))
                    else Result.success("ok")
            })
            assertFalse(failRec!!.success)
            assertTrue(failedReason.contains("步骤2"))
            assertEquals(AutomationStatus.FAILED, scheduler.listTasks().first { it.taskId == failTask.taskId }.status)

            // 重启后发现到期漏跑任务
            val overdue = scheduler.upsertTask(
                AutomationTask(
                    name = "一次性漏跑",
                    rule = ScheduleRule(ScheduleType.ONCE, runAtMs = now - 1_000L),
                    actions = emptyList()
                )
            )
            val reloaded = AutomationScheduler(storageFile = storeFile, clockMs = { now })
            assertEquals(3, reloaded.load())
            assertTrue(reloaded.findDueTasks(now).any { it.taskId == overdue.taskId })
        } finally {
            dir.deleteRecursively()
        }
    }
}
