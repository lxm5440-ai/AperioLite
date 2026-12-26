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

// 本文件由 MainActivity.kt 外抽 settingsContent（同包 internal 扩展函数），逻辑与原成员函数一致，未改行为。
// AppState 及被引用的 MainActivity 私有成员已改 internal 以便同包访问；import 按原文件复制，未用到的仅警告。

// 设置页按分区拆小函数（ColumnScope），模型区再按卡拆；
// settingsMid(this, s) 仍在原位置调用（应用接入之后、日志之前；this 为 ColumnScope）。
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun MainActivity.settingsContent(s: MainActivity.AppState) {
    with(s) {
        // 设置标题与返回
        val settingsHeader: @Composable ColumnScope.() -> Unit = {
                        // 设置列表式：主标题大气简洁，子页顶部清爽返回
                        if (settingsSection != "settings") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { settingsSection = "settings" }
                                    .padding(end = 8.dp, top = 4.dp, bottom = 4.dp)
                            ) {
                                Text("‹ 设置", color = Accent, fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(2.dp))
                        }
                        Text(
                            when (settingsSection) {
                                "model" -> "模型配置"
                                "permissions" -> "权限管理"
                                "terminal" -> "手机终端"
                                "device" -> "设备空间"
                                "scripts" -> "脚本与包"
                                "widget" -> "桌面小组件"
                                "appaccess" -> "应用接入"
                                "appearance" -> "外观"
                                "general" -> "通用"
                                "memory" -> "记忆"
                                "account" -> "连接器"
                                "backup" -> "备份"
                                "log" -> "日志"
                                "about" -> "关于"
                                else -> "设置"
                            },
                            color = Ink,
                            fontSize = if (settingsSection == "settings") 26.sp else 22.sp,
                            fontWeight = FontWeight.Bold)
        }
        // 设置列表
        val settingsList: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "settings") {
                            listOf(
                                "常用" to listOf(
                                    // 模型配置/设备空间也进设置列表，
                                    // 不只靠顶部胶囊/侧边栏头像找
                                    Triple("model", "模型配置",
                                        if (useLocal) "本地模型"
                                        else model.ifBlank { "未填模型" }),
                                    Triple("device", "设备空间", ""),
                                    Triple("appearance", "外观", if (listOf("all", "chat", "sidebar", "settings", "avatar", "userAvatar")
                                        .any { store.appearanceFile(it) != null }) "自定义" else when (theme) { "cream" -> "奶油"; "mint" -> "薄荷"; "pink" -> "粉"; else -> "浅蓝" }),
                                    Triple("general", "通用", ""),
                                    Triple("memory", "记忆",
                                        if (autoMemoryOn) "开" else "关"),
                                    Triple("permissions", "权限", "")
                                ),
                                // 低频收深处：默认收起，点展开才
                                // 显示，入口一个不删、状态记住
                                "低频" to listOf(
                                    Triple("appaccess", "应用接入",
                                        connectedApps.size.toString() + " 个"),
                                    Triple("terminal", "手机终端",
                                        if (terminalMode == "termux") "Termux" else "内置"),
                                    Triple("scripts", "脚本与包", ""),
                                    Triple("widget", "桌面小组件",
                                        shortcuts.size.toString() + " 个快捷")
                                ),
                                "账号与连接器" to listOf(
                                    Triple("account", "账号与连接器", "GitHub / MCP"),
                                    Triple("backup", "备份", "")
                                ),
                                "其他" to listOf(
                                    Triple("log", "日志", ""),
                                    Triple("about", "关于", appVersionText(this@settingsContent))
                                )
                            ).forEach { (group, rows) ->
                              androidx.compose.runtime.key(group) {
                                // 分组可收缩：常用/账号默认展开，
                                // 低频/其他默认收起，状态记住
                                var groupExpanded by remember(group) {
                                    mutableStateOf(store.sectionExpanded(
                                        "settings_group_" + group,
                                        group != "其他" && group != "低频"))
                                }
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(999.dp))
                                        .clickable {
                                            groupExpanded = !groupExpanded
                                            store.setSectionExpanded(
                                                "settings_group_" + group,
                                                groupExpanded)
                                        }
                                        .padding(horizontal = 6.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(group, color = SubInk, fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f))
                                    Text(if (groupExpanded) "收起 ⌄" else "展开 ›",
                                        color = Accent, fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                }
                                AnimatedVisibility(
                                    visible = groupExpanded,
                                    enter = expandVertically() + fadeIn(),
                                    exit = shrinkVertically() + fadeOut()
                                ) {
                                Column(
                                    Modifier.fillMaxWidth()
                                        .settingsSurface()
                                ) {
                                    rows.forEachIndexed { idx, (id, label, value) ->
                                        if (idx > 0) Box(
                                            Modifier.fillMaxWidth()
                                                .padding(start = 60.dp, end = 14.dp)
                                                .height(0.8.dp)
                                                .background(SettingsVisuals.dividerColor))
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .clickable { settingsSection = id }
                                                .padding(horizontal = 14.dp,
                                                    vertical = 13.dp),
                                            verticalAlignment =
                                                Alignment.CenterVertically
                                        ) {
                                            NavBadge(id)
                                            Spacer(Modifier.width(12.dp))
                                            Text(label, color = Ink, fontSize = 15.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f))
                                            if (value.isNotEmpty()) {
                                                Text(value, color = SubInk,
                                                    fontSize = 13.sp,
                                                    maxLines = 1,
                                                    softWrap = false)
                                                Spacer(Modifier.width(6.dp))
                                            }
                                            Text("›", color = SubInk, fontSize = 20.sp)
                                        }
                                    }
                                }
                                }
                              }
                            }
                        }
        }
        // 模型区主页：当前摘要 + 供应商窗口入口（窗口本体在
        // modelProviderWindows / modelProviderWindowDialog 独立函数）
        val settingsModelProfiles: @Composable ColumnScope.() -> Unit = {
            modelProviderWindows(s)
        }
        // 模型区：参数编辑窗口表单（紧凑：先拉模型列表选模型，再检测能力）
        val settingsModelCurrent: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "model") {
                        Column(verticalArrangement =
                            Arrangement.spacedBy(6.dp)) {
                        CompactModelField("接口地址（OpenAI 兼容）", base,
                            { base = it; cancelModelListFetch(); stopModelAvailCheck()
                                modelList = emptyList()
                                modelContexts = emptyMap()
                                showModelListWindow = false
                                modelAvail = emptyMap()
                                modelTestResult = "" },
                            placeholder = "https://…")
                        CompactModelField("API 密钥（加密存）", key,
                            { key = it; cancelModelListFetch(); stopModelAvailCheck()
                                modelList = emptyList()
                                modelContexts = emptyMap()
                                showModelListWindow = false
                                modelAvail = emptyMap()
                                modelTestResult = "" },
                            password = true,
                            placeholder = "填好密钥先拉模型列表",
                            secretName = "API 密钥",
                            onNotice = { notice = it })
                        // 顺序：①拉列表选模型 ②检测能力，不要反过来
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    if (modelListBusy) {
                                        cancelModelListFetch()
                                        modelTestResult = "已停止拉取模型列表"
                                    } else {
                                        showModelListWindow = true
                                        if (modelList.isEmpty())
                                            fetchModelList()
                                    }
                                },
                                enabled = true,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Accent),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = 36.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(if (modelListBusy) "停止拉取"
                                    else if (modelList.isNotEmpty())
                                        "① 选择模型"
                                    else "① 拉取模型列表",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = {
                                    if (modelTestBusyId.isNotEmpty())
                                        stopModelTest()
                                    else testModelConfig()
                                },
                                enabled = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = 36.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(if (modelTestBusyId.isNotEmpty())
                                    "停止检测" else "② 检测能力",
                                    color = Accent, fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1)
                            }
                        }
                        // 状态条：拉取/检测结果或下一步提示
                        run {
                            val cur = profiles.firstOrNull {
                                it.id == currentProfileId }
                            val testing = modelTestBusyId ==
                                currentProfileId
                            val state = if (testing) "testing"
                                else cur?.testState ?: ""
                            val bannerText = when {
                                testing -> "● 检测中…正在逐项实测"
                                modelTestResult.isNotEmpty() ->
                                    modelTestResult
                                state == "ok" -> "✓ 成功 · " +
                                    java.text.SimpleDateFormat(
                                        "M月d日 HH:mm:ss",
                                        java.util.Locale.CHINA).format(
                                        java.util.Date(cur!!.testAt)) +
                                    if (cur.testMsg.isNotEmpty())
                                        "：" + cur.testMsg else ""
                                state == "fail" -> "✕ 失败 · " +
                                    java.text.SimpleDateFormat(
                                        "M月d日 HH:mm:ss",
                                        java.util.Locale.CHINA).format(
                                        java.util.Date(cur!!.testAt)) +
                                    if (cur.testMsg.isNotEmpty())
                                        "：" + cur.testMsg else ""
                                else -> "先点①拉列表选模型，再点②检测能力"
                            }
                            val bannerColor = when {
                                bannerText.startsWith("✓") ->
                                    Color(0xFF1E9E57)
                                bannerText.startsWith("✕") ||
                                    bannerText.startsWith("失败") ->
                                    Color(0xFFD93A2B)
                                testing || modelListBusy -> Accent
                                else -> SubInk
                            }
                            Box(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        bannerColor.copy(alpha = 0.12f))
                                    .border(1.dp,
                                        bannerColor.copy(alpha = 0.55f),
                                        RoundedCornerShape(12.dp))
                                    .padding(horizontal = 10.dp,
                                        vertical = 7.dp)
                            ) {
                                Text(bannerText, color = bannerColor,
                                    fontSize = 13.sp, maxLines = 3,
                                    fontWeight = FontWeight.Bold)
                            }
                        }
                        // 已拉取时参数页只留一行入口，列表在弹窗里选
                        if (modelList.isNotEmpty() &&
                            !showModelListWindow) {
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.White.copy(
                                        alpha = 0.85f))
                                    .border(1.dp, AccentLight,
                                        RoundedCornerShape(12.dp))
                                    .clickable {
                                        showModelListWindow = true
                                    }
                                    .padding(horizontal = 10.dp,
                                        vertical = 8.dp),
                                verticalAlignment =
                                    Alignment.CenterVertically
                            ) {
                                Text("已拉取 " + modelList.size +
                                    " 个模型 · 能用 " +
                                    modelList.count {
                                        modelAvail[it.first] == "ok" } +
                                    " 个",
                                    color = Ink, fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f))
                                Text("选择模型 ›", color = Accent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1, softWrap = false)
                            }
                        }
                        if (showModelListWindow) {
                            ModelGlassWindow(
                                title = "选择模型",
                                subtitle = if (modelList.isEmpty())
                                    "拉取中…" else
                                    "点一个选好关闭 · 共 " +
                                        modelList.size + " 个",
                                onClose = {
                                    showModelListWindow = false
                                }
                            ) {
                                if (modelListBusy) {
                                    Text("正在拉取模型列表…",
                                        color = Accent, fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold)
                                } else if (modelList.isEmpty()) {
                                    Text(modelTestResult.ifEmpty {
                                        "还没拉到模型" },
                                        color = SubInk, fontSize = 13.sp)
                                    Button(
                                        onClick = { fetchModelList() },
                                        colors = ButtonDefaults
                                            .buttonColors(
                                                containerColor = Accent),
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .heightIn(min = 42.dp)
                                    ) {
                                        Text("重新拉取",
                                            fontWeight = FontWeight.Bold)
                                    }
                                } else {
                            CompactModelField("搜模型", modelListQuery,
                                { modelListQuery = it },
                                placeholder = "输入关键字过滤")
                            val okCount = modelList.count {
                                modelAvail[it.first] == "ok" }
                            Row(
                                verticalAlignment =
                                    Alignment.CenterVertically,
                                horizontalArrangement =
                                    Arrangement.spacedBy(6.dp)
                            ) {
                                listOf(true to "只看能用",
                                    false to "全部")
                                    .forEach { (only, label) ->
                                        val sel =
                                            modelAvailOnlyUsable == only
                                        Box(
                                            Modifier.clip(
                                                RoundedCornerShape(999.dp))
                                                .background(if (sel) Accent
                                                    else Color.White.copy(
                                                        alpha = 0.85f))
                                                .clickable {
                                                    modelAvailOnlyUsable =
                                                        only
                                                }
                                                .padding(horizontal = 8.dp,
                                                    vertical = 4.dp)
                                        ) {
                                            Text(label + if (only)
                                                " " + okCount
                                                else " " + modelList.size,
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                                color = if (sel)
                                                    Color.White else Ink)
                                        }
                                    }
                                Text(
                                    if (modelAvailBusy)
                                        "检测中 " + modelAvailDone +
                                            "/" + modelAvailTotal
                                    else "能用 " + okCount + " 个",
                                    color = SubInk, fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f))
                                if (modelAvailBusy) {
                                    Text("停止检测", color = Accent,
                                        fontSize = 12.sp,
                                        maxLines = 1, softWrap = false,
                                        modifier = Modifier.clickable {
                                            stopModelAvailCheck()
                                        }.padding(4.dp))
                                }
                            }
                            // 过滤+封顶 remember 缓存，键用身份
                            // 不用列表深比较（同侧边栏规矩）
                            val shownModels = remember(
                                System.identityHashCode(modelList),
                                modelListQuery,
                                System.identityHashCode(modelAvail),
                                modelAvailOnlyUsable, model) {
                                modelList.filter {
                                (id, name) ->
                                val verdict = modelAvail[id]
                                    ?: "checking"
                                val usable = verdict == "ok" ||
                                    verdict == "checking" || model == id
                                (modelListQuery.isBlank() ||
                                    id.contains(modelListQuery, true) ||
                                    name.contains(modelListQuery,
                                        true)) &&
                                    (!modelAvailOnlyUsable || usable)
                                }.take(40) }
                            if (shownModels.size >= 40) {
                                Text("只显示前 40 个，搜索缩小范围",
                                    color = SubInk, fontSize = 12.sp)
                            }
                            Column(
                                Modifier.fillMaxWidth(),
                                verticalArrangement =
                                    Arrangement.spacedBy(5.dp)
                            ) {
                                shownModels.forEach { (id, name) ->
                                    val verdict = modelAvail[id]
                                        ?: "checking"
                                    val badge = when {
                                        verdict == "ok" ->
                                            "✓ 能用" to Color(0xFF1E9E57)
                                        verdict.startsWith("needkey") ->
                                            "需密钥" to Color(0xFFD9822B)
                                        verdict.startsWith("fail") ->
                                            "✕ 不可用" to
                                                Color(0xFFD93A2B)
                                        else -> "检测中…" to Accent
                                    }
                                    val reason = verdict
                                        .substringAfter(":", "")
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .settingsSurface(surfaceColor =
                                                if (model == id)
                                                    Color(0xFFF1F4F8)
                                                else Color.White)
                                            .clickable {
                                                model = id
                                                showModelListWindow = false
                                                modelTestResult = ""
                                                notice = when {
                                                    verdict == "ok" ->
                                                        "已选 " + id + "，点②检测能力"
                                                    verdict.startsWith("needkey") ->
                                                        "已选 " + id + "，但需密钥"
                                                    verdict.startsWith("fail") ->
                                                        "已选 " + id + "，但不可用：" + reason
                                                    else -> "已选 " + id + "，等检测结果"
                                                }
                                            }
                                            .padding(horizontal = 8.dp,
                                                vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Text(id, color = Ink,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f))
                                        Text(badge.first,
                                            color = badge.second,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier
                                                .border(1.dp,
                                                    badge.second.copy(alpha = 0.45f),
                                                    RoundedCornerShape(999.dp))
                                                .padding(horizontal = 6.dp,
                                                    vertical = 2.dp))
                                        ModelToolSupport.guessBadges(base, id)
                                            .take(4).forEach { (label, state) ->
                                                val chipColor = when (state) {
                                                    ModelCapabilities.YES -> Color(0xFF1E9E57)
                                                    ModelCapabilities.NO -> Color(0xFFD93A2B)
                                                    ModelCapabilities.PARTIAL -> Color(0xFFD9822B)
                                                    else -> SubInk
                                                }
                                                Box(
                                                    Modifier.clip(RoundedCornerShape(999.dp))
                                                        .background(chipColor.copy(alpha = 0.09f))
                                                        .border(1.dp,
                                                            chipColor.copy(alpha = 0.35f),
                                                            RoundedCornerShape(999.dp))
                                                        .padding(horizontal = 5.dp,
                                                            vertical = 2.dp)
                                                ) {
                                                    Text(label + ModelCapabilities.mark(state),
                                                        color = chipColor,
                                                        fontSize = 9.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        maxLines = 1,
                                                        softWrap = false)
                                                }
                                            }
                                    }
                                }
                                if (shownModels.isEmpty()) {
                                    Text(when {
                                        modelAvailBusy ->
                                            "正在检测能用的模型…"
                                        modelListQuery.isNotBlank() ->
                                            "没搜到这个模型"
                                        modelAvailOnlyUsable ->
                                            "没有能用的模型，点「全部」看原因"
                                        else -> "没搜到这个模型"
                                    }, color = SubInk, fontSize = 12.sp)
                                }
                            }
                                    OutlinedButton(
                                        onClick = { fetchModelList() },
                                        enabled = !modelListBusy,
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.fillMaxWidth()
                                            .heightIn(min = 40.dp)
                                    ) {
                                        Text("重新拉取模型列表",
                                            color = Accent,
                                            fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            CompactModelField("模型（真实 ID）", model,
                                { model = it; modelTestResult = "" },
                                modifier = Modifier.weight(1.3f),
                                placeholder = "从上面列表点选")
                            CompactModelField("配置名称", profileName,
                                { profileName = it },
                                modifier = Modifier.weight(1f))
                        }
                        // 当前模型能力：实测优先，没测显示预计
                        run {
                            val savedProf = profiles.firstOrNull {
                                it.id == currentProfileId }
                            val caps = savedProf?.caps
                            if (caps != null && caps.checked &&
                                savedProf.model == model.trim()) {
                                CapabilityChips(caps.badges(),
                                    prefix = "实测")
                                val extra = listOfNotNull(
                                    if (caps.contextTokens > 0)
                                        "上下文 " + ModelCapabilities
                                            .contextText(
                                                caps.contextTokens)
                                    else "上下文 接口没给",
                                    caps.note.ifEmpty { null }
                                ).joinToString(" · ")
                                if (extra.isNotEmpty()) {
                                    Text(extra, color = SubInk,
                                        fontSize = 11.sp, maxLines = 2)
                                }
                            } else {
                                CapabilityChips(
                                    ModelToolSupport.guessBadges(
                                        base, model),
                                    prefix = "预计")
                                val listCtx =
                                    modelContexts[model.trim()] ?: 0L
                                Text((if (listCtx > 0)
                                    "上下文 " + ModelCapabilities
                                        .contextText(listCtx) + " · "
                                    else "上下文 接口没给 · ") +
                                    "✓支持 ✕不支持 ?看不出来，" +
                                    "点②检测能力实测为准",
                                    color = SubInk, fontSize = 11.sp)
                            }
                        }
                        Text(
                            // 已配 toolcall 时自动配对：一眼看清谁聊天、
                            // 谁选工具，不用手动切换
                            com.xlm.aperiolite.core.AiCore.resolveToolRoute(store)?.statusText()
                                ?: when (store.modelToolVerdict()) {
                                    ModelToolSupport.Verdict.SUPPORTED ->
                                        "工具调用：自动开（实测/判断支持）"
                                    ModelToolSupport.Verdict.UNSUPPORTED ->
                                        "工具调用：自动关（纯聊天，直达工具照常用；" +
                                            "再配一份 ScaleDown toolcall 就能自动选工具）"
                                    ModelToolSupport.Verdict.UNKNOWN ->
                                        "工具调用：自动判断（先试，不支持会自动关）"
                                },
                            color = SubInk, fontSize = 11.sp
                        )
                        CompactModelField("通话模型（可空）", voiceModel,
                            { voiceModel = it },
                            placeholder = "实时通话自选，可空")
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                val url = ModelPresets.all.firstOrNull {
                                    it.keyUrl.isNotEmpty() &&
                                        normalizeModelBaseUrl(base) ==
                                            normalizeModelBaseUrl(it.baseUrl)
                                }?.keyUrl ?: ""
                                if (url.isEmpty()) {
                                    notice = "这个接口没有官方密钥页，手动填密钥"
                                } else if (!openCustomTab(url)) {
                                    browserUrl = url
                                }
                            }, shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = 36.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 2.dp)) {
                                Text("网页拿密钥", color = Accent,
                                    fontSize = 13.sp)
                            }
                            OutlinedButton(onClick = {
                                val url = ModelPresets.all.firstOrNull {
                                    it.keyUrl.isNotEmpty() &&
                                        normalizeModelBaseUrl(base) ==
                                            normalizeModelBaseUrl(it.baseUrl)
                                }?.keyUrl ?: ""
                                if (url.isEmpty()) {
                                    notice = "这个接口没有官方密钥页，手动填密钥"
                                } else browserUrl = url
                            }, shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f)
                                    .heightIn(min = 36.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 2.dp)) {
                                Text("内置浏览器", color = Accent,
                                    fontSize = 13.sp)
                            }
                        }
                        }
                        }
        }
        // 模型区：本地模型窗口内容（标题/副标题在窗口头）
        val settingsModelLocal: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "model") {
                        Column(verticalArrangement =
                            Arrangement.spacedBy(6.dp)) {
                        val tick = localTick
                        LocalModels.catalog.forEach { info ->
                            val f = LocalModels.file(this@settingsContent, info)
                            val has = tick >= 0 && LocalModels.downloaded(
                                this@settingsContent, info)
                            val selected = useLocal &&
                                store.localModelPath == f.absolutePath
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .settingsSurface(surfaceColor =
                                        if (selected) Color(0xFFD6EBFF)
                                        else Color.White.copy(alpha = 0.72f))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(info.name +
                                        if (selected) " · 已选用" else "",
                                        color = Ink, fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                    Text(info.note + " · " +
                                        LocalModels.sizeText(info.sizeBytes) +
                                        if (has) " · 已下载" else "",
                                        color = SubInk, fontSize = 12.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis)
                                }
                                if (localBusyId == info.id) {
                                    Text("下载中 " + localProgress + "%",
                                        color = Accent, fontSize = 13.sp,
                                        maxLines = 1, softWrap = false)
                                    Text("停止", color = Coral,
                                        fontSize = 13.sp,
                                        modifier = Modifier.clickable {
                                            localDownloadGen++
                                            localBusyId = ""
                                            notice = "已停止等待下载" +
                                                "（后台可能继续，下完不自动选用）"
                                        }.padding(8.dp))
                                } else if (!has) {
                                    Text("下载", color = Accent, fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            if (localBusyId.isNotEmpty()) {
                                                notice = "正下载着，等下完"
                                            } else {
                                                localBusyId = info.id
                                                localProgress = 0
                                                val dlGen = ++localDownloadGen
                                                LocalModels.download(
                                                    this@settingsContent, info,
                                                    onProgress = { pct ->
                                                        runOnUiThread {
                                                            if (dlGen ==
                                                                localDownloadGen)
                                                                localProgress = pct
                                                        }
                                                    },
                                                    onDone = { r ->
                                                        runOnUiThread {
                                                            if (dlGen !=
                                                                localDownloadGen) {
                                                                localTick++
                                                                return@runOnUiThread
                                                            }
                                                            localBusyId = ""
                                                            localTick++
                                                            notice = if (r == "成功")
                                                                "已下载「" + info.name +
                                                                    "」，点选用就能用"
                                                            else r
                                                        }
                                                    })
                                            }
                                        }.padding(8.dp))
                                } else {
                                    if (!selected) {
                                        Text("选用", color = Accent,
                                            fontSize = 14.sp,
                                            modifier = Modifier.clickable {
                                                if (busy) {
                                                    notice = "正忙着，先点停止再换模型"
                                                } else {
                                                    store.useLocalModel = true
                                                    store.localModelPath =
                                                        f.absolutePath
                                                    store.localModelName = info.name
                                                    useLocal = true
                                                    localName = info.name
                                                    notice = "已选用本地模型「" +
                                                        info.name + "」"
                                                }
                                            }.padding(8.dp))
                                    }
                                    Text("删除", color = Coral, fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            if (busy) {
                                                notice = "正忙着，先点停止再删模型"
                                            } else {
                                                if (selected) {
                                                    store.useLocalModel = false
                                                    useLocal = false
                                                    LocalEngine.unload()
                                                }
                                                f.delete(); localTick++
                                                notice = "已删除「" + info.name + "」"
                                            }
                                        }.padding(8.dp))
                                }
                            }
                        }
                        LocalModels.imported(this@settingsContent).forEach { f ->
                            val selected = useLocal &&
                                store.localModelPath == f.absolutePath
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .settingsSurface(surfaceColor =
                                        if (selected) Color(0xFFD6EBFF)
                                        else Color.White.copy(alpha = 0.72f))
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(f.name +
                                        if (selected) " · 已选用" else "",
                                        color = Ink, fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                    Text("导入 · " +
                                        LocalModels.sizeText(f.length()),
                                        color = SubInk, fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                }
                                if (!selected) {
                                    Text("选用", color = Accent, fontSize = 14.sp,
                                        modifier = Modifier.clickable {
                                            if (busy) {
                                                notice = "正忙着，先点停止再换模型"
                                            } else {
                                                store.useLocalModel = true
                                                store.localModelPath =
                                                    f.absolutePath
                                                store.localModelName = f.name
                                                useLocal = true
                                                localName = f.name
                                                notice = "已选用本地模型"
                                            }
                                        }.padding(8.dp))
                                }
                                Text("删除", color = Coral, fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        if (busy) {
                                            notice = "正忙着，先点停止再删模型"
                                        } else {
                                            if (selected) {
                                                store.useLocalModel = false
                                                useLocal = false
                                                LocalEngine.unload()
                                            }
                                            f.delete(); localTick++
                                            notice = "已删除导入模型"
                                        }
                                    }.padding(8.dp))
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    localModelImportLauncher.launch(arrayOf("*/*"))
                                }.onFailure { notice = "打不开文件选择器" }
                            },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("导入本地模型文件（GGUF）", color = Ink) }
                        }
                        }
        }
        // 外观分区
        val settingsAppearance: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "appearance") {
                        SectionCard("外观", "",
                            listOf(Color.White.copy(alpha = 0.92f), Color(0xFFFFF0C9))) {
                        // 光点默认与应用主题共用，也支持独立覆盖配色。
                        var dotUseAppTheme by remember {
                            mutableStateOf(store.dotUseAppTheme)
                        }
                        var dotTint by remember {
                            mutableStateOf(store.dotTint)
                        }
                        var dotCustomColor by remember {
                            mutableStateOf(store.dotCustomColor)
                        }
                        var dotAccentColor by remember {
                            mutableStateOf(store.dotAccentColor)
                        }
                        var dotSize by remember {
                            mutableFloatStateOf(store.dotSize.toFloat())
                        }
                        var dotOpacity by remember {
                            mutableFloatStateOf(store.dotOpacity)
                        }
                        var dotStyle by remember {
                            mutableStateOf(store.dotStyle)
                        }
                        var dotImageShape by remember {
                            mutableStateOf(store.dotImageShape)
                        }
                        var dotImageRing by remember {
                            mutableStateOf(store.dotImageRing)
                        }
                        var bubbleStyle by remember {
                            mutableStateOf(store.bubbleStyle)
                        }
                        var bubbleOpacity by remember {
                            mutableStateOf(store.bubbleOpacity)
                        }
                        var userBubbleColor by remember {
                            mutableStateOf(store.userBubbleColor)
                        }
                        var aiBubbleColor by remember {
                            mutableStateOf(store.aiBubbleColor)
                        }
                        var bubbleTextMode by remember {
                            mutableStateOf(store.bubbleTextMode)
                        }
                        var bubbleTextColor by remember {
                            mutableStateOf(store.bubbleTextColor)
                        }
                        var bubbleBorderEnabled by remember {
                            mutableStateOf(store.bubbleBorderEnabled)
                        }
                        var blurTarget by remember { mutableStateOf("chat") }
                        val customOrbBmp = remember(appearanceTick) {
                            appearanceBitmap("orb")
                        }
                        var dotGlow by remember { mutableFloatStateOf(store.dotGlow) }
                        var dotMotion by remember { mutableFloatStateOf(store.dotMotion) }
                        var dotCoreScale by remember { mutableFloatStateOf(store.dotCoreScale) }
                        val orbSliderColors = SliderDefaults.colors(
                            thumbColor = Accent,
                            activeTrackColor = Accent,
                            inactiveTrackColor = Accent.copy(alpha = 0.22f)
                        )
                        val previewTintInt = remember(dotUseAppTheme, theme, dotTint, dotCustomColor) {
                            val key = if (dotUseAppTheme) theme else dotTint
                            if (key == "custom") {
                                runCatching { android.graphics.Color.parseColor(dotCustomColor) }
                                    .getOrDefault(android.graphics.Color.rgb(64, 160, 255))
                            } else when (key) {
                                "cream", "amber" -> android.graphics.Color.rgb(230, 160, 65)
                                "mint" -> android.graphics.Color.rgb(54, 184, 145)
                                "pink", "rose" -> android.graphics.Color.rgb(235, 105, 157)
                                "violet" -> android.graphics.Color.rgb(150, 116, 235)
                                "ice" -> android.graphics.Color.rgb(125, 220, 245)
                                "indigo" -> android.graphics.Color.rgb(92, 104, 220)
                                "coral" -> android.graphics.Color.rgb(255, 125, 105)
                                "lime" -> android.graphics.Color.rgb(165, 210, 85)
                                "white" -> android.graphics.Color.rgb(235, 242, 255)
                                else -> android.graphics.Color.rgb(64, 160, 255)
                            }
                        }
                        val previewAccentInt = remember(dotAccentColor) {
                            runCatching { android.graphics.Color.parseColor(dotAccentColor) }
                                .getOrDefault(android.graphics.Color.rgb(184, 230, 255))
                        }
                        var appearanceTab by remember { mutableStateOf("theme") }
                        var presetNameInput by remember { mutableStateOf("") }
                        var presetTick by remember { mutableIntStateOf(0) }
                        val savedPresets = remember(presetTick) { store.listAppearancePresets() }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            listOf(
                                "theme" to "主题气泡",
                                "bg" to "背景头像",
                                "orb" to "悬浮光点",
                                "presets" to "我的预设"
                            ).forEach { (tid, tlabel) ->
                                val active = appearanceTab == tid
                                Box(
                                    Modifier.weight(1f)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (active) Accent else Color.White.copy(alpha = 0.9f))
                                        .border(
                                            0.8.dp,
                                            if (active) Accent else SettingsVisuals.borderColor,
                                            RoundedCornerShape(999.dp)
                                        )
                                        .clickable { appearanceTab = tid }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        tlabel,
                                        color = if (active) Color.White else Ink,
                                        fontSize = 12.sp,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }

                        if (appearanceTab == "theme") {
                        Text("主题色", color = SubInk, fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("sky" to "浅蓝", "cream" to "奶油",
                                "mint" to "薄荷", "pink" to "粉").forEach { (id, label) ->
                                Box(
                                    Modifier.weight(1f).clip(RoundedCornerShape(999.dp))
                                        .background(if (theme == id) Accent
                                            else Color.White.copy(alpha = 0.85f))
                                        .clickable {
                                            theme = id; store.theme = id
                                            if (store.dotUseAppTheme)
                                                FloatingDotService.refreshAppearance(
                                                    this@settingsContent)
                                        }
                                        .padding(vertical = 9.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(label, fontSize = 13.sp,
                                        maxLines = 1, softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        color = if (theme == id) Color.White else Ink)
                                }
                            }
                        }
                        // ================= 对话气泡样式与透明度 =================
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color.White.copy(alpha = 0.85f))
                                .border(1.dp, SettingsVisuals.borderColor, RoundedCornerShape(16.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("对话气泡与透明", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text("调低透明度可透出背景图；切换无框或毛玻璃风格不遮挡画面", color = SubInk, fontSize = 11.sp)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                            ) {
                                listOf(
                                    "rounded" to "经典圆角",
                                    "capsule" to "灵动胶囊",
                                    "glass" to "毛玻璃",
                                    "outline" to "极简描边",
                                    "minimal" to "无框悬浮"
                                ).forEach { (bid, blabel) ->
                                    val sel = bubbleStyle == bid
                                    Box(
                                        Modifier.clip(RoundedCornerShape(999.dp))
                                            .background(if (sel) Accent else Color(0xFFF2F5FA))
                                            .clickable {
                                                bubbleStyle = bid
                                                store.bubbleStyle = bid
                                                appearanceTick++
                                            }
                                            .padding(horizontal = 12.dp, vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(blabel, color = if (sel) Color.White else Ink, fontSize = 12.sp, maxLines = 1)
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(0f to "全透明", 0.38f to "轻透", 0.65f to "毛玻璃", 0.92f to "实色").forEach { (ov, olabel) ->
                                    val sel = kotlin.math.abs(bubbleOpacity - ov) < 0.08f
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (sel) Accent else Color(0xFFF2F5FA))
                                            .clickable {
                                                bubbleOpacity = ov
                                                store.bubbleOpacity = ov
                                                appearanceTick++
                                            }
                                            .padding(vertical = 6.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(olabel, color = if (sel) Color.White else Ink, fontSize = 11.sp, maxLines = 1)
                                    }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("透明度", color = Ink, fontSize = 13.sp, modifier = Modifier.widthIn(min = 52.dp))
                                Slider(
                                    value = bubbleOpacity,
                                    onValueChange = {
                                        bubbleOpacity = it
                                        store.bubbleOpacity = it
                                        appearanceTick++
                                    },
                                    valueRange = 0f..1f,
                                    colors = orbSliderColors,
                                    modifier = Modifier.weight(1f)
                                )
                                Text("${(bubbleOpacity * 100).roundToInt()}%", color = SubInk, fontSize = 12.sp,
                                    modifier = Modifier.widthIn(min = 38.dp), textAlign = TextAlign.End)
                            }
                            ColorSpectrumPicker(
                                title = "我的气泡颜色",
                                hexColor = userBubbleColor,
                                accentColor = Accent,
                                inkColor = Ink,
                                subInkColor = SubInk,
                                onColorSelected = { hex ->
                                    userBubbleColor = hex
                                    store.userBubbleColor = hex
                                    appearanceTick++
                                }
                            )
                            ColorSpectrumPicker(
                                title = "AI 气泡颜色",
                                hexColor = aiBubbleColor,
                                accentColor = Accent,
                                inkColor = Ink,
                                subInkColor = SubInk,
                                onColorSelected = { hex ->
                                    aiBubbleColor = hex
                                    store.aiBubbleColor = hex
                                    appearanceTick++
                                }
                            )
                            Text("文字颜色", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(
                                    "auto" to "自动",
                                    "light" to "白字",
                                    "dark" to "黑字",
                                    "custom" to "自选色"
                                ).forEach { (mid, mlabel) ->
                                    val sel = bubbleTextMode == mid
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (sel) Accent else Color(0xFFF2F5FA))
                                            .clickable {
                                                bubbleTextMode = mid
                                                store.bubbleTextMode = mid
                                                appearanceTick++
                                            }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(mlabel, color = if (sel) Color.White else Ink, fontSize = 12.sp, maxLines = 1)
                                    }
                                }
                            }
                            if (bubbleTextMode == "custom") {
                                ColorSpectrumPicker(
                                    title = "自定义文字颜色",
                                    hexColor = bubbleTextColor,
                                    accentColor = Accent,
                                    inkColor = Ink,
                                    subInkColor = SubInk,
                                    onColorSelected = { hex ->
                                        bubbleTextColor = hex
                                        store.bubbleTextColor = hex
                                        appearanceTick++
                                    }
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("显示气泡边框", color = Ink, fontSize = 13.sp)
                                    Text("无框悬浮模式下自动隐藏边框", color = SubInk, fontSize = 11.sp)
                                }
                                CompactSwitch(checked = bubbleBorderEnabled, onCheckedChange = {
                                    bubbleBorderEnabled = it
                                    store.bubbleBorderEnabled = it
                                    appearanceTick++
                                })
                            }
                        }
                        }

                        if (appearanceTab == "bg") {
                        Text("背景图片", color = SubInk, fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("unified" to "统一背景",
                                "separate" to "分别设置").forEach { (id, label) ->
                                Box(
                                    Modifier.weight(1f).clip(RoundedCornerShape(999.dp))
                                        .background(if (wallpaperMode == id) Accent
                                            else Color.White.copy(alpha = 0.85f))
                                        .clickable {
                                            wallpaperMode = id
                                            store.wallpaperMode = id
                                        }.padding(vertical = 9.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(label, fontSize = 13.sp,
                                        maxLines = 1, softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        color = if (wallpaperMode == id)
                                            Color.White else Ink)
                                }
                            }
                        }
                        val wallpaperRows = if (wallpaperMode == "unified")
                            listOf("all" to "全部界面")
                        else listOf("chat" to "对话页", "sidebar" to "侧边栏",
                            "settings" to "设置页")
                        wallpaperRows.forEach { (target, label) ->
                            AppearanceImageRow(label, appearanceBitmap(target),
                                avatar = false,
                                onPick = { pickAppearance(target) },
                                onClear = {
                                    store.clearAppearanceImage(target)
                                    appearanceTick++; notice = "已恢复默认背景"
                                })
                        }
                        AppearanceImageRow("AI 头像", appearanceBitmap("avatar"),
                            avatar = true,
                            onPick = { pickAppearance("avatar") },
                            onClear = {
                                store.clearAppearanceImage("avatar")
                                appearanceTick++; notice = "已恢复默认头像"
                            })
                        AppearanceImageRow("我的头像", appearanceBitmap("userAvatar"),
                            avatar = true,
                            onPick = { pickAppearance("userAvatar") },
                            onClear = {
                                store.clearAppearanceImage("userAvatar")
                                appearanceTick++; notice = "已恢复默认头像"
                            })
                        if (wallpaperMode == "separate") {
                            Text("分别调整各界面模糊与暗度", color = SubInk, fontSize = 12.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("chat" to "对话页", "sidebar" to "侧边栏", "settings" to "设置页").forEach { (tid, tlabel) ->
                                    val sel = blurTarget == tid
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (sel) Accent else Color.White.copy(alpha = 0.85f))
                                            .clickable { blurTarget = tid }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(tlabel, color = if (sel) Color.White else Ink, fontSize = 12.sp, maxLines = 1)
                                    }
                                }
                            }
                        }
                        val shownBlur = if (wallpaperMode == "separate") store.wallpaperBlurFor(blurTarget) else wallpaperBlur
                        val shownDim = if (wallpaperMode == "separate") store.wallpaperDimFor(blurTarget) else wallpaperDim
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("模糊", color = Ink, fontSize = 14.sp,
                                maxLines = 1, softWrap = false, modifier = Modifier.widthIn(min = 48.dp))
                            Slider(value = shownBlur,
                                onValueChange = {
                                    if (wallpaperMode == "separate") {
                                        store.setWallpaperBlurFor(blurTarget, it)
                                        appearanceTick++
                                    } else {
                                        wallpaperBlur = it; store.wallpaperBlur = it
                                    }
                                },
                                valueRange = 0f..24f,
                                colors = orbSliderColors,
                                modifier = Modifier.weight(1f))
                            Text(shownBlur.toInt().toString(),
                                color = SubInk, fontSize = 13.sp,
                                maxLines = 1, softWrap = false, modifier = Modifier.widthIn(min = 28.dp),
                                textAlign = TextAlign.End)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("暗度", color = Ink, fontSize = 14.sp,
                                maxLines = 1, softWrap = false, modifier = Modifier.widthIn(min = 48.dp))
                            Slider(value = shownDim,
                                onValueChange = {
                                    if (wallpaperMode == "separate") {
                                        store.setWallpaperDimFor(blurTarget, it)
                                        appearanceTick++
                                    } else {
                                        wallpaperDim = it; store.wallpaperDim = it
                                    }
                                },
                                valueRange = 0f..0.65f,
                                colors = orbSliderColors,
                                modifier = Modifier.weight(1f))
                            Text((shownDim * 100).toInt().toString() + "%",
                                color = SubInk, fontSize = 13.sp,
                                maxLines = 1, softWrap = false, modifier = Modifier.widthIn(min = 40.dp),
                                textAlign = TextAlign.End)
                        }
                        OutlinedButton(onClick = {
                            store.clearAllAppearanceImages()
                            wallpaperBlur = 0f; store.wallpaperBlur = 0f
                            wallpaperDim = 0.12f; store.wallpaperDim = 0.12f
                            appearanceTick++; notice = "外观已恢复默认"
                        }, shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                            Text("恢复默认外观", color = Ink)
                        }

                        if (appearanceTab == "orb") {
                        var showAdvancedOrb by remember { mutableStateOf(false) }
                        val showOrbEffects = dotStyle != "image" || dotImageRing
                        val cardDivider = Color(0xFFE6ECF4)
                        SectionCard("悬浮光点", "实时预览形态、颜色与光效") {
                            Box(
                                Modifier.fillMaxWidth()
                                    .height(124.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color(0xFF101828))
                                    .border(1.dp, Color(0xFF26334D), RoundedCornerShape(16.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                val previewPx = dotSize.roundToInt().coerceIn(40, 100)
                                AndroidView(
                                    factory = { ctx -> GlassOrbView(ctx) },
                                    update = { orb ->
                                        orb.edgeMode = false
                                        orb.style = dotStyle
                                        orb.tintColor = previewTintInt
                                        orb.accentColor = previewAccentInt
                                        orb.opacity = dotOpacity
                                        orb.glowStrength = dotGlow
                                        orb.motionSpeed = dotMotion
                                        orb.coreScale = dotCoreScale
                                        orb.customImage = customOrbBmp
                                        orb.imageShape = dotImageShape
                                        orb.imageRing = dotImageRing
                                        orb.invalidate()
                                    },
                                    modifier = Modifier.size(previewPx.dp)
                                )
                                Text(
                                    "${dotSize.roundToInt()}dp · ${(dotOpacity * 100).roundToInt()}%",
                                    color = Color.White.copy(alpha = 0.68f),
                                    fontSize = 11.sp,
                                    modifier = Modifier.align(Alignment.BottomCenter)
                                        .padding(bottom = 7.dp)
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                            ) {
                                OrbAppearancePresets.ALL.forEach { preset ->
                                    val swatchColor = remember(preset.tintHex) {
                                        runCatching { Color(android.graphics.Color.parseColor(preset.tintHex)) }
                                            .getOrDefault(Accent)
                                    }
                                    val active = !dotUseAppTheme && dotTint == "custom" &&
                                        dotCustomColor.equals(preset.tintHex, ignoreCase = true)
                                    Row(
                                        Modifier.clip(RoundedCornerShape(999.dp))
                                            .background(if (active) Accent else Color.White.copy(alpha = 0.9f))
                                            .border(0.8.dp, if (active) Accent else SettingsVisuals.borderColor, RoundedCornerShape(999.dp))
                                            .clickable {
                                                dotUseAppTheme = false
                                                dotTint = "custom"
                                                dotCustomColor = preset.tintHex
                                                dotAccentColor = preset.accentHex
                                                dotGlow = preset.glow
                                                dotMotion = preset.motion
                                                dotCoreScale = preset.coreScale
                                                store.dotUseAppTheme = false
                                                store.dotTint = "custom"
                                                store.dotCustomColor = preset.tintHex
                                                store.dotAccentColor = preset.accentHex
                                                store.dotGlow = preset.glow
                                                store.dotMotion = preset.motion
                                                store.dotCoreScale = preset.coreScale
                                                FloatingDotService.refreshAppearance(this@settingsContent)
                                            }
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Box(
                                            Modifier.size(11.dp)
                                                .clip(CircleShape)
                                                .background(swatchColor)
                                                .border(0.8.dp, Color.White.copy(alpha = 0.7f), CircleShape)
                                        )
                                        Text(
                                            preset.label,
                                            color = if (active) Color.White else Ink,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                listOf("halo" to "星环",
                                    "spark" to "星芒",
                                    "core" to "流光",
                                    "image" to "自定义图").forEach { (id, label) ->
                                    Box(Modifier.weight(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (dotStyle == id) Accent
                                            else Color.White.copy(alpha = 0.9f))
                                        .border(0.8.dp, if (dotStyle == id) Accent
                                            else Color(0xFFE4EAF2), RoundedCornerShape(12.dp))
                                        .clickable {
                                            dotStyle = id
                                            store.dotStyle = id
                                            FloatingDotService.refreshAppearance(
                                                this@settingsContent)
                                        }.padding(vertical = 9.dp),
                                        contentAlignment = Alignment.Center) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            FloatingDotStyleGlyph(
                                                id, selected = dotStyle == id
                                            )
                                            Text(label, color = if (dotStyle == id)
                                                Color.White else Ink, fontSize = 11.sp,
                                                maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                            if (dotStyle == "image") {
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xFFF5F7FB))
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = { pickAppearance("orb") },
                                            modifier = Modifier.weight(1f).heightIn(min = 38.dp),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                        ) {
                                            Text(
                                                if (customOrbBmp == null) "选择图片" else "更换图片",
                                                color = Accent,
                                                fontSize = 12.sp
                                            )
                                        }
                                        if (customOrbBmp != null) {
                                            OutlinedButton(
                                                onClick = {
                                                    store.clearAppearanceImage("orb")
                                                    appearanceTick++
                                                    FloatingDotService.refreshAppearance(this@settingsContent)
                                                    notice = "已清除自定义光点图片"
                                                },
                                                modifier = Modifier.heightIn(min = 38.dp),
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                            ) {
                                                Text("清除", color = Coral, fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf("circle" to "圆形", "squircle" to "圆角", "square" to "方形").forEach { (sid, slabel) ->
                                            val sel = dotImageShape == sid
                                            Box(
                                                Modifier.weight(1f)
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(if (sel) Accent else Color.White)
                                                    .border(0.8.dp, if (sel) Accent else SettingsVisuals.borderColor, RoundedCornerShape(999.dp))
                                                    .clickable {
                                                        dotImageShape = sid
                                                        store.dotImageShape = sid
                                                        FloatingDotService.refreshAppearance(this@settingsContent)
                                                    }
                                                    .padding(vertical = 6.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(slabel, color = if (sel) Color.White else Ink, fontSize = 11.sp)
                                            }
                                        }
                                    }
                                    HorizontalDivider(thickness = 0.6.dp, color = cardDivider)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text("外圈光环", color = Ink, fontSize = 13.sp)
                                            Text("关闭后只显示纯净图案", color = SubInk, fontSize = 10.sp)
                                        }
                                        CompactSwitch(checked = dotImageRing, onCheckedChange = {
                                            dotImageRing = it
                                            store.dotImageRing = it
                                            FloatingDotService.refreshAppearance(this@settingsContent)
                                        })
                                    }
                                }
                            }
                            if (showOrbEffects) {
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xFFF5F7FB))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text("跟随应用主题", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                            Text("主题色变化时自动同步到光点", color = SubInk, fontSize = 10.sp)
                                        }
                                        CompactSwitch(
                                            checked = dotUseAppTheme,
                                            onCheckedChange = {
                                                dotUseAppTheme = it
                                                store.dotUseAppTheme = it
                                                FloatingDotService.refreshAppearance(this@settingsContent)
                                            }
                                        )
                                    }
                                    if (!dotUseAppTheme) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .horizontalScroll(rememberScrollState())
                                        ) {
                                            listOf("sky" to "蓝", "violet" to "紫",
                                                "mint" to "绿", "rose" to "粉",
                                                "amber" to "金", "ice" to "冰",
                                                "indigo" to "靛", "coral" to "珊瑚",
                                                "lime" to "青柠", "white" to "银白").forEach { (id, label) ->
                                                Box(Modifier.clip(RoundedCornerShape(999.dp))
                                                    .background(if (dotTint == id) Accent else Color.White)
                                                    .border(0.6.dp, if (dotTint == id) Accent else cardDivider, RoundedCornerShape(999.dp))
                                                    .clickable {
                                                        dotTint = id
                                                        store.dotTint = id
                                                        FloatingDotService.refreshAppearance(this@settingsContent)
                                                    }.padding(horizontal = 10.dp, vertical = 5.dp),
                                                    contentAlignment = Alignment.Center) {
                                                    Text(label, color = if (dotTint == id) Color.White else Ink, fontSize = 11.sp)
                                                }
                                            }
                                        }
                                    }
                                    HorizontalDivider(thickness = 0.6.dp, color = cardDivider)
                                    ColorSpectrumPicker(
                                        title = "光点主色",
                                        hexColor = dotCustomColor,
                                        accentColor = Accent,
                                        inkColor = Ink,
                                        subInkColor = SubInk,
                                        onColorSelected = { hex ->
                                            dotCustomColor = hex
                                            dotTint = "custom"
                                            dotUseAppTheme = false
                                            store.dotCustomColor = hex
                                            store.dotTint = "custom"
                                            store.dotUseAppTheme = false
                                            FloatingDotService.refreshAppearance(this@settingsContent)
                                        }
                                    )
                                    HorizontalDivider(thickness = 0.6.dp, color = cardDivider)
                                    ColorSpectrumPicker(
                                        title = "渐变高光",
                                        hexColor = dotAccentColor,
                                        accentColor = Accent,
                                        inkColor = Ink,
                                        subInkColor = SubInk,
                                        onColorSelected = { hex ->
                                            dotAccentColor = hex
                                            store.dotAccentColor = hex
                                            FloatingDotService.refreshAppearance(this@settingsContent)
                                        }
                                    )
                                }
                            }
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color(0xFFF5F7FB))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("大小", color = Ink, fontSize = 13.sp, modifier = Modifier.width(34.dp))
                                    Slider(
                                        value = dotSize,
                                        onValueChange = {
                                            dotSize = it
                                            store.dotSize = it.roundToInt()
                                            FloatingDotService.refreshAppearance(this@settingsContent)
                                        },
                                        valueRange = 40f..112f,
                                        colors = orbSliderColors,
                                        modifier = Modifier.weight(1f).height(34.dp)
                                    )
                                    Text(
                                        "${dotSize.roundToInt()}dp",
                                        color = SubInk,
                                        fontSize = 11.sp,
                                        modifier = Modifier.width(38.dp),
                                        textAlign = TextAlign.End
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("透明", color = Ink, fontSize = 13.sp, modifier = Modifier.width(34.dp))
                                    Slider(
                                        value = dotOpacity,
                                        onValueChange = {
                                            dotOpacity = it
                                            store.dotOpacity = it
                                            FloatingDotService.refreshAppearance(this@settingsContent)
                                        },
                                        valueRange = 0.55f..1f,
                                        colors = orbSliderColors,
                                        modifier = Modifier.weight(1f).height(34.dp)
                                    )
                                    Text(
                                        "${(dotOpacity * 100).roundToInt()}%",
                                        color = SubInk,
                                        fontSize = 11.sp,
                                        modifier = Modifier.width(38.dp),
                                        textAlign = TextAlign.End
                                    )
                                }
                            }
                            if (showOrbEffects) {
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xFFF5F7FB))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clickable { showAdvancedOrb = !showAdvancedOrb },
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "高级光效",
                                            color = Ink,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            "光晕 ${(dotGlow * 100).roundToInt()}% · 速度 ${(dotMotion * 100).roundToInt()}%",
                                            color = SubInk,
                                            fontSize = 10.sp,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1
                                        )
                                        Text(
                                            if (showAdvancedOrb) "收起 ▴" else "展开 ▾",
                                            color = Accent,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                    AnimatedVisibility(
                                        visible = showAdvancedOrb,
                                        enter = expandVertically() + fadeIn(),
                                        exit = shrinkVertically() + fadeOut()
                                    ) {
                                        Column(
                                            Modifier.fillMaxWidth().padding(top = 4.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            HorizontalDivider(thickness = 0.6.dp, color = cardDivider)
                                            Spacer(Modifier.height(2.dp))
                                            listOf(
                                                Triple("光晕强度", dotGlow, 0f..1f),
                                                Triple("动画速度", dotMotion, 0f..2f),
                                                Triple("核心大小", dotCoreScale, 0.65f..1.35f)
                                            ).forEach { (label, value, range) ->
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Text(label, color = Ink, fontSize = 12.sp, modifier = Modifier.width(58.dp))
                                                    Slider(
                                                        value = value,
                                                        onValueChange = { next ->
                                                            when (label) {
                                                                "光晕强度" -> { dotGlow = next; store.dotGlow = next }
                                                                "动画速度" -> { dotMotion = next; store.dotMotion = next }
                                                                else -> { dotCoreScale = next; store.dotCoreScale = next }
                                                            }
                                                            FloatingDotService.refreshAppearance(this@settingsContent)
                                                        },
                                                        valueRange = range,
                                                        colors = orbSliderColors,
                                                        modifier = Modifier.weight(1f).height(32.dp)
                                                    )
                                                    Text(
                                                        "${(value * 100).roundToInt()}%",
                                                        color = SubInk,
                                                        fontSize = 11.sp,
                                                        modifier = Modifier.width(38.dp),
                                                        textAlign = TextAlign.End
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            TextButton(
                                onClick = {
                                    dotUseAppTheme = true
                                    dotTint = "sky"
                                    dotSize = 68f
                                    dotOpacity = 0.94f
                                    dotStyle = "halo"
                                    dotGlow = 0.72f
                                    dotMotion = 1f
                                    dotCoreScale = 1f
                                    dotAccentColor = "#B8E6FF"
                                    store.dotAccentColor = "#B8E6FF"
                                    store.dotGlow = 0.72f
                                    store.dotMotion = 1f
                                    store.dotCoreScale = 1f
                                    store.dotUseAppTheme = true
                                    store.dotTint = "sky"
                                    store.dotSize = 68
                                    store.dotOpacity = 0.94f
                                    store.dotStyle = "halo"
                                    FloatingDotService.refreshAppearance(this@settingsContent)
                                },
                                modifier = Modifier.fillMaxWidth().height(36.dp),
                                contentPadding = PaddingValues(vertical = 4.dp)
                            ) {
                                Text("恢复光点默认", color = SubInk, fontSize = 12.sp)
                            }
                        }
                        }

                        if (appearanceTab == "presets") {
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color.White.copy(alpha = 0.88f))
                                    .border(1.dp, SettingsVisuals.borderColor, RoundedCornerShape(16.dp))
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text("保存当前整套外观", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text("将当前的主题色、气泡风格与透明度、光点形态与颜色、背景模糊暗度保存为一套方案，随时一键切换。", color = SubInk, fontSize = 11.sp)
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    BasicTextField(
                                        value = presetNameInput,
                                        onValueChange = { presetNameInput = it.take(24) },
                                        singleLine = true,
                                        textStyle = TextStyle(color = Ink, fontSize = 14.sp),
                                        cursorBrush = SolidColor(Accent),
                                        modifier = Modifier.weight(1f)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0xFFF2F5FA))
                                            .padding(horizontal = 10.dp, vertical = 9.dp)
                                    )
                                    OutlinedButton(onClick = {
                                        val nm = presetNameInput.trim()
                                        if (nm.isEmpty()) {
                                            notice = "先输入一个预设名字"
                                        } else if (store.saveAppearancePreset(nm)) {
                                            presetNameInput = ""
                                            presetTick++
                                            notice = "已保存预设「$nm」"
                                        } else {
                                            notice = "保存失败，请重试"
                                        }
                                    }) { Text("保存", color = Accent, fontSize = 12.sp) }
                                }
                                if (savedPresets.isEmpty()) {
                                    Text("还没有保存过自定义预设", color = SubInk, fontSize = 12.sp)
                                } else {
                                    savedPresets.forEach { p ->
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(Color(0xFFF5F7FB))
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(p.name, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                                Text(p.summary, color = SubInk, fontSize = 10.sp)
                                            }
                                            Text(
                                                "应用",
                                                color = Accent,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(Accent.copy(alpha = 0.12f))
                                                    .clickable {
                                                        if (store.applyAppearancePreset(p.name)) {
                                                            theme = store.theme
                                                            dotUseAppTheme = store.dotUseAppTheme
                                                            dotTint = store.dotTint
                                                            dotCustomColor = store.dotCustomColor
                                                            dotAccentColor = store.dotAccentColor
                                                            dotSize = store.dotSize.toFloat()
                                                            dotOpacity = store.dotOpacity
                                                            dotStyle = store.dotStyle
                                                            dotImageShape = store.dotImageShape
                                                            dotImageRing = store.dotImageRing
                                                            bubbleStyle = store.bubbleStyle
                                                            bubbleOpacity = store.bubbleOpacity
                                                            userBubbleColor = store.userBubbleColor
                                                            aiBubbleColor = store.aiBubbleColor
                                                            bubbleTextMode = store.bubbleTextMode
                                                            bubbleTextColor = store.bubbleTextColor
                                                            bubbleBorderEnabled = store.bubbleBorderEnabled
                                                            wallpaperMode = store.wallpaperMode
                                                            wallpaperBlur = store.wallpaperBlur
                                                            wallpaperDim = store.wallpaperDim
                                                            appearanceTick++
                                                            FloatingDotService.refreshAppearance(this@settingsContent)
                                                            notice = "已切换预设「${p.name}」"
                                                        }
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                                            )
                                            Text(
                                                "删除",
                                                color = Coral,
                                                fontSize = 12.sp,
                                                modifier = Modifier
                                                    .clickable {
                                                        if (store.deleteAppearancePreset(p.name)) {
                                                            presetTick++
                                                            notice = "已删除预设「${p.name}」"
                                                        }
                                                    }
                                                    .padding(horizontal = 6.dp, vertical = 5.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        }
                        }
                        }
        }
        // 通用分区
        val settingsGeneral: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "general") {
                        SectionCard("通用", "") {
                        Text("聊天字号",
                            color = SubInk, fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(0.85f to "小", 1f to "标准",
                                1.15f to "大", 1.3f to "特大").forEach { (v, label) ->
                                Box(
                                    Modifier.weight(1f)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (chatFontScale == v) Accent
                                            else Color.White.copy(alpha = 0.85f))
                                        .clickable {
                                            chatFontScale = v
                                            store.chatFontScale = v
                                        }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(label, fontSize = 13.sp,
                                        maxLines = 1, softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        color = if (chatFontScale == v)
                                            Color.White else Ink)
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("自动播报", color = Ink, fontSize = 15.sp,
                                modifier = Modifier.weight(1f))
                            CompactSwitch(checked = autoRead, onCheckedChange = {
                                autoRead = it; store.autoRead = it
                                if (!it) speaker.stop()
                            })
                        }
                        Text("说话声音", color = Ink, fontSize = 15.sp,
                            fontWeight = FontWeight.Bold)
                        voiceSettingsControls(s)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("新手引导", color = Ink,
                                    fontSize = 15.sp)
                                Text("配模型、开权限、说话办事三步",
                                    color = SubInk, fontSize = 12.sp)
                            }
                            Text("重看", color = Accent, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable {
                                    onboardingStep = 0
                                    showOnboarding = true
                                }.padding(horizontal = 12.dp,
                                    vertical = 8.dp))
                        }
                        }
                        // 自动记忆：对话自动提取、本机存、相关时喂回，可看可删
                        }
        }
        // 记忆分区
        val settingsMemory: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "memory") {
                        SectionCard("记忆", "",
                            listOf(Color.White.copy(alpha = 0.92f), Color(0xFFCDEEDD))) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("自动记忆", color = Ink, fontSize = 15.sp,
                                modifier = Modifier.weight(1f))
                            CompactSwitch(checked = autoMemoryOn, onCheckedChange = {
                                autoMemoryOn = it; store.autoMemory = it
                                if (it) {
                                    memories = store.addMemories(
                                        AutoMemory.extractFromHistory(msgs),
                                        respectDeleted = true
                                    )
                                } else {
                                    // 关了：排队未提取的一并作废
                                    DeferredMemoryExtractor
                                        .cancelPending(
                                            this@settingsContent)
                                }
                            })
                        }
                        Text(if (autoMemoryOn)
                            "回复后空闲时合并多轮再提取，不堵回复"
                            else "已关：不再自动提取，已记的保留可删",
                            color = SubInk, fontSize = 12.sp)
                        if (memories.isEmpty()) {
                            Text("暂无记忆", color = SubInk, fontSize = 13.sp)
                        } else {
                            Text("${memories.size} 条",
                                color = SubInk, fontSize = 13.sp)
                            // 只组合最近60条+remember 缓存倒序
                            // 封顶结果，整列全组合进页卡
                            val shownMemories = remember(
                                System.identityHashCode(memories)) {
                                memories.asReversed().take(60) }
                            shownMemories.forEach { m ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(m.text, color = Ink, fontSize = 14.sp,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis)
                                        if (m.createdAt > 0) {
                                            Text(
                                                java.text.SimpleDateFormat(
                                                    "M月d日", java.util.Locale.CHINA
                                                ).format(java.util.Date(m.createdAt)),
                                                color = SubInk, fontSize = 12.sp
                                            )
                                        }
                                    }
                                    Text("删除", color = Coral, fontSize = 14.sp,
                                        maxLines = 1, softWrap = false,
                                        modifier = Modifier
                                            .clickable { memoryToDelete = m }
                                            .padding(horizontal = 8.dp, vertical = 8.dp))
                                }
                            }
                            OutlinedButton(
                                onClick = { showClearMemories = true },
                                shape = RoundedCornerShape(16.dp)
                            , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("清空", color = Coral) }
                        }
                        }
                        // ---- 限定词分区：用户亲手定的规矩，自由增删改，
                        // 就在记忆界面里，不另开设置页 ----
                        Text("限定词 · " + qualifiers.count { it.enabled } +
                            "/" + qualifiers.size + " 条开着",
                            color = Ink, fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(top = 10.dp))
                        Text("你亲手定的规矩，每次都带给模型；" +
                            "和记忆冲突时以限定词为准。" +
                            "也能直接说「加一条限定词 …」。",
                            color = SubInk, fontSize = 12.sp)
                        OutlinedTextField(
                            qualifierInput, { qualifierInput = it },
                            label = { Text("写一条规矩") },
                            placeholder = {
                                Text("例：回复先给结论，再说原因") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp)
                        )
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp),
                            modifier = Modifier.horizontalScroll(
                                rememberScrollState())) {
                            QualifierScope.entries.forEach { sc ->
                                if (qualifierScopePick == sc) {
                                    Button(onClick = {},
                                        shape = RoundedCornerShape(14.dp),
                                        contentPadding = PaddingValues(
                                            horizontal = 10.dp,
                                            vertical = 4.dp)) {
                                        Text(sc.label, fontSize = 13.sp)
                                    }
                                } else {
                                    OutlinedButton(onClick = {
                                        qualifierScopePick = sc },
                                        shape = RoundedCornerShape(14.dp),
                                        contentPadding = PaddingValues(
                                            horizontal = 10.dp,
                                            vertical = 4.dp)) {
                                        Text(sc.label, fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            QualifierImportance.entries.forEach { im ->
                                if (qualifierImpPick == im) {
                                    Button(onClick = {},
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(
                                            horizontal = 4.dp,
                                            vertical = 4.dp)) {
                                        Text(im.label, fontSize = 13.sp,
                                            maxLines = 1, softWrap = false)
                                    }
                                } else {
                                    OutlinedButton(onClick = {
                                        qualifierImpPick = im },
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(
                                            horizontal = 4.dp,
                                            vertical = 4.dp)) {
                                        Text(im.label, fontSize = 13.sp,
                                            maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                            QualifierExpiry.entries.forEach { ex ->
                                if (qualifierExpPick == ex) {
                                    Button(onClick = {},
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(
                                            horizontal = 4.dp,
                                            vertical = 4.dp)) {
                                        Text(ex.label, fontSize = 13.sp,
                                            maxLines = 1, softWrap = false)
                                    }
                                } else {
                                    OutlinedButton(onClick = {
                                        qualifierExpPick = ex },
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(
                                            horizontal = 4.dp,
                                            vertical = 4.dp)) {
                                        Text(ex.label, fontSize = 13.sp,
                                            maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                val now = System.currentTimeMillis()
                                val applied = if (
                                    qualifierEditingId != null)
                                    Qualifiers.edit(qualifiers,
                                        qualifierEditingId!!,
                                        qualifierInput,
                                        qualifierScopePick,
                                        qualifierImpPick,
                                        qualifierExpPick, now)
                                else Qualifiers.add(qualifiers,
                                    qualifierInput,
                                    qualifierScopePick,
                                    qualifierImpPick,
                                    qualifierExpPick, now)
                                if (!applied.changed) {
                                    notice = applied.message
                                } else if (store.saveQualifiers(
                                        applied.list)) {
                                    qualifiers = applied.list
                                    qualifierInput = ""
                                    qualifierEditingId = null
                                    notice = applied.message
                                } else {
                                    notice = "限定词保存失败，未生效"
                                }
                            }, shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(
                                    horizontal = 8.dp, vertical = 6.dp)) {
                                Text(if (qualifierEditingId != null)
                                    "保存修改" else "添加限定词",
                                    maxLines = 1, softWrap = false,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            if (qualifierEditingId != null) {
                                OutlinedButton(onClick = {
                                    qualifierEditingId = null
                                    qualifierInput = ""
                                }, shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp, vertical = 6.dp)) {
                                    Text("取消编辑", maxLines = 1,
                                        softWrap = false)
                                }
                            }
                        }
                        if (qualifiers.isEmpty()) Text(
                            "还没有限定词，自己加一条吧",
                            color = SubInk, fontSize = 13.sp)
                        // 同上封顶组合数+remember 缓存
                        val shownQualifiers = remember(
                            System.identityHashCode(qualifiers)) {
                            qualifiers.take(60) }
                        shownQualifiers.forEach { q ->
                            Row(verticalAlignment =
                                Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                                    .padding(vertical = 4.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(q.text,
                                        color = if (q.enabled) Ink
                                        else SubInk,
                                        fontSize = 14.sp,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis)
                                    Text(q.scope.label + " · " +
                                        q.importance.label + " · " +
                                        q.expiry.label + " · " +
                                        q.source.label +
                                        if (!q.enabled) " · 关着"
                                        else "",
                                        color = SubInk,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                }
                                CompactSwitch(q.enabled, { on ->
                                    val next = qualifiers.map {
                                        if (it.id == q.id)
                                            it.copy(enabled = on,
                                                updatedAt = System
                                                    .currentTimeMillis())
                                        else it
                                    }
                                    if (store.saveQualifiers(next)) {
                                        qualifiers = next
                                    } else {
                                        notice =
                                            "限定词开关保存失败，未生效"
                                    }
                                })
                                Text("编辑", color = Accent,
                                    fontSize = 14.sp,
                                    maxLines = 1, softWrap = false,
                                    modifier = Modifier.clickable {
                                        qualifierEditingId = q.id
                                        qualifierInput = q.text
                                        qualifierScopePick = q.scope
                                        qualifierImpPick =
                                            q.importance
                                        qualifierExpPick = q.expiry
                                    }.padding(horizontal = 8.dp,
                                        vertical = 8.dp))
                                Text("删除", color = Coral,
                                    fontSize = 14.sp,
                                    maxLines = 1, softWrap = false,
                                    modifier = Modifier.clickable {
                                        val next = qualifiers
                                            .filter { it.id != q.id }
                                        if (store.saveQualifiers(
                                                next)) {
                                            qualifiers = next
                                            if (qualifierEditingId ==
                                                q.id) {
                                                qualifierEditingId =
                                                    null
                                                qualifierInput = ""
                                            }
                                            notice = "已删除限定词：「" +
                                                q.text.take(40) + "」"
                                        } else {
                                            notice =
                                                "限定词删除失败，未生效"
                                        }
                                    }.padding(horizontal = 8.dp,
                                        vertical = 8.dp))
                            }
                        }
                        }
        }
        // 应用接入分区
        val settingsAppAccess: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "appaccess") {
                        LaunchedEffect(resumeTick) {
                            if (installedAppsLoadedAt != resumeTick) {
                                AppExecutors.launch {
                                    val pm = packageManager
                                    val all = runCatching {
                                        pm.getInstalledApplications(0)
                                    }.getOrDefault(emptyList())
                                        .mapNotNull { app ->
                                            if (app.packageName == packageName) null
                                            else if (pm.getLaunchIntentForPackage(
                                                    app.packageName) == null) null
                                            else app.packageName to runCatching {
                                                pm.getApplicationLabel(app).toString()
                                            }.getOrDefault(app.packageName)
                                        }
                                        .filter { it.second.isNotBlank() }
                                        .distinctBy { it.first }
                                    runOnUiThread {
                                        // 首次进入接入页：当前可见的全部可启动应用默认接入。
                                        // 初始化标记持久化，用户手动取消后不会在刷新时重新加回。
                                        if (!store.connectedAppsInitialized) {
                                            if (connectedApps.isEmpty()) {
                                                connectedApps = all.map { (pkg, label) ->
                                                    ConnectedApp(pkg, label, "window")
                                                }
                                                store.saveConnectedApps(connectedApps)
                                            }
                                            store.connectedAppsInitialized = true
                                        }
                                        installedAppsCache = all
                                        installedAppsLoadedAt = resumeTick
                                    }
                                }
                            }
                        }
                        SectionCard("应用接入", "",
                            listOf(Color.White.copy(alpha = 0.92f), Color(0xFFD6EBFF))) {
                        Text("已接入 " + connectedApps.size + " 个",
                            color = SubInk, fontSize = 13.sp)
                        OutlinedTextField(appAccessQuery, { appAccessQuery = it },
                            label = { Text("搜应用") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp), singleLine = true)
                        val installedApps = remember(
                            appAccessQuery, connectedApps, installedAppsCache) {
                            installedAppsCache
                                .filter {
                                    appAccessQuery.isBlank() ||
                                        appAccessQuery.trim() in it.second ||
                                        appAccessQuery.trim() in it.first }
                                .sortedWith(compareBy(
                                    { connectedApps.none { c -> c.pkg == it.first } },
                                    { it.second }))
                                .take(500)
                        }
                        if (installedApps.isEmpty()) {
                            Text(if (installedAppsCache.isEmpty())
                                "正在读取应用…" else "没找到应用",
                                color = SubInk, fontSize = 13.sp)
                        }
                        installedApps.forEach { (pkg, label) ->
                            val conn = connectedApps.firstOrNull { it.pkg == pkg }
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color.White.copy(alpha = 0.75f))
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    AndroidView(
                                        factory = { viewContext ->
                                            android.widget.ImageView(viewContext).apply {
                                                setImageDrawable(runCatching {
                                                    viewContext.packageManager.getApplicationIcon(pkg)
                                                }.getOrNull())
                                                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                                            }
                                        },
                                        modifier = Modifier.size(34.dp)
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(label, color = Ink, fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis)
                                    }
                                    CompactSwitch(checked = conn != null, onCheckedChange = { on ->
                                        connectedApps = if (on) {
                                            connectedApps +
                                                ConnectedApp(pkg, label, "window")
                                        } else connectedApps.filter { it.pkg != pkg }
                                        store.saveConnectedApps(connectedApps)
                                        if (!on) notice = "已取消接入「" + label + "」，不再操作它"
                                    })
                                }
                                if (conn != null) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf("open" to "只打开", "window" to "小窗",
                                            "operate" to "可操作").forEach { (lv, text) ->
                                            Box(
                                                Modifier.weight(1f)
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(if (conn.level == lv) Accent
                                                        else Color.White.copy(alpha = 0.9f))
                                                    .clickable {
                                                        connectedApps = connectedApps.map {
                                                            if (it.pkg == pkg)
                                                                it.copy(level = lv) else it
                                                        }
                                                        store.saveConnectedApps(connectedApps)
                                                    }.padding(vertical = 7.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(text, fontSize = 12.sp,
                                                    maxLines = 1, softWrap = false,
                                                    overflow = TextOverflow.Ellipsis,
                                                    color = if (conn.level == lv)
                                                        Color.White else Ink)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        }
                        }
        }
        // 日志分区
        val settingsLog: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "log") {
                            // 任务学习/日志只放这里，不占对话和工作台面
                            SectionCard("任务学习", "") {
                                Text(TaskLearning.statsText(), color = SubInk, fontSize = 13.sp)
                                TaskLearning.hintFor("").takeIf { it.isNotEmpty() }?.let {
                                    Text("最近经验：" + it, color = SubInk, fontSize = 13.sp)
                                }
                            }
                            SectionCard("任务日志", "") {
                            Text("清空日志", color = Coral, fontSize = 13.sp,
                                modifier = Modifier.clickable {
                                    TaskLog.clear(); capabilityTick++
                                }.padding(vertical = 4.dp))
                            // 日志快照+倒序封顶 remember 缓存，
                            // 清空时 capabilityTick 变化重取
                            val shownEntries = remember(
                                capabilityTick) {
                                TaskLog.snapshot()
                                    .asReversed().take(80) }
                            if (shownEntries.isEmpty()) {
                                Text("暂无日志",
                                    color = SubInk, fontSize = 14.sp)
                            } else {
                                shownEntries.forEach { e -> // 日志只组合最近80条
                                    Text(e, color = SubInk, fontSize = 14.sp)
                                }
                            }
                            }
                            // 运行日志：内存最近 500 条、写入前已
                            // 脱敏，进程重启清空；导出到下载目录
                            SectionCard("运行日志", "") {
                                val appLogCount =
                                    AppLog.snapshot().size
                                Text("最近 " + appLogCount +
                                    " 条（只存内存，重启清空；" +
                                    "已脱敏，不带密钥）",
                                    color = SubInk, fontSize = 13.sp)
                                OutlinedButton(
                                    onClick = {
                                        val text = AppLog.exportText()
                                        notice = if (text.isBlank()) {
                                            "运行日志是空的，没什么可导出"
                                        } else {
                                            val stamp =
                                                java.text.SimpleDateFormat(
                                                    "yyyyMMdd-HHmm",
                                                    java.util.Locale.CHINA)
                                                    .format(java.util.Date())
                                            exportTextToDownloads(
                                                "Aperio运行日志-" +
                                                    stamp + ".txt",
                                                "text/plain", text)
                                        }
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth()
                                        .heightIn(min = 44.dp),
                                    contentPadding = PaddingValues(
                                        horizontal = 8.dp,
                                        vertical = 6.dp)) {
                                    Text("导出运行日志到下载",
                                        color = Accent)
                                }
                            }
                        }
        }
        // 模型区：参数编辑窗口保存栏（取消丢弃未保存改动，保存关窗口）
        val settingsModelSave: @Composable ColumnScope.() -> Unit = {
                        if (settingsSection == "model") {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = { closeModelEditWindow() },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                            Text("取消", color = Ink,
                                fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                        Button(
                            onClick = {
                                if (busy) {
                                    notice = "正忙着，先点停止再改模型配置"
                                    return@Button
                                }
                                if (!base.trim().startsWith("https://")) {
                                    notice = "接口地址要以 https:// 开头（加密连接），未保存"
                                    return@Button
                                }
                                if (model.isBlank()) {
                                    notice = "模型名不能为空，未保存：点①拉取模型列表选一个真实模型"
                                    return@Button
                                }
                                store.updateCurrentProfile(
                                    profileName, base, model, voiceModel)
                                store.apiKey = key
                                store.useLocalModel = false
                                refreshModelState()
                                if (key.isNotBlank() && store.apiKey != key.trim()) {
                                    notice = "密钥加密保存失败，其余已保存，稍后再填密钥"
                                    return@Button
                                }
                                CapabilityScanner.invalidate(); capabilityTick++
                                notice = "已保存模型配置"
                                showModelEditWindow = false
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Accent),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                        , contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) { Text("保存模型配置", fontSize = 16.sp) }
                        }
                        }
        }
                    val settingsScroll = remember(settingsSection) {
                        androidx.compose.foundation.ScrollState(0)
                    }
                    Column(
                        Modifier.fillMaxSize()
                            .verticalScroll(settingsScroll),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        settingsHeader()
                        settingsList()
                        settingsModelProfiles()
                        settingsAppearance()
                        settingsGeneral()
                        settingsWidgetSection(s)
                        settingsMemory()
                        settingsAppAccess()
                        settingsMid(this, s)
                        settingsDeviceLink(s)
                        settingsLog()
                    }
        // 模型窗口层：供应商窗口 / 参数编辑窗口 / 本地模型窗口，
        // 都浮在模型主页上，关掉回到主页，不再塞一页
        if (settingsSection == "model") {
            modelProviderWindowDialog(s)
            modelEditWindowDialog(s) {
                settingsModelCurrent()
                settingsModelSave()
            }
            modelLocalWindowDialog(s) { settingsModelLocal() }
        }
    }
}
