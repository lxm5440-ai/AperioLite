package com.xlm.aperiolite

import com.xlm.aperiolite.core.DirectRouter
import com.xlm.aperiolite.core.RouteFacts
import com.xlm.aperiolite.core.RouteKind
import com.xlm.aperiolite.core.RoutePriority
import com.xlm.aperiolite.ui.WakeCapsuleTtlLogic
import com.xlm.aperiolite.ui.WakeFollowUpLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-24 三口子：①「说完了」拦截为结束信号；
 * ②「没事啦」后胶囊 TTL 销毁不无限挂；③单字方向
 * 去规则化后放行模型（原规则承接已停用）。接线（底部窗/通话/主聊天真调用）
 * 靠代码审查+真机验收，这里测纯逻辑与对照不误吞。
 */
class SessionEndDirection20261224Test {

    // ---- 口子1：说完了拦截 ----

    @Test fun doneSpeakingVariantsEnd() {
        for (w in listOf("说完了", "说完啦", "说完了啦",
                "我说完了", "我说完啦", "讲完了", "讲完啦",
                "我讲完了", "就这些", "就这些吧", "没了",
                "没啦", "说完了。", "小欧小欧说完了",
                "说完了谢谢")) {
            assertTrue("应拦截: $w",
                WakeFollowUpLogic.isDoneSpeaking(w))
            assertTrue("应结束: $w",
                WakeFollowUpLogic.isStopWord(w))
            assertTrue("窄口径应结束: $w",
                WakeFollowUpLogic.isSessionEndWord(w))
        }
    }

    @Test fun doneSpeakingDoesNotSwallowContent() {
        // 提问/带内容/叙述不许被当说完信号吞掉
        for (w in listOf("说完了吗", "我说完了吗", "就这些吗",
                "他说完了你再打开微信", "说完了就打开微信",
                "讲完了这个故事", "没了电", "没了信号怎么办",
                "你说完了", "完了", "现在几点", "")) {
            assertFalse("不该拦截: $w",
                WakeFollowUpLogic.isDoneSpeaking(w))
            assertFalse("不该结束: $w",
                WakeFollowUpLogic.isStopWord(w))
        }
    }

    @Test fun sessionEndWordIsNarrow() {
        // 打字/通话窄口径：没事类+说完类+挂断类才结束
        for (w in listOf("没事啦", "没事了", "没事", "没事儿",
                "说完了", "挂断", "结束通话", "没事啦谢谢"))
            assertTrue("应结束: $w",
                WakeFollowUpLogic.isSessionEndWord(w))
        // 应答/取消确认不顺手关窗挂断
        for (w in listOf("好了", "好啦", "算了", "就这样",
                "不用了", "没事的话帮我打开微信", "挂断电话吗"))
            assertFalse("不该结束: $w",
                WakeFollowUpLogic.isSessionEndWord(w))
        // 语音连续对话宽口径不变
        assertTrue(WakeFollowUpLogic.isStopWord("好了"))
        assertTrue(WakeFollowUpLogic.isStopWord("没事啦"))
    }

    // ---- 口子2：胶囊销毁 TTL ----

    @Test fun capsuleDestroyTtlBounded() {
        // 明确结束后限时销毁：留一截看收尾话，不无限挂
        assertTrue(WakeCapsuleTtlLogic.DESTROY_AFTER_END_MS
            in 800L..5_000L)
        assertTrue(WakeCapsuleTtlLogic.IDLE_RECHECK_MS
            in 1_000L..15_000L)
        // 基线：同代次、唤醒窗、没在听/答/续听/等确认/
        // 打草稿 -> 必销毁
        assertTrue(WakeCapsuleTtlLogic.shouldDestroy(
            genAtEnd = 7, currentGen = 7, modeIsWake = true,
            listening = false, sending = false,
            continuous = false, pendingConfirm = false,
            userTypingDraft = false))
    }

    @Test fun capsuleDestroyDoesNotKillNewSession() {
        // 代次变了=新一轮唤醒/新指令，旧 TTL 不收新窗
        assertFalse(WakeCapsuleTtlLogic.shouldDestroy(
            7, 8, true, false, false, false, false, false))
        // 已不在唤醒窗（重复销毁幂等）不动作
        assertFalse(WakeCapsuleTtlLogic.shouldDestroy(
            7, 7, false, false, false, false, false, false))
        // 还在听/答/续听/等确认/打草稿：不 yank
        assertFalse(WakeCapsuleTtlLogic.shouldDestroy(
            7, 7, true, true, false, false, false, false))
        assertFalse(WakeCapsuleTtlLogic.shouldDestroy(
            7, 7, true, false, true, false, false, false))
        assertFalse(WakeCapsuleTtlLogic.shouldDestroy(
            7, 7, true, false, false, true, false, false))
        assertFalse(WakeCapsuleTtlLogic.shouldDestroy(
            7, 7, true, false, false, false, true, false))
        assertFalse(WakeCapsuleTtlLogic.shouldDestroy(
            7, 7, true, false, false, false, false, true))
    }

    @Test fun hardTtl60sBackstop() {
        // 60 秒硬 TTL：1.8 秒销毁被草稿挡下也最迟 60 秒收
        assertEquals(60_000L, WakeCapsuleTtlLogic.HARD_TTL_MS)
        assertTrue(WakeCapsuleTtlLogic.shouldHardDestroy(
            7, 7, true, false, false, false, false))
        // 代次变/不在唤醒窗/还在听答续听等确认：不 yank
        assertFalse(WakeCapsuleTtlLogic.shouldHardDestroy(
            7, 8, true, false, false, false, false))
        assertFalse(WakeCapsuleTtlLogic.shouldHardDestroy(
            7, 7, false, false, false, false, false))
        assertFalse(WakeCapsuleTtlLogic.shouldHardDestroy(
            7, 7, true, true, false, false, false))
        assertFalse(WakeCapsuleTtlLogic.shouldHardDestroy(
            7, 7, true, false, true, false, false))
        assertFalse(WakeCapsuleTtlLogic.shouldHardDestroy(
            7, 7, true, false, false, true, false))
        assertFalse(WakeCapsuleTtlLogic.shouldHardDestroy(
            7, 7, true, false, false, false, true))
    }

    @Test fun followUpNoticeStaleDetection() {
        // 顶部黑条残留清扫只认续听提示，不清别的提示
        for (t in listOf("接着说…（说「没事了」结束）",
                "在的，请说…（说「没事了」结束）",
                "好，先到这。再喊「小欧小欧」接着聊。",
                "还在听，接着说…"))
            assertTrue(t, WakeFollowUpLogic.isFollowUpNotice(t))
        for (t in listOf("", "已停止", "正忙着，这句先放输入框，没发",
                "生成可能扣费，先说「确认」或「取消」"))
            assertFalse(t, WakeFollowUpLogic.isFollowUpNotice(t))
    }

    @Test fun idleRecheckInsteadOfDying() {
        // 闲置到点忙/打字：排复检不许计时死掉挂 forever
        assertTrue(WakeCapsuleTtlLogic.idleShouldRecheck(
            listening = true, sending = false,
            pendingConfirm = false, userTyping = false))
        assertTrue(WakeCapsuleTtlLogic.idleShouldRecheck(
            false, true, false, false))
        assertTrue(WakeCapsuleTtlLogic.idleShouldRecheck(
            false, false, true, false))
        assertTrue(WakeCapsuleTtlLogic.idleShouldRecheck(
            false, false, false, true))
        assertFalse(WakeCapsuleTtlLogic.idleShouldRecheck(
            false, false, false, false))
    }

    // ---- 口子3：单字方向（去规则化后放行模型） ----

    @Test fun singleDirectionGoesToModel() {
        // 省略方向不再规则承接上一件操作，整句放行模型
        // 靠状态摘要理解；签名保留兼容调用方
        val hist = listOf("上滑抖音")
        for (w in listOf("下", "上", "往下", "下滑", "下一个"))
            assertNull(w,
                DirectRouter.contextualDirectionText(w, hist))
        assertNull(DirectRouter.contextualDirectionText("右",
            listOf("左滑微信")))
        assertNull(DirectRouter.contextualDirectionText("下",
            listOf("在抖音里上滑")))
        assertNull(DirectRouter.contextualDirectionText("下。",
            listOf("刷抖音")))
    }

    @Test fun directionChainGoesToModel() {
        val hist = listOf("上滑抖音", "下", "下", "下滑")
        assertNull(DirectRouter.contextualDirectionText("下", hist))
        assertNull(DirectRouter.contextualDirectionText("上", hist))
    }

    @Test fun directionWithoutContextDoesNotFire() {
        // 无上文/上文不是操作/中间隔了闲聊：不误触发
        assertNull(DirectRouter.contextualDirectionText(
            "下", emptyList()))
        assertNull(DirectRouter.contextualDirectionText(
            "下", listOf("今天天气怎么样")))
        assertNull(DirectRouter.contextualDirectionText(
            "下", listOf("上滑抖音", "今天天气怎么样")))
        assertNull(DirectRouter.contextualDirectionText(
            "下", listOf("打开抖音")))
        // 日常单字回复不受影响
        for (w in listOf("好", "嗯", "对", "是"))
            assertNull("日常单字不承接: $w",
                DirectRouter.contextualDirectionText(
                    w, listOf("上滑抖音")))
        // 疑问/否定不是下令
        assertNull(DirectRouter.contextualDirectionText(
            "下吗", listOf("上滑抖音")))
        assertFalse(DirectRouter.isDirectionFollowUp("别下"))
        assertFalse(DirectRouter.isDirectionFollowUp("好"))
        assertFalse(DirectRouter.isDirectionFollowUp("下"))
    }

    @Test fun directionNotWeakFollowUpRetry() {
        // 单字方向不是弱追问重试（不许原样重做上滑），
        // 直达命中时优先级表放行直达
        assertFalse(RoutePriority.looksLikeFollowUp("下"))
        assertFalse(RoutePriority.looksLikeFollowUp("上"))
        assertEquals(RouteKind.DIRECT_TOOL,
            RoutePriority.choose(RouteFacts(
                userText = "下", hasPrevTask = true,
                directHitReady = true)))
        // 无上文的日常单字放行模型
        assertEquals(RouteKind.LET_MODEL_DECIDE,
            RoutePriority.choose(RouteFacts(userText = "好")))
    }
}
