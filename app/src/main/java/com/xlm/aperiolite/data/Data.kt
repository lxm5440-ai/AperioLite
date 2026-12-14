package com.xlm.aperiolite.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Msg(val role: String, val text: String)

/** 工作页：聊天长按转工作时带上下文新建，只住在工作区里，不是分组。 */
data class WorkPage(
    val id: Long,
    val title: String,
    val createdAt: String,
    val context: List<Msg>
)

/** API 密钥用 Android Keystore（系统保险柜）AES-GCM 加密存放，从第一天就不明文。 */
object SecretStore {
    private const val ALIAS = "ap2_api_key"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    /** 返回 "iv:cipher" Base64；失败返回 null（调用方明说，不静默明文）。 */
    fun encrypt(plain: String): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ct = Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        "$iv:$ct"
    } catch (_: Exception) {
        null
    }

    fun decrypt(stored: String): String? = try {
        val parts = stored.split(":", limit = 2)
        if (parts.size != 2) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, key(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        }
    } catch (_: Exception) {
        null
    }
}

class Store(ctx: Context) {
    private val sp = ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)

    init {
        // 旧版明文密钥迁移进 Keystore 后删除明文
        sp.getString("key", null)?.takeIf { it.isNotEmpty() }?.let { plain ->
            SecretStore.encrypt(plain)?.let { enc ->
                sp.edit().putString("key_enc", enc).remove("key").apply()
            }
        }
    }

    var baseUrl: String
        get() = sp.getString("base", "https://open.bigmodel.cn/api/paas/v4/") ?: "https://open.bigmodel.cn/api/paas/v4/"
        set(v) { sp.edit().putString("base", v.trim()).apply() }

    /** 密钥加密存；Keystore 不可用时不落明文，读回为空并由界面提示重填。 */
    var apiKey: String
        get() = sp.getString("key_enc", null)?.let { SecretStore.decrypt(it) } ?: ""
        set(v) {
            val value = v.trim()
            if (value.isEmpty()) {
                sp.edit().remove("key_enc").remove("key").apply()
            } else {
                val enc = SecretStore.encrypt(value)
                if (enc != null) sp.edit().putString("key_enc", enc).remove("key").apply()
            }
        }

    var model: String
        get() = sp.getString("model", "glm-4-flash") ?: "glm-4-flash"
        set(v) { sp.edit().putString("model", v.trim()).apply() }

    var city: String
        get() = sp.getString("city", "") ?: ""
        set(v) { sp.edit().putString("city", v.trim()).apply() }

    /**
     * 模型工具调用自动判断，没有手动开关：
     * 已知纯聊天模型自动关、已知支持自动开、未知模型先带工具试，
     * 接口报错说不支持就自动关并记住（按接口地址+模型记），下次不再试错。
     */
    fun modelToolsAuto(): Boolean {
        // 清掉旧版手动开关残留，避免以后误读
        if (sp.contains("model_tools")) sp.edit().remove("model_tools").apply()
        return ModelToolSupport.shouldSendTools(baseUrl, model, learnedToolSupport())
    }

    private fun toolSupportKey(): String = "tool_support_" + (baseUrl.trim().lowercase() + "|" + model.trim().lowercase()).hashCode()

    /** 学到的结果：true=支持，false=不支持，null=还没学到。 */
    fun learnedToolSupport(): Boolean? =
        if (sp.contains(toolSupportKey())) sp.getBoolean(toolSupportKey(), false) else null

    fun learnToolSupport(supported: Boolean) {
        sp.edit().putBoolean(toolSupportKey(), supported).apply()
    }

    fun saveHistory(list: List<Msg>) {
        try {
            val capped = list.takeLast(200)
            val a = JSONArray()
            capped.forEach { a.put(JSONObject().put("r", it.role).put("t", it.text)) }
            sp.edit().putString("history", a.toString()).apply()
        } catch (_: Exception) { }
    }

    fun saveWorkPages(list: List<WorkPage>) {
        try {
            val a = JSONArray()
            list.take(20).forEach { p ->
                val ctx = JSONArray()
                p.context.forEach { ctx.put(JSONObject().put("r", it.role).put("t", it.text)) }
                a.put(JSONObject().put("id", p.id).put("title", p.title)
                    .put("created", p.createdAt).put("context", ctx))
            }
            sp.edit().putString("work_pages", a.toString()).apply()
        } catch (_: Exception) { }
    }

    fun loadWorkPages(): List<WorkPage> = try {
        val a = JSONArray(sp.getString("work_pages", "[]") ?: "[]")
        List(a.length()) {
            val o = a.getJSONObject(it)
            val ctx = o.optJSONArray("context") ?: JSONArray()
            WorkPage(
                o.optLong("id"), o.optString("title", "工作页"),
                o.optString("created", ""),
                List(ctx.length()) { i ->
                    val m = ctx.getJSONObject(i)
                    Msg(m.optString("r", "assistant"), m.optString("t", ""))
                }
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun loadHistory(): List<Msg> = try {
        val a = JSONArray(sp.getString("history", "[]") ?: "[]")
        List(a.length()) {
            val o = a.getJSONObject(it)
            Msg(o.optString("r", "assistant"), o.optString("t", ""))
        }.filter { it.role in listOf("user", "assistant", "system") }
    } catch (_: Exception) {
        emptyList()
    }
}

/** 发给模型的历史截取：最近 30 条且总字数封顶，越聊越贵/超长的问题在源头拦住。 */
fun historyForModel(list: List<Msg>, maxMsgs: Int = 30, maxChars: Int = 12000): List<Msg> {
    val recent = list.filter { it.text.isNotBlank() }.takeLast(maxMsgs).toMutableList()
    var chars = recent.sumOf { it.text.length }
    while (recent.size > 1 && chars > maxChars) {
        chars -= recent.first().text.length
        recent.removeAt(0)
    }
    return recent
}

/** 模型是否支持工具调用的自动判断。直达路由（第一层）永远不受影响。 */
object ModelToolSupport {
    enum class Verdict { SUPPORTED, UNSUPPORTED, UNKNOWN }

    // 已知纯聊天/非对话模型：不带工具，免得接口直接报错
    private val unsupportedExact = setOf(
        "glm-4-flash", "glm-4v-flash"
    )
    private val unsupportedHints = listOf(
        "embedding", "rerank", "whisper", "tts", "text-embedding",
        "cogview", "cogvideo", "stable-diffusion", "dall-e"
    )
    // 已知支持工具调用的模型族
    private val supportedHints = listOf(
        "glm-4.7", "glm-5", "glm-4-plus", "glm-4-long", "glm-4.5", "glm-4.6",
        "doubao-seed", "doubao-1.5", "doubao-pro", "doubao-lite",
        "qwen3", "qwen2.5", "qwen-plus", "qwen-max", "qwen-turbo", "qwq",
        "deepseek-chat", "deepseek-v3", "deepseek-v4", "deepseek-r1",
        "gpt-4", "gpt-5", "o1", "o3", "o4",
        "claude", "gemini", "kimi", "moonshot", "minimax", "abab",
        "ernie", "hunyuan", "spark", "step-", "yi-", "llama-3", "llama-4",
        "mistral", "grok", "command-r"
    )

    fun verdict(model: String, learned: Boolean?): Verdict {
        val m = model.trim().lowercase()
        if (m.isEmpty()) return Verdict.UNKNOWN
        if (m in unsupportedExact || unsupportedHints.any { it in m }) return Verdict.UNSUPPORTED
        if (supportedHints.any { it in m }) return Verdict.SUPPORTED
        // 名字看不出来时用学到的结果；还没学到就先试（失败会自动关并记住）
        return when (learned) {
            true -> Verdict.SUPPORTED
            false -> Verdict.UNSUPPORTED
            null -> Verdict.UNKNOWN
        }
    }

    /** 是否在请求里带 tools：支持和未知都带（未知靠失败自动关兜底），纯聊天不带。 */
    fun shouldSendTools(baseUrl: String, model: String, learned: Boolean?): Boolean =
        verdict(model, learned) != Verdict.UNSUPPORTED

    /** 设置页一行说明，让用户知道当前是自动开还是自动关，不用自己拨开关。 */
    fun statusText(model: String, learned: Boolean?): String = when (verdict(model, learned)) {
        Verdict.SUPPORTED -> "工具调用：自动开（当前模型支持）"
        Verdict.UNSUPPORTED -> "工具调用：自动关（当前模型纯聊天，直达工具照常用）"
        Verdict.UNKNOWN -> "工具调用：自动判断（先试，不支持会自动关）"
    }

    /** 接口报错是不是在说工具不支持：是的话自动关掉重试一次，不盲重试其他错误。 */
    fun looksLikeToolsUnsupported(code: Int, detail: String?): Boolean {
        if (code !in listOf(400, 404, 422)) return false
        val d = (detail ?: "").lowercase()
        return listOf(
            "tool", "function", "tool_choice", "unsupported", "not support",
            "does not support", "invalid parameter", "unknown parameter"
        ).any { it in d }
    }
}
