package com.xlm.aperiolite.core

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebSettings
import android.webkit.WebView

/**
 * WebView 统一安全构造器（2026-12-23 瘦身收口）。
 *
 * 以前 5 处构造 + 1 处配置各写一份安全开关，口径不一：
 * 通用浏览器漏关 allowContentAccess（默认开，网页能读
 * content:// 内容）、代码插件校验页漏关 domStorage、
 * 多处没关 JS 自动开窗/多窗口/文件 URL 跨源。以后新建
 * WebView 一律走 [create]，已有 WebView（插件桥接手
 * 外部传入的那种）走 [applyBaseline]，安全基线只在
 * 这一处维护，改一处全生效。
 *
 * 两档（取舍写明，不一刀切）：
 * - [Profile.LOCKED_OFFLINE] 锁定离线档：代码插件隐藏
 *   页、代码预览、插件界面。JS 开（引擎/预览要跑），
 *   但断网（blockNetworkLoads）、禁文件/内容访问、禁
 *   DOM 存储与数据库、禁 JS 开窗与多窗口、混合内容
 *   全禁、表单数据不存、文件 URL 不许跨源读文件。
 * - [Profile.BROWSER] 浏览器档：通用浏览器、主界面内嵌
 *   网页。用户主动访问的真网页要 JS+DOM 存储+Cookie
 *   登录，混合内容兼容档（https 页里的 http 图片是
 *   常见站内资源，全禁会大面积破图）；但文件/内容
 *   访问仍关（网页没有读本机文件/content 的正当理由，
 *   下载走 DownloadListener），表单数据不存（登录靠
 *   Cookie，不靠 WebView 存密码表单），文件 URL
 *   跨源仍关，安全浏览开。
 *
 * 本构造器只管安全基线：缩放/UA/Cookie/客户端/下载
 * 监听/布局/加载地址仍由各调用方在拿到 WebView 后
 * 自己设，不把界面差异抹平。JS 接口（addJavascript-
 * Interface）也不在这里加——加什么桥是各入口自己的
 * 白名单决定，构造器不预置任何桥。
 */
object SafeWebView {

    enum class Profile { LOCKED_OFFLINE, BROWSER }

    /** 按档位新建 WebView 并套安全基线。 */
    fun create(ctx: Context, profile: Profile): WebView =
        WebView(ctx).also { applyBaseline(it, profile) }

    /** 给已有 WebView 套安全基线（插件桥等接手场景）。 */
    @SuppressLint("SetJavaScriptEnabled")
    fun applyBaseline(webView: WebView, profile: Profile) {
        webView.settings.apply {
            javaScriptEnabled = true
            // 两档共同基线：不许网页碰本机文件/content，
            // 不存表单数据，文件 URL 不许跨源，安全浏览开
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            saveFormData = false
            safeBrowsingEnabled = true
            when (profile) {
                Profile.LOCKED_OFFLINE -> {
                    domStorageEnabled = false
                    @Suppress("DEPRECATION")
                    databaseEnabled = false
                    blockNetworkLoads = true
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    mixedContentMode =
                        WebSettings.MIXED_CONTENT_NEVER_ALLOW
                }
                Profile.BROWSER -> {
                    domStorageEnabled = true
                    // 数据库（WebSQL）只有通用浏览器原先开着，
                    // 内嵌网页没开；基线不替调用方放宽，
                    // 要开的调用方拿到后自己开并写明理由
                    blockNetworkLoads = false
                    mixedContentMode =
                        WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                }
            }
        }
    }
}
