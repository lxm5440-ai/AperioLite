package com.xlm.aperiolite

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.xlm.aperiolite.core.CapabilityAvailabilityState
import com.xlm.aperiolite.core.CapabilityHub
import com.xlm.aperiolite.core.ModelShortlist
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.core.PluginRegistry
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 工具发现四层架构回归测试：
 * - 统一完整目录（启用 / 休眠 / CapabilityHub）
 * - 子句级否定语义（含多词长短语，如「不要蓝牙耳机配对」）
 * - widenOnce 预算硬边界（extraCount <= 0 返回空集）
 * - PluginRegistry 变更后自动使 CapabilityHub 插件镜像失效
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ToolDiscoveryUnifyTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private class FakeTool(
        override val name: String,
        override val nameEn: String,
        override val description: String = name,
        override val risk: Risk = Risk.CONFIRM
    ) : Tool {
        override val paramsSchema =
            "{\"type\":\"object\",\"properties\":{}}"
        override fun match(text: String): Boolean = false
        override fun describe(text: String): String = name
        override fun run(ctx: Context, text: String): ToolResult =
            ToolResult(true, "已办")
    }

    private val baseTools = listOf(
        FakeTool("开应用", "open_app", "打开应用"),
        FakeTool("蓝牙管理", "bluetooth_manage", "蓝牙扫描连接配对"),
        FakeTool("已配对蓝牙", "bluetooth_devices", "查看已配对蓝牙设备列表"),
        FakeTool("WiFi开关", "wifi_switch", "开启或关闭WiFi无线网"),
        FakeTool("压缩包", "archive_inspect", "查看压缩包内容"),
        FakeTool("剪贴板读", "clipboard_read", "读取剪贴板复制的内容"),
        FakeTool("找文件", "find_file", "查找文件"),
        FakeTool("删文件", "delete_files", "删除文件")
    )

    @Before
    fun setUp() {
        CapabilityHub.clearForTests()
        PluginRegistry.clearAll()
    }

    @After
    fun tearDown() {
        CapabilityHub.clearForTests()
        PluginRegistry.clearAll()
    }

    @Test
    fun bluetoothPairingDiscoveredInPickAndWiden() {
        val picked = ModelShortlist.pick("蓝牙耳机配对", baseTools)
        assertTrue(picked.tools.any { it.nameEn == "bluetooth_manage" })

        val base = ModelShortlist.pick("打开微信", baseTools, pickLimit = 2)
        val shown = base.tools.map { it.nameEn }.toSet()
        val extra = ModelShortlist.widenOnce("蓝牙耳机配对", baseTools, shown)
        assertTrue(extra.any { it.nameEn == "bluetooth_manage" })
        assertTrue(extra.none { it.nameEn in shown })
    }

    @Test
    fun clauseNegationBlocksBluetoothAndKeepsContrastTarget() {
        val negSimple = ModelShortlist.widenOnce(
            "不要蓝牙", baseTools, emptySet(), extraCount = 4
        )
        assertFalse(negSimple.any { it.nameEn == "bluetooth_manage" })

        val negLong = ModelShortlist.widenOnce(
            "不要蓝牙耳机配对", baseTools, emptySet(), extraCount = 4
        )
        assertFalse(negLong.any { it.nameEn == "bluetooth_manage" })

        val contrast = ModelShortlist.pick(
            "不要蓝牙，改为打开WiFi", baseTools, pickLimit = 4
        )
        assertTrue(contrast.tools.any { it.nameEn == "wifi_switch" })
        assertFalse(contrast.tools.any { it.nameEn == "bluetooth_manage" })

        val route = CapabilityHub.routeTools(baseTools, "不要蓝牙耳机配对")
        assertTrue(route.preferredNames.isEmpty())
    }

    @Test
    fun widenOnceRespectsZeroBudget() {
        val extra = ModelShortlist.widenOnce(
            "蓝牙耳机配对", baseTools, emptySet(), extraCount = 0
        )
        assertTrue(extra.isEmpty())
    }

    @Test
    fun dormantEligibleEntersCatalogButManualDisableDoesNot() {
        val dormantTool = FakeTool("低频诊断", "diag_probe", "设备低频诊断检测")
        val disabledTool = FakeTool("已关工具", "manual_off_tool", "用户手动关闭")
        val dormantManifest = PluginManifest(
            id = "pack_dormant_test",
            name = "低频诊断包",
            version = "1.0.0",
            apiVersion = 1,
            minHostVersionCode = 1
        )
        val disabledManifest = PluginManifest(
            id = "pack_disabled_test",
            name = "手动关闭包",
            version = "1.0.0",
            apiVersion = 1,
            minHostVersionCode = 1
        )
        PluginRegistry.register(
            dormantManifest,
            object : Plugin {
                override val name = dormantManifest.name
                override fun tools(): List<Tool> = listOf(dormantTool)
            },
            1
        )
        PluginRegistry.register(
            disabledManifest,
            object : Plugin {
                override val name = disabledManifest.name
                override fun tools(): List<Tool> = listOf(disabledTool)
            },
            1
        )
        PluginRegistry.setOnDemandEligible(
            setOf(dormantManifest.id, disabledManifest.id)
        )
        // 手动关闭后必须失去按需资格，不得再进入候选目录。
        PluginRegistry.setEnabled(disabledManifest.id, false)

        val extra = ModelShortlist.widenOnce(
            "帮我做低频诊断和手动关闭测试", baseTools, emptySet(), extraCount = 16
        )
        assertTrue(extra.any { it.nameEn == "diag_probe" })
        assertFalse(extra.any { it.nameEn == "manual_off_tool" })
    }

    @Test
    fun pluginUnregisterAutoInvalidatesCapabilityHub() {
        val tool = FakeTool("动态测试", "dyn_cap_test", "动态能力同步测试")
        val manifest = PluginManifest(
            id = "auto_sync_test",
            name = "自动同步测试",
            version = "1.0.0",
            apiVersion = 1,
            minHostVersionCode = 1
        )
        assertTrue(PluginRegistry.register(
            manifest,
            object : Plugin {
                override val name = manifest.name
                override fun tools(): List<Tool> = listOf(tool)
            },
            1
        ).ok)
        PluginRegistry.setEnabled(manifest.id, true)

        val activeProvider = CapabilityHub.inspect(context).firstOrNull {
            manifest.id in it.descriptor.tags
        }
        assertTrue(activeProvider?.availability?.state ==
            CapabilityAvailabilityState.READY)

        assertTrue(PluginRegistry.unregister(manifest.id).ok)
        val afterRemove = CapabilityHub.inspect(context).firstOrNull {
            manifest.id in it.descriptor.tags
        }
        assertTrue(afterRemove == null)
    }
}
