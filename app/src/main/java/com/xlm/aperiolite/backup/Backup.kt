package com.xlm.aperiolite.backup

import android.util.Base64
import com.xlm.aperiolite.tools.ToolResult
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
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
 * 云备份：坚果云 WebDAV 一键备份/恢复。
 * 登录后在应用内完成，不用去云端网页操作；固定文件名，新备份覆盖旧备份。
 * 备份包先用用户备份密码加密（PBKDF2 + AES-GCM），云端只存密文。
 * 上传先写临时文件、校验大小、再改名覆盖，中途断网旧备份还在。
 * 失败一律中文明说，不假装备份成功。所有方法在后台线程调用。
 */
interface CloudBackup {
    fun backupNow(payloadJson: String, password: String): ToolResult
    fun restore(password: String): Pair<ToolResult, String?>
}

class JianguoyunBackup(
    private val email: () -> String,
    private val appPassword: () -> String
) : CloudBackup {
    companion object {
        const val SERVER = "https://dav.jianguoyun.com/dav/"
        const val DIR = "AP2"
        const val FILE = "ap2-backup.json"
        const val TEMP_FILE = "ap2-backup.json.tmp"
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

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun request(url: String, auth: String): Request.Builder =
        Request.Builder().url(url).header("Authorization", auth)

    /** 返回登录头；账号没填/格式不对时返回中文失败结果，不发网络请求。 */
    private fun authOrError(): Pair<String?, ToolResult?> {
        val e = email().trim()
        val p = appPassword().trim()
        return when {
            e.isEmpty() || p.isEmpty() -> null to ToolResult(
                false, "还没填坚果云账号：设置→账号→坚果云，填邮箱和第三方应用密码"
            )
            "@" !in e || "." !in e.substringAfter("@") || e.any { it.isWhitespace() } ->
                null to ToolResult(false, "坚果云邮箱格式不对：设置→账号→坚果云检查一下")
            else -> Credentials.basic(e, p) to null
        }
    }

    /** HTTP 错误翻中文：分清登录不对、没权限、太频繁、空间满、服务器忙。 */
    private fun httpFail(code: Int, what: String, suffix: String): ToolResult {
        val reason = when (code) {
            401 -> "坚果云登录失败：检查邮箱和第三方应用密码（不是登录密码）"
            403 -> "坚果云拒绝访问：检查第三方应用密码有没有被删、账号有没有权限"
            404 -> "坚果云里找不到备份位置"
            409 -> "坚果云目录状态不对，稍后再试"
            413 -> "备份包太大了，坚果云不收"
            423 -> "坚果云文件被锁定，稍后再试"
            429 -> "请求太频繁，稍后再试"
            507 -> "坚果云空间满了，先清理云端空间"
            in 500..599 -> "坚果云服务器忙，稍后再试"
            else -> "坚果云返回 " + code + "，稍后再试"
        }
        return ToolResult(false, what + "失败：" + reason + suffix)
    }

    /** 网络异常翻中文，不把英文异常原文倒给用户。 */
    private fun netFail(e: Exception, what: String, suffix: String): ToolResult {
        val reason = when (e) {
            is SocketTimeoutException -> "连接超时，网络太慢或不稳定"
            is UnknownHostException -> "找不到坚果云服务器，检查网络"
            is SSLException -> "安全连接失败，检查系统时间和网络"
            is IOException -> "网络连不上坚果云"
            else -> "处理出错"
        }
        return ToolResult(false, what + "失败：" + reason + suffix + "，稍后再试")
    }

    private fun put(url: String, auth: String, body: String): Int =
        http.newCall(
            request(url, auth)
                .put(body.toRequestBody("application/json".toMediaType())).build()
        ).execute().use { it.code }

    /** 查云端文件大小：查到返回字节数，文件不存在返回 -1，查不了返回 null（不误判失败）。 */
    private fun headLength(url: String, auth: String): Long? = try {
        http.newCall(request(url, auth).head().build()).execute().use { r ->
            when {
                r.code == 404 -> -1L
                r.isSuccessful -> r.header("Content-Length")?.toLongOrNull()
                else -> null
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun deleteQuiet(url: String, auth: String) {
        try {
            http.newCall(request(url, auth).delete().build()).execute().use { }
        } catch (_: Exception) { }
    }

    override fun backupNow(payloadJson: String, password: String): ToolResult {
        val pw = password.trim()
        if (pw.length < MIN_PASSWORD)
            return ToolResult(false, "备份密码至少 " + MIN_PASSWORD + " 位，未备份")
        val (auth, authError) = authOrError()
        if (auth == null) return authError ?: ToolResult(false, "坚果云账号没填好，未备份")
        // 包本身不对就别上传覆盖旧备份
        val payloadOk = try {
            payloadJson.isNotBlank() && JSONObject(payloadJson).optString("app") == "AP2"
        } catch (_: Exception) { false }
        if (!payloadOk) return ToolResult(false, "备份数据不对，未备份，旧备份还在")
        return try {
            val envelope = BackupCrypto.encrypt(payloadJson, pw)
                ?: return ToolResult(false, "加密备份包失败，未备份，旧备份还在")
            val envelopeBytes = envelope.toByteArray(Charsets.UTF_8).size.toLong()
            if (envelopeBytes > MAX_ENVELOPE_BYTES)
                return ToolResult(
                    false, "备份数据太大了，未备份，旧备份还在；先清理一些聊天记录再备份"
                )
            // 建目录（已存在返回 405，正常）
            http.newCall(
                request(SERVER + DIR, auth)
                    .method("MKCOL", ByteArray(0).toRequestBody(null)).build()
            ).execute().use { r ->
                // 201 新建成功、405 目录已存在，都正常；其余先明说，不闷头上传
                if (r.code != 201 && r.code != 405)
                    return httpFail(r.code, "备份", "，未备份，旧备份还在")
            }
            val tempUrl = SERVER + DIR + "/" + TEMP_FILE
            val destUrl = SERVER + DIR + "/" + FILE
            // 先传临时文件：传一半断网也只坏临时文件，旧备份完好
            val putCode = put(tempUrl, auth, envelope)
            if (putCode !in 200..299) {
                deleteQuiet(tempUrl, auth)
                return httpFail(putCode, "备份上传", "，未备份，旧备份还在")
            }
            // 上传后核对云端大小对不对，防服务器回成功却没存住
            val tempLength = headLength(tempUrl, auth)
            if (tempLength != null && tempLength != envelopeBytes) {
                deleteQuiet(tempUrl, auth)
                return ToolResult(false, "备份上传后校验对不上，未备份，旧备份还在，稍后再试")
            }
            // 改名覆盖正式备份（WebDAV MOVE + Overwrite）
            val moveCode = http.newCall(
                request(tempUrl, auth)
                    .method("MOVE", ByteArray(0).toRequestBody(null))
                    .header("Destination", destUrl)
                    .header("Overwrite", "T")
                    .build()
            ).execute().use { it.code }
            when {
                moveCode in 200..299 ->
                    ToolResult(true, "已一键备份到坚果云（覆盖旧备份）")
                moveCode == 405 || moveCode == 501 -> {
                    // 服务器不支持改名覆盖：退回直接上传正式文件，再清临时文件
                    val directCode = put(destUrl, auth, envelope)
                    deleteQuiet(tempUrl, auth)
                    if (directCode !in 200..299) {
                        httpFail(directCode, "备份上传", "，未备份")
                    } else {
                        val destLength = headLength(destUrl, auth)
                        if (destLength != null && destLength != envelopeBytes) {
                            ToolResult(
                                false,
                                "备份已上传但校验对不上，请再备份一次确认"
                            )
                        } else ToolResult(true, "已一键备份到坚果云（覆盖旧备份）")
                    }
                }
                else -> {
                    deleteQuiet(tempUrl, auth)
                    httpFail(moveCode, "备份", "，未备份，旧备份还在")
                }
            }
        } catch (e: Exception) {
            netFail(e, "备份", "，未备份")
        }
    }

    override fun restore(password: String): Pair<ToolResult, String?> {
        val pw = password.trim()
        if (pw.length < MIN_PASSWORD)
            return ToolResult(false, "备份密码至少 " + MIN_PASSWORD + " 位，未恢复") to null
        val (auth, authError) = authOrError()
        if (auth == null)
            return (authError ?: ToolResult(false, "坚果云账号没填好，未恢复")) to null
        return try {
            http.newCall(request(SERVER + DIR + "/" + FILE, auth).get().build()).execute().use { r ->
                when {
                    r.code == 404 ->
                        ToolResult(false, "坚果云里还没有 AP2 备份，先备份一次") to null
                    !r.isSuccessful -> httpFail(r.code, "恢复", "，未恢复") to null
                    else -> {
                        val body = r.body
                            ?: return ToolResult(false, "备份包是空的，未恢复") to null
                        // 边读边限流：服务器不报大小也不能把异常大文件整个读进内存
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0L
                        body.byteStream().use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_ENVELOPE_BYTES) {
                                    return ToolResult(
                                        false, "备份包异常大，未恢复"
                                    ) to null
                                }
                                out.write(buf, 0, n)
                            }
                        }
                        val envelope = String(out.toByteArray(), Charsets.UTF_8)
                        if (envelope.isBlank())
                            return ToolResult(false, "备份包是空的，未恢复") to null
                        val (plain, error) = BackupCrypto.decryptResult(envelope, pw)
                        if (plain == null) {
                            val msg = if (error == "format")
                                "备份包格式不对或已损坏，未恢复"
                            else "解密失败：备份密码不对，未恢复"
                            return ToolResult(false, msg) to null
                        }
                        // 解出来的内容也先验明是 AP2 备份，再报成功
                        val plainOk = try {
                            JSONObject(plain).optString("app") == "AP2"
                        } catch (_: Exception) { false }
                        if (!plainOk)
                            return ToolResult(false, "备份包内容不对，未恢复") to null
                        ToolResult(true, "已从坚果云下载并解密备份") to plain
                    }
                }
            }
        } catch (e: Exception) {
            netFail(e, "恢复", "，未恢复") to null
        }
    }

    /** 只验证账号能不能登录（PROPFIND 根目录），不上传任何数据。 */
    fun testLogin(): ToolResult {
        val (auth, authError) = authOrError()
        if (auth == null) {
            // 验证入口文案更短：没填就直说先填
            val e = email().trim(); val p = appPassword().trim()
            return if (e.isEmpty() || p.isEmpty())
                ToolResult(false, "先填坚果云邮箱和第三方应用密码")
            else authError ?: ToolResult(false, "坚果云账号没填好")
        }
        return try {
            http.newCall(
                request(SERVER, auth)
                    .method("PROPFIND", ByteArray(0).toRequestBody(null))
                    .header("Depth", "0").build()
            ).execute().use { r ->
                if (r.isSuccessful) ToolResult(true, "坚果云账号可用")
                else httpFail(r.code, "坚果云验证", "")
            }
        } catch (e: Exception) {
            netFail(e, "坚果云验证", "")
        }
    }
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
