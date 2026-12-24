package com.xlm.aperiolite.ui

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.CrashLog
import java.io.File

// 从 MainActivity.kt 拆出（2026-12-23 本地攒批，TechPoint12Test
// 棘轮 19700 行）：只吃 Context/参数的助手与两张分组卡。
// appVersionText/exportAboutDoc/exportCrashLog/openGeneratedMedia
// 原读 Activity 的 packageManager/contentResolver/startActivity，
// 改 Context 参数传入，调用处传 this@MainActivity，表达式未动；
// DeviceCard/SectionCard 原用 Activity 的 getSharedPreferences
// 记展开状态，改 LocalContext.current（setContent 里即同一
// Activity），同名 "lite" 偏好文件、键与默认值未动。

/** 版本号读系统包信息，不硬编码（升版不用改界面字符串）。 */
@Suppress("DEPRECATION")
internal fun appVersionText(ctx: Context): String = runCatching {
    val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
    val code = if (android.os.Build.VERSION.SDK_INT >= 28)
        info.longVersionCode else info.versionCode.toLong()
    "v" + (info.versionName ?: "?") + "（" + code + "）"
}.getOrDefault("v?")

// 导出完整说明为文件到下载目录，返回给用户看的结果话
internal fun exportAboutDoc(ctx: Context): String {
    val name = "Aperio使用说明.md"
    return try {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/markdown")
                put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = ctx.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "说明文件没存上，稍后再试"
            ctx.contentResolver.openOutputStream(uri)?.use {
                it.write(ABOUT_DOC.toByteArray(Charsets.UTF_8))
            } ?: return "说明文件没存上，稍后再试"
        } else {
            val dir = ctx.getExternalFilesDir(null)
                ?: return "说明文件没存上，稍后再试"
            File(dir, name).writeText(ABOUT_DOC)
        }
        "已导出到下载目录：" + name
    } catch (apErr: Exception) { AppLog.swallowed("MainActivity", apErr);
        "说明文件没存上，检查存储权限"
    }
}

// 导出上次异常日志到下载目录（与说明导出同一通路），返回结果话
internal fun exportCrashLog(ctx: Context): String {
    val name = "Aperio-异常日志.txt"
    val text = runCatching { CrashLog.exportText(ctx) }
        .getOrDefault("")
    if (text.isBlank()) return "异常日志是空的，没什么可导出"
    return try {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = ctx.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "异常日志没存上，稍后再试"
            ctx.contentResolver.openOutputStream(uri)?.use {
                it.write(text.toByteArray(Charsets.UTF_8))
            } ?: return "异常日志没存上，稍后再试"
        } else {
            val dir = ctx.getExternalFilesDir(null)
                ?: return "异常日志没存上，稍后再试"
            File(dir, name).writeText(text)
        }
        "已导出到下载目录：" + name
    } catch (apErr: Exception) { AppLog.swallowed("MainActivity", apErr);
        "异常日志没存上，检查存储权限"
    }
}

/**
 * 设备空间卡（借 AP1 视觉感觉，不照抄）：浅蓝水彩渐变底 + 白边 +
 * 轻阴影 + 大圆角，标题行带渐变状态点和光轨小弧，保留光轨台面。
 */
@Composable
internal fun DeviceCard(
    title: String,
    tint: List<Color>,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        Modifier.fillMaxWidth()
            .shadow(2.dp, RoundedCornerShape(26.dp)) // 滚动卡阴影减弱，少一层GPU模糊
            .clip(RoundedCornerShape(26.dp))
            .background(remember(tint) { Brush.linearGradient(tint) })
            .border(1.5.dp, Color.White.copy(alpha = 0.95f),
                RoundedCornerShape(26.dp))
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val cardCtx = LocalContext.current
        val devicePrefs = remember {
            cardCtx.getSharedPreferences("lite", android.content.Context.MODE_PRIVATE) }
        var deviceExpanded by remember(title) {
            mutableStateOf(devicePrefs.getBoolean(
                "section_expanded_device_" + title, true)) }
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp))
                .clickable {
                    deviceExpanded = !deviceExpanded
                    devicePrefs.edit().putBoolean(
                        "section_expanded_device_" + title,
                        deviceExpanded).apply()
                }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(12.dp).clip(CircleShape)
                    .background(Brush.linearGradient(
                        listOf(AccentLight, Accent)))
                    .border(1.5.dp, Color.White, CircleShape)
            )
            Spacer(Modifier.width(9.dp))
            Text(title, color = Ink, fontSize = 16.sp,
                fontWeight = FontWeight.Bold, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            // 光轨小弧：和台面/图标同语言，只做点缀
            Canvas(Modifier.size(width = 44.dp, height = 14.dp)) {
                drawArc(
                    color = Accent.copy(alpha = 0.55f),
                    startAngle = 180f, sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(2f, size.height * 0.15f),
                    size = Size(size.width - 4f, size.height * 1.5f),
                    style = Stroke(width = 3f))
                drawCircle(Color(0xFFF49AC1), radius = 4f,
                    center = Offset(size.width - 5f, size.height * 0.9f))
            }
            Spacer(Modifier.width(8.dp))
            Text(if (deviceExpanded) "收起 ⌄" else "展开 ›",
                color = Accent, fontSize = 13.sp,
                fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
        }
        AnimatedVisibility(
            visible = deviceExpanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(Modifier.padding(start = 2.dp, end = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                content()
            }
        }
    }
}

/** 分组卡：可收缩/展开，常用默认展开、次要默认收起，状态记住。 */
@Composable
internal fun SectionCard(
    title: String, subtitle: String,
    colors: List<Color> = listOf(Color.White.copy(alpha = 0.92f), Color(0xFFEAF3FF)),
    content: @Composable ColumnScope.() -> Unit
) {
    val cardCtx = LocalContext.current
    val sectionPrefs = remember {
        cardCtx.getSharedPreferences("lite", android.content.Context.MODE_PRIVATE) }
    val defaultExpanded = title !in listOf(
        "本地模型", "添加代码插件", "旧插件已转代码",
        "终端方式", "运行设置",
        "任务学习", "任务日志")
    var expanded by remember(title) {
        mutableStateOf(sectionPrefs.getBoolean(
            "section_expanded_" + title, defaultExpanded)) }
    Column(
        Modifier.fillMaxWidth()
            .shadow(1.dp, RoundedCornerShape(20.dp))
            .clip(RoundedCornerShape(20.dp))
            .background(remember(colors) { Brush.linearGradient(colors) })
            .border(1.dp, Color(0xFFD6EBFF), RoundedCornerShape(20.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp))
                .clickable {
                    expanded = !expanded
                    sectionPrefs.edit().putBoolean(
                        "section_expanded_" + title, expanded).apply()
                }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f).padding(start = 2.dp)) {
                Text(title, color = Ink, fontSize = 15.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                if (expanded && subtitle.isNotEmpty()) {
                    Text(subtitle, color = SubInk, fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
            }
            Box(
                Modifier.clip(RoundedCornerShape(999.dp))
                    .background(Color.White.copy(alpha = 0.75f))
                    .border(1.dp, Color.White.copy(alpha = 0.95f),
                        RoundedCornerShape(999.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(if (expanded) "收起 ⌄" else "展开 ›",
                    color = Accent, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                content()
            }
        }
    }
}

/** 打开生成的图片/视频（相册 URI）；打不开明说，不静默没反应。 */
internal fun openGeneratedMedia(ctx: Context, uriText: String, video: Boolean) {
    runCatching {
        ctx.startActivity(android.content.Intent(
            android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(uriText),
                if (video) "video/*" else "image/*")
            addFlags(android.content.Intent
                .FLAG_GRANT_READ_URI_PERMISSION)
        })
    }.onFailure {
        android.widget.Toast.makeText(ctx,
            "打不开，可能已从相册删除", android.widget.Toast.LENGTH_SHORT)
            .show()
    }
}
