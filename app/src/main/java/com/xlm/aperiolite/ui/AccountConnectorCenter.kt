package com.xlm.aperiolite.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.xlm.aperiolite.BuildConfig
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.tools.GithubConnector
import com.xlm.aperiolite.tools.ConnectorMaintenanceWorker
import com.xlm.aperiolite.tools.GithubOAuthDeviceFlow
import java.util.concurrent.atomic.AtomicBoolean
import com.xlm.aperiolite.tools.GmailAuthorizationActivity
import com.xlm.aperiolite.tools.MailConnectorFacade
import com.xlm.aperiolite.tools.McpManager
import kotlinx.coroutines.delay

/**
 * 轻量、细线条、透明背景的「账号与连接器」管理中心。
 * 严格委托给 GithubConnector、McpManager、MailConnectorFacade 与 ConnectorRegistry，
 * 不直接操作底层 SecretStore 或 Ap1State，也不伪造任何 OAuth 连接成功状态。
 */
@Composable
fun AccountConnectorCenter(
    accentColor: Color = Accent,
    dangerColor: Color = Coral,
    inkColor: Color = Ink,
    subInkColor: Color = SubInk,
    onNotice: (String) -> Unit,
    onOpenUrl: (String) -> Unit = {},
    onChanged: () -> Unit = {}
) {
    val ctx = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    fun runUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }
    fun persistGithubHealth(ok: Boolean, error: String = "") {
        Store.putStringSync(ctx, ConnectorMaintenanceWorker.KEY_GITHUB_OK, ok.toString())
        Store.putStringSync(ctx, ConnectorMaintenanceWorker.KEY_GITHUB_CHECKED_AT,
            System.currentTimeMillis().toString())
        Store.putStringSync(ctx, ConnectorMaintenanceWorker.KEY_GITHUB_ERROR, error.take(240))
    }

    var refreshTick by remember { mutableIntStateOf(0) }
    var connectorStatusTick by remember { mutableIntStateOf(0) }
    val mcpServers = remember(refreshTick) { McpManager.listServers(ctx) }

    // GitHub 状态
    val store = remember { Store(ctx) }
    var ghUser by remember(refreshTick) { mutableStateOf(store.accountId("github")) }
    var ghToken by remember { mutableStateOf("") }
    var ghBusy by remember { mutableStateOf(false) }
    var ghCheckBusy by remember { mutableStateOf(false) }
    var ghVerified by remember { mutableStateOf(false) }
    var ghDetail by remember { mutableStateOf("") }
    var ghConfirmDisconnect by remember { mutableStateOf(false) }
    var githubExpanded by remember { mutableStateOf(false) }
    var ghClientId by remember(refreshTick) {
        mutableStateOf(
            Store.liteString(ctx, "github_oauth_client_id", "").orEmpty()
                .ifBlank { BuildConfig.GITHUB_OAUTH_CLIENT_ID.trim() }
        )
    }
    var ghOAuthBusy by remember { mutableStateOf(false) }
    var ghOAuthStatus by remember { mutableStateOf("") }
    var ghOAuthUserCode by remember { mutableStateOf("") }
    val ghOAuthCancelled = remember { AtomicBoolean(false) }

    // MCP 状态
    var showMcpEditor by remember { mutableStateOf(false) }
    var editingMcp by remember { mutableStateOf<McpManager.McpServerView?>(null) }
    var mcpDeleteTarget by remember { mutableStateOf<McpManager.McpServerView?>(null) }
    var mcpBusyName by remember { mutableStateOf<String?>(null) }
    var discoveredToolsMap by remember {
        mutableStateOf<Map<String, List<McpManager.McpToolInfo>>>(emptyMap())
    }
    var expandedMcpName by remember { mutableStateOf<String?>(null) }

    // Gmail / Outlook 配置弹窗
    var editingMailProvider by remember { mutableStateOf<MailConnectorFacade.Provider?>(null) }
    var expandedMailProvider by remember { mutableStateOf<MailConnectorFacade.Provider?>(null) }
    var disconnectMailTarget by remember { mutableStateOf<MailConnectorFacade.Provider?>(null) }
    var mailBusyId by remember { mutableStateOf<String?>(null) }
    var mcpPrefill by remember { mutableStateOf<OneTapConnectorHelper.DetectedCredential.McpEndpoint?>(null) }

    val lineColor = SettingsVisuals.borderColor

    fun startGithubDeviceFlow(clientIdInput: String = ghClientId) {
        val clientId = clientIdInput.trim()
        if (clientId.isBlank()) {
            githubExpanded = true
            onNotice("请先填写 GitHub OAuth App Client ID（或复制后点「从剪贴板识别」）")
            return
        }
        if (ghOAuthBusy) {
            onNotice("GitHub 授权正在进行中，请在浏览器输入验证码")
            return
        }
        if (!Store.putStringSync(ctx, "github_oauth_client_id", clientId)) {
            onNotice("Client ID 保存失败，请重试")
            return
        }
        ghClientId = clientId
        ghOAuthCancelled.set(false)
        ghOAuthBusy = true
        githubExpanded = true
        ghOAuthStatus = "正在向 GitHub 申请设备授权码…"
        AppExecutors.launch {
            val deviceResult = GithubOAuthDeviceFlow.requestDeviceCode(clientId)
            if (deviceResult.isFailure) {
                val message = deviceResult.exceptionOrNull()?.message ?: "设备授权申请失败"
                runUi { ghOAuthBusy = false; ghOAuthStatus = message }
                return@launch
            }
            val device = deviceResult.getOrThrow()
            runUi {
                ghOAuthUserCode = device.userCode
                // 自动复制设备码，打开授权页后直接粘贴即可
                copyToClipboard(ctx, device.userCode)
                ghOAuthStatus = "设备码已自动复制：${device.userCode}\n请在打开的 GitHub 页面粘贴并确认授权"
                onNotice("设备码已复制：${device.userCode}，请在浏览器粘贴")
                onOpenUrl(device.verificationUri)
            }
            var interval = device.intervalSeconds
            val expiresAt = System.currentTimeMillis() + device.expiresInSeconds * 1000L
            while (!ghOAuthCancelled.get() && System.currentTimeMillis() < expiresAt) {
                try {
                    Thread.sleep(interval * 1000L)
                } catch (e: InterruptedException) {
                    runUi {
                        ghOAuthBusy = false
                        ghOAuthStatus = "授权等待已中断"
                    }
                    return@launch
                }
                if (ghOAuthCancelled.get()) break
                when (val poll = GithubOAuthDeviceFlow.poll(clientId, device.deviceCode, interval)) {
                    GithubOAuthDeviceFlow.PollResult.Pending -> Unit
                    is GithubOAuthDeviceFlow.PollResult.SlowDown -> interval = poll.nextIntervalSeconds
                    GithubOAuthDeviceFlow.PollResult.Expired -> {
                        runUi {
                            ghOAuthBusy = false
                            ghOAuthStatus = "设备验证码已过期，请重新开始授权"
                        }
                        return@launch
                    }
                    GithubOAuthDeviceFlow.PollResult.Denied -> {
                        runUi {
                            ghOAuthBusy = false
                            ghOAuthStatus = "你拒绝了 GitHub 授权"
                        }
                        return@launch
                    }
                    is GithubOAuthDeviceFlow.PollResult.Failed -> {
                        runUi {
                            ghOAuthBusy = false
                            ghOAuthStatus = poll.message
                        }
                        return@launch
                    }
                    is GithubOAuthDeviceFlow.PollResult.Authorized -> {
                        val status = GithubConnector.verifyConnection(ctx, poll.accessToken)
                        if (!status.ok || status.login.isBlank()) {
                            runUi {
                                ghOAuthBusy = false
                                ghOAuthStatus = "授权成功但账号验证失败：${status.error}"
                            }
                            return@launch
                        }
                        val saved = GithubConnector.updateCredential(
                            ctx, status.login, poll.accessToken,
                            poll.refreshToken, poll.expiresInSeconds,
                            poll.refreshTokenExpiresInSeconds
                        )
                        runUi {
                            ghOAuthBusy = false
                            if (saved.first) {
                                ghVerified = true
                                persistGithubHealth(true, "")
                                store.markAccountVerified("github")
                                ghUser = status.login
                                ghVerified = true
                                ghToken = ""
                                ghOAuthUserCode = ""
                                ghDetail = "OAuth 已连接：@${status.login}（${status.scopes.joinToString(", ").ifBlank { "权限由 GitHub 授权页决定" }}）"
                                ghOAuthStatus = "GitHub 官方 OAuth 授权完成，令牌已加密保存。"
                                refreshTick++
                                onChanged()
                                onNotice("GitHub OAuth 连接成功：@${status.login}")
                            } else {
                                ghOAuthStatus = saved.second
                            }
                        }
                        return@launch
                    }
                }
            }
            if (ghOAuthCancelled.get()) {
                runUi { ghOAuthBusy = false; ghOAuthStatus = "已取消授权" }
            } else if (System.currentTimeMillis() >= expiresAt) {
                runUi { ghOAuthBusy = false; ghOAuthStatus = "授权等待超时，请重新开始" }
            }
        }
    }

    fun builtInMailClientId(provider: MailConnectorFacade.Provider): String = when (provider) {
        MailConnectorFacade.Provider.GMAIL -> BuildConfig.GMAIL_OAUTH_CLIENT_ID.trim()
        MailConnectorFacade.Provider.OUTLOOK -> BuildConfig.OUTLOOK_OAUTH_CLIENT_ID.trim()
    }

    fun startMailOneTap(provider: MailConnectorFacade.Provider) {
        val st = MailConnectorFacade.status(ctx, provider)
        if (!st.clientConfigured) {
            val builtIn = builtInMailClientId(provider)
            if (builtIn.isNotBlank()) {
                val cfg = MailConnectorFacade.OAuthConfig(
                    provider = provider,
                    clientId = builtIn,
                    redirectUri = OneTapConnectorHelper.defaultRedirectUri(provider.id),
                    tenantId = "common",
                    scopes = provider.defaultScopes
                )
                val (ok, msg) = MailConnectorFacade.saveConfig(ctx, cfg)
                if (!ok) {
                    editingMailProvider = provider
                    onNotice(msg)
                    return
                }
                refreshTick++
                onChanged()
            }
        }
        if (provider == MailConnectorFacade.Provider.GMAIL) {
            // Gmail 走 Google 原生授权（包名+签名校验），不走浏览器自定义 scheme，
            // 避开 400 invalid_request；配置已在上方保存（内置或已填 Client ID）。
            if (MailConnectorFacade.status(ctx, provider).clientConfigured) {
                onNotice("正在打开 Google 授权…")
                ctx.startActivity(Intent(ctx, GmailAuthorizationActivity::class.java))
            } else {
                editingMailProvider = provider
                onNotice("请先确认 Gmail 的 Client ID")
            }
            return
        }
        val url = MailConnectorFacade.beginAuthorization(ctx, provider)
        if (url != null) {
            copyToClipboard(ctx, url)
            onNotice("已发起 ${provider.displayName} 授权，正在打开浏览器")
            onOpenUrl(url)
        } else {
            editingMailProvider = provider
            onNotice("请先确认 ${provider.displayName} 的 Client ID 与 Redirect URI")
        }
    }

    fun importFromClipboard() {
        val raw = readClipboardText(ctx)
        if (raw.isBlank()) {
            onNotice("剪贴板为空，可先复制令牌、Client ID 或 MCP 地址")
            return
        }
        when (val detected = OneTapConnectorHelper.parseClipboardCredential(raw)) {
            is OneTapConnectorHelper.DetectedCredential.GithubToken -> {
                ghToken = detected.token
                githubExpanded = true
                ghBusy = true
                onNotice("已识别 GitHub 访问令牌，正在校验账号…")
                AppExecutors.launch {
                    val st = GithubConnector.verifyConnection(ctx, detected.token)
                    runUi {
                        ghBusy = false
                        if (st.ok && st.login.isNotBlank()) {
                            val saved = GithubConnector.updateCredential(ctx, st.login, detected.token)
                            if (saved.first) {
                                store.markAccountVerified("github")
                                ghUser = st.login
                                ghToken = ""
                                ghDetail = "已一键连接：@${st.login}（${st.tokenType}）"
                                refreshTick++
                                onChanged()
                                onNotice("GitHub 一键连接成功：@${st.login}")
                            } else {
                                ghDetail = saved.second
                                onNotice(saved.second)
                            }
                        } else {
                            ghDetail = "令牌验证失败：${st.error}"
                            onNotice(ghDetail)
                        }
                    }
                }
            }
            is OneTapConnectorHelper.DetectedCredential.GithubClientId -> {
                onNotice("已识别 GitHub OAuth Client ID，正在一键发起授权…")
                startGithubDeviceFlow(detected.clientId)
            }
            is OneTapConnectorHelper.DetectedCredential.GmailClientId -> {
                val cfg = MailConnectorFacade.OAuthConfig(
                    provider = MailConnectorFacade.Provider.GMAIL,
                    clientId = detected.clientId,
                    redirectUri = OneTapConnectorHelper.defaultRedirectUri("gmail"),
                    tenantId = "common",
                    scopes = MailConnectorFacade.Provider.GMAIL.defaultScopes
                )
                val (ok, msg) = MailConnectorFacade.saveConfig(ctx, cfg)
                if (ok) {
                    refreshTick++
                    onChanged()
                    onNotice("已保存 Gmail Client ID，正在打开授权页…")
                    startMailOneTap(MailConnectorFacade.Provider.GMAIL)
                } else {
                    onNotice(msg)
                }
            }
            is OneTapConnectorHelper.DetectedCredential.McpEndpoint -> {
                editingMcp = null
                mcpPrefill = detected
                showMcpEditor = true
                onNotice("已识别 MCP 地址：${detected.name}，确认后即可保存")
            }
            null -> {
                onNotice("未识别出令牌、Client ID 或合法 MCP 地址")
            }
        }
    }

    // Validate saved credentials automatically when this screen is opened.
    // The periodic worker keeps the same connections maintained when the UI is closed.
    // Reflect worker-updated connection state while this screen remains open.
    // This only reloads local status; it does not send additional network requests.
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000L)
            if (store.accountConfigured("github") && !ghCheckBusy && !ghBusy && !ghOAuthBusy) {
                val latestOk = Store.liteString(
                    ctx, ConnectorMaintenanceWorker.KEY_GITHUB_OK, "false"
                ) == "true"
                val latestError = Store.liteString(
                    ctx, ConnectorMaintenanceWorker.KEY_GITHUB_ERROR, ""
                ).orEmpty()
                ghVerified = latestOk
                ghDetail = if (latestOk) {
                    "连接正常：@${store.accountId("github")}"
                } else {
                    "连接暂不可用：${latestError.ifBlank { "等待后台检查" }}"
                }
            }
            connectorStatusTick++
        }
    }

    LaunchedEffect(Unit) {
        val hasGithub = store.accountConfigured("github")
        val gmailBeforeCheck = MailConnectorFacade.status(ctx, MailConnectorFacade.Provider.GMAIL)
        val shouldCheckGmail = gmailBeforeCheck.clientConfigured &&
            gmailBeforeCheck.state !in setOf(
                MailConnectorFacade.HealthState.NEEDS_SIGN_IN,
                MailConnectorFacade.HealthState.NEEDS_CLIENT_CONFIG,
                MailConnectorFacade.HealthState.TOKEN_UNREADABLE
            )
        if (hasGithub || shouldCheckGmail) {
            ghCheckBusy = hasGithub
            AppExecutors.launch {
                val githubStatus = if (hasGithub) GithubConnector.verifyConnection(ctx) else null
                if (shouldCheckGmail) {
                    MailConnectorFacade.checkConnection(ctx, MailConnectorFacade.Provider.GMAIL)
                }
                runUi {
                    if (githubStatus != null) {
                        ghVerified = githubStatus.ok
                        persistGithubHealth(githubStatus.ok, githubStatus.error)
                        ghDetail = if (githubStatus.ok) {
                            "连接正常：@${githubStatus.login}（${githubStatus.tokenType}）"
                        } else {
                            "连接暂不可用：${githubStatus.error}"
                        }
                    }
                    ghCheckBusy = false
                    refreshTick++
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // ================= 一键快捷连接 =================
        val ghHasCredentials = store.accountConfigured("github")
        val ghConnected = ghVerified
        val ghHasClient = ghClientId.trim().isNotBlank()
        val gmailSt = remember(refreshTick, connectorStatusTick) {
            MailConnectorFacade.status(ctx, MailConnectorFacade.Provider.GMAIL)
        }
        Column(
            Modifier.fillMaxWidth().settingsSurface()
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "快捷连接",
                    color = inkColor,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "从剪贴板识别",
                    color = accentColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { importFromClipboard() }
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OneTapChip(
                    title = "GitHub",
                    statusLabel = when {
                        ghOAuthBusy -> "授权中…"
                        ghCheckBusy -> "自动检查中"
                        ghConnected -> "连接正常"
                        ghHasCredentials -> "连接异常"
                        ghHasClient -> "一键授权"
                        else -> "去配置"
                    },
                    connected = ghConnected,
                    ready = ghHasClient,
                    accentColor = accentColor,
                    inkColor = inkColor,
                    subInkColor = subInkColor,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        when {
                            ghConnected || ghHasCredentials -> githubExpanded = true
                            ghHasClient -> startGithubDeviceFlow()
                            else -> githubExpanded = true
                        }
                    }
                )
                val gmailReady = gmailSt.clientConfigured || builtInMailClientId(MailConnectorFacade.Provider.GMAIL).isNotBlank()
                OneTapChip(
                    title = "Gmail",
                    statusLabel = when {
                        gmailSt.state == MailConnectorFacade.HealthState.EXPIRED &&
                            (gmailSt.lastError.contains("已撤销") ||
                                gmailSt.lastError.contains("无效") ||
                                gmailSt.lastError.contains("重新授权")) -> "需要授权"
                        gmailSt.state == MailConnectorFacade.HealthState.EXPIRED -> "后台续期中"
                        gmailSt.state == MailConnectorFacade.HealthState.TOKEN_UNREADABLE ||
                            gmailSt.state == MailConnectorFacade.HealthState.NEEDS_SIGN_IN -> "需要授权"
                        gmailSt.lastError.contains("已撤销") ||
                            gmailSt.lastError.contains("无效") -> "需要授权"
                        gmailSt.onlineCheckedAtMs > 0L && gmailSt.lastError.isNotBlank() -> "服务暂不可用"
                        gmailSt.onlineCheckedAtMs > 0L -> "在线正常"
                        gmailSt.state == MailConnectorFacade.HealthState.CONNECTED -> "已授权"
                        gmailReady -> "一键授权"
                        else -> "去配置"
                    },
                    // Local authorization and current API reachability are separate states.
                    connected = gmailSt.state == MailConnectorFacade.HealthState.CONNECTED &&
                        !gmailSt.lastError.contains("已撤销") &&
                        !gmailSt.lastError.contains("无效"),
                    ready = gmailReady,
                    accentColor = accentColor,
                    inkColor = inkColor,
                    subInkColor = subInkColor,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        when {
                            gmailSt.state == MailConnectorFacade.HealthState.CONNECTED ||
                                gmailSt.state == MailConnectorFacade.HealthState.EXPIRED ||
                                gmailSt.onlineCheckedAtMs > 0L ->
                                expandedMailProvider = MailConnectorFacade.Provider.GMAIL
                            gmailSt.state == MailConnectorFacade.HealthState.NEEDS_SIGN_IN ||
                                gmailSt.state == MailConnectorFacade.HealthState.TOKEN_UNREADABLE ->
                                startMailOneTap(MailConnectorFacade.Provider.GMAIL)
                            gmailReady ->
                                startMailOneTap(MailConnectorFacade.Provider.GMAIL)
                            else -> editingMailProvider = MailConnectorFacade.Provider.GMAIL
                        }
                    }
                )
            }
        }

        // 每个连接器只在自己的配置行展示一次，避免重复状态卡。
        // ================= GitHub =================
        Column(
            Modifier.fillMaxWidth().settingsSurface()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable { githubExpanded = !githubExpanded }
                .heightIn(min = 48.dp)
                .padding(vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(36.dp).background(Color(0xFFF1F5F9), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) { Text("⌘", color = Color(0xFF111827), fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text("GitHub", color = inkColor, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    when {
                        ghCheckBusy -> "正在自动检查连接与续期状态"
                        ghConnected -> "连接正常 · 后台自动维护"
                        ghHasCredentials -> "凭据已保存 · 连接异常，后台会自动恢复"
                        else -> "未连接 · 使用访问令牌连接"
                    },
                    color = subInkColor,
                    fontSize = 10.sp
                )
            }
            Text(if (githubExpanded) "收起 −" else "配置 ＋", color = accentColor, fontSize = 11.sp)
        }
        if (githubExpanded) {
        Text(
            "创建令牌",
            color = accentColor,
            fontSize = 11.sp,
            modifier = Modifier.clickable {
                onOpenUrl("https://github.com/settings/personal-access-tokens/new")
            }.padding(vertical = 2.dp)
        )
        Text(
            "官方 OAuth（推荐）",
            color = inkColor, fontSize = 12.sp, fontWeight = FontWeight.SemiBold
        )
        Text(
            "先创建 GitHub OAuth App，启用 Device Flow，然后填写 Client ID。无需 Client Secret；授权后令牌会加密保存。",
            color = subInkColor, fontSize = 11.sp, lineHeight = 15.sp
        )
        Text(
            "创建 OAuth App",
            color = accentColor, fontSize = 11.sp,
            modifier = Modifier.clickable {
                onOpenUrl("https://github.com/settings/developers")
            }.padding(vertical = 2.dp)
        )
        OutlinedTextField(
            value = ghClientId,
            onValueChange = { ghClientId = it.take(200) },
            singleLine = true,
            label = { Text("OAuth App Client ID", fontSize = 12.sp) },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                enabled = !ghOAuthBusy,
                onClick = { startGithubDeviceFlow() },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.weight(1f).heightIn(min = 40.dp)
            ) { Text(if (ghOAuthBusy) "等待 GitHub 授权…" else "开始 OAuth 授权", fontSize = 11.sp) }
            if (ghOAuthBusy) {
                OutlinedButton(
                    onClick = { ghOAuthCancelled.set(true) },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.heightIn(min = 40.dp)
                ) { Text("取消", fontSize = 11.sp) }
            }
        }
        if (ghOAuthStatus.isNotBlank()) {
            Text(ghOAuthStatus, color = subInkColor, fontSize = 11.sp,
                lineHeight = 15.sp)
            if (ghOAuthUserCode.isNotBlank() && ghOAuthBusy) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(SettingsVisuals.accentSoftColor)
                        .clickable {
                            copyToClipboard(ctx, ghOAuthUserCode)
                            onNotice("已复制 GitHub 设备验证码：$ghOAuthUserCode")
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        ghOAuthUserCode,
                        color = accentColor,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text("点此复制", color = subInkColor, fontSize = 11.sp)
                }
            }
        }
        OutlinedTextField(
            value = ghUser,
            onValueChange = { ghUser = it },
            singleLine = true,
            label = { Text("用户名（非邮箱）", fontSize = 12.sp) },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp)
        )
        OutlinedTextField(
            value = ghToken,
            onValueChange = { ghToken = it },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            label = {
                Text(
                    if (store.accountConfigured("github")) "新令牌（留空保留已保存）"
                    else "Personal Access Token",
                    fontSize = 12.sp
                )
            },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp)
        )
        if (ghDetail.isNotBlank()) {
            Text(ghDetail, color = subInkColor, fontSize = 11.sp, lineHeight = 16.sp)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val (ok, msg) = GithubConnector.updateCredential(ctx, ghUser, ghToken)
                    onNotice(msg)
                    if (ok) {
                        ghToken = ""
                        ghVerified = false
                        ghCheckBusy = true
                        persistGithubHealth(false, "正在验证新凭据")
                        ghDetail = "凭据已保存，正在自动验证连接…"
                        refreshTick++
                        onChanged()
                        AppExecutors.launch {
                            val checked = GithubConnector.verifyConnection(ctx)
                            runUi {
                                ghVerified = checked.ok
                                ghCheckBusy = false
                                persistGithubHealth(checked.ok, checked.error)
                                ghDetail = if (checked.ok) {
                                    "连接正常：@${checked.login}（${checked.tokenType}）"
                                } else {
                                    "连接暂不可用：${checked.error}"
                                }
                            }
                        }
                    }
                },
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("保存凭据", fontSize = 12.sp, color = accentColor, maxLines = 1) }

            OutlinedButton(
                onClick = {
                    if (ghBusy) return@OutlinedButton
                    ghBusy = true
                    ghCheckBusy = true
                    onNotice("正在验证 GitHub 连接与权限…")
                    val overrideToken = ghToken.trim().takeIf { it.isNotBlank() }
                    AppExecutors.launch {
                        val st = if (overrideToken != null) {
                            GithubConnector.verifyConnection(ctx, overrideToken)
                        } else {
                            GithubConnector.checkPermissions(ctx)
                        }
                        runUi {
                            ghBusy = false
                            ghCheckBusy = false
                            ghVerified = st.ok
                            if (overrideToken == null) persistGithubHealth(st.ok, st.error)
                            if (st.ok && overrideToken == null) {
                                store.markAccountVerified("github")
                            }
                            ghDetail = if (st.ok) {
                                val scopes = if (st.scopes.isEmpty()) "细粒度或未显式返回"
                                else st.scopes.joinToString(", ")
                                val quota = if (st.rateLimitRemaining != null && st.rateLimitTotal != null) {
                                    " · 额度 ${st.rateLimitRemaining}/${st.rateLimitTotal}"
                                } else ""
                                "已验证：@${st.login}（${st.tokenType}）· 权限：$scopes$quota"
                            } else {
                                "验证失败：${st.error}"
                            }
                            onNotice(if (st.ok) "GitHub 连接有效：@${st.login}" else st.error)
                            refreshTick++
                        }
                    }
                },
                enabled = !ghBusy,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f).heightIn(min = 36.dp)
            ) {
                Text(
                    if (ghBusy) "检查中…" else "验证权限",
                    fontSize = 12.sp,
                    color = accentColor,
                    maxLines = 1
                )
            }

            OutlinedButton(
                onClick = { ghConfirmDisconnect = true },
                enabled = store.accountConfigured("github") && !ghBusy,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f).heightIn(min = 36.dp)
            ) { Text("断开", fontSize = 12.sp, color = dangerColor, maxLines = 1) }
        }
        }

        }

        HorizontalDivider(thickness = 0.8.dp, color = lineColor)

        if (false) {
        // ================= MCP =================
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "MCP 服务器",
                color = inkColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            Text(
                "+ 新增",
                color = accentColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clickable {
                        editingMcp = null
                        showMcpEditor = true
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
        if (mcpServers.isEmpty()) {
            Text(
                "尚未添加 MCP 服务器。支持 Streamable HTTP（公网须 https），令牌加密保存。",
                color = subInkColor,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )
        } else {
            Column(Modifier.fillMaxWidth()) {
                mcpServers.forEachIndexed { idx, srv ->
                    val testing = mcpBusyName == srv.name
                    val discovered = discoveredToolsMap[srv.name]
                    Column(
                        Modifier.fillMaxWidth()
                            .settingsSurface()
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    srv.name + if (srv.hasToken) {
                                        if (srv.tokenReadable) " · 含令牌" else " · 令牌损坏"
                                    } else "",
                                    color = inkColor,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    srv.url,
                                    color = subInkColor,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Switch(
                                checked = srv.enabled,
                                onCheckedChange = { enabled ->
                                    val r = McpManager.setEnabled(ctx, srv.name, enabled)
                                    onNotice(r.message)
                                    refreshTick++
                                    onChanged()
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = accentColor,
                                    uncheckedThumbColor = Color.White,
                                    uncheckedTrackColor = lineColor
                                )
                            )
                        }
                        val metaLine = buildString {
                            if (srv.lastToolCount > 0) append("工具 ${srv.lastToolCount} 个")
                            if (srv.lastLatencyMs != null) {
                                if (isNotEmpty()) append(" · ")
                                append("${srv.lastLatencyMs}ms")
                            }
                            if (srv.lastError.isNotBlank()) {
                                if (isNotEmpty()) append(" · ")
                                append("异常：${srv.lastError}")
                            }
                        }
                        if (metaLine.isNotBlank()) {
                            Text(
                                metaLine,
                                color = if (srv.lastError.isNotBlank()) dangerColor else subInkColor,
                                fontSize = 11.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                if (testing) "测试中…" else "测试并发现工具",
                                color = if (testing) subInkColor else accentColor,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable(enabled = !testing) {
                                    mcpBusyName = srv.name
                                    AppExecutors.launch {
                                        val res = McpManager.testConnection(ctx, srv.name)
                                        runUi {
                                            mcpBusyName = null
                                            if (res.ok) {
                                                discoveredToolsMap = discoveredToolsMap + (srv.name to res.tools)
                                                expandedMcpName = srv.name
                                                onNotice("「${srv.name}」连接正常（${res.latencyMs}ms，${res.toolCount} 个工具）")
                                            } else {
                                                onNotice("「${srv.name}」连接失败：${res.error}")
                                            }
                                            refreshTick++
                                        }
                                    }
                                }
                            )
                            Text(
                                "编辑",
                                color = subInkColor,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable {
                                    editingMcp = srv
                                    showMcpEditor = true
                                }
                            )
                            Text(
                                "删除",
                                color = dangerColor,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable { mcpDeleteTarget = srv }
                            )
                        }
                        if (expandedMcpName == srv.name && !discovered.isNullOrEmpty()) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp, start = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                discovered.take(20).forEach { t ->
                                    Text(
                                        "• ${t.name}" + if (t.description.isNotBlank()) "：${t.description}" else "",
                                        color = subInkColor,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                    if (idx < mcpServers.lastIndex) {
                        HorizontalDivider(thickness = 0.5.dp, color = lineColor)
                    }
                }
            }
        }

        HorizontalDivider(thickness = 0.8.dp, color = lineColor)

        }

        // ================= Gmail & Outlook (OAuth) =================
        Text(
            "账号连接器",
            color = inkColor,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
        listOf(MailConnectorFacade.Provider.GMAIL).forEachIndexed { idx, provider ->
            val st = remember(refreshTick, connectorStatusTick, provider) {
                MailConnectorFacade.status(ctx, provider)
            }
            val isBusy = mailBusyId == provider.id
            val expanded = expandedMailProvider == provider
            val statusColor = when {
                st.onlineCheckedAtMs > 0L && st.lastError.isNotBlank() -> dangerColor
                st.onlineCheckedAtMs > 0L -> Color(0xFF238653)
                st.state == MailConnectorFacade.HealthState.TOKEN_UNREADABLE ||
                    st.state == MailConnectorFacade.HealthState.ERROR -> dangerColor
                else -> subInkColor
            }
            Column(Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            expandedMailProvider = if (expanded) null else provider
                        }
                        .padding(horizontal = 8.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(34.dp)
                            .background(SettingsVisuals.accentSoftColor, RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(if (provider == MailConnectorFacade.Provider.GMAIL) "✉" else "▦",
                            color = accentColor, fontSize = 17.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(provider.displayName, color = inkColor, fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold)
                        Text(st.summary, color = statusColor, fontSize = 10.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(if (expanded) "收起 －" else "配置  ＋",
                        color = accentColor, fontSize = 11.sp)
                }
                if (expanded) {
                    Column(
                        Modifier.fillMaxWidth()
                            .padding(start = 52.dp, end = 8.dp, bottom = 9.dp, top = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        if (!st.clientConfigured) {
                            Text(
                                "连接步骤：先创建 OAuth 应用并填写 Client ID，再生成授权链接；在浏览器登录并同意授权后会自动返回应用。",
                                color = subInkColor, fontSize = 11.sp, lineHeight = 15.sp
                            )
                            Text(
                                if (provider == MailConnectorFacade.Provider.GMAIL)
                                    "打开 Google Cloud Console · 启用 Gmail API"
                                else
                                    "打开 Microsoft Entra · 注册应用",
                                color = accentColor, fontSize = 11.sp,
                                modifier = Modifier.clickable {
                                    onOpenUrl(
                                        if (provider == MailConnectorFacade.Provider.GMAIL)
                                            "https://console.cloud.google.com/apis/credentials"
                                        else
                                            "https://entra.microsoft.com/"
                                    )
                                }
                            )
                        } else {
                            Text(
                                when {
                                    st.state == MailConnectorFacade.HealthState.EXPIRED &&
                                        (st.lastError.contains("重新授权") ||
                                            st.lastError.contains("需要重新获取授权") ||
                                            st.lastError.contains("被撤销")) ->
                                        "Google 静默续期未能恢复授权：${st.lastError}。请重新授权一次。"
                                    st.state == MailConnectorFacade.HealthState.EXPIRED &&
                                        st.lastError.isNotBlank() ->
                                        "后台静默续期遇到暂时问题：${st.lastError}。AP 会稍后自动重试，不会清除已保存的账号。"
                                    st.state == MailConnectorFacade.HealthState.EXPIRED ->
                                        "访问令牌进入提前续期窗口，AP 正在后台静默刷新；不需要手动操作。"
                                    st.state == MailConnectorFacade.HealthState.CONNECTED &&
                                        st.onlineCheckedAtMs > 0L && st.lastError.isNotBlank() ->
                                        "授权凭据仍保存在本机，但 Gmail 服务暂时无法访问：${st.lastError}。AP 会在后台继续重试；只有明确提示授权已撤销或需要交互时才重新授权。"
                                    st.state == MailConnectorFacade.HealthState.CONNECTED &&
                                        st.onlineCheckedAtMs > 0L ->
                                        "Gmail API 最近检测通过；可再次检测连接，或重新配置 OAuth 应用。"
                                    st.state == MailConnectorFacade.HealthState.CONNECTED ->
                                        "本地授权已保存，但尚未确认 Gmail API 可用；请执行在线检测。"
                                    else ->
                                        "应用配置已保存，下一步完成 Google 账号授权。"
                                },
                                color = subInkColor, fontSize = 11.sp, lineHeight = 15.sp
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                onClick = { editingMailProvider = provider },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = RoundedCornerShape(8.dp)
                            ) { Text(if (st.clientConfigured) "OAuth 配置" else "填写 Client ID", fontSize = 11.sp) }
                            val outlookNeedsReauth = provider == MailConnectorFacade.Provider.OUTLOOK &&
                                (st.state == MailConnectorFacade.HealthState.TOKEN_UNREADABLE ||
                                    (st.state == MailConnectorFacade.HealthState.EXPIRED &&
                                        listOf("重新授权", "Refresh Token", "invalid_grant",
                                            "AADSTS700082", "AADSTS700084", "interaction_required")
                                            .any { st.lastError.contains(it, ignoreCase = true) }))
                            if (st.clientConfigured &&
                                (st.state == MailConnectorFacade.HealthState.NEEDS_SIGN_IN ||
                                    outlookNeedsReauth)) {
                                OutlinedButton(
                                    onClick = {
                                        if (provider == MailConnectorFacade.Provider.GMAIL) {
                                            onNotice("正在打开 Google 授权…")
                                            ctx.startActivity(
                                                Intent(ctx, GmailAuthorizationActivity::class.java)
                                            )
                                        } else {
                                            val url = MailConnectorFacade.beginAuthorization(ctx, provider)
                                            if (url != null) {
                                                copyToClipboard(ctx, url)
                                                onNotice("已创建 PKCE 授权请求，正在打开浏览器")
                                                onOpenUrl(url)
                                            } else onNotice("无法创建授权请求，请检查 Client ID 与 Redirect URI")
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.heightIn(min = 32.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) { Text(if (outlookNeedsReauth) "重新连接" else "开始连接", fontSize = 11.sp) }
                            }
                            if (st.state == MailConnectorFacade.HealthState.CONNECTED) {
                                OutlinedButton(
                                    onClick = {
                                        if (isBusy) return@OutlinedButton
                                        mailBusyId = provider.id
                                        AppExecutors.launch {
                                            val result = MailConnectorFacade.checkConnection(ctx, provider)
                                            runUi {
                                                mailBusyId = null
                                                refreshTick++
                                                onNotice(result.text)
                                            }
                                        }
                                    },
                                    enabled = !isBusy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.heightIn(min = 32.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) { Text(if (isBusy) "检测中…" else "在线检测", fontSize = 11.sp) }
                            }
                            if (st.state == MailConnectorFacade.HealthState.TOKEN_UNREADABLE ||
                                (st.state == MailConnectorFacade.HealthState.EXPIRED &&
                                    (st.lastError.contains("重新授权") ||
                                        st.lastError.contains("需要重新获取授权") ||
                                        st.lastError.contains("被撤销")))) {
                                OutlinedButton(
                                    onClick = {
                                        onNotice("正在重新获取 Gmail 访问令牌…")
                                        ctx.startActivity(Intent(ctx, GmailAuthorizationActivity::class.java))
                                    },
                                    enabled = !isBusy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.heightIn(min = 32.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) { Text("重新授权", fontSize = 11.sp) }
                            }
                            if (st.clientConfigured || st.state != MailConnectorFacade.HealthState.NEEDS_CLIENT_CONFIG) {
                                Text("断开", color = dangerColor, fontSize = 11.sp,
                                    modifier = Modifier.clickable { disconnectMailTarget = provider }
                                        .padding(horizontal = 5.dp, vertical = 7.dp))
                            }
                        }
                    }
                }
                HorizontalDivider(thickness = 0.7.dp, color = lineColor)
            }
        }
        Text(
            "连接器按需展开配置；未授权时不会显示为已连接。邮件写入操作仍需单独确认。",
            color = subInkColor, fontSize = 10.sp, lineHeight = 14.sp
        )
    }

    // ---- 保护性弹窗：GitHub 断开确认 ----
    if (ghConfirmDisconnect) {
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
            title = { Text("断开 GitHub 连接？", fontSize = 16.sp) },
            text = { Text("将清除本机加密保存的 GitHub 用户名与访问令牌，之后需重新填写。", fontSize = 13.sp) },
            confirmButton = {
                TextButton(onClick = {
                    GithubConnector.disconnect(ctx)
                    ghVerified = false
                    persistGithubHealth(false, "已断开连接")
                    ghConfirmDisconnect = false
                    ghUser = ""
                    ghToken = ""
                    ghDetail = ""
                    refreshTick++
                    onChanged()
                    onNotice("已断开 GitHub 并清除凭据")
                }) { Text("确认断开", color = dangerColor) }
            },
            dismissButton = {
                TextButton(onClick = { ghConfirmDisconnect = false }) { Text("取消") }
            }
        )
    }

    // ---- 保护性弹窗：MCP 新增 / 编辑 ----
    if (false && showMcpEditor) {
        val editing = editingMcp
        val prefill = mcpPrefill
        var name by remember(editing, prefill) {
            mutableStateOf(editing?.name ?: prefill?.name.orEmpty())
        }
        var url by remember(editing, prefill) {
            mutableStateOf(editing?.url ?: prefill?.url.orEmpty())
        }
        var token by remember(editing, prefill) {
            mutableStateOf(if (editing == null) prefill?.token.orEmpty() else "")
        }
        var verifyOnSave by remember(editing) { mutableStateOf(editing == null) }
        var saving by remember { mutableStateOf(false) }
        var errText by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
            title = { Text(if (editing == null) "新增 MCP 服务器" else "编辑 MCP 服务器", fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        singleLine = true,
                        label = { Text("名称", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        singleLine = true,
                        label = { Text("地址（https://…/mcp）", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = token,
                        onValueChange = { token = it },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = {
                            Text(
                                if (editing?.hasToken == true) "令牌（留空保留原令牌）"
                                else "访问令牌（可选）",
                                fontSize = 12.sp
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = verifyOnSave, onCheckedChange = { verifyOnSave = it })
                        Text("保存前执行真实握手验证", fontSize = 12.sp)
                    }
                    if (errText.isNotBlank()) {
                        Text(errText, color = dangerColor, fontSize = 11.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !saving,
                    onClick = {
                        saving = true
                        errText = ""
                        AppExecutors.launch {
                            val res = if (editing == null) {
                                McpManager.addServer(ctx, name, url, token, true, verifyOnSave)
                            } else {
                                McpManager.updateServer(
                                    ctx, editing.name, name, url,
                                    token.takeIf { it.isNotBlank() }, false, editing.enabled, verifyOnSave
                                )
                            }
                            runUi {
                                saving = false
                                if (res.ok) {
                                    showMcpEditor = false
                                    editingMcp = null
                                    mcpPrefill = null
                                    refreshTick++
                                    onChanged()
                                    onNotice(res.message)
                                } else {
                                    errText = res.message
                                }
                            }
                        }
                    }
                ) { Text(if (saving) "处理中…" else "保存", color = accentColor) }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = {
                    showMcpEditor = false
                    editingMcp = null
                    mcpPrefill = null
                }) { Text("取消") }
            }
        )
    }

    // ---- 保护性弹窗：MCP 删除确认 ----
    if (false) mcpDeleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
            title = { Text("删除 MCP「${target.name}」？", fontSize = 16.sp) },
            text = { Text("删除后将移除该服务器地址与加密保存的令牌。", fontSize = 13.sp) },
            confirmButton = {
                TextButton(onClick = {
                    val res = McpManager.removeServer(ctx, target.name)
                    mcpDeleteTarget = null
                    refreshTick++
                    onChanged()
                    onNotice(res.message)
                }) { Text("确认删除", color = dangerColor) }
            },
            dismissButton = {
                TextButton(onClick = { mcpDeleteTarget = null }) { Text("取消") }
            }
        )
    }

    // ---- 保护性弹窗：Gmail / Outlook OAuth 配置 ----
    editingMailProvider?.let { provider ->
        val existing = remember(provider) { MailConnectorFacade.getConfig(ctx, provider) }
        var clientId by remember(provider) { mutableStateOf(existing?.clientId.orEmpty()) }
        var tenantId by remember(provider) { mutableStateOf(existing?.tenantId ?: "common") }
        var redirectUri by remember(provider) {
            mutableStateOf(
                existing?.redirectUri ?: "com.xlm.aperiolite://oauth2redirect/${provider.id}"
            )
        }
        var errText by remember { mutableStateOf("") }
        val sendScope = if (provider == MailConnectorFacade.Provider.GMAIL)
            "https://www.googleapis.com/auth/gmail.send"
        else "https://graph.microsoft.com/Mail.Send"
        var allowSend by remember(provider) {
            mutableStateOf(existing?.scopes?.contains(sendScope) == true)
        }

        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
            title = { Text("${provider.displayName} OAuth 配置", fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = clientId,
                        onValueChange = { clientId = it },
                        singleLine = true,
                        label = { Text("Client ID", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (provider == MailConnectorFacade.Provider.OUTLOOK) {
                        OutlinedTextField(
                            value = tenantId,
                            onValueChange = { tenantId = it },
                            singleLine = true,
                            label = { Text("Tenant ID（默认 common）", fontSize = 12.sp) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedTextField(
                            value = redirectUri,
                            onValueChange = { redirectUri = it },
                            singleLine = true,
                            label = { Text("Redirect URI", fontSize = 12.sp) },
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            copyToClipboard(ctx, redirectUri)
                            onNotice("已复制 Redirect URI")
                        }) { Text("复制", color = accentColor, fontSize = 11.sp) }
                    }
                    Text(
                        if (provider == MailConnectorFacade.Provider.GMAIL)
                            "默认仅申请 Gmail readonly 权限。"
                        else
                            "默认仅申请 Microsoft Graph Mail.Read 权限。",
                        color = subInkColor,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = allowSend, onCheckedChange = { allowSend = it })
                        Column(Modifier.weight(1f)) {
                            Text("允许 AI 发送邮件", color = inkColor, fontSize = 12.sp)
                            Text("额外申请发送权限；发送仍需逐次确认。", color = subInkColor, fontSize = 10.sp)
                        }
                    }
                    if (errText.isNotBlank()) Text(errText, color = dangerColor, fontSize = 11.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val nextScopes = provider.defaultScopes +
                        if (allowSend) listOf(sendScope) else emptyList()
                    val nextConfig = MailConnectorFacade.OAuthConfig(
                        provider, clientId, redirectUri, tenantId, nextScopes
                    )
                    val permissionsChanged = existing != null && (
                        existing.clientId != nextConfig.clientId ||
                        existing.redirectUri != nextConfig.redirectUri ||
                        existing.tenantId != nextConfig.tenantId ||
                        existing.scopes != nextConfig.scopes
                    )
                    val (ok, msg) = MailConnectorFacade.saveConfig(ctx, nextConfig)
                    if (ok) {
                        if (permissionsChanged) MailConnectorFacade.disconnect(ctx, provider, clearClientConfig = false)
                        editingMailProvider = null
                        refreshTick++
                        onChanged()
                        onNotice(if (permissionsChanged) "$msg；权限或应用配置已变化，请重新授权" else msg)
                    } else {
                        errText = msg
                    }
                }) { Text("保存配置", color = accentColor) }
            },
            dismissButton = {
                TextButton(onClick = { editingMailProvider = null }) { Text("取消") }
            }
        )
    }

    // ---- 保护性弹窗：邮箱断开确认 ----
    disconnectMailTarget?.let { provider ->
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
            title = { Text("断开 ${provider.displayName}？", fontSize = 16.sp) },
            text = { Text("将清除本地加密保存的 OAuth 令牌。外部 Client ID 配置也会一并重置。", fontSize = 13.sp) },
            confirmButton = {
                TextButton(onClick = {
                    MailConnectorFacade.disconnect(ctx, provider, clearClientConfig = true)
                    disconnectMailTarget = null
                    refreshTick++
                    onChanged()
                    onNotice("已断开 ${provider.displayName}")
                }) { Text("确认断开", color = dangerColor) }
            },
            dismissButton = {
                TextButton(onClick = { disconnectMailTarget = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun OneTapChip(
    title: String,
    statusLabel: String,
    connected: Boolean,
    ready: Boolean,
    accentColor: Color,
    inkColor: Color,
    subInkColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val dotColor = when {
        connected -> Color(0xFF238653)
        ready -> accentColor
        else -> subInkColor.copy(alpha = 0.45f)
    }
    val bgColor = when {
        connected -> Color(0xFF238653).copy(alpha = 0.08f)
        ready -> SettingsVisuals.accentSoftColor
        else -> Color(0xFFF3F4F6)
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(bgColor)
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                Modifier.size(6.dp)
                    .background(dotColor, RoundedCornerShape(3.dp))
            )
            Text(
                title,
                color = inkColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
        Text(
            statusLabel,
            color = if (connected) Color(0xFF238653) else if (ready) accentColor else subInkColor,
            fontSize = 10.sp,
            maxLines = 1
        )
    }
}

private fun copyToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("connector", text))
}

private fun readClipboardText(ctx: Context): String {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
    val clip = cm.primaryClip ?: return ""
    if (clip.itemCount <= 0) return ""
    return clip.getItemAt(0).coerceToText(ctx)?.toString().orEmpty().trim()
}
