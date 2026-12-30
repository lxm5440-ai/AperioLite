package com.xlm.aperiolite.core

import android.util.Base64
import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.RestoreGate
import com.xlm.aperiolite.data.Store
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexMuseRelay1 by lazy { Regex("[A-Za-z0-9-]+") }
private val cachedRegexMuseRelay2 by lazy { Regex("[A-Za-z0-9._-]+") }

/**
 * Muse 中转：扫码配对一次完成，之后任务队列、备份、恢复都走同一条中转。
 *
 * 连接码（Muse 给的二维码，kind=muse-connect 或旧 kind=muse-relay）一次带齐：
 * - secret：队列加密密钥（必填，只在本机和 Muse 手里，不随请求发出）；
 * - endpoint：https 中转地址（有它就走它，GET/PUT 带 ?file=文件名），或
 * - repo + token（+user）：走 GitHub 私有仓库中转，凭据扫码带回、加密存本机，
 *   不要求用户手填令牌，也不覆盖用户自己已填的 GitHub 账号（已填的保留兜底）。
 * 旧连接码只有 repo+secret 时，只有本机已填令牌才配得上；没填就明说码不完整、
 * 让 Muse 重新发连接码，不再把用户赶去填令牌。
 *
 * 队列文件 ap2-muse-queue.enc 是 AES-GCM 加密 JSON 数组，Aperio 与 Muse 轮询合并。
 * 备份：加密备份包作为中转文件 ap2-backup.json 上传，队列里发 backup-store
 * 任务请 Muse 保存并回确认；恢复：发 backup-restore 任务，Muse 把备份包写回
 * 任务指定的回传文件并回确认，Aperio 取回后本地解密。协议细节见
 * docs/muse-relay-backup.md。所有方法在后台线程调用。
 */
object MuseRelay {
    const val QUEUE_FILE = "ap2-muse-queue.enc"
    const val BACKUP_FILE = "ap2-backup.json"

    /** 直控协议版本（endpoint 中转地址/配对码/加密信封共用）：
     * 当前只认 1。旧版没写版本字段的一律按 1 放行，不误杀；
     * 写了比 1 新的版本说明对方协议更新，本机先明说不硬解。 */
    const val PROTOCOL_VERSION = 1

    /** 版本字段是否可接受：缺失=旧版放行；数字<=当前放行；
     * 更大/非数字/<=0 拒绝。字段名认 v 与 proto 两种。 */
    internal fun protocolVersionOk(o: JSONObject): Boolean {
        val raw = when {
            o.has("v") && !o.isNull("v") -> o.opt("v")
            o.has("proto") && !o.isNull("proto") -> o.opt("proto")
            else -> return true // 旧版无版本字段，向后兼容放行
        }
        val n = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull() ?: return false
            else -> return false
        }
        return n >= 1.0 && n <= PROTOCOL_VERSION &&
            n == kotlin.math.floor(n)
    }

    /** 附件上限：图片已压缩远小于此；视频/文件超过就明说拆小，不硬传。 */
    const val MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024

    /** 发给 Muse 的附件：原始字节的 base64，上传时再加密成中转文件。 */
    data class Attachment(
        val name: String, val mime: String,
        val size: Long, val base64: String
    )

    // 超时走 SharedHttp.Timeouts 统一表（RELAY：含附件上传，
    // 整请求上限防慢滴响应长期占住中转锁）
    private val http = SharedHttp.client(SharedHttp.Timeouts.RELAY)

    /**
     * 中转防并发锁：后台自动同步、发消息、手动同步、电脑队列、节点服务
     * 都在不同线程改同一批队列/同一仓库分支，不加锁会互相覆盖本地队列，
     * 上传时 sha 对不上报 GitHub 409。所有队列读写和中转上传都过这把锁，
     * 一次只跑一个；Muse 侧回传造成的冲突靠 sync 重拉合并重试解决。
     */
    private val relayLock = ReentrantLock()

    internal fun <T> locked(block: () -> T): T {
        relayLock.lock()
        try {
            return block()
        } finally {
            relayLock.unlock()
        }
    }

    /** 上传结果：conflict=true 表示对方刚写过（409/412/422），重拉合并再传。 */
    internal data class UploadOutcome(
        val error: String?, val conflict: Boolean = false
    )

    internal data class Transport(
        val remote: String?, val upload: (String) -> UploadOutcome,
        /** 条件请求 304：云端没变，remote 是本地缓存，未重复下载整包。 */
        val unchanged: Boolean = false
    )

    /** 条件请求缓存：ETag/Last-Modified + 上次正文（内存，进程重启重拉一次）。 */
    private data class CachedRemote(
        val etag: String?, val lastModified: String?,
        val body: String?, val sha: String?)
    private val remoteCache = java.util.concurrent
        .ConcurrentHashMap<String, CachedRemote>()
    private fun conditionalHeaders(b: Request.Builder,
                                   c: CachedRemote?): Request.Builder {
        if (c?.etag != null) b.header("If-None-Match", c.etag)
        if (c?.lastModified != null)
            b.header("If-Modified-Since", c.lastModified)
        return b
    }

    private const val MAX_ATTEMPTS = 5

    /** 冲突退避：越重试等越久，再加一点随机错开对方的写入时刻。 */
    private fun backoff(attempt: Int) {
        Thread.sleep(250L * attempt + System.currentTimeMillis() % 200)
    }

    /** 两份队列内容是否一样（按 id 比每条），一样就不用重复上传刷提交。 */
    internal fun sameQueue(a: JSONArray, b: JSONArray): Boolean {
        if (a.length() != b.length()) return false
        val byId = HashMap<String, String>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: return false
            byId[o.optString("id")] = o.toString()
        }
        for (i in 0 until b.length()) {
            val o = b.optJSONObject(i) ?: return false
            if (byId[o.optString("id")] != o.toString()) return false
        }
        return true
    }

    /**
     * 上传单个中转文件（附件/备份包）：每次都先拉最新状态再传，
     * 撞上对方同时写（409 等）就退避重拉重试；云端已是同一份直接算成功。
     * 返回 null 成功，否则中文错误。后台线程调用。
     */
    private fun uploadFile(store: Store, fileName: String,
                           body: String): String? = locked {
        var lastErr: String? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                val transport = museTransport(store, fileName)
                if (transport.remote == body) return@locked null
                val outcome = transport.upload(body)
                if (outcome.error == null) return@locked null
                if (!outcome.conflict) return@locked outcome.error
                lastErr = "中转同时在更新，自动重试几次还没传上，稍后再试"
            } catch (_: Exception) {
                // 网络异常只多试一次，免得长时间占锁堵住其他同步；
                // 冲突才重试满 5 次
                lastErr = "中转连不上"
                if (attempt >= 2) return@locked lastErr
            }
            if (attempt < MAX_ATTEMPTS) backoff(attempt)
        }
        lastErr
    }

    fun ensureSecret(store: Store): String {
        if (store.museRelaySecret.isNotEmpty()) return store.museRelaySecret
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val secret = Base64.encodeToString(bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        store.museRelaySecret = secret
        return secret
    }

    // 派生密钥缓存：PBKDF2 12 万轮很贵，轮询每秒解密同一份队列
    // 以前每轮都重派生。只缓存最近一份（密钥指纹+盐 -> 派生键），
    // 不存明文密钥；换配对/换盐自动失效重派生。
    @Volatile private var cachedKeyId: String = ""
    @Volatile private var cachedKey: SecretKeySpec? = null

    private fun key(secret: String, salt: ByteArray): SecretKeySpec {
        val id = sha256Hex(secret) + ":" +
            Base64.encodeToString(salt, Base64.NO_WRAP)
        cachedKey?.let { if (id == cachedKeyId) return it }
        val spec = PBEKeySpec(secret.toCharArray(), salt, 120_000, 256)
        try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            try {
                val k = SecretKeySpec(raw, "AES")
                cachedKeyId = id; cachedKey = k
                return k
            } finally {
                raw.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    internal fun encrypt(secret: String, plain: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(secret, salt))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        // hb=心跳时刻搭车上传（不单独刷提交）；旧端忽略未知字段
        val envelopeObj = JSONObject().put("v", PROTOCOL_VERSION).put("app", "AP2-Muse")
            .put("hb", System.currentTimeMillis())
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(ct, Base64.NO_WRAP))
        return envelopeObj.toString()
    }

    internal fun decrypt(secret: String, envelope: String): String? = try {
        val o = JSONObject(envelope)
        // 信封版本校验：旧信封无 v 放行，v=1 放行，更新版本不硬解
        if (!protocolVersionOk(o)) throw IllegalStateException("proto")
        val salt = Base64.decode(o.getString("salt"), Base64.NO_WRAP)
        val iv = Base64.decode(o.getString("iv"), Base64.NO_WRAP)
        val data = Base64.decode(o.getString("data"), Base64.NO_WRAP)
        // 形状不对直接拒，不拿坏盐去跑 12 万轮派生
        if (salt.size != 16 || iv.size != 12 || data.size < 17) null
        else {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(secret, salt),
            GCMParameterSpec(128, iv))
        String(cipher.doFinal(data), Charsets.UTF_8)
        }
    } catch (_: Exception) { null }

    internal fun merge(local: JSONArray, remote: JSONArray): JSONArray {
        val byId = linkedMapOf<String, JSONObject>()
        fun addAll(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val id = item.optString("id")
                if (id.isEmpty()) continue
                val old = byId[id]
                // 有结果/回传文件/已确认的版本优先，避免旧状态盖掉回传
                // 状态口径统一认 TaskRecovery（终局清单
                // 一处定义），打分权重与旧内联逐项等价
                val score = { o: JSONObject ->
                    TaskRecovery.mergeScore(
                        o.optString("status"),
                        o.optString("result").isNotEmpty(),
                        !o.optJSONObject("resultFile")
                            ?.optString("content").isNullOrEmpty())
                }
                if (old == null || score(item) > score(old) ||
                        (score(item) == score(old) &&
                            item.optLong("at") >= old.optLong("at")))
                        byId[id] = item
            }
        }
        addAll(remote); addAll(local)
        val sorted = byId.values.sortedBy { it.optLong("at") }
        // 裁剪只裁已 ack 的（有结果/终局状态）：未 ack 的任务
        // （还没回传）一条不裁，哪怕总数超 100——以前 takeLast(100)
        // 能把等了很久没回的任务悄悄裁掉，回复回来也对不上号
        val unacked = sorted.filter { !isAcked(it) }
        val ackedRoom = (100 - unacked.size).coerceAtLeast(0)
        val kept = (unacked + sorted.filter { isAcked(it) }
            .takeLast(ackedRoom)).sortedBy { it.optLong("at") }
        val out = JSONArray()
        kept.forEach { out.put(it) }
        return out
    }

    /** 已 ack = 有结果/回传文件，或已进终局状态；其余算未 ack。 */
    internal fun isAcked(o: JSONObject): Boolean =
        o.optString("result").isNotEmpty() ||
            !o.optJSONObject("resultFile")?.optString("content")
                .isNullOrEmpty() ||
            TaskRecovery.isAcked(o.optString("status"))

    /** 中转通道齐不齐：扫码带回的地址，或仓库+凭据（扫码带回/已填令牌兜底）。 */
    fun hasTransport(store: Store): Boolean =
        HostGuard.isHttpsUrl(store.museRelayEndpoint) ||
            (store.museRelayRepo.isNotBlank() &&
                (store.museRelayToken.isNotEmpty() ||
                    store.accountConfigured("github")))

    /** 已扫码配对（密钥+通道齐全），可能还没同步成功过。 */
    fun hasPairing(store: Store): Boolean = false // Legacy pairing codes are retired; OAuth MCP is the only new Muse authorization.

    /** 已配对且成功同步过一次，备份/恢复/发任务可直接一键走。 */
    fun isPaired(store: Store): Boolean =
        hasPairing(store) && store.museRelayLastSync > 0

    /**
     * 扫码配对一次完成：校验连接码全部字段后才写入，坏码不半写入、
     * 不冲掉已有配对。返回 是否成功 to 中文说明。调用方随后 sync 一次确认。
     */
    fun applyPairing(store: Store, o: JSONObject): Pair<Boolean, String> =
        false to "旧版 Muse 配对码已作废，不会升级为 OAuth 授权；请在设备空间配置 OAuth / MCP。"

    /* Retired legacy parser retained only for reading historical formats; never used for authorization.
    private fun applyPairingLegacyDisabled(store: Store, o: JSONObject): Pair<Boolean, String> {
        val kind = o.optString("kind")
        if (kind != "muse-connect" && kind != "muse-relay") {
            return false to "这不是 Muse 连接码"
        }
        if (!protocolVersionOk(o)) {
            return false to "这串配对码协议版本比本机新，先更新 AP 再粘贴；" +
                "旧配对码不受影响"
        }
        val secret = o.optString("secret").trim()
        if (secret.length < 12) {
            return false to "连接码不完整：让 Muse 重新发一串配对码文字，粘贴进来再连"
        }
        val endpoint = o.optString("endpoint").trim()
        val queue = o.optString("queue").trim().take(80)
        val repo = o.optString("repo").trim().trim('/')
        val token = o.optString("token").trim()
        var user = o.optString("user").trim()
        if (endpoint.isNotEmpty()) {
            if (!HostGuard.isHttpsUrl(endpoint) ||
                endpoint.any { it.isWhitespace() }) {
                return false to "连接码里的中转地址不对：让 Muse 重新发一串配对码文字再粘贴"
            }
        } else {
            // 走仓库中转：仓库名只认字母数字和 . _ -，不拼坏网址
            val repoOk = repo.isNotEmpty() &&
                repo.substringBefore("/").matches(cachedRegexMuseRelay1) &&
                (!repo.contains("/") ||
                    (repo.substringAfter("/").matches(cachedRegexMuseRelay2) &&
                        repo.substringAfter("/") !in listOf(".", "..")))
            if (!repoOk) {
                return false to "连接码不完整：让 Muse 重新发一串配对码文字，粘贴进来再连"
            }
            if (user.isEmpty() && repo.contains("/")) {
                user = repo.substringBefore("/")
            }
            if (token.isEmpty() && store.museRelayToken.isEmpty() &&
                !store.accountConfigured("github")) {
                // 旧码只有仓库+密钥、本机又没填令牌：不赶用户去填令牌，
                // 让 Muse 发带齐信息的新连接码，扫一次就完
                return false to "这串配对码只有仓库和密钥，手机还缺访问仓库的凭据：" +
                    "先去设置→账号用 GitHub 网页登录生成令牌粘贴保存，再回来粘贴配对码；" +
                    "或让 Muse 发带令牌的完整配对码"
            }
            if (token.isNotEmpty() && user.isEmpty()) {
                return false to "连接码不完整：让 Muse 重新发一串配对码文字，粘贴进来再连"
            }
        }
        // 全部校验过才写；密钥/地址/凭据加密存，写完读回核对，不假装配好
        store.museRelaySecret = secret
        if (store.museRelaySecret != secret) {
            return false to "配对信息加密保存失败，稍后再粘贴一次"
        }
        if (endpoint.isNotEmpty()) {
            store.museRelayEndpoint = endpoint
            if (store.museRelayEndpoint != endpoint) {
                return false to "配对信息加密保存失败，稍后再粘贴一次"
            }
        } else {
            // 切回仓库中转：清掉旧中转地址，免得还往旧地址同步
            store.museRelayEndpoint = ""
            store.museRelayRepo = repo
            if (token.isNotEmpty()) {
                store.museRelayToken = token
                store.museRelayUser = user
                if (store.museRelayToken != token) {
                    return false to "配对信息加密保存失败，稍后再粘贴一次"
                }
            }
        }
        store.museRelayQueue = queue
        store.museLinkMode = "cloud"
        store.museRelayLastSync = 0
        store.museRelayStatus = "已配对，待同步"
        return true to "配对完成，同步中…"
    }

    /**
     * 文字配对码解析（同手机不能扫自己屏幕上的图，必须有粘贴入口）：
     * 认三种形状——整段 JSON、夹在说明文字里的 JSON、base64 编码的
     * JSON（可带 AP2PAIR: 前缀）。解析不出返回 null，不猜。
     */
    fun parsePairingText(raw: String): JSONObject? {
        var text = raw.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("AP2PAIR:", ignoreCase = true)) {
            text = text.substring(8).trim()
        }
        // 说明文字里夹 JSON：取第一个 { 到最后一个 }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            try {
                return JSONObject(text.substring(start, end + 1))
            } catch (apErr: Exception) { AppLog.swallowed("MuseRelay", apErr); /* 落到 base64 再试 */ }
        }
        // base64 / base64url 编码的 JSON
        val compact = text.filter { !it.isWhitespace() }
        // java.util.Base64：单测可跑，minSdk 28 够用
        for (decoder in listOf(java.util.Base64.getDecoder(),
                java.util.Base64.getUrlDecoder(),
                java.util.Base64.getMimeDecoder())) {
            try {
                val decoded = String(
                    decoder.decode(compact), Charsets.UTF_8)
                val ds = decoded.indexOf('{')
                val de = decoded.lastIndexOf('}')
                if (ds >= 0 && de > ds) {
                    return JSONObject(decoded.substring(ds, de + 1))
                }
            } catch (apErr: Exception) { AppLog.swallowed("MuseRelay", apErr); /* 换下一种编码 */ }
        }
        return null
    }
    */


    /** 粘贴文字配对码连接：与扫码走同一校验写入，坏码不冲已有配对。 */
    fun applyPairingText(store: Store, raw: String): Pair<Boolean, String> {
        if (raw.isBlank()) {
            return false to "先粘贴 Muse 给的配对码文字，再点连接"
        }
        val o = parsePairingText(raw)
            ?: return false to "这串文字不是配对码：把 Muse 给的整串配对码" +
                "原样粘贴进来，不要只粘一部分"
        return applyPairing(store, o)
    }

    /**
     * 本机生成配对码文字（复制发给 Muse 的方向）：仓库+本机密钥。
     * 手机访问仓库仍需已填 GitHub 令牌（或 Muse 发带令牌的完整码），
     * 界面必须把这句说清，不假装复制完就连好。
     */
    fun pairingText(store: Store, repo: String): String =
        JSONObject()
            .put("app", "AP2")
            .put("v", PROTOCOL_VERSION)
            .put("kind", "muse-connect")
            .put("repo", repo.trim().trim('/').ifBlank { "ap2-muse-relay" })
            .put("secret", ensureSecret(store))
            .toString()

    /**
     * 对话页发给 Muse：进同一任务队列，同步后轮询结果。
     * 带附件（图片/视频/文件）时附件不塞进队列：先加密成单独中转文件
     * ap2-attach-<id>.enc 上传（明文是附件字节的 base64，队列密钥加密，
     * 与队列同一信封格式），队列任务只放附件引用（文件名/类型/大小/
     * 中转文件名/密文 sha256），Muse 取回解密查看。附件没传上去就不
     * 入队，明说失败，不假装发了。后台线程调用；停止只停等待，任务
     * 留在队列，回复后同步回来。
     */
    fun ask(store: Store, text: String,
            isStopped: () -> Boolean,
            onProgress: () -> Unit = {},
            attachment: Attachment? = null): Pair<Boolean, String> {
        if (RestoreGate.isRestoring) {
            return false to RestoreGate.BLOCKED_TEXT
        }
        if (!isPaired(store)) {
            return false to "Muse 还没连接好，先在设备空间粘贴配对码连接一次（同手机不用扫码）"
        }
        if (attachment != null &&
                (attachment.size > MAX_ATTACHMENT_BYTES ||
                    attachment.base64.isEmpty())) {
            return false to "附件「" + attachment.name +
                "」太大了（上限 20MB），拆小一点再发，消息未发送"
        }
        // UUID 防撞：时间戳+4 位随机同毫秒连发能撞号，撞了
        // 回复会对错任务
        val id = java.util.UUID.randomUUID().toString()
        var attachRef: JSONObject? = null
        var fullText = text
        if (attachment != null) {
            val fileName = "ap2-attach-$id.enc"
            val body = encrypt(store.museRelaySecret, attachment.base64)
            val err = uploadFile(store, fileName, body)
            if (err != null) {
                return false to "附件「" + attachment.name +
                    "」没传上去：" + err + "，消息未发送，重新添加附件再发"
            }
            attachRef = JSONObject()
                .put("name", attachment.name)
                .put("mime", attachment.mime)
                .put("size", attachment.size)
                .put("file", fileName)
                .put("sha256", sha256Hex(body))
            // 附件说明放最前：正文超长截断时也不会把附件引用截掉
            fullText = "[附件：「" + attachment.name + "」（" +
                attachment.mime + "，" +
                (attachment.size / 1024).coerceAtLeast(1) +
                "KB）已加密上传中转文件 " + fileName +
                "，取回用队列密钥解密、base64 还原后查看再回复]\n" + text
        }
        val task = JSONObject().put("id", id).put("type", "muse")
            .put("text", fullText.take(8000))
            .put("status", "待 Muse 处理")
            .put("at", System.currentTimeMillis())
        if (attachRef != null) task.put("attachment", attachRef)
        enqueue(store, task)
        onProgress()
        val (ok, msg) = sync(store)
        onProgress()
        if (!ok) return false to msg
        val deadline = System.currentTimeMillis() + 10 * 60_000L
        while (System.currentTimeMillis() < deadline) {
            if (isStopped()) {
                return false to "已停止等待，Muse 回复后会同步回来"
            }
            Thread.sleep(1_000)
            val synced = pullOnly(store)
            onProgress()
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
        return false to "等了 10 分钟 Muse 还没回，任务还在队列，回复后会同步回来"
    }

    /**
     * 只拉不推：等待回复时 1 秒轮询用。任务发送时已同步上传，
     * 等待期间本地无新内容，只下载合并即可，请求减半、不刷提交。
     * 后台线程调用，成功返回 true。
     */
    fun pullOnly(store: Store): Boolean = locked { pullOnlyLocked(store) }

    @Volatile private var lastPullFingerprint: String = ""
    @Volatile private var lastSyncFingerprint: String = ""
    @Volatile private var lastPcFingerprint: String = ""
    internal fun pcFingerprint(): String = lastPcFingerprint
    internal fun setPcFingerprint(v: String) { lastPcFingerprint = v }

    private fun pullOnlyLocked(store: Store): Boolean {
        if (!hasPairing(store)) return false
        val secret = store.museRelaySecret
        return try {
            val remoteText = museTransport(store, QUEUE_FILE).remote
            // 云端队列没变：跳过解密/合并/写盘（以前 1 秒一轮全做，
            // PBKDF2+JSON+SharedPreferences 写盘把电和帧都吃掉）。
            // 本地新任务本来就在本地队列里，不靠这次合并保留。
            val fp = sha256Hex(secret) + ":" +
                sha256Hex(remoteText ?: "")
            store.museRelayLastProbe = System.currentTimeMillis()
            if (fp == lastPullFingerprint) {
                if (System.currentTimeMillis() - store.museRelayLastSync > 30_000) {
                    store.museRelayLastSync = System.currentTimeMillis()
                }
                return true
            }
            val remote = if (remoteText.isNullOrBlank()) JSONArray() else {
                val plain = decrypt(secret, remoteText) ?: return false
                // 解密成功但不是队列数组 = 云端队列已损坏：
                // 当空队列合并会把对方任务全冲掉，宁可不合并
                runCatching { JSONArray(plain) }.getOrNull()
                    ?: return false
            }
            store.saveNodeInbox(merge(store.loadNodeInbox(), remote))
            lastPullFingerprint = fp
            store.museRelayLastSync = System.currentTimeMillis()
            if (store.museRelayStatus != "已同步") {
                store.museRelayStatus = "已同步"
            }
            true
        } catch (e: Exception) { AppLog.swallowed("MuseRelay", e);
            false
        }
    }

    /**
     * 同步一次：上传前先拉最新队列、合并、再写回。Muse 侧刚回传或
     * 别的线程刚上传时 GitHub 会回 409（sha 对不上），这时不报错给用户：
     * 退避后重新拉最新、重新合并（回传结果优先保留）、再上传，
     * 最多试 5 次。合并结果和云端一样就不重复上传，空闲自动同步
     * 不再每 30 秒刷一个提交、也不制造冲突。后台线程调用。
     */
    fun sync(store: Store, fresh: Boolean = false):
            Pair<Boolean, String> =
        locked { syncLocked(store, fresh) }

    /**
     * 回执直推：执行完本地队列已是最新，不再 GET 拉一遍合并，
     * 用缓存 sha 直接 PUT；冲突/失败回退完整 sync 重拉合并。
     * 省一轮拉取（直控五段压缩，2026-12-21）。
     */
    fun pushLocal(store: Store): Pair<Boolean, String> = locked {
        if (!hasPairing(store)) return@locked false to "还没连接 Muse"
        try {
            val t = museTransport(store, QUEUE_FILE, uploadOnly = true)
            val localText = store.loadNodeInbox().toString()
            val sentText = encrypt(store.museRelaySecret, localText)
            val out = t.upload(sentText)
            if (out.error == null) {
                // 指纹按刚推上去的密文记：下一轮拉回同一份
                // 直接命中早退，不再白解密合并一遍
                lastSyncFingerprint = sha256Hex(store.museRelaySecret) +
                    ":" + sha256Hex(sentText) + ":" +
                    sha256Hex(localText)
                lastPullFingerprint = sha256Hex(store.museRelaySecret) +
                    ":" + sha256Hex(sentText)
                store.museRelayLastSync = System.currentTimeMillis()
                true to "回执已直推"
            } else syncLocked(store, fresh = true)
        } catch (_: Exception) {
            syncLocked(store, fresh = true)
        }
    }

    private fun syncLocked(store: Store,
                           fresh: Boolean = false):
            Pair<Boolean, String> {
        if (!hasPairing(store)) {
            return false to "还没连接 Muse：先在设备空间粘贴配对码连接一次"
        }
        val secret = store.museRelaySecret
        var lastErr = "中转同步失败：检查网络后重试，还不行就重新粘贴配对码连接"
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                val transport = museTransport(store, QUEUE_FILE, fresh = fresh)
                val remoteText = transport.remote
                val localNow = store.loadNodeInbox()
                val syncFp = sha256Hex(secret) + ":" +
                    sha256Hex(remoteText ?: "") + ":" +
                    sha256Hex(localNow.toString())
                store.museRelayLastProbe = System.currentTimeMillis()
                if (syncFp == lastSyncFingerprint) {
                    return true to "Muse 已连接，同步完成"
                }
                val remote = if (remoteText.isNullOrBlank()) JSONArray() else {
                    val plain = decrypt(secret, remoteText)
                        ?: return false to
                            "中转队列解不开：配对对不上，重新粘贴配对码连接一次"
                    // 损坏的云端队列不覆盖：当空队列上传会冲掉
                    // Muse 已回传/待处理的内容，明说等修复
                    runCatching { JSONArray(plain) }.getOrNull()
                        ?: return false to
                            "云端中转队列已损坏，未覆盖它；稍后再试，" +
                            "还不行重新粘贴配对码连接"
                }
                val merged = merge(localNow, remote)
                if (!remoteText.isNullOrBlank() &&
                        sameQueue(merged, remote)) {
                    store.saveNodeInbox(merged)
                    lastSyncFingerprint = sha256Hex(secret) + ":" +
                        sha256Hex(remoteText ?: "") + ":" +
                        sha256Hex(store.loadNodeInbox().toString())
                    lastPullFingerprint = sha256Hex(secret) + ":" +
                        sha256Hex(remoteText ?: "")
                    store.museRelayLastSync = System.currentTimeMillis()
                    if (store.museRelayStatus != "已同步") {
                        store.museRelayStatus = "已同步"
                    }
                    return true to "Muse 已连接，同步完成"
                }
                val sentText = encrypt(secret, merged.toString())
                val outcome = transport.upload(sentText)
                if (outcome.error == null) {
                    store.saveNodeInbox(merged)
                    // 指纹记刚上传的密文（云端下一轮拉回的就是
                    // 它），不记上传前的旧 remoteText，否则每
                    // 次上传后下一轮必白解密合并一遍才早退
                    lastSyncFingerprint = sha256Hex(secret) + ":" +
                        sha256Hex(sentText) + ":" +
                        sha256Hex(store.loadNodeInbox().toString())
                    lastPullFingerprint = sha256Hex(secret) + ":" +
                        sha256Hex(sentText)
                    store.museRelayLastSync = System.currentTimeMillis()
                    if (store.museRelayStatus != "已同步") {
                        store.museRelayStatus = "已同步"
                    }
                    return true to "Muse 已连接，同步完成"
                }
                if (!outcome.conflict) return false to outcome.error
                lastErr = "中转队列同时在更新，自动重试几次还没成功，" +
                    "稍后再发一次"
            } catch (_: Exception) {
                lastErr = "中转同步失败：检查网络后重试，" +
                    "还不行就重新粘贴配对码连接"
                if (attempt >= 2) return false to lastErr
            }
            if (attempt < MAX_ATTEMPTS) backoff(attempt)
        }
        return false to lastErr
    }

    internal fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * 入队 put-if-absent：同 id 已在队列就不重复入队
     * （重试/并发发送不产生两条同号任务），返回是否真入队。
     */
    internal fun enqueue(store: Store, task: JSONObject): Boolean =
        locked {
            val id = task.optString("id")
            val arr = store.loadNodeInbox()
            for (i in 0 until arr.length()) {
                if (arr.optJSONObject(i)?.optString("id") == id &&
                    id.isNotEmpty()) {
                    return@locked false
                }
            }
            arr.put(task)
            store.saveNodeInbox(arr)
            true
        }

    private fun taskOf(store: Store, id: String): JSONObject? {
        val arr = store.loadNodeInbox()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            if (t.optString("id") == id) return t
        }
        return null
    }

    /** 任务是否已有终局回传：返回任务本身，未回传返回 null。 */
    private fun finishedTask(store: Store, id: String): JSONObject? {
        val t = taskOf(store, id) ?: return null
        val done = TaskRecovery.isTerminal(
            t.optString("status")) ||
            t.optString("result").isNotEmpty() ||
            !t.optJSONObject("resultFile")?.optString("content").isNullOrEmpty()
        return if (done) t else null
    }

    private fun taskFailed(t: JSONObject): Boolean =
        t.optString("status") == "执行失败" ||
            t.optString("result").startsWith("失败")

    /**
     * 备份走中转队列：加密备份包作为中转文件上传，再发 backup-store 任务
     * 请 Muse 保存并回确认。等到确认才算备份成功；超时明说已发队列、
     * 旧备份还在，不假装成功。后台线程调用。
     */
    fun storeBackupFile(store: Store, envelope: String): Pair<Boolean, String> {
        if (!hasPairing(store)) {
            return false to "还没连接 Muse：先粘贴配对码连接一次，再一键备份"
        }
        return try {
            val err = uploadFile(store, BACKUP_FILE, envelope)
            if (err != null) return false to err + "，未备份，旧备份还在"
            val id = "backup-" + java.util.UUID.randomUUID()
            enqueue(store, JSONObject()
                .put("id", id).put("type", "backup-store")
                .put("text", "保存 Aperio 加密备份包：中转文件 " + BACKUP_FILE +
                    " 是备份密码加密的密文，原样保存覆盖旧备份，不要改内容；" +
                    "保存好把 status 改为已回传并在 result 写明已保存，" +
                    "失败把 status 改为执行失败并在 result 写原因")
                .put("status", "待 Muse 处理")
                .put("at", System.currentTimeMillis())
                .put("file", JSONObject()
                    .put("name", BACKUP_FILE)
                    .put("sha256", sha256Hex(envelope))
                    .put("size", envelope.toByteArray(Charsets.UTF_8).size)))
            val (synced, syncMsg) = sync(store)
            if (!synced) {
                return false to "备份包已上传中转，但任务没同步成功：" +
                    syncMsg + "，旧备份还在"
            }
            val deadline = System.currentTimeMillis() + 90_000L
            while (System.currentTimeMillis() < deadline) {
                finishedTask(store, id)?.let { t ->
                    return if (taskFailed(t)) {
                        false to "Muse 保存备份失败：" +
                            t.optString("result").ifBlank { "原因不明" } +
                            "，旧备份还在"
                    } else {
                        true to "已一键备份到 Muse 中转（Muse 已确认保存，覆盖旧备份）"
                    }
                }
                Thread.sleep(3_000)
                sync(store)
            }
            false to "备份包已发到 Muse 中转队列，等 Muse 确认保存；" +
                "确认前旧备份还在，稍后再看备份状态"
        } catch (e: Exception) { AppLog.swallowed("MuseRelay", e);
            false to "备份失败：中转连不上，检查网络后重试，旧备份还在"
        }
    }

    /**
     * 恢复走中转队列：发 backup-restore 任务，Muse 把最近的加密备份包
     * 原样写回任务指定的回传文件（或 resultFile.content 内联回传）并回确认，
     * 这里取回密文，解密在本地做。后台线程调用，最多等 5 分钟。
     */
    fun fetchBackupFile(store: Store): Pair<String?, String> {
        if (!hasPairing(store)) {
            return null to "还没连接 Muse：先粘贴配对码连接一次，再一键恢复"
        }
        return try {
            val id = "restore-" + java.util.UUID.randomUUID()
            val returnFile = "ap2-backup-return-" +
                java.util.UUID.randomUUID() + ".json"
            enqueue(store, JSONObject()
                .put("id", id).put("type", "backup-restore")
                .put("text", "回传 Aperio 加密备份包：把最近保存的备份包原样写到" +
                    "中转文件 " + returnFile + "（不要改内容），写好把 status" +
                    "改为已回传并在 result 写明已回传；没有备份就把 status" +
                    "改为执行失败并在 result 写明还没有备份")
                .put("status", "待 Muse 处理")
                .put("at", System.currentTimeMillis())
                .put("file", JSONObject().put("name", returnFile)))
            val (synced, syncMsg) = sync(store)
            if (!synced) {
                return null to "恢复请求没同步成功：" + syncMsg + "，未恢复"
            }
            val deadline = System.currentTimeMillis() + 5 * 60_000L
            while (System.currentTimeMillis() < deadline) {
                finishedTask(store, id)?.let { t ->
                    if (taskFailed(t)) {
                        return null to "Muse 回传备份失败：" +
                            t.optString("result").ifBlank { "原因不明" } +
                            "，未恢复"
                    }
                    val inline = t.optJSONObject("resultFile")
                        ?.optString("content").orEmpty()
                        .ifBlank {
                            t.optJSONObject("file")
                                ?.optString("content").orEmpty()
                        }
                    val envelope = if (inline.isNotBlank()) inline else {
                        val name = t.optJSONObject("resultFile")
                            ?.optString("name").orEmpty()
                            .ifBlank { returnFile }
                        locked { museTransport(store, name).remote }.orEmpty()
                    }
                    if (envelope.isBlank()) {
                        return null to "Muse 已确认，但备份文件没回传到，未恢复；稍后再试"
                    }
                    val wantSha = t.optJSONObject("resultFile")
                        ?.optString("sha256").orEmpty()
                    if (wantSha.isNotEmpty() &&
                        wantSha != sha256Hex(envelope)) {
                        return null to "回传的备份包校验对不上，未恢复；再恢复一次"
                    }
                    return envelope to "已从 Muse 中转取回备份包"
                }
                Thread.sleep(3_000)
                sync(store)
            }
            null to "恢复请求已发到 Muse 中转队列，等 Muse 回传备份包；" +
                "稍后再点恢复，未恢复"
        } catch (e: Exception) { AppLog.swallowed("MuseRelay", e);
            null to "恢复失败：中转连不上，检查网络后重试，未恢复"
        }
    }

    /** Muse 中转文件通道：扫码带回的地址优先，其次仓库中转（扫码凭据/已填令牌）。 */
    private fun museTransport(store: Store, fileName: String,
                              fresh: Boolean = false,
                              uploadOnly: Boolean = false): Transport =
        if (HostGuard.isHttpsUrl(store.museRelayEndpoint)) {
            endpointTransport(store, fileName, fresh, uploadOnly)
        } else {
            githubTransport(store, fileName, useScannedCreds = true,
                fresh = fresh, uploadOnly = uploadOnly)
        }

    /**
     * 电脑中转文件通道：仍走用户自己填的 GitHub 账号/仓库（电脑端程序在那边
     * 轮询），与 Muse 扫码连接互不影响。已填令牌保留可用就是指这条兜底。
     */
    internal fun transport(store: Store, fileName: String): Transport =
        githubTransport(store, fileName, useScannedCreds = false)

    /**
     * 中转地址通道：GET 取文件（404/空 = 还没有），PUT 写文件覆盖。
     * 地址本身是连接码带回的访问凭据；队列加密密钥不随请求发出。
     */
    private fun endpointTransport(store: Store, fileName: String,
                                  fresh: Boolean = false,
                                  uploadOnly: Boolean = false): Transport {
        val base = store.museRelayEndpoint.trim()
        val sep = if (base.contains("?")) "&" else "?"
        val url = base + sep + "file=" + URLEncoder.encode(fileName, "UTF-8")
        fun req(): Request.Builder {
            val b = Request.Builder().url(url)
                .header("Accept", "text/plain")
                // 协议版本头：旧中转不认此头直接忽略，不影响旧版
                .header("X-AP2-Proto", PROTOCOL_VERSION.toString())
            if (store.museRelayQueue.isNotBlank()) {
                b.header("X-AP2-Queue", store.museRelayQueue)
            }
            return b
        }
        val cacheKey = "ep:" + sha256Hex(url + "|" +
            store.museRelayQueue)
        val cached = remoteCache[cacheKey]
        var unchanged = false
        // fresh=热档防缓存：不带条件头直拉，防中间缓存回旧队列
        val remote = if (uploadOnly) cached?.body else http.newCall(
            (if (fresh) req() else conditionalHeaders(req(), cached))
                .get().build()
        ).execute().use { r ->
            when {
                r.code == 304 && cached != null -> {
                    unchanged = true; cached.body
                }
                r.isSuccessful -> {
                    val body = SharedHttp.limited(
                        r, 48L * 1024 * 1024)
                        ?.takeIf { it.isNotBlank() }
                    remoteCache[cacheKey] = CachedRemote(
                        r.header("ETag"), r.header("Last-Modified"),
                        body, null)
                    body
                }
                r.code == 404 -> {
                    remoteCache.remove(cacheKey); null
                }
                else -> throw IllegalStateException("http")
            }
        }
        return Transport(remote, unchanged = unchanged,
            upload = { body ->
            val put = http.newCall(
                req().put(body.toRequestBody(
                    "text/plain; charset=utf-8".toMediaType())).build()
            ).execute()
            put.use {
                when {
                    it.isSuccessful -> {
                        // 上传后缓存换成刚写的正文并丢旧 ETag：
                        // 不换的话下一次直推/条件请求拿旧缓存
                        // 对照，轻则白拉整包、重则误判未变
                        remoteCache[cacheKey] = CachedRemote(
                            null, null, body, null)
                        UploadOutcome(null)
                    }
                    it.code == 409 || it.code == 412 ->
                        UploadOutcome("冲突", conflict = true)
                    else -> UploadOutcome("Muse 中转上传失败（" + it.code +
                        "），重新粘贴配对码连接一次再试")
                }
            }
        })
    }

    private fun githubTransport(
        store: Store, fileName: String, useScannedCreds: Boolean,
        fresh: Boolean = false, uploadOnly: Boolean = false
    ): Transport {
        // Muse 通道优先用扫码带回的凭据；没有才用用户已填令牌兜底
        val scannedToken = if (useScannedCreds) store.museRelayToken else ""
        val user = if (scannedToken.isNotEmpty()) store.museRelayUser
            else store.accountId("github")
        val token = scannedToken.ifEmpty { store.accountSecret("github") }
        val repoRaw = store.museRelayRepo.trim().trim('/')
        val repo = when {
            repoRaw.contains("/") -> repoRaw
            user.isNotEmpty() && repoRaw.isNotEmpty() -> user + "/" + repoRaw
            else -> ""
        }
        if (token.isEmpty() || repo.isEmpty()) {
            throw IllegalStateException("no transport")
        }
        val url = "https://api.github.com/repos/" + repo + "/contents/" +
            fileName
        // 带令牌发送统一过 https+host 精确闸门
        if (!HostGuard.requireHttpsForKey(url, token) ||
            !HostGuard.hostMatches(url, "api.github.com")) {
            throw IllegalStateException("no transport")
        }
        fun req() = Request.Builder().url(url)
            .header("Authorization", "Bearer " + token)
            .header("Accept", "application/vnd.github+json")
        val cacheKey = "gh:" + repo + "/" + fileName
        val cached = remoteCache[cacheKey]
        var sha: String? = cached?.sha
        var unchanged = false
        // 上传成功后把新 sha/正文写回缓存：不写的话缓存 sha
        // 停在上传前，紧接着的第二次回执直推必拿旧 sha 撞
        // 409/422 回退完整同步，五段压缩对连续指令失效
        // （核查 2026-12-21）。PUT 响应带 content.sha；
        // 抽不到就清缓存，下轮全量拉，不拿旧 sha 硬推。
        fun recordUpload(body: String, resp: okhttp3.Response) {
            val newSha = runCatching {
                JSONObject(SharedHttp.limited(
                    resp, 1024L * 1024) ?: "{}")
                    .optJSONObject("content")
                    ?.optString("sha")?.ifEmpty { null }
            }.getOrNull()
            if (newSha != null) {
                sha = newSha
                remoteCache[cacheKey] = CachedRemote(
                    null, null, body, newSha)
            } else {
                remoteCache.remove(cacheKey)
            }
        }
        if (uploadOnly) {
            // 回执直推：跳过 GET，用缓存 sha 直接 PUT（见 pushLocal）
            return Transport(cached?.body, upload = { body ->
                val payloadObj = JSONObject()
                    .put("message", "Aperio relay")
                    .put("content", Base64.encodeToString(
                        body.toByteArray(Charsets.UTF_8),
                        Base64.NO_WRAP))
                sha?.let { payloadObj.put("sha", it) }
                val put = http.newCall(req()
                    .put(payloadObj.toString().toRequestBody(
                        "application/json".toMediaType()))
                    .build()).execute()
                put.use {
                    when {
                        it.isSuccessful -> {
                            recordUpload(body, it)
                            UploadOutcome(null)
                        }
                        it.code == 409 || it.code == 422 ->
                            UploadOutcome("冲突", conflict = true)
                        else -> UploadOutcome("上传失败（" +
                            it.code + "）")
                    }
                }
            })
        }
        val get = http.newCall(
            (if (fresh) req() else conditionalHeaders(req(), cached))
                .build()).execute()
        val remote = get.use {
            when {
                it.code == 304 && cached != null -> {
                    unchanged = true; cached.body
                }
                it.isSuccessful -> {
                    val o = JSONObject(SharedHttp.limited(it, 48L * 1024 * 1024) ?: "{}")
                    val remote0 = run {
                    sha = o.optString("sha").ifEmpty { null }
                    val content = o.optString("content")
                        .replace("\n", "")
                    if (content.isEmpty()) {
                        // 文件超过 1MB 时普通接口不给内容，改原始内容接口取
                        val raw = http.newCall(
                            req().header("Accept",
                                "application/vnd.github.raw+json")
                                .get().build()
                        ).execute().use { r ->
                            if (r.isSuccessful) SharedHttp.limited(r, 48L * 1024 * 1024) else null
                        }
                        raw?.takeIf { text -> text.isNotBlank() }
                    } else String(
                        Base64.decode(content, Base64.DEFAULT),
                        Charsets.UTF_8) }
                    remoteCache[cacheKey] = CachedRemote(
                        it.header("ETag"),
                        it.header("Last-Modified"), remote0, sha)
                    remote0
                }
                it.code == 404 -> {
                    remoteCache.remove(cacheKey); null
                }
                else -> throw IllegalStateException("http")
            }
        }
        return Transport(remote, unchanged = unchanged,
            upload = { body ->
            val payloadObj = JSONObject()
                .put("message", "Aperio relay")
                .put("content", Base64.encodeToString(
                    body.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            sha?.let { payloadObj.put("sha", it) }
            val payload = payloadObj.toString()
            val put = http.newCall(req()
                .put(payload.toRequestBody("application/json".toMediaType()))
                .build()).execute()
            put.use {
                when {
                    it.isSuccessful -> {
                        recordUpload(body, it)
                        UploadOutcome(null)
                    }
                    // 409/422：对方刚写过、sha 过期，重拉合并重试，
                    // 不再误报成令牌权限问题
                    it.code == 409 || it.code == 422 ->
                        UploadOutcome("冲突", conflict = true)
                    scannedToken.isNotEmpty() ->
                        UploadOutcome("Muse 中转上传失败（" + it.code +
                            "），重新粘贴配对码连接一次再试")
                    else -> UploadOutcome("GitHub 上传失败（" + it.code +
                        "），检查已填令牌权限和仓库名")
                }
            }
        })
    }
}
