package com.xlm.aperiolite.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlm.aperiolite.tools.AgentVScreenIntegration
import com.xlm.aperiolite.tools.AgentVScreenUpdater
import com.xlm.aperiolite.tools.McpManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.Switch
import com.xlm.aperiolite.core.MuseMcpService
import com.xlm.aperiolite.tools.MuseMcpServer
import com.xlm.aperiolite.tools.MuseMcpTokenStore
import com.xlm.aperiolite.tools.MuseMcpTsnetBridge
import com.xlm.aperiolite.tools.MuseMcpTunnel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay

@Composable
internal fun AgentVScreenCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var installed by remember { mutableStateOf<AgentVScreenUpdater.Installed?>(null) }
    var running by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("正在读取副屏状态…") }

    suspend fun refresh() {
        installed = withContext(Dispatchers.IO) { AgentVScreenUpdater.installed(context) }
        val configured = McpManager.listServers(context).firstOrNull {
            it.name.equals(AgentVScreenIntegration.SERVER_NAME, ignoreCase = true)
        }
        val probe = withContext(Dispatchers.IO) {
            // Prefer the exact endpoint that already completed MCP pairing.
            // The local service may move from 18765 to 18766 when an older
            // process still owns the preferred port.
            AgentVScreenIntegration.probe(
                configured?.url ?: AgentVScreenIntegration.DEFAULT_MCP_URL
            )
        }
        // An online process is not enough: re-run initialize/tools/list so
        // stale offline state is cleared and the live tool catalogue returns.
        val discovery = if (probe.ok && configured != null) {
            withContext(Dispatchers.IO) {
                McpManager.testConnection(context, configured.name)
            }
        } else null
        running = probe.ok && (configured == null || discovery?.ok == true)
        status = when {
            installed == null -> "尚未安装 Agent-VScreen"
            !probe.ok -> "已安装，服务未运行或暂不可连接"
            configured == null -> "副屏服务在线 · 尚未接入 AP 工具"
            discovery?.ok == true -> "副屏在线 · 已同步 ${discovery.toolCount} 个工具"
            else -> "副屏接口在线，但工具同步失败：" +
                (discovery?.error ?: "未知原因").take(120)
        }
    }
    fun openVScreen() {
        if (busy) return
        scope.launch {
            busy = true
            running = false
            status = "正在打开副屏…"
            try {
                val launchIntent = context.packageManager
                    .getLaunchIntentForPackage(AgentVScreenUpdater.PACKAGE)
                if (launchIntent == null) {
                    status = "已安装，但系统未找到副屏启动入口；请检查副屏是否被停用"
                    return@launch
                }
                context.startActivity(launchIntent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                ))
                status = "已请求打开副屏，正在等待本机服务启动…"
                val configuredUrl = McpManager.listServers(context).firstOrNull {
                    it.name.equals(AgentVScreenIntegration.SERVER_NAME, ignoreCase = true)
                }?.url ?: AgentVScreenIntegration.DEFAULT_MCP_URL
                var online = false
                for (attempt in 0 until 6) {
                    delay(700)
                    val probe = withContext(Dispatchers.IO) {
                        AgentVScreenIntegration.probe(configuredUrl)
                    }
                    if (probe.ok) {
                        online = true
                        break
                    }
                }
                if (online) {
                    refresh()
                    if (running) status = "副屏已启动，MCP 接口在线"
                } else {
                    running = false
                    status = "副屏已打开，但 MCP 服务尚未上线；请检查副屏内「接入/本机 API」服务开关"
                }
            } catch (e: Exception) {
                status = "打开副屏失败：" + (e.message ?: e.javaClass.simpleName)
            } finally {
                busy = false
            }
        }
    }
    fun beginDownloadInstall() {
        if (busy) return
        scope.launch {
            busy = true
            status = "正在检查副屏发布并校验安装包…"
            val result = withContext(Dispatchers.IO) {
                AgentVScreenUpdater.checkAndDownload(context) { message ->
                    android.os.Handler(android.os.Looper.getMainLooper()).post { status = message }
                }
            }
            when (result) {
                is AgentVScreenUpdater.Result.Latest -> status = "已是最新版本：" + result.version
                is AgentVScreenUpdater.Result.Failed -> status = result.message
                is AgentVScreenUpdater.Result.Ready -> {
                    status = "已校验新版 v" + result.version + "（" +
                        (if (result.viaPatch) "增量包" else "完整包") +
                        "），正在打开系统安装器…"
                    val error = AgentVScreenUpdater.install(context, result.apk, result.sha256)
                    if (error != null) status = error
                }
            }
            val resultStatus = status
            busy = false
            refresh()
            status = resultStatus
        }
    }
    LaunchedEffect(Unit) { refresh() }

    DeviceCard("副屏 Agent-VScreen",
        listOf(Color(0xFFFFFFFF), Color(0xFFF1F7FF)),
        subtitle = status, connected = running) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Agent-VScreen 副屏", color = Color(0xFF172334),
                    fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(status, color = if (running) Color(0xFF218653) else Color(0xFF687789),
                    fontSize = 12.sp, maxLines = 2)
                if (installed != null) {
                    Text("安装版本：" + installed!!.version + " (" + installed!!.code + ")",
                        color = Color(0xFF687789), fontSize = 11.sp)
                }
            }
            Text(if (running) "运行中" else if (installed != null) "已安装" else "未安装",
                color = if (running) Color(0xFF218653) else Color(0xFF687789),
                fontSize = 11.sp,
                modifier = Modifier.background(Color(0xFFF0F4F7), RoundedCornerShape(999.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp))
        }
        if (installed == null) {
            Button(
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW,
                            Uri.parse(AgentVScreenUpdater.RELEASE_PAGE))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.onFailure { status = "无法打开副屏 Release 页面：" + it.message }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2878D0))
            ) { Text("下载最新副屏 APK") }
            OutlinedButton(
                onClick = { beginDownloadInstall() },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(if (busy) "正在校验并下载…" else "安全校验后下载并安装") }
            Text("从你的 Agent-VScreen 最新 Release 获取 APK；下载后先校验固定签名，再交给系统安装器确认。APK 不会打进 AP 安装包。",
                color = Color(0xFF687789), fontSize = 11.sp)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { openVScreen() },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                ) { Text(if (busy) "正在打开…" else "打开副屏") }
                OutlinedButton(
                    onClick = { beginDownloadInstall() },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                ) { Text(if (busy) "处理中…" else "检查更新") }
            }
            OutlinedButton(
                onClick = {
                    if (!busy) scope.launch {
                        busy = true
                        status = "正在刷新…"
                        try { refresh() }
                        finally { busy = false }
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text("刷新状态") }
        }
    }
    }
    MuseMcpCard()
}


@Composable
private fun MuseMcpCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var publicUrlInput by remember { mutableStateOf("") }
    var publicMcpUrl by remember { mutableStateOf("") }
    var tokenValue by remember { mutableStateOf("") }
    var showToken by remember { mutableStateOf(false) }
    var tsnetState by remember { mutableStateOf(MuseMcpTsnetBridge.currentState()) }
    var status by remember { mutableStateOf("正在读取 AP MCP 服务状态…") }
    var busy by remember { mutableStateOf(false) }

    fun copyText(label: String, value: String) {
        if (value.isBlank()) {
            status = "$label 为空，无法复制"
            return
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) {
            status = "系统剪贴板不可用"
            return
        }
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        status = "已复制$label"
    }

    suspend fun refreshState(revealToken: Boolean = false) {
        val loaded = withContext(Dispatchers.IO) {
            val st = MuseMcpTokenStore.state(context)
            val isRunning = MuseMcpService.isRunning()
            val tunnel = MuseMcpTunnel.status(context, isRunning)
            val tok = if (revealToken && st.hasToken) {
                MuseMcpTokenStore.revealOrCreate(context).orEmpty()
            } else ""
            Triple(st, tunnel, tok)
        }
        enabled = loaded.first.enabled
        running = loaded.second.localRunning
        if (publicUrlInput.isBlank() && loaded.second.publicBaseUrl.isNotBlank()) {
            publicUrlInput = loaded.second.publicBaseUrl
        }
        publicMcpUrl = loaded.second.mcpUrl
        if (revealToken) tokenValue = loaded.third
        else if (!loaded.first.hasToken) tokenValue = ""
        status = loaded.second.summary
    }

    LaunchedEffect(context) {
        refreshState(revealToken = true)
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        MuseMcpTsnetBridge.setStateListener { next ->
            mainHandler.post {
                tsnetState = next
                if (next.publicBaseUrl.isNotBlank()) {
                    publicUrlInput = next.publicBaseUrl
                    publicMcpUrl = next.mcpUrl
                }
                if (next.reason.isNotBlank()) {
                    status = next.reason
                }
            }
        }
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { MuseMcpTsnetBridge.setStateListener(null) }
    }

    val badgeText = when {
        !running -> "已关闭"
        tsnetState.phase == MuseMcpTsnetBridge.Phase.CONNECTED -> "运行中"
        tsnetState.phase == MuseMcpTsnetBridge.Phase.STARTING -> "连接中"
        tsnetState.phase == MuseMcpTsnetBridge.Phase.AUTH_REQUIRED -> "需登录"
        tsnetState.phase == MuseMcpTsnetBridge.Phase.RETRYING -> "重试中"
        tsnetState.phase == MuseMcpTsnetBridge.Phase.FAILED -> "失败"
        publicMcpUrl.isNotBlank() -> "待验证"
        else -> "本地已开"
    }
    val badgeColor = when {
        !running -> Color(0xFF687789)
        tsnetState.phase == MuseMcpTsnetBridge.Phase.CONNECTED -> Color(0xFF218653)
        tsnetState.phase == MuseMcpTsnetBridge.Phase.AUTH_REQUIRED ||
            tsnetState.phase == MuseMcpTsnetBridge.Phase.RETRYING ||
            tsnetState.phase == MuseMcpTsnetBridge.Phase.STARTING -> Color(0xFFB26A00)
        tsnetState.phase == MuseMcpTsnetBridge.Phase.FAILED -> Color(0xFFB3261E)
        else -> Color(0xFF687789)
    }
    val maskedToken = when {
        tokenValue.isBlank() -> "尚未生成（开启服务或点重置令牌生成）"
        showToken -> tokenValue
        else -> tokenValue.take(6) + "••••••••••••" + tokenValue.takeLast(4)
    }

    DeviceCard("Muse 直连",
        listOf(Color(0xFFFFFFFF), Color(0xFFF4F1FF)),
        subtitle = badgeText + " · " + status,
        connected = running && tsnetState.phase == MuseMcpTsnetBridge.Phase.CONNECTED) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("AP MCP 服务（Muse 直连令牌）", color = Color(0xFF172334),
                    fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(status, color = badgeColor, fontSize = 12.sp)
            }
            Text(badgeText, color = badgeColor, fontSize = 11.sp,
                modifier = Modifier.background(Color(0xFFF0F4F7), RoundedCornerShape(999.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("开启 AP MCP 服务", color = Color(0xFF172334),
                    fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text("默认关闭；仅监听 127.0.0.1:${MuseMcpServer.PORT}，绝不暴露 NodeServer 8765。",
                    color = Color(0xFF687789), fontSize = 11.sp)
            }
            Switch(
                checked = enabled && running,
                enabled = !busy,
                onCheckedChange = { turnOn ->
                    if (busy) return@Switch
                    busy = true
                    scope.launch {
                        val msg = withContext(Dispatchers.IO) {
                            if (turnOn) {
                                MuseMcpService.start(context)
                            } else {
                                MuseMcpService.stop(context)
                                "AP MCP 服务已关闭，公网访问已停止"
                            }
                        }
                        refreshState(revealToken = true)
                        status = msg
                        busy = false
                    }
                }
            )
        }

        Text("普通聊天、悬浮光点和工作流仍默认使用 AP 自身模型，仅在主聊天明确委派时才调用 Muse。危险/支付/删除/写操作必须经过 AP 本机确认。",
            color = Color(0xFF687789), fontSize = 11.sp)

        OutlinedTextField(
            value = publicUrlInput,
            onValueChange = { publicUrlInput = it },
            label = { Text("公网 HTTPS MCP 地址（Tailscale Funnel）") },
            placeholder = { Text("https://<your-node>.ts.net") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    if (busy) return@Button
                    busy = true
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            MuseMcpTunnel.savePublicUrl(context, publicUrlInput)
                        }
                        refreshState(revealToken = false)
                        status = res.second
                        busy = false
                    }
                },
                enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2878D0))
            ) { Text("保存地址") }
            OutlinedButton(
                onClick = {
                    val urlToCopy = publicMcpUrl.ifBlank { MuseMcpTunnel.mcpUrlFor(publicUrlInput) }
                    copyText("公网 MCP 地址", urlToCopy)
                },
                enabled = !busy && (publicMcpUrl.isNotBlank() || publicUrlInput.isNotBlank()),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("复制地址") }
        }

        if (publicMcpUrl.isNotBlank()) {
            Text("完整接入地址：$publicMcpUrl", color = Color(0xFF172334), fontSize = 11.sp)
        }
        if (tsnetState.phase == MuseMcpTsnetBridge.Phase.AUTH_REQUIRED && tsnetState.authUrl.isNotBlank()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(tsnetState.authUrl))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure { status = "无法打开 Tailscale 登录页：${it.message}" }
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB26A00))
                ) { Text("打开授权链接") }
                OutlinedButton(
                    onClick = { copyText("Tailscale 登录链接", tsnetState.authUrl) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                ) { Text("复制登录链接") }
            }
        }

        if (tsnetState.phase == MuseMcpTsnetBridge.Phase.AUTH_REQUIRED) {
            OutlinedButton(
                onClick = {
                    if (busy) return@OutlinedButton
                    busy = true
                    val next = MuseMcpTsnetBridge.start(context, MuseMcpServer.PORT)
                    tsnetState = next
                    status = "正在使用已登录的 Tailscale 状态重新建立 Funnel…"
                    scope.launch {
                        kotlinx.coroutines.delay(600)
                        refreshState(revealToken = false)
                        busy = false
                    }
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text("登录完成，重试生成公网地址") }
        }

        Text("访问令牌（Bearer Token · Android Keystore 加密存储）",
            color = Color(0xFF172334), fontSize = 12.sp, fontWeight = FontWeight.Medium)
        Text(maskedToken, color = Color(0xFF44546A), fontSize = 12.sp,
            modifier = Modifier.fillMaxWidth()
                .background(Color(0xFFF4F6F9), RoundedCornerShape(10.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { showToken = !showToken },
                enabled = !busy && tokenValue.isNotBlank(),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text(if (showToken) "隐藏令牌" else "显示令牌") }
            OutlinedButton(
                onClick = { copyText("访问令牌", tokenValue) },
                enabled = !busy && tokenValue.isNotBlank(),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("复制令牌") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    if (busy) return@OutlinedButton
                    busy = true
                    scope.launch {
                        val newTok = withContext(Dispatchers.IO) {
                            MuseMcpTokenStore.rotate(context)
                        }
                        if (newTok != null) {
                            tokenValue = newTok
                            showToken = true
                            status = "令牌已重置，旧令牌已立即失效"
                        } else {
                            status = "令牌重置失败，请稍后重试"
                        }
                        busy = false
                    }
                },
                enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("重置令牌") }
            OutlinedButton(
                onClick = {
                    if (busy) return@OutlinedButton
                    busy = true
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            MuseMcpService.stop(context)
                            MuseMcpTokenStore.disableAndRevoke(context)
                        }
                        tokenValue = ""
                        showToken = false
                        refreshState(revealToken = false)
                        status = "服务已关闭并撤销令牌"
                        busy = false
                    }
                },
                enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("关闭并撤销") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { copyText("Tailscale Funnel 命令", MuseMcpTunnel.funnelCommand()) },
                enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("复制隧道命令") }
            OutlinedButton(
                onClick = {
                    if (busy) return@OutlinedButton
                    busy = true
                    status = "正在检测本地与公网连通性…"
                    scope.launch {
                        val probe = withContext(Dispatchers.IO) {
                            MuseMcpTunnel.probeBoth(publicUrlInput)
                        }
                        status = probe.summary
                        busy = false
                    }
                },
                enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("检测连通性") }
        }
        Text("隧道命令：${MuseMcpTunnel.funnelCommand()}。如需检测公网连通性，请先在 Tailscale 中启用 HTTPS Funnel。",
            color = Color(0xFF687789), fontSize = 11.sp)
    }
}
}
