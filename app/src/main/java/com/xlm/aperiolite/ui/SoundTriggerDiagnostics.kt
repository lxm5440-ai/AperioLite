package com.xlm.aperiolite.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Read-only capability check for OEM hotword integration.
 *
 * A registered SoundTrigger system service is only evidence that the framework
 * service exists. It does not prove that a DSP module is loaded or that this
 * ordinary application has the privileged permissions required to use it.
 */
@Composable
internal fun SoundTriggerDiagnosticsCard() {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val report = remember(refresh) { inspectHotwordPath(context) }

    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
        colors = CardDefaults.cardColors()
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("系统级免按键唤醒检测", fontSize = 15.sp)
            Text(
                "只读取系统信息，不会启动录音或修改设置。",
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp)
            )
            Text(
                "SoundTrigger 服务：${if (report.soundTriggerService) "存在" else "未发现"}",
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
            Text(
                "语音交互服务：${if (report.voiceInteractionService) "存在" else "未发现"}",
                fontSize = 13.sp
            )
            Text(
                "硬件热词权限：${if (report.captureHotwordGranted) "已授予" else "未授予（系统级权限）"}",
                fontSize = 13.sp
            )
            Text(
                "SoundTrigger 管理权限：${if (report.manageSoundTriggerGranted) "已授予" else "未授予（系统级权限）"}",
                fontSize = 13.sp
            )
            Text(
                report.conclusion,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
            OutlinedButton(
                onClick = { refresh++ },
                modifier = Modifier.padding(top = 8.dp)
            ) {
                Text("重新检测")
            }
        }
    }
}

private data class HotwordPathReport(
    val soundTriggerService: Boolean,
    val voiceInteractionService: Boolean,
    val captureHotwordGranted: Boolean,
    val manageSoundTriggerGranted: Boolean,
    val conclusion: String
)

private fun inspectHotwordPath(context: Context): HotwordPathReport {
    val soundTrigger = runCatching {
        context.getSystemService("soundtrigger") != null
    }.getOrDefault(false)
    val voiceInteraction = runCatching {
        context.getSystemService("voiceinteraction") != null
    }.getOrDefault(false)
    fun granted(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    val capture = Build.VERSION.SDK_INT >= 29 &&
        granted("android.permission.CAPTURE_AUDIO_HOTWORD")
    val manage = Build.VERSION.SDK_INT >= 29 &&
        granted("android.permission.MANAGE_SOUND_TRIGGER")

    val conclusion = when {
        !soundTrigger ->
            "系统未向应用提供 SoundTrigger 管理服务。当前继续使用普通麦克风软件唤醒。"
        !capture || !manage ->
            "系统服务存在，但应用没有完整的系统级热词权限。不能据此启用 DSP 唤醒；继续保留现有软件唤醒。"
        else ->
            "服务与权限检查通过，但仍需验证硬件模块和识别会话是否可用，不能仅凭权限检查认定 DSP 唤醒成功。"
    }
    return HotwordPathReport(soundTrigger, voiceInteraction, capture, manage, conclusion)
}
