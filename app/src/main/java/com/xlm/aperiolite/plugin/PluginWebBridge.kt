package com.xlm.aperiolite.plugin

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.io.File
import org.json.JSONObject

/**
 * 带界面插件受限 WebView 桥（适配 Gemini 骨架并补安全）：
 * - 只加载插件目录内经校验的静态 HTML，路径穿越拒绝；
 * - 导航与子资源一律拦截外网（骨架只拦导航，图片/脚本
 *   子资源仍可外连，这里补上 shouldInterceptRequest）；
 * - JS 只通过白名单 callTool 调工具，参数限长，宿主回调
 *   必须再过原有工具闸门（支付确认等不绕过）；
 * - 文件/内容访问关、DOM 存储关、多窗口关。
 * 本批只落桥与单测，界面插件入口未开放，不留半吊子入口；
 * 等高级包界面正式接线时启用。
 */
object PluginWebBridge {

    const val MAX_ARGS_CHARS = 32_000
    const val MAX_HTML_BYTES = 2 * 1024 * 1024

    /** 白名单判定纯逻辑（单测覆盖）。 */
    fun isToolAllowed(tool: String,
        allowedTools: Set<String>): Boolean =
        tool.trim() in allowedTools

    /** 入口文件是否在插件目录内（路径穿越拦截）。 */
    fun isEntryInside(pluginDir: File, entryHtml: String): Boolean {
        if (entryHtml.isBlank()) return false
        val root = pluginDir.canonicalPath + File.separator
        val f = File(pluginDir, entryHtml)
        return f.isFile && f.canonicalPath.startsWith(root) &&
            f.length() in 1..MAX_HTML_BYTES
    }

    class HostApi(
        private val pluginId: String,
        private val allowedTools: Set<String>,
        private val onCallTool:
            (pluginId: String, tool: String,
                argsJson: String) -> String
    ) {
        @JavascriptInterface
        fun callTool(tool: String, argsJson: String): String {
            val clean = tool.trim()
            if (!isToolAllowed(clean, allowedTools))
                return err("插件未授权调用这个工具")
            if (argsJson.length > MAX_ARGS_CHARS)
                return err("参数太长，已拒绝")
            return runCatching {
                onCallTool(pluginId, clean,
                    argsJson.ifBlank { "{}" })
            }.getOrElse { err("工具调用失败") }
        }

        private fun err(msg: String): String =
            JSONObject().put("ok", false)
                .put("error", msg).toString()
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(webView: WebView, pluginDir: File,
        entryHtml: String, api: HostApi): Boolean {
        if (!isEntryInside(pluginDir, entryHtml)) return false
        val html = runCatching {
            File(pluginDir, entryHtml).readText()
        }.getOrNull() ?: return false
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?): Boolean = true

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString().orEmpty()
                // 只放行插件自家虚拟域的文档本身，
                // 其余子资源（外网图片/脚本/接口）全拦
                return if (url.startsWith("https://plugin.local/"))
                    null
                else WebResourceResponse("text/plain", "UTF-8",
                    ByteArrayInputStream(ByteArray(0)))
            }
        }
        webView.addJavascriptInterface(api, "ApPluginBridge")
        webView.loadDataWithBaseURL(
            "https://plugin.local/" + pluginDir.name + "/",
            html, "text/html", "UTF-8", null)
        return true
    }
}
