package com.xlm.aperiolite.tools

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.BackgroundSnapshot
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.core.CrashLog
import com.xlm.aperiolite.core.NodeService
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexDshPackTools1 by lazy { Regex("(?im)^Main-Class:\\s*(.+)$") }
private val cachedRegexDshPackTools2 by lazy { Regex("""([\w.\-]+@[\w.\-]+(?::\d+)?)\s+(.+)""",
            RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexDshPackTools3 by lazy { Regex("""[\w.\-（）()\u4e00-\u9fa5]+\.(?:jar|apk|zip)""") }
private val cachedRegexDshPackTools4 by lazy { Regex("""口令[:：]\s*(\S+)""") }
private val cachedRegexDshPackTools5 by lazy { Regex("""[\w.\-]+\.ap2share""") }
private val cachedRegexDshPackTools6 by lazy { Regex("""内容[:：](.+)""", RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexDshPackTools7 by lazy { Regex("""(?:Ubuntu|ubuntu|Linux)里执行[:：]?\s*(.+)""",
        RegexOption.DOT_MATCHES_ALL) }
private val cachedRegexDshPackTools8 by lazy { Regex("""(?i)ssh(执行|连)[:：]?\s*""") }

/**
 * DSH GO 截图对照补齐（只补 AP2 真缺、真能用的）：
 * 诊断导出 zip / jar·apk·zip 拆包查看 / 加密分享包（带有效期）/
 * 本机 Linux 环境（proot Ubuntu 接入）/ 引擎启停重启日志重置 / SSH 远程。
 * 已有不重复：插件技能、计划模式、手机操控、悬浮宠物、插话合并、
 * 网页模式、生图视频、Markdown。红队破甲类不做。
 * 加密分享是本地文件不是链接（没服务器不假装有链接），
 * proot 不打包整套 Ubuntu（几百 MB），接手机上已装的 Termux/proot-distro。
 */

internal object DshLogic {
    /** MANIFEST.MF 读取上限 1MB：Main-Class 在文件头附近，
     *  超大清单（压缩炸弹条目）只读前 1MB 找，不整份进内存。 */
    const val MAX_MANIFEST_BYTES = 1024 * 1024

    /** class 反射嗅探读取上限（与旧的声明大小门槛一致）。 */
    const val MAX_CLASS_SNIFF_BYTES = 2_000_000

    /**
     * 限长读流：最多读 [maxBytes] 字节就停（截断语义，
     * 给找 Main-Class/嗅探标记用），不信任 zip 条目声明
     * 的大小——声明小、实际解压巨大的条目也只读上限。
     */
    fun readLimitedBytes(input: java.io.InputStream,
                         maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, 0,
                minOf(buf.size, maxBytes - total))
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    /** 拆包统计：纯逻辑，单测可跑。 */
    data class ArchiveInfo(
        val entries: Int, val classes: Int, val dex: Int,
        val nativeLibs: Int, val mainClass: String,
        val reflectionClasses: List<String>, val topClasses: List<String>,
        val signedEntries: Int
    )

    fun inspectArchive(file: File): ArchiveInfo {
        var entries = 0; var classes = 0; var dex = 0
        var nativeLibs = 0; var signed = 0
        var mainClass = ""
        val reflection = mutableListOf<String>()
        val top = mutableListOf<String>()
        ZipFile(file).use { zip ->
            val all = zip.entries().toList()
            entries = all.size
            for (e in all) {
                val n = e.name
                when {
                    n.endsWith(".class") -> {
                        classes++
                        if (top.size < 8 && n.count { it == '/' } <= 2)
                            top += n.removeSuffix(".class").replace('/', '.')
                        if (reflection.size < 8 && e.size in 1..2_000_000) {
                            val bytes = runCatching {
                                zip.getInputStream(e).use {
                                    readLimitedBytes(it,
                                        MAX_CLASS_SNIFF_BYTES)
                                }
                            }.getOrNull()
                            if (bytes != null) {
                                val s = String(bytes, Charsets.ISO_8859_1)
                                if ("java/lang/reflect" in s ||
                                    "ClassLoader" in s && "defineClass" in s)
                                    reflection += n.removeSuffix(".class")
                                        .replace('/', '.')
                            }
                        }
                    }
                    n.endsWith(".dex") -> dex++
                    n.endsWith(".so") -> nativeLibs++
                    n.startsWith("META-INF/") &&
                        (n.endsWith(".RSA") || n.endsWith(".DSA") ||
                            n.endsWith(".EC") || n.endsWith(".SF")) -> signed++
                    n == "META-INF/MANIFEST.MF" -> {
                        val text = runCatching {
                            zip.getInputStream(e).use {
                                String(readLimitedBytes(it,
                                    MAX_MANIFEST_BYTES),
                                    Charsets.UTF_8)
                            }
                        }.getOrDefault("")
                        mainClass = cachedRegexDshPackTools1
                            .find(text)?.groupValues?.get(1)?.trim().orEmpty()
                    }
                }
            }
        }
        return ArchiveInfo(entries, classes, dex, nativeLibs, mainClass,
            reflection, top, signed)
    }

    /** 加密分享包：PBKDF2+AES-GCM，文件头带过期时间。 */
    fun encryptShare(plain: String, password: String, expireAt: Long): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(password, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val enc = Base64.getEncoder()
        return JSONObject()
            .put("format", "ap2share").put("version", 1)
            .put("expireAt", expireAt)
            .put("salt", enc.encodeToString(salt))
            .put("iv", enc.encodeToString(iv))
            .put("body", enc.encodeToString(body)).toString()
    }

    fun decryptShare(json: String, password: String, now: Long): String {
        val o = JSONObject(json)
        require(o.optString("format") == "ap2share") { "不是加密分享包" }
        val expireAt = o.optLong("expireAt", 0)
        require(expireAt == 0L || now <= expireAt) { "分享包已过期" }
        val dec = Base64.getDecoder()
        val key = deriveKey(password, dec.decode(o.getString("salt")))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key,
            GCMParameterSpec(128, dec.decode(o.getString("iv"))))
        return String(cipher.doFinal(dec.decode(o.getString("body"))),
            Charsets.UTF_8)
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }

    fun expireDays(text: String): Long = when {
        "永久" in text -> 0L
        "30天" in text || "三十天" in text -> 30L
        else -> 7L
    }

    fun shellQuote(s: String): String =
        "'" + s.replace("'", "'\\''") + "'"

    fun sshTarget(text: String): Pair<String, String>? {
        val m = cachedRegexDshPackTools2.find(text) ?: return null
        return m.groupValues[1] to m.groupValues[2].trim()
    }
}

private fun dshPack(
    id: String, name: String, tools: List<Tool>, description: String
): Pair<PluginManifest, Plugin> =
    PluginManifest(id, name, "1.0.0", 1, 1, description = description) to
        object : Plugin {
            override val name = name
            override fun tools() = tools
        }

private fun downloadsDir(): File =
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

private fun diagnosticsTool() = Ap1Tool(
    "诊断导出", "diagnostics_export",
    "导出诊断包 zip 到 Download：版本、设备、运行日志（已脱敏）、崩溃记录、节点状态。" +
        "例：导出诊断 / 诊断包",
    listOf("导出诊断", "诊断包", "诊断导出"),
    Risk.SAFE
) { ctx, _ ->
    val info = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0)
    }.getOrNull()
    val device = buildString {
        appendLine("Aperio " + (info?.versionName ?: "?") +
            " (" + (info?.longVersionCode ?: 0) + ")")
        appendLine("设备 " + Build.MANUFACTURER + " " + Build.MODEL)
        appendLine("Android " + Build.VERSION.RELEASE +
            " (API " + Build.VERSION.SDK_INT + ")")
        appendLine("架构 " + Build.SUPPORTED_ABIS.joinToString(","))
        appendLine("节点服务 " + if (NodeService.isRunning()) "运行中" else "未运行")
        appendLine("导出时间 " + SimpleDateFormat(
            "yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date()))
    }
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
    val out = File(downloadsDir(), "ap2-diagnostics-$stamp.zip")
    val ok = runCatching {
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            fun add(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            add("device.txt", device)
            add("app-log.txt", AppLog.exportText()
                .ifBlank { "（本次运行还没有日志）" })
            add("crash.txt", CrashLog.exportText(ctx)
                .ifBlank { "（没有崩溃记录）" })
            add("state.txt", BackgroundSnapshot.exportText())
        }
        // 回读核实：真能打开且三件齐才报成功
        ZipFile(out).use { zip ->
            val names = zip.entries().toList().map { it.name }.toSet()
            names.containsAll(setOf("device.txt", "app-log.txt", "crash.txt", "state.txt"))
        } && out.length() > 0
    }.getOrDefault(false)
    if (ok) ToolResult(true, "诊断包已导出到 Download/" + out.name +
        "（" + out.length() / 1024 + " KB，日志已脱敏不带密钥）")
    else ToolResult(false, "诊断包导出失败，文件没写成（检查存储权限）")
}

private fun archiveTool() = Ap1Tool(
    "拆包查看", "archive_inspect",
    "拆 jar/apk/zip 看结构：文件数、class 数、dex、原生库、入口类、反射加载、签名。" +
        "例：拆包查看 Download/xxx.jar；反编译看看 xxx.apk（只看结构不反编译源码）",
    listOf("拆包", "反编译看看", "jar里面", "apk里面有什么"),
    Risk.SAFE
) { ctx, text ->
    val name = cachedRegexDshPackTools3
        .find(text)?.value
    val path = ap1PathInText(text)
    val file = path?.let { ap1StorageFile(it) }
        ?: name?.let { ap1FindByName(ctx, it) }
    when {
        file == null || !file.isFile -> ToolResult(false,
            "没找到要拆的文件，没办成，告诉我文件路径就行")
        file.length() > 512L * 1024 * 1024 -> ToolResult(false,
            "文件超过 512MB，太大了不拆")
        else -> runCatching {
            val i = DshLogic.inspectArchive(file)
            val sb = StringBuilder()
            sb.appendLine(file.name + "：" + i.entries + " 个文件，" +
                file.length() / 1024 + " KB")
            if (i.classes > 0) sb.appendLine("class 共 " + i.classes + " 个")
            if (i.dex > 0) sb.appendLine("dex 共 " + i.dex + " 个")
            if (i.nativeLibs > 0)
                sb.appendLine("原生库 .so 共 " + i.nativeLibs + " 个")
            if (i.mainClass.isNotBlank())
                sb.appendLine("入口类 Main-Class：" + i.mainClass)
            if (file.name.endsWith(".apk", true)) {
                val pm = ctx.packageManager
                val pi = runCatching {
                    @Suppress("DEPRECATION")
                    pm.getPackageArchiveInfo(file.path,
                        PackageManager.GET_SIGNING_CERTIFICATES)
                }.getOrNull()
                if (pi != null) {
                    sb.appendLine("包名 " + pi.packageName +
                        " 版本 " + (pi.versionName ?: "?"))
                    val cert = pi.signingInfo?.apkContentsSigners
                        ?.firstOrNull()?.toByteArray()
                    if (cert != null) sb.appendLine("签名证书 SHA-256：" +
                        MessageDigest.getInstance("SHA-256").digest(cert)
                            .joinToString("") { "%02x".format(it) })
                } else sb.appendLine("这个 apk 的包信息读不出来")
            } else if (i.signedEntries > 0)
                sb.appendLine("带签名文件 " + i.signedEntries + " 个")
            if (i.reflectionClasses.isNotEmpty())
                sb.appendLine("用了反射/动态加载的类（前" +
                    i.reflectionClasses.size + "个）：" +
                    i.reflectionClasses.joinToString("、"))
            if (i.topClasses.isNotEmpty())
                sb.appendLine("顶层类示例：" + i.topClasses.joinToString("、"))
            sb.append("只看结构，没反编译源码")
            ToolResult(true, sb.toString())
        }.getOrElse {
            ToolResult(false, "拆不开：" + (it.message ?: "不是 zip 格式") +
                "，没办成")
        }
    }
}

private fun encryptedShareTool() = Ap1Tool(
    "加密分享", "encrypted_share",
    "把文字做成加密分享包文件（带口令、7天/30天/永久有效期），或打开别人给的分享包。" +
        "例：加密分享 口令：abc 有效期30天 内容：要分享的话；" +
        "打开加密分享 Download/xxx.ap2share 口令：abc",
    listOf("加密分享", "打开加密分享", "分享包"),
    Risk.CONFIRM, contentBody = true
) { ctx, text ->
    val password = cachedRegexDshPackTools4.find(text)
        ?.groupValues?.get(1).orEmpty()
    if (password.isBlank())
        ToolResult(false, "没加密分享：还缺口令，告诉我口令就行")
    else if ("打开" in text.take(12)) {
        val name = cachedRegexDshPackTools5.find(text)?.value
        val path = ap1PathInText(text)
        val file = path?.let { ap1StorageFile(it) }
            ?: name?.let { ap1FindByName(ctx, it) }
        if (file == null || !file.isFile)
            ToolResult(false, "没找到分享包文件，未打开")
        else runCatching {
            val plain = DshLogic.decryptShare(
                file.readText(), password, System.currentTimeMillis())
            ToolResult(true, "分享包内容：\n" + plain.take(4000))
        }.getOrElse {
            ToolResult(false, "打不开：" +
                (it.message ?: "口令不对或文件坏了"))
        }
    } else {
        val content = cachedRegexDshPackTools6
            .find(text)?.groupValues?.get(1)?.trim().orEmpty()
        if (content.isBlank())
            ToolResult(false, "没加密分享：还没说分享什么，把内容发我就行")
        else {
            val days = DshLogic.expireDays(text)
            val expireAt = if (days == 0L) 0L
                else System.currentTimeMillis() + days * 86_400_000L
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA)
                .format(Date())
            val out = File(downloadsDir(), "ap2-share-$stamp.ap2share")
            val ok = runCatching {
                out.writeText(DshLogic.encryptShare(content, password, expireAt))
                // 回读验真：自己能解开才算做成
                DshLogic.decryptShare(out.readText(), password,
                    System.currentTimeMillis()) == content
            }.getOrDefault(false)
            if (ok) ToolResult(true, "加密分享包已生成 Download/" + out.name +
                "（" + if (days == 0L) "永久有效" else days.toString() + "天有效" +
                "）。把文件发给对方，对方在 AP 里说「打开加密分享 " +
                out.name + " 口令：…」就能看。这是文件不是链接")
            else ToolResult(false, "分享包没做成（检查存储权限）")
        }
    }
}

private fun linuxEnvTool() = Ap1Tool(
    "本机Linux", "linux_env",
    "本机 Linux 环境（proot Ubuntu）：查状态，或在 Ubuntu 里跑命令。" +
        "需要手机已装 Termux + proot-distro 并装好 ubuntu，没装会明说怎么装。" +
        "例：Linux环境状态；Ubuntu里执行 uname -a",
    listOf("Linux环境", "Ubuntu里执行", "ubuntu里执行", "proot"),
    Risk.CONFIRM
) { ctx, text ->
    val termux = runCatching {
        ctx.packageManager.getPackageInfo("com.termux", 0); true
    }.getOrDefault(false)
    val cmd = cachedRegexDshPackTools7.find(text)?.groupValues?.get(1)?.trim()
    if (!termux) ToolResult(false,
        "手机还没装 Termux，Linux 环境跑不起来。装好 Termux 后在里面执行 " +
            "pkg install proot-distro && proot-distro install ubuntu，" +
            "再回来用。AP 不打包整套 Ubuntu（几百 MB）")
    else if (cmd.isNullOrBlank()) {
        val (ok, out) = ChannelPolicy.runShellAuto(ctx,
            "ls /data/data/com.termux/files/usr/var/lib/proot-distro/" +
                "installed-rootfs/ 2>/dev/null; " +
                "ls /data/data/com.termux/files/usr/bin/proot-distro 2>/dev/null")
        ToolResult(true, "Termux 已装。" + if (ok && "ubuntu" in out)
            "Ubuntu 已装好，可以说「Ubuntu里执行 uname -a」"
        else "Ubuntu 还没装好（或读不到）：在 Termux 里执行 " +
            "pkg install proot-distro && proot-distro install ubuntu")
    } else if (TerminalEngine.dangerOf(cmd).first ==
        TerminalEngine.Danger.BLOCKED)
        ToolResult(false, TerminalEngine.dangerOf(cmd).second)
    else {
        val full = "/data/data/com.termux/files/usr/bin/proot-distro " +
            "login ubuntu -- /bin/bash -lc " + DshLogic.shellQuote(cmd)
        val (ok, out) = ChannelPolicy.runShellAuto(ctx, full)
        ToolResult(ok, if (out.isBlank())
            if (ok) "执行完了，没有输出" else "执行失败，没拿到输出"
        else out.take(4000))
    }
}

private fun engineTool() = Ap1Tool(
    "引擎管理", "engine_control",
    "节点引擎管理：状态/启动/停止/重启/日志/重置。" +
        "例：引擎状态；重启引擎；引擎日志",
    listOf("引擎状态", "启动引擎", "停止引擎", "重启引擎", "引擎日志", "重置引擎"),
    Risk.CONFIRM
) { ctx, text ->
    when {
        "日志" in text -> ToolResult(true,
            AppLog.snapshot().takeLast(30).joinToString("\n")
                .ifBlank { "本次运行还没有日志" })
        "停止" in text -> {
            NodeService.stop(ctx)
            ToolResult(!NodeService.isRunning(),
                if (NodeService.isRunning()) "引擎没停掉，还在运行"
                else "引擎已停止")
        }
        "重启" in text || "重置" in text -> {
            NodeService.stop(ctx)
            if ("重置" in text) AppLog.clear()
            val msg = NodeService.start(ctx)
            ToolResult(NodeService.isRunning(),
                if (NodeService.isRunning()) "引擎已" +
                    (if ("重置" in text) "重置并" else "") + "重启：" + msg
                else "引擎重启失败：" + msg)
        }
        "启动" in text -> {
            val msg = NodeService.start(ctx)
            ToolResult(NodeService.isRunning(), msg)
        }
        else -> ToolResult(true, "引擎" +
            if (NodeService.isRunning()) "运行中" else "未运行")
    }
}

private fun sshTool() = Ap1Tool(
    "SSH远程", "ssh_remote",
    "SSH 连远程主机跑一条命令（免密密钥登录，BatchMode 不等输密码）。" +
        "例：SSH执行 user@192.168.1.10 uname -a。手机没 ssh 命令会明说",
    listOf("SSH执行", "ssh执行", "SSH连"),
    Risk.CONFIRM
) { ctx, text ->
    val parsed = DshLogic.sshTarget(
        text.replace(cachedRegexDshPackTools8, ""))
    if (parsed == null) ToolResult(false,
        "没执行：没认出要连哪台机器，告诉我主机地址和要跑的命令就行")
    else {
        val (target, cmd) = parsed
        if (TerminalEngine.dangerOf(cmd).first ==
            TerminalEngine.Danger.BLOCKED)
            ToolResult(false, TerminalEngine.dangerOf(cmd).second)
        else {
            val host = target.substringAfter('@')
            val port = host.substringAfter(':', "").toIntOrNull()
            val userHost = target.substringBeforeLast(':')
                .takeIf { port != null } ?: target
            val ssh = "command -v ssh || ls /data/data/com.termux/" +
                "files/usr/bin/ssh 2>/dev/null"
            val (hasOk, hasOut) = ChannelPolicy.runShellAuto(ctx, ssh)
            val sshBin = hasOut.trim().lines().firstOrNull().orEmpty()
            if (!hasOk || sshBin.isBlank()) ToolResult(false,
                "手机上没有 ssh 命令，没办成。装 Termux 后 pkg install openssh，" +
                    "或用电脑控制连已配对的电脑")
            else {
                val full = DshLogic.shellQuote(sshBin) +
                    " -o BatchMode=yes -o ConnectTimeout=8" +
                    " -o StrictHostKeyChecking=accept-new" +
                    (if (port != null) " -p $port" else "") + " " +
                    DshLogic.shellQuote(userHost) + " " +
                    DshLogic.shellQuote(cmd)
                val (ok, out) = ChannelPolicy.runShellAuto(ctx, full)
                ToolResult(ok, out.ifBlank {
                    if (ok) "执行完了，没有输出"
                    else "SSH 没连上或执行失败（检查地址、密钥免密、网络）"
                }.take(4000))
            }
        }
    }
}

object DshPackTools {
    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        dshPack("diagnostics", "诊断导出",
            listOf(diagnosticsTool()), "诊断包 zip：版本/设备/日志/崩溃"),
        dshPack("archiveinspect", "拆包查看",
            listOf(archiveTool()), "jar/apk/zip 结构、入口类、反射、签名"),
        dshPack("encryptedshare", "加密分享",
            listOf(encryptedShareTool()), "带口令和有效期的加密分享包文件"),
        dshPack("linuxenv", "本机Linux",
            listOf(linuxEnvTool()), "proot Ubuntu 状态与命令（接 Termux）"),
        dshPack("enginectl", "引擎管理",
            listOf(engineTool()), "节点引擎启停/重启/日志/重置"),
        dshPack("sshremote", "SSH远程",
            listOf(sshTool()), "SSH 远程主机跑命令")
    )
}
