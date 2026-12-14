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

    /** 第二层模型工具调用开关：纯聊天模型保持关，直达路由不受影响。 */
    var modelTools: Boolean
        get() = sp.getBoolean("model_tools", false)
        set(v) { sp.edit().putBoolean("model_tools", v).apply() }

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
