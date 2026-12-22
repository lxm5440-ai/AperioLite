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
 * 带界面插件的受限页面桥：高级包想带自己的界面，
 * 只能在这一层里跑，规矩跟代码插件的隐藏页面一致
 * （见 CodePlugins 的宿主桥），不另开宽松通道：
 * - 只加载插件目录内经校验的单个静态 HTML，
 *   路径穿越拒绝；界面要用的样式脚本写在这一页里；
 * - 页面禁文件/内容访问、禁 DOM 存储、禁多窗口、
 *   禁一切联网：导航拦下，子资源（外网图片/脚本/
 *   接口）也全拦，不给页面留外连的口子；
 * - 页面只能通过白名单 callTool 调工具，参数限长
 *   且必须是 JSON 对象，宿主回调必须再过原有工具
 *   执行与确认闸门，扣费/删除的确认不许绕过。
 * 界面插件入口还没开放，本文件只落桥本身，
 * 等高级包界面正式接线时启用，不留半吊子入口。
 */
object PluginWebBridge {

    const val MAX_ARGS_CHARS = 32_000
    const val MAX_HTML_BYTES = 2 * 1024 * 1024

    /** 页面里调宿主的名字：window.ApUiHost.callTool(...)。 */
    const val JS_INTERFACE_NAME = "ApUiHost"

    // 页面挂在这个不存在的域名下，只为给相对路径一个
    // 落点；子资源一律拦截，这个域名永远不会真去解析。
    private const val VIRTUAL_BASE = "https://ap-ui.local/"

    /** 白名单判定：名单外的一律不给调。 */
    fun isToolAllowed(tool: String,
        allowedTools: Set<String>): Boolean =
        tool.trim() in allowedTools

    /** 入口文件是否在插件目录内（路径穿越拦截）。 */
    fun isEntryInside(pluginDir: File, entryHtml: String): Boolean {
        val name = entryHtml.trim()
        if (name.isEmpty()) return false
        if (!name.lowercase().let {
                it.endsWith(".html") || it.endsWith(".htm") })
            return false
        val root = pluginDir.canonicalPath + File.separator
        val f = File(pluginDir, name)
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
                return err("插件没声明能用这个工具，未执行")
            if (argsJson.length > MAX_ARGS_CHARS)
                return err("传给工具的内容太长，未执行")
            val args = argsJson.ifBlank { "{}" }
            if (runCatching { JSONObject(args) }.isFailure)
                return err("传给工具的参数不对，未执行")
            return runCatching {
                onCallTool(pluginId, clean, args)
            }.getOrElse { err("工具调用失败，未执行") }
        }

        // 失败形状跟代码插件宿主桥一致：ok + text 人话。
        private fun err(msg: String): String =
            JSONObject().put("ok", false)
                .put("text", msg).toString()
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(webView: WebView, pluginDir: File,
        entryHtml: String, api: HostApi): Boolean {
        if (!isEntryInside(pluginDir, entryHtml)) return false
        val html = runCatching {
            File(pluginDir, entryHtml.trim())
                .readText(Charsets.UTF_8)
        }.getOrNull() ?: return false
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        webView.webViewClient = object : WebViewClient() {
            // 页面不许自己跳走，点链接也不行。
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?): Boolean = true

            // 子资源全拦：入口页是内嵌加载的，不走这里；
            // 页面再想拉图片/脚本/接口，一律给空响应。
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse = WebResourceResponse(
                "text/plain", "UTF-8",
                ByteArrayInputStream(ByteArray(0)))
        }
        webView.addJavascriptInterface(api, JS_INTERFACE_NAME)
        webView.loadDataWithBaseURL(
            VIRTUAL_BASE + pluginDir.name + "/",
            html, "text/html", "UTF-8", null)
        return true
    }
}
