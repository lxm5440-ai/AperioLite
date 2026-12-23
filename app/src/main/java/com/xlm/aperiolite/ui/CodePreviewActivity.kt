package com.xlm.aperiolite.ui

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.webkit.WebView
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
        val title = intent.getStringExtra("title") ?: "代码预览"
        val path = intent.getStringExtra("path").orEmpty()
        val html = runCatching {
            val f = File(path)
            // 只认本应用缓存目录里的预览文件，别处路径不读
            if (f.canonicalPath.startsWith(
                    File(cacheDir, "code_preview").canonicalPath) &&
                f.exists() && f.length() in 1..2_000_000)
                f.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF070B1D.toInt())
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(28, 14, 14, 14)
        }
        bar.addView(TextView(this).apply {
            text = "代码预览 · $title"
            textSize = 16f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        bar.addView(Button(this).apply {
            text = "关闭"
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
            val wv = WebView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                settings.javaScriptEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.domStorageEnabled = false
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
            runCatching { it.stopLoading(); it.destroy() }
        }
        web = null
        super.onDestroy()
    }
}
