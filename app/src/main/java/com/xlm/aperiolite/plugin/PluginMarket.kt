package com.xlm.aperiolite.plugin

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * 插件市场（本地静态目录，无服务端不编造在线商店）：
 * 目录随应用发布，条目要么是内置包一键启用，要么是
 * 外部包下载地址+SHA256，下载后先验签再让用户确认，
 * 绝不静默安装。解包前逐项查路径穿越（zip-slip）。
 */
data class MarketEntry(
    val id: String,
    val name: String,
    val description: String,
    val version: String,
    /** 内置包 id（非空=一键启用，不下载）；空=外部包。 */
    val builtinPackId: String = "",
    val downloadUrl: String = "",
    /** 外部包 SHA256（小写十六进制），没填不许装。 */
    val sha256: String = ""
)

/** 市场目录：只放真有的。外部包没核实地址/校验不进目录。 */
object PluginMarketCatalog {
    val entries: List<MarketEntry> = listOf(
        MarketEntry("local-image-edit", "本地改图",
            "去水印、裁剪、去贴纸、旋转、滤镜、加文字，本地处理",
            "1.0.0", builtinPackId = "imageedit"),
        MarketEntry("video-studio", "视频工坊",
            "制作、拼接、配音、去水印，本地处理",
            "1.0.0", builtinPackId = "videostudio"),
        MarketEntry("oral-register", "口腔就诊登记",
            "说一句话录入就诊记录，需导入插件包并启用",
            "1.4.3"),
        MarketEntry("pc-control", "电脑远程控制",
            "打字、文件、剪贴板，需先配对电脑",
            "1.0.0", builtinPackId = "pccontrol")
    )

    /**
     * 解析静态索引 index.json（适配 Gemini 骨架字段
     * id/name/version/url/sha256/summary）：只收 https
     * 下载地址+64 位校验码的条目，坏条目跳过不整表陪葬。
     * 拉取走 SharedHttp（签名已核：client(connectSec,
     * readSec, writeSec, callSec)），下载后仍走
     * PluginMarketGuard 验签+确认，不静默装。
     */
    fun parseIndex(json: String): List<MarketEntry> {
        val arr = runCatching {
            org.json.JSONObject(json).optJSONArray("plugins")
        }.getOrNull() ?: return emptyList()
        val out = mutableListOf<MarketEntry>()
        val idRe = Regex("[a-zA-Z0-9._-]{1,64}")
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val url = o.optString("url").trim()
            val sha = o.optString("sha256").trim().lowercase()
            if (!idRe.matches(id)) continue
            if (!url.startsWith("https://")) continue
            if (sha.length != 64 ||
                sha.any { it !in '0'..'9' && it !in 'a'..'f' })
                continue
            out += MarketEntry(id,
                o.optString("name").ifBlank { id },
                o.optString("summary"),
                o.optString("version").ifBlank { "0.0.0" },
                downloadUrl = url, sha256 = sha)
        }
        return out
    }

    fun search(query: String): List<MarketEntry> {
        val q = query.trim()
        if (q.isEmpty()) return entries
        return entries.filter {
            q in it.name || q in it.description || q in it.id }
    }
}

/** 安装判定结果：永远先确认，不静默装。 */
sealed class MarketInstallDecision {
    data class EnableBuiltin(val packId: String) :
        MarketInstallDecision()
    data class NeedsConfirm(val entry: MarketEntry,
        val reason: String) : MarketInstallDecision()
    data class Rejected(val reason: String) :
        MarketInstallDecision()
}

object PluginMarketGuard {

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /**
     * 外部包验签：目录没填校验、校验对不上都拒绝；
     * 对上了也只到「待确认」，不直接装。
     */
    fun verifyDownload(entry: MarketEntry,
        bytes: ByteArray): MarketInstallDecision {
        if (entry.builtinPackId.isNotBlank())
            return MarketInstallDecision.EnableBuiltin(
                entry.builtinPackId)
        if (bytes.isEmpty())
            return MarketInstallDecision.Rejected(
                "下载到的文件是空的，未安装")
        if (entry.sha256.isBlank())
            return MarketInstallDecision.Rejected(
                "这个插件目录里没登记校验码，为安全不安装")
        val actual = sha256Hex(bytes)
        if (!actual.equals(entry.sha256.trim(),
                ignoreCase = true))
            return MarketInstallDecision.Rejected(
                "文件校验对不上（可能下载损坏或被换过），未安装")
        return MarketInstallDecision.NeedsConfirm(entry,
            "校验通过，确认后才安装，不会自动装")
    }

    /**
     * 路径穿越检查：条目名不许绝对路径、不许 .. 段、
     * 不许反斜杠盘符。返回第一个坏条目名，null=全过。
     */
    fun firstUnsafeZipEntry(bytes: ByteArray): String? {
        return try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                var e = zip.nextEntry
                while (e != null) {
                    if (isUnsafeEntryName(e.name)) return e.name
                    e = zip.nextEntry
                }
                null
            }
        } catch (_: Exception) {
            "（读不懂的压缩包）"
        }
    }

    fun isUnsafeEntryName(name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return true
        if (n.startsWith("/") || n.startsWith("\\")) return true
        if (Regex("^[A-Za-z]:").containsMatchIn(n)) return true
        val parts = n.replace('\\', '/').split('/')
        return parts.any { it == ".." }
    }

    /** 下载包全套检查：验签 + 路径穿越，都过才待确认。 */
    fun checkPackage(entry: MarketEntry,
        bytes: ByteArray): MarketInstallDecision {
        val v = verifyDownload(entry, bytes)
        if (v !is MarketInstallDecision.NeedsConfirm) return v
        val bad = firstUnsafeZipEntry(bytes)
        if (bad != null) return MarketInstallDecision.Rejected(
            "插件包里有不安全的路径（" + bad.take(60) +
                "），未安装")
        return v
    }
}
