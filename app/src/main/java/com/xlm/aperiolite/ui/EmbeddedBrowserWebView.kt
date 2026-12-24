package com.xlm.aperiolite.ui

import android.content.Context
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.xlm.aperiolite.core.AppLog

/**
 * 主界面内嵌浏览器（临时登录窗）的跳转与销毁收口。
 *
 * 以前内嵌 WebView 只设了 onPageStarted/onPageFinished/
 * onReceivedError：非 http(s) 跳转（intent://、tel:、
 * file:、javascript: 等）没有 shouldOverrideUrlLoading
 * 拦截，口径和通用浏览器（Browsers.kt）不一致；弹窗关闭
 * 时也没有 onRelease 销毁，WebView 带着页面/JS/渲染进程
 * 一直挂在已离开组合的视图树上，反复开关登录窗越攒越多。
 * 这里把两件事抽出来（MainActivity 行数已贴上限，不往里
 * 堆）：跳转判定是纯逻辑可单测，销毁统一走 [release]。
 *
 * 跳转口径与通用浏览器对齐：http(s) 在窗内加载；非
 * http(s) 只放行主框架 + 用户手势触发的电话/短信/邮件/
 * 地图/应用市场/intent 唤起，且仍经 safeExternalIntent
 * 净化（不许指定组件、不许指向本应用、剥 URI 授权）；
 * 其余（子框架、无手势、file/content/javascript/data 等）
 * 一律拦下，不让网页脚本偷唤起别的应用。
 */
internal object EmbeddedBrowserWebView {

    enum class Nav { LOAD_IN_VIEW, OPEN_EXTERNAL, BLOCK }

    /** 可经系统打开的非 http(s) 协议（与 safeExternalIntent 对齐）。 */
    private val EXTERNAL_SCHEMES = setOf(
        "intent", "tel", "sms", "smsto", "mailto", "geo", "market")

    /** 纯判定：这个跳转该在窗内加载、交系统打开、还是拦下。 */
    fun decide(url: String, isMainFrame: Boolean,
               hasGesture: Boolean): Nav {
        val u = url.trim()
        if (u.equals("about:blank", ignoreCase = true)) {
            return Nav.LOAD_IN_VIEW
        }
        val scheme = u.substringBefore(':', "")
            .lowercase()
        if (scheme == "http" || scheme == "https") {
            return Nav.LOAD_IN_VIEW
        }
        if (!isMainFrame || !hasGesture) return Nav.BLOCK
        return if (scheme in EXTERNAL_SCHEMES) Nav.OPEN_EXTERNAL
            else Nav.BLOCK
    }

    /**
     * WebViewClient.shouldOverrideUrlLoading 的实现：
     * 返回 true = 已处理（拦下或交系统），false = 窗内加载。
     * 交系统失败（没应用能打开）时回调 [onBlocked] 明说，
     * 不静默吞掉用户点的链接。
     */
    fun shouldOverride(ctx: Context,
                       request: WebResourceRequest?,
                       onBlocked: () -> Unit): Boolean {
        val url = request?.url?.toString().orEmpty()
        return when (decide(url,
            request?.isForMainFrame == true,
            request?.hasGesture() == true)) {
            Nav.LOAD_IN_VIEW -> false
            Nav.BLOCK -> true
            Nav.OPEN_EXTERNAL -> {
                val intent = safeExternalIntent(ctx, url)
                val ok = intent != null && runCatching {
                    ctx.startActivity(intent)
                }.isSuccess
                if (!ok) onBlocked()
                true
            }
        }
    }

    /**
     * AndroidView.onRelease：弹窗离开组合时真销毁。
     * 先清宿主引用（防关闭后还对死 WebView 调
     * goBack/reload），停加载、摘回调（防销毁途中
     * onPageFinished 还往已关弹窗写状态）、脱离父视图，
     * 最后 destroy 释放渲染进程。任一步抛错不拦其余，
     * 记日志不假装。
     */
    fun release(web: WebView, clearRef: () -> Unit) {
        clearRef()
        runCatching {
            web.stopLoading()
            web.setDownloadListener(null)
            web.webViewClient = WebViewClient()
            (web.parent as? ViewGroup)?.removeView(web)
            web.removeAllViews()
            web.destroy()
        }.onFailure {
            AppLog.swallowed("EmbeddedBrowserWebView", it)
        }
    }
}
