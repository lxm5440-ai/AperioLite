package com.xlm.aperiolite.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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

// AP2 独有布局「光轨台面」：无侧边栏、无顶部胶囊、无悬浮光点。
// 大标题台面 + 左侧光轨时间轴 + 能力胶囊横滑 + 底部悬浮浮岛。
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
    "天气" to "今天天气怎么样", "口腔录入" to "口腔录入 "
)

class MainActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContent { App() }
    }

    @Composable
    fun App() {
        val store = remember { Store(this) }
        val speaker = remember { SentenceSpeaker(this) }
        val tools = remember { defaultTools() }
        var msgs by remember { mutableStateOf(store.loadHistory()) }
        var input by remember { mutableStateOf("") }
        var showSettings by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var pending by remember { mutableStateOf<Pair<Tool, String>?>(null) }
        var base by remember { mutableStateOf(store.baseUrl) }
        var key by remember { mutableStateOf(store.apiKey) }
        var model by remember { mutableStateOf(store.model) }
        val listState = rememberLazyListState()

        LaunchedEffect(msgs.size, msgs.lastOrNull()?.text?.length) {
            if (msgs.isNotEmpty()) listState.animateScrollToItem(msgs.lastIndex)
        }

        fun send() {
            val text = input.trim()
            if (text.isEmpty() || busy) return
            input = ""; Stop.reset()
            msgs = msgs + Msg("user", text); store.saveHistory(msgs)
            val tool = DirectRouter.route(text, tools)
            if (tool != null) {
                pending = tool to text
            } else {
                busy = true
                var reply = ""
                msgs = msgs + Msg("assistant", "")
                streamChat(store, msgs.dropLast(1),
                    onChunk = { chunk ->
                        reply += chunk; speaker.feed(chunk)
                        msgs = msgs.dropLast(1) + Msg("assistant", reply)
                        store.saveHistory(msgs)
                    },
                    onDone = { busy = false },
                    onErr = { err ->
                        busy = false
                        msgs = msgs.dropLast(1) + Msg("assistant", err)
                        store.saveHistory(msgs)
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
                        Text("今天想", color = Ink, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                        Text("办什么？", color = Ink, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                    }
                    Orb(busy)
                }
                Spacer(Modifier.height(14.dp))
                // 能力胶囊横滑
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CapabilityScanner.scan(tools).forEachIndexed { i, name ->
                        Box(
                            Modifier.clip(RoundedCornerShape(17.dp))
                                .background(ChipColors[i % ChipColors.size])
                                .clickable { input = ToolTemplates[name] ?: name }
                                .padding(horizontal = 18.dp, vertical = 8.dp)
                        ) { Text(name, color = Ink, fontSize = 14.sp) }
                    }
                }
                Spacer(Modifier.height(14.dp))
                // 台面卡：唯一内容区，设置抽屉原地替换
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
                            OutlinedTextField(key, { key = it }, label = { Text("API 密钥") },
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp))
                            OutlinedTextField(model, { model = it }, label = { Text("模型") },
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp))
                            Text("纯聊天模型只能聊天，工具任务请选支持工具调用的模型",
                                color = SubInk, fontSize = 13.sp)
                            Button(
                                onClick = {
                                    store.baseUrl = base; store.apiKey = key; store.model = model
                                    showSettings = false
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth().height(50.dp)
                            ) { Text("保存", fontSize = 16.sp) }
                        }
                    } else if (msgs.isEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("点一张卡，或直接说一句话", color = SubInk, fontSize = 14.sp)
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
                                QuickCard("录入口腔", "一步写入", ChipColors[3], Modifier.weight(1f)) {
                                    input = "口腔录入 "
                                }
                            }
                        }
                    } else {
                        // 光轨时间轴
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                            items(msgs) { m -> TimelineMsg(m) }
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
                            .clickable { Stop.stop(); speaker.stop(); busy = false },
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
                                        val r = tool.run(this@MainActivity, text)
                                        TaskLog.log("$text -> $r")
                                        msgs = msgs + Msg("assistant", r)
                                        store.saveHistory(msgs)
                                        pending = null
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

    @Composable
    private fun TimelineMsg(m: Msg) {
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

    fun streamChat(
        store: Store, history: List<Msg>,
        onChunk: (String) -> Unit, onDone: () -> Unit, onErr: (String) -> Unit
    ) {
        if (store.apiKey.isBlank()) { onErr("请先在设置填 API 密钥"); return }
        val arr = JSONArray()
        history.forEach { arr.put(JSONObject().put("role", it.role).put("content", it.text)) }
        val body = JSONObject().put("model", store.model).put("messages", arr)
            .put("stream", true).toString()
        val req = Request.Builder()
            .url(store.baseUrl.trimEnd('/') + "/chat/completions")
            .header("Authorization", "Bearer " + store.apiKey)
            .post(body.toRequestBody("application/json".toMediaType())).build()
        OkHttpClient().newCall(req).enqueue(object : Callback {
            override fun onFailure(c: Call, e: IOException) {
                runOnUiThread { onErr("网络失败：" + e.message) }
            }
            override fun onResponse(c: Call, r: Response) {
                r.body?.source()?.let { src ->
                    while (!src.exhausted() && !Stop.stopped) {
                        val line = src.readUtf8Line() ?: break
                        if (line.startsWith("data:") && !line.contains("[DONE]")) {
                            try {
                                val d = JSONObject(line.removePrefix("data:").trim())
                                    .getJSONArray("choices").getJSONObject(0)
                                    .getJSONObject("delta").optString("content")
                                if (d.isNotEmpty()) runOnUiThread { onChunk(d) }
                            } catch (_: Exception) { }
                        }
                    }
                }
                runOnUiThread {
                    if (!r.isSuccessful) onErr("请求失败 " + r.code) else onDone()
                }
            }
        })
    }
}
