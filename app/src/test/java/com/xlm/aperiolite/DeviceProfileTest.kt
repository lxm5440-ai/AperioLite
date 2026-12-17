package com.xlm.aperiolite

import com.xlm.aperiolite.core.AudioSourcePolicy
import com.xlm.aperiolite.core.ChannelHealthLogic
import com.xlm.aperiolite.core.GuideCandidate
import com.xlm.aperiolite.core.GuideTarget
import com.xlm.aperiolite.core.RomDetect
import com.xlm.aperiolite.core.RomFamily
import com.xlm.aperiolite.core.RomGuide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 能力探测+ROM 家族引导：纯逻辑，不按具体机型硬编码。 */
class DeviceProfileTest {

    @Test fun romFamilyByManufacturer() {
        assertEquals(RomFamily.XIAOMI,
            RomDetect.family("Xiaomi", "Redmi"))
        assertEquals(RomFamily.COLOROS,
            RomDetect.family("OPPO", "OnePlus"))
        assertEquals(RomFamily.COLOROS,
            RomDetect.family("realme", "realme"))
        assertEquals(RomFamily.ORIGINOS,
            RomDetect.family("vivo", "iQOO"))
        assertEquals(RomFamily.HUAWEI,
            RomDetect.family("HUAWEI", "HONOR"))
        assertEquals(RomFamily.SAMSUNG,
            RomDetect.family("samsung", "samsung"))
        assertEquals(RomFamily.AOSP,
            RomDetect.family("Google", "google"))
        // 认不出不猜类原生
        assertEquals(RomFamily.OTHER,
            RomDetect.family("SomeBrand", "xyz"))
    }

    @Test fun romPropsBeatManufacturer() {
        // 移植包厂商名对不上时以系统属性为准
        assertEquals(RomFamily.XIAOMI, RomDetect.family(
            "samsung", "samsung",
            props = mapOf("ro.mi.os.version.name" to "OS2.0")))
        assertEquals(RomFamily.COLOROS, RomDetect.family(
            "unknown", "unknown",
            props = mapOf("ro.build.version.oplusrom" to "V14.0")))
        // 空属性不算命中
        assertEquals(RomFamily.SAMSUNG, RomDetect.family(
            "samsung", "samsung",
            props = mapOf("ro.mi.os.version.name" to "")))
    }

    @Test fun romFamilyByDisplayHint() {
        assertEquals(RomFamily.XIAOMI, RomDetect.family(
            "unknown", "unknown", display = "HyperOS 2.0"))
        assertEquals(RomFamily.SAMSUNG, RomDetect.family(
            "unknown", "unknown", fingerprint = "samsung/z3q/oneui"))
    }

    @Test fun guideCandidatesVendorFirstFallbackLast() {
        val miui = RomGuide.candidates(
            RomFamily.XIAOMI, GuideTarget.AUTO_START)
        assertTrue(miui.first() is GuideCandidate.Component)
        assertEquals(GuideCandidate.AppDetails, miui.last())
        // 电池类兜底先系统电池优化列表、最后应用设置
        val battery = RomGuide.candidates(
            RomFamily.COLOROS, GuideTarget.VENDOR_BATTERY)
        assertTrue(battery.first() is GuideCandidate.Component)
        assertEquals(GuideCandidate.AppDetails, battery.last())
        assertTrue(battery[battery.size - 2] is GuideCandidate.Action)
        // 类原生/其他没有厂商页，只有标准兜底
        val aosp = RomGuide.candidates(
            RomFamily.AOSP, GuideTarget.AUTO_START)
        assertEquals(listOf(GuideCandidate.AppDetails), aosp)
        // 每家每类最后都有兜底，绝不无路可走
        for (family in RomFamily.entries) {
            for (target in GuideTarget.entries) {
                assertEquals(GuideCandidate.AppDetails,
                    RomGuide.candidates(family, target).last())
                assertTrue(RomGuide.steps(family, target).isNotBlank())
            }
        }
    }

    @Test fun samsungStepsSayNoAutostartSwitch() {
        assertTrue(RomGuide.steps(RomFamily.SAMSUNG,
            GuideTarget.AUTO_START).contains("没有自启动开关"))
    }

    @Test fun audioSourceOrderRemembersGoodAndSkipsBad() {
        val mic = 1
        val voiceRec = 6
        val now = 1_000_000L
        // 上次真能录的排第一
        assertEquals(listOf(voiceRec, mic), AudioSourcePolicy.order(
            listOf(mic, voiceRec), lastGood = voiceRec,
            badUntil = emptyMap(), now = now))
        // 刚失败的冷却期内排后
        assertEquals(listOf(voiceRec, mic), AudioSourcePolicy.order(
            listOf(mic, voiceRec), lastGood = mic,
            badUntil = mapOf(mic to now + 60_000), now = now))
        // 冷却过期恢复原顺序
        assertEquals(listOf(mic, voiceRec), AudioSourcePolicy.order(
            listOf(mic, voiceRec), lastGood = -1,
            badUntil = mapOf(mic to now - 1), now = now))
        // 全部冷却也照试，不锁死没麦
        assertEquals(listOf(mic, voiceRec), AudioSourcePolicy.order(
            listOf(mic, voiceRec), lastGood = -1,
            badUntil = mapOf(mic to now + 60_000,
                voiceRec to now + 60_000), now = now))
    }

    @Test fun channelHealthCooldownAndRecovery() {
        val now = 10_000_000L
        val recentFail = now - 60_000
        assertTrue(ChannelHealthLogic.shouldSkip(recentFail, 0, now))
        // 成功在失败之后就恢复优先
        assertFalse(ChannelHealthLogic.shouldSkip(
            recentFail, now - 30_000, now))
        // 冷却过期自动再试
        assertFalse(ChannelHealthLogic.shouldSkip(
            now - ChannelHealthLogic.COOLDOWN_MS - 1, 0, now))
        // 从没失败不跳过
        assertFalse(ChannelHealthLogic.shouldSkip(0, 0, now))
    }

    @Test fun preferAccessibilityOnlyWhenShellStuck() {
        val now = 10_000_000L
        val recentFail = now - 60_000
        assertTrue(ChannelHealthLogic.preferAccessibility(
            recentFail, 0, 0, 0, now))
        // 两边都刚失败仍走原顺序，不两边都躲
        assertFalse(ChannelHealthLogic.preferAccessibility(
            recentFail, 0, recentFail, 0, now))
        // 根/Shizuku 没失败不避开
        assertFalse(ChannelHealthLogic.preferAccessibility(
            0, recentFail, 0, 0, now))
    }
}
