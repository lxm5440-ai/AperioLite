package com.xlm.aperiolite.data

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexLogRedact1 by lazy { Regex("(?i)((?:authorization|x-goog-api-key|x-api-key|" +
            "x-ap2-device-token|x-ap2-pair-code)\\s*[:=]\\s*)\\S+") }
private val cachedRegexLogRedact2 by lazy { Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}") }
private val cachedRegexLogRedact3 by lazy { Regex("(?i)((?:api[_-]?key|access[_-]?token|refresh[_-]?token|" +
            "token|password|passwd|secret|pair[_-]?code|invite[_-]?code)" +
            "\\s*[:=]\\s*)\\S+") }
private val cachedRegexLogRedact4 by lazy { Regex("((?:密钥|令牌|密码|配对码|邀请码|验证码|连接码)" +
            "\\s*[:：=]?\\s*)[A-Za-z0-9._~+/=-]{4,}") }
private val cachedRegexLogRedact5 by lazy { Regex("(?i)([?&](?:key|token|api_key|access_token|secret)=)" +
            "[^&\\s]+") }
private val cachedRegexLogRedact6 by lazy { Regex("\\bsk-[A-Za-z0-9_-]{8,}") }
private val cachedRegexLogRedact7 by lazy { Regex("\\bgh[pousr]_[A-Za-z0-9]{8,}") }
private val cachedRegexLogRedact8 by lazy { Regex("\\bgithub_pat_[A-Za-z0-9_]{8,}") }
private val cachedRegexLogRedact9 by lazy { Regex("\\bAQ\\.[A-Za-z0-9_-]{8,}") }
private val cachedRegexLogRedact10 by lazy { Regex("\\bAIza[A-Za-z0-9_-]{8,}") }
private val cachedRegexLogRedact11 by lazy { Regex("\\btvly-[A-Za-z0-9_-]{8,}") }
private val cachedRegexLogRedact12 by lazy { Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}" +
            "\\.[A-Za-z0-9_-]{4,}") }
// 超长令牌兜底要求字母+数字混合：纯重复字符/纯数字长串是
// 正文或编号，不是令牌，整段打码会毁备份内容
private val cachedRegexLogRedact13 by lazy { Regex(
    "\\b(?=[A-Za-z0-9_-]*[0-9])(?=[A-Za-z0-9_-]*[A-Za-z])" +
        "[A-Za-z0-9_-]{48,}\\b") }

/**
 * 日志脱敏（AppLog / TaskLog / TaskLearning / CrashLog 共用一份）。
 *
 * 日志里最容易混进的是用户原话和接口报错原文：密钥、令牌、
 * 配对码、带 key 的网址都可能原样出现。落盘/展示/喂回模型前
 * 一律先过这里，密钥形状的字符串换成 [已隐藏]，其余原文保留
 * （日志还要能看懂发生了什么）。宁可多打码长串令牌形状，
 * 不漏真密钥；普通中文句子、短英文词不受影响。
 */
object LogRedact {
    private val rules: List<Pair<Regex, String>> = listOf(
        // Authorization / x-api-key 等请求头整值打码
        cachedRegexLogRedact1 to
            "$1[已隐藏]",
        cachedRegexLogRedact2 to
            "$1[已隐藏]",
        // key=value / 密钥：xxx 这类键值形状（中英文键名都认）
        cachedRegexLogRedact3 to "$1[已隐藏]",
        cachedRegexLogRedact4 to "$1[已隐藏]",
        // 网址查询串里的 key/token
        cachedRegexLogRedact5 to "$1[已隐藏]",
        // 常见密钥前缀形状
        cachedRegexLogRedact6 to "[已隐藏]",
        cachedRegexLogRedact7 to "[已隐藏]",
        cachedRegexLogRedact8 to "[已隐藏]",
        cachedRegexLogRedact9 to "[已隐藏]",
        cachedRegexLogRedact10 to "[已隐藏]",
        cachedRegexLogRedact11 to "[已隐藏]",
        // JWT 三段式
        cachedRegexLogRedact12 to "[已隐藏]",
        // 超长令牌形状兜底（48+ 位无空格字母数字串，正常句子没有）
        cachedRegexLogRedact13 to "[已隐藏]"
    )

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        for ((regex, replacement) in rules) {
            out = out.replace(regex, replacement)
        }
        return out
    }
}
