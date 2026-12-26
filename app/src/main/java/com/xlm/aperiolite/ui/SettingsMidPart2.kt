package com.xlm.aperiolite.ui

import com.xlm.aperiolite.core.AppLog

import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.content.ContentValues
import android.provider.MediaStore
import java.io.File
import androidx.activity.ComponentActivity
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.animation.core.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import kotlin.math.roundToInt
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import com.xlm.aperiolite.R
import com.xlm.aperiolite.tools.TerminalEngine
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.browser.customtabs.CustomTabsIntent
import com.xlm.aperiolite.core.*
import com.xlm.aperiolite.data.*
import com.xlm.aperiolite.tools.*
import com.xlm.aperiolite.backup.GithubBackup
import com.xlm.aperiolite.backup.LocalBackup
import com.xlm.aperiolite.local.*
import com.xlm.aperiolite.voice.CallBargeIn
import com.xlm.aperiolite.voice.CallKeepAliveService
import com.xlm.aperiolite.voice.EchoFilter
import com.xlm.aperiolite.voice.SpokenTape
import com.xlm.aperiolite.voice.HeardText
import com.xlm.aperiolite.voice.InAppRecognizer
import com.xlm.aperiolite.voice.CustomVoiceClient
import com.xlm.aperiolite.voice.CustomVoiceNotice
import com.xlm.aperiolite.voice.SentenceSpeaker
import com.xlm.aperiolite.voice.VoiceInput
import com.xlm.aperiolite.voice.WakeService
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

// 本文件由 SettingsMidScreen.kt 外抽权限分区（2026-12-24 门禁收尾拆巨型文件）：
// 原为 settingsMid 内的局部 lambda settingsPermissions，整段搬为同包 internal
// 扩展函数，调用点仍在原顺序（settingsTerminal 后、settingsAbout 前），
// remember/状态声明随段搬走、顺序不变；段内局部变量（permissionsBasic/
// Overlay/Channels）只在段内用，不引用段前局部变量，只用 scope/s 与成员。
// import 按原文件复制，未用到的仅警告；this@settingsMid 改 this@settingsPermissionsPart。
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun MainActivity.settingsPermissionsPart(scope: ColumnScope, s: MainActivity.AppState) {
    with(scope) {
    with(s) {
                        if (settingsSection == "permissions") {
                        // 权限就是权限：独立页，只管权限与办事通道，不混模型/通用
                        Column(verticalArrangement =
                            Arrangement.spacedBy(10.dp)) {
                        // 基础权限：麦克风、通知、提醒
                        val permissionsBasic: @Composable ColumnScope.() -> Unit = {
                        val micOk = checkSelfPermission(
                            android.Manifest.permission.RECORD_AUDIO) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                        Row(
                            Modifier.fillMaxWidth()
                                .settingsSurface()
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("麦克风", color = Ink, fontSize = 14.sp)
                                Text(if (micOk) "语音输入可用" else "语音输入需要开启",
                                    color = SubInk, fontSize = 11.sp)
                            }
                            CompactSwitch(
                                checked = micOk,
                                onCheckedChange = { on ->
                                    if (on) micGuidePermission.launch(
                                        android.Manifest.permission.RECORD_AUDIO
                                    ) else {
                                        notice = "需要关闭麦克风权限，请到系统应用权限中关闭"
                                        runCatching {
                                            startActivity(android.content.Intent(
                                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                Uri.parse("package:" + packageName)
                                            ))
                                        }.onFailure { notice = "打不开应用权限设置" }
                                    }
                                }
                            )
                        }
                        val notifOk = android.os.Build.VERSION.SDK_INT < 33 ||
                            checkSelfPermission(
                                android.Manifest.permission.POST_NOTIFICATIONS) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                        val alarmMgr = getSystemService(
                            android.content.Context.ALARM_SERVICE)
                            as android.app.AlarmManager
                        val exactOk = android.os.Build.VERSION.SDK_INT < 31 ||
                            alarmMgr.canScheduleExactAlarms()
                        Row(
                            Modifier.fillMaxWidth()
                                .settingsSurface()
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("提醒权限", color = Ink, fontSize = 14.sp)
                                Text(when {
                                    !notifOk -> "通知未开启"
                                    !exactOk -> "准时提醒未开启"
                                    else -> "已就绪"
                                }, color = SubInk, fontSize = 11.sp)
                            }
                            CompactSwitch(
                                checked = notifOk && exactOk,
                                onCheckedChange = { on ->
                                    if (on && !notifOk) {
                                        notifPermission.launch(
                                            android.Manifest.permission.POST_NOTIFICATIONS
                                        )
                                    } else if (on && !exactOk) {
                                        runCatching {
                                            startActivity(android.content.Intent(
                                                android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                                Uri.parse("package:" + packageName)
                                            ))
                                        }.onFailure { notice = "打不开提醒设置页" }
                                    } else if (!on) {
                                        notice = "请在系统应用权限中关闭通知或准时提醒"
                                        runCatching {
                                            startActivity(android.content.Intent(
                                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                Uri.parse("package:" + packageName)
                                            ))
                                        }.onFailure { notice = "打不开应用权限设置" }
                                    }
                                }
                            )
                        }
                        // 提醒弹窗开关：关了到点只发普通通知，
                        // 不全屏/不横幅弹窗，仍响铃震动；
                        // 已设的提醒到点现读开关，不用重设
                        Row(
                            Modifier.fillMaxWidth()
                                .settingsSurface()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("提醒弹窗", color = Ink,
                                    fontSize = 15.sp)
                                Text(if (reminderPopupOn)
                                    "到点全屏/横幅弹窗提醒"
                                    else "只发通知，不弹窗（仍响铃震动）",
                                    color = SubInk, fontSize = 12.sp)
                            }
                            CompactSwitch(
                                checked = reminderPopupOn,
                                onCheckedChange = { on ->
                                    reminderPopupOn = on
                                    store.reminderPopup = on
                                    notice = if (on)
                                        "提醒弹窗已开：到点会弹窗提醒"
                                    else "提醒弹窗已关：到点只发通知，" +
                                        "不弹窗"
                                })
                        }
                        // 唤醒词常驻检测已按产品取舍移除；普通点按语音、系统助手和通话不受影响。
                        // 后台保活：电池优化会限制悬浮窗/后台任务/提醒，
                        // 给豁免引导，状态实测、回前台重检
                        val batteryOk = remember(resumeTick) {
                            runCatching {
                                (getSystemService(
                                    android.content.Context.POWER_SERVICE)
                                    as android.os.PowerManager)
                                    .isIgnoringBatteryOptimizations(
                                        packageName)
                            }.getOrDefault(false)
                        }
                        Row(
                            Modifier.fillMaxWidth()
                                .settingsSurface()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("后台保活（电池豁免）", color = Ink,
                                    fontSize = 15.sp)
                                Text(if (batteryOk)
                                    "已豁免，悬浮窗、后台任务和提醒更稳定"
                                    else "未豁免：系统省电可能限制悬浮窗、" +
                                        "后台任务和提醒，建议开启",
                                    color = SubInk, fontSize = 12.sp)
                            }
                            if (batteryOk) Text("已开启", color = Accent,
                                fontSize = 14.sp)
                            else Text("去开启", color = Accent,
                                fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    val done = runCatching {
                                        startActivity(
                                            android.content.Intent(
                                                android.provider.Settings
                                                    .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                                Uri.parse("package:" +
                                                    packageName)))
                                        true
                                    }.getOrDefault(false)
                                    if (!done) runCatching {
                                        startActivity(
                                            android.content.Intent(
                                                android.provider.Settings
                                                    .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                    }.onFailure {
                                        notice = "打不开电池设置页，" +
                                            "去系统设置→应用→Aperio→电池里选不限制"
                                    }
                                }.padding(horizontal = 12.dp,
                                    vertical = 8.dp))
                        }
                        // ROM 家族引导：按本机系统给厂商私有页直达
                        // （自启动/后台省电/锁屏弹窗），跳不过去退
                        // 应用设置并明说手动路径；能力摘要全是实测
                        val caps = remember(resumeTick) {
                            CapabilityProbe.probe(this@settingsPermissionsPart)
                        }
                        Text(CapabilityProbe.summary(caps),
                            color = SubInk, fontSize = 12.sp,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        listOf(
                            GuideTarget.AUTO_START,
                            GuideTarget.VENDOR_BATTERY,
                            GuideTarget.LOCK_POPUP
                        ).forEach { target ->
                            Row(verticalAlignment =
                                Alignment.CenterVertically) {
                                Text(target.label, color = Ink,
                                    fontSize = 15.sp,
                                    modifier = Modifier.weight(1f))
                                Text("去设置", color = Accent,
                                    fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        notice = RomGuide.open(
                                            this@settingsPermissionsPart, target)
                                    }.padding(horizontal = 12.dp,
                                        vertical = 8.dp))
                            }
                        }
                        Text("再在最近任务里锁定 Aperio，保活才稳。",
                            color = SubInk, fontSize = 12.sp)
                        }
                        // 权限卡：悬浮窗/应用权限/Shizuku
                        val permissionsOverlay: @Composable ColumnScope.() -> Unit = {
                        Row(
                            Modifier.fillMaxWidth()
                                .settingsSurface()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("悬浮窗", color = Ink, fontSize = 15.sp,
                                modifier = Modifier.weight(1f))
                            if (OverlayReserve.canDraw(this@settingsPermissionsPart)) {
                                var dotOn by remember(resumeTick) {
                                    mutableStateOf(FloatingDotService.running ||
                                        PermissionGuard.floatingDesired(
                                            this@settingsPermissionsPart))
                                }
                                CompactSwitch(checked = dotOn, onCheckedChange = { on ->
                                    val intent = android.content.Intent(
                                        this@settingsPermissionsPart,
                                        FloatingDotService::class.java)
                                    PermissionGuard.setFloatingDesired(
                                        this@settingsPermissionsPart, on)
                                    if (on) {
                                        runCatching { startService(intent) }.onFailure { AppLog.swallowed("MainActivity", it) }
                                            .onSuccess { dotOn = true }
                                            .onFailure {
                                                notice = "光点启动失败"
                                            }
                                    } else {
                                        stopService(intent); dotOn = false
                                    }
                                })
                            } else Text("去开启", color = Accent, fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    runCatching {
                                        startActivity(
                                            OverlayReserve.guideIntent(this@settingsPermissionsPart))
                                    }.onFailure { notice = "打不开悬浮窗设置页" }
                                }.padding(horizontal = 12.dp, vertical = 8.dp))
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("圈选翻译", color = Ink, fontSize = 15.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                            Text("立即圈选", color = Accent, fontSize = 14.sp,
                                maxLines = 1, softWrap = false,
                                modifier = Modifier.clickable {
                                    notice =
                                        CircleTranslateService.start(
                                            this@settingsPermissionsPart).second
                                }.padding(horizontal = 8.dp, vertical = 8.dp))
                            Text("默认助手", color = Accent, fontSize = 14.sp,
                                maxLines = 1, softWrap = false,
                                modifier = Modifier.clickable {
                                    // 申请默认助手角色；通过后可用系统助手手势/侧键入口
                                    val done = runCatching {
                                        if (android.os.Build.VERSION.SDK_INT >= 29) {
                                            val rm = getSystemService(
                                                android.app.role.RoleManager::class.java)
                                            if (rm != null &&
                                                rm.isRoleHeld(
                                                    android.app.role.RoleManager
                                                        .ROLE_ASSISTANT)) {
                                                notice =
                                                    "已是默认助手。可在三星设置的高级功能→侧键→长按→数字助理中选择 Aperio，也可使用系统助手手势。"
                                                true
                                            } else if (rm != null &&
                                                rm.isRoleAvailable(
                                                    android.app.role.RoleManager
                                                        .ROLE_ASSISTANT)) {
                                                startActivity(
                                                    rm.createRequestRoleIntent(
                                                        android.app.role.RoleManager
                                                            .ROLE_ASSISTANT))
                                                true
                                            } else false
                                        } else false
                                    }.getOrDefault(false)
                                    if (!done) runCatching {
                                        startActivity(android.content.Intent(
                                            android.provider.Settings
                                                .ACTION_VOICE_INPUT_SETTINGS))
                                    }.onFailure {
                                        notice = "打不开助手设置页"
                                    }
                                }.padding(horizontal = 8.dp, vertical = 8.dp))
                        }
                        Text("三星设备可在侧键设置中选择 Aperio；也可使用系统助手手势。", color = SubInk, fontSize = 12.sp)
                        Text("圈选 OCR 在本机完成；翻译时只发送识别出的文字。",
                            color = SubInk, fontSize = 12.sp)
                        Text("应用权限总页", color = Accent, fontSize = 14.sp,
                            modifier = Modifier.clickable {
                                runCatching {
                                    startActivity(android.content.Intent(
                                        android.provider.Settings
                                            .ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:" + packageName)))
                                }.onFailure { notice = "打不开应用设置页" }
                            }.padding(vertical = 6.dp))
                        // 系统特殊权限：状态实测，点去开启跳系统设置页，回前台重检
                        val specialPerms = remember(resumeTick) {
                            val a11y = runCatching {
                                android.provider.Settings.Secure.getString(
                                    contentResolver,
                                    android.provider.Settings.Secure
                                        .ENABLED_ACCESSIBILITY_SERVICES)
                                    ?.contains(packageName) == true
                            }.getOrDefault(false)
                            val notifListen = runCatching {
                                android.provider.Settings.Secure.getString(
                                    contentResolver,
                                    "enabled_notification_listeners")
                                    ?.contains(packageName) == true
                            }.getOrDefault(false)
                            val usage = runCatching {
                                val ops = getSystemService(
                                    android.content.Context.APP_OPS_SERVICE)
                                    as android.app.AppOpsManager
                                val mode = if (android.os.Build.VERSION.SDK_INT >= 29)
                                    ops.unsafeCheckOpNoThrow(
                                        android.app.AppOpsManager
                                            .OPSTR_GET_USAGE_STATS,
                                        android.os.Process.myUid(), packageName)
                                else ops.checkOpNoThrow(
                                    android.app.AppOpsManager
                                        .OPSTR_GET_USAGE_STATS,
                                    android.os.Process.myUid(), packageName)
                                mode == android.app.AppOpsManager.MODE_ALLOWED
                            }.getOrDefault(false)
                            val install = android.os.Build.VERSION.SDK_INT < 26 ||
                                packageManager.canRequestPackageInstalls()
                            val files = android.os.Build.VERSION.SDK_INT < 30 ||
                                android.os.Environment.isExternalStorageManager()
                            listOf(a11y, notifListen, usage, install, files)
                        }
                        val permRow: @Composable (
                            String, Boolean, () -> Unit) -> Unit =
                            { title, ok, open ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color.White.copy(alpha = 0.72f))
                                .border(1.dp, Color(0xFFE3EAF0), RoundedCornerShape(14.dp))
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(title, color = Ink, fontSize = 14.sp)
                                        Text(if (ok) "已开启" else "未开启 · 点开系统设置",
                                            color = SubInk, fontSize = 11.sp)
                                    }
                                    CompactSwitch(
                                        checked = ok,
                                        onCheckedChange = { open() }
                                    )
                                }
                            }
                        fun openSettings(action: String, withPackage: Boolean) {
                            runCatching {
                                startActivity(android.content.Intent(action).apply {
                                    if (withPackage) data =
                                        Uri.parse("package:" + packageName)
                                })
                            }.onFailure { notice = "打不开系统设置页" }
                        }
                        permRow("无障碍",
                            specialPerms[0]) {
                            openSettings(android.provider.Settings
                                .ACTION_ACCESSIBILITY_SETTINGS, false)
                        }
                        Text("仅在你主动调用办事时读取页面内容；不用可在系统设置关闭。",
                            color = SubInk, fontSize = 12.sp)
                        permRow("通知读取",
                            specialPerms[1]) {
                            openSettings("android.settings" +
                                ".ACTION_NOTIFICATION_LISTENER_SETTINGS", false)
                        }
                        permRow("使用情况",
                            specialPerms[2]) {
                            openSettings(android.provider.Settings
                                .ACTION_USAGE_ACCESS_SETTINGS, false)
                        }
                        permRow("安装应用",
                            specialPerms[3]) {
                            openSettings(android.provider.Settings
                                .ACTION_MANAGE_UNKNOWN_APP_SOURCES, true)
                        }
                        permRow("文件访问",
                            specialPerms[4]) {
                            if (android.os.Build.VERSION.SDK_INT >= 30)
                                openSettings(android.provider.Settings
                                    .ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    true)
                            else openSettings(android.provider.Settings
                                .ACTION_APPLICATION_DETAILS_SETTINGS, true)
                        }
                        // Shizuku：装了直达应用开启，没装引导官方下载，
                        // 回 Aperio 前台按 resumeTick 自动重检装没装
                        val shizukuInstalled = remember(resumeTick) {
                            runCatching {
                                packageManager.getPackageInfo(
                                    ChannelPolicy.SHIZUKU_PACKAGE, 0); true
                            }.getOrDefault(false)
                        }
                        val shizukuStatus = remember(resumeTick, channelTick) {
                            com.xlm.aperiolite.core.ShizukuChannel
                                .status(this@settingsPermissionsPart)
                        }
                        listOf(
                            Triple("Shizuku", shizukuInstalled,
                                "https://shizuku.rikka.app/zh-hans/download/")
                        ).forEach { (label, installed, url) ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color.White.copy(alpha = 0.72f))
                                .border(1.dp, Color(0xFFE3EAF0), RoundedCornerShape(14.dp))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(label, color = Ink, fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                    Text(shizukuStatus.note,
                                        color = SubInk, fontSize = 12.sp,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                // 已授权不可点（灰字），不误跳下载页；
                                // 请求发出后就停，不再 fallthrough 打开
                                // 应用/下载页；请求发不出去（服务没跑）
                                // 才打开 Shizuku 应用手动启动
                                Text(when {
                                        !installed -> "去下载"
                                        shizukuStatus.ready -> "已授权"
                                        else -> "请求授权"
                                    },
                                    color = if (shizukuStatus.ready)
                                        SubInk else Accent,
                                    fontSize = 14.sp,
                                    maxLines = 1, softWrap = false,
                                    modifier = Modifier.clickable(
                                        enabled = !shizukuStatus.ready) {
                                        val pkg =
                                            ChannelPolicy.SHIZUKU_PACKAGE
                                        when {
                                            !installed -> {
                                                if (!openCustomTab(url)) {
                                                    browserUrl = url
                                                }
                                            }
                                            com.xlm.aperiolite.core
                                                .ShizukuChannel
                                                .requestPermission() -> {
                                                notice = "在 Shizuku 弹窗里点允许"
                                                channelTick++
                                            }
                                            else -> {
                                                val intent = packageManager
                                                    .getLaunchIntentForPackage(pkg)
                                                if (intent != null) {
                                                    runCatching {
                                                        startActivity(intent)
                                                    }.onFailure {
                                                        notice = "打不开 " +
                                                            label +
                                                            "，检查它是否被停用"
                                                    }
                                                } else {
                                                    notice = "打不开 " +
                                                        label +
                                                        "，检查它是否被停用"
                                                }
                                            }
                                        }
                                    }.padding(horizontal = 12.dp, vertical = 8.dp))
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        }
                        // 权限卡：办事通道
                        val permissionsChannels: @Composable ColumnScope.() -> Unit = {
                        val channelStatuses = remember(capabilities, channelTick) {
                            ChannelPolicy.probe(this@settingsPermissionsPart)
                        }
                        // 无障碍/Shizuku 上面已有专用行，这里只留根权限卡，不重复
                        channelStatuses.filter {
                            it.channel == Channel.ROOT
                        }.forEach { st ->
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                                    .background(Color.White.copy(alpha = 0.65f)).padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(st.channel.label, color = Ink, fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        when (st.state) {
                                            ChannelState.READY -> "可用"
                                            ChannelState.INSTALLED_NEED_ENABLE -> "待开启"
                                            ChannelState.NOT_INSTALLED -> "未装"
                                        },
                                        color = if (st.ready) Accent else Coral, fontSize = 13.sp
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(st.note, color = SubInk, fontSize = 13.sp)
                                if (st.channel == Channel.ROOT) {
                                    Spacer(Modifier.height(8.dp))
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = {
                                                if (rootBusy) return@OutlinedButton
                                                rootBusy = true
                                                notice = "正在请求根权限，在弹窗里点允许"
                                                AppExecutors.launch {
                                                    val ok = ChannelPolicy
                                                        .requestRootAccess(
                                                            this@settingsPermissionsPart)
                                                    if (ok) PermissionGuard
                                                        .checkAsync(
                                                            this@settingsPermissionsPart,
                                                            force = true)
                                                    runOnUiThread {
                                                        rootBusy = false
                                                        channelTick++
                                                        CapabilityScanner.invalidate()
                                                        capabilityTick++
                                                        notice = if (ok)
                                                            "根权限已授权，可用"
                                                        else "根权限没授权：在 KernelSU 超级用户里给 Aperio 打开，再点请求授权"
                                                    }
                                                }
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .heightIn(min = 44.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 10.dp, vertical = 6.dp)
                                        ) {
                                            Text(if (rootBusy) "请求中…"
                                                else if (st.ready) "重新检测根权限"
                                                else "请求授权", color = Accent, maxLines = 1)
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                runCatching {
                                                    startActivity(ChannelPolicy
                                                        .guideIntent(this@settingsPermissionsPart, st.channel))
                                                }.onFailure {
                                                    notice = "打不开 KernelSU 官方页，检查网络"
                                                }
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .heightIn(min = 44.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 10.dp, vertical = 6.dp)
                                        ) {
                                            val hasManager = remember(resumeTick) {
                                                listOf("me.weishu.kernelsu",
                                                    "com.rifsxd.ksunext",
                                                    "com.topjohnwu.magisk").any {
                                                    runCatching {
                                                        packageManager
                                                            .getPackageInfo(it, 0); true
                                                    }.getOrDefault(false)
                                                }
                                            }
                                            Text(if (hasManager) "打开 KernelSU"
                                                else "装 KernelSU",
                                                color = Accent, maxLines = 1)
                                        }
                                    }
                                } else if (!st.ready && st.channel != Channel.DIRECT) {
                                    Spacer(Modifier.height(8.dp))
                                    OutlinedButton(
                                        onClick = {
                                            runCatching {
                                                startActivity(
                                                    ChannelPolicy.guideIntent(this@settingsPermissionsPart, st.channel)
                                                )
                                            }.onFailure { AppLog.swallowed("MainActivity", it) }
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .heightIn(min = 44.dp),
                                        contentPadding = PaddingValues(
                                            horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Text(if (st.state ==
                                            ChannelState.NOT_INSTALLED)
                                            "去下载" else "去开启",
                                            color = Accent, maxLines = 1)
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        }
                        // 顶部权限说明横幅（对齐权限管理设计稿）
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(SettingsVisuals.accentSoftColor)
                                .border(1.dp, Color(0xFFDBEAFE), RoundedCornerShape(16.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                Modifier.size(34.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color.White),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("⬡", color = Accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                val coreMicOk = checkSelfPermission(
                                    android.Manifest.permission.RECORD_AUDIO
                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                val coreNotifOk = android.os.Build.VERSION.SDK_INT < 33 ||
                                    checkSelfPermission(
                                        android.Manifest.permission.POST_NOTIFICATIONS
                                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                val coreOverlayOk = android.os.Build.VERSION.SDK_INT < 23 ||
                                    android.provider.Settings.canDrawOverlays(this@settingsPermissionsPart)
                                val missingCore = buildList {
                                    if (!coreMicOk) add("麦克风")
                                    if (!coreNotifOk) add("通知")
                                    if (!coreOverlayOk) add("悬浮窗")
                                }
                                val readyCount = 3 - missingCore.size
                                Text(
                                    if (missingCore.isEmpty()) "核心权限已就绪 ($readyCount/3)"
                                    else "核心权限 $readyCount/3 · 缺少：${missingCore.joinToString("、")}",
                                    color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    if (missingCore.isEmpty()) "麦克风、通知与悬浮窗均已授权，点击下方各项可随时调整。"
                                    else "点击下方对应开关即可授权或跳转系统设置，返回后自动刷新。",
                                    color = SubInk, fontSize = 12.sp
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        SectionCard("基础权限", "") {
                            permissionGuardRow(s)
                            permissionsBasic()
                        }
                        SectionCard("悬浮与系统助手", "") {
                            permissionsOverlay()
                        }
                        SectionCard("系统助手与 Bixby", "") {
                            val activeVoiceService =
                                android.provider.Settings.Secure.getString(
                                    contentResolver,
                                    "voice_interaction_service")
                                    .orEmpty()
                            val aperioIsDefault = activeVoiceService.contains(
                                "com.xlm.aperiolite")
                            Text(
                                if (aperioIsDefault)
                                    "系统默认助手：Aperio 已启用"
                                else
                                    "系统默认助手：尚未选择 Aperio",
                                color = if (aperioIsDefault) Accent else Ink,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold)
                            Text("启用后可用系统助手手势呼出 Aperio 并开始语音；不会后台常驻监听唤醒词。", color = SubInk, fontSize = 12.sp)
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        startActivity(android.content.Intent(
                                            android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                                    }.onFailure {
                                        AppLog.swallowed("MainActivity", it)
                                        notice = "无法打开默认应用设置，请到系统设置手动选择"
                                    }
                                },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                                    .heightIn(min = 44.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 12.dp, vertical = 7.dp)
                            ) {
                                Text("打开默认应用设置", color = Accent)
                            }
                            Text("在「数字助理应用」中选择 Aperio；三键导航可能不提供助手手势。", color = SubInk, fontSize = 12.sp)
                            Text("侧键是否支持数字助理入口取决于系统版本；没有该选项时使用系统助手手势。", color = SubInk, fontSize = 12.sp)
                            Text("Bixby 不支持直接移交唤醒语音；可用快捷命令打开 Aperio，再由 Aperio 启动语音。", color = SubInk, fontSize = 12.sp)
                        }
                        SectionCard("执行通道", "") {
                            permissionsChannels()
                        }
                        }
                        }
    }
    }
}
