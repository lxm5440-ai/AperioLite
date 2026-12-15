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

    internal fun encrypt(secret: String, plain: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(secret, salt))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return JSONObject().put("v", 1).put("app", "AP2-Muse")
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(ct, Base64.NO_WRAP)).toString()
    }

    internal fun decrypt(secret: String, envelope: String): String? = try {
        val o = JSONObject(envelope)
        val salt = Base64.decode(o.getString("salt"), Base64.NO_WRAP)
        val iv = Base64.decode(o.getString("iv"), Base64.NO_WRAP)
        val data = Base64.decode(o.getString("data"), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(secret, salt),
            GCMParameterSpec(128, iv))
        String(cipher.doFinal(data), Charsets.UTF_8)
    } catch (_: Exception) { null }

    internal fun merge(local: JSONArray, remote: JSONArray): JSONArray {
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
                if (old == null || score(item) > score(old) ||
                        (score(item) == score(old) &&
                            item.optLong("at") >= old.optLong("at")))
                        byId[id] = item
            }
        }
        addAll(remote); addAll(local)
        val out = JSONArray()
        byId.values.sortedBy { it.optLong("at") }.takeLast(100)
            .forEach { out.put(it) }
        return out
    }

    /** 已配对：账号、仓库、配对密钥齐全且成功同步过一次。 */
    fun isPaired(store: Store): Boolean =
        store.museLinkMode == "cloud" &&
            store.accountConfigured(store.museRelayProvider) &&
            store.museRelaySecret.isNotEmpty() &&
            (store.museRelayProvider != "github" ||
                store.museRelayRepo.isNotBlank()) &&
            store.museRelayLastSync > 0

    /**
     * 对话页发给 Muse：进同一任务队列，同步后轮询结果。
     * 后台线程调用；停止只停等待，任务留在队列，回复后设备空间可看。
     */
    fun ask(store: Store, text: String,
            isStopped: () -> Boolean): Pair<Boolean, String> {
        if (!isPaired(store)) {
            return false to "Muse 还没配对好，先去设备空间连接 Muse"
        }
        val id = System.currentTimeMillis().toString()
        val arr = store.loadNodeInbox()
        arr.put(JSONObject().put("id", id).put("type", "muse")
            .put("text", text.take(8000))
            .put("status", "待 Muse 处理")
            .put("at", System.currentTimeMillis()))
        store.saveNodeInbox(arr)
        val (ok, msg) = sync(store)
        if (!ok) return false to msg
        val deadline = System.currentTimeMillis() + 10 * 60_000L
        while (System.currentTimeMillis() < deadline) {
            if (isStopped()) {
                return false to "已停止等待，Muse 回复后可在设备空间看结果"
            }
            Thread.sleep(2_000)
            val (synced, _) = sync(store)
            if (!synced) continue
            val inbox = store.loadNodeInbox()
            for (i in 0 until inbox.length()) {
                val t = inbox.optJSONObject(i) ?: continue
                if (t.optString("id") == id &&
                    t.optString("result").isNotEmpty()) {
                    return true to t.optString("result")
                }
            }
        }
        return false to "等了 10 分钟 Muse 还没回，任务还在队列，稍后在设备空间看结果"
    }

    /** 同步一次：拉云端队列、合并、写回。后台线程调用。 */
    fun sync(store: Store): Pair<Boolean, String> {
        val secret = ensureSecret(store)
        return try {
            val (remoteText, upload) = transport(store,
                if (store.museRelayProvider == "github")
                    "ap2-muse-queue.enc" else "muse-queue.enc")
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

    /** 中转文件通道：Muse 与电脑共用账号/仓库，文件和密钥分开。 */
    internal fun transport(store: Store, fileName: String):
        Pair<String?, (String) -> String?> =
        if (store.museRelayProvider == "github") github(store, fileName)
        else jianguoyun(store, fileName)

    private fun jianguoyun(store: Store, fileName: String):
        Pair<String?, (String) -> String?> {
        val email = store.accountId("jianguoyun")
        val pass = store.accountSecret("jianguoyun")
        if (email.isEmpty() || pass.isEmpty()) {
            throw IllegalStateException("no account")
        }
        val auth = Credentials.basic(email, pass)
        val base = "https://dav.jianguoyun.com/dav/AP2/"
        val fileUrl = base + fileName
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

    private fun github(store: Store, fileName: String): Pair<String?, (String) -> String?> {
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
            fileName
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
                .put("message", "AP2 relay queue")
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
