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
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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

// 本文件由 MainActivity.kt 外抽 dialogContent（同包 internal 扩展函数），逻辑与原成员函数一致，未改行为。
// AppState 及被引用的 MainActivity 私有成员已改 internal 以便同包访问；import 按原文件复制，未用到的仅警告。

// 弹窗按类型拆小函数：每个弹窗独立方法，顺序与原 if/let 顺序一致。
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun MainActivity.dialogContent(s: MainActivity.AppState) {
    with(s) {
        // 新建窗口选聊天/工作
        val dialogZoneChooser: @Composable () -> Unit = {
        if (showZoneChooser) {
            Dialog(onDismissRequest = { showZoneChooser = false }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 420.dp)) {
                    Column(Modifier.padding(SettingsVisuals.dialogPadding),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("新建窗口", color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier.weight(1f).clip(SettingsVisuals.controlShape)
                                    .background(Accent)
                                    .clickable { newChatPage() }
                                    .padding(vertical = 14.dp),
                                contentAlignment = Alignment.Center
                            ) { Text("聊天", color = Color.White, fontSize = 16.sp,
                                fontWeight = FontWeight.Bold) }
                            Box(
                                Modifier.weight(1f).clip(SettingsVisuals.controlShape)
                                    .background(Color(0xFFCDEEDD))
                                    .clickable {
                                        showZoneChooser = false
                                        newWorkPage()
                                    }.padding(vertical = 14.dp),
                                contentAlignment = Alignment.Center
                            ) { Text("工作", color = Ink, fontSize = 16.sp,
                                fontWeight = FontWeight.Bold) }
                        }
                        Text("取消", color = SubInk, fontSize = 14.sp,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                                .clickable { showZoneChooser = false }
                                .padding(6.dp))
                    }
                }
            }
        }
        }
        // 对话页长按菜单
        val dialogChatPageMenu: @Composable () -> Unit = {
        // 对话页长按菜单：重命名/删除
        chatPageMenu?.let { page ->
            Dialog(onDismissRequest = { chatPageMenu = null }) {
                Surface(shape = SettingsVisuals.dialogShape,
                    color = Color.White,
                    modifier = Modifier.widthIn(max = 420.dp)) {
                    Column(Modifier.padding(SettingsVisuals.dialogPadding),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(page.displayTitle(), color = Ink,
                            fontSize = 17.sp, fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        Text(page.firstLine().ifBlank { "还没有内容" },
                            color = SubInk, fontSize = 13.sp, maxLines = 2)
                        OutlinedButton(
                            onClick = {
                                chatRenameText = page.displayTitle()
                                chatRenameTarget = page
                                chatPageMenu = null
                            },
                            shape = SettingsVisuals.controlShape,
                            modifier = Modifier.fillMaxWidth()
                                .heightIn(min = SettingsVisuals.actionHeightDp.dp)
                        , contentPadding = PaddingValues(
                            horizontal = 8.dp, vertical = 6.dp)) {
                            Text("重命名", color = Ink)
                        }
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    chatPageMenu = null
                                    exportChatPage(page, true)
                                },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = SettingsVisuals.actionHeightDp.dp)
                            , contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)) {
                                Text("导出 Markdown", color = Ink,
                                    maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = {
                                    chatPageMenu = null
                                    exportChatPage(page, false)
                                },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = SettingsVisuals.actionHeightDp.dp)
                            , contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)) {
                                Text("导出 TXT", color = Ink,
                                    maxLines = 1)
                            }
                        }
                        Text("整段导出到下载目录，含每条时刻（有记录的）",
                            color = SubInk, fontSize = 12.sp)
                        OutlinedButton(
                            onClick = {
                                chatDeleteTarget = page
                                chatPageMenu = null
                            },
                            shape = SettingsVisuals.controlShape,
                            modifier = Modifier.fillMaxWidth()
                                .heightIn(min = SettingsVisuals.actionHeightDp.dp)
                        , contentPadding = PaddingValues(
                            horizontal = 8.dp, vertical = 6.dp)) {
                            Text("删除这页对话", color = Coral)
                        }
                        Text("取消", color = SubInk, fontSize = 14.sp,
                            modifier = Modifier
                                .align(Alignment.CenterHorizontally)
                                .clickable { chatPageMenu = null }
                                .padding(6.dp))
                    }
                }
            }
        }
        }
        // 对话重命名
        val dialogChatRename: @Composable () -> Unit = {
        chatRenameTarget?.let { page ->
            Dialog(onDismissRequest = { chatRenameTarget = null }) {
                Surface(shape = SettingsVisuals.dialogShape,
                    color = Color.White,
                    modifier = Modifier.widthIn(max = 420.dp)) {
                    Column(Modifier.padding(SettingsVisuals.dialogPadding),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("重命名对话", color = Ink, fontSize = 17.sp,
                            fontWeight = FontWeight.Bold)
                        OutlinedTextField(
                            chatRenameText, { chatRenameText = it },
                            label = { Text("标题") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { chatRenameTarget = null },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = SettingsVisuals.actionHeightDp.dp)
                            , contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)) {
                                Text("取消", color = Ink)
                            }
                            Button(
                                onClick = {
                                    if (chatRenameText.isBlank()) {
                                        notice = "标题不能为空"
                                        return@Button
                                    }
                                    chatPages = store.renameChatPage(
                                        page.id, chatRenameText)
                                    chatRenameTarget = null
                                    notice = "已重命名"
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = SettingsVisuals.actionHeightDp.dp)
                            , contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)) {
                                Text("保存")
                            }
                        }
                    }
                }
            }
        }
        }
        // 对话删除确认
        val dialogChatDelete: @Composable () -> Unit = {
        chatDeleteTarget?.let { page ->
            Dialog(onDismissRequest = { chatDeleteTarget = null }) {
                Surface(shape = SettingsVisuals.dialogShape,
                    color = Color.White,
                    modifier = Modifier.widthIn(max = 420.dp)) {
                    Column(Modifier.padding(SettingsVisuals.dialogPadding),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("删除「" + page.displayTitle() + "」？",
                            color = Ink, fontSize = 17.sp,
                            fontWeight = FontWeight.Bold)
                        Text("这页对话的记录一起删，删了找不回。" +
                            if (page.id == currentChatId)
                                "删的是当前页，会切到最近的另一页。"
                            else "",
                            color = SubInk, fontSize = 14.sp)
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { chatDeleteTarget = null },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = SettingsVisuals.actionHeightDp.dp)
                            , contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)) {
                                Text("取消", color = Ink)
                            }
                            Button(
                                onClick = { deleteChatPage(page) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Coral),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = SettingsVisuals.actionHeightDp.dp)
                            , contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)) {
                                Text("删除")
                            }
                        }
                    }
                }
            }
        }
        }
        // 工作列表
        val dialogWorkList: @Composable () -> Unit = {
        // 工作列表：聊天页小胶囊点开，选已有工作页或新建
        if (showWorkList) {
            Dialog(onDismissRequest = { showWorkList = false }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 520.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("工作", color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        if (workPages.isEmpty()) {
                            Text("还没有工作页", color = SubInk, fontSize = 14.sp)
                        } else {
                            workPages.forEach { page ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(SettingsVisuals.controlShape)
                                        .background(Color(0xFFEAF3FF))
                                        .clickable {
                                            zone = MainZone.WORK; openWorkId = page.id
                                            showSettings = false
                                            showWorkList = false
                                        }.padding(horizontal = 14.dp,
                                            vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(page.title, color = Ink,
                                            fontSize = 15.sp, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            fontWeight = FontWeight.Bold)
                                        Text(page.createdAtText(), color = SubInk,
                                            fontSize = 12.sp, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis)
                                    }
                                    Text("›", color = SubInk, fontSize = 20.sp)
                                }
                            }
                        }
                        Button(
                            onClick = { showWorkList = false; newWorkPage() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Accent),
                            shape = SettingsVisuals.controlShape,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("＋ 新建工作", fontSize = 16.sp) }
                        Text("取消", color = SubInk, fontSize = 14.sp,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                                .clickable { showWorkList = false }
                                .padding(6.dp))
                    }
                }
            }
        }
        // 玻璃 Aperio 已搬到顶部中间胶囊（模型配置），底部不再悬浮重复
        }
        // 添加/编辑快捷
        val dialogShortcutAdd: @Composable () -> Unit = {
        // 快捷模块添加/编辑：应用只选已接入的，脚本选已启用工具，命令填一句话
        if (showShortcutAdd) {
            Dialog(onDismissRequest = { showShortcutAdd = false }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.fillMaxWidth()
                        .widthIn(max = 560.dp)
                        .heightIn(max = 820.dp)) {
                    // 长列表只滚中间，保存/取消固定底部不用滑到底
                        // 快捷弹窗：表单
                        val shortcutForm: @Composable ColumnScope.() -> Unit = {
                        Text(if (shortcutEdit == null) "添加快捷" else "编辑快捷",
                            color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("app" to "应用", "script" to "脚本",
                                "command" to "命令").forEach { (id, label) ->
                                Box(
                                    Modifier.weight(1f).clip(RoundedCornerShape(999.dp))
                                        .background(if (shortcutKind == id) Accent
                                            else Color(0xFFEAF3FF))
                                        .clickable {
                                            shortcutKind = id; shortcutTarget = ""
                                        }.padding(vertical = 9.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(label, fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (shortcutKind == id)
                                            Color.White else Ink)
                                }
                            }
                        }
                        OutlinedTextField(shortcutTitle, { shortcutTitle = it },
                            label = { Text("名字") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = SettingsVisuals.controlShape, singleLine = true)
                        if (shortcutKind == "app") {
                            if (connectedApps.isEmpty()) {
                                Text("还没接入应用，先去设置→应用接入自选接入",
                                    color = SubInk, fontSize = 13.sp)
                                OutlinedButton(onClick = {
                                    showShortcutAdd = false; showSidebar = false
                                    settingsSection = "appaccess"; showSettings = true
                                }, shape = SettingsVisuals.controlShape,
                                    modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("去应用接入", color = Ink)
                                }
                            } else {
                                OutlinedTextField(shortcutQuery,
                                    { shortcutQuery = it },
                                    label = { Text("搜已接入应用") },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = SettingsVisuals.controlShape,
                                    singleLine = true)
                                connectedApps.filter {
                                    shortcutQuery.isBlank() ||
                                        shortcutQuery.trim() in it.label
                                }.take(20).forEach { conn ->
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(if (shortcutTarget == conn.pkg)
                                                Color(0xFFD6EBFF)
                                                else Color(0xFFF2F7FC))
                                            .clickable {
                                                shortcutTarget = conn.pkg
                                                if (shortcutTitle.isBlank())
                                                    shortcutTitle = conn.label
                                            }.padding(horizontal = 12.dp,
                                                vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(conn.label, color = Ink, fontSize = 15.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f))
                                        Text(when (conn.level) {
                                            "operate" -> "可操作"
                                            "window" -> "小窗"
                                            else -> "只打开"
                                        }, color = SubInk, fontSize = 12.sp,
                                            maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        } else if (shortcutKind == "script") {
                            val scriptTools = PluginRegistry.activeTools()
                            if (scriptTools.isEmpty()) {
                                Text("没启用脚本，先去设置→脚本与包开启",
                                    color = SubInk, fontSize = 13.sp)
                            }
                            OutlinedTextField(shortcutQuery,
                                { shortcutQuery = it },
                                label = { Text("搜工具（共 " +
                                    scriptTools.size + " 个）") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = SettingsVisuals.controlShape)
                            scriptTools.filter { tool ->
                                shortcutQuery.isBlank() ||
                                    shortcutQuery.trim() in tool.name ||
                                    shortcutQuery.trim() in tool.nameEn
                            }.forEach { tool ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (shortcutTarget == tool.nameEn)
                                            Color(0xFFD6EBFF) else Color(0xFFF2F7FC))
                                        .clickable {
                                            shortcutTarget = tool.nameEn
                                            if (shortcutTitle.isBlank())
                                                shortcutTitle = tool.name
                                        }.padding(horizontal = 12.dp,
                                            vertical = 10.dp)
                                ) {
                                    Text(tool.name, color = Ink, fontSize = 15.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f))
                                }
                            }
                            OutlinedTextField(shortcutArg, { shortcutArg = it },
                                label = { Text("参数（可空）") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = SettingsVisuals.controlShape)
                        } else {
                            OutlinedTextField(shortcutArg, { shortcutArg = it },
                                label = { Text("命令，如：在抖音里上滑") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = SettingsVisuals.controlShape)
                        }
                        }
                        // 快捷弹窗：保存与编辑操作
                        val shortcutActions: @Composable ColumnScope.() -> Unit = {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = { showShortcutAdd = false },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                            Button(
                                onClick = {
                                    val title = shortcutTitle.trim().take(24)
                                    val target = if (shortcutKind == "command")
                                        shortcutArg.trim() else shortcutTarget.trim()
                                    when {
                                        title.isEmpty() ->
                                            notice = "快捷名字要填，未保存"
                                        target.isEmpty() ->
                                            notice = "先选应用/脚本或填命令，未保存"
                                        shortcutEdit == null && shortcuts.size >= 24 ->
                                            notice = "快捷已满 24 个，先删一个"
                                        else -> {
                                            val item = SidebarShortcut(
                                                shortcutEdit?.id
                                                    ?: ("sc" + System.currentTimeMillis()),
                                                title, shortcutKind, target,
                                                shortcutArg.trim().take(500))
                                            persistShortcuts(
                                                if (shortcutEdit == null)
                                                    shortcuts + item
                                                else shortcuts.map {
                                                    if (it.id == item.id) item else it
                                                })
                                            showShortcutAdd = false
                                            notice = "已保存快捷「" + title + "」"
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("保存") }
                        }
                        shortcutEdit?.let { editing ->
                            OutlinedButton(
                                onClick = { exportShortcut(editing) },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            , contentPadding = PaddingValues(
                                horizontal = 8.dp, vertical = 6.dp)) {
                                Text("导出这个快捷到下载（JSON 文件，" +
                                    "可在侧边栏「导入」回来）",
                                    color = Accent, maxLines = 1)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("上移", "下移", "删除").forEach { label ->
                                    OutlinedButton(
                                        onClick = {
                                            val idx = shortcuts.indexOfFirst {
                                                it.id == editing.id }
                                            if (idx >= 0) {
                                                val list = shortcuts.toMutableList()
                                                when (label) {
                                                    "上移" -> if (idx > 0) {
                                                        val x = list.removeAt(idx)
                                                        list.add(idx - 1, x)
                                                    }
                                                    "下移" -> if (idx < list.lastIndex) {
                                                        val x = list.removeAt(idx)
                                                        list.add(idx + 1, x)
                                                    }
                                                    else -> list.removeAt(idx)
                                                }
                                                persistShortcuts(list)
                                                if (label == "删除") {
                                                    showShortcutAdd = false
                                                    notice = "已删除快捷「" +
                                                        editing.title + "」"
                                                }
                                            }
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1f)
                                    , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                        Text(label,
                                            color = if (label == "删除") Coral else Ink)
                                    }
                                }
                            }
                        }
                        }
                        StickyFormColumn(
                            footer = { shortcutActions() }) {
                            shortcutForm()
                        }
                }
            }
        }
        }
        // 代码插件编辑器
        val dialogScriptEditor: @Composable () -> Unit = {

        // 代码插件编辑器：顶部固定保存/启用开关，长代码默认折叠，
        // 底部固定测试/取消/保存，不用滑完整份代码找保存
        if (scriptDraftId != null) {
            Dialog(onDismissRequest = {
                if (!scriptBusy) scriptDraftId = null }) {
                Surface(shape = SettingsVisuals.dialogShape,
                    color = Color.White,
                    modifier = Modifier.fillMaxWidth()
                        .widthIn(max = 640.dp)
                        .heightIn(max = 820.dp)) {
                    PluginEditorPanel(
                        name = scriptName,
                        source = scriptSource,
                        version = scriptVersion,
                        matchWords = scriptMatch,
                        description = scriptDesc,
                        code = scriptCode,
                        codeExpanded = scriptCodeExpanded,
                        enableOnSave = scriptEnableOnSave,
                        busy = scriptBusy,
                        testResult = scriptTestResult,
                        onNameChange = { scriptName = it },
                        onMatchWordsChange = { scriptMatch = it },
                        onDescriptionChange = { scriptDesc = it },
                        onCodeChange = { scriptCode = it },
                        onCodeExpandedChange = {
                            scriptCodeExpanded = it },
                        onEnableOnSaveChange = {
                            scriptEnableOnSave = it },
                        onTest = { testScriptDraft() },
                        onSave = { saveScriptDraft() },
                        onCancel = {
                            if (!scriptBusy) scriptDraftId = null })
                }
            }
        }

        }
        // 删除插件确认
        val dialogPluginDelete: @Composable () -> Unit = {
        // 删除脚本/包确认：必要项根本没有删除按钮，这里只处理可选/自加
        pluginToDelete?.let { m ->
            Dialog(onDismissRequest = { pluginToDelete = null }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Text("删除脚本 / 包", color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        Text("删除「" + m.name + "」？删了重启也不会回来，" +
                            "它的工具立刻不能用。",
                            color = SubInk, fontSize = 15.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { pluginToDelete = null },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                            Button(
                                onClick = {
                                    val codePlugins = BuiltinPlugins.codePlugins(store)
                                    val isCodePlugin = codePlugins.any { it.id == m.id }
                                    val saved = !isCodePlugin ||
                                        BuiltinPlugins.saveCodePlugins(
                                            store, codePlugins.filter { it.id != m.id })
                                    if (!saved) {
                                        notice = "代码插件清单保存回读失败，未删除"
                                    } else {
                                        val r = PluginRegistry.unregister(m.id)
                                        if (r.ok) {
                                            // 用户删除状态落盘，重启不恢复。
                                            store.setPluginRemoved(m.id, true)
                                            PluginRegistry.removeDeclaredManifest(m.id)
                                            CapabilityHub.syncFromPluginRegistry()
                                            CapabilityScanner.invalidate()
                                            capabilityTick++
                                        } else {
                                            // 先持久化移除代码，再卸载运行时；若卸载失败，恢复原清单。
                                            if (isCodePlugin)
                                                BuiltinPlugins.saveCodePlugins(store, codePlugins)
                                            notice = r.text
                                        }
                                        if (r.ok) notice = r.text
                                    }
                                    pluginToDelete = null
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Coral),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("删除") }
                        }
                    }
                }
            }
        }

        }
        // 清除账号确认
        val dialogClearAccount: @Composable () -> Unit = {
        // 清除账号确认：密钥清了要重填，先问清
        if (showClearAcctConfirm) {
            Dialog(onDismissRequest = { showClearAcctConfirm = false }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Text("清除账号", color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        Text("清除当前账号的登录信息和密钥？清了要重新填。",
                            color = SubInk, fontSize = 15.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { showClearAcctConfirm = false },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                            Button(
                                onClick = {
                                    showClearAcctConfirm = false
                                    store.clearAccount(acctType)
                                    acctId = ""; acctServer = ""; acctSecret = ""
                                    CapabilityScanner.invalidate(); capabilityTick++
                                    notice = "已清除账号"
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Coral),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("清除") }
                        }
                    }
                }
            }
        }

        }
        // 删除记忆确认
        val dialogMemoryDelete: @Composable () -> Unit = {
        // 删除一条记忆确认：只删记忆，聊天历史不动，删过的不自动复活
        memoryToDelete?.let { m ->
            Dialog(onDismissRequest = { memoryToDelete = null }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Text("删除这条记忆", color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        Text("「${m.text}」\n删了以后模型就不再知道这件事；" +
                            "聊天记录不动，旧对话也不会把它自动记回来。",
                            color = SubInk, fontSize = 15.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { memoryToDelete = null },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                            Button(
                                onClick = {
                                    memories = store.deleteMemory(m.id)
                                    memoryToDelete = null
                                    notice = "已删除这条记忆"
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Coral),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("删除") }
                        }
                    }
                }
            }
        }

        }
        // 清空记忆确认
        val dialogClearMemories: @Composable () -> Unit = {
        // 清空全部记忆确认
        if (showClearMemories) {
            Dialog(onDismissRequest = { showClearMemories = false }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Text("清空全部记忆", color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        Text("清空已记住的 ${memories.size} 条？聊天记录不动，" +
                            "旧对话不会把它们自动记回来；以后新说的还会重新记。",
                            color = SubInk, fontSize = 15.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { showClearMemories = false },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                            Button(
                                onClick = {
                                    memories = store.clearMemories()
                                    showClearMemories = false
                                    notice = "已清空全部记忆"
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Coral),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("清空") }
                        }
                    }
                }
            }
        }


        }
        // 内置浏览器
        val dialogBrowser: @Composable () -> Unit = {
        // 内置浏览器：不截取、不记录密码/令牌，用户自己复制回填
        browserUrl?.let { startUrl ->
            var currentUrl by remember(startUrl) { mutableStateOf(startUrl) }
            var canBack by remember(startUrl) { mutableStateOf(false) }
            var canForward by remember(startUrl) { mutableStateOf(false) }
            var webRef by remember(startUrl) { mutableStateOf<WebView?>(null) }
            Dialog(
                onDismissRequest = { browserUrl = null },
                properties = DialogProperties(usePlatformDefaultWidth = false)
            ) {
                Surface(
                    shape = RoundedCornerShape(0.dp), color = Color.White,
                    modifier = Modifier.fillMaxSize()
                ) {
                    Column(Modifier.fillMaxSize()) {
                        Row(
                            Modifier.fillMaxWidth().padding(
                                horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text("←", fontSize = 20.sp,
                                color = if (canBack) Ink else SubInk,
                                modifier = Modifier.clickable {
                                    if (canBack) webRef?.goBack()
                                }.padding(8.dp))
                            Text("→", fontSize = 20.sp,
                                color = if (canForward) Ink else SubInk,
                                modifier = Modifier.clickable {
                                    if (canForward) webRef?.goForward()
                                }.padding(8.dp))
                            Text("↻", fontSize = 18.sp, color = Ink,
                                modifier = Modifier.clickable {
                                    webRef?.reload()
                                }.padding(8.dp))
                            Text(currentUrl, color = SubInk, fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                            Text("✕", fontSize = 18.sp, color = Ink,
                                modifier = Modifier.clickable {
                                    browserUrl = null
                                }.padding(8.dp))
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(
                                horizontal = 12.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("临时登录窗；被拦时用系统浏览器",
                                color = SubInk, fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                            Text("系统浏览器打开", color = Accent,
                                fontSize = 13.sp,
                                maxLines = 1, softWrap = false,
                                modifier = Modifier.clickable {
                                    if (!openCustomTab(currentUrl)) {
                                        notice = "打不开系统浏览器"
                                    }
                                }.padding(6.dp))
                        }
                        AndroidView(
                            factory = { ctx ->
                                SafeWebView.create(ctx, SafeWebView.Profile.BROWSER).apply {
                                    settings.loadWithOverviewMode = true
                                    settings.useWideViewPort = true
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?) = EmbeddedBrowserWebView.shouldOverride(ctx, request) { notice = "这个链接打不开" }
                                        override fun onPageStarted(
                                            view: WebView?, url: String?,
                                            favicon: android.graphics.Bitmap?
                                        ) {
                                            if (!url.isNullOrEmpty()) {
                                                currentUrl = url
                                            }
                                            canBack = view?.canGoBack() == true
                                            canForward =
                                                view?.canGoForward() == true
                                        }
                                        override fun onReceivedError(
                                            view: WebView?,
                                            request: android.webkit.WebResourceRequest?,
                                            error: android.webkit.WebResourceError?
                                        ) {
                                            if (request?.isForMainFrame == true) {
                                                notice = "网页打不开，检查网络或用系统浏览器"
                                            }
                                        }
                                        override fun onPageFinished(
                                            view: WebView?, url: String?
                                        ) {
                                            if (!url.isNullOrEmpty()) {
                                                currentUrl = url
                                            }
                                            canBack = view?.canGoBack() == true
                                            canForward =
                                                view?.canGoForward() == true
                                        }
                                    }
                                    setDownloadListener { url, _, _, _, _ ->
                                        if (!openCustomTab(url)) {
                                            notice = "下载打不开，换系统浏览器试试"
                                        }
                                    }
                                    webRef = this
                                    loadUrl(startUrl)
                                }
                            },
                            modifier = Modifier.weight(1f).fillMaxWidth(), onRelease = { w -> EmbeddedBrowserWebView.release(w) { if (webRef === w) webRef = null } }
                        )
                    }
                }
            }
        }
        }
        // 顶部胶囊选模型
        val dialogModelMenu: @Composable () -> Unit = {

        // 顶部胶囊点开（AP1 式选择模型）：供应商胶囊、模型卡片点选、思考滑杆
        if (showTopMenu) {
            val providers = profiles
                .groupBy { ModelPresets.providerOf(it.name, it.baseUrl) }
            val providerNames = providers.keys.toList()
            val selProvider = when {
                topProvider in providerNames -> topProvider
                else -> ModelPresets.providerOf(profileName, base)
                    .takeIf { it in providerNames }
                    ?: providerNames.firstOrNull() ?: ""
            }
            Dialog(onDismissRequest = { showTopMenu = false },
                properties = DialogProperties(usePlatformDefaultWidth = false)) {
                Box(
                    Modifier.fillMaxSize().navigationBarsPadding()
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                        .clickable(
                            indication = null,
                            interactionSource = remember {
                                androidx.compose.foundation.interaction.MutableInteractionSource()
                            }
                        ) { showTopMenu = false },
                    contentAlignment = Alignment.BottomCenter
                ) {
                Surface(shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
                    color = Color(0xFFF7FAFD),
                    modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp)
                        .clickable(
                            indication = null,
                            interactionSource = remember {
                                androidx.compose.foundation.interaction.MutableInteractionSource()
                            }
                        ) { }
                        .border(1.dp, Color.White.copy(alpha = 0.96f),
                            RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        noticeInDialog(s)
                        // 选模型弹窗：标题与供应商胶囊
                        val modelMenuHeader: @Composable ColumnScope.() -> Unit = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("选择模型", color = Ink, fontSize = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f))
                            Text("配置管理", color = Accent, fontSize = 13.sp, maxLines = 1, softWrap = false,
                                modifier = Modifier.clickable {
                                    showTopMenu = false
                                    settingsSection = "model"
                                    showSettings = true
                                }.padding(8.dp))
                        }
                        Text("当前：" + model.ifBlank { "未填模型" } + " · " +
                                ModelPresets.providerOf(profileName, base),
                            color = SubInk, fontSize = 12.sp)
                        Row(verticalAlignment =
                            Alignment.CenterVertically) {
                            ContextRing(contextRatio,
                                contextUsageText, size = 22.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(contextUsageText, color = SubInk,
                                fontSize = 11.sp)
                        }
                        // 供应商横向胶囊
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            providerNames.forEach { prov ->
                                val sel = prov == selProvider
                                Box(
                                    Modifier.clip(SettingsVisuals.controlShape)
                                        .background(if (sel) Color(0xFFEAF3FF)
                                            else Color.White)
                                        .border(1.dp, if (sel) Accent
                                            else AccentLight,
                                            SettingsVisuals.controlShape)
                                        .clickable { topProvider = prov }
                                        .padding(horizontal = 12.dp,
                                            vertical = 7.dp)
                                ) {
                                    Text(ModelPresets.iconOf(prov) + " " + prov +
                                        " · " + (providers[prov]?.size ?: 0),
                                        color = Ink, fontSize = 13.sp,
                                        maxLines = 1)
                                }
                            }
                        }
                        // 模型卡片：点选立即切换
                        }
                        // 选模型弹窗：模型卡片
                        val modelMenuCards: @Composable ColumnScope.() -> Unit = {
                        run {
                            Column(
                                verticalArrangement =
                                    Arrangement.spacedBy(7.dp)
                            ) {
                                (providers[selProvider] ?: emptyList())
                                    .forEach { prof ->
                                    val cur = !useLocal &&
                                        prof.id == currentProfileId
                                    Column(
                                        Modifier.fillMaxWidth()
                                            .clip(SettingsVisuals.controlShape)
                                            .background(if (cur)
                                                Color(0xFFEAF3FF)
                                                else Color.White)
                                            .border(if (cur) 2.dp else 1.dp,
                                                if (cur) Accent
                                                else AccentLight,
                                                SettingsVisuals.controlShape)
                                            .clickable {
                                                if (cur) {
                                                    showTopMenu = false
                                                } else if (busy) {
                                                    notice = "正忙着，先点停止再切换模型"
                                                } else if (store.switchProfile(
                                                        prof.id)) {
                                                    store.useLocalModel = false
                                                    refreshModelState()
                                                    showTopMenu = false
                                                    notice = "已切换到 " +
                                                        prof.model.ifBlank {
                                                            prof.name }
                                                }
                                            }.padding(9.dp),
                                        verticalArrangement =
                                            Arrangement.spacedBy(8.dp)
                                    ) {
                                        Row(verticalAlignment =
                                            Alignment.CenterVertically) {
                                            Text(prof.model.ifBlank {
                                                    prof.name },
                                                color = Ink, fontSize = 14.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f))
                                            if (cur) Text("✓", color = Accent,
                                                fontSize = 18.sp,
                                                fontWeight = FontWeight.Bold)
                                        }
                                        FlowRow(horizontalArrangement =
                                            Arrangement.spacedBy(6.dp),
                                            verticalArrangement =
                                                Arrangement.spacedBy(6.dp)) {
                                            // 自动识别标记：测过/没密钥一眼看清
                                            val availBadge = when {
                                                store.profileApiKey(prof.id)
                                                    .isBlank() ->
                                                    "需密钥" to
                                                        Color(0xFFD9822B)
                                                prof.testState == "ok" ->
                                                    "✓ 能用" to
                                                        Color(0xFF1E9E57)
                                                prof.testState == "fail" ->
                                                    "✕ 不可用" to
                                                        Color(0xFFD93A2B)
                                                else -> "未测" to SubInk
                                            }
                                            Text(availBadge.first,
                                                color = availBadge.second,
                                                fontSize = 12.sp,
                                                modifier = Modifier
                                                    .border(1.dp,
                                                        availBadge.second
                                                            .copy(alpha =
                                                                0.55f),
                                                        RoundedCornerShape(
                                                            8.dp))
                                                    .padding(horizontal = 7.dp,
                                                        vertical = 2.dp))
                                            // 实测能力徽标（没测显示 ?，不靠名字猜）
                                            listOf(
                                                "工具" to prof.caps.tools,
                                                "看图" to prof.caps.vision,
                                                "思考" to prof.caps.thinking
                                            ).forEach { (label, state) ->
                                                val c = when (state) {
                                                    ModelCapabilities.YES ->
                                                        Color(0xFF1E9E57)
                                                    ModelCapabilities.NO ->
                                                        Color(0xFFD93A2B)
                                                    ModelCapabilities.PARTIAL ->
                                                        Color(0xFFD9822B)
                                                    else -> SubInk
                                                }
                                                Text(label +
                                                    ModelCapabilities
                                                        .mark(state),
                                                    color = c,
                                                    fontSize = 12.sp,
                                                    modifier = Modifier
                                                        .border(1.dp,
                                                            c.copy(alpha =
                                                                0.55f),
                                                            RoundedCornerShape(
                                                                8.dp))
                                                        .padding(
                                                            horizontal =
                                                                7.dp,
                                                            vertical =
                                                                2.dp))
                                            }
                                        }
                                    }
                                }
                            }
                            Text("点选即可切换模型。",
                                color = SubInk, fontSize = 11.sp)
                        }
                        }
                        // 选模型弹窗：思考深度
                        val modelMenuThinking: @Composable ColumnScope.() -> Unit = {
                        // 思考深度滑杆
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(SettingsVisuals.controlShape)
                                .border(1.dp, AccentLight,
                                    SettingsVisuals.controlShape)
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text("思考深度", color = Ink, fontSize = 16.sp,
                                fontWeight = FontWeight.Bold)
                            val levels = listOf(
                                ThinkingLevel.FAST to "快速",
                                ThinkingLevel.AUTO to "自动",
                                ThinkingLevel.STANDARD to "标准",
                                ThinkingLevel.DEEP to "深入")
                            val idx = levels.indexOfFirst {
                                it.first == thinking }
                                .let { if (it < 0) 1 else it }
                            Text("当前：${levels[idx].second}",
                                color = SubInk, fontSize = 13.sp)
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement =
                                    Arrangement.spacedBy(6.dp)
                            ) {
                                levels.forEach { (id, label) ->
                                    val selected = id == thinking
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(
                                                if (selected) Accent
                                                else Color.White)
                                            .border(
                                                1.dp,
                                                if (selected) Accent
                                                else AccentLight,
                                                RoundedCornerShape(10.dp))
                                            .clickable {
                                                if (id != thinking) {
                                                    thinking = id
                                                    store.thinkingLevel = id
                                                    profiles = store.profiles()
                                                    if (busy) notice =
                                                        "思考程度已改，下一次请求生效"
                                                }
                                            }
                                            .padding(
                                                horizontal = 2.dp,
                                                vertical = 11.dp),
                                        contentAlignment =
                                            Alignment.Center
                                    ) {
                                        Text(label,
                                            color = if (selected)
                                                Color.White else Ink,
                                            fontSize = 13.sp,
                                            fontWeight = if (selected)
                                                FontWeight.Bold
                                                else FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false)
                                    }
                                }
                            }
                        }
                        }
                        modelMenuHeader()
                        // 思考强度放在模型列表前面，打开模型胶囊即可立即看到并调整。
                        modelMenuThinking()
                        modelMenuCards()
                    }
                }
                }
            }
        }
        }
        // 添加供应商网格
        val dialogProviderPicker: @Composable () -> Unit = {

        // 添加供应商（AP1 式图标网格）：常用 + 中转，点选进一页表单
        if (showProviderPicker) {
            // 预设分行 remember 缓存：以前每组每次重组
            // filter+chunked 重新生成新列表
            val presetRows = remember {
                listOf("common" to "常用", "relay" to "中转")
                    .map { (group, label) -> label to
                        ModelPresets.all.filter {
                            it.group == group }.chunked(2) }
            }
            Dialog(onDismissRequest = { showProviderPicker = false },
                properties = DialogProperties(usePlatformDefaultWidth = false)) {
                Box(Modifier.fillMaxSize().navigationBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                    contentAlignment = Alignment.BottomCenter) {
                Surface(shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                    color = Color(0xFFEAF4FF),
                    modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState())
                            .padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Text("创建供应商", color = Ink, fontSize = 22.sp,
                            fontWeight = FontWeight.Bold)
                        presetRows.forEach { (label, rows) ->
                            Text(label, color = SubInk, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold)
                            rows.forEach { rowPresets ->
                                Row(Modifier.fillMaxWidth(),
                                    horizontalArrangement =
                                        Arrangement.spacedBy(10.dp)) {
                                    rowPresets.forEach { preset ->
                                        Row(
                                            Modifier.weight(1f)
                                                .clip(RoundedCornerShape(14.dp))
                                                .clickable {
                                                    draftPreset = preset
                                                    draftName = preset.name
                                                    draftBase = preset.baseUrl
                                                    draftKey = ""
                                                    draftModel = preset.model
                                                    draftVoice = ""
                                                    draftAdvanced =
                                                        preset.model.isBlank()
                                                    draftTestResult = ""
                                                    showProviderPicker = false
                                                }.padding(horizontal = 8.dp,
                                                    vertical = 10.dp),
                                            verticalAlignment =
                                                Alignment.CenterVertically
                                        ) {
                                            Box(
                                                Modifier.size(34.dp)
                                                    .clip(CircleShape)
                                                    .background(Color.White),
                                                contentAlignment =
                                                    Alignment.Center
                                            ) {
                                                Text(preset.icon.ifBlank {
                                                        preset.name.take(1) },
                                                    color = Ink, fontSize = 15.sp,
                                                    fontWeight =
                                                        FontWeight.Bold)
                                            }
                                            Spacer(Modifier.width(10.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(preset.name,
                                                    color = Ink,
                                                    fontSize = 15.sp,
                                                    maxLines = 1,
                                                    overflow =
                                                        TextOverflow
                                                            .Ellipsis)
                                                // 预设说明（额度/定位）
                                                // 网格里就可见，不用点进去猜
                                                if (preset.note
                                                        .isNotEmpty())
                                                    Text(preset.note,
                                                        color = SubInk,
                                                        fontSize = 11.sp,
                                                        lineHeight = 14.sp,
                                                        maxLines = 2,
                                                        overflow =
                                                            TextOverflow
                                                                .Ellipsis)
                                            }
                                        }
                                    }
                                    if (rowPresets.size == 1) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End) {
                            Text("取消", color = Accent, fontSize = 15.sp,
                                modifier = Modifier.clickable {
                                    showProviderPicker = false
                                }.padding(10.dp))
                        }
                    }
                }
                }
            }
        }

        }
        // 创建供应商表单
        val dialogProviderCreate: @Composable () -> Unit = {
        // 创建供应商表单：一页填完，保存/测试明显，高级设置可收缩
        draftPreset?.let { preset ->
            Dialog(onDismissRequest = { draftPreset = null }) {
                Surface(shape = SettingsVisuals.dialogShape,
                    color = Color(0xFFEAF4FF),
                    modifier = Modifier.fillMaxWidth()
                        .widthIn(max = 560.dp)
                        .heightIn(max = 820.dp)) {
                    // 长表单只滚中间，测试/保存固定底部不用滑到底
                        // 创建供应商：表单与高级设置
                        val providerCreateForm: @Composable ColumnScope.() -> Unit = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("‹", color = Ink, fontSize = 26.sp,
                                modifier = Modifier.clickable {
                                    draftPreset = null
                                    showProviderPicker = true
                                }.padding(end = 12.dp))
                            Text("创建供应商", color = Ink, fontSize = 22.sp,
                                fontWeight = FontWeight.Bold)
                        }
                        OutlinedTextField(draftName, { draftName = it },
                            label = { Text("档案名称") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = SettingsVisuals.controlShape,
                            singleLine = true)
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(SettingsVisuals.controlShape)
                                .border(1.dp, AccentLight,
                                    SettingsVisuals.controlShape)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("供应商类型", color = SubInk,
                                    fontSize = 12.sp, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                Text(preset.icon + "  " + preset.name,
                                    color = Ink, fontSize = 16.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            Text("⌄", color = SubInk, fontSize = 18.sp)
                        }
                        // 预设说明（额度/定位/密钥自填）表单里明说
                        if (preset.note.isNotEmpty())
                            Text(preset.note, color = SubInk,
                                fontSize = 13.sp, lineHeight = 17.sp)
                        OutlinedTextField(draftBase,
                            { draftBase = it; draftTestResult = "" },
                            label = { Text("API 地址") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = SettingsVisuals.controlShape)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("账号", color = Ink, fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f))
                            if (preset.keyUrl.isNotEmpty()) {
                                Text("网页拿密钥", color = Accent,
                                    fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        if (!openCustomTab(preset.keyUrl)) {
                                            browserUrl = preset.keyUrl
                                        }
                                    }.padding(8.dp))
                            }
                        }
                        SecretOutlinedTextField(draftKey,
                            { draftKey = it; draftTestResult = "" },
                            label = "API 密钥（加密存本机）",
                            secretName = "API 密钥",
                            onNotice = { notice = it },
                            modifier = Modifier.fillMaxWidth())
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                draftAdvanced = !draftAdvanced
                            }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("高级设置", color = Ink, fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f))
                            Text(if (draftAdvanced) "⌃" else "⌄",
                                color = SubInk, fontSize = 18.sp)
                        }
                        if (draftAdvanced) {
                            OutlinedTextField(draftModel,
                                { draftModel = it; draftTestResult = "" },
                                label = { Text("模型（真实 ID）") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = SettingsVisuals.controlShape)
                            if (preset.needsModelList &&
                                draftModel.isBlank()) {
                                Text("这家模型名不预填（写死容易" +
                                    "过时或写错）：填好密钥先保存，" +
                                    "再到参数编辑点「① 拉取模型" +
                                    "列表」选真实模型；选好前不能聊天",
                                    color = SubInk, fontSize = 13.sp)
                            }
                            OutlinedTextField(draftVoice,
                                { draftVoice = it },
                                label = { Text("通话模型（可空）") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = SettingsVisuals.controlShape)
                        }
                        if (draftTestResult.isNotEmpty()) {
                            Text(draftTestResult, fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = when {
                                    draftTestResult.startsWith("✓") ->
                                        Color(0xFF1E9E57)
                                    draftTestResult.startsWith("✕") ->
                                        Color(0xFFD93A2B)
                                    else -> SubInk
                                })
                        }
                        }
                        // 创建供应商：测试/保存按钮
                        val providerCreateActions: @Composable ColumnScope.() -> Unit = {
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { draftPreset = null },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 46.dp)
                            , contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)) {
                                Text("取消", color = Ink,
                                    maxLines = 1, softWrap = false) }
                            Button(
                                onClick = {
                                    val b = draftBase.trim()
                                    val k = draftKey.trim()
                                    val m = draftModel.trim()
                                    val invalid = when {
                                        !b.startsWith("https://") ->
                                            "✕ 失败：地址要以 https:// 开头"
                                        k.isEmpty() -> "✕ 失败：没填密钥"
                                        m.isEmpty() -> {
                                            draftAdvanced = true
                                            if (preset.needsModelList)
                                                "✕ 还没选模型：先保存，" +
                                                    "再到参数编辑点①拉取" +
                                                    "模型列表选真实模型后测试"
                                            else
                                                "✕ 失败：没填模型，在高级设置里填"
                                        }
                                        else -> ""
                                    }
                                    if (invalid.isNotEmpty()) {
                                        draftTestResult = invalid
                                    } else if (!draftTestBusy) {
                                        draftTestBusy = true
                                        draftTestResult = "测试中…正在真发请求"
                                        AppExecutors.launch {
                                            // toolcall 这类只回工具选择的模型
                                            // 必须带 tools 测，纯聊天 hi 会被
                                            // 400 拒、误报地址密钥模型不对
                                            fun attempt(withTools: Boolean):
                                                Pair<Boolean, String> {
                                                val body = JSONObject()
                                                    .put("model", m)
                                                    .put("messages", JSONArray()
                                                        .put(JSONObject()
                                                            .put("role", "user")
                                                            .put("content",
                                                                if (withTools)
                                                                    "调用 capability_probe，参数 ok 为 true。"
                                                                else "hi")))
                                                    .put("stream", false)
                                                    .put("max_tokens", 64)
                                                if (withTools) {
                                                    body.put("tools", JSONArray()
                                                        .put(JSONObject()
                                                            .put("type", "function")
                                                            .put("function", JSONObject()
                                                                .put("name", "capability_probe")
                                                                .put("description", "能力检测探针")
                                                                .put("parameters", JSONObject()
                                                                    .put("type", "object")
                                                                    .put("properties", JSONObject()
                                                                        .put("ok", JSONObject()
                                                                            .put("type", "boolean")))
                                                                    .put("required", JSONArray()
                                                                        .put("ok"))))))
                                                    body.put("tool_choice", "required")
                                                }
                                                return try {
                                                    httpClient.newBuilder()
                                                        .connectTimeout(15,
                                                            TimeUnit.SECONDS)
                                                        .readTimeout(30,
                                                            TimeUnit.SECONDS)
                                                        .build()
                                                        .newCall(modelRequest(
                                                            b, k, body))
                                                        .execute().use { r ->
                                                            if (r.isSuccessful) {
                                                                true to if (withTools)
                                                                    "地址、密钥、模型都可用（只回工具选择，不能聊天）"
                                                                else "地址、密钥、模型都可用"
                                                            } else false to httpErrorText(
                                                                r.code,
                                                                SharedHttp.limitedTruncate(r, 8192)
                                                                    .take(500))
                                                                .removePrefix("失败：")
                                                                .removePrefix("失败")
                                                        }
                                                } catch (apErr: java.net
                                                        .SocketTimeoutException) { AppLog.swallowed("MainActivity", apErr);
                                                    false to "超时，检查网络或地址"
                                                } catch (apErr: Exception) { AppLog.swallowed("MainActivity", apErr);
                                                    false to "网络不通或地址不对"
                                                }
                                            }
                                            var (ok, result) = attempt(
                                                ModelToolSupport
                                                    .isToolOnlyModel(b, m))
                                            if (!ok && ModelToolSupport
                                                    .looksLikeToolsRequired(
                                                        400, result)) {
                                                val retry = attempt(true)
                                                ok = retry.first
                                                result = retry.second
                                            }
                                            runOnUiThread {
                                                draftTestBusy = false
                                                draftTestResult =
                                                    (if (ok) "✓ 成功："
                                                     else "✕ 失败：") + result
                                            }
                                        }
                                    }
                                },
                                enabled = !draftTestBusy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF1E9E57)),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 46.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                Text(if (draftTestBusy) "测试中…" else "测试",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold)
                            }
                            Button(
                                onClick = {
                                    if (busy) {
                                        notice = "正忙着，先点停止再添加供应商"
                                        return@Button
                                    }
                                    if (!draftBase.trim()
                                            .startsWith("https://")) {
                                        draftTestResult =
                                            "✕ 失败：地址要以 https:// 开头，未保存"
                                        return@Button
                                    }
                                    if (draftModel.isBlank() &&
                                        !preset.needsModelList) {
                                        draftAdvanced = true
                                        draftTestResult =
                                            "✕ 失败：模型不能为空，在高级设置里填"
                                        return@Button
                                    }
                                    val added = store.addProfile(preset)
                                    if (added == null) {
                                        draftTestResult =
                                            "✕ 失败：配置已满 20 份，先删一份"
                                        return@Button
                                    }
                                    store.updateCurrentProfile(
                                        draftName.ifBlank { preset.name },
                                        draftBase, draftModel, draftVoice)
                                    store.apiKey = draftKey
                                    store.useLocalModel = false
                                    draftPreset = null
                                    refreshModelState()
                                    notice = when {
                                        draftKey.isNotBlank() &&
                                            store.apiKey !=
                                                draftKey.trim() ->
                                            "密钥加密保存失败，其余已保存，稍后再填密钥"
                                        draftModel.isBlank() ->
                                            "已保存「" + profileName +
                                                "」的地址和密钥，还没选" +
                                                "模型：点参数编辑→①拉取" +
                                                "模型列表选真实模型，" +
                                                "选好前不能聊天"
                                        else -> "已保存「" + profileName +
                                            "」并切换过去"
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 46.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                Text("保存", fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold)
                            }
                        }
                        }
                        StickyFormColumn(
                            footer = { providerCreateActions() }) {
                            providerCreateForm()
                        }
                }
            }
        }
        }
        // 删除模型配置确认
        val dialogProfileDelete: @Composable () -> Unit = {

        // 删除模型配置确认：删当前会自动切换，界面明说切到哪份
        profileToDelete?.let { prof ->
            Dialog(onDismissRequest = { profileToDelete = null }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    Column(
                        Modifier.padding(SettingsVisuals.dialogPadding),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Text("删除模型配置", color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        Text("删除「" + prof.name +
                            (if (prof.model.isNotBlank())
                                " · " + prof.model else "") +
                            "」？只删这一份，它的接口、模型和密钥" +
                            "都会删掉，其他配置和聊天记录不受影响。" +
                            when {
                                profiles.size <= 1 ->
                                    "这是最后一份，删后回到未配置状态，" +
                                        "要重新添加供应商才能聊天。"
                                prof.id == currentProfileId ->
                                    "这是当前配置，删后自动切到另一份可用配置。"
                                else -> ""
                            },
                            color = SubInk, fontSize = 15.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { profileToDelete = null },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                            Button(
                                onClick = {
                                    profileToDelete = null
                                    if (busy) {
                                        notice = "正忙着，先点停止再删除模型配置"
                                    } else {
                                        val wasCurrent =
                                            prof.id == currentProfileId
                                        val r = store.deleteProfile(prof.id)
                                        if (r == null) {
                                            notice = "已经是未配置状态，" +
                                                "没有可删的模型配置"
                                        } else {
                                            refreshModelState()
                                            notice = ModelProfileDelete
                                                .notice(r.first, r.second,
                                                    wasCurrent)
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Coral),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("删除") }
                        }
                    }
                }
            }
        }

        }
        // 恢复确认
        val dialogRestoreConfirm: @Composable () -> Unit = {
        // 一键恢复确认：覆盖本地数据，先问清；来源按恢复自选择走
        if (showRestoreConfirm) {
            Dialog(onDismissRequest = { showRestoreConfirm = false }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Text("一键恢复", color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        Text((if (restoreSource == "github") "从 GitHub 私有仓库下载备份，" else "选本地备份文件，") +
                            "解密后覆盖本地聊天、设置和工作页。密钥换机后需重填。确定恢复？",
                            color = SubInk, fontSize = 15.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { showRestoreConfirm = false },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消", color = Ink) }
                            Button(
                                onClick = {
                                    showRestoreConfirm = false
                                    if (restoreSource == "local") {
                                        cloudStatus = "选本地备份文件"
                                        runCatching {
                                            localRestoreLauncher.launch(
                                                arrayOf("*/*"))
                                        }.onFailure {
                                            cloudStatus =
                                                "打不开文件选择器，未恢复"
                                        }
                                    } else {
                                        // 下载+解密+import 全程开恢复
                                        // 门闩，收尾回主线程关；抢不到
                                        // 说明已有恢复在跑，明说不并发
                                        val restoreToken =
                                            beginRestoreGate()
                                        if (restoreToken != null) {
                                            cloudBusy = true
                                            cloudStatus =
                                                if (restoreSource == "github") "正在从 GitHub 恢复…" else "正在从本地文件恢复…"
                                            val route = restoreSource
                                            try {
                                                AppExecutors.launch {
                                                    try {
                                                        val (r, plain) = GithubBackup(
                                                            { store.accountId("github") },
                                                            { store.accountSecret("github") },
                                                            { store.relayRepo }
                                                        ).restore(backupPw)
                                                        runOnUiThread {
                                                            try {
                                                                cloudBusy = false
                                                                nodeInboxTick++
                                                                cloudStatus =
                                                                    if (r.ok && plain != null) {
                                                                        applyRestoredBackup(plain)
                                                                    } else r.text
                                                                store.cloudLastStatus =
                                                                    cloudStatus
                                                            } finally {
                                                                endRestoreGate(
                                                                    restoreToken)
                                                            }
                                                        }
                                                    } catch (apErr: Exception) { AppLog.swallowed("MainActivity", apErr);
                                                        runOnUiThread {
                                                            try {
                                                                cloudBusy = false
                                                                cloudStatus =
                                                                    "恢复失败，未恢复"
                                                                store.cloudLastStatus =
                                                                    cloudStatus
                                                            } finally {
                                                                endRestoreGate(
                                                                    restoreToken)
                                                            }
                                                        }
                                                    }
                                                }
                                            } catch (apErr: Exception) { AppLog.swallowed("MainActivity", apErr);
                                                cloudBusy = false
                                                cloudStatus =
                                                    "恢复失败，未恢复"
                                                endRestoreGate(restoreToken)
                                            }
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("恢复") }
                        }
                    }
                }
            }
        }
        }
        // 收藏消息
        val dialogFavorites: @Composable () -> Unit = {

        if (showFavorites) {
            // 倒序列表 remember 缓存，避免每次重组重新
            // asReversed 生成新列表
            val shownFavorites = remember(favorites) {
                favorites.asReversed() }
            Dialog(onDismissRequest = { showFavorites = false }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    LazyColumn(
                        Modifier.heightIn(max = 560.dp)
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                      item(key = "fav_head", contentType = "head") {
                        Text("收藏消息", color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        if (favorites.isEmpty()) {
                            Text("还没有收藏，长按消息点收藏",
                                color = SubInk, fontSize = 14.sp)
                        }
                      }
                      itemsIndexed(shownFavorites,
                          key = { i, _ -> i },
                          contentType = { _, _ -> "favorite" }) { _, fav ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                // 旧收藏里可能带直达标注，
                                // 显示/填回只给人话
                                Text(com.xlm.aperiolite.core
                                    .ResultAudience.forScreen(fav),
                                    color = Ink, fontSize = 14.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                        .clickable {
                                            input = com.xlm.aperiolite.core.ResultAudience.forScreen(fav)
                                        })
                                Text("删除", color = Coral, fontSize = 13.sp,
                                    maxLines = 1, softWrap = false,
                                    modifier = Modifier.clickable {
                                        favorites = favorites - fav
                                        store.saveFavorites(favorites)
                                    }.padding(8.dp))
                            }
                        }
                      item(key = "fav_foot", contentType = "foot") {
                        OutlinedButton(
                            onClick = { showFavorites = false },
                            shape = SettingsVisuals.controlShape,
                            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsVisuals.actionHeightDp.dp)
                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("关闭", color = Ink) }
                      }
                    }
                }
            }
        }

        }



        // 实时通话不再大弹窗：流光玻璃胶囊浮在对话页（见 voiceCapsule）

        // 外观裁剪预览
        val dialogAppearanceCrop: @Composable () -> Unit = {
        // 外观裁剪预览：拖动滑杆调缩放/位置，保存才写入应用目录
        if (cropTarget != null && cropBitmap != null) {
            val target = cropTarget!!
            val bmp = cropBitmap!!
            val isAvatar = (target == "avatar" || target == "userAvatar")
            val isSquareTarget = isAvatar || target == "orb"
            val cropAspect = if (isSquareTarget) 1f else 0.52f
            Dialog(onDismissRequest = { dismissAppearanceCrop() }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                when {
                                    target == "orb" -> "裁剪光点图标"
                                    isAvatar -> "裁剪头像"
                                    else -> "裁剪背景"
                                },
                                color = Ink, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f))
                            Box(
                                Modifier.size(34.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFF1F5F9))
                                    .clickable { dismissAppearanceCrop() },
                                contentAlignment = Alignment.Center
                            ) {
                                Text("×", color = Ink, fontSize = 19.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                        Box(
                            Modifier.fillMaxWidth()
                                .aspectRatio(cropAspect)
                                .clip(if (isSquareTarget) RoundedCornerShape(20.dp)
                                    else RoundedCornerShape(22.dp))
                                .background(Color(0xFFEEF4FF))
                                .pointerInput(bmp.width, bmp.height, target) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        val nextZoom = (cropZoom * zoom).coerceIn(1f, 3f)
                                        cropZoom = nextZoom
                                        val baseW = minOf(bmp.width.toFloat(),
                                            bmp.height * cropAspect)
                                        val baseH = minOf(bmp.height.toFloat(),
                                            bmp.width / cropAspect)
                                        val panX = ((bmp.width - baseW / nextZoom) / 2f) *
                                            (size.width / baseW) * nextZoom
                                        val panY = ((bmp.height - baseH / nextZoom) / 2f) *
                                            (size.height / baseH) * nextZoom
                                        if (panX > 0.5f)
                                            cropOffsetX = (cropOffsetX -
                                                pan.x / panX).coerceIn(-1f, 1f)
                                        if (panY > 0.5f)
                                            cropOffsetY = (cropOffsetY -
                                                pan.y / panY).coerceIn(-1f, 1f)
                                    }
                                }
                        ) {
                            Image(bmp.asImageBitmap(), contentDescription = "裁剪预览，可拖动调整取景",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize().graphicsLayer {
                                    scaleX = cropZoom; scaleY = cropZoom
                                    // 预览位移取反，与 cropAppearanceBitmap 的 left/top 方向严格一致（所见即所得）
                                    val baseW = minOf(bmp.width.toFloat(),
                                        bmp.height * cropAspect)
                                    val baseH = minOf(bmp.height.toFloat(),
                                        bmp.width / cropAspect)
                                    translationX = -cropOffsetX *
                                        ((bmp.width - baseW / cropZoom) / 2f) *
                                        (size.width / baseW) * cropZoom
                                    translationY = -cropOffsetY *
                                        ((bmp.height - baseH / cropZoom) / 2f) *
                                        (size.height / baseH) * cropZoom
                                })
                            if (!isSquareTarget && wallpaperDim > 0f) {
                                Box(Modifier.fillMaxSize().background(
                                    Color.Black.copy(alpha = wallpaperDim)))
                            }
                            Box(Modifier.align(Alignment.BottomCenter)
                                .padding(bottom = 9.dp)
                                .clip(RoundedCornerShape(30.dp))
                                .background(Color.Black.copy(alpha = 0.48f))
                                .padding(horizontal = 12.dp, vertical = 5.dp)) {
                                Text("按住图片拖动，调整显示区域",
                                    color = Color.White, fontSize = 11.sp)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                            modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(onClick = {
                                cropZoom = (cropZoom - 0.15f).coerceAtLeast(1f)
                                if (cropZoom == 1f) {
                                    cropOffsetX = 0f; cropOffsetY = 0f
                                }
                            }, contentPadding = PaddingValues(horizontal = 17.dp, vertical = 5.dp),
                                modifier = Modifier.heightIn(min = 40.dp)) {
                                Text("−", color = Ink, fontSize = 19.sp)
                            }
                            Text("  " + (cropZoom * 100).roundToInt() + "%  ",
                                color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            OutlinedButton(onClick = {
                                cropZoom = (cropZoom + 0.15f).coerceAtMost(3f)
                            }, contentPadding = PaddingValues(horizontal = 17.dp, vertical = 5.dp),
                                modifier = Modifier.heightIn(min = 40.dp)) {
                                Text("+", color = Ink, fontSize = 19.sp)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(18.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.align(Alignment.CenterHorizontally)) {
                            @Composable fun moveCropButton(label: String, dx: Float, dy: Float) {
                                Box(Modifier.size(42.dp).clip(CircleShape)
                                    .background(Color(0xFFEAF2FB))
                                    .border(1.dp, Color(0xFFD5E3F2), CircleShape)
                                    .clickable {
                                        cropOffsetX = (cropOffsetX + dx).coerceIn(-1f, 1f)
                                        cropOffsetY = (cropOffsetY + dy).coerceIn(-1f, 1f)
                                    }, contentAlignment = Alignment.Center) {
                                    Text(label, color = Color(0xFF315B82),
                                        fontSize = 21.sp, fontWeight = FontWeight.Medium)
                                }
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                moveCropButton("↑", 0f, -0.16f)
                                Row(horizontalArrangement = Arrangement.spacedBy(30.dp)) {
                                    moveCropButton("←", -0.16f, 0f)
                                    Box(Modifier.size(42.dp).clip(CircleShape)
                                        .background(Color(0xFFF0F3F7))
                                        .clickable {
                                            cropZoom = 1f
                                            cropOffsetX = 0f; cropOffsetY = 0f
                                        }, contentAlignment = Alignment.Center) {
                                        Text("↺", color = SubInk, fontSize = 19.sp)
                                    }
                                    moveCropButton("→", 0.16f, 0f)
                                }
                                moveCropButton("↓", 0f, 0.16f)
                            }
                        }
                        Text("不想裁掉上下/左右？可直接点下方「保留全图」。",
                            color = SubInk, fontSize = 12.sp,
                            modifier = Modifier.align(Alignment.CenterHorizontally))
                        if (target == "orb") {
                            OutlinedButton(onClick = { saveAppearanceSilhouette() },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                                Text("提取人物轮廓并应用", color = Accent,
                                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Text("适合人物主体清晰的照片；背景会自动变透明。",
                                color = SubInk, fontSize = 11.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                dismissAppearanceCrop()
                            }, shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(0.85f).heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
                                Text("取消", color = Ink, fontSize = 13.sp)
                            }
                            OutlinedButton(onClick = { saveAppearanceFull() },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1.1f).heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
                                Text("保留全图", color = Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Button(onClick = { saveAppearanceCrop() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1.05f).heightIn(min = 44.dp), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
                                Text("保存裁剪", fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
        }
        // 超长上下文处理选择
        val dialogContextLimit: @Composable () -> Unit = {

        // 超长上下文到上限的选择：核心导入工作区作前导 / 重新新对话 / 继续截断
        if (showContextLimit) {
            Dialog(onDismissRequest = { showContextLimit = false }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Text("上下文到上限了", color = Ink,
                            fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text(
                            ContextBudget.usageText(msgs, model) +
                                "。再聊下去旧内容会被截断。选一种接着办，输入框里的内容不会丢：",
                            color = SubInk, fontSize = 15.sp
                        )
                        Button(
                            onClick = {
                                val preamble = ContextBudget.corePreamble(
                                    msgs, memories.map { it.text })
                                val recent = msgs.filter {
                                    it.text.isNotBlank() &&
                                        it.role in listOf("user", "assistant")
                                }.takeLast(12)
                                val title = cleanTitle(
                                    msgs.lastOrNull { it.role == "user" }?.text
                                        ?: "超长对话核心")
                                val page = WorkPage.create(
                                    id = nextWorkId(), title = title,
                                    context = listOf(preamble) + recent
                                )
                                workPages = (listOf(page) + workPages).take(50)
                                store.saveWorkPages(workPages)
                                // 新的工作区对话只带前导引用，不带整段旧对话
                                msgs = listOf(preamble, Msg("assistant",
                                    "已把上一段对话核心导入工作区「" + title +
                                        "」，并引用为本对话前导。直接接着说就行。"))
                                store.saveHistory(msgs)
                                contextBypassChars = 0
                                showContextLimit = false
                                showSettings = false; showZoneChooser = false
                                openWorkId = page.id; zone = MainZone.WORK
                                notice = "已导入工作区，前导已引用"
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Accent),
                            shape = SettingsVisuals.controlShape,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)
                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("核心导入工作区，引用为前导") }
                        OutlinedButton(
                            onClick = {
                                newChatPage()
                                contextBypassChars = 0
                                showContextLimit = false
                                transferIndex = null; activeWorkId = null
                                openWorkId = null; showSettings = false
                                zone = MainZone.CHAT; showZoneChooser = true
                                notice = "已开新对话（自动记忆保留）"
                            },
                            shape = SettingsVisuals.controlShape,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)
                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("重新一个新对话", color = Ink) }
                        OutlinedButton(
                            onClick = {
                                contextBypassChars =
                                    ContextBudget.usageChars(msgs) +
                                        ContextBudget.limitChars(model) / 4
                                showContextLimit = false
                                notice = "继续本对话，超限的旧内容自动截断"
                                send()
                            },
                            shape = SettingsVisuals.controlShape,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)
                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("继续本对话（自动截断旧内容）", color = Ink) }
                        Text("取消", color = SubInk, fontSize = 14.sp,
                            modifier = Modifier.clickable { showContextLimit = false }
                                .padding(vertical = 4.dp))
                    }
                }
            }
        }
        }
        // 首次启动三步引导：可跳过，设置→通用可重看；每步可直达对应页
        val dialogOnboarding: @Composable () -> Unit = {
        if (showOnboarding) {
            val steps = listOf(
                Triple("① 先配一个模型",
                    "点顶部胶囊进模型配置：填接口地址和密钥，" +
                        "先拉模型列表选模型，再测能力。" +
                        "没配模型也能先逛，聊天办事要靠它。",
                    "去模型配置"),
                Triple("② 权限用到再开",
                    "麦克风、悬浮窗、无障碍、后台保活都在" +
                        "设置→权限里，用到哪项开哪项，" +
                        "不用一次全开。",
                    "去权限页"),
                Triple("③ 直接说话办事",
                    "打字或点麦克风说话。侧边栏能搜对话，" +
                        "长按消息可重发/复制，长按对话可导出。" +
                        "只有真支付购买会先确认，生成图片/视频也直接执行，点停止立刻停。",
                    "开始用"))
            val step = onboardingStep.coerceIn(0, steps.lastIndex)
            Dialog(onDismissRequest = {
                store.onboardingSeen = true; showOnboarding = false
            }) {
                Surface(shape = SettingsVisuals.dialogShape,
                    color = Color.White,
                    modifier = Modifier.widthIn(max = 460.dp)) {
                    Column(Modifier.padding(SettingsVisuals.dialogPadding),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("欢迎用 Aperio（" + (step + 1) + "/3）",
                            color = SubInk, fontSize = 13.sp)
                        Text(steps[step].first, color = Ink,
                            fontSize = 19.sp, fontWeight = FontWeight.Bold)
                        Text(steps[step].second, color = SubInk,
                            fontSize = 15.sp)
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            steps.indices.forEach { i ->
                                Box(Modifier.weight(1f).height(4.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (i <= step) Accent
                                        else AccentLight.copy(alpha = 0.4f)))
                            }
                        }
                        Button(
                            onClick = {
                                when (step) {
                                    0 -> {
                                        store.onboardingSeen = true
                                        showOnboarding = false
                                        settingsSection = "model"
                                        showSettings = true
                                    }
                                    1 -> {
                                        store.onboardingSeen = true
                                        showOnboarding = false
                                        settingsSection = "permissions"
                                        showSettings = true
                                    }
                                    else -> {
                                        store.onboardingSeen = true
                                        showOnboarding = false
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Accent),
                            shape = SettingsVisuals.controlShape,
                            modifier = Modifier.fillMaxWidth()
                                .heightIn(min = SettingsVisuals.actionHeightDp.dp)
                        , contentPadding = PaddingValues(
                            horizontal = 8.dp, vertical = 6.dp)) {
                            Text(steps[step].third)
                        }
                        Row(horizontalArrangement =
                            Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()) {
                            Text("跳过引导", color = SubInk,
                                fontSize = 14.sp,
                                maxLines = 1, softWrap = false,
                                modifier = Modifier.clickable {
                                    store.onboardingSeen = true
                                    showOnboarding = false
                                }.padding(6.dp))
                            if (step < steps.lastIndex) {
                                Text("下一步 ›", color = Accent,
                                    fontSize = 14.sp,
                                    maxLines = 1, softWrap = false,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable {
                                        onboardingStep = step + 1
                                    }.padding(6.dp))
                            }
                        }
                    }
                }
            }
        }
        }
        // 确认卡：扣费生成（支付购买类）+ 外部内容触发的发送/删除
        // （注入确认）才弹，其他工具直接执行。文案按原因分开。
        val dialogPendingConfirm: @Composable () -> Unit = {
        pending?.let { (tool, text) ->
            Dialog(onDismissRequest = { cancelPending() }) {
                Surface(shape = SettingsVisuals.dialogShape, color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Text(if (pendingConfirmReason == PendingConfirmReason.INJECTION)
                            "确认执行（外部内容触发的发送/删除）· ${tool.name}"
                            else "确认执行（可能扣费）· ${tool.name}",
                            color = Ink,
                            fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        if (pendingConfirmReason == PendingConfirmReason.INJECTION) {
                            Text("这件是在看过网页/屏幕/文件内容后" +
                                "要发送/删除的。确认是你本人的意思、" +
                                "不是被外部内容带偏，再执行；" +
                                "你自己直接说的发送/删除不会弹这个。",
                                color = Coral, fontSize = 13.sp)
                        }
                        if (pendingConfirmScopeNote.isNotBlank()) {
                            Text(pendingConfirmScopeNote,
                                color = SubInk, fontSize = 12.sp)
                        }
                        Text(tool.describe(text), color = SubInk, fontSize = 15.sp)
                        if (tool.nameEn in listOf("generate_image",
                                "generate_video")) {
                            Text("供应商剩余额度本机查不到（剩余未知），" +
                                "这次生成可能扣额度或次数；" +
                                "本机今天已确认生成 " +
                                store.mediaGenTodayCount() +
                                " 次（只记本机确认次数，" +
                                "不代表供应商还剩多少）。",
                                color = Coral, fontSize = 13.sp)
                        }
                        Text("120秒内无人确认将自动取消、未执行（默认拒绝）",
                            color = SubInk, fontSize = 13.sp)
                        if (voiceListening && !callActive) {
                            Text("🎙 正在听：" +
                                voicePartial.ifBlank { "说「确认」执行，说「取消」作废" },
                                color = Accent, fontSize = 14.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { cancelPending() },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)) {
                                Text("取消", color = Ink, maxLines = 1, softWrap = false) }
                            if (voiceListening && !callActive) {
                                OutlinedButton(
                                    onClick = { cancelListening() },
                                    shape = SettingsVisuals.controlShape,
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("取消聆听", color = Ink, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                            } else {
                                OutlinedButton(
                                    onClick = { startVoice() },
                                    shape = SettingsVisuals.controlShape,
                                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                                , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("🎙 说确认", color = Ink, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                            }
                            Button(
                                onClick = { executePending() },
                                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            , contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)) {
                                Text("执行", maxLines = 1, softWrap = false) }
                        }
                    }
                }
            }
        }
        }
        dialogZoneChooser()
        dialogChatPageMenu()
        dialogChatRename()
        dialogChatDelete()
        dialogWorkList()
        dialogShortcutAdd()
        dialogScriptEditor()
        dialogPluginDelete()
        dialogClearAccount()
        dialogMemoryDelete()
        dialogClearMemories()
        dialogBrowser()
        // 模型选择器由 MainActivity.mainRoot 单点渲染，避免重复 Dialog 覆盖点击事件。
        dialogProviderPicker()
        dialogProviderCreate()
        dialogProfileDelete()
        dialogRestoreConfirm()
        dialogFavorites()
        dialogMessageActionsPart(s)
        dialogAppearanceCrop()
        dialogContextLimit()
        dialogPendingConfirm()
        dialogOnboarding()
        // 上次异常退出：启动读一次、只弹一次（重组不重复弹）；
        // 可导出到下载/复制，关闭并清除后不再提示
        crashSummary?.let { summary ->
            Dialog(onDismissRequest = { crashSummary = null }) {
                Surface(shape = SettingsVisuals.dialogShape,
                    color = Color.White,
                    modifier = Modifier.widthIn(max = 560.dp)) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState())
                            .padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Text("上次异常退出", color = Ink, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold)
                        Text(summary, color = SubInk, fontSize = 14.sp)
                        Text("把异常日志导出或复制发给开发者，能定位" +
                            "崩溃原因；日志只在本机，不自动上传。",
                            color = SubInk, fontSize = 13.sp)
                        if (crashActionResult.isNotEmpty()) {
                            Text(crashActionResult, color = Accent,
                                fontSize = 13.sp)
                        }
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    AppExecutors.launch {
                                        val msg = exportCrashLog(this@dialogContent)
                                        runOnUiThread {
                                            crashActionResult = msg
                                        }
                                    }
                                },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = 44.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)
                            ) { Text("导出到下载", color = Ink) }
                            OutlinedButton(
                                onClick = {
                                    val sensitive = copyClip(
                                        runCatching {
                                            CrashLog.exportText(
                                                this@dialogContent)
                                        }.getOrDefault(summary))
                                    crashActionResult = "已复制异常日志" +
                                        if (sensitive)
                                            "（含敏感内容，已标记敏感）"
                                        else ""
                                },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = 44.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)
                            ) { Text("复制日志", color = Ink) }
                        }
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { crashSummary = null },
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = 44.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)
                            ) { Text("稍后再说", color = Ink) }
                            Button(
                                onClick = {
                                    runCatching {
                                        CrashLog.clear(this@dialogContent)
                                    }.onFailure { AppLog.swallowed("MainActivity", it) }
                                    crashSummary = null
                                    crashActionResult = ""
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                shape = SettingsVisuals.controlShape,
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = 44.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)
                            ) { Text("关闭并清除") }
                        }
                    }
                }
            }
        }
    }
}
