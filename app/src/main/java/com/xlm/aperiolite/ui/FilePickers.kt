package com.xlm.aperiolite.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.WebChromeClient
import androidx.activity.result.contract.ActivityResultContract

/**
 * 文件选择双路线：优先系统文档选择器（ACTION_OPEN_DOCUMENT），
 * 这台机器的 ROM 若把 DocumentsUI 精简/禁用了，自动改走
 * ACTION_GET_CONTENT（文件管理器/相册等也能接）。
 *
 * 以前所有选文件入口只有 OpenDocument 一条路，系统选择器不在
 * 就直接「打不开文件选择器」，表现为无法添加文件。照片/视频/
 * 外观选图也统一走这里，同一类问题一并修。
 */
class OpenDocumentOrGetContent :
    ActivityResultContract<Array<String>, Uri?>() {

    override fun createIntent(context: Context, input: Array<String>): Intent =
        FilePickers.intentFor(context, input.toList())

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? {
        if (resultCode != Activity.RESULT_OK || intent == null) return null
        return intent.data
            ?: intent.clipData?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.uri
    }
}

/** 多选版（插件批量导入）：同双路线，允许一次选多个文件。 */
class OpenMultipleDocumentsOrGetContent :
    ActivityResultContract<Array<String>, List<Uri>>() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        FilePickers.intentFor(context, input.toList())
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
    override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> {
        if (resultCode != Activity.RESULT_OK || intent == null) return emptyList()
        val out = mutableListOf<Uri>()
        intent.clipData?.let { cd ->
            for (i in 0 until cd.itemCount) cd.getItemAt(i)?.uri?.let { out += it }
        }
        if (out.isEmpty()) intent.data?.let { out += it }
        return out.distinct()
    }
}

object FilePickers {
    fun intentFor(context: Context, mimeTypes: List<String>): Intent {
        val types = mimeTypes.map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("*/*") }
        val open = baseIntent(Intent.ACTION_OPEN_DOCUMENT, types)
        if (hasEnabledHandler(context, open)) return open
        return baseIntent(Intent.ACTION_GET_CONTENT, types)
    }

    private fun baseIntent(action: String, types: List<String>): Intent {
        val intent = Intent(action)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (types.size == 1) {
            intent.type = types[0]
        } else {
            intent.type = "*/*"
            intent.putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
        }
        return intent
    }

    private fun hasEnabledHandler(context: Context, intent: Intent): Boolean =
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager
                .queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                .any { it.activityInfo?.enabled == true }
        }.getOrDefault(false)

    /**
     * 网页附件选择（Muse 网页/通用浏览器）：网页给的选择意图
     * 若在这台机器上没应用能接，换另一条路线再试，不直接失败。
     */
    fun webChooserIntent(
        context: Context,
        params: WebChromeClient.FileChooserParams?
    ): Intent? {
        val fromPage = params?.createIntent()
        if (fromPage != null && hasEnabledHandler(context, fromPage)) {
            return fromPage
        }
        val accept = params?.acceptTypes?.filter { it.isNotBlank() }
            .orEmpty().ifEmpty { listOf("*/*") }
        val fallback = intentFor(context, accept)
        if (params?.mode ==
            WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
            fallback.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        return if (hasEnabledHandler(context, fallback)) fallback else fromPage
    }
}
