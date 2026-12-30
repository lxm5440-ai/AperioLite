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
import com.xlm.aperiolite.tools.MuseMcpOAuth
import androidx.browser.customtabs.CustomTabsIntent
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
        running = probe.ok
        // An online process is not enough: re-run initialize/tools/list so
        // stale offline state is cleared and the live tool catalogue returns.
        val discovery = if (probe.ok && configured != null) {
            withContext(Dispatchers.IO) {
                McpManager.testConnection(context, configured.name)
            }
        } else null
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

    Column(
        Modifier.fillMaxWidth()
            .background(Color.White.copy(alpha = 0.88f), RoundedCornerShape(20.dp))
            .border(1.dp, Color(0xFFE7ECF2), RoundedCornerShape(20.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Agent-VScreen 副屏", color = Color(0xFF172334),
                    fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(status, color = if (running) Color(0xFF218653) else Color(0xFF687789),
                    fontSize = 12.sp)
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
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2878D0))
            ) { Text("下载最新副屏 APK") }
            OutlinedButton(
                onClick = { beginDownloadInstall() },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
            ) { Text(if (busy) "正在校验并下载…" else "安全校验后下载并安装") }
            Text("从你的 Agent-VScreen 最新 Release 获取 APK；下载后先校验固定签名，再交给系统安装器确认。APK 不会打进 AP 安装包。",
                color = Color(0xFF687789), fontSize = 11.sp)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { openVScreen() },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                ) { Text(if (busy) "正在打开…" else "打开副屏") }
                OutlinedButton(
                    onClick = { beginDownloadInstall() },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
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
                modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
            ) { Text("刷新状态") }
        }
    }
    MuseMcpCard()
}


@Composable
private fun MuseMcpCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var serverUrl by remember { mutableStateOf("") }
    var authUrl by remember { mutableStateOf("") }
    var tokenUrl by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf("") }
    var scopes by remember { mutableStateOf("") }
    var resource by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("正在读取 Muse 授权状态…") }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(context) {
        val loaded = withContext(Dispatchers.IO) {
            MuseMcpOAuth.loadConfig(context) to MuseMcpOAuth.status(context)
        }
        loaded.first?.let {
            serverUrl = it.serverUrl; authUrl = it.authorizationEndpoint
            tokenUrl = it.tokenEndpoint; clientId = it.clientId
            scopes = it.scopes; resource = it.resource
        }
        status = loaded.second
    }

    Column(
        Modifier.fillMaxWidth()
            .background(Color.White.copy(alpha = 0.88f), RoundedCornerShape(20.dp))
            .border(1.dp, Color(0xFFE7ECF2), RoundedCornerShape(20.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Text("Muse 任务代理（可选）", color = Color(0xFF172334),
            fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text(status, color = Color(0xFF687789), fontSize = 12.sp)
        Text("只在你明确委派任务时使用远程 MCP。普通聊天、消息发送和悬浮光点始终使用 AP 自身模型；未配置或断开时不影响 AP。",
            color = Color(0xFF687789), fontSize = 12.sp)
        OutlinedTextField(serverUrl, { serverUrl = it }, label = { Text("远程 MCP 地址（HTTPS）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(authUrl, { authUrl = it }, label = { Text("OAuth Authorization Endpoint（HTTPS）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(tokenUrl, { tokenUrl = it }, label = { Text("OAuth Token Endpoint（HTTPS）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(clientId, { clientId = it }, label = { Text("OAuth Client ID（公开客户端，不填 Client Secret）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(scopes, { scopes = it }, label = { Text("OAuth Scopes（空格分隔）") },
            modifier = Modifier.fillMaxWidth(), minLines = 1)
        OutlinedTextField(resource, { resource = it },
            label = { Text("Resource / Audience（可选，MCP 服务要求时填写）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        Text("回调地址固定为：${MuseMcpOAuth.REDIRECT_URI}。请在 OAuth 服务端登记此 Public Client 回调，并启用 Authorization Code + PKCE（S256）。",
            color = Color(0xFF687789), fontSize = 11.sp)
        Text("服务端地址、授权端点、令牌端点、Client ID 和 Scope 需由 Muse 服务端提供；AP 不会猜测或伪造连接信息。",
            color = Color(0xFF687789), fontSize = 11.sp)
        Button(
            onClick = {
                if (busy) return@Button
                busy = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        MuseMcpOAuth.saveConfig(context, MuseMcpOAuth.Config(
                            serverUrl.trim(), authUrl.trim(), tokenUrl.trim(), clientId.trim(), scopes.trim(),
                            resource = resource.trim()))
                    }
                    status = result.message
                    busy = false
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2878D0))
        ) { Text("保存 OAuth / MCP 配置") }
        Button(
            onClick = {
                if (busy) return@Button
                busy = true
                scope.launch {
                    try {
                        val savedResult = withContext(Dispatchers.IO) {
                            MuseMcpOAuth.saveConfig(context, MuseMcpOAuth.Config(
                                serverUrl.trim(), authUrl.trim(), tokenUrl.trim(),
                                clientId.trim(), scopes.trim(), resource = resource.trim()))
                        }
                        if (!savedResult.ok) {
                            status = savedResult.message
                            return@launch
                        }
                        val auth = withContext(Dispatchers.IO) {
                            MuseMcpOAuth.beginAuthorization(context)
                        }
                        if (!auth.ok) status = auth.message
                        else {
                            status = "正在打开 OAuth 授权页面…"
                            CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(auth.message))
                        }
                    } catch (e: Exception) {
                        status = "无法启动授权：" + (e.message ?: e.javaClass.simpleName).take(120)
                    } finally { busy = false }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2878D0))
        ) { Text(if (busy) "处理中…" else "连接 Muse（浏览器 OAuth 授权）") }
        OutlinedButton(
            onClick = {
                if (busy) return@OutlinedButton
                busy = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) { MuseMcpOAuth.disconnect(context) }
                    status = result.message
                    busy = false
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
        ) { Text("断开 Muse 授权") }
        OutlinedButton(
            onClick = {
                if (busy) return@OutlinedButton
                busy = true
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            MuseMcpOAuth.retryVerification(context)
                        }
                        status = result.message
                    } finally { busy = false }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
        ) { Text("重试连接验证 / 同步工具") }
        OutlinedButton(
            onClick = {
                if (!busy) scope.launch {
                    status = withContext(Dispatchers.IO) { MuseMcpOAuth.status(context) }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
        ) { Text("刷新连接状态") }
    }
}
