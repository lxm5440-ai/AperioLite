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

// 本文件由 MainActivity.kt 外抽 sidebarContent（同包 internal 扩展函数），逻辑与原成员函数一致，未改行为。
// AppState 及被引用的 MainActivity 私有成员已改 internal 以便同包访问；import 按原文件复制，未用到的仅警告。

// 侧边栏 Column 内容拆三段小函数，顺序不变。
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun MainActivity.sidebarContent(s: MainActivity.AppState) {
    with(s) {
        // 侧边栏：顶部头像入口与新建窗口
        val sidebarTop: @Composable ColumnScope.() -> Unit = {
                // AP1 式顶部头像入口：点头像换头像（走外观选图/裁剪，
                // 与设置→外观的 AI 头像同一张），点名字一带进设备空间。
                // 不再另放设备空间卡，避免同一入口重复两处。
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp))
                        .semantics { contentDescription = "设备空间" }
                        .clickable {
                            settingsSection = "device"; showSettings = true
                            showSidebar = false; peerChat = null
                        }.padding(horizontal = 2.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(68.dp)
                            .semantics { contentDescription = "换头像" }
                            .clickable { pickAppearance("avatar") },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            Modifier.size(64.dp).clip(CircleShape)
                                .background(Brush.linearGradient(listOf(
                                    Color(0xFFD6EBFF),
                                    Color(0xFFFFD9E2))))
                                .border(2.dp,
                                    Color.White.copy(alpha = 0.95f),
                                    CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            val avatarBmp = appearanceImage("avatar")
                            if (avatarBmp != null) {
                                Image(avatarBmp,
                                    contentDescription = "Aperio 头像",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize())
                            } else {
                                Text("☁", color = Accent,
                                    fontSize = 30.sp,
                                    fontWeight = FontWeight.Bold)
                            }
                        }
                        // 右下小徽标：看得出头像能点换图
                        Box(
                            Modifier.align(Alignment.BottomEnd)
                                .size(20.dp).clip(CircleShape)
                                .background(Color.White)
                                .border(1.dp, AccentLight, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("✎", color = Accent, fontSize = 11.sp,
                                fontWeight = FontWeight.Bold)
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        // 全名个性化：手写感斜体 + 蓝粉流光渐变，
                        // 不打包字体文件、不增大包体积；系统无手写体时
                        // 自动回退默认字体，渐变和斜体仍在。
                        Text(
                            "Aperio",
                            maxLines = 1,
                            modifier = Modifier.graphicsLayer {
                                rotationZ = -2f
                            },
                            style = TextStyle(
                                brush = Brush.linearGradient(listOf(
                                    Color(0xFF3E8FD9),
                                    Color(0xFF7A7FE0),
                                    Color(0xFFE87FA8))),
                                fontFamily = FontFamily.Cursive,
                                fontStyle = FontStyle.Italic,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 30.sp,
                                lineHeight = 34.sp,
                                letterSpacing = 1.sp
                            )
                        )
                        Text(
                            if (pcAddress.isBlank())
                                "点击进入设备空间"
                            else "点击进入设备空间 · " + pcAddress,
                            color = SubInk, fontSize = 13.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                    Text("›", color = SubInk, fontSize = 22.sp,
                        modifier = Modifier.padding(horizontal = 6.dp))
                }
                Spacer(Modifier.height(14.dp))
                // 侧边栏只留一个「新建窗口」：点开再选聊天/工作
                Box(
                    Modifier.fillMaxWidth()
                        .shadow(3.dp, RoundedCornerShape(18.dp))
                        .clip(RoundedCornerShape(18.dp))
                        .background(Brush.horizontalGradient(
                            listOf(AccentLight, Accent)))
                        .border(1.dp, Color.White.copy(alpha = 0.9f),
                            RoundedCornerShape(18.dp))
                        .clickable {
                            if (busy || pending != null) {
                                notice = "正忙着，办完再开新窗口"
                            } else showZoneChooser = true
                        }.padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("＋ 新建窗口", color = Color.White, fontSize = 15.sp,
                        fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(14.dp))
        }
        // 侧边栏：收藏/对话/工作/快捷列表
        val sidebarList: @Composable ColumnScope.() -> Unit = {
                // 搜索过滤缓存：以前在 LazyColumn 内容里每次
                // 重组全量扫所有对话正文，打字/滑动都卡
                val chatQuery = chatSearchQuery.trim()
                // 键用身份不用列表 equals：大列表深比较
                // 本身就卡，列表每次变更都换新实例
                val shownPages = remember(chatQuery,
                    System.identityHashCode(chatPages),
                    System.identityHashCode(msgs), currentChatId) {
                    if (chatQuery.isEmpty()) chatPages
                    else chatPages.filter { page ->
                        val pageMsgs = if (page.id == currentChatId)
                            msgs else page.msgs
                        page.displayTitle().contains(chatQuery, true) ||
                            pageMsgs.any {
                                it.text.contains(chatQuery, true) }
                    }
                }
                // 工作页只显前 8 个：remember 缓存，避免每次重组重新 take 生成新列表
                val shownWorkPages = remember(workPages) {
                    workPages.take(8) }
                // 快捷分行 remember 缓存：以前在 LazyColumn
                // 内容里每次重组重新 chunked 生成新列表
                val shortcutRows = remember(shortcuts) {
                    shortcuts.chunked(4) }
                LazyColumn(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                  item(key = "chat_search", contentType = "search") {
                    // 对话搜索：标题和正文一起搜，点结果打开那页
                    OutlinedTextField(chatSearchQuery,
                        { chatSearchQuery = it },
                        label = { Text("搜对话（标题/内容）") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth())
                  }
                  item(key = "favorites_entry", contentType = "entry") {
                    Text("收藏消息（" + favorites.size + "）", color = Ink,
                        fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White.copy(alpha = 0.55f))
                            .clickable {
                                showSidebar = false; showFavorites = true
                            }.padding(horizontal = 12.dp, vertical = 10.dp))
                  }
                  item(key = "chat_head", contentType = "head") {
                    Spacer(Modifier.height(6.dp))
                    Text("对话", color = Ink, fontSize = 16.sp,
                        fontWeight = FontWeight.Bold)
                  }
                  if (shownPages.isEmpty()) {
                    item(key = "chat_empty", contentType = "empty") { Text(if (chatQuery.isEmpty()) "还没有对话"
                        else "没搜到含「" + chatQuery + "」的对话",
                        color = SubInk, fontSize = 13.sp) }
                  } else {
                    items(shownPages, key = { it.id },
                        contentType = { "page_item" }) { page ->
                            val isCurrent = page.id == currentChatId
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (isCurrent)
                                            AccentLight.copy(alpha = 0.55f)
                                        else Color.White.copy(alpha = 0.55f))
                                    .combinedClickable(
                                        onClick = { openChatPage(page) },
                                        onLongClick = { chatPageMenu = page }
                                    ).padding(horizontal = 12.dp,
                                        vertical = 8.dp),
                                verticalArrangement =
                                    Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment =
                                        Alignment.CenterVertically
                                ) {
                                    Text(page.displayTitle(), color = Ink,
                                        fontSize = 14.sp, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f))
                                    if (isCurrent) Text("当前",
                                        color = Accent, fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1, softWrap = false)
                                }
                                Text(run {
                                    if (chatQuery.isEmpty())
                                        page.firstLine()
                                            .ifBlank { "还没有内容" }
                                    else {
                                        val pageMsgs =
                                            if (page.id == currentChatId)
                                                msgs else page.msgs
                                        val hit = pageMsgs.firstOrNull {
                                            it.text.contains(
                                                chatQuery, true) }
                                        if (hit == null)
                                            page.firstLine()
                                                .ifBlank { "标题命中" }
                                        else {
                                            val flat = hit.text.replace(
                                                cachedRegexMainActivity6, " ")
                                            val at = flat.indexOf(
                                                chatQuery, ignoreCase = true)
                                            val from = (at - 12)
                                                .coerceAtLeast(0)
                                            (if (from > 0) "…" else "") +
                                                flat.substring(from)
                                                    .take(48)
                                        }
                                    }
                                },
                                    color = SubInk, fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                Text(chatTimeText(page.updatedAt),
                                    color = SubInk, fontSize = 11.sp,
                                    maxLines = 1)
                            }
                    }
                  }
                  item(key = "work_head", contentType = "head") {
                    Spacer(Modifier.height(6.dp))
                    Text("工作页", color = Ink, fontSize = 16.sp,
                        fontWeight = FontWeight.Bold)
                  }
                  if (workPages.isEmpty()) {
                    item(key = "work_empty", contentType = "empty") {
                        Text("还没有工作页，点上面「＋ 新建窗口」选工作",
                            color = SubInk, fontSize = 13.sp)
                    }
                  } else {
                    items(shownWorkPages, key = { it.id },
                        contentType = { "work_page_item" }) { page ->
                            Text(page.title, color = Ink, fontSize = 14.sp,
                                maxLines = 1,
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color.White.copy(alpha = 0.55f))
                                    .clickable {
                                        zone = MainZone.WORK; openWorkId = page.id
                                        showSettings = false; showSidebar = false
                                        showZoneChooser = false
                                    }.padding(horizontal = 12.dp, vertical = 8.dp))
                    }
                  }
                  if (workPages.size > 8) {
                    item(key = "work_all", contentType = "entry") {
                        Text("查看全部工作页（" + workPages.size + "）›",
                            color = Accent, fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.White.copy(alpha = 0.55f))
                                .clickable {
                                    showSidebar = false
                                    showWorkList = true
                                }.padding(horizontal = 12.dp,
                                    vertical = 10.dp))
                    }
                  }
                  item(key = "shortcut_head", contentType = "head") {
                    Spacer(Modifier.height(6.dp))
                    // 自定义快捷区（AP1 式）：系统入口不放这里，用户自己加
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("快捷", color = Ink, fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f))
                        Text("导入", color = Accent, fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable {
                                runCatching {
                                    shortcutImportLauncher.launch(
                                        arrayOf("*/*"))
                                }.onFailure {
                                    notice = "打不开文件选择器" }
                            }.padding(horizontal = 8.dp, vertical = 6.dp))
                        Text("＋", color = Color.White, fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.size(32.dp).clip(CircleShape)
                                .background(Accent)
                                .clickable {
                                    shortcutEdit = null; shortcutKind = "app"
                                    shortcutTitle = ""; shortcutTarget = ""
                                    shortcutArg = ""; shortcutQuery = ""
                                    showShortcutAdd = true
                                }.padding(top = 3.dp),
                            textAlign = TextAlign.Center)
                    }
                  }
                  if (shortcuts.isEmpty()) {
                    item(key = "shortcut_empty", contentType = "empty") {
                        Text("点 ＋ 添加应用、脚本或命令", color = SubInk,
                            fontSize = 13.sp)
                    }
                  }
                  itemsIndexed(shortcutRows,
                      key = { _, r -> r.first().id },
                      contentType = { _, _ -> "shortcut_row" }) { _, rowItems ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            rowItems.forEach { sc ->
                                Column(
                                    Modifier.weight(1f)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Color.White.copy(alpha = 0.78f))
                                        .border(1.dp, Color.White.copy(alpha = 0.95f),
                                            RoundedCornerShape(16.dp))
                                        .combinedClickable(
                                            onClick = { runShortcut(sc) },
                                            onLongClick = {
                                                shortcutEdit = sc
                                                shortcutKind = sc.kind
                                                shortcutTitle = sc.title
                                                shortcutTarget = sc.target
                                                shortcutArg = sc.arg
                                                shortcutQuery = ""
                                                showShortcutAdd = true
                                            }
                                        ).padding(vertical = 9.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Text(
                                        when (sc.kind) {
                                            "app" -> sc.title.take(1)
                                            "script" -> "▦"
                                            else -> "⌘"
                                        },
                                        color = Ink, fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.size(36.dp)
                                            .clip(CircleShape)
                                            .background(ChipColors[
                                                (sc.id.hashCode() and 3).coerceIn(0, 3)])
                                            .padding(top = 7.dp),
                                        textAlign = TextAlign.Center)
                                    Text(sc.title, color = Ink, fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center)
                                }
                            }
                            repeat(4 - rowItems.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
        }
        // 侧边栏：底部设置行
        val sidebarSettingsRow: @Composable ColumnScope.() -> Unit = {
                Spacer(Modifier.height(12.dp))
                // 设置固定最底部（AP1 式），不随列表滚动
                Row(
                    Modifier.fillMaxWidth()
                        .shadow(3.dp, RoundedCornerShape(18.dp))
                        .clip(RoundedCornerShape(18.dp))
                        .background(Brush.horizontalGradient(
                            listOf(Color.White.copy(alpha = 0.95f),
                                Color(0xFFEAF3FF))))
                        .border(1.dp, Color.White.copy(alpha = 0.95f),
                            RoundedCornerShape(18.dp))
                        .clickable {
                            settingsSection = "settings"; showSettings = true
                            showSidebar = false; peerChat = null
                        }.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    NavBadge("settings")
                    Spacer(Modifier.width(12.dp))
                    Text("设置", color = Ink, fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f))
                    Text("›", color = SubInk, fontSize = 20.sp)
                }
        }
            // 侧边栏顺畅开合：遮罩淡入淡出，面板从左滑入滑出，
            // 不再一开一关硬切（2026-12-16 用户要求补上）
            AnimatedVisibility(
                visible = showSidebar,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(150))
            ) {
                Box(
                    Modifier.fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.35f))
                        .clickable { showSidebar = false }
                )
            }
            AnimatedVisibility(
                visible = showSidebar,
                enter = slideInHorizontally(
                    tween(200, easing = FastOutSlowInEasing)) { -it },
                exit = slideOutHorizontally(
                    tween(170, easing = FastOutSlowInEasing)) { -it }
            ) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.fillMaxHeight().fillMaxWidth(0.84f)
                            .widthIn(max = 340.dp)
                            .background(Brush.verticalGradient(when (theme) {
                            "cream" -> listOf(Color(0xFFFFF6EA), Color(0xFFFFE9B8))
                            "mint" -> listOf(Color(0xFFF2FFF7), Color(0xFFCDEEDD))
                            "pink" -> listOf(Color(0xFFFFF5F8), Color(0xFFFFD9E2))
                            else -> listOf(Cream, SkyBg)
                        }))
                    ) {
                        WallpaperLayer(wallpaperFor("sidebar"), wallpaperBlur,
                            wallpaperDim, Modifier.fillMaxSize())
                    }
                    Column(
                        Modifier.fillMaxHeight().fillMaxWidth(0.84f)
                            .widthIn(max = 340.dp)
                            .pointerInput(Unit) { detectTapGestures { } }
                            .padding(horizontal = 20.dp, vertical = 18.dp)
                    ) {
                        sidebarTop()
                        sidebarList()
                        sidebarSettingsRow()
                    }
                }
            }
    }
}
