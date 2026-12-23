package com.xlm.aperiolite.plugin

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexPluginMarket1 by lazy { Regex("[a-zA-Z0-9._-]{1,64}") }
private val cachedRegexPluginMarket2 by lazy { Regex("^[A-Za-z]:") }

/**
 * 插件市场：先把目录和安装判定做对，入口还没开。
 *
 * AP 没有自己的插件服务器，也不编造在线商店。目录就两类：
 * 内置包（PluginManifest 里真有的包，一键启用不下载）和
 * 外部包（给下载地址+SHA256 校验码）。外部包下载下来先
 * 验校验码、查包内路径，再让用户确认，绝不静默安装；
 * 确认后仍走代码插件导入那套检查（manifest.json 清单、
 * main.js 入口、@permissions 权限声明，见 CodePlugins），
 * 市场这一层不另开后门。等入口正式接线时再开放界面，
 * 现在不留点进去没反应的半吊子入口。
 */
data class MarketEntry(
    val id: String,
    val name: String,
    val description: String,
    val version: String,
    /** 内置包 id（非空=一键启用，不下载）；空=外部包。 */
    val builtinPackId: String = "",
    val downloadUrl: String = "",
    /** 外部包 SHA256（小写十六进制），没登记不许装。 */
    val sha256: String = ""
)

/** 市场目录：只放真有的，没核实地址和校验码的外部包不进目录。 */
object PluginMarketCatalog {
    val entries: List<MarketEntry> = listOf(
        MarketEntry("local-image-edit", "本地改图",
            "去水印、裁剪、去贴纸、旋转、滤镜、加文字，" +
                "走手机本机处理",
            "1.0.0", builtinPackId = "imageedit"),
        MarketEntry("video-studio", "视频工坊",
            "制作、拼接、配音、音画对齐，本地处理为主",
            "1.0.0", builtinPackId = "videostudio"),
        MarketEntry("oral-register", "口腔就诊登记",
            "说一句话录入就诊记录，需导入插件包并启用",
            "1.4.3"),
        MarketEntry("pc-control", "电脑远程控制",
            "打字、快捷键、文件、剪贴板，需先在设备空间" +
                "配对电脑",
            "1.0.0", builtinPackId = "pccontrol")
    )

    /**
     * 解析静态索引（以后真有托管地址时拉这个文件）：
     * 字段跟 MarketEntry 同名，id/name/description/
     * version/downloadUrl/sha256。只收 https 下载地址
     * +64 位校验码的条目，坏条目跳过不整表陪葬，
     * 同 id 只留第一条。拉取和下载走 SharedHttp，
     * 下完仍过 PluginMarketGuard 验签+用户确认。
     */
    fun parseIndex(json: String): List<MarketEntry> {
        val arr = runCatching {
            org.json.JSONObject(json).optJSONArray("plugins")
        }.getOrNull() ?: return emptyList()
        val out = mutableListOf<MarketEntry>()
        val seenIds = mutableSetOf<String>()
        val idRe = cachedRegexPluginMarket1
        for (i in 0 until arr.length()) {
            if (out.size >= MAX_INDEX_ENTRIES) break
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val url = o.optString("downloadUrl").trim()
            val sha = o.optString("sha256").trim().lowercase()
            if (!idRe.matches(id) || id in seenIds) continue
            if (!url.startsWith("https://")) continue
            if (sha.length != 64 ||
                sha.any { it !in '0'..'9' && it !in 'a'..'f' })
                continue
            seenIds += id
            out += MarketEntry(id,
                o.optString("name").trim().ifBlank { id }
                    .take(40),
                o.optString("description").trim().take(200),
                o.optString("version").trim()
                    .ifBlank { "0.0.0" }.take(20),
                downloadUrl = url, sha256 = sha)
        }
        return out
    }

    private const val MAX_INDEX_ENTRIES = 200

    fun search(query: String): List<MarketEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return entries
        return entries.filter {
            q in it.name.lowercase() ||
                q in it.description.lowercase() ||
                q in it.id.lowercase() }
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

    /** 与代码插件导入同一口径：包内文件数上限。 */
    private const val MAX_PACKAGE_ENTRIES = 200

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /**
     * 外部包验签：目录没登记校验码、校验对不上都拒绝；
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
     * 包内路径是否不安全，口径跟代码插件导入一致：
     * 反斜杠、.. 段、绝对路径、盘符一律拒，免得市场
     * 放行了、导入时又被打回（或反过来留个洞）。
     */
    fun isUnsafeEntryName(name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return true
        if ('\\' in n) return true
        if (n.startsWith("/")) return true
        if (cachedRegexPluginMarket2.containsMatchIn(n)) return true
        return n.split('/').any { it == ".." }
    }

    /** 第一个不安全的包内路径，null=路径全过。 */
    fun firstUnsafeZipEntry(bytes: ByteArray): String? =
        scanPackage(bytes).first

    /**
     * 整包问题：路径不安全、文件太多、没有
     * manifest.json 清单、读不懂的压缩包，都返回
     * 人话原因；null=能进确认环节。清单和入口的
     * 细查在导入时做，这里先挡明显不对的包。
     */
    fun packageProblem(bytes: ByteArray): String? {
        val (bad, names) = scanPackage(bytes)
        if (bad != null) return "插件包里有不安全的路径（" +
            bad.take(60) + "），未安装"
        if (names == null) return "这个文件读不懂，" +
            "不是能用的插件包，未安装"
        if (names.size > MAX_PACKAGE_ENTRIES)
            return "插件包文件太多，未安装"
        if ("manifest.json" !in names)
            return "插件包里没有 manifest.json 清单，未安装"
        return null
    }

    /** 扫一遍包：(第一个坏路径, 全部条目名)；读不懂时后者为 null。 */
    private fun scanPackage(
        bytes: ByteArray): Pair<String?, Set<String>?> {
        return try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                val names = mutableSetOf<String>()
                var e = zip.nextEntry
                while (e != null) {
                    if (isUnsafeEntryName(e.name))
                        return e.name to null
                    if (!e.isDirectory) names += e.name
                    if (names.size > MAX_PACKAGE_ENTRIES)
                        return null to names
                    e = zip.nextEntry
                }
                null to names
            }
        } catch (_: Exception) {
            "（读不懂的压缩包）" to null
        }
    }

    /** 下载包全套检查：验签 + 整包检查，都过才待确认。 */
    fun checkPackage(entry: MarketEntry,
        bytes: ByteArray): MarketInstallDecision {
        val v = verifyDownload(entry, bytes)
        if (v !is MarketInstallDecision.NeedsConfirm) return v
        val problem = packageProblem(bytes)
        if (problem != null)
            return MarketInstallDecision.Rejected(problem)
        return v
    }
}
