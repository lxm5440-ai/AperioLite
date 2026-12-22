package com.xlm.aperiolite

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.xlm.aperiolite.browser.BrowserTab
import com.xlm.aperiolite.browser.HistoryEntry
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.ui.BrowserHistoryList
import com.xlm.aperiolite.ui.BrowserTabStrip
import com.xlm.aperiolite.ui.CapabilityChips
import com.xlm.aperiolite.ui.CompactSwitch
import com.xlm.aperiolite.ui.ContextRing
import com.xlm.aperiolite.ui.DeviceSpaceIcon
import com.xlm.aperiolite.ui.DeviceStatusLine
import com.xlm.aperiolite.ui.MarkdownText
import com.xlm.aperiolite.ui.MessageVariantBar
import com.xlm.aperiolite.ui.NavBadge
import com.xlm.aperiolite.ui.PluginEditorPanel
import com.xlm.aperiolite.ui.StepProgressBlock
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi 截图测试：Compose 界面在电脑 JVM 里渲染截图，
 * 改界面先看图再装手机。普通单测时 capture 默认跳过，
 * recordRoborazziDebug 真渲染生成 PNG+UI 树，
 * compare/verify 在有金图后用。固定数据/尺寸/时间，不带随机与网络。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class ScreenshotTest {

    private fun capture(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        captureRoboImage(
            filePath = "build/outputs/roborazzi/$name.png",
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(
                    changeThreshold = 0.01f))) {
            MaterialTheme {
                Box(Modifier.background(Color(0xFFF4F9FF)).padding(16.dp)) {
                    content()
                }
            }
        }
    }

    @Test
    fun stepProgressAndMarkdown() {
        capture("step-progress-markdown") {
            Column(Modifier.width(360.dp)) {
                StepProgressBlock(
                    steps = listOf(
                        1000L to "收到你的话（打字）：删除下载目录apk",
                        2000L to "准备调用 2 个工具：文件管理、搜索",
                        3500L to "工具「文件管理」（file_ops）完成"),
                    live = false, clock = "19:30")
                Spacer(Modifier.height(16.dp))
                MarkdownText(
                    "# 结果\n已删除 **2 个** 文件。\n\n- `AP2.apk`\n- `old.apk`\n\n> 已回读核对")
            }
        }
    }

    @Test
    fun controlsAndBadges() {
        capture("controls-badges") {
            Column(Modifier.width(360.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceSpaceIcon(52.dp)
                    Spacer(Modifier.width(12.dp))
                    NavBadge("model")
                    Spacer(Modifier.width(8.dp))
                    NavBadge("permissions")
                    Spacer(Modifier.width(8.dp))
                    NavBadge("log")
                    Spacer(Modifier.width(16.dp))
                    ContextRing(0.72f, "上下文已用 72%", 28.dp)
                    Spacer(Modifier.width(12.dp))
                    CompactSwitch(checked = true, onCheckedChange = {})
                    CompactSwitch(checked = false, onCheckedChange = {})
                }
                DeviceStatusLine("电脑已连接 · 局域网直连", ok = true)
                DeviceStatusLine("节点未连接，点设备空间检查", ok = false)
                CapabilityChips(listOf(
                    "聊天" to ModelCapabilities.YES,
                    "工具" to ModelCapabilities.YES,
                    "看图" to ModelCapabilities.PARTIAL,
                    "思考" to ModelCapabilities.NO,
                    "流式" to ModelCapabilities.UNKNOWN), prefix = "能力")
                Text("悬浮云朵默认开启 · 语音可预览改字",
                    fontSize = 14.sp, color = Color(0xFF243447))
                Box(Modifier.size(width = 360.dp, height = 1.dp)
                    .background(Color(0xFFD6EBFF)))
            }
        }
    }

    @Test
    fun pluginSlimList() {
        // 包管理精简：默认只显常用，低频收起可展开
        capture("plugin-slim-list") {
            Column(Modifier.width(360.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("已装脚本与包", fontSize = 17.sp,
                    color = Color(0xFF243447))
                Text("常用 47 包已显示，低频 66 包默认关闭收起",
                    fontSize = 13.sp, color = Color(0xFF5A6B7D))
                for ((name, desc) in listOf(
                    "本地改图" to "去水印 / 裁剪 / 滤镜",
                    "口腔就诊登记" to "自加插件 · 直连录入",
                    "电脑远程控制" to "打字 / 文件 / 剪贴板")) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(name, fontSize = 15.sp,
                                color = Color(0xFF243447))
                            Text(desc, fontSize = 11.sp,
                                color = Color(0xFF5A6B7D))
                        }
                        CompactSwitch(checked = true,
                            onCheckedChange = {})
                    }
                }
                Text("展开低频包（66 包，默认关闭，点开可逐个启用）",
                    fontSize = 14.sp, color = Color(0xFF2F7FD6))
                Text("已启用脚本/包工具若干个，和核心工具一样直接执行。",
                    fontSize = 13.sp, color = Color(0xFF5A6B7D))
            }
        }
    }

    @Test
    fun pluginEditorImport() {
        // 导入长代码：顶部保存/启用开关固定，代码默认折叠，
        // 底部测试/取消/保存并启用同屏，不用滑完整份代码
        val longCode = buildString {
            append("// @name 口腔就诊登记\n")
            append("exports.run = async function(params, host) {\n")
            repeat(120) { append("  // 录入逻辑第 " + it + " 行\n") }
            append("};\n")
        }
        capture("plugin-editor-import") {
            Surface(shape = RoundedCornerShape(28.dp),
                color = Color.White,
                modifier = Modifier.width(360.dp).height(640.dp)) {
                PluginEditorPanel(
                    name = "口腔就诊登记",
                    source = "导入包 oral-register.toolpkg",
                    version = "1.4.1",
                    matchWords = "口腔就诊登记，填入口腔",
                    description = "说一句话录入就诊记录",
                    code = longCode,
                    codeExpanded = false,
                    enableOnSave = true,
                    busy = false,
                    testResult = "",
                    onNameChange = {},
                    onMatchWordsChange = {},
                    onDescriptionChange = {},
                    onCodeChange = {},
                    onCodeExpandedChange = {},
                    onEnableOnSaveChange = {},
                    onTest = {},
                    onSave = {},
                    onCancel = {},
                    modifier = Modifier.fillMaxWidth())
            }
        }
    }
    @Test
    fun messageVariantBar() {
        capture("message-variant-bar") {
            Column(Modifier.width(360.dp)) {
                Text("这是重新生成的第二版回复，旧版还在。",
                    fontSize = 15.sp)
                Spacer(Modifier.height(6.dp))
                MessageVariantBar(current = 1, total = 3,
                    accent = Color(0xFF2E7CF6),
                    muted = Color(0xFF6B7A90)) { }
            }
        }
    }

    @Test
    fun browserTabStripAndHistory() {
        // 多标签条：当前高亮/长标题截断/关闭钮/新建钮；
        // 历史列表：搜索框+条目+清除入口。固定时间戳，
        // 不带随机与网络（时区差异只影响显示的时分）。
        capture("browser-tabs-history") {
            Column(Modifier.width(360.dp)) {
                BrowserTabStrip(
                    tabs = listOf(
                        BrowserTab(1, "必应搜索",
                            "https://www.bing.com/"),
                        BrowserTab(2, "这是一个特别特别长的网页标题啊",
                            "https://news.example.com/"),
                        BrowserTab(3, "",
                            "https://docs.example.com/")),
                    currentId = 2,
                    onSelect = {}, onClose = {}, onNewTab = {})
                Spacer(Modifier.height(12.dp))
                BrowserHistoryList(
                    entries = listOf(
                        HistoryEntry("https://news.example.com/a",
                            "今日新闻", 1_767_225_600_000L),
                        HistoryEntry("https://www.bing.com/",
                            "必应搜索", 1_767_222_000_000L)),
                    onOpen = {}, onClear = {})
            }
        }
    }
}
