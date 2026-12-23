package com.xlm.aperiolite.data

import java.net.URI

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexHostGuard1 by lazy { Regex("^ark\\.[a-z0-9-]+\\.volces\\.com$") }
private val cachedRegexHostGuard2 by lazy { Regex(
                "^(::ffff:|0:0:0:0:0:ffff:)([0-9a-f]{1,4}):([0-9a-f]{1,4})$") }
private val cachedRegexHostGuard3 by lazy { Regex(
                "^64:ff9b::([0-9a-f]{1,4}):([0-9a-f]{1,4})$") }

/**
 * 带密钥发送的统一闸门 + 供应商 host 精确匹配。
 *
 * 以前各处判断供应商用子串包含（"bigmodel.cn" in baseUrl）：
 * 地址填成 https://evil.example/bigmodel.cn 或
 * https://open.bigmodel.cn.evil.example 都能冒充智谱，
 * 密钥会被当成智谱密钥发过去、生成路由/思考参数也按错家走。
 * 现在只认解析出的 host 与已知供应商 host 精确相等
 * （大小写不敏感、尾点去掉），路径/查询里出现域名不算。
 *
 * [requireHttpsForKey]：只要要带密钥/令牌发请求，地址必须是
 * https 且有主机名、不带 userInfo（https://a@b 这种混淆形状
 * 拒）。密钥为空不拦（无密钥的公开请求照常）。不设回环例外：
 * 本地 http 接口要带密钥也拒，密钥不明文出门；本地无密钥
 * 接口（密钥留空）不受影响。
 */
object HostGuard {

    /** 解析 host（小写、去尾点）；解析不出返回空串。 */
    fun hostOf(url: String): String {
        val raw = url.trim()
        if (raw.isEmpty()) return ""
        val uri = runCatching { URI(raw) }.getOrNull() ?: return ""
        // 没写 scheme 时 URI 把整串当路径，host 为空；补 https 再解析
        val host = uri.host ?: runCatching {
            URI("https://" + raw).host
        }.getOrNull() ?: return ""
        return host.lowercase().trimEnd('.')
    }

    /** host 与名单里任一精确相等才算这家供应商。 */
    fun hostMatches(url: String, vararg hosts: String): Boolean {
        val h = hostOf(url)
        return h.isNotEmpty() && hosts.any { h == it.lowercase() }
    }

    // 已知供应商 host（精确名单，加新供应商往这里加，不用子串）
    fun isZhipu(url: String): Boolean =
        hostMatches(url, "open.bigmodel.cn", "bigmodel.cn")

    fun isOpenAi(url: String): Boolean =
        hostMatches(url, "api.openai.com")

    fun isSiliconFlow(url: String): Boolean =
        hostMatches(url, "api.siliconflow.cn", "api.siliconflow.com")

    fun isGemini(url: String): Boolean =
        hostMatches(url, "generativelanguage.googleapis.com")

    fun isAnthropic(url: String): Boolean =
        hostMatches(url, "api.anthropic.com")

    fun isScaleDown(url: String): Boolean =
        hostMatches(url, "api.scaledown.ai")

    fun isAmd(url: String): Boolean =
        hostMatches(url, "developer.amd.com.cn")

    /** Inferaft 备线（免费额度，见 ModelPresets 预设说明）。 */
    fun isInferaft(url: String): Boolean =
        hostMatches(url, "inferaft.com")

    fun isDeepSeek(url: String): Boolean =
        hostMatches(url, "api.deepseek.com")

    /** 火山方舟：ark.<区域>.volces.com 形状精确匹配，不认子串。 */
    fun isArk(url: String): Boolean =
        cachedRegexHostGuard1.matches(hostOf(url))

    /** 地址本身是不是可带密钥的 https（有 host、无 userInfo）。 */
    fun isHttpsUrl(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull()
            ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrBlank() && uri.userInfo == null
    }

    /**
     * 带密钥发送前统一查：密钥非空时地址必须 https，
     * 否则返回 false，调用方明说「密钥未发送」不发请求。
     */
    fun requireHttpsForKey(url: String, key: String): Boolean =
        key.isBlank() || isHttpsUrl(url)

    /** 被 [requireHttpsForKey] 拦下时给用户看的明说。 */
    const val KEY_NOT_SENT_TEXT =
        "接口地址不是 https，密钥未发送；把地址改成 https 再试"

    /**
     * 主机字面量是不是本机/内网/链路本地（SSRF 私网闸门）。
     * 覆盖常规点分十进制之外的写法：单整数（2130706433）、
     * 十六进制（0x7f000001）、八进制段（0177.0.0.1）、
     * localhost 尾点、.local/.lan/.home/.internal、IPv6
     * 回环/链路本地/唯一本地/IPv4 映射。只看字面量，
     * 域名解析到私网由 [resolvesToPrivate] 另查。
     */
    fun isPrivateOrLocalHost(rawHost: String): Boolean {
        val h = rawHost.trim().lowercase().trim('[', ']')
            .trimEnd('.')
        if (h.isEmpty()) return true
        if (h == "localhost" || h.endsWith(".localhost") ||
            h.endsWith(".local") || h.endsWith(".lan") ||
            h.endsWith(".home") || h.endsWith(".internal") ||
            h.endsWith(".intranet") || h.endsWith(".corp"))
            return true
        if (h.contains(':')) {
            // IPv4 映射 ::ffff:a.b.c.d 按内嵌 IPv4 判；
            // 十六进制形 ::ffff:7f00:1 同样是映射，不能漏
            val mapped = h.substringAfterLast(':')
            if (h.startsWith("::ffff:") && mapped.contains('.'))
                return isPrivateOrLocalHost(mapped)
            val mappedHex = cachedRegexHostGuard2
                .find(h)
            if (mappedHex != null) {
                val hi = mappedHex.groupValues[2].toInt(16)
                val lo = mappedHex.groupValues[3].toInt(16)
                return isPrivateOrLocalHost(
                    "${hi shr 8}.${hi and 0xff}.${lo shr 8}.${lo and 0xff}")
            }
            // NAT64 64:ff9b::/96 内嵌 IPv4，内嵌私网同样拦
            val nat64 = cachedRegexHostGuard3.find(h)
            if (nat64 != null) {
                val hi = nat64.groupValues[1].toInt(16)
                val lo = nat64.groupValues[2].toInt(16)
                return isPrivateOrLocalHost(
                    "${hi shr 8}.${hi and 0xff}.${lo shr 8}.${lo and 0xff}")
            }
            if (h == "::" || h == "::1") return true
            val first = h.substringBefore(':')
                .toIntOrNull(16) ?: return false
            // fe80::/10 链路本地、fc00::/7 唯一本地、ff00::/8 组播
            return first in 0xfe80..0xfebf || first in 0xfc00..0xfdff ||
                first in 0xff00..0xffff
        }
        val v4 = parseIpv4Loose(h) ?: return false
        val a = (v4 ushr 24).toInt(); val b = (v4 ushr 16).toInt() and 0xff
        return a == 0 || a == 10 || a == 127 ||
            (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
            (a == 169 && b == 254) || (a == 100 && b in 64..127) ||
            (a == 192 && b == 0) || (a == 198 && (b == 18 || b == 19)) ||
            a >= 224
    }

    /** inet_aton 式宽松 IPv4 解析：1-4 段，十进制/0x 十六进制/0 八进制。 */
    private fun parseIpv4Loose(h: String): Long? {
        fun part(s: String): Long? {
            if (s.isEmpty()) return null
            val v = when {
                s.startsWith("0x") -> s.drop(2).toLongOrNull(16)
                s.length > 1 && s.startsWith("0") ->
                    s.toLongOrNull(8)
                else -> s.toLongOrNull(10)
            } ?: return null
            return if (v in 0..0xffffffffL) v else null
        }
        val segs = h.split('.')
        if (segs.size > 4) return null
        val nums = segs.map { part(it) ?: return null }
        // 非末段每段占一字节，末段占剩余字节（inet_aton 语义）
        for (i in 0 until nums.size - 1)
            if (nums[i] > 255) return null
        val lastBits = 8 * (4 - (nums.size - 1))
        if (nums.last() >= (1L shl lastBits)) return null
        var v = nums.last()
        for (i in 0 until nums.size - 1)
            v = v or (nums[i] shl (24 - 8 * i))
        // 单段纯数字但不像 IP 的普通主机名（如 12345）也按
        // inet_aton 会解析成的地址判，宁可误拦不放行
        return v
    }

    /**
     * 域名解析结果里有任一本机/内网地址就判私网（防公网
     * 域名解析到路由器/局域网设备）。解析失败返回 true
     * （查不清就不发，调用方明说）。注意仍有 DNS 重绑定
     * TOCTOU 窗口：校验与连接两次解析可能不同，彻底防要
     * 在连接层钉 IP，这里先把静态解析到私网的挡住。
     */
    /**
     * 198.18.0.0/15 是基准测试段，Clash/Surge 等代理的
     * fake-ip 模式拿它给公网域名发假地址（默认池
     * 198.18.0.1/16）：开着代理时 github.com 之类公网域名
     * 解析出来全是 198.18.x，连接被 TUN 接走按域名转发，
     * 并不是真打到局域网设备。以前这里把解析结果里的
     * 198.18 一律判私网，开代理检查更新/读链接/脚本联网/
     * 成品下载全被自己拦死，还只报「连不上」。域名解析
     * 结果里这一段放行；网址里直接写 198.18.x 字面量仍由
     * [isPrivateOrLocalHost] 拦（那是明确冲着这个地址去）。
     */
    fun isFakeIpAddress(raw: String): Boolean {
        val v4 = parseIpv4Loose(
            raw.trim().lowercase().trim('[', ']').trimEnd('.'))
            ?: return false
        val a = (v4 ushr 24).toInt()
        val b = (v4 ushr 16).toInt() and 0xff
        return a == 198 && (b == 18 || b == 19)
    }

    /** 解析出的一组地址里有没有真私网（fake-ip 段不算）。 */
    fun resolvedSetIsPrivate(addresses: List<String>): Boolean =
        addresses.any {
            !isFakeIpAddress(it) && isPrivateOrLocalHost(it)
        }

    fun resolvesToPrivate(host: String): Boolean {
        if (isPrivateOrLocalHost(host)) return true
        val addrs = runCatching {
            java.net.InetAddress.getAllByName(host.trim('[', ']'))
        }.getOrNull() ?: return true
        if (addrs.isEmpty()) return true
        return addrs.any { a ->
            val text = a.hostAddress ?: return@any true
            !isFakeIpAddress(text) &&
                (a.isLoopbackAddress || a.isSiteLocalAddress ||
                    a.isLinkLocalAddress || a.isMulticastAddress ||
                    a.isAnyLocalAddress ||
                    isPrivateOrLocalHost(text))
        }
    }
}
