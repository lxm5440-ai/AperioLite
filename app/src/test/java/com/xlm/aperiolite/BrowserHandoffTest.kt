package com.xlm.aperiolite

import com.xlm.aperiolite.core.BrowserAutomation
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Browser handoff, TaskState serialization, and need-user detection tests. */
class BrowserHandoffTest {

    @Test fun manualTakeoverMarkerIsNeverTreatedAsStaleCleanupData() {
        assertTrue(BrowserAutomation.shouldPreserveDuringCleanup("manual_takeover"))
        assertTrue(BrowserAutomation.shouldPreserveDuringCleanup("task_state.json"))
        assertTrue(BrowserAutomation.shouldPreserveDuringCleanup("need_user_notice"))
        assertFalse(BrowserAutomation.shouldPreserveDuringCleanup("handoff_snapshot.txt"))
        assertFalse(BrowserAutomation.shouldPreserveDuringCleanup("result_123.json"))
    }

    @Test fun ordinaryReadDoesNotInvalidateBatchByItself() {
        assertFalse(BrowserAutomation.shouldStopStepsAfterHandoff(
            BrowserAutomation.Outcome(true, "普通页面读取")))
    }

    @Test fun consumedHandoffSnapshotStopsOldBatch() {
        assertTrue(BrowserAutomation.shouldStopStepsAfterHandoff(
            BrowserAutomation.Outcome(
                true, "用户交回时的最新页面",
                handoffSnapshot = true)))
    }

    @Test fun taskStateRoundTripsThroughJson() {
        val orig = BrowserAutomation.TaskState(
            taskId = "task-123",
            currentStep = "正在点击：登录",
            taskStatus = BrowserAutomation.TaskStatus.NEED_USER,
            pageUrl = "https://example.com/login",
            pageTitle = "登录",
            screenshotPath = "/data/preview_thumb.jpg",
            needUser = true,
            needUserReason = "页面出现验证码或安全校验",
            lastUpdated = 1735266000000L
        )
        val parsed = BrowserAutomation.TaskState.fromJson(orig.toJson().toString())
        assertNotNull(parsed)
        assertEquals(orig.taskId, parsed?.taskId)
        assertEquals(orig.currentStep, parsed?.currentStep)
        assertEquals(orig.taskStatus, parsed?.taskStatus)
        assertEquals(orig.pageUrl, parsed?.pageUrl)
        assertEquals(orig.pageTitle, parsed?.pageTitle)
        assertEquals(orig.screenshotPath, parsed?.screenshotPath)
        assertEquals(orig.needUser, parsed?.needUser)
        assertEquals(orig.needUserReason, parsed?.needUserReason)
        assertEquals(orig.lastUpdated, parsed?.lastUpdated)
    }

    @Test fun detectsCaptchaTwoFactorAndPasswordLogin() {
        val captcha = JSONObject()
            .put("title", "安全验证")
            .put("url", "https://example.com/check")
            .put("text", "请完成人机验证后继续访问")
        assertNotNull(BrowserAutomation.detectNeedUserReason(captcha))

        val twoFa = JSONObject()
            .put("title", "账号验证")
            .put("url", "https://example.com/2fa")
            .put("text", "请输入短信验证码以完成登录")
        assertNotNull(BrowserAutomation.detectNeedUserReason(twoFa))

        val login = JSONObject()
            .put("title", "用户登录")
            .put("url", "https://example.com/login")
            .put("text", "欢迎登录系统")
            .put("inputs", JSONArray().put(
                JSONObject()
                    .put("hint", "密码")
                    .put("type", "password")
                    .put("filled", false)
                    .put("disabled", false)
            ))
        assertNotNull(BrowserAutomation.detectNeedUserReason(login))

        val normal = JSONObject()
            .put("title", "首页")
            .put("url", "https://example.com/")
            .put("text", "今日新闻与天气预报")
        assertNull(BrowserAutomation.detectNeedUserReason(normal))
    }
}
