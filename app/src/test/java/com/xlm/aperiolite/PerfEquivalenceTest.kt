package com.xlm.aperiolite

import com.xlm.aperiolite.core.shellOutputFailure
import com.xlm.aperiolite.voice.EchoFilter
import com.xlm.aperiolite.voice.WakeWordMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 性能优化等价回归（2026-12-23 大版本攒批）：
 * 1. 常量正则改文件级 lazy 缓存，只编译一次，表达式原文未动；
 * 2. EchoFilter 两个 DP 改两行轮换复用，不再每行分配；
 * 3. WakeWordMatcher 尾音集合只建一份、判定与剥前缀共用。
 * 全部只许更快，不许结果变：这里用笨办法参考实现逐组对答案。
 */
class PerfEquivalenceTest {

    // 确定性伪随机（不用真随机，失败可复现）
    private class Lcg(seed: Long) {
        private var s = seed
        fun next(bound: Int): Int {
            s = s * 6364136223846793005L + 1442695040888963407L
            return ((s ushr 33) % bound).toInt()
        }
    }

    private fun naiveLcs(a: String, b: String): Int {
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 1..a.length) for (j in 1..b.length) {
            dp[i][j] = if (a[i - 1] == b[j - 1]) dp[i - 1][j - 1] + 1
            else maxOf(dp[i - 1][j], dp[i][j - 1])
        }
        return dp[a.length][b.length]
    }

    private fun naiveLongestCommonLen(a: String, b: String): Int {
        var best = 0
        for (i in a.indices) for (j in i + 1..a.length) {
            if (j - i > best && a.substring(i, j) in b) best = j - i
        }
        return best
    }

    @Test fun echoDpMatchesNaiveOnManyInputs() {
        val rng = Lcg(20261223L)
        // 小字母表逼出大量公共段，复用行不清零的残留 bug 在这里现形
        val alphabet = "小欧打开微信电量"
        repeat(3000) {
            val a = buildString {
                repeat(rng.next(24)) { append(alphabet[rng.next(alphabet.length)]) }
            }
            val b = buildString {
                repeat(rng.next(24)) { append(alphabet[rng.next(alphabet.length)]) }
            }
            assertEquals("lcs($a,$b)", naiveLcs(a, b),
                EchoFilter.lcsLength(a, b))
            val sub = EchoFilter.longestCommonSubstring(a, b)
            assertEquals("lcsSub len($a,$b)",
                naiveLongestCommonLen(a, b), sub.length)
            assertTrue(sub.isEmpty() || (sub in a && sub in b))
        }
    }

    @Test fun echoDpEdgeCases() {
        assertEquals("", EchoFilter.longestCommonSubstring("", "小欧"))
        assertEquals("", EchoFilter.longestCommonSubstring("小欧", ""))
        assertEquals(0, EchoFilter.lcsLength("", ""))
        assertEquals("小欧小欧",
            EchoFilter.longestCommonSubstring("小欧小欧", "小欧小欧"))
        assertEquals(4, EchoFilter.lcsLength("小欧小欧", "小欧小欧"))
        assertEquals("", EchoFilter.longestCommonSubstring("甲乙", "丙丁"))
        assertEquals(0, EchoFilter.lcsLength("甲乙", "丙丁"))
        // 交替重复最容易让复用行残留旧值虚报长度
        assertEquals(4, EchoFilter.longestCommonSubstring(
            "ababab", "baba").length)
        assertEquals(4, EchoFilter.lcsLength("ababab", "baba"))
    }

    @Test fun wakeTailFormsSharedAndUnchanged() {
        for (tail in listOf("欧", "鸥", "欧欧", "鸥鸥", "欧小欧")) {
            assertEquals("score($tail)", 0.55,
                WakeWordMatcher.score(tail), 0.0)
            assertEquals("strip($tail)", "",
                WakeWordMatcher.stripWakePrefix(tail))
        }
        // 「小欧小」句首先吃到原字「小欧」按强命中算（既有行为，
        // 不是尾音弱命中）；剥前缀仍整句当残段不发指令
        assertEquals(1.0, WakeWordMatcher.score("小欧小"), 0.0)
        assertEquals("", WakeWordMatcher.stripWakePrefix("小欧小"))
        // 尾音连指令：强命中，剥掉残段只留指令
        assertEquals(0.80, WakeWordMatcher.score("欧小欧打开微信"), 0.0)
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("欧小欧打开微信"))
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("小欧小打开微信"))
        // 完整双遍不许被当尾音切掉一截
        assertEquals("打开微信",
            WakeWordMatcher.stripWakePrefix("小欧小欧打开微信"))
        // 不在尾音集合里的形态不唤醒
        assertEquals(0.0, WakeWordMatcher.score("欧欧欧"), 0.0)
        assertEquals(0.0, WakeWordMatcher.score("店小二"), 0.0)
        // 缓存正则的 clean 路径：标点/空白照常剥
        assertEquals(1.0, WakeWordMatcher.score("小欧，小欧！"), 0.0)
    }

    @Test fun cachedRegexBehaviorUnchanged() {
        // Channel 两个原本地 val 正则改缓存后判定不变
        assertTrue(shellOutputFailure(
            "am start -n com.example/.Main", "Error: Activity not started"))
        assertTrue(shellOutputFailure(
            "pm install x.apk", "Failure [INSTALL_FAILED]"))
        assertFalse(shellOutputFailure("ls /sdcard", "error: whatever"))
        assertFalse(shellOutputFailure("am start x", ""))
        assertFalse(shellOutputFailure("am start x", "Starting: Intent"))
    }

    @Test fun regexCacheActuallyInPlace() {
        // 防以后有人把缓存批量改回内联：主代码里 lazy 缓存的
        // 常量正则应保持在五百处以上（本批 581 个唯一表达式）
        val root = listOf(
            File("src/main/java"), File("app/src/main/java"))
            .firstOrNull { it.isDirectory }
            ?: error("main java dir not found from " +
                File(".").absolutePath)
        var lazyCount = 0
        val names = mutableSetOf<String>()
        root.walkTopDown().filter { it.extension == "kt" }.forEach { f ->
            val text = f.readText()
            lazyCount += Regex("""by lazy \{ Regex\(""")
                .findAll(text).count()
            Regex("""private val (cachedRegex\w+) by lazy""")
                .findAll(text).forEach { m ->
                    assertTrue("缓存正则重名 ${m.groupValues[1]}",
                        names.add(f.name + ":" + m.groupValues[1]))
                }
        }
        assertTrue("lazy 缓存正则只剩 $lazyCount 处", lazyCount >= 550)
    }
}
