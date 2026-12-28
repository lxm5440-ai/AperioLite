package com.xlm.aperiolite

import com.xlm.aperiolite.core.GoalMode
import com.xlm.aperiolite.core.ResultAudience
import com.xlm.aperiolite.data.Qualifiers
import com.xlm.aperiolite.tools.CloudEditRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * 2026-12-24 本地攒批批1：
 * 1. AssistPanel 上屏/朗读统一过 ResultAudience.forScreen；
 * 2. 快捷打开/设置/日历走 openedIntentResult 前台校验，
 *    不发完 Intent 就假报已打开；
 * 3. 用户可见「没说清」文案全换「还差/告诉我」，
 *    判定触发词与提示词不动（旧前缀判定保留兼容）。
 */
class Batch1Fix20261224Test {

    private fun mainSrc(): File {
        val rel = "src/main/java/com/xlm/aperiolite"
        for (base in listOf(File(rel), File("app/$rel"),
            File("../app/$rel"))) {
            if (base.isDirectory) return base
        }
        fail("找不到主源码目录，cwd=" + File(".").absolutePath)
        throw AssertionError("unreachable")
    }

    private fun src(rel: String): String =
        File(mainSrc(), rel).readText(Charsets.UTF_8)

    @Test fun goalModeWordingPlain() {
        val empty = GoalMode.create(GoalMode.Spec("", ""), 0L)
        assertFalse(empty.ok)
        assertTrue(empty.message, empty.message.contains("还差目标"))
        assertTrue(empty.message, empty.message.contains("告诉我"))
        assertFalse(empty.message, empty.message.contains("没说清"))
        assertFalse(empty.message, empty.message.contains("例：「"))
        val st = GoalMode.create(
            GoalMode.Spec("把唤醒修好", "喊小欧小欧能唤醒"), 1000L)
            .state!!
        val rec = GoalMode.recordRound(st, "", nowMs = 2000L)
        assertFalse(rec.ok)
        assertTrue(rec.message, rec.message.contains("还差这轮改了什么"))
        assertTrue(rec.message, rec.message.contains("告诉我"))
        assertFalse(rec.message, rec.message.contains("没说清"))
        assertFalse(rec.message, rec.message.contains("例：「"))
    }

    @Test fun qualifierBlankKeywordWording() {
        val del = Qualifiers.applyCommand(emptyList(),
            Qualifiers.Command.Delete(""), 1000L)
        assertFalse(del.changed)
        assertTrue(del.message, del.message.contains("还差要删哪条"))
        assertTrue(del.message, del.message.contains("告诉我"))
        assertFalse(del.message, del.message.contains("没说清"))
        val on = Qualifiers.applyCommand(emptyList(),
            Qualifiers.Command.SetEnabled("", true), 1000L)
        assertFalse(on.changed)
        assertTrue(on.message, on.message.contains("还差要打开哪条"))
        assertFalse(on.message, on.message.contains("没说清"))
    }

    @Test fun cloudEditProblemsWording() {
        val problems = CloudEditRequest("").problems()
        assertTrue(problems.toString(),
            problems.any { it.contains("还差要云端改什么") })
        assertTrue(problems.none { it.contains("没说清") })
    }

    @Test fun resultAudienceStripsInternalForPanel() {
        assertEquals("手电筒打开了", ResultAudience.forScreen(
            "【直达执行·手电筒】手电筒打开了"))
        assertEquals("没听清改什么，未修改。",
            ResultAudience.forScreen(
                "没听清改什么，未修改。这样说：「打开手电筒」"))
    }

    @Test fun assistPanelUsesForScreenAndSpeaksStripped() {
        val s = src("ui/AssistPanel.kt")
        // ResultAudience may be fully-qualified and line-wrapped.
        assertTrue(s.contains("forScreen(answer)"))
        // ToolReplySplit removes the raw tool payload before it is spoken.
        // 决策协议先剥离内部标记，再拆分工具原始回执。
        assertTrue(s.contains("ToolReplySplit.split(visibleAnswer)"))
        assertTrue(s.contains("speak(spokenAnswer)"))
        assertFalse(s.contains("stripDirectLabels(answer)"))
    }

    @Test fun quickOpenAndMediaVerifyForeground() {
        for (rel in listOf("tools/BuiltinPacksLife.kt",
            "tools/BuiltinPacksMedia.kt")) {
            val s = src(rel)
            assertTrue(rel, s.split("openedIntentResult(ctx")
                .size - 1 >= 3)
            // 不许发完 Intent 直接报已打开
            assertFalse(rel, s.contains("ToolResult(true, \"已打开"))
        }
        // 打开应用已从 Tools.kt 拆到 AppLaunchTools.kt（同包）
        val tools = src("tools/AppLaunchTools.kt")
        assertTrue(tools.contains("fun openedIntentResult("))
        assertTrue(tools.contains("无法确认是否真到前台"))
        assertTrue(tools.contains("openedResult(label, pkg, msg)"))
    }

    @Test fun describePrefixAndGateCompat() {
        val life = src("tools/BuiltinPacksLife.kt")
        assertTrue(life.contains("还差要画的画面"))
        assertTrue(life.contains("还差要拍的画面"))
        assertFalse(life.contains("还没说清"))
        // 判定同步认新前缀，旧触发词保留兼容不失效
        for (rel in listOf("tools/ToolQueue.kt",
            "ui/FloatingDot.kt", "ui/MainActivity.kt")) {
            val s = src(rel)
            assertTrue(rel, s.contains("startsWith(\"还差要\")"))
            assertTrue(rel, s.contains("startsWith(\"还没说清\")"))
        }
    }

    @Test fun noUserVisibleMeiShuoQingLeft() {
        val violations = mutableListOf<String>()
        mainSrc().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { f ->
                f.readLines(Charsets.UTF_8)
                    .forEachIndexed { i, line ->
                        if ("没说清" !in line) return@forEachIndexed
                        val t = line.trim()
                        val allowed = t.startsWith("//") ||
                            t.startsWith("*") ||
                            t.startsWith("/**") ||
                            // 判定触发词兼容保留
                            line.contains("startsWith(\"还没说清\")") ||
                            // ArgGapFill：给模型的提示词 +
                            // 失败语境判定词表，非用户文案
                            f.name == "ArgGapFill.kt"
                        if (!allowed) violations +=
                            f.name + ":" + (i + 1) + " " + t
                    }
            }
        assertEquals(violations.joinToString("\n"),
            emptyList<String>(), violations)
    }
}
