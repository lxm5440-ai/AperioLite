package com.xlm.aperiolite

import com.xlm.aperiolite.ui.WakeFollowUpLogic
import com.xlm.aperiolite.voice.BargeInDetector
import com.xlm.aperiolite.voice.BargeSessionOwners
import com.xlm.aperiolite.voice.SpeakerMuteLogic
import com.xlm.aperiolite.voice.SpeakerRegistry
import com.xlm.aperiolite.voice.WakeStandbyLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-23 真机三问题攒批单测：
 * 1) 第一次唤醒好、停止后第二次唤不醒（待命恢复自愈判定）；
 * 2) 回复/朗读时不能插话（多播报器注册、多会话持有打断）；
 * 3) 说「没事啦」会话没结束、占位气泡进历史、麦克风一直
 *    占用（结束词变体、静音闸；占位/释放接线靠代码审查）。
 */
class VoiceBargeWakeRecoveryTest {

    // ---------- 打断：多播报器注册表 ----------
    @Test fun speakerRegistryTracksAllSpeakersNotJustLast() {
        val speaking = mutableSetOf<String>()
        val reg = SpeakerRegistry<String> { it in speaking }
        reg.register("main")
        reg.register("wake")
        reg.register("assist")
        // 后建的唤醒窗播报器不能顶掉主界面那个：主界面在念
        // 就要判在念（旧单槽盯着没念的那个，打断永不触发）
        speaking += "main"
        assertTrue(reg.anySpeaking())
        assertEquals(listOf("main"), reg.speaking())
        speaking += "wake"
        assertEquals(setOf("main", "wake"), reg.speaking().toSet())
        // 注销一个不误清别的
        reg.unregister("main")
        assertTrue(reg.anySpeaking())
        speaking.clear()
        assertFalse(reg.anySpeaking())
        reg.unregister("wake")
        reg.unregister("assist")
        assertTrue(reg.snapshot().isEmpty())
    }

    // ---------- 打断：多会话持有 ----------
    @Test fun bargeOwnersReleaseOnlyWhenAllDone() {
        val owners = BargeSessionOwners()
        val keepAlive = Any(); val main = Any(); val wake = Any()
        assertTrue(owners.acquire(keepAlive, callMode = true))
        assertFalse(owners.acquire(main, callMode = true))
        assertFalse(owners.acquire(wake, callMode = false))
        assertTrue(owners.anyCall())
        // 唤醒窗结束释放自己的，不掐通话的监听
        assertFalse(owners.release(wake))
        assertTrue(owners.anyCall())
        // 通话持有者逐个走：还有人持有时不报空，
        // 最后一个释放才报空（停监听线程）
        assertFalse(owners.release(keepAlive))
        assertTrue(owners.release(main))
        assertTrue(owners.isEmpty())
        assertFalse(owners.anyCall())
        // 同令牌重复 acquire 升级通话模式不叠持有
        assertTrue(owners.acquire(wake, callMode = false))
        assertFalse(owners.acquire(wake, callMode = true))
        assertTrue(owners.anyCall())
        assertTrue(owners.release(wake))
    }

    @Test fun normalVolumeBargeInTriggers() {
        // 通话有回声消除：普通音量插话 rms 只比门限
        // 高一截也要触发；无消除严档另测防回声误停
        val d = BargeInDetector(echoCancelled = true)
        repeat(7) {
            assertFalse(d.feed(1000 + it * 20L, 0.7, 340.0, 320.0))
        }
        assertTrue(d.feed(1200, 0.7, 340.0, 320.0))
        // 概率不够严门限（自声回授特征差）不触发
        val echo = BargeInDetector(echoCancelled = false)
        repeat(20) {
            assertFalse(echo.feed(1000 + it * 20L, 0.55, 500.0, 320.0))
        }
    }

    // ---------- 待命恢复自愈 ----------
    @Test fun canStandbyNeedsAllGatesOpen() {
        val t = 100_000L
        assertTrue(WakeStandbyLogic.canStandby(
            true, false, false, 0L, false, t))
        // 打断监听占麦时待命让开
        assertFalse(WakeStandbyLogic.canStandby(
            true, false, false, 0L, true, t))
        // 会话暂停/抑制期没过让开，过了恢复
        assertFalse(WakeStandbyLogic.canStandby(
            true, false, false, t + 5_000L, false, t))
        assertTrue(WakeStandbyLogic.canStandby(
            true, false, false, t - 1L, false, t))
        // 确认中/通话让开/没运行都不待命
        assertFalse(WakeStandbyLogic.canStandby(
            true, true, false, 0L, false, t))
        assertFalse(WakeStandbyLogic.canStandby(
            true, false, true, 0L, false, t))
        assertFalse(WakeStandbyLogic.canStandby(
            false, false, false, 0L, false, t))
    }

    @Test fun checkingStuckOnlyAfterLongTimeout() {
        val t = 100_000L
        assertFalse(WakeStandbyLogic.isCheckingStuck(false, t, t + 60_000L))
        assertFalse(WakeStandbyLogic.isCheckingStuck(true, 0L, t + 60_000L))
        assertFalse(WakeStandbyLogic.isCheckingStuck(true, t, t + 9_000L))
        assertTrue(WakeStandbyLogic.isCheckingStuck(true, t, t + 21_000L))
    }

    @Test fun resumePullsServiceBackOnlyWhenDesired() {
        // 实例被杀/没在跑 + 开关开着 + 没通话让开：拉回来
        assertTrue(WakeStandbyLogic.resumeNeedsServiceStart(
            false, false, false, true))
        assertTrue(WakeStandbyLogic.resumeNeedsServiceStart(
            true, false, false, true))
        // 已在跑不重复拉；用户关了唤醒不拉；通话让开不拉
        assertFalse(WakeStandbyLogic.resumeNeedsServiceStart(
            true, true, false, true))
        assertFalse(WakeStandbyLogic.resumeNeedsServiceStart(
            false, false, false, false))
        assertFalse(WakeStandbyLogic.resumeNeedsServiceStart(
            false, false, true, true))
    }

    @Test fun forceRebuildOnlyWhenThreadHungAndUnderCap() {
        val t = 100_000L
        // 线程已死走普通重建，不强制
        assertFalse(WakeStandbyLogic.shouldForceRebuild(
            false, t - 60_000L, t - 60_000L, t, 0))
        // 心跳刚超时先等旧线程退出
        assertFalse(WakeStandbyLogic.shouldForceRebuild(
            true, t - 11_000L, t - 60_000L, t, 0))
        // 活着但 20 秒没帧：read 卡死，强制另起
        assertTrue(WakeStandbyLogic.shouldForceRebuild(
            true, t - 21_000L, t - 60_000L, t, 0))
        // 无帧进展强制到上限就停，不泄漏线程
        assertFalse(WakeStandbyLogic.shouldForceRebuild(
            true, t - 60_000L, t - 60_000L, t,
            WakeStandbyLogic.MAX_FORCE_REBUILDS))
    }

    // ---------- 结束词变体 ----------
    @Test fun stopWordVariantsEndSession() {
        for (w in listOf(
            "没事啦", "没事了啦", "没事儿", "没事的", "不用啦",
            "不用了谢谢", "谢谢不用了", "好了没事了", "好啦",
            "就这样", "先这样吧", "结束啦", "停下", "别听了",
            "不用听了", "拜拜", "没事了。", "没事啦！",
            "小欧小欧没事了", "没事了谢谢啦", "不用了啦")) {
            assertTrue("应结束: $w", WakeFollowUpLogic.isStopWord(w))
        }
    }

    @Test fun normalCommandsAreNotStopWords() {
        for (w in listOf(
            "没事帮我打开抖音", "不用了帮我查一下天气",
            "好了吗", "现在几点了", "结束这个任务然后打开微信",
            "停一下先别关", "谢谢你帮我订个闹钟")) {
            assertFalse("不该结束: $w", WakeFollowUpLogic.isStopWord(w))
        }
    }

    // ---------- 聆听静音闸 ----------
    @Test fun speakerMuteExpires() {
        val t = 100_000L
        assertFalse(SpeakerMuteLogic.isMuted(0L, t))
        assertTrue(SpeakerMuteLogic.isMuted(t, t + 1_000L))
        assertTrue(SpeakerMuteLogic.isMuted(
            t, t + SpeakerMuteLogic.MAX_MUTE_MS - 1L))
        assertFalse(SpeakerMuteLogic.isMuted(
            t, t + SpeakerMuteLogic.MAX_MUTE_MS))
    }
}
