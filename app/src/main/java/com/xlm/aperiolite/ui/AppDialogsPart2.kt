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

// 本文件由 AppDialogs.kt 外抽长按消息动作弹窗（2026-12-24 门禁收尾拆巨型文件）：
// 原为 dialogContent 内的局部 lambda dialogMessageActions，整段搬为同包 internal
// 扩展函数，调用点仍在原顺序（dialogFavorites 后、dialogAppearanceCrop 前），
// 段内局部变量/局部函数只在段内用，不引用段前局部变量，只用 s 与成员。
// import 按原文件复制，未用到的仅警告。
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun MainActivity.dialogMessageActionsPart(s: MainActivity.AppState) {
    with(s) {
        // 长按菜单：转工作/复制/重写/删除/引用/朗读，忙时重写删除不串请求
        transferIndex?.let { idx ->
            val msg = msgs.getOrNull(idx)
            if (msg == null) {
                transferIndex = null
            } else {
            val contextMsgs = msgs.take(idx + 1)
                .filter { it.text.isNotBlank() }.takeLast(30)
            // 长按动作按组拆局部函数，避免 onClick 的 when 过大；
            // 三组依次调用，只有命中的那组真正执行，行为与原单个 when 一致。
            // 转工作区/复制/重写
            fun messageActionWork(label: String) {
                when (label) {
                                                "转到工作区" -> {
                                                    if (busy || pending != null) {
                                                        notice =
                                                            "正忙着，办完再转工作区"
                                                    } else {
                                                        val title = cleanTitle(
                                                            contextMsgs.lastOrNull {
                                                                it.role == "user"
                                                            }?.text ?: msg.text)
                                                        val page = WorkPage.create(
                                                            id = nextWorkId(),
                                                            title = title,
                                                            context = contextMsgs)
                                                        workPages =
                                                            (listOf(page) +
                                                                workPages).take(50)
                                                        store.saveWorkPages(
                                                            workPages)
                                                        openWorkId = page.id
                                                        zone = MainZone.WORK
                                                    }
                                                }
                                                "复制消息" -> {
                                                    // 复制看到的人话结果，
                                                    // 直达标注不带出去
                                                    notice = if (copyClip(
                                                            if (msg.role == "assistant")
                                                                com.xlm.aperiolite.core
                                                                    .ResultAudience
                                                                    .forScreen(msg.text)
                                                            else msg.text))
                                                        "已复制（含敏感内容，" +
                                                            "已标记敏感、预览隐藏；" +
                                                            "用完记得清剪贴板）"
                                                    else "已复制"
                                                }
                                                "重发这条" ->
                                                    resendUserMsg(idx)
                                                "重写", "重新生成" -> {
                                                    if (busy || pending != null) {
                                                        notice =
                                                            "正忙着，办完再重写"
                                                    } else if (msg.role ==
                                                        "user") {
                                                        input = msg.text
                                                            .substringBefore(
                                                                "\n[附照片")
                                                        msgs = msgs
                                                            .filterIndexed {
                                                                i, _ -> i != idx }
                                                        store.saveHistory(msgs)
                                                        notice =
                                                            "已填回输入框，改完发送"
                                                    } else {
                                                        val userIdx = msgs
                                                            .take(idx)
                                                            .indexOfLast {
                                                                it.role == "user" }
                                                        if (userIdx < 0) {
                                                            notice =
                                                                "找不到上一句，重新生成不了"
                                                        } else {
                                                            val history =
                                                                msgs.take(
                                                                    userIdx + 1)
                                                            // 变体：旧版不删，
                                                            // 新版回来追加成
                                                            // 同一条的下一版
                                                            val regenIdx = idx
                                                            val regenOld = msg
                                                            beginStreaming(
                                                                "assistant")
                                                            traceBegin(
                                                                "重新生成上一条回复")
                                                            Stop.reset()
                                                            busy = true
                                                            activity =
                                                                "正在重新生成…"
                                                            traceStep(
                                                                "调用模型（" +
                                                                    model +
                                                                    "）重新生成")
                                                            val replyBuf =
                                                                StringBuilder()
                                                            streamChat(
                                                                store, tools,
                                                                history,
                                                                onChunk = { c ->
                                                                    replyBuf
                                                                        .append(c)
                                                                    streamingText =
                                                                        replyBuf
                                                                            .toString()
                                                                },
                                                                onDone = {
                                                                    val reply =
                                                                        replyBuf
                                                                            .toString()
                                                                    clearStreaming()
                                                                    val fresh =
                                                                        assistantMsg(
                                                                            reply.ifBlank {
                                                                                "模型没返回内容，再试一次"
                                                                            },
                                                                            "重新生成完成")
                                                                    msgs = if (
                                                                        regenIdx in
                                                                        msgs.indices)
                                                                        msgs.mapIndexed {
                                                                            i, mm ->
                                                                            if (i ==
                                                                                regenIdx)
                                                                                regenOld
                                                                                    .withVariantAppended(
                                                                                        fresh.text,
                                                                                        fresh.at,
                                                                                        fresh.trace)
                                                                            else mm }
                                                                    else msgs + fresh
                                                                    busy = false
                                                                    store
                                                                        .saveHistory(
                                                                            msgs)
                                                                },
                                                                onErr = { err ->
                                                                    clearStreaming()
                                                                    busy = false
                                                                    // 失败保留旧版，
                                                                    // 不拿错误顶掉
                                                                    notice =
                                                                        "重新生成失败，旧版还在：" +
                                                                        err.take(80)
                                                                    traceFinish(
                                                                        "重新生成失败：" +
                                                                            err.take(100))
                                                                },
                                                                onToolCall =
                                                                    { calls ->
                                                                        // 重新生成想调几个
                                                                        // 工具就逐个真执行
                                                                        clearStreaming()
                                                                        val lastUser =
                                                                            history.lastOrNull {
                                                                                it.role == "user"
                                                                            }?.text.orEmpty()
                                                                        store
                                                                            .saveHistory(
                                                                                msgs)
                                                                        executeToolQueue(
                                                                            toolQueueItemsFromCalls(
                                                                                tools, calls,
                                                                                lastUser),
                                                                            null, lastUser)
                                                                    })
                                                        }
                                                    }
                                                }
                }
            }
            // 回复/朗读
            fun messageActionReply(label: String) {
                when (label) {
                                                "回复" -> {
                                                    input = "> " +
                                                        (if (msg.role ==
                                                                "assistant")
                                                            com.xlm.aperiolite.core.ResultAudience.forScreen(msg.text)
                                                        else msg.text)
                                                            .take(120)
                                                            .replace("\n", " ") +
                                                        "\n" + input
                                                    notice = "已引用，写回复后发送"
                                                }
                                                "播放语音" -> {
                                                    if (speaker.isFailed()) {
                                                        notice =
                                                            speaker.statusText()
                                                    } else {
                                                        Stop.reset()
                                                        speaker.stop()
                                                        // 朗读剥直达标注
                                                        speaker.feed(
                                                            if (msg.role == "assistant")
                                                                com.xlm.aperiolite.core
                                                                    .ResultAudience
                                                                    .forScreen(msg.text)
                                                            else msg.text)
                                                        speaker.flush()
                                                        notice = "正在朗读"
                                                    }
                                                }
                                                "收藏消息" -> {
                                                    // 收藏存人话结果，
                                                    // 直达标注不带出去
                                                    val favText =
                                                        if (msg.role ==
                                                                "assistant")
                                                            com.xlm.aperiolite.core.ResultAudience.forScreen(msg.text)
                                                        else msg.text
                                                    if (favText in favorites) {
                                                        notice = "已经收藏过了"
                                                    } else {
                                                        favorites =
                                                            favorites + favText
                                                        store.saveFavorites(
                                                            favorites)
                                                        notice =
                                                            "已收藏，侧边栏可看"
                                                    }
                                                }
                                                "修改记忆" -> {
                                                    memories = store.addMemories(
                                                        AutoMemory.extract(
                                                            FakeToolCallGuard.stripDirectLabels(msg.text)),
                                                        respectDeleted = false)
                                                    settingsSection = "settings"
                                                    showSettings = true
                                                    notice =
                                                        "在设置记忆里查看/删除"
                                                }
                                                "插入总结", "翻译" -> {
                                                    if (busy ||
                                                        pending != null) {
                                                        notice =
                                                            "正忙着，办完再" + label
                                                    } else if (!useLocal &&
                                                        (store.apiKey.isBlank() ||
                                                            store.model
                                                                .isBlank())) {
                                                        notice =
                                                            "没可用模型，先填模型配置或选本地模型"
                                                    } else {
                                                        val prompt =
                                                            if (label == "翻译")
                                                                "把下面这段翻译成中文（已是中文就译成英文），只给译文：\n" +
                                                                    FakeToolCallGuard.stripDirectLabels(msg.text)
                                                            else
                                                                "总结下面对话到这条为止的要点，简洁列出：\n" +
                                                                    contextMsgs
                                                                        .joinToString(
                                                                            "\n") {
                                                                            it.role +
                                                                                "：" +
                                                                                if (it.role == "assistant")
                                                                                    FakeToolCallGuard.sanitizeAssistantHistory(it.text)
                                                                                else it.text
                                                                        }
                                                        beginStreaming(
                                                            "assistant")
                                                        traceBegin(label +
                                                            "这条消息")
                                                        Stop.reset()
                                                        busy = true
                                                        activity =
                                                            "正在" + label + "…"
                                                        traceStep("调用模型（" +
                                                            model + "）" +
                                                            label)
                                                        val replyBuf =
                                                            StringBuilder()
                                                        // 翻译/总结只出文字，
                                                        // 调工具算未执行：
                                                        // 不带工具清单
                                                        streamChat(
                                                            store, tools,
                                                            listOf(Msg(
                                                                "user", prompt)),
                                                            suppressTools = true,
                                                            onChunk = { c ->
                                                                replyBuf
                                                                    .append(c)
                                                                streamingText =
                                                                    replyBuf
                                                                        .toString()
                                                            },
                                                            onDone = {
                                                                val reply =
                                                                    replyBuf
                                                                        .toString()
                                                                clearStreaming()
                                                                msgs = msgs +
                                                                    assistantMsg(
                                                                        reply.ifBlank {
                                                                            label +
                                                                                "没返回，再试一次"
                                                                        },
                                                                        label + "完成")
                                                                busy = false
                                                                store
                                                                    .saveHistory(
                                                                        msgs)
                                                            },
                                                            onErr = { err ->
                                                                clearStreaming()
                                                                busy = false
                                                                msgs = msgs +
                                                                    assistantMsg(
                                                                        err,
                                                                        label + "失败：" +
                                                                            err.take(100))
                                                                store
                                                                    .saveHistory(
                                                                        msgs)
                                                            },
                                                            onToolCall =
                                                                { _ ->
                                                                    clearStreaming()
                                                                    busy = false
                                                                    msgs = msgs +
                                                                        assistantMsg(
                                                                            label +
                                                                                "时模型想调用工具，未执行",
                                                                            "模型想调用工具，未执行")
                                                                    store
                                                                        .saveHistory(
                                                                            msgs)
                                                                })
                                                    }
                                                }
                }
            }
            // 删除
            fun messageActionBranch(label: String) {
                when (label) {
                                                "创建分支" -> {
                                                    if (busy ||
                                                        pending != null) {
                                                        notice =
                                                            "正忙着，办完再创建分支"
                                                    } else {
                                                        val page = WorkPage.create(
                                                            id = nextWorkId(),
                                                            title = "分支前原对话",
                                                            context = msgs)
                                                        workPages =
                                                            (listOf(page) +
                                                                workPages).take(50)
                                                        store.saveWorkPages(
                                                            workPages)
                                                        msgs = msgs.take(idx + 1)
                                                        store.saveHistory(msgs)
                                                        zone = MainZone.CHAT
                                                        notice =
                                                            "已从这条创建分支，原对话存工作页"
                                                    }
                                                }
                                                "消息信息" -> {
                                                    notice = (if (msg.role ==
                                                            "user") "我的消息"
                                                        else "Aperio 回复") +
                                                        " · 第 " + (idx + 1) +
                                                        " 条 · " +
                                                        msg.text.length + " 字"
                                                }
                                                "多选" -> {
                                                    multiSelect = true
                                                    selectedMsgs = setOf(idx)
                                                    notice = "点选消息，下方复制/删除/转工作区"
                                                }
                                                "删除" -> {
                                                    if (busy || pending != null) {
                                                        notice =
                                                            "正忙着，办完再删除"
                                                    } else {
                                                        msgs = msgs
                                                            .filterIndexed {
                                                                i, _ -> i != idx }
                                                        store.saveHistory(msgs)
                                                        notice = "已删除这条"
                                                    }
                                                }
                }
            }
            Dialog(onDismissRequest = { transferIndex = null }) {
                // 流光玻璃小列表：半透明渐变+细白边，窄一点
                Surface(shape = RoundedCornerShape(18.dp),
                    color = Color.Transparent,
                    modifier = Modifier.widthIn(max = 248.dp)
                        .background(
                            Brush.linearGradient(listOf(
                                Color(0xE6EAF4FF), Color(0xD9FDEFF4),
                                Color(0xE6E6F7F1))),
                            RoundedCornerShape(18.dp))
                        .border(1.dp, Color.White.copy(alpha = 0.75f),
                            RoundedCornerShape(18.dp))) {
                    Column(Modifier.padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        // 自由选取：拖选文字，系统菜单复制任意文段
                        Box(Modifier.fillMaxWidth().heightIn(max = 64.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White.copy(alpha = 0.55f))
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 6.dp)) {
                            SelectionContainer {
                                // 直达标注内部标记不上屏：选字
                                // 看到的是剥掉标注的人话结果
                                Text(if (msg.role == "assistant")
                                    com.xlm.aperiolite.core
                                        .ResultAudience
                                        .forScreen(msg.text)
                                    else msg.text,
                                    color = Ink, fontSize = 12.sp,
                                    lineHeight = 16.sp)
                            }
                        }
                        Text("拖选文字复制文段", color = SubInk,
                            fontSize = 10.sp,
                            modifier = Modifier.padding(start = 4.dp, bottom = 2.dp))
                        // 只留常用：转工作/复制/重生成或重写/朗读/回复/删除，选字在上方拖选
                        val actions = listOf(
                            Triple("↗", "转工作", "转到工作区"),
                            Triple("⧉", "复制", "复制消息")) +
                            (if (msg.role == "user") listOf(
                                Triple("↻", "重发", "重发这条"))
                             else emptyList()) + listOf(
                            if (msg.role == "user")
                                Triple("✎", "重写", "重写")
                            else Triple("↻", "重生成", "重新生成"),
                            Triple("♪", "朗读", "播放语音"),
                            Triple("↩", "回复", "回复"),
                            Triple("★", "收藏", "收藏消息"),
                            Triple("译", "翻译", "翻译"),
                            Triple("总", "总结", "插入总结"),
                            Triple("⑂", "分支", "创建分支"),
                            Triple("☑", "多选", "多选"),
                            Triple("忆", "记忆", "修改记忆"),
                            Triple("ⓘ", "信息", "消息信息"),
                            Triple("✕", "删除", "删除"))
                        Column(Modifier.heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState())) {
                            actions.forEach { (icon, short, label) ->
                                Row(verticalAlignment =
                                    Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(9.dp))
                                        .clickable {
                                            transferIndex = null
                                            messageActionWork(label)
                                            messageActionReply(label)
                                            messageActionBranch(label)
                                        }
                                        .padding(horizontal = 8.dp,
                                            vertical = 6.dp)) {
                                    Text(icon, fontSize = 14.sp,
                                        color = if (label == "删除")
                                            Coral else Accent,
                                        modifier = Modifier.width(24.dp))
                                    Text(short, fontSize = 13.sp,
                                        color = if (label == "删除")
                                            Coral else Ink, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
        }
    }
}
