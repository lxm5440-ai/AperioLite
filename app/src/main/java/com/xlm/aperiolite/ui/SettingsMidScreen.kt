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

// 本文件由 MainActivity.kt 外抽 settingsMid（同包 internal 扩展函数），逻辑与原成员函数一致，未改行为。
// AppState 及被引用的 MainActivity 私有成员已改 internal 以便同包访问；import 按原文件复制，未用到的仅警告。
// 原为成员扩展 ColumnScope.settingsMid，双接收者无法直接外抽：ColumnScope 改显式参数 scope 并 with(scope) 还原。

// 设置中段按分区拆小函数：每区独立方法，避免单个方法过大（Method too large）。
// 状态经 with(s) 读同一批 AppState 状态，调用顺序与原 if 顺序一致，功能不变。
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun MainActivity.settingsMid(scope: ColumnScope, s: MainActivity.AppState) {
    with(scope) { // 还原原 ColumnScope 隐式接收者（外抽后改显式参数 scope）
    with(s) {
        // 终端分区
        val settingsTerminal: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "terminal") {
                        // 手机终端配置：内置做满不依赖 Termux；已装 Termux 可选
                        val termuxInstalled = remember(resumeTick) {
                            runCatching {
                                packageManager.getPackageInfo("com.termux", 0); true
                            }.getOrDefault(false)
                        }

                        // 真终端窗口：黑底等宽、输入、输出滚动、历史、清屏
                        run {
                            val termScroll = rememberScrollState()
                            LaunchedEffect(terminalOutput) {
                                termScroll.animateScrollTo(termScroll.maxValue)
                            }
                            // 默认工作目录就是下载目录，不再单独设置
                            fun termBaseDir(): java.io.File =
                                android.os.Environment
                                    .getExternalStoragePublicDirectory(
                                        android.os.Environment.DIRECTORY_DOWNLOADS)
                                    .takeIf { it.isDirectory } ?: filesDir
                            fun termCwd(): java.io.File = terminalCwd.takeIf {
                                it.isNotEmpty() && java.io.File(it).isDirectory
                            }?.let { java.io.File(it) } ?: termBaseDir()
                            fun executeTerm(cmd: String) {
                                val cwd = termCwd()
                                if (terminalMode == "termux" &&
                                    !TerminalEngine.isDownload(cmd)) {
                                    terminalOutput += try {
                                        val intent = android.content.Intent(
                                            "com.termux.RUN_COMMAND").apply {
                                            setClassName("com.termux",
                                                "com.termux.app.RunCommandService")
                                            putExtra("com.termux.RUN_COMMAND_PATH",
                                                "/data/data/com.termux/files/usr/bin/sh")
                                            putExtra("com.termux.RUN_COMMAND_ARGUMENTS",
                                                arrayOf("-c", cmd))
                                            putExtra("com.termux.RUN_COMMAND_WORKDIR",
                                                cwd.absolutePath)
                                            putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                                        }
                                        startService(intent)
                                        "已发给 Termux 执行（输出在 Termux 里看）\n"
                                    } catch (apErr: Exception) { AppLog.swallowed("MainActivity", apErr);
                                        "Termux 没授权外部应用\n"
                                    }
                                    return
                                }
                                terminalBusy = true
                                val timeout = if (TerminalEngine.isDownload(cmd))
                                    maxOf(terminalTimeout, 600)
                                else terminalTimeout
                                AppExecutors.launch {
                                    val r = TerminalEngine.run(
                                        this@settingsMid, cmd, cwd, timeout
                                    ) { progress ->
                                        runOnUiThread {
                                            terminalOutput += progress + "\n"
                                        }
                                    }
                                    runOnUiThread {
                                        terminalBusy = false
                                        terminalOutput += r.text +
                                            if (r.text.endsWith("\n")) "" else "\n"
                                    }
                                }
                            }
                            fun runTerm() {
                                val cmd = terminalInput.trim()
                                if (cmd.isEmpty() || terminalBusy) return
                                terminalHistory = terminalHistory + cmd
                                terminalHistIdx = -1
                                terminalInput = ""
                                if (cmd == "clear") { terminalOutput = ""; return }
                                terminalOutput += "$ " + cmd + "\n"
                                if (cmd == "help") {
                                    terminalOutput += TerminalEngine.HELP
                                    return
                                }
                                val head = TerminalEngine.headOf(cmd)
                                if (head == "cd" &&
                                    TerminalEngine.segmentHeads(cmd).size == 1) {
                                    val arg = cmd.substringAfter(" ", "").trim()
                                    val cwd = termCwd()
                                    val target = when {
                                        arg.isEmpty() || arg == "~" -> termBaseDir()
                                        arg == ".." -> cwd.parentFile ?: cwd
                                        arg.startsWith("/") -> java.io.File(arg)
                                        arg.startsWith("~/") -> java.io.File(
                                            termBaseDir(), arg.drop(2))
                                        else -> java.io.File(cwd, arg)
                                    }
                                    if (target.isDirectory) {
                                        terminalCwd = target.absolutePath
                                        terminalOutput += target.absolutePath + "\n"
                                    } else terminalOutput += "目录不存在\n"
                                    return
                                }
                                val (danger, reason) =
                                    TerminalEngine.dangerOf(cmd)
                                when (danger) {
                                    TerminalEngine.Danger.BLOCKED ->
                                        terminalOutput += reason + "\n"
                                    // 危险命令也直接跑，不再弹窗确认
                                    else -> executeTerm(cmd)
                                }
                            }
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color(0xFF0B0F14))
                                    .border(1.dp, Color(0xFF2A3B4D),
                                        RoundedCornerShape(16.dp))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("终端", color = Color(0xFF7EE2A8),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f))
                                    Text(if (terminalBusy) "停止" else "清屏",
                                        color = if (terminalBusy)
                                            Color(0xFFFF9E9E)
                                        else Color(0xFF9FB3C8), fontSize = 13.sp,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .clickable {
                                                if (terminalBusy)
                                                    TerminalEngine.cancel()
                                                else terminalOutput = ""
                                            }
                                            .padding(horizontal = 8.dp, vertical = 4.dp))
                                }
                                Box(Modifier.fillMaxWidth().height(300.dp)
                                    .verticalScroll(termScroll)) {
                                    SelectionContainer {
                                        Text(terminalOutput,
                                            color = Color(0xFFE6EDF3),
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 13.sp, lineHeight = 18.sp)
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("$", color = Color(0xFF7EE2A8),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                    OutlinedTextField(
                                        value = terminalInput,
                                        onValueChange = { terminalInput = it },
                                        singleLine = true,
                                        enabled = !terminalBusy,
                                        placeholder = { Text("输入命令，如 ls / curl 网址 -O",
                                            color = Color(0xFF6B7C8D), fontSize = 13.sp) },
                                        textStyle = androidx.compose.ui.text.TextStyle(
                                            color = Color(0xFFE6EDF3), fontSize = 14.sp,
                                            fontFamily = FontFamily.Monospace),
                                        keyboardOptions = KeyboardOptions(
                                            imeAction = ImeAction.Send),
                                        keyboardActions = KeyboardActions(
                                            onSend = { runTerm() }),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = Color(0xFF2F81F7),
                                            unfocusedBorderColor = Color(0xFF2A3B4D),
                                            focusedContainerColor = Color(0xFF111820),
                                            unfocusedContainerColor = Color(0xFF111820),
                                            cursorColor = Color(0xFF7EE2A8)),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.weight(1f))
                                    Text("↑", color = Color(0xFF9FB3C8), fontSize = 18.sp,
                                        maxLines = 1, softWrap = false,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .clickable {
                                                if (terminalHistory.isNotEmpty()) {
                                                    terminalHistIdx = if (terminalHistIdx < 0)
                                                        terminalHistory.lastIndex
                                                    else maxOf(0, terminalHistIdx - 1)
                                                    terminalInput =
                                                        terminalHistory[terminalHistIdx]
                                                }
                                            }.padding(horizontal = 6.dp, vertical = 4.dp))
                                    Text("↓", color = Color(0xFF9FB3C8), fontSize = 18.sp,
                                        maxLines = 1, softWrap = false,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .clickable {
                                                if (terminalHistIdx >= 0) {
                                                    terminalHistIdx++
                                                    terminalInput = if (terminalHistIdx >
                                                        terminalHistory.lastIndex) {
                                                        terminalHistIdx = -1; ""
                                                    } else terminalHistory[terminalHistIdx]
                                                }
                                            }.padding(horizontal = 6.dp, vertical = 4.dp))
                                    Button(onClick = { runTerm() },
                                        enabled = !terminalBusy,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF1F6FEB)),
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(
                                            horizontal = 10.dp, vertical = 8.dp)) {
                                        Text("运行", fontSize = 14.sp,
                                            maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                        SectionCard("终端方式", "") {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                optionChip("内置终端", terminalMode == "builtin") {
                                    terminalMode = "builtin"
                                    store.terminalMode = "builtin"
                                }
                                if (termuxInstalled) {
                                    optionChip("Termux（可选）",
                                        terminalMode == "termux") {
                                        terminalMode = "termux"
                                        store.terminalMode = "termux"
                                        }
                                }
                            }
                            if (!termuxInstalled) {
                                // 官方推荐 F-Droid 下载页，可直接下 APK，不用装 F-Droid
                                OutlinedButton(onClick = {
                                    val url =
                                        "https://f-droid.org/en/packages/com.termux/"
                                    if (!openCustomTab(url)) browserUrl = url
                                }, shape = RoundedCornerShape(999.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 12.dp, vertical = 6.dp)) {
                                    Text("下载 Termux（官方）", color = Accent,
                                        maxLines = 1)
                                }
                            }
                            if (termuxInstalled && terminalMode == "termux") {
                                Text("走 Termux 需要它允许外部应用：" +
                                    "在 Termux 的 ~/.termux/termux.properties " +
                                    "加 allow-external-apps=true 后重启 Termux。",
                                    color = SubInk, fontSize = 13.sp)
                                Row(horizontalArrangement =
                                    Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        copyClip(
                                            "allow-external-apps=true",
                                            label = "termux")
                                        notice = "已复制配置行，去 Termux 粘贴"
                                    }, shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)) {
                                        Text("复制配置行", color = Accent,
                                            maxLines = 1, softWrap = false,
                                            overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(onClick = {
                                        val intent = packageManager
                                            .getLaunchIntentForPackage("com.termux")
                                        if (intent == null) {
                                            termuxStatus = "打不开 Termux，检查它是否被停用"
                                        } else runCatching {
                                            startActivity(intent)
                                        }.onFailure {
                                            termuxStatus = "打不开 Termux，检查它是否被停用"
                                        }
                                    }, shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)) {
                                        Text("打开 Termux", color = Accent,
                                            maxLines = 1, softWrap = false,
                                            overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                if (termuxStatus.isNotEmpty()) {
                                    Text(termuxStatus, color = SubInk,
                                        fontSize = 13.sp)
                                }
                            }
                        }
                        SectionCard("运行设置", "") {
                            Text("超时", color = Ink, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                listOf(5, 15, 30, 60).forEach { sec ->
                                    optionChip(sec.toString() + " 秒",
                                        terminalTimeout == sec) {
                                        terminalTimeout = sec
                                        store.terminalTimeoutSec = sec
                                    }
                                }
                            }
                        }
                        }
        }
        // 关于分区：简洁带图，完整说明收进文件式弹窗（见 settingsAboutCard）
        val settingsAbout: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "about") {
                        settingsAboutCard(s)
                        settingsVersionUpdate(s)
                        }
        }
        // 账号分区
        val settingsAccount: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "account") {
                        // 账号只留 GitHub；自定义接口在模型配置里，不重复
                        SectionCard("账号", "") {
                        GitHubDeviceOAuthCard(this@settingsMid, store) { login ->
                            acctId = login
                            acctSecret = ""
                            acctBusy = false
                            CapabilityScanner.invalidate(); capabilityTick++
                            notice = "GitHub 已连接（" + login + "），令牌已加密保存"
                        }
                        if (acctType == "github") {
                            Button(
                                onClick = {
                                    val url =
                                        "https://github.com/settings/personal-access-tokens/new"
                                    if (!openCustomTab(url)) browserUrl = url
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                Text("打开 GitHub 创建访问令牌",
                                    fontSize = 16.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    browserUrl =
                                        "https://github.com/settings/personal-access-tokens/new"
                                },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("在应用内打开", color = Accent) }
                        }
                        Text(
                            "推荐使用 Fine-grained personal access token（细粒度令牌）：只选择 Aperio 实际需要访问的仓库；备份仓库需授予 Contents 读写权限，并保留 Metadata 读取权限。创建后复制令牌回到下方，Aperio 会加密保存在本机。",
                            color = Color.Gray, fontSize = 12.sp,
                            lineHeight = 18.sp
                        )
                        OutlinedTextField(acctId, { acctId = it },
                            label = { Text("GitHub 用户名（不是邮箱）") },
                            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp))
                        SecretOutlinedTextField(acctSecret,
                            { acctSecret = it },
                            label = if (store.accountConfigured(acctType))
                                "令牌（已保存，点显示可看）"
                                else "令牌（粘贴回来）",
                            secretName = "GitHub 令牌",
                            onNotice = { notice = it },
                            storedValue = {
                                store.accountSecret(acctType) },
                            modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                if (cloudBusy) {
                                    notice = "备份处理中，办完再改账号"
                                    return@OutlinedButton
                                }
                                val id = acctId.trim()
                                val problem = when {
                                    id.isEmpty() -> "先填 GitHub 用户名"
                                    "@" in id ->
                                        "填 GitHub 用户名，不是邮箱"
                                    !id.matches(cachedRegexMainActivity10) ->
                                        "GitHub 用户名不对：只能是字母、数字和横线"
                                    acctSecret.isBlank() &&
                                        !store.accountConfigured(acctType) ->
                                        "先填密钥"
                                    else -> ""
                                }
                                if (problem.isNotEmpty()) {
                                    notice = problem; return@OutlinedButton
                                }
                                // 密钥留空（含只打空格）= 不改已保存的，绝不误删
                                val saved = store.saveAccount(acctType, id, acctServer,
                                    acctSecret.takeIf { it.isNotBlank() })
                                if (!saved) {
                                    notice = "账号格式不对，未保存"
                                    return@OutlinedButton
                                }
                                if (acctSecret.isNotBlank() &&
                                    store.accountSecret(acctType) != acctSecret.trim()
                                ) {
                                    notice = "密钥加密保存失败，未保存，稍后再试"
                                } else {
                                    acctId = id; acctSecret = ""
                                    CapabilityScanner.invalidate(); capabilityTick++
                                    notice = "已保存账号（密钥加密存）"
                                }
                            }, shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).heightIn(min = 46.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                Text("保存", color = Accent)
                            }
                            run {
                                OutlinedButton(onClick = {
                                    if (acctBusy) return@OutlinedButton
                                    val secret = acctSecret.trim().ifEmpty {
                                        store.accountSecret(acctType)
                                    }
                                    if (acctId.isBlank() || secret.isBlank()) {
                                        notice = "先填用户名和令牌，再验证"
                                        return@OutlinedButton
                                    }
                                    acctBusy = true; notice = "正在验证…"
                                    verifyAccount(acctType, acctId, secret) {
                                        acctBusy = false; notice = it
                                    }
                                }, enabled = !acctBusy,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).heightIn(min = 46.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                    Text(if (acctBusy) "验证中…" else "验证",
                                        color = Accent)
                                }
                            }
                            OutlinedButton(onClick = {
                                if (cloudBusy) notice = "备份处理中，办完再改账号"
                                else showClearAcctConfirm = true
                            }, shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).heightIn(min = 46.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                Text("清除", color = Coral)
                            }
                        }
                        }
                        }
        }
        // 备份分区（含 startBackup/startRestoreCheck 局部函数）
        val settingsBackup: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "backup") {
                        // 备份/恢复分别三选一：Muse 中转（默认，扫码配对一次）、
                        // GitHub（已填令牌兜底）、本地文件
                        fun startBackup() {
                            if (cloudBusy) return
                            backupPw = backupPw.trim()
                            if (backupPw.length < 10) {
                                cloudStatus = "备份密码至少 10 位，未备份"
                                return
                            }
                            if (backupTarget == "muse" &&
                                !MuseRelay.hasPairing(store)) {
                                cloudStatus =
                                    "还没连接 Muse：去设备空间粘贴配对码连接一次（同手机不用扫码）"
                                settingsSection = "device"
                                return
                            }
                            if (backupTarget == "github" &&
                                !store.accountConfigured("github")) {
                                cloudStatus = "GitHub 还没填令牌：" +
                                    "可选 Muse 中转或本地文件；" +
                                    "要用 GitHub 再去设置→账号填一次"
                                return
                            }
                            store.backupPassword = backupPw
                            if (store.backupPassword != backupPw) {
                                cloudStatus =
                                    "备份密码加密保存失败，未备份，稍后再试"
                                return
                            }
                            cloudBusy = true
                            cloudStatus = when (backupTarget) {
                                "muse" -> "正在经 Muse 中转备份…"
                                "github" -> "正在备份到 GitHub…"
                                else -> "正在打包加密备份…"
                            }
                            val route = backupTarget
                            AppExecutors.launch {
                                if (route == "local") {
                                    val (envelope, sealError) =
                                        LocalBackup.seal(
                                            store.exportBackup(), backupPw)
                                    runOnUiThread {
                                        if (envelope == null) {
                                            cloudBusy = false
                                            cloudStatus = sealError
                                            store.cloudLastStatus =
                                                cloudStatus
                                        } else {
                                            pendingLocalEnvelope = envelope
                                            cloudStatus =
                                                "选个位置保存备份文件"
                                            runCatching {
                                                localBackupLauncher.launch(
                                                    LocalBackup.FILE_NAME)
                                            }.onFailure {
                                                cloudBusy = false
                                                pendingLocalEnvelope = ""
                                                cloudStatus =
                                                    "打不开文件选择器，未备份"
                                                store.cloudLastStatus =
                                                    cloudStatus
                                            }
                                        }
                                    }
                                } else {
                                    val r = if (route == "muse") {
                                        MuseRelayBackup(store).backupNow(
                                            store.exportBackup(), backupPw)
                                    } else {
                                        GithubBackup(
                                            { store.accountId("github") },
                                            { store.accountSecret("github") },
                                            { store.museRelayRepo }
                                        ).backupNow(
                                            store.exportBackup(), backupPw)
                                    }
                                    runOnUiThread {
                                        cloudBusy = false
                                        if (r.ok) store.cloudLastAt =
                                            System.currentTimeMillis()
                                        store.cloudLastStatus = r.text
                                        cloudStatus = r.text
                                        nodeInboxTick++
                                    }
                                }
                            }
                        }
                        fun startRestoreCheck() {
                            if (cloudBusy) return
                            backupPw = backupPw.trim()
                            when {
                                store.isRestoring() -> cloudStatus =
                                    "正在恢复备份，等恢复完成后再恢复"
                                busy -> cloudStatus =
                                    "正忙着，等当前任务办完再恢复"
                                backupPw.length < 10 -> cloudStatus =
                                    "备份密码至少 10 位，未恢复"
                                restoreSource == "muse" &&
                                    !MuseRelay.hasPairing(store) -> {
                                    cloudStatus =
                                        "还没连接 Muse：去设备空间粘贴配对码连接一次（同手机不用扫码）"
                                    settingsSection = "device"
                                }
                                restoreSource == "github" &&
                                    !store.accountConfigured("github") ->
                                    cloudStatus = "GitHub 还没填令牌：" +
                                        "可选 Muse 中转或本地文件；" +
                                        "要用 GitHub 再去设置→账号填一次"
                                else -> showRestoreConfirm = true
                            }
                        }
                        SectionCard("备份与恢复", "") {
                        val museTick = nodeInboxTick
                        // 备份卡：连接状态与备份/恢复路线选择
                        val backupRoute: @Composable ColumnScope.() -> Unit = {
                        if (MuseRelay.isPaired(store)) {
                            Text("Muse 已连接：备份/恢复一键完成，" +
                                "加密包经中转队列交给 Muse 保存/回传",
                                color = SubInk, fontSize = 13.sp)
                        } else if (MuseRelay.hasPairing(store)) {
                            Text("已配对 Muse，还没同步成功：" +
                                "点立即同步，通了就能一键备份/恢复",
                                color = SubInk, fontSize = 13.sp)
                            OutlinedButton(onClick = {
                                if (!cloudBusy) {
                                    cloudBusy = true
                                    cloudStatus = "正在同步 Muse 中转…"
                                    AppExecutors.launch {
                                        val (ok, msg) =
                                            MuseRelay.sync(store)
                                        runOnUiThread {
                                            cloudBusy = false
                                            nodeInboxTick++
                                            cloudStatus = if (ok) {
                                                "Muse 已连接，可一键备份/恢复"
                                            } else msg
                                        }
                                    }
                                }
                            }, enabled = !cloudBusy,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                                    .heightIn(min = 44.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                Text("立即同步", color = Accent)
                            }
                        } else {
                            Text("还没连接 Muse：去设备空间粘贴配对码连接一次" +
                                "（同手机不用扫码），之后备份/恢复一键完成。" +
                                "也可以选 GitHub（已填令牌）或本地文件",
                                color = SubInk, fontSize = 13.sp)
                            Button(onClick = {
                                settingsSection = "device"
                            }, colors = ButtonDefaults.buttonColors(
                                containerColor = Accent),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                                    .heightIn(min = 48.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                Text("去粘贴配对码连接 Muse", fontSize = 16.sp)
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("备份到", color = Ink, fontSize = 14.sp, maxLines = 1, softWrap = false,
                                modifier = Modifier.widthIn(min = 52.dp))
                            listOf("muse" to "Muse 中转",
                                "github" to "GitHub",
                                "local" to "本地文件")
                                .forEach { (route, label) ->
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(
                                                if (backupTarget == route)
                                                    Accent
                                                else Color.White
                                                    .copy(alpha = 0.8f))
                                            .clickable {
                                                backupTarget = route
                                                store.backupTarget = route
                                            }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(label, fontSize = 13.sp,
                                            color = if (backupTarget == route)
                                                Color.White else Ink)
                                    }
                                }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("恢复自", color = Ink, fontSize = 14.sp, maxLines = 1, softWrap = false,
                                modifier = Modifier.widthIn(min = 52.dp))
                            listOf("muse" to "Muse 中转",
                                "github" to "GitHub",
                                "local" to "本地文件")
                                .forEach { (route, label) ->
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(
                                                if (restoreSource == route)
                                                    Accent
                                                else Color.White
                                                    .copy(alpha = 0.8f))
                                            .clickable {
                                                restoreSource = route
                                                store.restoreSource = route
                                            }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(label, fontSize = 13.sp,
                                            color = if (restoreSource == route)
                                                Color.White else Ink)
                                    }
                                }
                        }
                        }
                        // 备份卡：密码与执行按钮
                        val backupExecute: @Composable ColumnScope.() -> Unit = {
                        Text(when (backupTarget) {
                            "muse" -> "备份：加密包经 Muse 中转队列保存，覆盖旧备份"
                            "github" -> "备份：加密包存 GitHub 私有仓库" +
                                "（中转仓库私有就复用，没有自动创建 ap2-backup）"
                            else -> "备份：加密包存到你选的本地文件，自己保管"
                        } + "；" + when (restoreSource) {
                            "muse" -> "恢复：请 Muse 把备份包回传回来"
                            "github" -> "恢复：从 GitHub 私有仓库下载"
                            else -> "恢复：选之前保存的备份文件"
                        }, color = SubInk, fontSize = 12.sp)
                        SecretOutlinedTextField(backupPw,
                            { backupPw = it },
                            label = "备份密码（至少 10 位，记住它）",
                            secretName = "备份密码",
                            onNotice = { notice = it },
                            modifier = Modifier.fillMaxWidth())
                        Row(verticalAlignment =
                            Alignment.CenterVertically) {
                            Text("点框内「复制」复制后尽快粘贴到密码管理器，" +
                                "不要留在剪贴板里",
                                color = SubInk, fontSize = 12.sp,
                                modifier = Modifier.weight(1f))
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("自动备份", color = Ink, fontSize = 14.sp, maxLines = 1, softWrap = false,
                                modifier = Modifier.widthIn(min = 64.dp))
                            listOf(0 to "关", 1 to "每天", 7 to "每周", 30 to "每月")
                                .forEach { (days, label) ->
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (cloudAutoDays == days) Accent
                                                else Color.White.copy(alpha = 0.8f))
                                            .clickable {
                                                cloudAutoDays = days
                                                store.cloudAutoDays = days
                                            }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(label, fontSize = 13.sp,
                                            color = if (cloudAutoDays == days)
                                                Color.White else Ink)
                                    }
                                }
                        }
                        if (backupTarget == "local") {
                            Text("本地文件要手动选位置，不能自动备份；" +
                                "自动备份只对 Muse 中转/GitHub 生效",
                                color = SubInk, fontSize = 12.sp)
                        }
                        if (cloudStatus.isNotEmpty())
                            Text(cloudStatus, color = SubInk, fontSize = 13.sp)
                        if (backupTarget == "github" ||
                            restoreSource == "github") {
                            OutlinedButton(onClick = {
                                if (cloudBusy) return@OutlinedButton
                                if (!store.accountConfigured("github")) {
                                    cloudStatus = "GitHub 还没填令牌：" +
                                        "可选 Muse 中转或本地文件；" +
                                        "要用 GitHub 再去设置→账号填一次"
                                    return@OutlinedButton
                                }
                                cloudBusy = true
                                cloudStatus = "正在验证 GitHub 账号…"
                                AppExecutors.launch {
                                    val r = GithubBackup(
                                        { store.accountId("github") },
                                        { store.accountSecret("github") },
                                        { store.museRelayRepo }
                                    ).testLogin()
                                    runOnUiThread {
                                        cloudBusy = false
                                        cloudStatus = r.text
                                    }
                                }
                            }, enabled = !cloudBusy,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                                    .heightIn(min = 44.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                Text("验证备份仓库", color = Accent)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { startBackup() },
                                enabled = !cloudBusy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = 48.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                Text(if (cloudBusy) "处理中…"
                                    else if (backupTarget == "muse")
                                        "一键备份" else "备份")
                            }
                            OutlinedButton(
                                onClick = { startRestoreCheck() },
                                enabled = !cloudBusy,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = 48.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                Text(if (restoreSource == "muse")
                                    "一键恢复" else "恢复", color = Accent)
                            }
                        }
                        }
                        backupRoute()
                        backupExecute()
                        }
                        }
        }
        // 脚本与包分区
        val settingsScripts: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "scripts") {
                            // 订阅 capabilityTick：注册完/开关变化后本页跟着刷新，
                            // 不停在注册前的空清单（曾整页显示还没有脚本或包）
                            capabilityTick
                            // 进页时注册表还是空的就当场补注册一次再刷新
                            LaunchedEffect(Unit) {
                                if (PluginRegistry.manifests().isEmpty()) {
                                    runCatching {
                                        BuiltinPlugins.registerAll(
                                            this@settingsMid, 145)
                                    }.onFailure {
                                        notice = "插件注册失败：" +
                                            (it.message ?: "未知错误")
                                    }
                                    capabilityTick++
                                }
                            }
                            // 脚本与包只在这里管：内置包 + 用户真代码插件
                            val migrationNotice = store.scriptMigrationNotice
                            if (migrationNotice.isNotEmpty()) {
                                SectionCard("旧插件已转代码",
                                    migrationNotice,
                                    listOf(Color.White.copy(alpha = 0.92f),
                                        Color(0xFFFFF0C9))) {
                                    Text("知道了", color = Accent, fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            store.scriptMigrationNotice = ""
                                            capabilityTick++
                                        }.padding(vertical = 6.dp))
                                }
                            }
                            SectionCard("已装脚本与包",
                                "",
                                ) {
                                val manifests = PluginRegistry.manifests()
                                val codeById = BuiltinPlugins.codePlugins(store)
                                    .associateBy { it.id }
                                if (manifests.isEmpty()) {
                                    Text("还没有脚本或包。", color = SubInk, fontSize = 14.sp)
                                }
                                // 精简展示：常用包+自加插件+已手动开的
                                // 低频包直接显示；其余低频包收起隐藏，
                                // 点开才列，不占整页（2026-12-22 用户）
                                val hiddenPacks = manifests.filter { m ->
                                    m.id !in codeById &&
                                        com.xlm.aperiolite.tools
                                            .isDefaultOffBuiltin(m.id) &&
                                        !PluginRegistry.isEnabled(m.id)
                                }
                                val shownPacks = manifests.filter {
                                    it !in hiddenPacks } +
                                    if (showHiddenPacks) hiddenPacks
                                    else emptyList()
                                Text("常用 " + (manifests.size -
                                    hiddenPacks.size) + " 包已显示" +
                                    if (hiddenPacks.isNotEmpty())
                                        "，低频 " + hiddenPacks.size +
                                            " 包默认关闭收起" else "",
                                    color = SubInk, fontSize = 13.sp)
                                shownPacks.forEach { m ->
                                    val cp = codeById[m.id]
                                    Column(
                                        Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(18.dp))
                                            .background(Color.White.copy(alpha = 0.75f))
                                            .border(1.dp, Color.White.copy(alpha = 0.9f),
                                                RoundedCornerShape(18.dp))
                                            .padding(horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Text(m.name, color = Ink, fontSize = 15.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f, fill = false))
                                                    Spacer(Modifier.width(8.dp))
                                                    Box(
                                                        Modifier.clip(RoundedCornerShape(999.dp))
                                                            .background(if (m.essential)
                                                                Color(0xFFCDEEDD)
                                                                else Color(0xFFD6EBFF))
                                                            .padding(horizontal = 8.dp, vertical = 2.dp)
                                                    ) {
                                                        Text(if (m.essential) "必要" else "可选",
                                                            color = Ink, fontSize = 11.sp,
                                                            maxLines = 1, softWrap = false)
                                                    }
                                                }
                                                Text(
                                                    (if (m.description.isNotEmpty())
                                                        m.description + " · " else "") +
                                                        "版本 " + m.version + " · 来源 " + m.source,
                                                    color = SubInk, fontSize = 11.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis)
                                            }
                                            if (!m.essential) {
                                                Text("删除", color = Coral, fontSize = 14.sp,
                                                    maxLines = 1, softWrap = false,
                                                    modifier = Modifier
                                                        .clickable { pluginToDelete = m }
                                                        .padding(horizontal = 6.dp, vertical = 8.dp))
                                            }
                                            CompactSwitch(
                                                checked = PluginRegistry.isEnabled(m.id),
                                                onCheckedChange = { on ->
                                                    PluginRegistry.setEnabled(m.id, on)
                                                    store.setPluginDisabled(m.id, !on)
                                                    // 手动开过的低频包记住，
                                                    // 重启不被默认关闭冲掉
                                                    store.setPluginForceEnabled(m.id, on)
                                                    CapabilityScanner.invalidate()
                                                    capabilityTick++
                                                })
                                        }
                                        if (cp != null) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Text("编辑代码", color = Accent,
                                                    fontSize = 13.sp,
                                                    maxLines = 1, softWrap = false,
                                                    overflow = TextOverflow.Ellipsis,
                                                    textAlign = TextAlign.Center,
                                                    modifier = Modifier.weight(1f).clickable {
                                                        openScriptEditor(cp)
                                                    }.padding(vertical = 6.dp))
                                                Text("测试运行", color = Accent,
                                                    fontSize = 13.sp,
                                                    maxLines = 1, softWrap = false,
                                                    overflow = TextOverflow.Ellipsis,
                                                    textAlign = TextAlign.Center,
                                                    modifier = Modifier.weight(1f).clickable {
                                                        // 直接真测：打开编辑器
                                                        // 显示结果并立刻跑，
                                                        // 不再只提示去里面点
                                                        openScriptEditor(cp)
                                                        testScriptDraft()
                                                    }.padding(vertical = 6.dp))
                                                Text("导出复制", color = Accent,
                                                    fontSize = 13.sp,
                                                    maxLines = 1, softWrap = false,
                                                    overflow = TextOverflow.Ellipsis,
                                                    textAlign = TextAlign.Center,
                                                    modifier = Modifier.weight(1f).clickable {
                                                        val sensitive = copyClip(
                                                            CodePluginStore
                                                                .exportJson(cp),
                                                            label = cp.name)
                                                        notice = "已复制「" + cp.name +
                                                            "」插件包 JSON，可粘贴分享/备份" +
                                                            if (sensitive)
                                                                "（含敏感内容，已标记敏感）"
                                                            else ""
                                                    }.padding(vertical = 6.dp))
                                            }
                                            Text(CodePluginStore.riskReport(cp).summary,
                                                color = SubInk, fontSize = 11.sp)
                                        }
                                    }
                                }
                                if (hiddenPacks.isNotEmpty()) {
                                    Text(if (showHiddenPacks)
                                            "收起低频包"
                                        else "展开低频包（" +
                                            hiddenPacks.size +
                                            " 包，默认关闭，点开可逐个启用）",
                                        color = Accent, fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            showHiddenPacks =
                                                !showHiddenPacks
                                        }.padding(vertical = 8.dp))
                                }
                                Text("已启用脚本/包工具 " + PluginRegistry.activeTools().size +
                                    " 个，和核心工具一样直接执行。",
                                    color = SubInk, fontSize = 13.sp)
                            }
                            SectionCard("添加代码插件",
                                "导入插件文件就能用；" +
                                    "导入后代码默认折叠，点顶部保存并启用",
                                listOf(Color.White.copy(alpha = 0.92f), Color(0xFFCDEEDD))) {
                                Button(
                                    onClick = {
                                        runCatching {
                                            scriptImportLauncher.launch(
                                                arrayOf("*/*"))
                                        }.onFailure {
                                            notice = "打不开文件选择器"
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("导入脚本 / 插件包文件") }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            runCatching {
                                                scriptBatchImportLauncher.launch(arrayOf("*/*"))
                                            }.onFailure { notice = "打不开文件选择器" }
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("批量导入插件", color = Ink) }
                                    OutlinedButton(
                                        onClick = {
                                            notice = "正在导出全部插件到下载目录…"
                                            AppExecutors.launch {
                                                val r = PluginFileIo.exportAllToDownloads(
                                                    this@settingsMid,
                                                    BuiltinPlugins.codePlugins(store))
                                                runOnUiThread { notice = r.text }
                                            }
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("导出全部插件", color = Ink) }
                                }
                                Text("插件包、代码包、脚本都能导入，" +
                                    "下载时后缀被改了也按内容认；" +
                                    "旧版格式的插件包装不了会明说并给新版出路",
                                    color = SubInk, fontSize = 12.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = { openScriptEditor(null) },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("粘贴代码", color = Ink) }
                                    OutlinedButton(
                                        onClick = {
                                            openScriptEditor(null)
                                            scriptName = "我的脚本"
                                            scriptMatch = "我的脚本"
                                            scriptDesc = "返回当前时间，并处理你说的话"
                                            scriptCode = CodePluginStore.TEMPLATE
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("新建脚本模板", color = Ink) }
                                }
                                Text("示例模板（真代码，点开可改可测）",
                                    color = SubInk, fontSize = 12.sp)
                                CodePluginStore.TEMPLATES.forEach { tpl ->
                                    Text("· " + tpl.title + "：" + tpl.description,
                                        color = Accent, fontSize = 13.sp,
                                        modifier = Modifier.clickable {
                                            openScriptEditor(null)
                                            scriptName = tpl.title
                                            scriptMatch = tpl.matchWords.joinToString("，")
                                            scriptDesc = tpl.description
                                            scriptCode = tpl.code
                                        }.padding(vertical = 4.dp))
                                }
                            }
                        }
        }
        // 设备空间：设备状态卡
        val settingsDeviceStatus: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "device") {
                            // 设备空间独立页：手机连接电脑端传文件，不进设置
                            DeviceCard("设备状态",
                                listOf(Color(0xFFF4FAFF), Color(0xFFD6EBFF),
                                    Color(0xFFFFE3EC))) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    DeviceSpaceIcon(48.dp)
                                    Spacer(Modifier.width(14.dp))
                                    Column(Modifier.weight(1f),
                                        verticalArrangement =
                                            Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            if (pcStatus.contains("已连通电脑端")) "电脑端已连通"
                                            else "未连接 · 待电脑端开启",
                                            color = Ink, fontSize = 16.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis)
                                        val routeTick = nodeInboxTick
                                        DeviceStatusLine(
                                            "电脑局域网：" +
                                                if (pcAddress.isBlank())
                                                    "未填地址"
                                                else pcAddress,
                                            pcAddress.isNotBlank())
                                        DeviceStatusLine(
                                            "电脑远程：" + when {
                                                !PcRelay.isPaired(store) ->
                                                    "未配对"
                                                System.currentTimeMillis() -
                                                    store.pcRemoteOnlineAt <
                                                    90_000 ->
                                                    "在线"
                                                store.pcRelayLastSync > 0 ->
                                                    "已配对，电脑未在线"
                                                else -> "已配对，待同步"
                                            } + " · 当前路线：" + when (
                                                store.pcRoute) {
                                                "lan" -> "局域网直连"
                                                "p2p" -> "点对点直连"
                                                "cloud" -> "云端中转"
                                                else -> "未连接"
                                            } + if (store
                                                    .pcRouteLatencyMs >= 0)
                                                " " + store
                                                    .pcRouteLatencyMs +
                                                    "ms" else "",
                                            PcRelay.isPaired(store) &&
                                                System.currentTimeMillis() -
                                                    store.pcRemoteOnlineAt <
                                                    90_000)
                                        // Muse 状态单独显示，与电脑连接互不影响
                                        val museTick = nodeInboxTick
                                        DeviceStatusLine(
                                            "Muse：" + when {
                                                MuseRelay.isPaired(store) ->
                                                    "已连接 · 自动同步中"
                                                MuseRelay.hasPairing(store) ->
                                                    "已配对，待同步"
                                                else -> "未连接 · 粘贴配对码"
                                            },
                                            MuseRelay.isPaired(store))
                                    }
                                    Box(
                                        Modifier.clip(RoundedCornerShape(999.dp))
                                            .background(if (pcStatus.contains("已连通电脑端"))
                                                Color(0xFFCDEEDD) else Color(0xFFFFE9B8))
                                            .padding(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Row(verticalAlignment =
                                            Alignment.CenterVertically) {
                                            Box(Modifier.size(8.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (pcStatus.contains(
                                                            "已连通电脑端"))
                                                        Color(0xFF58C98B)
                                                    else BusyAmber)
                                                .border(1.5.dp,
                                                    Color.White,
                                                    CircleShape))
                                            Spacer(Modifier.width(6.dp))
                                            Text(if (pcStatus.contains("已连通电脑端")) "已连接" else "未连接",
                                                color = Ink, fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                        }
        }
        // 设备空间：连接电脑端卡
        val settingsDevicePc: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "device") {
                            DeviceCard("连接电脑端",
                                listOf(Color(0xFFF4FAFF), Color(0xFFE3F0FF),
                                    Color(0xFFCDEEDD))) {
                                // 连接电脑端卡：模式选择与局域网直连
                                val devicePcMode: @Composable ColumnScope.() -> Unit = {
                                Row(horizontalArrangement =
                                    Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Color(0xFFE3F0FF))
                                        .padding(4.dp)) {
                                    listOf("lan" to "局域网直连",
                                        "remote" to "云端远程")
                                        .forEach { (mode, label) ->
                                            if (pcLinkMode == mode) {
                                                Button(onClick = {},
                                                    colors = ButtonDefaults
                                                        .buttonColors(
                                                            containerColor =
                                                                Accent),
                                                    shape =
                                                        RoundedCornerShape(
                                                            999.dp),
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                    Text(label)
                                                }
                                            } else {
                                                OutlinedButton(onClick = {
                                                    pcLinkMode = mode
                                                    store.pcLinkMode = mode
                                                }, shape =
                                                    RoundedCornerShape(
                                                        999.dp),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                    Text(label,
                                                        color = Accent)
                                                }
                                            }
                                        }
                                }
                                if (pcLinkMode == "lan") {
                                Button(
                                    onClick = {
                                        launchPairScan("扫电脑端二维码")
                                    },
                                    enabled = !pcBusy,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("扫码连接电脑") }
                                Text("或手填（兜底）", color = SubInk, fontSize = 13.sp)
                                OutlinedTextField(pcAddress, { pcAddress = it; pcStatus = "" },
                                    label = { Text("电脑端地址，如 192.168.1.10:8765") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(999.dp))
                                SecretOutlinedTextField(pcPairCode,
                                    { pcPairCode = it; store.pcPairCode = it },
                                    label = "连接码（电脑端显示的码，可空）",
                                    secretName = "连接码",
                                    onNotice = { notice = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(999.dp))
                                // 弱码/超期提示 + 一键轮换：新码 16 位，
                                // 旧码立刻失效，电脑端要同步改
                                if (pcPairCode.isNotEmpty() &&
                                    LanAuth.isWeakPairCode(pcPairCode)) {
                                    Text("这个连接码偏弱（旧短码），" +
                                        "建议点下面换新码，电脑端同步改",
                                        color = Coral, fontSize = 13.sp)
                                } else if (store.pcPairCodeRotatedAt > 0 &&
                                    System.currentTimeMillis() -
                                        store.pcPairCodeRotatedAt >
                                        90L * 24 * 3600_000) {
                                    Text("连接码已用超过 90 天，" +
                                        "建议轮换一次",
                                        color = Coral, fontSize = 13.sp)
                                }
                                OutlinedButton(onClick = {
                                    val code = LanAuth.newPairCode()
                                    pcPairCode = code
                                    store.pcPairCode = code
                                    store.pcPairCodeRotatedAt =
                                        System.currentTimeMillis()
                                    pcStatus = "新连接码已生成（旧码立刻" +
                                        "失效）：电脑端关掉后运行 " +
                                        "--rotate-pair-code 会生成另一个码，" +
                                        "两边必须一致——把这个新码填到" +
                                        "电脑端配置 pair_code，或在电脑端" +
                                        "轮换后把新码填回这里，再点连接/测试"
                                }, shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.fillMaxWidth()
                                        .heightIn(min = 44.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp,
                                        vertical = 6.dp)) {
                                    Text("换新连接码（16 位，旧码失效）",
                                        color = Accent)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            testPcConnection(pcAddress, pcPairCode)
                                        },
                                        enabled = !pcBusy,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Accent),
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text(if (pcBusy) "连接中…" else "连接 / 测试") }
                                    OutlinedButton(
                                        onClick = {
                                            if (pcAddress.isBlank()) {
                                                pcStatus = "先填电脑端地址并测连通，再传文件"
                                            } else {
                                                store.pcAddress = pcAddress.trim()
                                                runCatching {
                                                    pcFileLauncher.launch(arrayOf("*/*"))
                                                }.onFailure {
                                                    pcStatus = "打不开文件选择器"
                                                }
                                            }
                                        },
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("传文件到电脑端", color = Accent) }
                                }

                                }
                                }
                                // 连接电脑端卡：云端远程状态与扫码
                                val devicePcRemoteStatus: @Composable ColumnScope.() -> Unit = {
                                if (pcLinkMode == "remote") {
                                    Text("远程状态：" + when {
                                        !store.accountConfigured(
                                            "github") ->
                                            "电脑云端远程需已填 GitHub 令牌兜底，或用局域网直连"
                                        !PcRelay.isPaired(store) ->
                                            "未配对"
                                        System.currentTimeMillis() -
                                            store.pcRemoteOnlineAt <
                                            90_000 -> "电脑在线"
                                        else -> "已配对，电脑未在线（确认电脑开着、程序在运行）"
                                    }, color = SubInk, fontSize = 13.sp)
                                    Row(horizontalArrangement =
                                        Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(Color(0xFFE3F0FF))
                                            .padding(4.dp)) {
                                        Button(onClick = {
                                            showPcQr = !showPcQr
                                        }, colors = ButtonDefaults
                                            .buttonColors(
                                                containerColor = Accent),
                                            shape = RoundedCornerShape(
                                                16.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                            Text("连接电脑")
                                        }
                                        OutlinedButton(onClick = {
                                            launchPairScan("扫电脑端配对码")
                                        }, shape = RoundedCornerShape(
                                            16.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                            Text("扫码配对", color = Accent)
                                        }
                                    }
                                }
                                }
                                // 连接电脑端卡：云端远程配对码与同步
                                val devicePcRemoteSync: @Composable ColumnScope.() -> Unit = {
                                if (pcLinkMode == "remote") {
                                    if (showPcQr) {
                                        val payload = JSONObject()
                                            .put("app", "AP2")
                                            .put("kind", "pc-relay")
                                            .put("provider", "github")
                                            .put("repo", museRelayRepo)
                                            .put("secret", PcRelay
                                                .ensureSecret(store))
                                            .toString()
                                        val qr = remember(payload) {
                                            pairQrBitmap(payload) }
                                        if (qr != null) {
                                            Image(qr.asImageBitmap(),
                                                contentDescription =
                                                    "电脑配对二维码",
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(260.dp))
                                        }
                                        Text("粘贴到电脑端，或扫电脑端二维码",
                                            color = SubInk,
                                            fontSize = 13.sp)
                                        OutlinedButton(onClick = {
                                            copyClip(payload,
                                                forceSensitive = true)
                                            notice =
                                                "已复制电脑配对信息（已标记敏感），" +
                                                    "粘贴到电脑端一次即可，用完清剪贴板"
                                        }, shape = RoundedCornerShape(
                                            16.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                            Text("复制配对",
                                                color = Accent)
                                        }
                                    }
                                    OutlinedButton(onClick = {
                                        if (!pcRemoteBusy) {
                                            pcRemoteBusy = true
                                            AppExecutors.launch {
                                                val (ok, msg) =
                                                    PcRelay.sync(store)
                                                runOnUiThread {
                                                    pcRemoteBusy = false
                                                    nodeInboxTick++
                                                    pcStatus = msg
                                                }
                                            }
                                        }
                                    }, shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                        Text("立即同步", color = Accent)
                                    }
                                }
                                }
                                Button(onClick = { openPeerChat("pc") },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Accent),
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.fillMaxWidth()
                                        .heightIn(min = 48.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("打开电脑对话 ›", fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold)
                                }
                                // 电脑快捷键：按电脑端 capabilities 显示，
                                // 没声明支持的不出现；直接执行
                                val pcCapsTick = nodeInboxTick
                                val pcCaps = store.pcCapabilities
                                    .split(",").map { it.trim() }
                                    .filter { it.isNotEmpty() }.toSet()
                                val pcCanSend = !pcRemoteBusy &&
                                    (PcRelay.isPaired(store) ||
                                        store.pcAddress.isNotBlank())
                                fun pcShortcutClick(b: PcShortcut) {
                                    // 锁屏/睡眠/关机/重启也直接发，不确认
                                    sendPcCommand(b.kind, b.text, true)
                                }
                                Row(verticalAlignment =
                                    Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text("电脑快捷键" +
                                        if (store.pcRemoteVersion
                                                .isNotBlank())
                                            " · 电脑端 v" +
                                                store.pcRemoteVersion
                                        else "",
                                        color = Ink, fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f))
                                    Text(if (pcRemoteBusy) "等待…" else
                                        "刷新能力",
                                        // 禁用时置灰，不装能点
                                        color = if (pcCanSend) Accent
                                            else SubInk,
                                        fontSize = 13.sp,
                                        maxLines = 1, softWrap = false,
                                        modifier = Modifier.clickable(
                                            enabled = pcCanSend) {
                                            sendPcCommand(
                                                "capabilities", "",
                                                false)
                                        }.padding(horizontal = 8.dp,
                                            vertical = 6.dp))
                                }
                                if (!PcRelay.isPaired(store) &&
                                    store.pcAddress.isBlank()) {
                                    Text("先连接电脑，再用快捷键",
                                        color = SubInk, fontSize = 13.sp)
                                } else if (pcCaps.isEmpty()) {
                                    Text("还没拿到电脑能力，点刷新能力",
                                        color = SubInk, fontSize = 13.sp)
                                } else {
                                    listOf(
                                        listOf(
                                            PcShortcut("状态", "status",
                                                "status"),
                                            PcShortcut("文件", "list",
                                                "list"),
                                            PcShortcut("截屏",
                                                "screenshot",
                                                "screenshot"),
                                            PcShortcut("剪贴板",
                                                "clipboard-get",
                                                "clipboard-get"),
                                            PcShortcut("进程",
                                                "processes",
                                                "processes")),
                                        listOf(
                                            PcShortcut("音量-", "volume",
                                                "volume", "down"),
                                            PcShortcut("音量+", "volume",
                                                "volume", "up"),
                                            PcShortcut("静音", "volume",
                                                "volume", "mute"),
                                            PcShortcut("取消静音",
                                                "volume", "volume",
                                                "unmute")),
                                        listOf(
                                            PcShortcut("上一首", "media",
                                                "media", "prev"),
                                            PcShortcut("播放/暂停",
                                                "media", "media",
                                                "play-pause"),
                                            PcShortcut("下一首", "media",
                                                "media", "next"),
                                            PcShortcut("停止", "media",
                                                "media", "stop")),
                                        listOf(
                                            PcShortcut("磁盘", "disk",
                                                "disk"),
                                            PcShortcut("电池", "battery",
                                                "battery"),
                                            PcShortcut("网络", "network",
                                                "network"),
                                            PcShortcut("开机时长",
                                                "uptime", "uptime"),
                                            PcShortcut("窗口",
                                                "window-list",
                                                "window-list")),
                                        listOf(
                                            PcShortcut("系统信息",
                                                "sysinfo", "sysinfo"),
                                            PcShortcut("WiFi", "wifi",
                                                "wifi"),
                                            PcShortcut("亮度",
                                                "brightness",
                                                "brightness"),
                                            PcShortcut("最近文件",
                                                "recent-files",
                                                "recent-files"),
                                            PcShortcut("服务",
                                                "services",
                                                "services")),
                                        listOf(
                                            PcShortcut("锁屏", "lock",
                                                "lock"),
                                            PcShortcut("睡眠", "sleep",
                                                "sleep"),
                                            PcShortcut("关机", "shutdown",
                                                "shutdown"),
                                            PcShortcut("重启", "restart",
                                                "restart"),
                                            PcShortcut("取消关机",
                                                "shutdown-cancel",
                                                "shutdown-cancel"))
                                    ).forEach { row ->
                                        val shown = row.filter {
                                            it.cap in pcCaps }
                                        if (shown.isNotEmpty()) {
                                            PcShortcutRow(shown,
                                                pcCanSend) { b ->
                                                pcShortcutClick(b)
                                            }
                                        }
                                    }
                                    if ("notify" in pcCaps) {
                                        Row(horizontalArrangement =
                                            Arrangement.spacedBy(8.dp),
                                            verticalAlignment =
                                                Alignment.CenterVertically,
                                            modifier = Modifier
                                                .fillMaxWidth()) {
                                            OutlinedTextField(
                                                pcNotifyText,
                                                { pcNotifyText = it },
                                                label = {
                                                    Text("发到电脑的通知")
                                                },
                                                singleLine = true,
                                                modifier = Modifier
                                                    .weight(1f),
                                                shape = RoundedCornerShape(
                                                    999.dp))
                                            Button(onClick = {
                                                val t = pcNotifyText
                                                    .trim()
                                                if (t.isEmpty()) {
                                                    pcStatus =
                                                        "先写通知内容"
                                                } else {
                                                    sendPcCommand(
                                                        "notify", t,
                                                        false)
                                                }
                                            }, enabled = pcCanSend,
                                                colors = ButtonDefaults
                                                    .buttonColors(
                                                        containerColor =
                                                            Accent),
                                                shape = RoundedCornerShape(
                                                    999.dp),
                                                modifier = Modifier
                                                    .heightIn(min = 44.dp),
                                                contentPadding =
                                                    PaddingValues(
                                                        horizontal = 10.dp,
                                                        vertical = 6.dp)) {
                                                Text("发通知",
                                                    maxLines = 1,
                                                    softWrap = false)
                                            }
                                        }
                                    }
                                }
                                if (pcStatus.isNotEmpty())
                                    Text(pcStatus, color = SubInk,
                                        fontSize = 13.sp)
                                devicePcMode()
                                devicePcRemoteStatus()
                                devicePcRemoteSync()
                            }
                        }
        }
        // 设备空间：Muse 接入卡
        val settingsDeviceMuse: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "device") {
                            DeviceCard("Muse 接入",
                                listOf(Color(0xFFFFF7FB), Color(0xFFFFE3EC),
                                    Color(0xFFD6EBFF))) {
                                // Muse 接入卡：模式选择
                                val museModeRow: @Composable ColumnScope.() -> Unit = {
                                Row(horizontalArrangement =
                                    Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Color(0xFFE3F0FF))
                                        .padding(4.dp)) {
                                    listOf("cloud" to "云端中转",
                                        "lan" to "局域网直连")
                                        .forEach { (mode, label) ->
                                            if (museLinkMode == mode) {
                                                Button(onClick = {},
                                                    colors = ButtonDefaults
                                                        .buttonColors(
                                                            containerColor =
                                                                Accent),
                                                    shape =
                                                        RoundedCornerShape(
                                                            999.dp),
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                    Text(label)
                                                }
                                            } else {
                                                OutlinedButton(onClick = {
                                                    museLinkMode = mode
                                                    store.museLinkMode = mode
                                                }, shape =
                                                    RoundedCornerShape(
                                                        999.dp),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                                    Text(label,
                                                        color = Accent)
                                                }
                                            }
                                        }
                                }
                                }
                                // Muse 接入卡：云端中转
                                val museCloud: @Composable ColumnScope.() -> Unit = {
                                if (museLinkMode == "cloud") {
                                    // 扫码配对一次完成：连接码带齐中转信息，
                                    // 不填令牌；已填令牌保留作 GitHub 兜底
                                    val museCardTick = nodeInboxTick
                                    Text(when {
                                        MuseRelay.isPaired(store) ->
                                            "Muse 已连接 · 自动同步中，备份/恢复一键完成"
                                        MuseRelay.hasPairing(store) ->
                                            "已配对，点立即同步确认"
                                        else ->
                                            "同手机不用扫码：复制 Muse 给的配对码文字，粘贴到下面连接"
                                    }, color = SubInk, fontSize = 13.sp)
                                    OutlinedTextField(musePairText,
                                        { musePairText = it },
                                        label = { Text(
                                            "粘贴 Muse 配对码文字（整串）") },
                                        minLines = 2, maxLines = 4,
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(16.dp))
                                    Row(horizontalArrangement =
                                        Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth()) {
                                        OutlinedButton(onClick = {
                                            val cm = getSystemService(
                                                android.content.Context
                                                    .CLIPBOARD_SERVICE)
                                                as android.content
                                                    .ClipboardManager
                                            val clip = cm.primaryClip
                                                ?.takeIf { it.itemCount > 0 }
                                                ?.getItemAt(0)
                                                ?.coerceToText(
                                                    this@settingsMid)
                                                ?.toString().orEmpty()
                                            if (clip.isBlank()) {
                                                notice = "剪贴板是空的：" +
                                                    "先复制 Muse 给的配对码文字"
                                            } else {
                                                musePairText = clip
                                                notice = "已从剪贴板粘贴，" +
                                                    "点连接"
                                            }
                                        }, shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.weight(1f)
                                                .heightIn(min = 48.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 8.dp,
                                                vertical = 6.dp)) {
                                            Text("从剪贴板粘贴",
                                                color = Accent)
                                        }
                                        Button(onClick = {
                                            val (paired, pairMsg) =
                                                MuseRelay.applyPairingText(
                                                    store, musePairText)
                                            if (!paired) {
                                                notice = pairMsg
                                            } else {
                                                musePairText = ""
                                                museRelayRepo =
                                                    store.museRelayRepo
                                                museLinkMode = "cloud"
                                                backupTarget = "muse"
                                                store.backupTarget = "muse"
                                                restoreSource = "muse"
                                                store.restoreSource = "muse"
                                                notice = pairMsg
                                                AppExecutors.launch {
                                                    val (ok, msg) =
                                                        MuseRelay.sync(store)
                                                    runOnUiThread {
                                                        nodeInboxTick++
                                                        notice = msg
                                                    }
                                                }
                                            }
                                        }, colors = ButtonDefaults
                                            .buttonColors(
                                                containerColor = Accent),
                                            shape = RoundedCornerShape(
                                                999.dp),
                                            modifier = Modifier.weight(1f)
                                                .heightIn(min = 48.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 8.dp,
                                                vertical = 6.dp)) {
                                            Text("粘贴连接", fontSize = 16.sp)
                                        }
                                    }
                                    OutlinedButton(onClick = {
                                        launchPairScan("扫 Muse 连接码")
                                    }, shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .heightIn(min = 44.dp),
                                        contentPadding = PaddingValues(
                                            horizontal = 8.dp, vertical = 6.dp)) {
                                        Text(if (MuseRelay.hasPairing(store))
                                            "用另一台设备扫码重新连接"
                                            else "用另一台设备扫码连接",
                                            color = Accent)
                                    }
                                    Row(horizontalArrangement =
                                        Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(Color(0xFFE3F0FF))
                                            .padding(4.dp)) {
                                        OutlinedButton(onClick = {
                                            showPairQr = !showPairQr
                                        }, shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.weight(1f)
                                                .heightIn(min = 48.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 8.dp,
                                                vertical = 6.dp)) {
                                            Text("我的配对码", color = Accent)
                                        }
                                        Button(onClick = {
                                            if (!MuseRelay.hasPairing(store)) {
                                                notice =
                                                    "先粘贴配对码连接 Muse，再同步"
                                            } else if (!museRelayBusy) {
                                                museRelayBusy = true
                                                AppExecutors.launch {
                                                    val (ok, msg) =
                                                        MuseRelay.sync(store)
                                                    runOnUiThread {
                                                        museRelayBusy = false
                                                        nodeInboxTick++
                                                        notice = msg
                                                    }
                                                }
                                            }
                                        }, colors = ButtonDefaults
                                            .buttonColors(
                                                containerColor = Accent),
                                            shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.weight(1f)
                                                .heightIn(min = 48.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 8.dp,
                                                vertical = 6.dp)) {
                                            Text(if (museRelayBusy)
                                                "同步中…" else "立即同步")
                                        }
                                    }
                                    if (showPairQr) {
                                        // 本机生成配对码文字：复制发给 Muse，
                                        // 同手机不用截图扫码。手机访问仓库
                                        // 还需已填 GitHub 令牌，明说不假装。
                                        val payload = MuseRelay
                                            .pairingText(store,
                                                museRelayRepo)
                                        OutlinedButton(onClick = {
                                            copyClip(payload,
                                                forceSensitive = true)
                                            notice = "已复制我的配对码文字" +
                                                "（已标记敏感），粘贴发给 Muse，" +
                                                "用完清剪贴板"
                                        }, shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .heightIn(min = 48.dp),
                                            contentPadding = PaddingValues(
                                                horizontal = 8.dp,
                                                vertical = 6.dp)) {
                                            Text("复制我的配对码文字发给 Muse",
                                                color = Accent)
                                        }
                                        Text(if (store
                                                .accountConfigured("github"))
                                            "已填 GitHub 令牌：把上面复制的文字发给 Muse，" +
                                                "Muse 配好后点立即同步"
                                            else
                                            "还差一步：手机访问中转仓库需要 GitHub 令牌。" +
                                                "先去设置→账号，网页登录生成令牌粘贴保存；" +
                                                "再把配对码文字发给 Muse，或粘贴 Muse 给的完整配对码",
                                            color = SubInk, fontSize = 13.sp)
                                        val qr = remember(payload) {
                                            pairQrBitmap(payload) }
                                        if (qr != null) {
                                            Image(qr.asImageBitmap(),
                                                contentDescription =
                                                    "Muse 配对二维码",
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(260.dp))
                                        }
                                    }
                                    if (store.accountConfigured("github") ||
                                        museRelayRepo.isNotBlank()) {
                                        OutlinedTextField(museRelayRepo,
                                            { museRelayRepo = it
                                              store.museRelayRepo = it },
                                            label = { Text(
                                                "GitHub 中转仓库（已填令牌兜底，可空）") },
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(999.dp))
                                    }
                                }
                                }
                                // Muse 接入卡：局域网与发任务
                                val museLanTask: @Composable ColumnScope.() -> Unit = {
                                if (museLinkMode != "cloud") {
                                Row(verticalAlignment =
                                    Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(if (nodeServerOn)
                                            "节点服务已开启" else "节点服务已关闭",
                                            color = Ink, fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold)
                                        Text(
                                            if (nodeServerOn)
                                                NodeServer.lanAddresses()
                                                    .joinToString("、")
                                                    .ifEmpty { "没找到局域网地址" } +
                                                    " · 配对码 " +
                                                    store.pcPairCode
                                            else "开启后显示局域网地址和配对码",
                                            color = SubInk, fontSize = 13.sp)
                                    }
                                    CompactSwitch(checked = nodeServerOn,
                                        onCheckedChange = { on ->
                                            if (on) {
                                                notice = NodeService.start(
                                                    this@settingsMid)
                                                nodeServerOn =
                                                    NodeServer.running
                                                pcPairCode = store.pcPairCode
                                            } else {
                                                NodeService.stop(
                                                    this@settingsMid)
                                                nodeServerOn = false
                                                notice = "节点服务已关闭"
                                            }
                                        })
                                }
                                if (nodeServerOn) {
                                    OutlinedButton(onClick = {
                                        val text = "Aperio 节点地址：" +
                                            NodeServer.lanAddresses()
                                                .joinToString("、") +
                                            " 配对码：" + store.pcPairCode +
                                            " 接口：GET /status，POST /task {text}，POST /result {id,ok,text}，POST /upload?filename=，鉴权走 LanAuth HMAC 签名头（配对码派生密钥、时间窗防重放，配对码原文不要发明文头）"
                                        copyClip(text,
                                            forceSensitive = true)
                                        notice = "已复制地址和配对码" +
                                            "（已标记敏感），发给 Muse 即可连接，" +
                                            "用完清剪贴板"
                                    }, shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                        Text("复制给 Muse 的连接信息",
                                            color = Accent)
                                    }
                                }
                                    val nodeAddr =
                                        NodeServer.lanAddresses().firstOrNull()
                                    if (nodeAddr != null) {
                                        val payload = JSONObject().put("app", "AP2")
                                            .put("kind", "node").put("address", nodeAddr)
                                            .put("code", store.pcPairCode).toString()
                                        val qr = remember(payload) { pairQrBitmap(payload) }
                                        if (qr != null) {
                                            Image(qr.asImageBitmap(), contentDescription = "节点配对二维码",
                                                modifier = Modifier.fillMaxWidth().height(220.dp))
                                        }
                                    }
                                }
                                }
                                // Muse 接入卡：任务队列结果
                                val museInbox: @Composable ColumnScope.() -> Unit = {
                                val inbox = remember(nodeInboxTick) {
                                    store.loadNodeInbox()
                                }
                                if (inbox.length() == 0) {
                                    Text("任务队列是空的",
                                        color = SubInk, fontSize = 13.sp)
                                }
                                for (i in inbox.length() - 1 downTo 0) {
                                    val t = inbox.optJSONObject(i)
                                        ?: continue
                                    Column(
                                        Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(Color.White
                                                .copy(alpha = 0.75f))
                                            .padding(12.dp)
                                    ) {
                                        Text(t.optString("status") + " · " +
                                            t.optString("type"),
                                            color = SubInk, fontSize = 12.sp)
                                        Text(t.optString("text"),
                                            color = Ink, fontSize = 14.sp)
                                        if (t.optString("result")
                                                .isNotEmpty()) {
                                            Text("回传：" +
                                                t.optString("result"),
                                                color = Ink, fontSize = 14.sp)
                                        }
                                        Row(horizontalArrangement =
                                            Arrangement.spacedBy(8.dp)) {
                                            if (t.optString("type") == "cmd" &&
                                                t.optString("status") ==
                                                "待处理") {
                                                Text("确认执行",
                                                    color = Accent,
                                                    fontSize = 13.sp,
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    modifier = Modifier
                                                        .clickable {
                                                            val cmd =
                                                                t.optString(
                                                                    "text")
                                                            AppExecutors.launch {
                                                                val (ok, out) =
                                                                    ChannelPolicy
                                                                        .runShellAuto(
                                                                            this@settingsMid,
                                                                            cmd)
                                                                MuseRelay
                                                                    .locked {
                                                                val arr = store
                                                                    .loadNodeInbox()
                                                                for (j in 0 until
                                                                    arr.length()) {
                                                                    val item = arr
                                                                        .optJSONObject(j)
                                                                        ?: continue
                                                                    if (item.optString(
                                                                            "id") ==
                                                                        t.optString(
                                                                            "id")) {
                                                                        item.put(
                                                                            "result",
                                                                            out)
                                                                        item.put(
                                                                            "status",
                                                                            if (ok)
                                                                                "已执行"
                                                                            else
                                                                                "执行失败")
                                                                    }
                                                                }
                                                                store
                                                                    .saveNodeInbox(
                                                                        arr)
                                                                }
                                                                runOnUiThread {
                                                                    nodeInboxTick++
                                                                }
                                                            }
                                                        }.padding(6.dp))
                                            }
                                            Text("删除", color = Coral,
                                                fontSize = 13.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.clickable {
                                                    // 等锁可能要等同步传完，
                                                    // 放后台线程免得卡界面
                                                    AppExecutors.launch {
                                                    MuseRelay.locked {
                                                    val arr = store
                                                        .loadNodeInbox()
                                                    val kept = JSONArray()
                                                    for (j in 0 until
                                                        arr.length()) {
                                                        val item = arr
                                                            .optJSONObject(j)
                                                            ?: continue
                                                        if (item.optString(
                                                                "id") !=
                                                            t.optString("id")) {
                                                            kept.put(item)
                                                        }
                                                    }
                                                    store.saveNodeInbox(kept)
                                                    }
                                                    runOnUiThread {
                                                        nodeInboxTick++
                                                    }
                                                    }
                                                }.padding(6.dp))
                                        }
                                    }
                                }
                                }
                                // Muse 网页入口已去掉：直控替代，
                                // 配对后 Muse 发指令 AP 直接执行回执
                                Text("直控已启用：直接跟 Muse 说要办的事，" +
                                    "它发指令 AP 执行并回执，不用打开网页、不用填 API",
                                    color = SubInk, fontSize = 13.sp)
                                museModeRow()
                                museCloud()
                                museLanTask()
                                museInbox()
                            }
                        }
        }
        settingsTerminal()
        settingsPermissionsPart(scope, s)
        settingsAbout()
        settingsAccount()
        settingsBackup()
        settingsScripts()
        settingsDeviceStatus()
        settingsDeviceLink(s)
        settingsDevicePc()
        settingsDeviceMuse()
    }
    }
}
