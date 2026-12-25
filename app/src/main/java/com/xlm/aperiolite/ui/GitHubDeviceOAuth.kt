package com.xlm.aperiolite.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.data.Store
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * GitHub OAuth Device Flow：原生 Android 公共客户端，不内置 client secret，
 * 不需要自建回调服务器。OAuth App 必须在 GitHub 设置中启用 Device Flow。
 * access_token 仍写入 Store 的 Keystore 加密账号字段，旧 PAT 连接兼容。
 */
@Composable
internal fun GitHubDeviceOAuthCard(
    activity: MainActivity,
    store: Store,
    onConnected: (String) -> Unit
) {
    val clientId = remember {
        mutableStateOf(store.sp.getString("github_oauth_client_id", "") ?: "")
    }
    val userCode = remember { mutableStateOf("") }
    val verificationUri = remember { mutableStateOf("") }
    val status = remember { mutableStateOf("OAuth 授权可选；原有令牌连接仍可继续使用。") }
    val busy = remember { mutableStateOf(false) }
    val stopped = remember { AtomicBoolean(false) }
    val accessColor = Color(0xFF64748B)

    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("GitHub 一键授权", fontSize = 16.sp, color = Color(0xFF172033))
        Text(
            "配置一次 OAuth App Client ID 后，之后可直接在 GitHub 页面确认授权，不用手动复制令牌。此方式使用 GitHub Device Flow，不需要客户端密钥或回调服务器。",
            fontSize = 12.sp, lineHeight = 18.sp, color = accessColor
        )
        OutlinedTextField(
            value = clientId.value,
            onValueChange = { clientId.value = it.trim() },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("GitHub OAuth App Client ID") },
            placeholder = { Text("Iv1.xxxxxxxxxxxxxxxx") }
        )
        Button(
            onClick = {
                val id = clientId.value.trim()
                if (id.isBlank()) {
                    status.value = "先填 OAuth App 的 Client ID。"
                    return@Button
                }
                if (!store.sp.edit().putString("github_oauth_client_id", id).commit()) {
                    status.value = "Client ID 保存失败，请检查存储空间。"
                    return@Button
                }
                stopped.set(false)
                busy.value = true
                userCode.value = ""
                verificationUri.value = ""
                status.value = "正在向 GitHub 申请设备授权码…"
                AppExecutors.launch {
                    var finalMessage = "授权流程结束。"
                    try {
                        val startBody = FormBody.Builder()
                            .add("client_id", id)
                            .add("scope", "read:user repo")
                            .build()
                        val startReq = Request.Builder()
                            .url("https://github.com/login/device/code")
                            .header("Accept", "application/json")
                            .header("User-Agent", "Aperio")
                            .post(startBody)
                            .build()
                        val device = activity.httpClient.newCall(startReq).execute().use { response ->
                            val raw = response.body?.string().orEmpty()
                            if (!response.isSuccessful) error("GitHub 申请授权码失败（HTTP ${response.code}）")
                            JSONObject(raw)
                        }
                        val deviceCode = device.optString("device_code")
                        val code = device.optString("user_code")
                        val uri = device.optString("verification_uri")
                        val expiresIn = device.optInt("expires_in", 600).coerceIn(60, 1800)
                        var interval = device.optInt("interval", 5).coerceIn(1, 30)
                        if (deviceCode.isBlank() || code.isBlank() || !uri.startsWith("https://github.com/")) {
                            error("GitHub 返回的授权信息不完整，请检查 OAuth App 是否启用了 Device Flow。")
                        }
                        activity.runOnUiThread {
                            userCode.value = code
                            verificationUri.value = uri
                            status.value = "请打开 GitHub 授权页面并输入上方代码；Aperio 正在等待确认。"
                        }
                        val deadline = System.currentTimeMillis() + expiresIn * 1000L
                        var token = ""
                        while (!stopped.get() && System.currentTimeMillis() < deadline) {
                            Thread.sleep(interval * 1000L)
                            if (stopped.get()) break
                            val pollBody = FormBody.Builder()
                                .add("client_id", id)
                                .add("device_code", deviceCode)
                                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                                .build()
                            val pollReq = Request.Builder()
                                .url("https://github.com/login/oauth/access_token")
                                .header("Accept", "application/json")
                                .header("User-Agent", "Aperio")
                                .post(pollBody)
                                .build()
                            val poll = activity.httpClient.newCall(pollReq).execute().use { response ->
                                val raw = response.body?.string().orEmpty()
                                if (!response.isSuccessful) error("GitHub 授权查询失败（HTTP ${response.code}）")
                                JSONObject(raw)
                            }
                            token = poll.optString("access_token")
                            if (token.isNotBlank()) break
                            when (poll.optString("error")) {
                                "authorization_pending" -> Unit
                                "slow_down" -> interval = (interval + 5).coerceAtMost(60)
                                "expired_token" -> error("授权码已过期，请重新开始授权。")
                                "access_denied" -> error("你已拒绝 GitHub 授权。")
                                else -> error(poll.optString("error_description").ifBlank { "GitHub 授权失败。" })
                            }
                        }
                        if (stopped.get()) {
                            finalMessage = "已停止本次授权等待。"
                        } else if (token.isBlank()) {
                            error("等待超时，授权码已失效，请重新开始。")
                        } else {
                            val userReq = Request.Builder()
                                .url("https://api.github.com/user")
                                .header("Authorization", "Bearer $token")
                                .header("Accept", "application/vnd.github+json")
                                .header("User-Agent", "Aperio")
                                .build()
                            val login = activity.httpClient.newCall(userReq).execute().use { response ->
                                val raw = response.body?.string().orEmpty()
                                if (!response.isSuccessful) error("授权成功但读取 GitHub 账号失败（HTTP ${response.code}）")
                                JSONObject(raw).optString("login")
                            }
                            if (login.isBlank()) error("GitHub 未返回账号名称，令牌未保存。")
                            if (!store.saveAccount("github", login, "", token)) {
                                error("账号令牌加密保存失败，原有连接未覆盖。")
                            }
                            finalMessage = "GitHub 已连接：$login（令牌已加密保存在本机）。"
                            activity.runOnUiThread { onConnected(login) }
                        }
                    } catch (e: Exception) {
                        finalMessage = e.message?.take(180) ?: "GitHub 授权失败，请稍后重试。"
                    } finally {
                        activity.runOnUiThread {
                            busy.value = false
                            status.value = finalMessage
                        }
                    }
                }
            },
            enabled = !busy.value,
            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
            colors = ButtonDefaults.buttonColors()
        ) {
            Text(if (busy.value) "正在等待 GitHub 授权…" else "开始 GitHub 一键授权")
        }
        if (userCode.value.isNotBlank()) {
            Text("授权代码：${userCode.value}", fontSize = 20.sp, color = Color(0xFF1457B8))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    if (!activity.openCustomTab(verificationUri.value)) {
                        status.value = "无法打开浏览器，请手动访问：${verificationUri.value}"
                    }
                }) { Text("打开 GitHub 确认授权") }
                OutlinedButton(onClick = {
                    stopped.set(true)
                    status.value = "正在停止授权等待…"
                }) { Text("停止") }
            }
        }
        Text(status.value, fontSize = 12.sp, lineHeight = 18.sp, color = accessColor)
        Text(
            "首次配置：在 GitHub Developer settings 创建 OAuth App，启用 Device Flow，将 Client ID 填在这里。授权范围包含 read:user 和 repo（用于读取账号及现有 GitHub 私有仓库备份）。",
            fontSize = 11.sp, lineHeight = 16.sp, color = accessColor
        )
    }
}
