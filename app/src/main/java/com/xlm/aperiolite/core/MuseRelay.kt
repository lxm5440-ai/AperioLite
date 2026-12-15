package com.xlm.aperiolite.core

import android.util.Base64
import com.xlm.aperiolite.data.Store
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Muse 云端中转（默认，免 VPN）：任务队列加密后存用户自己的坚果云/GitHub，
 * AP2 发任务、Muse 取任务回结果，两边轮询同一加密文件。
 * 不是官方 Muse API；账号密钥只在本机用，不上传；云端只有密文。
 * 配对密钥由 AP2 生成，用户复制给 Muse 一次，之后自动同步。
 */
object MuseRelay {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun ensureSecret(store: Store): String {
        if (store.museRelaySecret.isNotEmpty()) return store.museRelaySecret
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val secret = Base64.encodeToString(bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        store.museRelaySecret = secret
        return secret
    }

    private fun key(secret: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(secret.toCharArray(), salt, 120_000, 256)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }

    private fun encrypt(secret: String, plain: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(secret, salt))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return JSONObject().put("v", 1).put("app", "AP2-Muse")
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(ct, Base64.NO_WRAP)).toString()
    }

    private fun decrypt(secret: String, envelope: String): String? = try {
        val o = JSONObject(envelope)
        val salt = Base64.decode(o.getString("salt"), Base64.NO_WRAP)
        val iv = Base64.decode(o.getString("iv"), Base64.NO_WRAP)
        val data = Base64.decode(o.getString("data"), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(secret, salt),
            GCMParameterSpec(128, iv))
        String(cipher.doFinal(data), Charsets.UTF_8)
    } catch (_: Exception) { null }

    private fun merge(local: JSONArray, remote: JSONArray): JSONArray {
        val byId = linkedMapOf<String, JSONObject>()
        fun addAll(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val id = item.optString("id")
                if (id.isEmpty()) continue
                val old = byId[id]
                // 有结果/已确认的版本优先，避免旧状态盖掉回传
                val score = { o: JSONObject ->
                    (if (o.optString("result").isNotEmpty()) 2 else 0) +
                        (if (o.optString("status") in
                            listOf("已回传", "已执行", "执行失败")) 1 else 0)
                }
                if (old == null || score(item) >= score(old)) byId[id] = item
            }
        }
        addAll(remote); addAll(local)
        val out = JSONArray()
        byId.values.sortedBy { it.optLong("at") }.takeLast(100)
            .forEach { out.put(it) }
        return out
    }

    /** 同步一次：拉云端队列、合并、写回。后台线程调用。 */
    fun sync(store: Store): Pair<Boolean, String> {
        val secret = ensureSecret(store)
        return try {
            val (remoteText, upload) = when (store.museRelayProvider) {
                "github" -> github(store)
                else -> jianguoyun(store)
            }
            val remote = if (remoteText.isNullOrBlank()) JSONArray() else {
                val plain = decrypt(secret, remoteText)
                    ?: return false to "云端队列解不开：配对密钥不一致，先重新配对"
                runCatching { JSONArray(plain) }.getOrElse { JSONArray() }
            }
            val merged = merge(store.loadNodeInbox(), remote)
            val err = upload(encrypt(secret, merged.toString()))
            if (err != null) return false to err
            store.saveNodeInbox(merged)
            store.museRelayLastSync = System.currentTimeMillis()
            store.museRelayStatus = "已同步"
            true to "云端中转已同步，Muse 可取任务"
        } catch (e: Exception) {
            false to "云端中转同步失败：检查网络和账号后重试"
        }
    }

    private fun jianguoyun(store: Store):
        Pair<String?, (String) -> String?> {
        val email = store.accountId("jianguoyun")
        val pass = store.accountSecret("jianguoyun")
        if (email.isEmpty() || pass.isEmpty()) {
            throw IllegalStateException("no account")
        }
        val auth = Credentials.basic(email, pass)
        val base = "https://dav.jianguoyun.com/dav/AP2/"
        val fileUrl = base + "muse-queue.enc"
        val get = http.newCall(Request.Builder().url(fileUrl)
            .header("Authorization", auth).build()).execute()
        val remote = get.use {
            when {
                it.isSuccessful -> it.body?.string()
                it.code == 404 -> null
                it.code == 401 || it.code == 403 ->
                    throw IllegalStateException("auth")
                else -> throw IllegalStateException("http")
            }
        }
        return remote to { body ->
            http.newCall(Request.Builder().url(base)
                .header("Authorization", auth)
                .method("MKCOL", null).build()).execute().close()
            val put = http.newCall(Request.Builder().url(fileUrl)
                .header("Authorization", auth)
                .put(body.toRequestBody("text/plain".toMediaType()))
                .build()).execute()
            put.use {
                if (it.isSuccessful) null
                else "坚果云上传失败（" + it.code + "），稍后再试"
            }
        }
    }

    private fun github(store: Store): Pair<String?, (String) -> String?> {
        val user = store.accountId("github")
        val token = store.accountSecret("github")
        val repoRaw = store.museRelayRepo.trim().trim('/')
        val repo = when {
            repoRaw.contains("/") -> repoRaw
            user.isNotEmpty() && repoRaw.isNotEmpty() -> "$user/$repoRaw"
            else -> ""
        }
        if (token.isEmpty() || repo.isEmpty()) {
            throw IllegalStateException("no account")
        }
        val url = "https://api.github.com/repos/$repo/contents/" +
            "ap2-muse-queue.enc"
        fun req() = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
        var sha: String? = null
        val get = http.newCall(req().build()).execute()
        val remote = get.use {
            when {
                it.isSuccessful -> {
                    val o = JSONObject(it.body?.string() ?: "{}")
                    sha = o.optString("sha").ifEmpty { null }
                    val content = o.optString("content")
                        .replace("\n", "")
                    if (content.isEmpty()) null else String(
                        Base64.decode(content, Base64.DEFAULT),
                        Charsets.UTF_8)
                }
                it.code == 404 -> null
                else -> throw IllegalStateException("http")
            }
        }
        return remote to { body ->
            val payload = JSONObject()
                .put("message", "AP2 Muse queue")
                .put("content", Base64.encodeToString(
                    body.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            sha?.let { payload.put("sha", it) }
            val put = http.newCall(req()
                .put(payload.toString()
                    .toRequestBody("application/json".toMediaType()))
                .build()).execute()
            put.use {
                if (it.isSuccessful) null
                else "GitHub 上传失败（" + it.code +
                    "），检查令牌权限和仓库名"
            }
        }
    }
}
