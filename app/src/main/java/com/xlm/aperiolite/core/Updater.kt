package com.xlm.aperiolite.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.xlm.aperiolite.data.HostGuard
import okhttp3.OkHttpClient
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

/**
 * 增量更新：点「检查更新」先双源读 update.json 清单比对——
 * 一份是 GitHub Release 资产，一份是仓库 main 根目录的 raw
 * 副本，两份的 versionCode 与 SHA-256（整包+差分）一致才
 * 下载；不一致或缺一源无法比对就拒绝并明说哪边对不上，
 * 不下任何包（单源被改/双发没同步时宁可不更，不误下）。
 * 双发流程见 tools/make_update.py。不接第三方镜像源。
 * 手机上正好是差分包的上一版、且正在用的旧包校验码对得上，就只下
 * 几百 KB 差分包，拿旧包在本地合成新包，校验码对上才弹覆盖安装；
 * 任何一步对不上（跳了版本、旧包不是那个包、下载坏了）自动改下整包，
 * 整包同样校验后才装。合成结果与发布的新包逐字节一致，签名不变，
 * 覆盖安装不动数据和配置。
 *
 * 差分格式 AP2PATCH1 与 tools/make_update.py 对应，改格式两边一起改。
 * 发版流程见 docs/incremental-update.md。所有方法在后台线程调用，
 * 进度回调自己切回界面线程。
 */
object Updater {
    private const val MANIFEST_URL =
        "https://github.com/lxm5440-ai/AperioLite/releases/latest/download/update.json"
    // 第二源：仓库 main 根目录 update.json 的 raw 副本，
    // 发版时与 Release 资产同内容双发（make_update.py 产出）
    private const val MANIFEST_RAW_URL =
        "https://raw.githubusercontent.com/lxm5440-ai/AperioLite/main/update.json"
    private const val FALLBACK_GRADLE_URL =
        "https://raw.githubusercontent.com/lxm5440-ai/AperioLite/main/app/build.gradle.kts"
    private val MAGIC = "AP2PATCH1".toByteArray(Charsets.US_ASCII)

    private val http: OkHttpClient by lazy {
        SharedHttp.client(SharedHttp.Timeouts.UPDATE)
    }

    // 更新只从 GitHub 自家域名下：清单被改/地址被塞成别的
    // 主机时不下（签名校验是最后防线，主机白名单是第一道）。
    // 重定向手动跟，每一跳都过白名单+私网检查。
    private val UPDATE_HOSTS = setOf(
        "github.com", "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com")

    fun isAllowedUpdateUrl(url: String): Boolean {
        val uri = runCatching { java.net.URI(url.trim()) }
            .getOrNull() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.userInfo == null &&
            HostGuard.hostOf(url) in UPDATE_HOSTS
    }

    private fun checkUpdateHost(url: String) {
        // 只查白名单+https，不查解析是否私网：主机已精确限定
        // GitHub 自家域名，TLS 证书按域名校验，解析被劫到
        // 局域网也过不了证书；反过来开 Clash fake-ip 时
        // github.com 解析成 198.18.x 假地址，查私网会把
        // 正常更新全拦死（真机报「连不上 GitHub」就是这个）。
        check(isAllowedUpdateUrl(url)) { "更新地址不在 GitHub 白名单" }
    }

    /** 手动跟重定向的 GET，每跳验主机；返回最终响应（调用方关闭）。 */
    private fun getFollowing(url: String, rangeFrom: Long = 0,
                             cacheControl: String? = null)
        : okhttp3.Response {
        val noRedirect = http.newBuilder()
            .followRedirects(false).followSslRedirects(false).build()
        var current = url
        repeat(6) {
            checkUpdateHost(current)
            val builder = Request.Builder().url(current)
            if (rangeFrom > 0)
                builder.header("Range", "bytes=$rangeFrom-")
            if (cacheControl != null)
                builder.header("Cache-Control", cacheControl)
            val resp = noRedirect.newCall(builder.build()).execute()
            val location = resp.header("Location")
            if (resp.code in 300..399 && !location.isNullOrBlank()) {
                resp.close()
                current = runCatching {
                    java.net.URI(current).resolve(location).toString()
                }.getOrElse { error("更新重定向地址不对") }
            } else return resp
        }
        error("更新重定向次数太多")
    }

    sealed class Result {
        /** 已是最新版。 */
        data class Latest(val versionName: String) : Result()
        /** 有新版且包已下好校验过，调 install() 弹覆盖安装。 */
        data class Ready(val versionName: String, val apk: File,
                         val viaPatch: Boolean, val downloadedBytes: Long) : Result()
        /** 清单还没发布，只能知道有新版（旧检查方式兜底），界面打开构建页。 */
        data class NewerNoManifest(val versionName: String) : Result()
        data class Failed(val message: String) : Result()
    }

    private data class Manifest(
        val versionName: String, val versionCode: Long,
        val apkUrl: String, val apkSize: Long, val apkSha256: String,
        val patchFromCode: Long, val patchFromSha256: String,
        val patchUrl: String, val patchSize: Long, val patchSha256: String
    )

    /**
     * 双源比对（纯判定）：versionCode、整包 SHA-256、差分
     * SHA-256 三项全一致返回 null；任一不一致返回人话原因，
     * 带两边的值（校验码只露前 8 位够核对），调用方拒绝下载。
     */
    internal fun manifestMismatch(
        aCode: Long, aApkSha: String, aPatchSha: String,
        bCode: Long, bApkSha: String, bPatchSha: String
    ): String? = when {
        aCode != bCode ->
            "版本号对不上（Release 源 $aCode，仓库源 $bCode）"
        !aApkSha.equals(bApkSha, ignoreCase = true) ->
            "整包校验码对不上（Release 源 ${aApkSha.take(8)}…，" +
                "仓库源 ${bApkSha.take(8)}…）"
        !aPatchSha.equals(bPatchSha, ignoreCase = true) ->
            "差分包校验码对不上（Release 源 " +
                "${aPatchSha.take(8).ifBlank { "无" }}…，仓库源 " +
                "${bPatchSha.take(8).ifBlank { "无" }}…）"
        else -> null
    }

    /**
     * 检查并下载更新（后台线程调用）。onProgress 给界面显示的中文进度。
     * 差分失败自动整包，不把失败抛给用户；整包也失败才返回 Failed。
     */
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    fun checkAndDownload(ctx: Context, onProgress: (String) -> Unit): Result {
        // 连点不并发下载同一文件互相踩坏
        if (!busy.compareAndSet(false, true))
            return Result.Failed("正在检查更新，等这次完再点")
        return try {
            checkAndDownloadInternal(ctx, onProgress)
        } catch (e: Exception) {
            // 任何没料到的异常都明说失败，不让调用线程静默死掉、
            // 界面停在「正在检查」像点了没反应
            Result.Failed("检查更新失败：" +
                (e.message ?: e.javaClass.simpleName))
        } finally {
            busy.set(false)
        }
    }

    private fun checkAndDownloadInternal(
        ctx: Context, onProgress: (String) -> Unit): Result {
        val pm = ctx.packageManager
        val current = runCatching { pm.getPackageInfo(ctx.packageName, 0) }
            .getOrNull() ?: return Result.Failed("读不到当前版本")
        val currentCode = current.longVersionCode
        val currentName = current.versionName ?: ""

        // 双源比对：Release 资产 + 仓库 raw 副本，两份都拿到
        // 且 versionCode/SHA-256 一致才往下走下载
        onProgress("正在双源比对更新清单…")
        val (releaseManifest, releaseErr) = fetchManifest(MANIFEST_URL)
        val (repoManifest, repoErr) = fetchManifest(MANIFEST_RAW_URL)
        if (releaseManifest == null && repoManifest == null) {
            // 双源都没拿到：退回旧检查方式至少知道有没有新版
            // （只报新版、打开构建页，不下载任何包），失败
            // 原因明说（没发布/连不上/清单坏了），不混成一句
            val latest = fetchFallbackVersion()
                ?: return Result.Failed(
                    "检查更新失败：" + (releaseErr ?: "连不上 GitHub"))
            return if (compareVersion(latest, currentName) > 0)
                Result.NewerNoManifest(latest)
            else Result.Latest(currentName)
        }
        if (releaseManifest == null || repoManifest == null) {
            // 缺一源没法比对：拒绝下载并明说缺哪边，不单源放行
            val missing = if (releaseManifest == null)
                "Release 源没拿到（" + (releaseErr ?: "未知") + "）"
            else "仓库源没拿到（" + (repoErr ?: "未知") +
                "，发版要把 update.json 同步提交到仓库根目录）"
            return Result.Failed(
                "双源比对没通过：$missing，无法确认清单可信，" +
                    "已拒绝下载；双发同步后再检查更新")
        }
        val mismatch = manifestMismatch(
            releaseManifest.versionCode, releaseManifest.apkSha256,
            releaseManifest.patchSha256,
            repoManifest.versionCode, repoManifest.apkSha256,
            repoManifest.patchSha256)
        if (mismatch != null) {
            return Result.Failed(
                "双源清单不一致：$mismatch，已拒绝下载；" +
                    "等发版双发同步后再检查更新")
        }
        val manifest = releaseManifest
        if (manifest.versionCode <= currentCode) return Result.Latest(currentName)
        onProgress("双源一致，有新版 v${manifest.versionName}，正在下载…")

        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        val outApk = File(dir, "aperio-${manifest.versionCode}.apk")

        // 先试差分：版本对得上 + 正在用的旧包校验码对得上才走
        if (manifest.patchUrl.isNotEmpty() &&
            manifest.patchFromCode == currentCode) {
            val installed = File(ctx.applicationInfo.sourceDir)
            // 差分文件名带起止 versionCode：断点续传只续同一份
            // 差分，跨版本残留的半截包不会被拼进新差分
            val patchFile = File(dir,
                "update-${manifest.patchFromCode}" +
                    "-to-${manifest.versionCode}.patch")
            // 旧版固定名/别的版本残留直接清掉，不再续传
            File(dir, "update.patch").delete()
            dir.listFiles { f ->
                f.name.startsWith("update-") &&
                    f.name.endsWith(".patch") &&
                    f.name != patchFile.name
            }?.forEach { it.delete() }
            val viaPatch = runCatching {
                onProgress("正在校验当前版本…")
                if (sha256Hex(installed) != manifest.patchFromSha256) false
                else {
                    onProgress("正在下载增量包（${sizeText(manifest.patchSize)}）…")
                    download(manifest.patchUrl, patchFile, manifest.patchSize) { pct ->
                        onProgress("正在下载增量包… $pct%")
                    }
                    if (sha256Hex(patchFile) != manifest.patchSha256) false
                    else {
                        onProgress("正在合成新版…")
                        applyPatch(installed, patchFile, outApk,
                            manifest.apkSize) &&
                            sha256Hex(outApk) == manifest.apkSha256
                    }
                }
            }.getOrDefault(false)
            // 半截增量包留着续传，下完/校验坏的才删
            if (patchFile.length() >= manifest.patchSize) patchFile.delete()
            if (viaPatch && verifyApk(ctx, outApk, manifest)) {
                rememberExpected(ctx, manifest)
                return Result.Ready(manifest.versionName, outApk,
                    viaPatch = true, downloadedBytes = manifest.patchSize)
            }
            outApk.delete()
            onProgress("增量对不上，改下整包…")
        }

        // 整包兜底
        val ok = runCatching {
            onProgress("正在下载整包（${sizeText(manifest.apkSize)}）…")
            download(manifest.apkUrl, outApk, manifest.apkSize) { pct ->
                onProgress("正在下载整包… $pct%")
            }
            sha256Hex(outApk) == manifest.apkSha256
        }.getOrDefault(false)
        if (!ok || !verifyApk(ctx, outApk, manifest)) {
            // 没下完的整包留着续传；下完但校验不对的删掉防拼坏
            if (outApk.length() >= manifest.apkSize) outApk.delete()
            return Result.Failed("更新包下载失败或校验不对，稍后再试")
        }
        rememberExpected(ctx, manifest)
        return Result.Ready(manifest.versionName, outApk,
            viaPatch = false, downloadedBytes = manifest.apkSize)
    }

    /**
     * 弹系统覆盖安装。没开「安装未知应用」先跳系统设置让用户开，
     * 返回 false 并说明；开了返回 true（安装器已弹出，用户点安装即可）。
     */
    private fun rememberExpected(ctx: Context, m: Manifest) {
        runCatching {
            ctx.applicationContext
                .getSharedPreferences("lite", Context.MODE_PRIVATE)
                .edit()
                .putString("updater_expected_sha", m.apkSha256)
                .putLong("updater_expected_code", m.versionCode)
                .apply()
        }.onFailure { AppLog.swallowed("Updater", it) }
    }

    fun install(ctx: Context, apk: File): String? {
        // 安装前复验：文件可能在下载后被换/写坏。只装自己
        // cache/update 里的包，包名/签名与已装一致、版本更新，
        // 有清单校验码记录时逐字节对上才弹安装器。
        val reverify = runCatching {
            val updateDir = File(ctx.cacheDir, "update").canonicalFile
            if (!apk.canonicalFile.path.startsWith(
                    updateDir.path + File.separator) ||
                !apk.isFile || apk.length() == 0L) {
                return@runCatching "更新包不在预期位置，未安装；重新检查更新"
            }
            val prefs = ctx.applicationContext
                .getSharedPreferences("lite", Context.MODE_PRIVATE)
            val wantSha = prefs.getString(
                "updater_expected_sha", "").orEmpty()
            if (wantSha.isNotEmpty() && sha256Hex(apk) != wantSha) {
                return@runCatching "更新包校验对不上（可能已损坏），" +
                    "未安装；重新检查更新"
            }
            val pm = ctx.packageManager
            val flags = android.content.pm.PackageManager
                .GET_SIGNING_CERTIFICATES
            val info = pm.getPackageArchiveInfo(apk.path, flags)
                ?: return@runCatching "更新包读不了，未安装；重新检查更新"
            val installed = pm.getPackageInfo(ctx.packageName, flags)
            val a = info.signingInfo?.apkContentsSigners
                ?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
            val b = installed.signingInfo?.apkContentsSigners
                ?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
            when {
                info.packageName != ctx.packageName ->
                    "更新包不是 Aperio，未安装"
                info.longVersionCode <= installed.longVersionCode ->
                    "更新包版本不比当前新，未安装"
                a.isEmpty() || a != b ->
                    "更新包签名与当前不一致，未安装"
                else -> null
            }
        }.getOrElse { "更新包复验失败，未安装；重新检查更新" }
        if (reverify != null) return reverify
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            runCatching {
                ctx.startActivity(Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + ctx.packageName)
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { AppLog.swallowed("Updater", it) }
            return "先在系统设置里允许 Aperio 安装应用，再点检查更新"
        }
        val uri = FileProvider.getUriForFile(
            ctx, ctx.packageName + ".fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { ctx.startActivity(intent); null }
            .getOrElse { "打不开系统安装器" }
    }

    // ---------- 清单与下载 ----------

    /** 返回清单和失败原因（二选一）：404=还没发布，别的明说哪种。 */
    private fun fetchManifest(url: String): Pair<Manifest?, String?> {
        return try {
            getFollowing(url, cacheControl = "no-cache")
                .use { r ->
                if (!r.isSuccessful) {
                    return null to if (r.code == 404)
                        if (url == MANIFEST_RAW_URL)
                            "仓库根目录还没有 update.json 副本"
                        else "更新清单还没发布（发版时要把 update.json 传到 Release）"
                    else "读更新清单失败（HTTP " + r.code + "）"
                }
                val body = SharedHttp.limited(r, 256 * 1024)
                    ?: return null to "更新清单是空的"
                val o = try { JSONObject(body) } catch (apErr: Exception) { AppLog.swallowed("Updater", apErr);
                    return null to "更新清单格式不对"
                }
                val patch = o.optJSONObject("patch")
                val m = Manifest(
                    versionName = o.optString("versionName"),
                    versionCode = o.optLong("versionCode"),
                    apkUrl = o.optString("apkUrl"),
                    apkSize = o.optLong("apkSize"),
                    apkSha256 = o.optString("apkSha256").lowercase(),
                    patchFromCode = patch?.optLong("fromVersionCode") ?: -1,
                    patchFromSha256 = patch?.optString("fromSha256")
                        ?.lowercase() ?: "",
                    patchUrl = patch?.optString("url") ?: "",
                    patchSize = patch?.optLong("size") ?: 0,
                    patchSha256 = patch?.optString("sha256")
                        ?.lowercase() ?: ""
                )
                val shaOk = { v: String ->
                    v.length == 64 && v.all {
                        it in '0'..'9' || it in 'a'..'f' }
                }
                // 差分包不该比整包还大、也不该超 100MB：
                // 超了就当清单没差分，直接走整包，不整单失败
                val patchUsable = m.patchUrl.isNotEmpty() &&
                    isAllowedUpdateUrl(m.patchUrl) &&
                    m.patchSize in 1..minOf(m.apkSize,
                        100L * 1024 * 1024) &&
                    shaOk(m.patchSha256) && shaOk(m.patchFromSha256)
                val checked = if (patchUsable) m
                    else m.copy(patchUrl = "", patchSize = 0)
                val ok = checked.versionCode > 0 &&
                    isAllowedUpdateUrl(checked.apkUrl) &&
                    checked.apkSize in 1..(500L * 1024 * 1024) &&
                    shaOk(checked.apkSha256)
                if (ok) checked to null else null to "更新清单字段不对"
            }
        } catch (e: Exception) {
            // 明说哪种连不上，不再全混成一句「连不上 GitHub」，
            // 不然真机没法判断是代理/DNS/证书/超时哪一环
            null to when (e) {
                is java.net.UnknownHostException ->
                    "连不上 GitHub（域名解析失败，检查网络/代理）"
                is java.net.SocketTimeoutException ->
                    "连不上 GitHub（超时，代理节点可能不通）"
                is javax.net.ssl.SSLException ->
                    "连不上 GitHub（证书校验失败）"
                is java.net.ConnectException ->
                    "连不上 GitHub（连接被拒，检查代理是否开着）"
                is IllegalStateException ->
                    e.message ?: "连不上 GitHub"
                else -> "连不上 GitHub（" +
                    (e.message ?: e.javaClass.simpleName) + "）"
            }
        }
    }

    private fun fetchFallbackVersion(): String? = runCatching {
        getFollowing(FALLBACK_GRADLE_URL).use { r ->
            if (!r.isSuccessful) null
            else SharedHttp.limited(r, 256 * 1024)?.let {
                Regex("""versionName="(\d+\.\d+\.\d+)"""")
                    .find(it)?.groupValues?.get(1)
            }
        }
    }.getOrNull()

    private fun download(url: String, dest: File, expectedSize: Long,
                         onPct: (Int) -> Unit) {
        // 断点续传：已有半截且小于预期就带 Range，206 才 append，
        // 200 截断重下；最终大小+SHA-256 校验兜底，拼坏不安装
        val existing = if (expectedSize > 0 && dest.exists() &&
            dest.length() in 1 until expectedSize) dest.length() else 0L
        getFollowing(url, rangeFrom = existing).use { r ->
            check(r.isSuccessful) { "HTTP ${r.code}" }
            val body = r.body ?: error("空响应")
            val resume = existing > 0 && r.code == 206
            val total = if (expectedSize > 0) expectedSize
                else body.contentLength()
            body.byteStream().use { input ->
                FileOutputStream(dest, resume).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = if (resume) existing else 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        done += n
                        // 服务器发超预期大小立刻停，不把磁盘写满
                        check(expectedSize <= 0 ||
                            done <= expectedSize) { "下载大小超预期" }
                        out.write(buf, 0, n)
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                                .coerceIn(0, 100)
                            if (pct != lastPct) { lastPct = pct; onPct(pct) }
                        }
                    }
                }
            }
        }
        check(expectedSize <= 0 || dest.length() == expectedSize) {
            "下载大小对不上"
        }
    }

    /** 装之前再确认：包名是自己、版本号正是清单那个、签名证书和已装的一致。 */
    private fun verifyApk(ctx: Context, apk: File, m: Manifest): Boolean =
        runCatching {
            val pm = ctx.packageManager
            val flags = android.content.pm.PackageManager
                .GET_SIGNING_CERTIFICATES
            val info = pm.getPackageArchiveInfo(apk.path, flags)
                ?: return@runCatching false
            if (info.packageName != ctx.packageName ||
                info.longVersionCode != m.versionCode)
                return@runCatching false
            val installed = pm.getPackageInfo(ctx.packageName, flags)
            val a = info.signingInfo?.apkContentsSigners
                ?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
            val b = installed.signingInfo?.apkContentsSigners
                ?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
            a.isNotEmpty() && a == b
        }.getOrDefault(false)

    // ---------- 差分合成（格式见 tools/make_update.py） ----------

    /**
     * 旧包 + 差分包 → 新包。头里旧/新大小和校验码先对上才动手，
     * 合成中边写边算校验码，最后大小或校验码不对就删掉返回 false。
     */
    private fun applyPatch(oldApk: File, patchFile: File, outApk: File,
                           expectedNewSize: Long): Boolean {
        return runCatching {
            FileInputStream(patchFile).use { raw ->
                val header = ByteArray(MAGIC.size + 16 + 64)
                check(readFully(raw, header)) { "差分包太小" }
                check(header.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
                    "差分包格式不对"
                }
                var p = MAGIC.size
                val oldSize = readLongBE(header, p); p += 8
                val newSize = readLongBE(header, p); p += 8
                val oldSha = header.copyOfRange(p, p + 32); p += 32
                val newSha = header.copyOfRange(p, p + 32)
                check(oldSize in 1..(500L * 1024 * 1024) &&
                    newSize == expectedNewSize &&
                    newSize in 1..(500L * 1024 * 1024)) {
                    "差分大小对不上清单"
                }
                check(oldApk.length() == oldSize) { "旧包大小对不上" }
                check(sha256(oldApk).contentEquals(oldSha)) { "旧包校验不对" }

                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                RandomAccessFile(oldApk, "r").use { old ->
                    InflaterInputStream(BufferedInputStream(raw)).use { ops ->
                        FileOutputStream(outApk).use { out ->
                            val buf = ByteArray(64 * 1024)
                            var opCount = 0L
                            while (true) {
                                // 操作数上限：坏包用几百万条小
                                // COPY 能把合成拖到天荒地老
                                check(++opCount <= 2_000_000L) {
                                    "差分操作太多"
                                }
                                when (val op = ops.read()) {
                                    0 -> { // COPY 旧包偏移 + 长度
                                        var off = readVarint(ops)
                                        var len = readVarint(ops)
                                        check(off >= 0 && len >= 0 &&
                                            len <= oldSize - off &&
                                            len <= newSize - written) {
                                            "差分越界" }
                                        old.seek(off)
                                        while (len > 0) {
                                            val n = old.read(buf, 0,
                                                minOf(buf.size.toLong(), len)
                                                    .toInt())
                                            check(n > 0) { "旧包读不到" }
                                            out.write(buf, 0, n)
                                            digest.update(buf, 0, n)
                                            written += n; len -= n; off += n
                                        }
                                    }
                                    1 -> { // INSERT 长度 + 原始字节
                                        var len = readVarint(ops)
                                        // 单段就封顶：以前整段写完才查
                                        // 总长，坏包一段能写满磁盘
                                        check(len >= 0 &&
                                            newSize in 1..(500L * 1024 * 1024) &&
                                            len <= newSize - written) {
                                            "差分越界" }
                                        while (len > 0) {
                                            val n = ops.read(buf, 0,
                                                minOf(buf.size.toLong(), len)
                                                    .toInt())
                                            check(n > 0) { "差分包截断" }
                                            out.write(buf, 0, n)
                                            digest.update(buf, 0, n)
                                            written += n; len -= n
                                        }
                                    }
                                    2 -> break // END
                                    else -> error("未知差分操作 $op")
                                }
                                check(written <= newSize) { "合成超长" }
                            }
                        }
                    }
                }
                check(written == newSize) { "合成大小对不上" }
                check(digest.digest().contentEquals(newSha)) { "合成校验不对" }
                true
            }
        }.getOrElse {
            outApk.delete()
            false
        }
    }

    private fun readVarint(input: InputStream): Long {
        var n = 0L
        var shift = 0
        while (true) {
            val b = input.read()
            check(b >= 0) { "差分包截断" }
            n = n or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return n
            shift += 7
            check(shift < 63) { "差分数字太长" }
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var done = 0
        while (done < buf.size) {
            val n = input.read(buf, done, buf.size - done)
            if (n < 0) return false
            done += n
        }
        return true
    }

    private fun readLongBE(b: ByteArray, off: Int): Long {
        var n = 0L
        for (i in 0 until 8) n = (n shl 8) or (b[off + i].toLong() and 0xFF)
        return n
    }

    // ---------- 小工具 ----------

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest()
    }

    private fun sha256Hex(file: File): String =
        sha256(file).joinToString("") { "%02x".format(it) }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun compareVersion(a: String, b: String): Int {
        val pa = a.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = pa.getOrElse(i) { 0 } - pb.getOrElse(i) { 0 }
            if (d != 0) return d
        }
        return 0
    }

    private fun sizeText(bytes: Long): String = when {
        bytes <= 0 -> "大小未知"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> "%.1f MB".format(bytes / 1048576.0)
    }
}
