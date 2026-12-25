package com.xlm.aperiolite.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.ConnectorRegistry
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.tools.GithubConnector
import com.xlm.aperiolite.tools.MailConnectorFacade
import com.xlm.aperiolite.tools.McpManager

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

    var refreshTick by remember { mutableIntStateOf(0) }
    val snapshots = remember(refreshTick) { ConnectorRegistry.snapshots(ctx) }
    val mcpServers = remember(refreshTick) { McpManager.listServers(ctx) }

    // GitHub 状态
    val store = remember { Store(ctx) }
    var ghUser by remember(refreshTick) { mutableStateOf(store.accountId("github")) }
    var ghToken by remember { mutableStateOf("") }
    var ghBusy by remember { mutableStateOf(false) }
    var ghDetail by remember { mutableStateOf("") }
    var ghConfirmDisconnect by remember { mutableStateOf(false) }
    var githubExpanded by remember { mutableStateOf(false) }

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

    val lineColor = SettingsVisuals.borderColor

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 统一状态总览（简约卡片 + 状态胶囊，对齐连接器设计稿）
        Text(
            "连接状态总览",
            color = subInkColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp)
        )
        Column(
            Modifier.fillMaxWidth()
                .settingsSurface()
                .padding(horizontal = 14.dp, vertical = 6.dp)
        ) {
            snapshots.forEachIndexed { idx, snap ->
                val isOk = snap.health == ConnectorRegistry.Health.CONNECTED
                val isErr = snap.health == ConnectorRegistry.Health.ERROR
                val pillBg = when {
                    isOk -> SettingsVisuals.successBgColor
                    isErr -> SettingsVisuals.dangerBgColor
                    else -> SettingsVisuals.neutralBgColor
                }
                val statusColor = when {
                    isOk -> SettingsVisuals.successInkColor
                    isErr -> dangerColor
                    else -> subInkColor
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            snap.displayName,
                            color = inkColor,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (snap.summary.isNotBlank()) {
                            Text(
                                snap.summary,
                                color = subInkColor,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier.clip(RoundedCornerShape(999.dp))
                            .background(pillBg)
                            .padding(horizontal = 9.dp, vertical = 3.dp)
                    ) {
                        Text(
                            (if (isOk) "● " else "") + ConnectorRegistry.healthLabel(snap.health),
                            color = statusColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }
                if (idx < snapshots.lastIndex) {
                    HorizontalDivider(thickness = 0.7.dp, color = SettingsVisuals.dividerColor)
                }
            }
        }

        HorizontalDivider(thickness = 0.8.dp, color = lineColor)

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
                    if (store.accountConfigured("github")) "凭据已保存 · 点击验证连接"
                    else "未连接 · 使用访问令牌连接",
                    color = if (store.accountConfigured("github")) Color(0xFF238653) else subInkColor,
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
                        ghDetail = ""
                        refreshTick++
                        onChanged()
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
                                }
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

        // ================= Gmail & Outlook (OAuth) =================
        Text(
            "账号连接器",
            color = inkColor,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
        listOf(
            MailConnectorFacade.Provider.GMAIL,
            MailConnectorFacade.Provider.OUTLOOK
        ).forEachIndexed { idx, provider ->
            val st = remember(refreshTick, provider) { MailConnectorFacade.status(ctx, provider) }
            val isBusy = mailBusyId == provider.id
            val expanded = expandedMailProvider == provider
            val statusColor = when (st.state) {
                MailConnectorFacade.HealthState.CONNECTED -> Color(0xFF238653)
                MailConnectorFacade.HealthState.TOKEN_UNREADABLE,
                MailConnectorFacade.HealthState.ERROR -> dangerColor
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
                                if (st.state == MailConnectorFacade.HealthState.CONNECTED)
                                    "账号已授权。你可以测试只读邮件，或重新配置 OAuth 应用。"
                                else
                                    "应用配置已保存，下一步生成授权链接，在浏览器完成账号登录与授权。",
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
                            if (st.clientConfigured && st.state != MailConnectorFacade.HealthState.CONNECTED) {
                                OutlinedButton(
                                    onClick = {
                                        val url = MailConnectorFacade.beginAuthorization(ctx, provider)
                                        if (url != null) {
                                            copyToClipboard(ctx, url)
                                            onNotice("已创建 PKCE 授权请求，正在打开浏览器")
                                            onOpenUrl(url)
                                        } else onNotice("无法创建授权请求，请检查 Client ID 与 Redirect URI")
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.heightIn(min = 32.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) { Text("开始连接", fontSize = 11.sp) }
                            }
                            if (st.state == MailConnectorFacade.HealthState.CONNECTED) {
                                OutlinedButton(
                                    onClick = {
                                        if (isBusy) return@OutlinedButton
                                        mailBusyId = provider.id
                                        AppExecutors.launch {
                                            val result = MailConnectorFacade.listMessages(ctx, provider, 5)
                                            runUi {
                                                mailBusyId = null
                                                onNotice(if (result.ok) result.text.take(120) else result.text)
                                            }
                                        }
                                    },
                                    enabled = !isBusy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.heightIn(min = 32.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) { Text(if (isBusy) "读取中…" else "测试连接", fontSize = 11.sp) }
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
    if (showMcpEditor) {
        val editing = editingMcp
        var name by remember(editing) { mutableStateOf(editing?.name.orEmpty()) }
        var url by remember(editing) { mutableStateOf(editing?.url.orEmpty()) }
        var token by remember(editing) { mutableStateOf("") }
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
                }) { Text("取消") }
            }
        )
    }

    // ---- 保护性弹窗：MCP 删除确认 ----
    mcpDeleteTarget?.let { target ->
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
                    OutlinedTextField(
                        value = redirectUri,
                        onValueChange = { redirectUri = it },
                        singleLine = true,
                        label = { Text("Redirect URI", fontSize = 12.sp) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        if (provider == MailConnectorFacade.Provider.GMAIL)
                            "请在 Google Cloud Console 创建 OAuth 客户端并启用 Gmail API（默认仅申请 readonly 权限）。"
                        else
                            "请在 Microsoft Entra 注册应用并授予 Mail.Read 权限（默认仅只读）。",
                        color = subInkColor,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                    if (errText.isNotBlank()) Text(errText, color = dangerColor, fontSize = 11.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val (ok, msg) = MailConnectorFacade.saveConfig(
                        ctx,
                        MailConnectorFacade.OAuthConfig(provider, clientId, redirectUri, tenantId)
                    )
                    if (ok) {
                        editingMailProvider = null
                        refreshTick++
                        onChanged()
                        onNotice(msg)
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

private fun copyToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("oauth_url", text))
}
