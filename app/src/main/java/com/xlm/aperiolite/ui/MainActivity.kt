package com.xlm.aperiolite.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.xlm.aperiolite.core.*
import com.xlm.aperiolite.data.*
import com.xlm.aperiolite.tools.*
import com.xlm.aperiolite.voice.SentenceSpeaker
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

// AP2 独有布局「光轨台面」：只有聊天、工作两区，不做多余分组；无侧边栏、无悬浮光点。
// 大标题台面 + 聊天/工作两区 + 光轨时间轴 + 底部悬浮浮岛。
private val Cream = Color(0xFFFFF6EA)
private val SkyBg = Color(0xFFE3F0FF)
private val Ink = Color(0xFF243447)
private val SubInk = Color(0xFF7A8AA0)
private val Accent = Color(0xFF5BA8E6)
private val AccentLight = Color(0xFF8FC7F2)
private val BusyAmber = Color(0xFFFFC46B)
private val Coral = Color(0xFFFF7A6B)
private val PinkCard = Color(0xFFFFE3EC)
private val PinkNode = Color(0xFFF49AC1)
private val ChipColors = listOf(
    Color(0xFFFFD9E2), Color(0xFFFFE9B8), Color(0xFFD6EBFF), Color(0xFFCDEEDD)
)
private val ToolTemplates = mapOf(
    "开应用" to "打开", "闹钟" to "明天早上7点闹钟",
    "天气" to "今天天气怎么样"
)

class MainActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // 闹钟到点提醒要通知权限（Android 13+），没给也不崩，只是提醒可能不弹
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent { App() }
    }

    @Composable
    fun App() {
        val store = remember { Store(this) }
        val speaker = remember { SentenceSpeaker(this) }
        val tools = remember { defaultTools { store.city } }
        var msgs by remember { mutableStateOf(store.loadHistory()) }
        var input by remember { mutableStateOf("") }
        var showSettings by remember { mutableStateOf(false) }
        var zone by remember { mutableStateOf("chat") } // 只有聊天/工作两区
        var busy by remember { mutableStateOf(false) }
        var pending by remember { mutableStateOf<Pair<Tool, String>?>(null) }
        var pendingWorkId by remember { mutableStateOf<Long?>(null) }
        var workPages by remember { mutableStateOf(store.loadWorkPages()) }
        var openWorkId by remember { mutableStateOf<Long?>(null) }
        var transferIndex by remember { mutableStateOf<Int?>(null) }
        var base by remember { mutableStateOf(store.baseUrl) }
        var key by remember { mutableStateOf(store.apiKey) }
        var model by remember { mutableStateOf(store.model) }
        var city by remember { mutableStateOf(store.city) }
        val listState = rememberLazyListState()

        DisposableEffect(Unit) {
            onDispose { speaker.shutdown(); cancelStream() }
        }
        LaunchedEffect(msgs.size, msgs.lastOrNull()?.text?.length) {
            if (msgs.isNotEmpty()) listState.animateScrollToItem(msgs.lastIndex)
        }

        fun send() {
            val text = input.trim()
            if (text.isEmpty() || busy) return
            // 聊天区全能力日常用；工作区发出的算重任务长任务，先建工作页跟踪
            val isWork = zone == "work"
            input = ""; Stop.reset(); zone = "chat"
            msgs = msgs + Msg("user", text); store.saveHistory(msgs)
            var workId: Long? = null
            if (isWork) {
                val page = WorkPage(
                    id = System.currentTimeMillis(),
                    title = text.take(18),
                    createdAt = java.text.SimpleDateFormat(
                        "M月d日 HH:mm", java.util.Locale.CHINA
                    ).format(java.util.Date()),
                    context = msgs.filter { it.text.isNotBlank() }.takeLast(30)
                )
                workId = page.id
                workPages = listOf(page) + workPages
                store.saveWorkPages(workPages)
                openWorkId = page.id
            }
            fun syncWorkPage() {
                val id = workId ?: return
                workPages = workPages.map {
                    if (it.id == id) it.copy(
                        context = msgs.filter { m -> m.text.isNotBlank() }.takeLast(30)
                    ) else it
                }
                store.saveWorkPages(workPages)
            }
            val tool = DirectRouter.route(text, tools)
            if (tool != null) {
                pendingWorkId = workId
                pending = tool to text
            } else {
                busy = true
                var reply = ""
                msgs = msgs + Msg("assistant", "")
                streamChat(store, tools, msgs.dropLast(1), heavy = isWork,
                    onChunk = { chunk ->
                        // 流式片段只更新界面，不逐片存盘（去抖：结束才存）
                        reply += chunk; speaker.feed(chunk)
                        msgs = msgs.dropLast(1) + Msg("assistant", reply)
                    },
                    onDone = {
                        busy = false; speaker.flush()
                        if (reply.isBlank()) {
                            msgs = msgs.dropLast(1) +
                                Msg("assistant", "模型没返回内容，换个说法或检查模型配置")
                        }
                        store.saveHistory(msgs); syncWorkPage()
                    },
                    onErr = { err ->
                        busy = false; speaker.stop()
                        msgs = msgs.dropLast(1) + Msg("assistant", err)
                        store.saveHistory(msgs); syncWorkPage()
                    },
                    onToolCall = { nameEn, args ->
                        // 第二层：模型挑的工具同样走确认闸门
                        busy = false; speaker.stop()
                        val hit = toolFromModelCall(tools, nameEn, args)
                        if (hit != null) {
                            msgs = if (reply.isBlank()) msgs.dropLast(1)
                                else msgs.dropLast(1) + Msg("assistant", reply)
                            pending = hit
                        } else {
                            msgs = msgs.dropLast(1) +
                                Msg("assistant", "模型想调用不认识的工具（$nameEn），未执行")
                        }
                        store.saveHistory(msgs); syncWorkPage()
                    })
            }
        }

        MaterialTheme {
            Column(
                Modifier.fillMaxSize()
                    .background(Brush.verticalGradient(listOf(Cream, SkyBg)))
                    .padding(horizontal = 16.dp)
            ) {
                Spacer(Modifier.height(18.dp))
                // 状态行
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (busy) "AP2 · 执行中" else "AP2 · 本机待命",
                        color = SubInk, fontSize = 13.sp
                    )
                    Spacer(Modifier.weight(1f))
                    Box(
                        Modifier.clip(RoundedCornerShape(14.dp))
                            .background(Color.White.copy(alpha = 0.8f))
                            .clickable { showSettings = !showSettings }
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                    ) { Text(if (showSettings) "回台面" else "设置", color = Ink, fontSize = 13.sp) }
                }
                Spacer(Modifier.height(10.dp))
                // 大标题 + 光球
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (zone == "work") "办到" else "今天想", color = Ink, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                        Text(if (zone == "work") "哪了？" else "办什么？", color = Ink, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                    }
                    Orb(busy)
                }
                Spacer(Modifier.height(14.dp))
                // 聊天 / 工作 两区切换（就两区，不再分组）
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                        .background(Color.White.copy(alpha = 0.65f)).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf("chat" to "聊天", "work" to "工作").forEach { (id, label) ->
                        Box(
                            Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                                .background(if (zone == id) Accent else Color.Transparent)
                                .clickable { zone = id; showSettings = false }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                                color = if (zone == id) Color.White else Ink)
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (zone == "work") "重任务、长任务放这里，多步骤跟踪到底"
                    else "普通聊天全能力都在这，日常直接说",
                    color = SubInk, fontSize = 12.sp
                )
                Spacer(Modifier.height(10.dp))
                // 台面卡：聊天/工作两区共用，设置原地替换
                Box(
                    Modifier.weight(1f).fillMaxWidth()
                        .clip(RoundedCornerShape(28.dp))
                        .background(Color.White.copy(alpha = 0.72f))
                        .padding(16.dp)
                ) {
                    if (showSettings) {
                        Column(
                            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("设置", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            OutlinedTextField(base, { base = it }, label = { Text("接口地址（OpenAI 兼容）") },
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp))
                            OutlinedTextField(key, { key = it }, label = { Text("API 密钥（系统保险柜加密存）") },
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp))
                            OutlinedTextField(model, { model = it }, label = { Text("模型") },
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp))
                            OutlinedTextField(city, { city = it }, label = { Text("常用城市（查天气用）") },
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp))
                            // 没有手动开关：模型支持工具就自动开，纯聊天自动关
                            Text(
                                ModelToolSupport.statusText(model, store.learnedToolSupport()),
                                color = SubInk, fontSize = 13.sp
                            )
                            Text("直达工具不靠模型，任何模型都能开应用、设闹钟、查天气",
                                color = SubInk, fontSize = 13.sp)
                            Button(
                                onClick = {
                                    store.baseUrl = base; store.apiKey = key; store.model = model
                                    store.city = city
                                    showSettings = false
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().height(50.dp)
                            ) { Text("保存", fontSize = 16.sp) }
                        }
                    } else if (zone == "work") {
                        WorkZone(
                            tools, workPages, openWorkId,
                            onPick = { template -> input = template; zone = "chat" },
                            onOpen = { openWorkId = it },
                            onBack = { openWorkId = null },
                            onDelete = { id ->
                                workPages = workPages.filter { it.id != id }
                                store.saveWorkPages(workPages)
                                openWorkId = null
                            },
                            onResume = { page ->
                                msgs = page.context
                                store.saveHistory(msgs)
                                zone = "chat"; openWorkId = null
                            }
                        )
                    } else if (msgs.isEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("普通聊天全能力都在这。点一张卡或直接说；强度大的长按对话转工作区。", color = SubInk, fontSize = 14.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                QuickCard("查天气", "直达，不绕路", ChipColors[2], Modifier.weight(1f)) {
                                    input = "今天天气怎么样"
                                }
                                QuickCard("设闹钟", "确认后执行", ChipColors[1], Modifier.weight(1f)) {
                                    input = "明天早上7点闹钟"
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                QuickCard("打开应用", "说名字就行", ChipColors[0], Modifier.weight(1f)) {
                                    input = "打开"
                                }
                                QuickCard("日常聊天", "全能力都在这", ChipColors[3], Modifier.weight(1f)) {
                                    input = "你好"
                                }
                            }
                        }
                    } else {
                        // 光轨时间轴
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                            itemsIndexed(msgs) { i, m -> TimelineMsg(m) { transferIndex = i } }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                // 底部悬浮浮岛
                Row(
                    Modifier.fillMaxWidth()
                        .shadow(10.dp, RoundedCornerShape(32.dp))
                        .clip(RoundedCornerShape(32.dp))
                        .background(Color.White.copy(alpha = 0.95f))
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        Modifier.size(44.dp).clip(CircleShape)
                            .background(if (busy) Coral else Coral.copy(alpha = 0.35f))
                            .clickable { Stop.stop(); speaker.stop(); cancelStream(); busy = false },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(Modifier.size(13.dp).clip(RoundedCornerShape(3.dp)).background(Color.White))
                    }
                    OutlinedTextField(
                        input, { input = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("跟 AP2 说一句话…", color = SubInk) },
                        shape = RoundedCornerShape(24.dp),
                        singleLine = false, maxLines = 3
                    )
                    Box(
                        Modifier.size(48.dp).clip(CircleShape)
                            .background(Brush.linearGradient(listOf(AccentLight, Accent)))
                            .clickable { send() },
                        contentAlignment = Alignment.Center
                    ) { Text("↑", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
                }
                Spacer(Modifier.height(16.dp))
            }


            // 长按对话菜单：转工作，带上下文新建工作页
            transferIndex?.let { idx ->
                val contextMsgs = msgs.take(idx + 1).filter { it.text.isNotBlank() }.takeLast(30)
                Dialog(onDismissRequest = { transferIndex = null }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White) {
                        Column(
                            Modifier.padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Text("转到工作区", color = Ink,
                                fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "带上最近 ${contextMsgs.size} 条上下文，在工作区新建一个工作页，" +
                                    "聊天区原对话不动。",
                                color = SubInk, fontSize = 15.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedButton(
                                    onClick = { transferIndex = null },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).height(50.dp)
                                ) { Text("取消", color = Ink) }
                                Button(
                                    onClick = {
                                        val title = (contextMsgs.lastOrNull { it.role == "user" }
                                            ?.text ?: contextMsgs.lastOrNull()?.text ?: "工作页")
                                            .take(18)
                                        val page = WorkPage(
                                            id = System.currentTimeMillis(),
                                            title = title,
                                            createdAt = java.text.SimpleDateFormat(
                                                "M月d日 HH:mm", java.util.Locale.CHINA
                                            ).format(java.util.Date()),
                                            context = contextMsgs
                                        )
                                        workPages = listOf(page) + workPages
                                        store.saveWorkPages(workPages)
                                        transferIndex = null
                                        openWorkId = page.id
                                        zone = "work"
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).height(50.dp)
                                ) { Text("转工作") }
                            }
                        }
                    }
                }
            }

            // 确认卡：写清将执行什么，取消零副作用
            pending?.let { (tool, text) ->
                Dialog(onDismissRequest = { pending = null }) {
                    Surface(shape = RoundedCornerShape(28.dp), color = Color.White) {
                        Column(
                            Modifier.padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Text("确认执行 · ${tool.name}", color = Ink,
                                fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Text(tool.describe(text), color = SubInk, fontSize = 15.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedButton(
                                    onClick = { pending = null },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).height(50.dp)
                                ) { Text("取消", color = Ink) }
                                Button(
                                    onClick = {
                                        val t = tool; val txt = text
                                        pending = null; busy = true
                                        Thread {
                                            val r = runToolSafely(t, this@MainActivity, txt)
                                            runOnUiThread {
                                                busy = false
                                                TaskLog.log(
                                                    "$txt -> " + if (r.ok) "成功" else "失败"
                                                )
                                                msgs = msgs + Msg("assistant", r.text)
                                                store.saveHistory(msgs)
                                                pendingWorkId?.let { id ->
                                                    workPages = workPages.map {
                                                        if (it.id == id) it.copy(
                                                            context = msgs.filter { m -> m.text.isNotBlank() }.takeLast(30)
                                                        ) else it
                                                    }
                                                    store.saveWorkPages(workPages)
                                                }
                                                pendingWorkId = null
                                            }
                                        }.start()
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.weight(1f).height(50.dp)
                                ) { Text("执行") }
                            }
                        }
                    }
                }
            }
        }
    }


    /** 工作区：工作页（聊天长按转入）+ 工具卡 + 任务日志。和聊天区并列，就这两区。 */
    @Composable
    private fun WorkZone(
        tools: List<Tool>,
        workPages: List<WorkPage>,
        openWorkId: Long?,
        onPick: (String) -> Unit,
        onOpen: (Long) -> Unit,
        onBack: () -> Unit,
        onDelete: (Long) -> Unit,
        onResume: (WorkPage) -> Unit
    ) {
        val openPage = workPages.firstOrNull { it.id == openWorkId }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (openPage != null) {
                // 工作页详情：带入的上下文原样在页里
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("‹ 工作区", color = Accent, fontSize = 15.sp,
                        modifier = Modifier.clickable { onBack() }.padding(4.dp))
                    Spacer(Modifier.weight(1f))
                    Text(openPage.createdAt, color = SubInk, fontSize = 12.sp)
                }
                Text(openPage.title, color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("上下文 ${openPage.context.size} 条", color = SubInk, fontSize = 13.sp)
                openPage.context.forEach { m -> TimelineMsg(m) { } }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(
                        onClick = { onDelete(openPage.id) },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).height(50.dp)
                    ) { Text("删除工作页", color = Coral) }
                    Button(
                        onClick = { onResume(openPage) },
                        colors = ButtonDefaults.buttonColors(containerColor = Accent),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).height(50.dp)
                    ) { Text("带上下文回聊天") }
                }
                return@Column
            }
            Text("工作页（重任务 / 长任务）", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text("在工作区底部发一句话就新建一个重任务页；聊天里强度大的也可长按转进来。普通聊天不用进这里。",
                color = SubInk, fontSize = 13.sp)
            if (workPages.isEmpty()) {
                Text("还没有工作页。在聊天区长按一条对话，选「转工作」，就会带上下文在这里新建一页。",
                    color = SubInk, fontSize = 14.sp)
            } else {
                workPages.forEach { page ->
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                            .background(Color(0xFFD6EBFF))
                            .clickable { onOpen(page.id) }.padding(16.dp)
                    ) {
                        Text(page.title, color = Ink, fontSize = 16.sp,
                            fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(4.dp))
                        Text("${page.createdAt} · 上下文 ${page.context.size} 条",
                            color = SubInk, fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text("直达工具（确认后执行）", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            tools.chunked(2).forEachIndexed { row, pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    pair.forEachIndexed { col, tool ->
                        QuickCard(
                            tool.name, tool.description,
                            ChipColors[(row * 2 + col) % ChipColors.size],
                            Modifier.weight(1f)
                        ) { onPick(ToolTemplates[tool.name] ?: tool.name) }
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(4.dp))
            // 通道策略：面向所有人，优先已有通道；办不了才中文引导开启，不写死只 Shizuku。
            Text("办事通道（优先已有）", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            val channelStatuses = remember { ChannelPolicy.probe(this@MainActivity) }
            channelStatuses.forEach { st ->
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                        .background(Color.White.copy(alpha = 0.65f)).padding(16.dp)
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
                    if (!st.ready && st.channel != Channel.DIRECT) {
                        Spacer(Modifier.height(6.dp))
                        ChannelPolicy.guideSteps(st.channel, st.state).forEachIndexed { i, step ->
                            Text("${i + 1}. $step", color = SubInk, fontSize = 13.sp)
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    startActivity(
                                        ChannelPolicy.guideIntent(this@MainActivity, st.channel)
                                    )
                                }
                            },
                            shape = RoundedCornerShape(16.dp)
                        ) { Text("去开启", color = Accent) }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text("任务日志", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            if (TaskLog.entries.isEmpty()) {
                Text("还没办过事。在聊天区说一句话，或点上面的工具卡。",
                    color = SubInk, fontSize = 14.sp)
            } else {
                TaskLog.entries.asReversed().forEach { e ->
                    Text(e, color = SubInk, fontSize = 14.sp)
                }
            }
        }
    }

    @Composable
    private fun Orb(busy: Boolean) {
        Box(contentAlignment = Alignment.Center) {
            Box(
                Modifier.size(84.dp).clip(CircleShape)
                    .border(3.dp, Color.White.copy(alpha = 0.7f), CircleShape)
            )
            Box(
                Modifier.size(68.dp).clip(CircleShape)
                    .background(
                        if (busy) Brush.linearGradient(listOf(BusyAmber, Coral))
                        else Brush.linearGradient(listOf(AccentLight, Accent))
                    ),
                contentAlignment = Alignment.Center
            ) { Text("AP2", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
        }
    }

    @Composable
    private fun QuickCard(
        title: String, desc: String, color: Color,
        modifier: Modifier = Modifier, onClick: () -> Unit
    ) {
        Column(
            modifier.clip(RoundedCornerShape(20.dp)).background(color)
                .clickable { onClick() }.padding(16.dp)
        ) {
            Text(title, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(desc, color = SubInk, fontSize = 13.sp)
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun TimelineMsg(m: Msg, onLongPress: () -> Unit = {}) {
        val isUser = m.role == "user"
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            // 光轨节点
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(24.dp).clip(CircleShape)
                        .border(3.dp, if (isUser) Color(0xFFFFD9E2) else Color(0xFFD6EBFF), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier.size(12.dp).clip(CircleShape)
                            .background(if (isUser) PinkNode else Accent)
                    )
                }
                Box(Modifier.width(3.dp).height(28.dp).background(Color(0xFFBFD9F2)))
            }
            Spacer(Modifier.width(10.dp))
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(18.dp))
                    .background(if (isUser) PinkCard else Color.White)
                    .combinedClickable(onClick = {}, onLongClick = onLongPress)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(
                    if (isUser) "我" else "AP2",
                    color = if (isUser) Color(0xFFB05A7E) else Accent, fontSize = 12.sp
                )
                Spacer(Modifier.height(2.dp))
                Text(m.text.ifEmpty { "…" }, color = Ink, fontSize = 15.sp)
            }
        }
    }

    @Volatile private var currentCall: Call? = null

    fun cancelStream() {
        try { currentCall?.cancel() } catch (_: Exception) { }
        currentCall = null
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS) // 慢模型首字慢也不断
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun streamChat(
        store: Store, tools: List<Tool>, history: List<Msg>, heavy: Boolean = false,
        onChunk: (String) -> Unit, onDone: () -> Unit, onErr: (String) -> Unit,
        onToolCall: (String, String) -> Unit
    ) {
        if (store.apiKey.isBlank()) { onErr("请先在设置填 API 密钥"); return }
        if (!store.baseUrl.startsWith("http")) { onErr("接口地址不对，请在设置检查"); return }
        // 自动判断：支持/未知带工具，纯聊天不带；未知模型报错说不支持就自动关重试一次并记住
        fun attempt(withTools: Boolean) {
        val arr = JSONArray()
        arr.put(JSONObject().put("role", "system").put("content",
            if (heavy) "你是 AP2，现在是工作区的重任务/长任务模式：先拆步骤，多步推进，每步验证结果，没完成就明说卡在哪，不要假装完成。危险操作等用户确认。"
            else "你是 AP2，普通聊天全能力：能聊也能办事，能直达的工具直接用，失败明说，不要假装成功。"))
        historyForModel(history).forEach {
            arr.put(JSONObject().put("role", it.role).put("content", it.text))
        }
        val bodyObj = JSONObject().put("model", store.model).put("messages", arr)
            .put("stream", true)
        if (withTools) bodyObj.put("tools", toolsJson(tools))
        val req = Request.Builder()
            .url(store.baseUrl.trimEnd('/') + "/chat/completions")
            .header("Authorization", "Bearer " + store.apiKey)
            .post(bodyObj.toString().toRequestBody("application/json".toMediaType())).build()
        val call = httpClient.newCall(req)
        currentCall = call
        call.enqueue(object : Callback {
            override fun onFailure(c: Call, e: IOException) {
                if (Stop.stopped || c.isCanceled()) return
                runOnUiThread { onErr("网络失败：" + (e.message ?: "连不上")) }
            }

            override fun onResponse(c: Call, r: Response) {
                if (!r.isSuccessful) {
                    val detail = try { r.body?.string()?.take(500) } catch (_: Exception) { null }
                    // 模型不支持工具：自动关掉、记住、不用工具重试一次，用户无感
                    if (withTools && !Stop.stopped &&
                        ModelToolSupport.looksLikeToolsUnsupported(r.code, detail)
                    ) {
                        store.learnToolSupport(false)
                        attempt(false)
                        return
                    }
                    runOnUiThread {
                        onErr("请求失败 " + r.code + if (detail.isNullOrBlank()) "" else "：" + detail.take(200))
                    }
                    return
                }
                if (withTools) store.learnToolSupport(true)
                var toolName = ""
                val toolArgs = StringBuilder()
                try {
                    r.body?.source()?.let { src ->
                        while (!src.exhausted() && !Stop.stopped) {
                            val line = src.readUtf8Line() ?: break
                            if (!line.startsWith("data:")) continue
                            val data = line.removePrefix("data:").trim()
                            if (data == "[DONE]") break
                            try {
                                val delta = JSONObject(data).getJSONArray("choices")
                                    .getJSONObject(0).getJSONObject("delta")
                                val content = delta.optString("content")
                                if (content.isNotEmpty()) runOnUiThread { onChunk(content) }
                                val calls = delta.optJSONArray("tool_calls")
                                if (calls != null && calls.length() > 0) {
                                    val fn = calls.getJSONObject(0).optJSONObject("function")
                                    if (fn != null) {
                                        val n = fn.optString("name")
                                        if (n.isNotEmpty()) toolName = n
                                        toolArgs.append(fn.optString("arguments"))
                                    }
                                }
                            } catch (_: Exception) { }
                        }
                    }
                } catch (e: Exception) {
                    if (!Stop.stopped && !c.isCanceled()) {
                        runOnUiThread { onErr("读取回复失败：" + (e.message ?: "")) }
                    }
                    return
                }
                runOnUiThread {
                    when {
                        Stop.stopped || c.isCanceled() -> onDone()
                        toolName.isNotEmpty() -> onToolCall(toolName, toolArgs.toString())
                        else -> onDone()
                    }
                }
            }
        })
        }
        attempt(store.modelToolsAuto())
    }
}
