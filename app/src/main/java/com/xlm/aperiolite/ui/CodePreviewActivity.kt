package com.xlm.aperiolite.ui

import com.xlm.aperiolite.core.AppLog

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.webkit.WebView
import com.xlm.aperiolite.core.SafeWebView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * 代码预览窗：全屏 WebView 真跑本地模板/用户粘贴的
 * HTML/JS。只读本应用缓存里的预览文件，不开文件访问、
 * 不加载外部资源；顶部标题+关闭，返回键关闭。
 */
class CodePreviewActivity : Activity() {
    private var web: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DisplayRefresh.applyTo(this)
        val title = intent.getStringExtra("title") ?: "代码预览"
        val path = intent.getStringExtra("path").orEmpty()
        val html = runCatching {
            val f = File(path)
            // 只认本应用缓存目录里的预览文件，别处路径不读；
            // 前缀补分隔符，防 code_preview_evil 同前缀绕过
            val baseDir = File(cacheDir, "code_preview")
                .canonicalPath + File.separator
            if (f.canonicalPath.startsWith(baseDir) &&
                f.exists() && f.length() in 1..2_000_000)
                f.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(0xFF070B1D.toInt())
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(20, 18, 20, 14)
        }
        bar.addView(Button(this).apply {
            text = "← 返回"
            setOnClickListener { finish() }
        })
        bar.addView(TextView(this).apply {
            text = "  $title"
            textSize = 16f
            setTextColor(Color.WHITE)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        bar.addView(Button(this).apply {
            text = "×"
            setOnClickListener { finish() }
        })
        root.addView(bar)
        if (html.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "预览文件没找到，没打开。再说一次要跑什么。"
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(28, 28, 28, 28)
            })
        } else {
            // 安全基线统一走 SafeWebView 锁定离线档：
            // 真断网、不加载外部资源、不跳外部链接（模板
            // 全本地，断网不影响烟花等本地效果）
            val wv = SafeWebView.create(
                this, SafeWebView.Profile.LOCKED_OFFLINE).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                webViewClient = object :
                    android.webkit.WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: android.webkit
                            .WebResourceRequest?
                    ): Boolean = true
                }
                setBackgroundColor(0xFF070B1D.toInt())
                loadDataWithBaseURL(null, html,
                    "text/html", "utf-8", null)
            }
            web = wv
            root.addView(wv)
        }
        setContentView(root)
    }

    override fun onDestroy() {
        web?.let {
            runCatching { it.stopLoading(); it.destroy() }.onFailure { AppLog.swallowed("CodePreviewActivity", it) }
        }
        web = null
        super.onDestroy()
    }
}
