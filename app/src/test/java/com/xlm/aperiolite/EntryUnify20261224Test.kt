package com.xlm.aperiolite

import android.content.Context
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.dormantDirectTool
import com.xlm.aperiolite.tools.parseModelCall
import com.xlm.aperiolite.voice.SpeechSilence
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 2026-12-24 入口层限制核查：低频包按需启用（用户/模型
 * 点名临时开、手动关过不复活）、助手面板直达统一、
 * 语音静默收尾统一不截断、手动语音/面板不吞结束词、
 * 内部过程不上屏。真机行为（识别停顿、面板真执行）
 * 另算未验。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EntryUnify20261224Test {

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        val matchText: String = ""
    ) : Tool {
        override val description = "测试工具"
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":" +
                "{\"text\":{\"type\":\"string\"}}}"
        override val risk: Risk get() = Risk.SAFE
        override fun match(text: String): Boolean =
            matchText.isNotEmpty() && text.trim() == matchText
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "办好了")
    }

    private fun registerPack(id: String, tool: Tool) {
        val manifest = PluginManifest(id, "测试包$id", "1.0.0", 1, 1)
        val plugin = object : Plugin {
            override val name = manifest.name
            override fun tools() = listOf(tool)
        }
        val r = PluginRegistry.register(manifest, plugin, 1)
        assertTrue(r.text, r.ok)
        PluginRegistry.setEnabled(id, false)
    }

    @Before fun setUp() = PluginRegistry.clearAll()
    @After fun tearDown() = PluginRegistry.clearAll()

    private fun root(): File = listOf(File("."), File("app"))
        .firstOrNull { File(it, "src/main").isDirectory }
        ?: error("module root not found")

    private fun read(rel: String): String =
        File(root(), rel).readText()

    // ---- 按需启用 ----

    @Test fun dormantToolEnablesOnDemand() {
        registerPack("test_dormant_a",
            FakeTool("测试指南针", "test_compass_x"))
        PluginRegistry.setOnDemandEligible(
            setOf("test_dormant_a"))
        assertFalse(PluginRegistry.isEnabled("test_dormant_a"))
        assertTrue(PluginRegistry.dormantTools()
            .any { it.nameEn == "test_compass_x" })
        assertTrue(PluginRegistry.activeTools()
            .none { it.nameEn == "test_compass_x" })
        val tool = PluginRegistry
            .enableOnDemand("test_compass_x")
        assertNotNull(tool)
        assertTrue(PluginRegistry.isEnabled("test_dormant_a"))
        assertTrue(PluginRegistry.activeTools()
            .any { it.nameEn == "test_compass_x" })
        // 已启用后不再算休眠
        assertTrue(PluginRegistry.dormantTools()
            .none { it.nameEn == "test_compass_x" })
    }

    @Test fun userDisabledPackNeverRevives() {
        registerPack("test_dormant_b",
            FakeTool("测试硬币", "test_coin_x"))
        PluginRegistry.setOnDemandEligible(
            setOf("test_dormant_b"))
        // 用户手动关：资格立刻撤销，点名也不复活
        PluginRegistry.setEnabled("test_dormant_b", false)
        assertFalse(PluginRegistry
            .isOnDemandEligible("test_dormant_b"))
        assertNull(PluginRegistry.enableOnDemand("test_coin_x"))
        assertFalse(PluginRegistry.isEnabled("test_dormant_b"))
    }

    @Test fun modelNamedDormantToolParses() {
        registerPack("test_dormant_c",
            FakeTool("测试传感器", "test_sensor_x"))
        PluginRegistry.setOnDemandEligible(
            setOf("test_dormant_c"))
        // 模型点名不在已启用清单的工具：临时启用真解析，
        // 不回「不认识的工具」
        val parsed = parseModelCall(emptyList(),
            "test_sensor_x", "{\"text\":\"看传感器\"}",
            "看传感器")
        assertEquals("test_sensor_x", parsed.tool?.nameEn)
        assertTrue(PluginRegistry.isEnabled("test_dormant_c"))
    }

    @Test fun modelNamedUnknownToolStillBlocked() {
        val parsed = parseModelCall(emptyList(),
            "no_such_tool_x", "{}", "随便说一句")
        assertNull(parsed.tool)
    }

    @Test fun dormantDirectHitEnablesNegationDoesNot() {
        registerPack("test_dormant_d",
            FakeTool("测试抛币", "test_flip_x", "测试抛硬币"))
        PluginRegistry.setOnDemandEligible(
            setOf("test_dormant_d"))
        // 否定句不为叫停开包
        assertNull(dormantDirectTool("不要测试抛硬币"))
        assertFalse(PluginRegistry.isEnabled("test_dormant_d"))
        // 点名意图直达命中：临时启用返回工具
        val hit = dormantDirectTool("测试抛硬币")
        assertEquals("test_flip_x", hit?.nameEn)
        assertTrue(PluginRegistry.isEnabled("test_dormant_d"))
    }

    // ---- 语音静默统一 ----

    @Test fun speechSilenceUnifiedAndNotTruncating() {
        // 停顿想词不截断：完整静默至少 1 秒
        assertTrue(SpeechSilence.COMPLETE_MS >= 1_000L)
        assertTrue(SpeechSilence.POSSIBLY_COMPLETE_MS >= 700L)
        assertTrue(SpeechSilence.POSSIBLY_COMPLETE_MS <
            SpeechSilence.COMPLETE_MS)
        val voice = read("src/main/java/com/xlm/aperiolite/" +
            "voice/Voice.kt")
        val dot = read("src/main/java/com/xlm/aperiolite/" +
            "ui/FloatingDot.kt")
        assertTrue(voice.contains("SpeechSilence.COMPLETE_MS"))
        assertTrue(dot.contains("SpeechSilence.COMPLETE_MS"))
        // 旧截断值不再出现
        assertFalse(dot.contains("650L)"))
    }

    // ---- 入口接线（源码锁） ----

    @Test fun assistPanelHasDirectToolsNoHardCaps() {
        val src = read("src/main/java/com/xlm/aperiolite/" +
            "ui/AssistPanel.kt")
        // 面板与底部窗/通话同口径直达（含按需启用）
        assertTrue(src.contains("dormantDirectTool(question)"))
        assertTrue(src.contains("ToolPipeline.runSingle"))
        // 不再单模型硬限字数/温度
        assertFalse(src.contains("maxTokens = 1400"))
        assertFalse(src.contains("temperature = 0.3"))
        // 面板语音不吞结束词
        assertFalse(src.contains("isSessionEndWord"))
    }

    @Test fun manualVoiceDoesNotSwallowEndWords() {
        val src = read("src/main/java/com/xlm/aperiolite/" +
            "ui/MainActivity.kt")
        // 手动语音整句「没了」照常发，不当结束信号吞
        assertFalse(src.contains(
            "!wakeSession &&\n" +
                "                    WakeFollowUpLogic" +
                ".isSessionEndWord(heard)"))
        // 通话/连续会话的结束判定保留
        assertTrue(src.contains(
            "WakeFollowUpLogic.isSessionEndWord(heard)"))
    }

    @Test fun internalProcessNotOnScreen() {
        val dot = read("src/main/java/com/xlm/aperiolite/" +
            "ui/FloatingDot.kt")
        assertFalse(dot.contains("短句闲聊，跳过选工具"))
        assertFalse(dot.contains("正在自动选工具"))
        assertFalse(dot.contains("准备逐个调用"))
        val main = read("src/main/java/com/xlm/aperiolite/" +
            "ui/MainActivity.kt")
        assertFalse(main.contains("准备逐个调用"))
        assertFalse(main.contains("正在自动选工具"))
        // 通话回复不再硬限两句约60字
        assertFalse(main.contains("约60字"))
    }

    @Test fun dormantWiringInEntries() {
        val dot = read("src/main/java/com/xlm/aperiolite/" +
            "ui/FloatingDot.kt")
        val main = read("src/main/java/com/xlm/aperiolite/" +
            "ui/MainActivity.kt")
        val builtin = read("src/main/java/com/xlm/" +
            "aperiolite/tools/BuiltinPlugins.kt")
        assertTrue(dot.contains("dormantDirectTool(clean)"))
        assertTrue(main.contains("dormantDirectTool(heard)"))
        assertTrue(main.contains("dormantDirectTool(text)"))
        assertTrue(builtin.contains("setOnDemandEligible"))
        // 插件例子不教固定句式
        assertFalse(builtin.contains("这样说："))
    }
}
