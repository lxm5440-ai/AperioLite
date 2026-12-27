package com.xlm.aperiolite.tools

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope

/**
 * Gmail 原生授权（Google Identity Services AuthorizationClient）。
 *
 * 为什么不用浏览器 OAuth 重定向：
 * 旧流程把 redirect_uri=com.xlm.aperiolite://oauth2redirect/gmail 发给 Google，
 * Android 类型 OAuth 客户端默认禁用 custom URI scheme，Google 直接回
 * Error 400: invalid_request（Access blocked），授权根本走不下去。
 *
 * 原生授权由 Google Play 服务按「包名 com.xlm.aperiolite + 签名证书 SHA-1」
 * 匹配 Google Cloud Console 里的 Android 类型客户端，不需要 redirect URI，
 * 也不需要开启 custom URI scheme。Console 里包名或 SHA-1 对不上时，
 * Play 服务会回 DEVELOPER_ERROR，这里把要核对的值直接报给用户。
 *
 * 拿到 access token 后经 MailConnectorFacade.saveTokens 加密保存；
 * 原生授权不发 refresh token，令牌过期后重新点「一键授权」即可
 * （已授权过通常静默返回新令牌，不再弹同意页）。
 */
class GmailAuthorizationActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val config = MailConnectorFacade.getConfig(this, MailConnectorFacade.Provider.GMAIL)
        val scopes = (config?.scopes ?: MailConnectorFacade.Provider.GMAIL.defaultScopes)
            .filter { it.startsWith("https://www.googleapis.com/auth/gmail.") }
            .ifEmpty { listOf("https://www.googleapis.com/auth/gmail.readonly") }
            .map { Scope(it) }
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(scopes)
            .build()
        Identity.getAuthorizationClient(this)
            .authorize(request)
            .addOnSuccessListener { result ->
                val pendingIntent = result.pendingIntent
                if (result.hasResolution() && pendingIntent != null) {
                    runCatching {
                        startIntentSenderForResult(
                            pendingIntent.intentSender, REQUEST_CODE, null, 0, 0, 0
                        )
                    }.onFailure { finishWithMessage("打开 Google 授权页失败：${it.message ?: "未知错误"}") }
                } else {
                    handleResult(result)
                }
            }
            .addOnFailureListener { error -> finishWithMessage(describeError(error)) }
    }

    @Deprecated("AuthorizationClient resolution result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CODE) return
        if (resultCode != RESULT_OK || data == null) {
            finishWithMessage("Gmail 授权已取消")
            return
        }
        val result = runCatching {
            Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data)
        }.getOrElse { error ->
            finishWithMessage(describeError(error))
            return
        }
        handleResult(result)
    }

    private fun handleResult(result: AuthorizationResult) {
        val token = result.accessToken.orEmpty()
        if (token.isBlank()) {
            finishWithMessage("Google 未返回访问令牌，请重试授权")
            return
        }
        val saved = MailConnectorFacade.saveTokens(
            this,
            MailConnectorFacade.Provider.GMAIL,
            accessToken = token,
            refreshToken = "",
            expiresInSec = 3600L
        )
        finishWithMessage(
            if (saved) "Gmail 授权成功，令牌已加密保存"
            else "Gmail 令牌加密保存失败，请重试"
        )
    }

    private fun describeError(error: Throwable): String {
        val api = error as? ApiException
        return when (api?.statusCode) {
            CommonStatusCodes.DEVELOPER_ERROR ->
                "Google 拒绝授权（DEVELOPER_ERROR）：请核对 Google Cloud Console 里 " +
                    "Android 类型客户端的包名=com.xlm.aperiolite、" +
                    "SHA-1=3D:56:75:DE:82:B7:95:69:C5:45:F8:52:DD:7D:9A:50:DD:7E:85:59"
            CommonStatusCodes.API_NOT_CONNECTED, CommonStatusCodes.NETWORK_ERROR ->
                "Google Play 服务不可用或网络异常，请检查网络后重试"
            else -> "Gmail 授权失败：${error.message ?: "未知错误"}"
        }
    }

    private fun finishWithMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    private companion object {
        const val REQUEST_CODE = 7101
    }
}
