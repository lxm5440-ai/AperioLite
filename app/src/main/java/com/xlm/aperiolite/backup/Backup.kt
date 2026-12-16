package com.xlm.aperiolite.backup

import com.xlm.aperiolite.core.SharedHttp

import android.util.Base64
import com.xlm.aperiolite.core.MuseRelay
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.tools.ToolResult
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLException

/**
 * 备份三选一，备份页分别选备份到哪、从哪恢复：
 * - Muse 中转（默认）：扫码配对一次，加密备份包作为中转文件+队列任务
 *   交给 Muse 保存/回传，不用填 GitHub 令牌，见 MuseRelay；
 * - GitHub（兜底）：已填令牌保留可用，私有仓库一键备份/恢复；
 * - 本地文件：加密包存到用户选的文件，恢复时选回来。
 * 备份包一律先用用户备份密码加密（PBKDF2 + AES-GCM），外面只存密文，
 * 新备份覆盖旧备份，中途断网旧备份还在。
 * 失败一律中文明说，不假装备份成功。所有方法在后台线程调用。
 */
interface CloudBackup {
    fun backupNow(payloadJson: String, password: String): ToolResult
    fun restore(password: String): Pair<ToolResult, String?>
}

class GithubBackup(
    private val userName: () -> String,
    private val token: () -> String,
    private val relayRepo: () -> String
) : CloudBackup {
    companion object {
        const val API = "https://api.github.com"
        const val FILE = "ap2-backup.json"
        const val DEFAULT_REPO = "ap2-backup"
        const val MIN_PASSWORD = 10
        // 备份包上限：备份时就拦，免得备份成功了恢复时才发现包太大读不了
        const val MAX_ENVELOPE_BYTES = 20L * 1024 * 1024

        /** 自动备份是否到期：days<=0 关闭；从未备份视为到期。打开应用时检查。 */
        fun isDue(lastAtMillis: Long, days: Int, now: Long = System.currentTimeMillis()): Boolean {
            if (days <= 0) return false
            if (lastAtMillis <= 0) return true
            // 上次时间在未来（改过系统时间/刚恢复）：视为到期，备份一次把时间校回来，
            // 不然自动备份会被一个未来时间一直压住不执行
            if (lastAtMillis > now) return true
            return now - lastAtMillis >= days * 24L * 60 * 60 * 1000
        }
    }

    private val http = SharedHttp.base.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .build()

    private fun request(url: String, tok: String): Request.Builder =
        Request.Builder().url(url)
            .header("Authorization", "Bearer " + tok)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")

    /** 令牌没填时返回中文失败结果，不发网络请求。 */
    private fun tokenOrError(): Pair<String?, ToolResult?> {
        val t = token().trim()
        return if (t.isEmpty()) null to ToolResult(
            false, "GitHub 还没填令牌：可选 Muse 中转或本地文件；" +
                "要用 GitHub 再去设置→账号填一次"
        ) else t to null
    }

    /** HTTP 错误翻中文：分清令牌不对、权限不够、太频繁、服务器忙。 */
    private fun httpFail(code: Int, what: String, suffix: String): ToolResult {
        val reason = when (code) {
            401 -> "GitHub 登录失败：令牌不对或已过期，去设置→账号→GitHub 重新生成令牌"
            403 -> "GitHub 拒绝访问：令牌权限不够（要能读写私有仓库、创建仓库，" +
                "生成令牌时勾 repo 权限）或请求太频繁"
            404 -> "GitHub 里找不到备份位置"
            409, 422 -> "GitHub 仓库状态对不上，稍后再试"
            413 -> "备份包太大了，GitHub 不收"
            429 -> "请求太频繁，稍后再试"
            in 500..599 -> "GitHub 服务器忙，稍后再试"
            else -> "GitHub 返回 " + code + "，稍后再试"
        }
        return ToolResult(false, what + "失败：" + reason + suffix)
    }

    /** 网络异常翻中文，不把英文异常原文倒给用户。 */
    private fun netFail(e: Exception, what: String, suffix: String): ToolResult {
        val reason = when (e) {
            is SocketTimeoutException -> "连接超时，网络太慢或不稳定"
            is UnknownHostException -> "找不到 GitHub 服务器，检查网络"
            is SSLException -> "安全连接失败，检查系统时间和网络"
            is IOException -> "网络连不上 GitHub"
            else -> "处理出错"
        }
        return ToolResult(false, what + "失败：" + reason + suffix + "，稍后再试")
    }

    /**
     * 用令牌查登录名（顺带验证令牌）：成功返回登录名，
     * 失败返回 null 并把中文原因放进 error[0]。后台线程调用。
     */
    private fun loginOf(tok: String, error: Array<ToolResult?>): String? {
        http.newCall(request(API + "/user", tok).get().build()).execute().use { r ->
            if (!r.isSuccessful) {
                error[0] = httpFail(r.code, "GitHub 验证", "")
                return null
            }
            val login = try {
                JSONObject(SharedHttp.limitedTruncate(r, 256 * 1024).ifEmpty { "{}" }).optString("login").trim()
            } catch (_: Exception) { "" }
            if (login.isEmpty()) {
                error[0] = ToolResult(false, "GitHub 验证失败：读不到登录名，稍后再试")
                return null
            }
            return login
        }
    }

    /**
     * 候选备份仓库（全名 用户/仓库，按优先顺序去重）：
     * 中转仓库已填排第一，ap2-backup 兜底。仓库名只认字母数字和 . _ -，
     * 填错格式的中转仓库直接跳过，不拼进网址。
     */
    private fun candidates(login: String): List<String> {
        val out = mutableListOf<String>()
        val raw = relayRepo().trim().trim('/')
        val relay = when {
            raw.isEmpty() -> ""
            raw.contains("/") -> raw
            else -> login + "/" + raw
        }
        val nameOk = relay.isNotEmpty() &&
            relay.substringBefore("/").matches(Regex("[A-Za-z0-9-]+")) &&
            relay.substringAfter("/").matches(Regex("[A-Za-z0-9._-]+")) &&
            relay.substringAfter("/") !in listOf(".", "..")
        if (nameOk) out += relay
        val fallback = login + "/" + DEFAULT_REPO
        if (fallback !in out) out += fallback
        return out
    }

    /**
     * 确认某个仓库能当备份仓库用：已存在且私有返回 true；
     * 不存在且是自己名下就自动创建私有仓库（带初始提交，Contents 接口好写）；
     * 已存在但公开、或不在自己名下且不存在，返回 false 换下一个候选。
     * 网络/权限等真失败把中文原因放进 error[0] 并返回 false，不再换候选硬试。
     */
    private fun ensurePrivateRepo(
        tok: String, login: String, fullName: String,
        error: Array<ToolResult?>, what: String, suffix: String
    ): Boolean {
        val owner = fullName.substringBefore("/")
        val name = fullName.substringAfter("/")
        http.newCall(request(API + "/repos/" + fullName, tok).get().build())
            .execute().use { r ->
                when {
                    r.isSuccessful -> {
                        val isPrivate = try {
                            JSONObject(SharedHttp.limitedTruncate(r, 256 * 1024).ifEmpty { "{}" })
                                .optBoolean("private", false)
                        } catch (_: Exception) { false }
                        // 公开仓库不放备份（哪怕是密文），换 ap2-backup 私有仓
                        return isPrivate
                    }
                    r.code == 404 -> Unit // 下面尝试自动创建
                    else -> {
                        error[0] = httpFail(r.code, what, suffix)
                        return false
                    }
                }
            }
        // 只能在自己名下建仓库；中转仓库写的是别人名下又不存在，换兜底仓
        if (!owner.equals(login, ignoreCase = true)) return false
        val payloadObj = JSONObject()
            .put("name", name)
            .put("private", true)
            .put("auto_init", true)
            .put("description", "Aperio private backup and relay")
        val payload = payloadObj.toString()
        http.newCall(
            request(API + "/user/repos", tok)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
        ).execute().use { r ->
            when {
                r.isSuccessful -> return true
                // 422 多半是刚被建出来（并发/重名竞态）：再查一次，私有就能用
                r.code == 422 -> {
                    http.newCall(request(API + "/repos/" + fullName, tok)
                        .get().build()).execute().use { again ->
                        if (again.isSuccessful) {
                            val isPrivate = try {
                                JSONObject(SharedHttp.limitedTruncate(again, 256 * 1024).ifEmpty { "{}" })
                                    .optBoolean("private", false)
                            } catch (_: Exception) { false }
                            return isPrivate
                        }
                    }
                    error[0] = httpFail(r.code, "创建备份仓库", suffix)
                    return false
                }
                else -> {
                    error[0] = httpFail(r.code, "创建备份仓库", suffix)
                    return false
                }
            }
        }
    }

    /** 选好备份仓库：候选逐个确认，第一个能用的私有仓库胜出。 */
    private fun pickRepo(
        tok: String, login: String, error: Array<ToolResult?>,
        what: String = "备份", suffix: String = "，未备份，旧备份还在"
    ): String? {
        for (candidate in candidates(login)) {
            if (ensurePrivateRepo(tok, login, candidate, error, what, suffix))
                return candidate
            if (error[0] != null) return null
        }
        error[0] = ToolResult(
            false, what + "失败：没有能用的 GitHub 私有仓库" + suffix
        )
        return null
    }

    /** 查云端备份文件：返回 (sha, 大小)；文件不存在 sha 为空、大小 -1；查不了返回 null。 */
    private fun fileMeta(tok: String, fullName: String): Pair<String, Long>? {
        http.newCall(
            request(API + "/repos/" + fullName + "/contents/" + FILE, tok)
                .get().build()
        ).execute().use { r ->
            return when {
                r.code == 404 -> "" to -1L
                r.isSuccessful -> {
                    val o = try {
                        JSONObject(SharedHttp.limitedTruncate(r, 256 * 1024).ifEmpty { "{}" })
                    } catch (_: Exception) { return null }
                    o.optString("sha") to o.optLong("size", -1L)
                }
                else -> null
            }
        }
    }

    override fun backupNow(payloadJson: String, password: String): ToolResult {
        val pw = password.trim()
        if (pw.length < MIN_PASSWORD)
            return ToolResult(false, "备份密码至少 " + MIN_PASSWORD + " 位，未备份")
        val (tok, tokError) = tokenOrError()
        if (tok == null) return tokError ?: ToolResult(false, "还没登录 GitHub，未备份")
        // 包本身不对就别上传覆盖旧备份
        val payloadOk = try {
            payloadJson.isNotBlank() && JSONObject(payloadJson).optString("app") == "AP2"
        } catch (_: Exception) { false }
        if (!payloadOk) return ToolResult(false, "备份数据不对，未备份，旧备份还在")
        return try {
            val error = arrayOfNulls<ToolResult>(1)
            val login = loginOf(tok, error)
                ?: return error[0] ?: ToolResult(false, "GitHub 验证失败，未备份")
            val repo = pickRepo(tok, login, error)
                ?: return error[0] ?: ToolResult(false, "备份失败，未备份，旧备份还在")
            val envelope = BackupCrypto.encrypt(payloadJson, pw)
                ?: return ToolResult(false, "加密备份包失败，未备份，旧备份还在")
            val envelopeBytes = envelope.toByteArray(Charsets.UTF_8).size.toLong()
            if (envelopeBytes > MAX_ENVELOPE_BYTES)
                return ToolResult(
                    false, "备份数据太大了，未备份，旧备份还在；先清理一些聊天记录再备份"
                )
            // 带 sha 更新覆盖旧备份；409/422 多半 sha 过期，重查 sha 再传一次
            var attempt = 0
            var lastCode = 0
            while (attempt < 2) {
                attempt++
                val meta = fileMeta(tok, repo)
                    ?: return ToolResult(false, "备份失败：查不到云端备份状态，未备份，旧备份还在")
                val payloadObj = JSONObject()
                    .put("message", "Aperio backup")
                    .put(
                        "content",
                        Base64.encodeToString(
                            envelope.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
                        )
                    )
                if (meta.first.isNotEmpty()) payloadObj.put("sha", meta.first)
                val payload = payloadObj.toString()
                val code = http.newCall(
                    request(API + "/repos/" + repo + "/contents/" + FILE, tok)
                        .put(payload.toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use { it.code }
                lastCode = code
                if (code in 200..299) {
                    // 上传后核对云端大小对不对，防服务器回成功却没存住
                    val after = fileMeta(tok, repo)
                    if (after != null && after.second >= 0 &&
                        after.second != envelopeBytes
                    ) {
                        return ToolResult(
                            false, "备份已上传但校验对不上，请再备份一次确认"
                        )
                    }
                    return ToolResult(
                        true, "已一键备份到 GitHub 私有仓库 " + repo + "（覆盖旧备份）"
                    )
                }
                if (code != 409 && code != 422) break
            }
            httpFail(lastCode, "备份上传", "，未备份，旧备份还在")
        } catch (e: Exception) {
            netFail(e, "备份", "，未备份")
        }
    }

    override fun restore(password: String): Pair<ToolResult, String?> {
        val pw = password.trim()
        if (pw.length < MIN_PASSWORD)
            return ToolResult(false, "备份密码至少 " + MIN_PASSWORD + " 位，未恢复") to null
        val (tok, tokError) = tokenOrError()
        if (tok == null)
            return (tokError ?: ToolResult(false, "还没登录 GitHub，未恢复")) to null
        return try {
            val error = arrayOfNulls<ToolResult>(1)
            val login = loginOf(tok, error)
                ?: return (error[0]
                    ?: ToolResult(false, "GitHub 验证失败，未恢复")) to null
            // 候选仓库逐个找备份文件：中转仓库优先，ap2-backup 兜底；
            // 恢复不建仓库、不要求私有（旧备份在哪就从哪读，读的只是密文）
            var envelope: String? = null
            var foundRepo = ""
            for (candidate in candidates(login)) {
                val meta = fileMeta(tok, candidate) ?: continue
                if (meta.second < 0) continue
                if (meta.second > MAX_ENVELOPE_BYTES)
                    return ToolResult(false, "备份包异常大，未恢复") to null
                // 原始内容接口下载：文件超过 1MB 时普通接口不给内容
                val raw = http.newCall(
                    request(API + "/repos/" + candidate + "/contents/" + FILE, tok)
                        .header("Accept", "application/vnd.github.raw+json")
                        .get().build()
                ).execute().use { r ->
                    if (r.isSuccessful) SharedHttp.limited(r, MAX_ENVELOPE_BYTES + 1024) else null
                }
                if (!raw.isNullOrBlank()) {
                    envelope = raw
                    foundRepo = candidate
                    break
                }
            }
            val text = envelope ?: return ToolResult(
                false,
                "GitHub 里还没有 Aperio 备份，先备份一次" +
                    "（备份在中转仓库的话，先在设备空间填好中转仓库名）"
            ) to null
            if (text.toByteArray(Charsets.UTF_8).size > MAX_ENVELOPE_BYTES)
                return ToolResult(false, "备份包异常大，未恢复") to null
            val (plain, decryptError) = BackupCrypto.decryptResult(text, pw)
            if (plain == null) {
                val msg = if (decryptError == "format")
                    "备份包格式不对或已损坏，未恢复"
                else "解密失败：备份密码不对，未恢复"
                return ToolResult(false, msg) to null
            }
            // 解出来的内容也先验明是 Aperio 备份，再报成功
            val plainOk = try {
                JSONObject(plain).optString("app") == "AP2"
            } catch (_: Exception) { false }
            if (!plainOk)
                return ToolResult(false, "备份包内容不对，未恢复") to null
            ToolResult(
                true, "已从 GitHub 私有仓库 " + foundRepo + " 下载并解密备份"
            ) to plain
        } catch (e: Exception) {
            netFail(e, "恢复", "，未恢复") to null
        }
    }

    /** 验证 GitHub 令牌并备好私有备份仓库（没有就自动创建），不上传备份数据。 */
    fun testLogin(): ToolResult {
        val (tok, tokError) = tokenOrError()
        if (tok == null) return tokError ?: ToolResult(false, "GitHub 还没填令牌")
        return try {
            val error = arrayOfNulls<ToolResult>(1)
            val login = loginOf(tok, error)
                ?: return error[0] ?: ToolResult(false, "GitHub 验证失败")
            val repo = pickRepo(tok, login, error, "GitHub 验证", "")
                ?: return error[0] ?: ToolResult(false, "GitHub 验证失败")
            val who = userName().trim()
            val note = if (who.isNotEmpty() && !who.equals(login, ignoreCase = true))
                "（账号里填的用户名和令牌对不上，备份按令牌账号 " + login + " 走）"
            else ""
            ToolResult(true, "GitHub 账号可用，备份仓库 " + repo + "（私有）已备好" + note)
        } catch (e: Exception) {
            netFail(e, "GitHub 验证", "")
        }
    }
}

/** 备份包打包/拆包共用校验：三条路线同一套密码与格式判断，不各写一份。 */
object BackupPack {
    /** 明文备份数据 + 密码 -> 加密信封；失败返回 null 和中文原因。 */
    fun seal(payloadJson: String, password: String): Pair<String?, String> {
        val pw = password.trim()
        if (pw.length < GithubBackup.MIN_PASSWORD) {
            return null to "备份密码至少 " + GithubBackup.MIN_PASSWORD + " 位，未备份"
        }
        val payloadOk = try {
            payloadJson.isNotBlank() &&
                JSONObject(payloadJson).optString("app") == "AP2"
        } catch (_: Exception) { false }
        if (!payloadOk) return null to "备份数据不对，未备份，旧备份还在"
        val envelope = BackupCrypto.encrypt(payloadJson, pw)
            ?: return null to "加密备份包失败，未备份，旧备份还在"
        if (envelope.toByteArray(Charsets.UTF_8).size >
            GithubBackup.MAX_ENVELOPE_BYTES) {
            return null to "备份数据太大了，未备份，旧备份还在；先清理一些聊天记录再备份"
        }
        return envelope to ""
    }

    /** 加密信封 + 密码 -> 明文备份数据；失败返回 null 和中文原因。 */
    fun open(envelope: String, password: String): Pair<String?, String> {
        val pw = password.trim()
        if (pw.length < GithubBackup.MIN_PASSWORD) {
            return null to "备份密码至少 " + GithubBackup.MIN_PASSWORD + " 位，未恢复"
        }
        if (envelope.toByteArray(Charsets.UTF_8).size >
            GithubBackup.MAX_ENVELOPE_BYTES) {
            return null to "备份包异常大，未恢复"
        }
        val (plain, decryptError) = BackupCrypto.decryptResult(envelope, pw)
        if (plain == null) {
            return null to if (decryptError == "format") {
                "备份包格式不对或已损坏，未恢复"
            } else {
                "解密失败：备份密码不对，未恢复"
            }
        }
        val plainOk = try {
            JSONObject(plain).optString("app") == "AP2"
        } catch (_: Exception) { false }
        if (!plainOk) return null to "备份包内容不对，未恢复"
        return plain to ""
    }
}

/**
 * Muse 中转备份/恢复：加密包作为中转文件上传、队列任务请 Muse 保存并
 * 回确认；恢复发任务请 Muse 把备份包回传成文件，取回后本地解密。
 * 已扫码配对即可一键，不用填 GitHub 令牌。
 */
class MuseRelayBackup(private val store: Store) : CloudBackup {
    override fun backupNow(payloadJson: String, password: String): ToolResult {
        val (envelope, sealError) = BackupPack.seal(payloadJson, password)
        if (envelope == null) return ToolResult(false, sealError)
        val (ok, msg) = MuseRelay.storeBackupFile(store, envelope)
        return ToolResult(ok, msg)
    }

    override fun restore(password: String): Pair<ToolResult, String?> {
        if (password.trim().length < GithubBackup.MIN_PASSWORD) {
            return ToolResult(
                false,
                "备份密码至少 " + GithubBackup.MIN_PASSWORD + " 位，未恢复"
            ) to null
        }
        val (envelope, fetchMsg) = MuseRelay.fetchBackupFile(store)
        if (envelope == null) return ToolResult(false, fetchMsg) to null
        val (plain, openError) = BackupPack.open(envelope, password)
        if (plain == null) return ToolResult(false, openError) to null
        return ToolResult(true, fetchMsg + "并解密") to plain
    }
}

/** 本地文件备份：界面用系统文件选择器选位置，这里只管打包/拆包。 */
object LocalBackup {
    const val FILE_NAME = "ap2-backup.json"

    fun seal(payloadJson: String, password: String): Pair<String?, String> =
        BackupPack.seal(payloadJson, password)

    fun open(envelope: String, password: String): Pair<String?, String> =
        BackupPack.open(envelope, password)
}

/** 备份包加密：PBKDF2 派生密钥 + AES-GCM，信封 JSON 只含盐/IV/密文。 */
object BackupCrypto {
    private const val ITERATIONS = 120_000
    // 读信封时迭代次数设上下限：防坏包写个天文数字让恢复一直算不完
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 1_000_000

    private fun key(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            try {
                return SecretKeySpec(bytes, "AES")
            } finally {
                bytes.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    fun encrypt(plain: String, password: String): String? {
        if (plain.isBlank() || password.isEmpty()) return null
        return try {
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(password, salt, ITERATIONS))
            val envelopeObj = JSONObject()
                .put("app", "AP2").put("kind", "cloud-backup").put("version", 1)
                .put("createdAt", System.currentTimeMillis())
                .put("iterations", ITERATIONS)
                .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .put(
                    "cipher",
                    Base64.encodeToString(
                        cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP
                    )
                )
            envelopeObj.toString()
        } catch (_: Exception) { null }
    }

    /**
     * 解密并分清失败原因：返回 (明文, null) 成功；
     * (null, "format") 包格式不对/损坏；(null, "password") 密码不对。
     */
    fun decryptResult(envelope: String, password: String): Pair<String?, String?> {
        val o = try {
            JSONObject(envelope)
        } catch (_: Exception) {
            return null to "format"
        }
        if (o.optString("app") != "AP2" || o.optString("kind") != "cloud-backup" ||
            o.optInt("version", 0) != 1
        ) return null to "format"
        val iterations = o.optInt("iterations", ITERATIONS)
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) return null to "format"
        val salt: ByteArray
        val iv: ByteArray
        val ct: ByteArray
        try {
            salt = Base64.decode(o.getString("salt"), Base64.NO_WRAP)
            iv = Base64.decode(o.getString("iv"), Base64.NO_WRAP)
            ct = Base64.decode(o.getString("cipher"), Base64.NO_WRAP)
        } catch (_: Exception) {
            return null to "format"
        }
        if (salt.size != 16 || iv.size != 12 || ct.size < 17) return null to "format"
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, key(password, salt, iterations),
                GCMParameterSpec(128, iv)
            )
            String(cipher.doFinal(ct), Charsets.UTF_8) to null
        } catch (_: Exception) {
            // GCM 校验不过：密码不对或密文被改过，对用户都按密码不对提示先检查
            null to "password"
        }
    }

    fun decrypt(envelope: String, password: String): String? =
        decryptResult(envelope, password).first
}
