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
                                                            // agent loop（与主聊天同口径）：重新生成想
                                                            // 调几个工具就逐个真执行，结果经 onOutcome
                                                            // 回模型带工具继续（改参/换工具/接着办），
                                                            // 模型回纯文本才终局追加变体；不再队列汇总
                                                            // 直接终局、模型看不到结果。无 startChat
                                                            // 上下文（那是主发送闭包），最小接法就是在
                                                            // 这里自带 regenChat 递归 + 同一套 plan* 纯
                                                            // 逻辑与无进展检测，历史仍是截到上一句的
                                                            // history，观察走 contextHint。
                                                            val lastUser = history.lastOrNull {
                                                                it.role == "user" }?.text.orEmpty()
                                                            var loopRound = 0
                                                            var lastLoopSig = ""
                                                            var lastLoopObs = ""
                                                            var warnedLoopSig = ""
                                                            var pendingLoopSig = ""
                                                            // 账本接线与主聊天同口径：
                                                            // 新一轮重新生成清账
                                                            resetToolLoopLedger(ToolLoopEntry.REGEN)
                                                            var regenLedgerHistory:
                                                                List<Pair<String, String>> =
                                                                emptyList()
                                                            // 自动路由接线（2026-12-24 D 路）：
                                                            // 以前重新生成直连 streamChat，纯聊天
                                                            // 模型工具被摘掉、永远调不了；现在与
                                                            // 主聊天同口径先选工具、观察回选工具
                                                            // 模型再选下一步。本地模型不路由。
                                                            val regenRoute = if (store.useLocalModel)
                                                                null else com.xlm.aperiolite.core.AiCore.resolveToolRoute(store)
                                                            val regenDecision = EntryToolRouting.decide(
                                                                screenBound = false,
                                                                hasAutoRoute = regenRoute != null,
                                                                speakingToolsCap = regenRoute?.chat
                                                                    ?.profile?.caps?.tools
                                                                    ?: store.currentCapabilities().tools,
                                                                entryHasNativeTools = true,
                                                                localModel = store.useLocalModel &&
                                                                    regenRoute == null)
                                                            // 终局统一追加变体（旧版不删）；工具真结果
                                                            // 打底时 text 已含真汇总，模型解读分开标注
                                                            fun finishRegen(text: String,
                                                                            traceLabel: String) {
                                                                clearStreaming()
                                                                val fresh = assistantMsg(text, traceLabel)
                                                                msgs = if (regenIdx in msgs.indices)
                                                                    msgs.mapIndexed { i, mm ->
                                                                        if (i == regenIdx)
                                                                            regenOld.withVariantAppended(
                                                                                fresh.text, fresh.at,
                                                                                fresh.trace)
                                                                        else mm }
                                                                else msgs + fresh
                                                                busy = false
                                                                store.saveHistory(msgs)
                                                            }
                                                            var regenChat: (String, String,
                                                                String, String) -> Unit =
                                                                { _, _, _, _ -> }
                                                            var regenLoopReturn: (String, String,
                                                                String, String) -> Unit =
                                                                { _, _, _, _ -> }
                                                            var regenPick: (String, String,
                                                                String, String) -> Unit =
                                                                { _, _, _, _ -> }
                                                            regenChat = { extraHint, fallbackText,
                                                                    stripSig, stripObs ->
                                                                val effTools =
                                                                    ReadOnlySuccessClosure
                                                                        .stripSucceeded(
                                                                            tools, stripSig,
                                                                            stripObs)
                                                                val replyBuf = StringBuilder()
                                                                beginStreaming("assistant")
                                                                busy = true
                                                                activity = if (fallbackText.isNotEmpty())
                                                                    "正在汇总工具结果…" else "正在重新生成…"
                                                                streamChat(
                                                                    store, effTools, history,
                                                                    toolLedgerHistory =
                                                                        regenLedgerHistory,
                                                                    hasToolObservation =
                                                                        regenLedgerHistory
                                                                            .isNotEmpty(),
                                                                    contextHint = extraHint,
                                                                    chatProfile = regenRoute?.chat,
                                                                    onChunk = { c ->
                                                                        replyBuf.append(c)
                                                                        streamingText =
                                                                            if (fallbackText.isNotEmpty())
                                                                                fallbackText +
                                                                                    "\n\n（模型解读中，未核实，" +
                                                                                    "以上真结果为准）"
                                                                            else replyBuf.toString()
                                                                    },
                                                                    onDone = {
                                                                        val reply = replyBuf.toString()
                                                                        val shown = when {
                                                                            fallbackText.isNotEmpty() &&
                                                                                reply.isNotBlank() &&
                                                                                reply.trim() !=
                                                                                fallbackText.trim() ->
                                                                                fallbackText +
                                                                                    "\n\n模型解读（未核实，以上" +
                                                                                    "真结果为准）：\n" + reply
                                                                            fallbackText.isNotEmpty() ->
                                                                                fallbackText
                                                                            reply.isNotBlank() -> reply
                                                                            else -> "模型没返回内容，再试一次"
                                                                        }
                                                                        finishRegen(shown, "重新生成完成")
                                                                    },
                                                                    onErr = { err ->
                                                                        if (fallbackText.isNotEmpty()) {
                                                                            // 汇总失败不丢真结果：真汇总作
                                                                            // 新版落盘，失败明说
                                                                            finishRegen(fallbackText +
                                                                                "\n（聊天模型汇总失败：" +
                                                                                err + "）",
                                                                                "工具结果已出，汇总失败")
                                                                        } else {
                                                                            clearStreaming()
                                                                            busy = false
                                                                            // 失败保留旧版，不拿错误顶掉
                                                                            notice =
                                                                                "重新生成失败，旧版还在：" +
                                                                                err.take(80)
                                                                            traceFinish(
                                                                                "重新生成失败：" +
                                                                                err.take(100))
                                                                        }
                                                                    },
                                                                    onToolCall = { calls ->
                                                                        clearStreaming()
                                                                        traceStep("重新生成模型决定调用 " +
                                                                            calls.size + " 个工具：" +
                                                                            calls.joinToString("、") {
                                                                                it.first })
                                                                        // 无进展已明说过仍原样调：停下
                                                                        // 明说（唯一自动刹车，不设轮数顶）
                                                                        val sig = toolLoopSignature(calls)
                                                                        if (sig.isNotEmpty() &&
                                                                            sig == warnedLoopSig) {
                                                                            finishRegen(
                                                                                (if (fallbackText.isBlank()) ""
                                                                                 else fallbackText + "\n\n") +
                                                                                "连续两次完全相同的工具调用" +
                                                                                "得到完全相同的结果，没有" +
                                                                                "进展，已停下。补充一句我" +
                                                                                "换方法接着办。",
                                                                                "相同调用无进展，已停下")
                                                                            return@streamChat
                                                                        }
                                                                        pendingLoopSig = sig
                                                                        val queueItems =
                                                                            toolQueueItemsFromCalls(
                                                                                effTools, calls, lastUser)
                                                                        val argHints = queueItems
                                                                            .filterIsInstance<ToolQueueItem
                                                                                .Failed>()
                                                                            .map { it.argRetryHint }
                                                                            .filter { it.isNotBlank() }
                                                                            .joinToString("；")
                                                                        val fallbackPlan =
                                                                            planToolQueueFallback(queueItems)
                                                                        if (fallbackPlan.allFallback) {
                                                                            // 没合适工具：观察回模型仍带
                                                                            // 工具自然答/换工具，不终局
                                                                            traceStep("没有合适工具，观察" +
                                                                                "回模型带工具继续")
                                                                            val fbPlan =
                                                                                planToolLoopFallback(
                                                                                    fallbackPlan,
                                                                                    ++loopRound,
                                                                                    ToolLoopEntry.REGEN)
                                                                            regenLedgerHistory =
                                                                                fbPlan.historyMessages
                                                                            if (fbPlan.brakeTerminal) {
                                                                                finishRegen(
                                                                                    (if (fallbackText.isBlank()) ""
                                                                                     else fallbackText + "\n\n") +
                                                                                        "连续相同调用没有进展，已停下。补充一句我换方法接着办。",
                                                                                    "相同调用无进展，已停下")
                                                                                return@streamChat
                                                                            }
                                                                            regenLoopReturn(
                                                                                listOf(fbPlan.observation,
                                                                                    argHints,
                                                                                    fbPlan.summary)
                                                                                    .filter { it.isNotEmpty() }
                                                                                    .joinToString(" "),
                                                                                fallbackText, "", "")
                                                                            return@streamChat
                                                                        }
                                                                        store.saveHistory(msgs)
                                                                        executeToolQueue(
                                                                            fallbackPlan.executable,
                                                                            null, lastUser,
                                                                            entry = ToolLoopEntry.REGEN,
                                                                            round = maxOf(loopRound + 1, 1),
                                                                            onOutcome = { outcome ->
                                                                                val plan = planToolLoopNext(
                                                                                    outcome, ++loopRound,
                                                                                    listOf(fallbackPlan
                                                                                        .observation, argHints)
                                                                                        .filter {
                                                                                            it.isNotEmpty() }
                                                                                        .joinToString(" "),
                                                                                    signature =
                                                                                        pendingLoopSig,
                                                                                    entry = ToolLoopEntry.REGEN)
                                                                                regenLedgerHistory =
                                                                                    plan.historyMessages
                                                                                val obs = plan.observation
                                                                                val fb = formatToolQueueResults(
                                                                                    outcome.results)
                                                                                val regenWindowVerdict =
                                                                                    com.xlm.aperiolite.tools.isToolLoopNoProgressWindow(
                                                                                        pendingLoopSig, obs)
                                                                                if (isToolLoopNoProgress(
                                                                                        lastLoopSig, lastLoopObs,
                                                                                        pendingLoopSig, obs,
                                                                                        ToolLoopEntry.REGEN) ||
                                                                                    regenWindowVerdict !=
                                                                                        com.xlm.aperiolite.core.LoopProgressTracker.LoopVerdict.OK) {
                                                                                    if (warnedLoopSig ==
                                                                                        pendingLoopSig) {
                                                                                        finishRegen(fb +
                                                                                            "\n\n连续相同工具调用" +
                                                                                            "得到相同结果，没有" +
                                                                                            "进展，已停下。补充" +
                                                                                            "一句我换方法接着办。",
                                                                                            "相同调用无进展，" +
                                                                                            "已停下")
                                                                                    } else {
                                                                                        warnedLoopSig =
                                                                                            pendingLoopSig
                                                                                        lastLoopSig =
                                                                                            pendingLoopSig
                                                                                        lastLoopObs = obs
                                                                                        val loopHint =
                                                                                            if (regenWindowVerdict ==
                                                                                                com.xlm.aperiolite.core.LoopProgressTracker.LoopVerdict.OSCILLATION_ABA)
                                                                                                com.xlm.aperiolite.core.AgentHarness.TOOL_LOOP_ABA_HINT
                                                                                            else TOOL_LOOP_NO_PROGRESS_HINT
                                                                                                                                                                                regenLoopReturn(plan.summary +
                                                                                            loopHint,
                                                                                            fb, pendingLoopSig, obs)
                                                                                    }
                                                                                } else {
                                                                                    lastLoopSig = pendingLoopSig
                                                                                    lastLoopObs = obs
                                                                                    regenLoopReturn(plan.summary,
                                                                                        fb, pendingLoopSig,
                                                                                        obs)
                                                                                }
                                                                            })
                                                                    })
                                                            }
                                                            // loop 回模型：纯聊天经选工具模型
                                                            // 结合账本再选下一步，选不用工具才
                                                            // 聊天答；能调工具的模型直连带工具。
                                                            regenLoopReturn = { extraHint, fallbackText,
                                                                    stripSig, stripObs ->
                                                                val chatPure = regenRoute != null &&
                                                                    regenRoute.chat.profile.caps.tools ==
                                                                        ModelCapabilities.NO
                                                                if (chatPure) regenPick(extraHint,
                                                                    fallbackText, stripSig, stripObs)
                                                                else regenChat(extraHint,
                                                                    fallbackText, stripSig, stripObs)
                                                            }
                                                            regenPick = { extraHint, fallbackText,
                                                                    stripSig, stripObs ->
                                                                val route = regenRoute
                                                                if (route == null) {
                                                                    regenChat(extraHint, fallbackText,
                                                                        stripSig, stripObs)
                                                                } else {
                                                                    busy = true
                                                                    activity = "正在想…"
                                                                    traceStep("重新生成自动工具路由：先让" +
                                                                        "选工具模型（" + route.router.label +
                                                                        "）判断，聊天模型（" +
                                                                        route.chat.label + "）负责说话")
                                                                    val pickTools = ReadOnlySuccessClosure
                                                                        .stripSucceeded(tools, stripSig,
                                                                            stripObs)
                                                                    AppExecutors.launch {
                                                                        val pick = AutoToolRouter.pick(
                                                                            store, route, pickTools,
                                                                            history.dropLast(1) +
                                                                                regenLedgerHistory.map {
                                                                                    Msg(it.first, it.second) },
                                                                            lastUser,
                                                                            ToolLoopEntry.REGEN)
                                                                        runOnUiThread {
                                                                            if (Stop.stopped) {
                                                                                busy = false
                                                                                return@runOnUiThread
                                                                            }
                                                                            when (pick) {
                                                                                is AutoToolRouter.Pick.NoTool ->
                                                                                    regenChat(listOf(extraHint,
                                                                                        "选工具模型这轮没选工具" +
                                                                                            "（不保证不需要、更不" +
                                                                                            "保证已查实时），直接" +
                                                                                            "正常回答，不要冒充已" +
                                                                                            "查/已执行。" +
                                                                                            RealtimeFacts
                                                                                                .promptRule(false))
                                                                                        .filter { it.isNotEmpty() }
                                                                                        .joinToString(" "),
                                                                                        fallbackText,
                                                                                        stripSig, stripObs)
                                                                                is AutoToolRouter.Pick.Failed -> {
                                                                                    notice = pick.reason
                                                                                    regenChat(listOf(extraHint,
                                                                                        "这次工具路由没连上、" +
                                                                                            "没有工具结果：正常" +
                                                                                            "回答；要办事/查实时" +
                                                                                            "明说这次没办成、卡" +
                                                                                            "在哪，能答先答，不" +
                                                                                            "让用户换模型或换说" +
                                                                                            "法，不冒充已执行。")
                                                                                        .filter { it.isNotEmpty() }
                                                                                        .joinToString(" "),
                                                                                        fallbackText,
                                                                                        stripSig, stripObs)
                                                                                }
                                                                                is AutoToolRouter.Pick.Tools -> {
                                                                                    val sig = toolLoopSignature(
                                                                                        pick.calls)
                                                                                    if (sig.isNotEmpty() &&
                                                                                            sig == warnedLoopSig) {
                                                                                        finishRegen(
                                                                                            (if (fallbackText.isBlank())
                                                                                                "" else fallbackText +
                                                                                                "\n\n") +
                                                                                                "连续相同工具调用" +
                                                                                                "没有进展，已停下。" +
                                                                                                "补充一句我换方法" +
                                                                                                "接着办。",
                                                                                            "相同调用无进展，已停下")
                                                                                    } else {
                                                                                        pendingLoopSig = sig
                                                                                        val items =
                                                                                            toolQueueItemsFromCalls(
                                                                                                pickTools, pick.calls,
                                                                                                lastUser)
                                                                                        val argHints = items
                                                                                            .filterIsInstance<
                                                                                                ToolQueueItem.Failed>()
                                                                                            .map { it.argRetryHint }
                                                                                            .filter { it.isNotBlank() }
                                                                                            .joinToString("；")
                                                                                        val fbPlan =
                                                                                            planToolQueueFallback(items)
                                                                                        if (fbPlan.allFallback) {
                                                                                            val plan =
                                                                                                planToolLoopFallback(
                                                                                                    fbPlan, ++loopRound,
                                                                                                    ToolLoopEntry.REGEN)
                                                                                            regenLedgerHistory =
                                                                                                plan.historyMessages
                                                                                            if (plan.brakeTerminal) {
                                                                                                finishRegen(
                                                                                                    (if (fallbackText.isBlank()) ""
                                                                                                     else fallbackText + "\n\n") +
                                                                                                        "连续相同调用没有进展，已停下。补充一句我换方法接着办。",
                                                                                                    "相同调用无进展，已停下")
                                                                                            } else regenLoopReturn(
                                                                                                listOf(plan.observation,
                                                                                                    argHints,
                                                                                                    plan.summary)
                                                                                                    .filter {
                                                                                                        it.isNotEmpty() }
                                                                                                    .joinToString(" "),
                                                                                                fallbackText, "", "")
                                                                                        } else {
                                                                                            executeToolQueue(
                                                                                                fbPlan.executable,
                                                                                                null, lastUser,
                                                                                                entry = ToolLoopEntry.REGEN,
                                                                                                onOutcome = { outcome ->
                                                                                                    val plan =
                                                                                                        planToolLoopNext(
                                                                                                            outcome,
                                                                                                            ++loopRound,
                                                                                                            listOf(
                                                                                                                fbPlan.observation,
                                                                                                                argHints)
                                                                                                                .filter {
                                                                                                                    it.isNotEmpty() }
                                                                                                                .joinToString(" "),
                                                                                                            signature =
                                                                                                                pendingLoopSig,
                                                                                                            entry = ToolLoopEntry.REGEN)
                                                                                                    regenLedgerHistory =
                                                                                                        plan.historyMessages
                                                                                                    val fb =
                                                                                                        formatToolQueueResults(
                                                                                                            outcome.results)
                                                                                                    if (isToolLoopNoProgress(
                                                                                                            lastLoopSig,
                                                                                                            lastLoopObs,
                                                                                                            pendingLoopSig,
                                                                                                            plan.observation,
                                                                                                            ToolLoopEntry.REGEN)) {
                                                                                                        if (warnedLoopSig ==
                                                                                                                pendingLoopSig) {
                                                                                                            finishRegen(fb +
                                                                                                                "\n\n连续相同" +
                                                                                                                "工具调用得到" +
                                                                                                                "相同结果，没" +
                                                                                                                "有进展，已停" +
                                                                                                                "下。补充一句" +
                                                                                                                "我换方法接着办。",
                                                                                                                "相同调用无进展")
                                                                                                        } else {
                                                                                                            warnedLoopSig =
                                                                                                                pendingLoopSig
                                                                                                            lastLoopSig =
                                                                                                                pendingLoopSig
                                                                                                            lastLoopObs =
                                                                                                                plan.observation
                                                                                                            regenLoopReturn(
                                                                                                                plan.summary +
                                                                                                                    TOOL_LOOP_NO_PROGRESS_HINT,
                                                                                                                fb, pendingLoopSig,
                                                                                                                plan.observation)
                                                                                                        }
                                                                                                    } else {
                                                                                                        lastLoopSig =
                                                                                                            pendingLoopSig
                                                                                                        lastLoopObs =
                                                                                                            plan.observation
                                                                                                        regenLoopReturn(
                                                                                                            plan.summary, fb,
                                                                                                            pendingLoopSig,
                                                                                                            plan.observation)
                                                                                                    }
                                                                                                })
                                                                                        }
                                                                                    }
                                                                                }
                                                                            }
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                            when (regenDecision.mode) {
                                                                EntryToolRouting.Mode.PICK_FIRST ->
                                                                    regenPick("", "", "", "")
                                                                EntryToolRouting.Mode.TEXT_ONLY ->
                                                                    regenChat(regenDecision.reason +
                                                                        "不要声称没真办的事已办成。",
                                                                        "", "", "")
                                                                EntryToolRouting.Mode.NATIVE_TOOLS ->
                                                                    regenChat("", "", "", "")
                                                            }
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
                                                            internalTextOnly = true,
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
            Dialog(
                onDismissRequest = { transferIndex = null },
                properties = DialogProperties(
                    dismissOnBackPress = true,
                    dismissOnClickOutside = true
                )
            ) {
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
                        Box(Modifier.fillMaxWidth().heightIn(max = 260.dp)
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
                                    color = Ink, fontSize = 14.sp,
                                    lineHeight = 20.sp)
                            }
                        }
                        Text("长按拖选文字，复制任意文段", color = SubInk,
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
