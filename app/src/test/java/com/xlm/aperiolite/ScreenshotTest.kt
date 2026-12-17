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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.ui.CapabilityChips
import com.xlm.aperiolite.ui.CompactSwitch
import com.xlm.aperiolite.ui.ContextRing
import com.xlm.aperiolite.ui.DeviceSpaceIcon
import com.xlm.aperiolite.ui.DeviceStatusLine
import com.xlm.aperiolite.ui.MarkdownText
import com.xlm.aperiolite.ui.NavBadge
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
}
