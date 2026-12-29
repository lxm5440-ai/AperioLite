package com.xlm.aperiolite.core

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 局域网通道 HMAC 签名防重放（roadmap 阶段 2，纯逻辑无 Android 依赖）。
 *
 * 背景：NodeServer/DeviceLink/PC 局域网是明文 HTTP，以前每请求把
 * 连接码/设备令牌原文放请求头，同 WiFi 抓包一次就能冒充重放。
 * 现在新客户端只发签名不发秘密原文：
 * - 密钥由配对秘密派生：PBKDF2-HMAC-SHA256 12 万轮（旧连接码
 *   只有 8 位数字，裸 HMAC 抓一次就能离线爆破；12 万轮把爆破
 *   成本拉到不可行，派生结果缓存，正常请求不重复付这个成本）。
 *   新生成的连接码 16 位字母数字（见 newPairCode），旧 8 位码
 *   不强制失效、界面提示轮换，免得电脑端没同步就连不上。
 * - 签名覆盖 模式+方法+原始路径(含查询)+时间戳+nonce+正文哈希，
 *   改任何一处（命令、确认标记在正文里、文件名在查询里）都验不过。
 * - 时间窗 ±5 分钟，nonce 在窗内只许用一次（防重放缓存，
 *   验签通过后才记，未授权请求占不了缓存也烧不掉真 nonce）。
 * - 比较全走常量时间（MessageDigest.isEqual）。
 * - 响应也签名（绑定请求 nonce+状态码+正文哈希），中间人伪造
 *   「执行成功」回执验不过；文件下载正文哈希进响应签名。
 *
 * 秘密材料按模式：
 * - pair：长期连接码原文（手机/电脑两端都存有）。
 * - device：设备令牌的域分隔哈希 hex。主机端只存哈希不存令牌，
 *   客户端由令牌算同一哈希，两边材料一致；令牌原文不上网。
 *   旧配对主机存的是裸 sha256 哈希，客户端额外带一份 alt 签名
 *   （材料=裸哈希）兼容，主机按存的算法选一份验。
 * - invite：临时邀请码（配对请求正文不再带邀请码原文）。
 *
 * 兼容策略（明确降级，不假装安全）：明文兼容默认关
 * （Store.allowLegacyPlaintext，用户在设备空间显式开才接受旧
 * 客户端的明文连接码/令牌/邀请码），开着时回包头
 * X-AP2-Auth: legacy-plaintext 明标降级并记日志；新客户端
 * 永不自动降级发原文，签名失败就
 * 明说失败/换路线，防中间人逼降级偷码。明文 HTTP 本身不加密：
 * 正文内容同网仍可见，签名只保真实性+防重放，不保保密性。
 */
object LanAuth {
    const val VERSION = "1"
    const val MODE_PAIR = "pair"
    const val MODE_DEVICE = "device"
    const val MODE_INVITE = "invite"
    val MODES = setOf(MODE_PAIR, MODE_DEVICE, MODE_INVITE)

    const val H_VERSION = "X-AP2-Auth-Version"
    const val H_MODE = "X-AP2-Auth-Mode"
    const val H_TIMESTAMP = "X-AP2-Timestamp"
    const val H_NONCE = "X-AP2-Nonce"
    const val H_BODY_SHA256 = "X-AP2-Body-SHA256"
    const val H_SIGNATURE = "X-AP2-Signature"
    const val H_SIGNATURE_ALT = "X-AP2-Signature-Alt"
    const val H_AUTH = "X-AP2-Auth"
    const val H_RESPONSE_SIGNATURE = "X-AP2-Response-Signature"
    const val AUTH_HMAC = "hmac-v1"
    const val AUTH_LEGACY = "legacy-plaintext"
    const val AUTH_NONE = "none"

    /** 新连接码长度：16 位 × 32 字符集 ≈ 80 bit，扫码带过去不用手打。 */
    const val PAIR_CODE_LENGTH = PcProtocol.PAIR_CODE_LENGTH
    // 去掉 0/O/1/I 等易混字符，手填兜底也不容易抄错
    private const val PAIR_CODE_ALPHABET =
        "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    /** 生成新长期连接码（手机自动生成/轮换、电脑端同算法）。 */
    fun newPairCode(): String {
        val rnd = SecureRandom()
        return buildString(PAIR_CODE_LENGTH) {
            repeat(PAIR_CODE_LENGTH) {
                append(PAIR_CODE_ALPHABET[
                    rnd.nextInt(PAIR_CODE_ALPHABET.length)])
            }
        }
    }

    /** 弱连接码判定：太短或纯数字短码，界面提示轮换（不强制失效）。 */
    fun isWeakPairCode(code: String): Boolean {
        val c = code.trim()
        return c.length < 12 ||
            (c.length <= 8 && c.all { it.isDigit() })
    }

    // 签名窗/派生轮数与电脑端同协议，数值唯一真源 pc/protocol.json
    const val WINDOW_MS = PcProtocol.LAN_AUTH_WINDOW_MS
    const val ITERATIONS = PcProtocol.LAN_AUTH_ITERATIONS
    // 主机验设备签名要逐台候选派生，缓存留够设备数不反复付 PBKDF2
    private const val MAX_CACHED_KEYS = 32
    private val HEX = "0123456789abcdef".toCharArray()
    private val NONCE_RE = Regex("[A-Za-z0-9_-]{16,64}")
    private val HEX64_RE = Regex("[0-9a-fA-F]{64}")
    private val TS_RE = Regex("[0-9]{1,16}")
    private val METHOD_RE = Regex("[A-Z]{1,16}")

    enum class Fail { NONE, BAD_FORMAT, STALE, BAD_SIGNATURE, REPLAY, CACHE_FULL }

    /** 服务端候选秘密：id 进 nonce 作用域；alt=true 时比对 alt 签名。 */
    class Candidate(val id: String, val secret: String, val alt: Boolean = false) {
        override fun toString(): String =
            "Candidate(id=" + id + ", alt=" + alt + ", secret=<redacted>)"
    }

    /** 验签通过的身份；secret 留给响应签名，toString 不带原文。 */
    class Verified(
        val candidateId: String, val secret: String,
        val mode: String, val nonce: String
    ) {
        override fun toString(): String =
            "Verified(id=" + candidateId + ", mode=" + mode +
                ", secret=<redacted>)"
    }

    /**
     * nonce 防重放缓存：条目活到 时间戳+时间窗（未来时间戳的
     * 条目最长活 2 个窗），过期清理；满了先清过期、还满就拒
     * 新请求（fail-closed，不挤掉未过期条目给重放开门）。
     */
    class NonceCache(val maxEntries: Int = 4096) {
        private val seen = HashMap<String, Long>() // key -> 过期时刻

        /** 返回 true=首次见到已记录；false=重放或缓存满。 */
        @Synchronized
        fun checkAndRecord(
            scope: String, nonce: String, tsMs: Long, nowMs: Long
        ): Boolean {
            val it = seen.entries.iterator()
            while (it.hasNext()) {
                if (nowMs > it.next().value) it.remove()
            }
            val key = scope + "\n" + nonce
            if (seen.containsKey(key)) return false
            if (seen.size >= maxEntries) return false
            seen[key] = tsMs + WINDOW_MS
            return true
        }

        @Synchronized fun size(): Int = seen.size

        @Synchronized fun clear() = seen.clear()
    }

    /** 手机节点服务端共用一份（PC 端 python 有自己的一份）。 */
    val serverNonceCache = NonceCache()

    fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v shr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    fun sha256Hex(bytes: ByteArray): String =
        toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun bodySha256Hex(body: ByteArray): String = sha256Hex(body)

    /** 流式正文哈希（上传/下载文件不整包进内存）。 */
    class BodyDigest {
        private val md = MessageDigest.getInstance("SHA-256")
        fun update(buf: ByteArray, off: Int, len: Int) =
            md.update(buf, off, len)
        fun hex(): String = toHex(md.digest())
    }

    /**
     * PBKDF2-HMAC-SHA256 手写一版（输出 32 字节=一个块）：
     * 密码按 UTF-8 字节走，和 python hashlib.pbkdf2_hmac 对齐，
     * 不受各平台 PBEKeySpec 字符编码差异影响（连接码可含中文）。
     */
    fun pbkdf2(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        require(password.isNotEmpty()) { "秘密为空不能派生密钥" }
        require(iterations > 0) { "迭代轮数不对" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        mac.update(salt)
        var u = mac.doFinal(byteArrayOf(0, 0, 0, 1)) // INT32BE(1)
        val t = u.copyOf()
        repeat(iterations - 1) {
            u = mac.doFinal(u)
            for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
        }
        return t
    }

    // 派生键缓存：键是秘密的指纹不是原文，最多留 8 份，
    // 换码/换设备自动是新指纹，不会拿旧键验新请求。
    private val keyCache = object :
        LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, ByteArray>
        ): Boolean = size > MAX_CACHED_KEYS
    }

    fun deriveKey(secret: String, mode: String): ByteArray {
        require(secret.isNotEmpty()) { "秘密为空不能派生密钥" }
        require(mode in MODES) { "签名模式不对" }
        val cacheId = sha256Hex((mode + "\n" + secret)
            .toByteArray(Charsets.UTF_8))
        synchronized(keyCache) {
            keyCache[cacheId]?.let { return it.copyOf() }
        }
        val key = pbkdf2(secret.toByteArray(Charsets.UTF_8),
            ("AP2-LAN-v1\n" + mode).toByteArray(Charsets.UTF_8),
            ITERATIONS)
        synchronized(keyCache) { keyCache[cacheId] = key.copyOf() }
        return key
    }

    fun canonical(
        mode: String, method: String, rawPath: String,
        tsMs: Long, nonce: String, bodySha256Hex: String
    ): String = listOf("AP2-LAN-v1", mode, method, rawPath,
        tsMs.toString(), nonce, bodySha256Hex.lowercase())
        .joinToString("\n")

    private fun hmacHex(key: ByteArray, text: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return toHex(mac.doFinal(text.toByteArray(Charsets.UTF_8)))
    }

    fun sign(
        secret: String, mode: String, method: String, rawPath: String,
        tsMs: Long, nonce: String, bodySha256Hex: String
    ): String = hmacHex(deriveKey(secret, mode),
        canonical(mode, method, rawPath, tsMs, nonce, bodySha256Hex))

    fun newNonce(): String {
        val b = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return toHex(b)
    }

    /**
     * 客户端签名头全套。altSecret 只设备模式用（旧哈希兼容），
     * 其余模式传 null。返回值不含秘密原文。
     */
    fun headers(
        secret: String, mode: String, method: String, rawPath: String,
        bodySha256Hex: String,
        nowMs: Long = System.currentTimeMillis(),
        nonce: String = newNonce(),
        altSecret: String? = null
    ): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map[H_VERSION] = VERSION
        map[H_MODE] = mode
        map[H_TIMESTAMP] = nowMs.toString()
        map[H_NONCE] = nonce
        map[H_BODY_SHA256] = bodySha256Hex.lowercase()
        map[H_SIGNATURE] = sign(secret, mode, method, rawPath,
            nowMs, nonce, bodySha256Hex)
        if (!altSecret.isNullOrEmpty()) {
            map[H_SIGNATURE_ALT] = sign(altSecret, mode, method,
                rawPath, nowMs, nonce, bodySha256Hex)
        }
        return map
    }

    private fun constEqHex(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.lowercase().toByteArray(Charsets.UTF_8),
            b.lowercase().toByteArray(Charsets.UTF_8))

    /** 正文实际哈希与签名里声明的哈希常量时间比对。 */
    fun bodyHashMatches(claimedHex: String, actualHex: String): Boolean =
        HEX64_RE.matches(claimedHex) && constEqHex(claimedHex, actualHex)

    /**
     * 服务端验签：先查形状/时间窗，再逐个候选常量时间比对
     * （不提前退出，不泄露哪台设备对上了），全过才记 nonce。
     * 正文哈希用请求头声明值验签，收完正文后调用方必须再用
     * [bodyHashMatches] 核对实际哈希，防声明与实发不一致。
     */
    fun verify(
        candidates: List<Candidate>, mode: String, method: String,
        rawPath: String, version: String, timestampRaw: String,
        nonce: String, bodySha256Hex: String, signature: String,
        altSignature: String, nowMs: Long,
        cache: NonceCache = serverNonceCache
    ): Pair<Verified?, Fail> {
        if (version != VERSION || mode !in MODES ||
            !METHOD_RE.matches(method) ||
            !rawPath.startsWith("/") ||
            rawPath.any { it.code <= 32 || it.code == 127 } ||
            !TS_RE.matches(timestampRaw) ||
            !NONCE_RE.matches(nonce) ||
            !HEX64_RE.matches(bodySha256Hex) ||
            !HEX64_RE.matches(signature) ||
            (altSignature.isNotEmpty() && !HEX64_RE.matches(altSignature))
        ) return null to Fail.BAD_FORMAT
        val tsMs = timestampRaw.toLongOrNull()
            ?: return null to Fail.BAD_FORMAT
        if (kotlin.math.abs(nowMs - tsMs) > WINDOW_MS)
            return null to Fail.STALE
        var matched: Candidate? = null
        for (c in candidates) {
            if (c.secret.isEmpty()) continue
            val given = if (c.alt) altSignature else signature
            val expected = sign(c.secret, mode, method, rawPath,
                tsMs, nonce, bodySha256Hex)
            // alt 签名没带时 given 为空，照样算完期望值再比，
            // 候选个数/算法不从时序里漏
            if (given.isNotEmpty() && constEqHex(expected, given) &&
                matched == null) matched = c
        }
        val hit = matched ?: return null to Fail.BAD_SIGNATURE
        if (!cache.checkAndRecord(mode + "\n" + hit.id, nonce, tsMs, nowMs)) {
            // 缓存满和真重放对调用方同为拒绝，区分只为日志/文案
            return null to if (cache.size() >= cache.maxEntries) Fail.CACHE_FULL
                else Fail.REPLAY
        }
        return Verified(hit.id, hit.secret, mode, nonce) to Fail.NONE
    }

    fun responseCanonical(
        mode: String, method: String, rawPath: String,
        requestNonce: String, status: Int, bodySha256Hex: String
    ): String = listOf("AP2-LAN-v1-resp", mode, method, rawPath,
        requestNonce, status.toString(), bodySha256Hex.lowercase())
        .joinToString("\n")

    fun signResponse(
        secret: String, mode: String, method: String, rawPath: String,
        requestNonce: String, status: Int, bodySha256Hex: String
    ): String = hmacHex(deriveKey(secret, mode),
        responseCanonical(mode, method, rawPath, requestNonce,
            status, bodySha256Hex))

    fun verifyResponse(
        secret: String, mode: String, method: String, rawPath: String,
        requestNonce: String, status: Int, bodySha256Hex: String,
        signature: String
    ): Boolean {
        if (!HEX64_RE.matches(signature) ||
            !HEX64_RE.matches(bodySha256Hex)) return false
        val expected = signResponse(secret, mode, method, rawPath,
            requestNonce, status, bodySha256Hex)
        return constEqHex(expected, signature)
    }
}
