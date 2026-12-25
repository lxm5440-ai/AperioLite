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
import com.xlm.aperiolite.backup.MuseRelayBackup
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
                        SectionCard("权限与通道", "",
                            listOf(Color(0xFFF8FBFF), Color(0xFFEAF3FF))) {
                        // 权限卡：麦克风/通知/唤醒
                        val permissionsBasic: @Composable ColumnScope.() -> Unit = {
                        val micOk = checkSelfPermission(
                            android.Manifest.permission.RECORD_AUDIO) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("麦克风", color = Ink, fontSize = 15.sp,
                                modifier = Modifier.weight(1f))
                            if (micOk) Text("已开启", color = Accent, fontSize = 14.sp)
                            else Text("去开启", color = Accent, fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    micGuidePermission.launch(
                                        android.Manifest.permission.RECORD_AUDIO)
                                }.padding(horizontal = 12.dp, vertical = 8.dp))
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
                        // 提醒基础功能合并一处
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("提醒", color = Ink, fontSize = 15.sp)
                                Text(when {
                                    !notifOk -> "通知未开"
                                    !exactOk -> "准时提醒未开"
                                    else -> "已就绪"
                                }, color = SubInk, fontSize = 13.sp)
                            }
                            if (notifOk && exactOk)
                                Text("已开启", color = Accent, fontSize = 14.sp)
                            else Text("去开启", color = Accent, fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    if (!notifOk) notifPermission.launch(
                                        android.Manifest.permission.POST_NOTIFICATIONS)
                                    else runCatching {
                                        startActivity(android.content.Intent(
                                            android.provider.Settings
                                                .ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                            Uri.parse("package:" + packageName)))
                                    }.onFailure { notice = "打不开提醒设置页" }
                                }.padding(horizontal = 12.dp, vertical = 8.dp))
                        }
                        // 提醒弹窗开关：关了到点只发普通通知，
                        // 不全屏/不横幅弹窗，仍响铃震动；
                        // 已设的提醒到点现读开关，不用重设
                        Row(verticalAlignment =
                            Alignment.CenterVertically) {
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
                        var wakeOn by remember(resumeTick) { mutableStateOf(
                            com.xlm.aperiolite.voice.WakeService.running ||
                                PermissionGuard.wakeDesired(this@settingsPermissionsPart)) }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("唤醒「小欧小欧」", color = Ink, fontSize = 15.sp,
                                modifier = Modifier.weight(1f))
                            CompactSwitch(checked = wakeOn, onCheckedChange = { on ->
                                if (on && checkSelfPermission(
                                        android.Manifest.permission.RECORD_AUDIO) !=
                                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                    notice = "先开启麦克风，再开唤醒"
                                    micGuidePermission.launch(
                                        android.Manifest.permission.RECORD_AUDIO)
                                    return@CompactSwitch
                                }
                                wakeOn = on
                                PermissionGuard.setWakeDesired(
                                    this@settingsPermissionsPart, on)
                                val intent = android.content.Intent(
                                    this@settingsPermissionsPart,
                                    com.xlm.aperiolite.voice.WakeService::class.java)
                                if (on) {
                                    runCatching { startForegroundService(intent) }.onFailure { AppLog.swallowed("MainActivity", it) }
                                        .onFailure { wakeOn = false; notice = "唤醒服务启动失败" }
                                } else stopService(intent)
                            })
                        }
                        wakeSensitivityRow(s)
                        // 新旧唤醒切换：离线异常/想对比时一键
                        // 切回旧在线待命，约 2 秒内生效不用重启
                        var wakeOfflineOn by remember(resumeTick) {
                            mutableStateOf(store.wakeOfflineEnabled)
                        }
                        Row(verticalAlignment =
                            Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("离线唤醒（新）", color = Ink,
                                    fontSize = 15.sp)
                                Text(
                                    if (wakeOfflineOn)
                                        "本机模型待命，不联网不起识别器"
                                    else
                                        "已切旧在线待命，喊词走联网确认",
                                    color = SubInk, fontSize = 12.sp)
                            }
                            CompactSwitch(checked = wakeOfflineOn,
                                onCheckedChange = { on ->
                                    wakeOfflineOn = on
                                    store.wakeOfflineEnabled = on
                                })
                        }
                        var wakeAckOn by remember(resumeTick) {
                            mutableStateOf(store.wakeAckEnabled)
                        }
                        Row(verticalAlignment =
                            Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("唤醒应答", color = Ink,
                                    fontSize = 15.sp)
                                Text(
                                    if (wakeAckOn)
                                        "只喊唤醒词时先答「在的，请说」再听指令"
                                    else
                                        "喊醒后不说话，直接听指令",
                                    color = SubInk, fontSize = 12.sp)
                            }
                            CompactSwitch(checked = wakeAckOn,
                                onCheckedChange = { on ->
                                    wakeAckOn = on
                                    store.wakeAckEnabled = on
                                })
                        }
                        var wakeToneOn by remember(resumeTick) {
                            mutableStateOf(store.wakeHitToneEnabled)
                        }
                        Row(verticalAlignment =
                            Alignment.CenterVertically) {
                            Text("唤醒提示音", color = Ink,
                                fontSize = 15.sp,
                                modifier = Modifier.weight(1f))
                            CompactSwitch(checked = wakeToneOn,
                                onCheckedChange = { on ->
                                    wakeToneOn = on
                                    store.wakeHitToneEnabled = on
                                })
                        }
                        // 触发数据记录：调灵敏度看真数不靠体感
                        val wakeStats = remember(resumeTick) {
                            val last = store.wakeLastHitAt
                            val lastText = if (last > 0L) {
                                " · 上次 " +
                                    java.text.SimpleDateFormat(
                                        "MM-dd HH:mm",
                                        java.util.Locale.CHINA)
                                        .format(java.util.Date(last)) +
                                    "「" + store.wakeLastKeyword + "」"
                            } else ""
                            "离线已唤醒 " + store.wakeOfflineHits +
                                " 次 · 防重复压掉 " +
                                store.wakeOfflineSuppressed +
                                " 次 · 退回在线 " +
                                store.wakeOfflineFallbacks +
                                " 次" + lastText
                        }
                        Text(wakeStats, color = SubInk,
                            fontSize = 12.sp)
                        // 声纹软验证 + 两级听能力明示：软件
                        // 唤醒不是系统 DSP，状态说清不假装
                        var vpTick by remember {
                            mutableStateOf(0)
                        }
                        var vpBusy by remember {
                            mutableStateOf(false)
                        }
                        val vpProfile = remember(
                            resumeTick, vpTick) {
                            com.xlm.aperiolite.voice
                                .WakeVoiceprint.Profile.decode(
                                    store.wakeVoiceprintProfile)
                        }
                        val vpSamples = vpProfile?.samples ?: 0
                        Text(
                            "两级听：本机先筛人声、离线模型再判词" +
                                "（软件唤醒，非系统低功耗芯片）· " +
                                if (com.xlm.aperiolite.voice
                                        .OfflineWake.ready)
                                    "离线引擎已就绪"
                                else "离线引擎未就绪",
                            color = SubInk, fontSize = 12.sp)
                        Row(verticalAlignment =
                            Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("声纹唤醒", color = Ink,
                                    fontSize = 15.sp)
                                Text(
                                    when {
                                        vpSamples == 0 ->
                                            "未录入；录 3 遍" +
                                                "「小欧小欧」" +
                                                "只认你的声音"
                                        vpSamples < 3 ->
                                            "已录 " + vpSamples +
                                                " 遍，再录 " +
                                                (3 - vpSamples) +
                                                " 遍就能用"
                                        else ->
                                            "已录 " + vpSamples +
                                                " 遍 · 本人 " +
                                                store
                                                    .wakeVoiceprintOwnerHits +
                                                " 次 · 不确定 " +
                                                store
                                                    .wakeVoiceprintUncertainHits +
                                                " 次 · 拦下 " +
                                                store
                                                    .wakeVoiceprintStrangerBlocked +
                                                " 次" +
                                                if (store
                                                        .wakeVoiceprintLastScore >= 0)
                                                    " · 上次相似度 " +
                                                        store
                                                            .wakeVoiceprintLastScore +
                                                        "%"
                                                else ""
                                    },
                                    color = SubInk,
                                    fontSize = 12.sp)
                            }
                            Text(
                                if (vpBusy) "录音中喊「小欧小欧」"
                                else "录一遍",
                                color = Accent, fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    if (!vpBusy) {
                                        if (checkSelfPermission(
                                                android.Manifest
                                                    .permission
                                                    .RECORD_AUDIO) !=
                                            android.content.pm
                                                .PackageManager
                                                .PERMISSION_GRANTED) {
                                            notice =
                                                "先开启麦克风，再录声纹"
                                            micGuidePermission.launch(
                                                android.Manifest
                                                    .permission
                                                    .RECORD_AUDIO)
                                        } else {
                                            vpBusy = true
                                            notice =
                                                "录音中，喊「小欧小欧」"
                                            com.xlm.aperiolite.voice
                                                .VoiceprintEnroll
                                                .recordOnce(
                                                    this@settingsPermissionsPart
                                                ) { _, msg ->
                                                    vpBusy = false
                                                    vpTick++
                                                    notice = msg
                                                }
                                        }
                                    }
                                })
                            if (vpSamples > 0) {
                                Spacer(Modifier.width(12.dp))
                                Text("清除", color = SubInk,
                                    fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        store.clearWakeVoiceprint()
                                        vpTick++
                                        notice = "声纹已清除"
                                    })
                            }
                        }
                        if (vpSamples >= 3) {
                            var vpStrict by remember(
                                resumeTick, vpTick) {
                                mutableStateOf(
                                    store.wakeVoiceprintStrict)
                            }
                            Row(verticalAlignment =
                                Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("严格声纹", color = Ink,
                                        fontSize = 15.sp)
                                    Text(
                                        if (vpStrict)
                                            "明显不像本人的唤醒拦下，" +
                                                "不确定照样放行"
                                        else
                                            "只记录相似度，不拦唤醒" +
                                                "（推荐先这样观察）",
                                        color = SubInk,
                                        fontSize = 12.sp)
                                }
                                CompactSwitch(
                                    checked = vpStrict,
                                    onCheckedChange = { on ->
                                        vpStrict = on
                                        store.wakeVoiceprintStrict =
                                            on
                                    })
                            }
                        }
                        // 待命听声时系统会一直显示麦克风指示点，先说清
                        // 不是偷听；通知栏「暂停唤醒」不用进应用就能关
                        Text("唤醒待命本机听声，会显示麦克风指示点；喊醒后听指令要联网，通知栏可暂停",
                            color = SubInk, fontSize = 12.sp)
                        // Android 14 起全屏通知要手动授予：没开锁屏唤醒
                        // 可能弹不出来，给直达系统设置页的入口，回前台自动重检
                        val fullScreenOk = remember(resumeTick, wakeOn) {
                            android.os.Build.VERSION.SDK_INT < 34 ||
                                runCatching {
                                    getSystemService(
                                        android.app.NotificationManager::class.java)
                                        .canUseFullScreenIntent()
                                }.getOrDefault(false)
                        }
                        if (wakeOn && !fullScreenOk) {
                            Row(verticalAlignment =
                                Alignment.CenterVertically) {
                                Text("全屏通知未开，锁屏唤醒可能弹不出来",
                                    color = SubInk, fontSize = 13.sp,
                                    modifier = Modifier.weight(1f))
                                Text("去开启", color = Accent,
                                    fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        runCatching {
                                            startActivity(
                                                android.content.Intent(
                                                    android.provider.Settings
                                                        .ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                                    Uri.parse(
                                                        "package:" +
                                                            packageName)))
                                        }.onFailure {
                                            notice = "打不开全屏通知设置页"
                                        }
                                    }.padding(horizontal = 12.dp,
                                        vertical = 8.dp))
                            }
                        }
                        // 后台保活：电池优化会杀唤醒/悬浮/提醒，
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
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("后台保活（电池豁免）", color = Ink,
                                    fontSize = 15.sp)
                                Text(if (batteryOk)
                                    "已豁免，唤醒/悬浮/提醒不易被系统杀掉"
                                    else "未豁免：系统省电可能杀掉唤醒、" +
                                        "悬浮窗和提醒，建议开启",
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
                            color = SubInk, fontSize = 12.sp)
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
                        Row(verticalAlignment = Alignment.CenterVertically) {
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
                        Text("默认助手入口：设为默认后，可在三星设置→高级功能→侧键→长按→数字助理中选择 Aperio；系统支持时也可用底部助手手势。", color = SubInk, fontSize = 12.sp)
                        Text("隐私：圈选截图只在本机做文字识别（OCR），" +
                            "图片不上传；点翻译时只把识别出的文字" +
                            "发给已配的智谱免费模型。",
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
                                Row(verticalAlignment =
                                    Alignment.CenterVertically) {
                                    Text(title, color = Ink, fontSize = 15.sp,
                                        modifier = Modifier.weight(1f))
                                    if (ok) Text("已开启", color = Accent,
                                        fontSize = 14.sp)
                                    else Text("去开启", color = Accent,
                                        fontSize = 14.sp,
                                        modifier = Modifier.clickable { open() }
                                            .padding(horizontal = 12.dp,
                                                vertical = 8.dp))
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
                        Text("隐私：无障碍只在你让它办事时读当前页面" +
                            "文字/按钮并点击滑动，不在后台偷看；" +
                            "读到的页面文字可能随任务发给已配置模型" +
                            "判断下一步，不用可随时在系统设置关掉。",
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
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(label, color = Ink, fontSize = 15.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                    Text(shizukuStatus.note,
                                        color = SubInk, fontSize = 13.sp)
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
                        permissionGuardRow(s)
                        permissionsBasic()
                        permissionsOverlay()
                        permissionsChannels()
                        }
                        }
    }
    }
}
