package com.xlm.aperiolite.tools

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import com.xlm.aperiolite.core.AppExecutors

/** Handles the app's registered OAuth redirect URI. No token is accepted without a live PKCE state. */
class OAuthRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleRedirect(intent?.data?.toString().orEmpty())
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleRedirect(intent?.data?.toString().orEmpty())
    }

    private fun handleRedirect(rawUri: String) {
        val uri = runCatching { android.net.Uri.parse(rawUri) }.getOrElse { android.net.Uri.EMPTY }
        val provider = when {
            uri.scheme != "com.xlm.aperiolite" || uri.host != "oauth2redirect" -> null
            uri.path == "/gmail" -> MailConnectorFacade.Provider.GMAIL
            uri.path == "/outlook" -> MailConnectorFacade.Provider.OUTLOOK
            uri.path == "/mcp" -> null
            else -> null
        }
        if (uri.scheme == "com.xlm.aperiolite" && uri.host == "oauth2redirect" && uri.path == "/mcp") {
            val error = uri.getQueryParameter("error")
            if (!error.isNullOrBlank()) {
                MuseMcpOAuth.cancelPendingAuthorization(applicationContext)
                finishWithMessage("Muse OAuth 授权未完成：" + error.take(100))
                return
            }
            val code = uri.getQueryParameter("code").orEmpty()
            val state = uri.getQueryParameter("state").orEmpty()
            finish()
            AppExecutors.launch {
                val result = MuseMcpOAuth.completeAuthorization(applicationContext, code, state)
                runOnUiThread { Toast.makeText(applicationContext, result.message, Toast.LENGTH_LONG).show() }
            }
            return
        }
        if (provider == null) {
            finishWithMessage("OAuth 回调地址无效")
            return
        }
        val oauthError = uri?.getQueryParameter("error")
        if (!oauthError.isNullOrBlank()) {
            finishWithMessage("授权未完成：${oauthError.take(100)}")
            return
        }
        val code = uri?.getQueryParameter("code").orEmpty()
        val state = uri?.getQueryParameter("state").orEmpty()
        val pending = MailConnectorFacade.consumePendingAuthorization(
            applicationContext, provider, state
        )
        if (pending == null || code.isBlank()) {
            finishWithMessage("授权验证失败或已过期，请重新发起授权")
            return
        }
        finish()
        AppExecutors.launch {
            val result = MailConnectorFacade.exchangeAuthorizationCode(
                applicationContext, pending.config, code, pending.codeVerifier
            )
            runOnUiThread {
                Toast.makeText(
                    applicationContext,
                    result.second,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun finishWithMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
