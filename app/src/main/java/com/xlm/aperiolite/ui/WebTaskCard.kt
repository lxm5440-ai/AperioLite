package com.xlm.aperiolite.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlm.aperiolite.core.BrowserAutomation
import com.xlm.aperiolite.core.Stop

/**
 * Pure, unit-testable rules for rendering in-chat web automation task cards.
 */
object WebTaskCardLogic {
    private val urlRegex = Regex("""https?://[^\s)\]"'<>]+""")

    fun isWebTaskMessage(text: String, trace: String): Boolean {
        val combined = "$text\n$trace".lowercase()
        return combined.contains("browser_") ||
            combined.contains("通用浏览器") ||
            combined.contains("网页任务") ||
            combined.contains("手动接管") ||
            combined.contains("交回 ap")
    }

    fun extractWebTaskUrl(text: String, trace: String): String =
        urlRegex.find(text)?.value
            ?: urlRegex.find(trace)?.value
            ?: ""

    fun statusText(manualTakeover: Boolean, cancelled: Boolean): String = when {
        cancelled -> "已取消网页任务"
        manualTakeover -> "手动接管中 · AP 已暂停操作"
        else -> "网页任务可用 · 可随时查看或接管"
    }

    fun takeoverButtonLabel(manualTakeover: Boolean): String =
        if (manualTakeover) "交回 AP" else "接管网页"
}

/**
 * Compact in-chat card for browser automation tasks:
 * - Click "查看网页" to open GeneralBrowserActivity with live session/cookies/tabs
 * - Click "接管网页" / "交回 AP" to toggle BrowserAutomation manual takeover gate
 * - Click "取消" to halt automation cleanly without pretending the task succeeded
 */
@Composable
fun WebTaskCard(
    text: String,
    trace: String,
    accent: Color,
    ink: Color,
    subInk: Color,
    onNotice: (String) -> Unit
) {
    val ctx = LocalContext.current
    var manualTakeover by remember { mutableStateOf(BrowserAutomation.isManualTakeover(ctx)) }
    var cancelled by remember { mutableStateOf(false) }
    val url = remember(text, trace) { WebTaskCardLogic.extractWebTaskUrl(text, trace) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFFF6F9FF))
            .border(1.dp, Color(0xFFD9E5F7), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            cancelled -> Color(0xFF94A3B8)
                            manualTakeover -> Color(0xFFE5852A)
                            else -> Color(0xFF16A34A)
                        }
                    )
            )
            Column(Modifier.weight(1f)) {
                Text(
                    "网页任务",
                    color = ink,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    WebTaskCardLogic.statusText(manualTakeover, cancelled),
                    color = subInk,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (url.isNotBlank()) {
            Text(
                text = url,
                color = accent,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(accent)
                    .clickable {
                        val opened = runCatching {
                            ctx.startActivity(Intent(ctx, GeneralBrowserActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            })
                        }.isSuccess
                        if (!opened) onNotice("打不开通用浏览器")
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text("查看网页", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color.White)
                    .border(1.dp, Color(0xFFD5E1F2), RoundedCornerShape(999.dp))
                    .clickable {
                        val next = !manualTakeover
                        if (BrowserAutomation.setManualTakeover(ctx, next)) {
                            manualTakeover = next
                            cancelled = false
                            onNotice(if (next) "已接管网页，AP 不会抢夺控制权" else "已交回 AP，可继续执行任务")
                        } else {
                            onNotice("切换接管状态失败，请重试")
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    WebTaskCardLogic.takeoverButtonLabel(manualTakeover),
                    color = ink,
                    fontSize = 12.sp
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color.White)
                    .border(1.dp, Color(0xFFF3D0CE), RoundedCornerShape(999.dp))
                    .clickable {
                        BrowserAutomation.setManualTakeover(ctx, true)
                        Stop.stop()
                        manualTakeover = true
                        cancelled = true
                        onNotice("已暂停并取消网页自动化控制")
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text("取消", color = Color(0xFFB42318), fontSize = 12.sp)
            }
        }
    }
}
