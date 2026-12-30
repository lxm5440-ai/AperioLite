package com.xlm.aperiolite.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.xlm.aperiolite.core.SharedHttp
import com.xlm.aperiolite.core.AppLog
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.InflaterInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/** On-demand Agent-VScreen update. Certificate pin comes from the VScreen release process. */
internal object AgentVScreenUpdater {
    const val PACKAGE = "com.kilon.agentvscreen"
    const val RELEASE_PAGE = "https://github.com/lxm5440-ai/agent-vscreen-clean/releases/latest"
    private const val RELEASE_MANIFEST = "https://github.com/lxm5440-ai/agent-vscreen-clean/releases/latest/download/update.json"
    private const val RAW_MANIFEST = "https://raw.githubusercontent.com/lxm5440-ai/agent-vscreen-clean/main/update.json"
    private const val CERT_SHA256 = "e282e4fc82909a4e4fa493e6d5ef02c77d6783734cb5c560076ceb2fb1e795e8"
    private const val MAGIC = "AP2PATCH1"
    private val hosts = setOf("github.com", "raw.githubusercontent.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")
    private val http by lazy { SharedHttp.client(SharedHttp.Timeouts.UPDATE) }

    data class Installed(val version: String, val code: Long)
    sealed class Result {
        data class Latest(val version: String) : Result()
        data class Ready(val version: String, val apk: File, val viaPatch: Boolean, val bytes: Long, val sha256: String) : Result()
        data class Failed(val message: String) : Result()
    }
    private data class Manifest(
        val version: String, val code: Long, val apkUrl: String, val apkSize: Long, val apkSha: String,
        val certSha: String, val patchFormat: String, val patchFromCode: Long, val patchFromSha: String,
        val patchUrl: String, val patchSize: Long, val patchSha: String, val patchResultSha: String
    )

    fun installed(ctx: Context): Installed? = runCatching {
        val p = ctx.packageManager.getPackageInfo(PACKAGE, 0)
        Installed(p.versionName.orEmpty(), p.longVersionCode)
    }.getOrNull()

    fun checkAndDownload(ctx: Context, progress: (String) -> Unit): Result {
        val current = installed(ctx)
        return try {
            progress("正在读取副屏更新清单…")
            val (release, releaseError) = fetchManifest(RELEASE_MANIFEST)
            val (raw, rawError) = fetchManifest(RAW_MANIFEST)
            if (release == null || raw == null) return Result.Failed(
                "双源清单未能同时读取：Release=" + (releaseError ?: "成功") +
                    "；仓库=" + (rawError ?: "成功") + "。为避免下载错误版本，已停止。")
            if (release.code != raw.code || release.version != raw.version ||
                release.apkSha != raw.apkSha || release.apkSize != raw.apkSize ||
                release.patchSha != raw.patchSha || release.patchUrl != raw.patchUrl ||
                release.patchSize != raw.patchSize || release.patchFromCode != raw.patchFromCode ||
                release.patchFromSha != raw.patchFromSha || release.patchResultSha != raw.patchResultSha ||
                release.patchFormat != raw.patchFormat || release.certSha != raw.certSha ||
                release.apkUrl != raw.apkUrl) {
                return Result.Failed("副屏 Release 与仓库 update.json 不一致，已拒绝更新（若刚刚发版，可能是 GitHub CDN 缓存尚未同步，请几分钟后重试）。")
            }
            val m = release
            if (current != null && m.code <= current.code) return Result.Latest(current.version)
            val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
            val output = File(dir, "agent-vscreen-" + m.code + ".apk")
            var patched = false
            if (current != null && m.patchUrl.isNotBlank() && m.patchFromCode == current.code) {
                val old = File(ctx.packageManager.getApplicationInfo(PACKAGE, 0).sourceDir)
                val patch = File(dir, "agent-vscreen-" + m.patchFromCode + "-" + m.code + ".patch")
                val ok = runCatching {
                    progress("正在核对当前副屏版本…")
                    if (sha256(old) != m.patchFromSha) false else {
                        progress("正在下载增量更新…")
                        download(m.patchUrl, patch, m.patchSize) { progress("正在下载增量更新… " + it + "%") }
                        if (sha256(patch) != m.patchSha) false else {
                            val applied = when (m.patchFormat) {
                                "bsdiff4" -> applyBsdiff(old, patch, output, m.apkSize)
                                "AP2PATCH1" -> applyPatch(old, patch, output, m.apkSize)
                                else -> false
                            }
                            applied && sha256(output) == m.apkSha
                        }
                    }
                }.getOrDefault(false)
                patch.delete()
                if (ok && verifyApk(ctx, output, m)) patched = true else output.delete()
            }
            if (!patched) {
                progress("增量不适用，改为下载完整副屏安装包…")
                val ok = runCatching {
                    download(m.apkUrl, output, m.apkSize) { progress("正在下载完整安装包… " + it + "%") }
                    sha256(output) == m.apkSha
                }.getOrDefault(false)
                if (!ok) {
                    if (output.length() >= m.apkSize) output.delete()
                    return Result.Failed("副屏完整安装包下载或 SHA-256 校验失败。")
                }
            }
            if (!verifyApk(ctx, output, m)) {
                output.delete()
                return Result.Failed("副屏 APK 的包名、版本或固定签名证书校验失败，已阻止安装。")
            }
            Result.Ready(m.version, output, patched, if (patched) m.patchSize else m.apkSize, m.apkSha)
        } catch (e: Exception) {
            AppLog.swallowed("AgentVScreenUpdater", e)
            Result.Failed("检查副屏更新失败：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    fun install(ctx: Context, apk: File, expectedSha256: String): String? {
        val dir = File(ctx.cacheDir, "update").canonicalFile
        if (!apk.isFile || !apk.canonicalPath.startsWith(dir.path + File.separator))
            return "安装文件路径不正确，已阻止安装。"
        if (expectedSha256.length != 64 || !sha256(apk).equals(expectedSha256, true))
            return "安装前 APK SHA-256 复验失败，已阻止安装。"
        val pm = ctx.packageManager
        val info = runCatching { pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES) }.getOrNull()
            ?: return "无法读取副屏 APK。"
        val certs = info.signingInfo?.apkContentsSigners?.map { sha256(it.toByteArray()) }.orEmpty()
        if (info.packageName != PACKAGE || !hasPinnedSigner(certs))
            return "副屏 APK 固定签名校验失败，已阻止安装。"
        val installedNow = installed(ctx)
        if (installedNow != null && info.longVersionCode <= installedNow.code)
            return "检测到已安装版本不低于待安装包，已阻止降级覆盖。"
        if (!pm.canRequestPackageInstalls()) {
            runCatching {
                ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure {
                AppLog.swallowed("AgentVScreenUpdater.openInstallPermissionSettings", it)
            }
            return "请在系统设置允许 Aperio 安装应用，再回来重新检查更新。"
        }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { ctx.startActivity(intent); null }
            .getOrElse { "无法打开系统安装器：" + it.message }
    }

    private fun fetchManifest(url: String): Pair<Manifest?, String?> = try {
        request(url, "application/json").use { r ->
            if (!r.isSuccessful) return null to ("HTTP " + r.code)
            val raw = SharedHttp.limited(r, 256 * 1024) ?: return null to "清单为空"
            val o = JSONObject(raw)
            val d = o.optJSONObject("delta")
            val m = Manifest(o.optString("versionName"), o.optLong("versionCode"),
                o.optString("apkUrl"), o.optLong("apkSize"), o.optString("apkSha256").lowercase(),
                o.optString("signingCertSha256").lowercase(), d?.optString("format").orEmpty(),
                d?.optLong("fromVersionCode") ?: -1, d?.optString("fromSha256")?.lowercase().orEmpty(),
                d?.optString("patchUrl").orEmpty(), d?.optLong("patchSize") ?: 0,
                d?.optString("patchSha256")?.lowercase().orEmpty(),
                d?.optString("resultSha256")?.lowercase().orEmpty())
            val validSha: (String) -> Boolean = { v -> v.length == 64 && v.all { c -> c in "0123456789abcdef" } }
            if (m.version.isBlank() || m.code <= 0 || !allowed(m.apkUrl) ||
                m.apkSize !in 1..(500L * 1024 * 1024) || !validSha(m.apkSha))
                return null to "清单字段无效"
            if (m.certSha != CERT_SHA256)
                return null to "副屏清单签名指纹与 AP 固定证书不一致，已拒绝安装"
            val deltaOk = m.patchFormat in setOf("bsdiff4", "AP2PATCH1") &&
                allowed(m.patchUrl) &&
                m.patchSize in 1..minOf(m.apkSize, 100L * 1024 * 1024) &&
                validSha(m.patchSha) && validSha(m.patchFromSha) &&
                m.patchResultSha == m.apkSha
            (if (deltaOk) m else m.copy(patchUrl = "", patchSize = 0)) to null
        }
    } catch (e: Exception) { AppLog.swallowed("AgentVScreenUpdater", e); null to (e.message ?: "读取失败") }

    private fun allowed(url: String): Boolean = runCatching {
        val u = java.net.URI(url)
        u.scheme == "https" && u.userInfo == null && u.host in hosts
    }.getOrDefault(false)

    private fun request(url: String, accept: String = "application/octet-stream"): okhttp3.Response {
        var current = url
        repeat(6) {
            check(allowed(current)) { "下载地址不在 GitHub 白名单" }
            val client = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
            val response = client.newCall(Request.Builder().url(current)
                .header("Accept", accept).header("Cache-Control", "no-cache").build()).execute()
            val location = response.header("Location")
            if (response.code in 300..399 && !location.isNullOrBlank()) {
                response.close()
                current = java.net.URI(current).resolve(location).toString()
            } else return response
        }
        error("GitHub 重定向次数过多")
    }

    private fun download(url: String, dest: File, size: Long, progress: (Int) -> Unit) {
        request(url).use { response ->
            check(response.isSuccessful) { "HTTP " + response.code }
            val body = response.body ?: error("下载内容为空")
            body.byteStream().use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        done += n
                        check(done <= size) { "下载大小超出清单" }
                        output.write(buffer, 0, n)
                        val pct = (done * 100 / size).toInt()
                        if (pct != last) { last = pct; progress(pct) }
                    }
                }
            }
        }
        check(dest.length() == size) { "下载大小与清单不符" }
    }

    private fun verifyApk(ctx: Context, file: File, m: Manifest): Boolean = runCatching {
        val pm = ctx.packageManager
        val p = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: return@runCatching false
        val certs = p.signingInfo?.apkContentsSigners?.map { sha256(it.toByteArray()) }.orEmpty()
        p.packageName == PACKAGE && p.longVersionCode == m.code && hasPinnedSigner(certs)
    }.getOrDefault(false)

    private fun hasPinnedSigner(signers: List<String>): Boolean =
        signers.isNotEmpty() && signers.all { it.equals(CERT_SHA256, true) }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; md.update(buffer, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Apply a standard BSDIFF40/bsdiff4 patch using bounded BZip2 streams. */
    private fun applyBsdiff(oldApk: File, patchFile: File, output: File, expectedSize: Long): Boolean = runCatching {
        RandomAccessFile(patchFile, "r").use { patch ->
            val header = ByteArray(32)
            patch.readFully(header)
            check(String(header, 0, 8, Charsets.US_ASCII) == "BSDIFF40") { "bsdiff header" }
            val controlLength = bsdiffOffset(header, 8)
            val diffLength = bsdiffOffset(header, 16)
            val newSize = bsdiffOffset(header, 24)
            check(controlLength > 0 && diffLength > 0 && newSize == expectedSize &&
                newSize in 1..(500L * 1024 * 1024))
            val diffStart = 32L + controlLength
            val extraStart = diffStart + diffLength
            check(controlLength <= patch.length() && diffLength <= patch.length() &&
                extraStart in 33..patch.length())
            val oldSize = oldApk.length()
            val ctrl = BZip2CompressorInputStream(FileRangeInputStream(patchFile, 32L, controlLength), true)
            val diff = BZip2CompressorInputStream(FileRangeInputStream(patchFile, diffStart, diffLength), true)
            val extra = BZip2CompressorInputStream(FileRangeInputStream(patchFile, extraStart, patch.length() - extraStart), true)
            ctrl.use { control ->
                diff.use { differences ->
                    extra.use { extras ->
                        RandomAccessFile(oldApk, "r").use { old ->
                            FileOutputStream(output).use { out ->
                                val digest = MessageDigest.getInstance("SHA-256")
                                val ctrlBytes = ByteArray(24)
                                val diffBytes = ByteArray(64 * 1024)
                                val oldBytes = ByteArray(64 * 1024)
                                val extraBytes = ByteArray(64 * 1024)
                                var oldPos = 0L
                                var newPos = 0L
                                var operations = 0
                                while (newPos < newSize) {
                                    check(++operations <= 2_000_000)
                                    readExactly(control, ctrlBytes)
                                    val addLength = bsdiffOffset(ctrlBytes, 0)
                                    val copyLength = bsdiffOffset(ctrlBytes, 8)
                                    val seek = bsdiffOffset(ctrlBytes, 16)
                                    check(addLength >= 0 && copyLength >= 0 &&
                                        addLength + copyLength > 0 &&
                                        addLength <= newSize - newPos &&
                                        copyLength <= newSize - newPos - addLength)
                                    var left = addLength
                                    while (left > 0) {
                                        val n = minOf(diffBytes.size.toLong(), left).toInt()
                                        readExactly(differences, diffBytes, n)
                                        val chunkStart = oldPos + (addLength - left)
                                        var from = 0
                                        var source = chunkStart
                                        if (source < 0) {
                                            from = minOf(n.toLong(), -source).toInt()
                                            source += from
                                        }
                                        if (from < n && source < oldSize) {
                                            val count = minOf((n - from).toLong(), oldSize - source).toInt()
                                            old.seek(source)
                                            old.readFully(oldBytes, 0, count)
                                            for (i in 0 until count)
                                                diffBytes[from + i] = ((diffBytes[from + i].toInt() + oldBytes[i].toInt()) and 255).toByte()
                                        }
                                        out.write(diffBytes, 0, n)
                                        newPos += n
                                        left -= n
                                    }
                                    left = copyLength
                                    while (left > 0) {
                                        val n = minOf(extraBytes.size.toLong(), left).toInt()
                                        readExactly(extras, extraBytes, n)
                                        out.write(extraBytes, 0, n)
                                        newPos += n
                                        left -= n
                                    }
                                    oldPos += addLength + seek
                                    check(oldPos in -oldSize..(oldSize * 2 + newSize))
                                }
                                check(newPos == newSize)
                            }
                        }
                    }
                }
            }
        }
        true
    }.getOrElse { output.delete(); false }

    private class FileRangeInputStream(file: File, start: Long, length: Long) : InputStream() {
        private val source = RandomAccessFile(file, "r")
        private var remaining = length
        init { source.seek(start) }
        override fun read(): Int {
            if (remaining <= 0) return -1
            val value = source.read()
            if (value >= 0) remaining--
            return value
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining <= 0) return -1
            val count = source.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (count > 0) remaining -= count
            return count
        }
        override fun close() = source.close()
    }

    private fun bsdiffOffset(bytes: ByteArray, start: Int): Long {
        var value = bytes[start + 7].toLong() and 0x7f
        for (i in 6 downTo 0) value = value * 256 + (bytes[start + i].toLong() and 255)
        return if (bytes[start + 7].toInt() and 0x80 != 0) -value else value
    }

    private fun readExactly(input: InputStream, bytes: ByteArray) = readExactly(input, bytes, bytes.size)
    private fun readExactly(input: InputStream, bytes: ByteArray, count: Int) {
        var offset = 0
        while (offset < count) {
            val n = input.read(bytes, offset, count - offset)
            check(n > 0) { "bsdiff stream truncated" }
            offset += n
        }
    }

    private fun applyPatch(oldApk: File, patchFile: File, output: File, expectedSize: Long): Boolean = runCatching {
        FileInputStream(patchFile).use { raw ->
            val magic = MAGIC.toByteArray(Charsets.US_ASCII)
            val header = ByteArray(magic.size + 16 + 64)
            check(readFully(raw, header) && header.copyOfRange(0, magic.size).contentEquals(magic))
            var pos = magic.size
            val oldSize = readLong(header, pos); pos += 8
            val newSize = readLong(header, pos); pos += 8
            val oldSha = header.copyOfRange(pos, pos + 32); pos += 32
            val newSha = header.copyOfRange(pos, pos + 32)
            check(oldSize == oldApk.length() && newSize == expectedSize &&
                oldSize in 1..(500L * 1024 * 1024) && newSize in 1..(500L * 1024 * 1024))
            val oldDigest = MessageDigest.getInstance("SHA-256")
            FileInputStream(oldApk).use { input ->
                val b = ByteArray(64 * 1024)
                while (true) { val n = input.read(b); if (n < 0) break; oldDigest.update(b, 0, n) }
            }
            check(MessageDigest.isEqual(oldDigest.digest(), oldSha))
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            RandomAccessFile(oldApk, "r").use { old ->
                InflaterInputStream(BufferedInputStream(raw)).use { ops ->
                    FileOutputStream(output).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var count = 0
                        while (true) {
                            check(++count <= 2_000_000)
                            when (val op = ops.read()) {
                                0 -> {
                                    val offset = readVarint(ops)
                                    var length = readVarint(ops)
                                    check(offset >= 0 && length >= 0 && length <= oldSize - offset && length <= newSize - written)
                                    old.seek(offset)
                                    while (length > 0) {
                                        val n = old.read(buffer, 0, minOf(buffer.size.toLong(), length).toInt())
                                        check(n > 0); out.write(buffer, 0, n); digest.update(buffer, 0, n)
                                        written += n; length -= n
                                    }
                                }
                                1 -> {
                                    var length = readVarint(ops)
                                    check(length >= 0 && length <= newSize - written)
                                    while (length > 0) {
                                        val n = ops.read(buffer, 0, minOf(buffer.size.toLong(), length).toInt())
                                        check(n > 0); out.write(buffer, 0, n); digest.update(buffer, 0, n)
                                        written += n; length -= n
                                    }
                                }
                                2 -> break
                                else -> error("未知差分操作")
                            }
                            check(written <= newSize)
                        }
                    }
                }
            }
            check(written == newSize && MessageDigest.isEqual(digest.digest(), newSha))
            true
        }
    }.getOrElse { output.delete(); false }

    private fun readFully(input: InputStream, bytes: ByteArray): Boolean {
        var pos = 0
        while (pos < bytes.size) { val n = input.read(bytes, pos, bytes.size - pos); if (n < 0) return false; pos += n }
        return true
    }
    private fun readLong(bytes: ByteArray, pos: Int): Long {
        var value = 0L
        for (i in 0..7) value = (value shl 8) or (bytes[pos + i].toLong() and 255)
        return value
    }
    private fun readVarint(input: InputStream): Long {
        var value = 0L
        var shift = 0
        while (true) {
            val b = input.read()
            check(b >= 0 && shift <= 63)
            value = value or ((b and 127).toLong() shl shift)
            if (b and 128 == 0) return value
            shift += 7
        }
    }
}
