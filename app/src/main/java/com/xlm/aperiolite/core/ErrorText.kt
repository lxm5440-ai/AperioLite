package com.xlm.aperiolite.core

import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexErrorText1 by lazy { Regex("[\\r\\n]+") }
private val cachedRegexErrorText2 by lazy { Regex("(?i)exception|error:|stack ?trace|at [a-z]+\\.[a-z]+\\.") }
private val cachedRegexErrorText3 by lazy { Regex("(/[^\\s]{12,}|https?://\\S{30,})") }

/**
 * 统一错误文案映射：异常原文（e.message）绝不直出给用户——
 * 里面常是英文、文件路径、接口地址甚至密钥片段，用户看不懂
 * 还可能泄密。所有 catch 到异常要给人看的地方都走这里，
 * 按异常类型翻成中文原因 + 下一步；自己写好的人话
 * （如文件工具的 FoException）走 [userMessage] 校验后放行。
 */
object ErrorText {

    /**
     * 异常 → 中文原因。只说类别和下一步，不带原文。
     * [fallback] 是调用方给的兜底人话（如「修改失败，未修改」），
     * 认不出类别时原样用它，不编原因。
     */
    fun of(e: Throwable, fallback: String): String = when (e) {
        is UnknownHostException ->
            "域名解析不了，多半没网或 DNS（域名解析）被拦，检查网络再试"
        is SocketTimeoutException ->
            "连接超时，网络太慢或对方没响应，稍后再试"
        is ConnectException ->
            "连不上对方，检查网络或地址再试"
        is SSLException ->
            "加密连接失败，检查网络/代理设置再试"
        is FileNotFoundException ->
            "文件没找到，可能已被移动或删除"
        is SecurityException ->
            "没权限做这件事，去设置→权限里开启后再试"
        is OutOfMemoryError ->
            "内存不够，这次没办成，关掉几个应用再试"
        is InterruptedException ->
            "已停止"
        is IllegalArgumentException, is IllegalStateException ->
            fallback
        is IOException -> ioText(e, fallback)
        else -> fallback
    }

    /** IOException 细分：只认关键词类别，绝不回显原文。 */
    private fun ioText(e: IOException, fallback: String): String {
        val m = (e.message ?: "").lowercase()
        return when {
            "no space" in m || "enospc" in m ->
                "存储空间不够，清出空间再试"
            "permission denied" in m || "eacces" in m ||
                "operation not permitted" in m ->
                "没权限读写这个文件，去设置→权限里开启文件访问再试"
            "read-only" in m || "erofs" in m ->
                "这个位置只读，写不进去，换个位置再试"
            "broken pipe" in m || "connection reset" in m ||
                "connection abort" in m || "unexpected end" in m ->
                "网络中断，检查网络再试"
            "timeout" in m || "timed out" in m ->
                "连接超时，网络太慢或对方没响应，稍后再试"
            else -> fallback
        }
    }

    /**
     * 自己写好的人话消息校验放行：以中文为主、不带异常类名/
     * 堆栈/长路径的才原样给用户；否则退回 [fallback]。
     * 文件工具 FoException 这类消息本来就是给人看的中文，
     * 但仍过这一道，防以后有人把系统原文塞进来直出。
     */
    fun userMessage(raw: String?, fallback: String): String {
        val s = raw?.replace(cachedRegexErrorText1, " ")?.trim().orEmpty()
        if (s.isEmpty()) return fallback
        val cjk = s.count { it in '一'..'鿿' }
        // 中文太少 = 多半是英文原文/路径，不直出
        if (cjk < 2 || cjk * 3 < s.length) return fallback
        if (cachedRegexErrorText2
                .containsMatchIn(s)) return fallback
        // 长路径/网址不直出（可能带本机目录结构或带参数地址）
        if (cachedRegexErrorText3.containsMatchIn(s))
            return fallback
        return s.take(200)
    }

    /** HTTP 状态码 → 中文原因（模型/翻译/查询共用同一套说法）。 */
    fun http(code: Int, what: String = "服务"): String = when (code) {
        400, 422 -> what + "拒绝了这次请求（" + code +
            "），多半是模型或参数不对，检查配置再试"
        401, 403 -> what + "密钥不对或没权限（" + code +
            "），去模型配置检查"
        404 -> what + "地址或模型不对（404），去模型配置检查"
        408 -> what + "超时（408），稍后再试"
        429 -> what + "额度用完或太频繁（429），稍后再试"
        in 500..599 -> what + "暂时出问题（" + code + "），稍后再试"
        else -> what + "请求失败（" + code + "），稍后再试"
    }
}
