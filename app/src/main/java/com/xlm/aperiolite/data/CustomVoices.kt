package com.xlm.aperiolite.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexCustomVoices1 by lazy { Regex("\\s+") }

/**
 * 用户自由添加的在线声音（OpenAI 兼容 /audio/speech）。
 * 不预置任何声音清单：没添加/没选就用系统默认声兜底。
 * 密钥只存 Keystore 加密串 keyEnc，界面不回显、备份不明文。
 */
data class CustomVoiceProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val model: String,
    val voice: String,
    val keyEnc: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
) {
    val hasKey: Boolean get() = keyEnc.isNotEmpty()
    fun endpoint(): String = CustomVoices.speechUrl(baseUrl)
}

object CustomVoices {
    const val MAX_PROFILES = 20

    /** 基础地址或完整 /audio/speech 都只拼一次。 */
    fun speechUrl(raw: String): String {
        var clean = raw.trim().trimEnd('/')
        if (clean.isNotEmpty() && !clean.contains("://"))
            clean = "https://" + clean
        return if (clean.endsWith("/audio/speech")) clean
        else clean + "/audio/speech"
    }

    /** 保存前归一成基础地址，界面回显不重复拼路径。 */
    fun normalizeBase(raw: String): String {
        var clean = raw.trim().trimEnd('/')
        if (clean.isNotEmpty() && !clean.contains("://"))
            clean = "https://" + clean
        while (clean.endsWith("/audio/speech")) {
            clean = clean.removeSuffix("/audio/speech").trimEnd('/')
        }
        return clean
    }

    /**
     * 地址校验：https 公网照常；http 只许本机/局域网且密钥
     * 必须留空（密钥不明文出门，HostGuard 同规矩）。
     * 返回空串=可用，否则是给用户看的原因。
     */
    fun urlProblem(raw: String, hasKey: Boolean): String {
        val base = normalizeBase(raw)
        if (base.isEmpty()) return "接口地址没填"
        if (base.any { it.isWhitespace() }) return "接口地址里有空格，检查一下"
        val uri = runCatching { URI(base) }.getOrNull()
            ?: return "接口地址格式不对"
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host.orEmpty()
        if (host.isBlank()) return "接口地址缺主机名，如 https://api.example.com/v1"
        if (uri.userInfo != null) return "接口地址不要带账号密码形状，密钥填密钥框"
        if (uri.rawQuery != null || uri.rawFragment != null)
            return "接口地址不要带 ? 后面的参数，只填基础地址"
        return when (scheme) {
            "https" -> ""
            "http" -> when {
                hasKey -> "http 地址不能带密钥，密钥未保存；改 https 或清空密钥"
                HostGuard.isPrivateOrLocalHost(host) -> ""
                else -> "公网接口要用 https 地址"
            }
            else -> "接口地址要以 https:// 开头（局域网无密钥可用 http://）"
        }
    }

    fun fieldProblem(
        name: String, baseUrl: String, model: String,
        voice: String, hasKey: Boolean
    ): String = when {
        name.trim().isEmpty() -> "声音名称没填"
        model.trim().isEmpty() -> "模型名没填"
        voice.trim().isEmpty() -> "声音名没填"
        else -> urlProblem(baseUrl, hasKey)
    }

    fun cleanOne(p: CustomVoiceProfile): CustomVoiceProfile? {
        val name = p.name.trim().take(40)
        val base = normalizeBase(p.baseUrl).take(300)
        val model = p.model.trim().take(100)
        val voice = p.voice.trim().take(100)
        if (p.id.isBlank() || name.isEmpty() || model.isEmpty() ||
            voice.isEmpty()) return null
        if (urlProblem(base, p.keyEnc.isNotEmpty()).isNotEmpty())
            return null
        return p.copy(name = name, baseUrl = base,
            model = model, voice = voice)
    }

    fun cleanList(list: List<CustomVoiceProfile>):
        List<CustomVoiceProfile> =
        list.mapNotNull { cleanOne(it) }
            .distinctBy { it.id }.take(MAX_PROFILES)

    fun encode(list: List<CustomVoiceProfile>): String {
        val a = JSONArray()
        cleanList(list).forEach { p ->
            a.put(JSONObject()
                .put("id", p.id).put("name", p.name)
                .put("base", p.baseUrl).put("model", p.model)
                .put("voice", p.voice).put("keyEnc", p.keyEnc)
                .put("at", p.createdAt).put("up", p.updatedAt))
        }
        return a.toString()
    }

    /** 解码容错：坏条目跳过；密钥只认加密串字段，明文字段不读。 */
    fun decode(raw: String?): List<CustomVoiceProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        val a = runCatching { JSONArray(raw) }.getOrNull()
            ?: return emptyList()
        val out = mutableListOf<CustomVoiceProfile>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            out += CustomVoiceProfile(
                id = o.optString("id").trim(),
                name = o.optString("name"),
                baseUrl = o.optString("base"),
                model = o.optString("model"),
                voice = o.optString("voice"),
                keyEnc = o.optString("keyEnc"),
                createdAt = o.optLong("at"),
                updatedAt = o.optLong("up"))
        }
        return cleanList(out)
    }

    /** OpenAI 兼容请求体；语速夹在接口常见范围。 */
    fun requestJson(
        model: String, voice: String, text: String, speed: Float
    ): String = JSONObject()
        .put("model", model.trim())
        .put("voice", voice.trim())
        .put("input", text)
        .put("response_format", "mp3")
        .put("speed", speed.coerceIn(0.25f, 4f).toDouble())
        .toString()

    /** 失败原因人话化：带 HTTP 码，不带密钥/正文。 */
    fun httpProblem(code: Int, body: String): String {
        val hint = when (code) {
            400 -> "请求被拒，多半模型名或声音名不对"
            401, 403 -> "密钥不对或没权限"
            404 -> "地址不对，确认基础地址和 /audio/speech 路径"
            429 -> "接口限流或额度用完，稍后再试"
            in 500..599 -> "接口服务器出错"
            else -> "接口返回错误"
        }
        val detail = body.replace(cachedRegexCustomVoices1, " ").trim()
            .take(120)
        return "自定义声音失败（HTTP " + code + "）：" + hint +
            if (detail.isEmpty()) "" else "。" + detail
    }
}
