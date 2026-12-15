package com.xlm.aperiolite.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.UnrecoverableKeyException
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

/** 恢复时解析出的一类账号（密钥仍是加密串）。 */
private data class ParsedAccount(val id: String, val server: String, val secretEnc: String)

private val VALID_ROLES = setOf("user", "assistant", "system")
private const val MAX_HISTORY_MSGS = 1000
private const val MAX_MSG_CHARS = 20_000
private const val MAX_HISTORY_CHARS = 900_000
private const val MAX_WORK_PAGES = 20
private const val MAX_WORK_CONTEXT = 60

/** 不切碎表情等双字字符地取头。 */
private fun safeTake(text: String, count: Int): String {
    if (count <= 0) return ""
    if (text.length <= count) return text
    var end = count
    if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
    return text.substring(0, end)
}

/** 不切碎表情等双字字符地取尾。 */
private fun safeTakeLast(text: String, count: Int): String {
    if (count <= 0) return ""
    if (text.length <= count) return text
    var start = text.length - count
    if (start < text.length && Character.isLowSurrogate(text[start])) start++
    return text.substring(start)
}

/** 超长文本截头尾并明说截过，总长不超过 maxChars（含截断说明）。 */
private fun capText(text: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (text.length <= maxChars) return text
    val marker = "\n…（中间太长已截断）…\n"
    if (maxChars <= marker.length) return safeTake(text, maxChars)
    val budget = maxChars - marker.length
    val head = budget / 2
    return safeTake(text, head) + marker + safeTakeLast(text, budget - head)
}

/** 清洗消息列表：角色合法、非空、单条封顶、条数和总字数封顶，保留最近的连续一段。 */
private fun cleanMsgs(list: List<Msg>): List<Msg> {
    val cleaned = list
        .filter { it.role in VALID_ROLES && it.text.isNotBlank() }
        .takeLast(MAX_HISTORY_MSGS)
        .map { it.copy(text = capText(it.text, MAX_MSG_CHARS)) }
    var total = cleaned.sumOf { it.text.length }
    var start = 0
    while (start < cleaned.size - 1 && total > MAX_HISTORY_CHARS) {
        total -= cleaned[start].text.length
        start++
    }
    return cleaned.drop(start)
}

private fun msgsToJson(list: List<Msg>): JSONArray {
    val a = JSONArray()
    list.forEach { a.put(JSONObject().put("r", it.role).put("t", it.text)) }
    return a
}

/** API 密钥用 Android Keystore（系统保险柜）AES-GCM 加密存放，从第一天就不明文。 */
object SecretStore {
    private const val ALIAS = "ap2_api_key"

    private fun keyStore(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun generateKey(): SecretKey {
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

    private fun key(): SecretKey {
        val ks = keyStore()
        val existing = try {
            ks.getKey(ALIAS, null) as? SecretKey
        } catch (_: UnrecoverableKeyException) {
            // 保险柜钥匙已损坏：旧密文谁也解不开，删掉重建，否则以后永远存不了新密钥
            runCatching { ks.deleteEntry(ALIAS) }
            null
        }
        if (existing != null) return existing
        if (runCatching { ks.containsAlias(ALIAS) }.getOrDefault(false)) {
            runCatching { ks.deleteEntry(ALIAS) }
        }
        return generateKey()
    }

    private fun encryptOnce(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ct = Base64.encodeToString(
            cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP
        )
        return "$iv:$ct"
    }

    /** 返回 "iv:cipher" Base64；失败返回 null（调用方明说，不静默明文）。 */
    fun encrypt(plain: String): String? = try {
        encryptOnce(plain)
    } catch (_: KeyPermanentlyInvalidatedException) {
        // 钥匙被系统作废（如锁屏方式变更）：旧密文已解不开，换新钥匙重试一次，
        // 不然用户重填密钥也永远存不进去
        try {
            runCatching { keyStore().deleteEntry(ALIAS) }
            encryptOnce(plain)
        } catch (_: Exception) {
            null
        }
    } catch (_: UnrecoverableKeyException) {
        try {
            runCatching { keyStore().deleteEntry(ALIAS) }
            encryptOnce(plain)
        } catch (_: Exception) {
            null
        }
    } catch (_: Exception) {
        null
    }

    fun decrypt(stored: String): String? = try {
        val parts = stored.split(":", limit = 2)
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) null else {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            // GCM 的 IV 固定 12 字节、密文至少含 16 字节校验码，形状不对直接判坏
            if (iv.size != 12 || ct.size < 17) null else {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                String(cipher.doFinal(ct), Charsets.UTF_8)
            }
        }
    } catch (_: Exception) {
        // 解不开（含换机、钥匙作废）一律当没有，界面提示重填，不倒英文错误
        null
    }

    /** 只查加密串形状对不对（恢复校验用），不代表本机能解开，换机仍需重填。 */
    fun isValidFormat(stored: String): Boolean = try {
        val parts = stored.split(":", limit = 2)
        parts.size == 2 &&
            Base64.decode(parts[0], Base64.NO_WRAP).size == 12 &&
            Base64.decode(parts[1], Base64.NO_WRAP).size >= 17
    } catch (_: Exception) {
        false
    }
}

class Store(ctx: Context) {
    private val sp = ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)

    // 存储里类型对不上（旧版残留/坏数据）时给默认值，不让读设置就崩
    private fun str(key: String, def: String): String =
        runCatching { sp.getString(key, def) }.getOrNull() ?: def

    private fun bool(key: String, def: Boolean): Boolean =
        runCatching { sp.getBoolean(key, def) }.getOrDefault(def)

    private fun int(key: String, def: Int): Int =
        runCatching { sp.getInt(key, def) }.getOrDefault(def)

    private fun long(key: String, def: Long): Long =
        runCatching { sp.getLong(key, def) }.getOrDefault(def)

    init {
        // 旧版明文密钥迁移进 Keystore 后删除明文
        val plain = runCatching { sp.getString("key", null) }.getOrNull()
        if (!plain.isNullOrEmpty()) {
            if (str("key_enc", "").isNotEmpty()) {
                // 已有加密版，明文是更旧的残留，直接删，别拿旧密钥覆盖新密钥
                sp.edit().remove("key").commit()
            } else {
                // 加密失败就留着明文下次再迁，不为了删明文把密钥弄丢
                SecretStore.encrypt(plain)?.let { enc ->
                    sp.edit().putString("key_enc", enc).remove("key").commit()
                }
            }
        }
    }

    private fun cleanBaseUrl(raw: String): String {
        var clean = raw.trim().trimEnd('/')
        // 用户可能粘了完整请求地址：去掉末尾 /chat/completions，免得拼成双份路径
        while (clean.endsWith("/chat/completions")) {
            clean = clean.removeSuffix("/chat/completions").trimEnd('/')
        }
        return clean
    }

    var baseUrl: String
        get() = cleanBaseUrl(str("base", "https://open.bigmodel.cn/api/paas/v4/"))
            .ifEmpty { "https://open.bigmodel.cn/api/paas/v4/" }
        set(v) {
            val clean = cleanBaseUrl(v)
            // 存空地址等于没填，删掉回默认，不留一个必然报错的空值
            if (clean.isEmpty()) sp.edit().remove("base").apply()
            else sp.edit().putString("base", clean).apply()
        }

    /** 密钥加密存；Keystore 不可用时不落明文、也不动旧密钥，界面读回核对后明说失败。 */
    var apiKey: String
        get() = str("key_enc", "").takeIf { it.isNotEmpty() }
            ?.let { SecretStore.decrypt(it) } ?: ""
        set(v) {
            val value = v.trim()
            if (value.isEmpty()) {
                sp.edit().remove("key_enc").remove("key").commit()
            } else {
                val enc = SecretStore.encrypt(value)
                if (enc != null) {
                    sp.edit().putString("key_enc", enc).remove("key").commit()
                }
            }
        }

    var model: String
        get() = str("model", "glm-4-flash").trim().ifEmpty { "glm-4-flash" }
        set(v) {
            val clean = v.trim().take(100)
            if (clean.isEmpty()) sp.edit().remove("model").apply()
            else sp.edit().putString("model", clean).apply()
        }

    /** 实时通话语音模型：用户自选，空=没配，走简易循环兜底并提示。 */
    var voiceModel: String
        get() = str("voice_model", "").trim()
        set(v) {
            val clean = v.trim().take(100)
            if (clean.isEmpty()) sp.edit().remove("voice_model").apply()
            else sp.edit().putString("voice_model", clean).apply()
        }

    /** 自动播报开关：默认开，关了只看文字。 */
    var autoRead: Boolean
        get() = bool("auto_read", true)
        set(v) { sp.edit().putBoolean("auto_read", v).apply() }

    /** 主题：sky 浅蓝 / cream 奶油 / mint 薄荷 / pink 粉。 */
    var theme: String
        get() = str("theme", "sky").ifEmpty { "sky" }
        set(v) { sp.edit().putString("theme", v.trim().take(20)).apply() }

    var city: String
        get() = str("city", "")
        set(v) { sp.edit().putString("city", v.trim().take(50)).apply() }

    /** 电脑连接地址（局域网 IP:端口），只存本机。 */
    var pcAddress: String
        get() = str("pc_address", "")
        set(v) { sp.edit().putString("pc_address", v.trim().take(80)).apply() }

    /** 已删除的内置插件编号：删了重启不复活（必要插件不在此列，根本删不掉）。 */
    fun removedPlugins(): Set<String> =
        str("plugins_removed", "").split(",").filter { it.isNotBlank() }.toSet()
    fun setPluginRemoved(id: String, removed: Boolean) {
        val s = removedPlugins().toMutableSet()
        if (removed) s += id else s -= id
        sp.edit().putString("plugins_removed", s.joinToString(",")).apply()
    }

    /** 插件开关持久化：用户关掉的重启仍关，不被默认启用冲掉。 */
    fun pluginDisabled(): Set<String> =
        str("plugins_disabled", "").split(",").filter { it.isNotBlank() }.toSet()
    fun setPluginDisabled(id: String, disabled: Boolean) {
        val s = pluginDisabled().toMutableSet()
        if (disabled) s += id else s -= id
        sp.edit().putString("plugins_disabled", s.joinToString(",")).apply()
    }

    /** 用户自加的声明式插件（名字/触发词/回复），JSON 存本机。 */
    fun customPluginsJson(): String = str("plugins_custom", "[]")
    fun saveCustomPluginsJson(json: String) {
        sp.edit().putString("plugins_custom", json).apply()
    }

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

    private fun toolSupportKey(): String {
        // 用摘要（SHA-256）做键，避免短哈希撞车把 A 模型的学习结果用到 B 模型
        val raw = baseUrl.trim().lowercase() + "|" + model.trim().lowercase()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return "tool_support_" + digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    /** 学到的结果：true=支持，false=不支持，null=还没学到。 */
    fun learnedToolSupport(): Boolean? {
        val k = toolSupportKey()
        return if (sp.contains(k)) runCatching { sp.getBoolean(k, false) }.getOrNull()
        else null
    }

    fun learnToolSupport(supported: Boolean) {
        sp.edit().putBoolean(toolSupportKey(), supported).apply()
    }

    fun saveHistory(list: List<Msg>) {
        try {
            sp.edit().putString("history", msgsToJson(cleanMsgs(list)).toString()).apply()
        } catch (_: Exception) { }
    }

    fun loadHistory(): List<Msg> = try {
        val a = JSONArray(str("history", "[]"))
        val out = mutableListOf<Msg>()
        // 一条坏了只跳过一条，不让整段历史陪葬（下次保存还会把空列表写回去永久丢）
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val role = o.opt("r") as? String ?: continue
            val text = o.opt("t") as? String ?: continue
            if (role in VALID_ROLES && text.isNotBlank()) out += Msg(role, text)
        }
        cleanMsgs(out)
    } catch (_: Exception) {
        emptyList()
    }

    fun saveWorkPages(list: List<WorkPage>) {
        try {
            val a = JSONArray()
            // 工作页最新在前，封顶取前 20；同 id 只留一份
            list.distinctBy { it.id }.take(MAX_WORK_PAGES).forEach { p ->
                a.put(
                    JSONObject().put("id", p.id)
                        .put("title", p.title.trim().take(100).ifEmpty { "工作页" })
                        .put("created", p.createdAt.take(50))
                        .put(
                            "context",
                            msgsToJson(cleanMsgs(p.context).takeLast(MAX_WORK_CONTEXT))
                        )
                )
            }
            sp.edit().putString("work_pages", a.toString()).apply()
        } catch (_: Exception) { }
    }

    fun loadWorkPages(): List<WorkPage> = try {
        val a = JSONArray(str("work_pages", "[]"))
        val out = mutableListOf<WorkPage>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val ctxArr = o.optJSONArray("context") ?: JSONArray()
            val ctx = mutableListOf<Msg>()
            for (j in 0 until ctxArr.length()) {
                val m = ctxArr.optJSONObject(j) ?: continue
                val role = m.opt("r") as? String ?: continue
                val text = m.opt("t") as? String ?: continue
                if (role in VALID_ROLES && text.isNotBlank()) ctx += Msg(role, text)
            }
            out += WorkPage(
                o.optLong("id"),
                (o.opt("title") as? String)?.trim()?.take(100)?.ifEmpty { "工作页" }
                    ?: "工作页",
                (o.opt("created") as? String)?.take(50) ?: "",
                cleanMsgs(ctx).takeLast(MAX_WORK_CONTEXT)
            )
        }
        out.distinctBy { it.id }.take(MAX_WORK_PAGES)
    } catch (_: Exception) {
        emptyList()
    }

    fun saveTaskLog(list: List<String>) {
        try {
            val a = JSONArray()
            list.filter { it.isNotBlank() }.takeLast(100)
                .forEach { a.put(it.take(500)) }
            sp.edit().putString("task_log", a.toString()).apply()
        } catch (_: Exception) { }
    }

    fun loadTaskLog(): List<String> = try {
        val a = JSONArray(str("task_log", "[]"))
        val out = mutableListOf<String>()
        for (i in 0 until a.length()) {
            (a.opt(i) as? String)?.takeIf { it.isNotBlank() }
                ?.let { out += it.take(500) }
        }
        out.takeLast(100)
    } catch (_: Exception) { emptyList() }

    // ---- 自动记忆：对话提取、本机存、相关时喂回、用户可看可删 ----
    /** 自动记忆开关：默认开；关了不再提取也不喂回，已记的保留可删。 */
    var autoMemory: Boolean
        get() = bool("auto_memory", true)
        set(v) { sp.edit().putBoolean("auto_memory", v).apply() }

    fun loadMemories(): List<MemoryItem> = try {
        val a = JSONArray(str("memories", "[]"))
        val out = mutableListOf<MemoryItem>()
        // 一条坏了只跳过一条，不让整份记忆陪葬
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val text = o.opt("t") as? String ?: continue
            if (text.isNotBlank()) {
                out += MemoryItem(o.optLong("id"), text, o.optLong("at"))
            }
        }
        AutoMemory.cleanList(out)
    } catch (_: Exception) { emptyList() }

    fun saveMemories(list: List<MemoryItem>) {
        try {
            val a = JSONArray()
            AutoMemory.cleanList(list).forEach { m ->
                a.put(JSONObject().put("id", m.id).put("t", m.text).put("at", m.createdAt))
            }
            sp.edit().putString("memories", a.toString()).apply()
        } catch (_: Exception) { }
    }

    // 删除墓碑：只存指纹，用户删过的记忆不被历史重扫复活
    private fun loadDeletedMemoryHashes(): MutableSet<String> = try {
        val a = JSONArray(str("memory_deleted", "[]"))
        val out = mutableSetOf<String>()
        for (i in 0 until a.length()) {
            (a.opt(i) as? String)?.takeIf { it.isNotBlank() }?.let { out += it }
        }
        out
    } catch (_: Exception) { mutableSetOf() }

    private fun saveDeletedMemoryHashes(hashes: Set<String>) {
        try {
            val a = JSONArray()
            hashes.take(300).forEach { a.put(it) }
            sp.edit().putString("memory_deleted", a.toString()).apply()
        } catch (_: Exception) { }
    }

    /**
     * 加入提取到的记忆并返回完整清单。
     * respectDeleted=true 是历史补提取：删过的绝不复活；
     * false 是用户刚亲口又说了一遍：以新话为准，重新记上。
     * 已有更完整的说法时不重复记；新说法更完整时替换旧的短说法。
     */
    @Synchronized
    fun addMemories(candidates: List<String>, respectDeleted: Boolean): List<MemoryItem> {
        val current = loadMemories().toMutableList()
        val deleted = loadDeletedMemoryHashes()
        var changed = false
        var deletedChanged = false
        for (candidate in candidates) {
            val text = AutoMemory.cleanText(candidate) ?: continue
            val norm = AutoMemory.normalize(text)
            if (current.any { AutoMemory.normalize(it.text).contains(norm) }) continue
            val fp = AutoMemory.fingerprint(text)
            if (fp in deleted) {
                if (respectDeleted) continue
                deleted.remove(fp); deletedChanged = true
            }
            current.removeAll { norm.contains(AutoMemory.normalize(it.text)) }
            val nextId = maxOf(
                System.currentTimeMillis(),
                (current.maxOfOrNull { it.id } ?: 0L) + 1L
            )
            current += MemoryItem(nextId, text, System.currentTimeMillis())
            changed = true
        }
        val result = AutoMemory.cleanList(current)
        if (changed) saveMemories(result)
        if (deletedChanged) saveDeletedMemoryHashes(deleted)
        return result
    }

    /** 删除一条记忆（聊天历史不动），并记墓碑防历史重扫复活。 */
    @Synchronized
    fun deleteMemory(id: Long): List<MemoryItem> {
        val current = loadMemories()
        val target = current.firstOrNull { it.id == id } ?: return current
        val deleted = loadDeletedMemoryHashes()
        deleted += AutoMemory.fingerprint(target.text)
        saveDeletedMemoryHashes(deleted)
        val result = current.filter { it.id != id }
        saveMemories(result)
        return result
    }

    /** 清空全部记忆（聊天历史不动），全部记墓碑防复活。 */
    @Synchronized
    fun clearMemories(): List<MemoryItem> {
        val deleted = loadDeletedMemoryHashes()
        loadMemories().forEach { deleted += AutoMemory.fingerprint(it.text) }
        saveDeletedMemoryHashes(deleted)
        saveMemories(emptyList())
        return emptyList()
    }

    // ---- 账号四类：只留应用内能登录的，每类一个入口 ----
    // GitHub（令牌）/ 坚果云（邮箱+第三方应用密码，云备份）/
    // 邮箱（邮箱+授权码）/ 自定义接口（地址+密钥）。公开查询内置，不进账号列表。
    // 密钥一律 Keystore 加密存，不明文、不进日志。

    companion object {
        val ACCOUNT_TYPES = listOf("github", "jianguoyun", "email", "custom")
        val CLOUD_AUTO_CHOICES = listOf(0, 1, 7, 30)
    }

    /** 账号标识格式对不对；空标识算没填，不算格式错。界面和恢复共用同一套判断。 */
    private fun accountIdValid(type: String, id: String): Boolean {
        if (id.isEmpty()) return true
        if (id.any { it.isWhitespace() }) return false
        return when (type) {
            "github" -> id.matches(Regex("[A-Za-z0-9-]+"))
            "jianguoyun", "email" ->
                "@" in id && "." in id.substringAfter("@") &&
                    id.substringBefore("@").isNotEmpty() &&
                    id.substringAfter("@").substringBefore(".").isNotEmpty() &&
                    id.substringAfterLast(".").isNotEmpty()
            "custom" -> id.startsWith("https://") &&
                id.removePrefix("https://").substringBefore("/").isNotEmpty()
            else -> false
        }
    }

    private fun sameAccountId(type: String, a: String, b: String): Boolean =
        if (type == "custom") a.trimEnd('/') == b.trimEnd('/')
        else a.equals(b, ignoreCase = true)

    /**
     * 保存账号。返回 false = 没保存（类型/格式不对或密钥加密失败），
     * 且不半写入：绝不出现新邮箱配旧密钥。密钥传空 = 不改已保存的，
     * 但标识换了人还留空，旧密钥不属于新账号，必须清掉逼重填。
     */
    fun saveAccount(type: String, identifier: String, server: String, secret: String?): Boolean {
        if (type !in ACCOUNT_TYPES) return false
        val id = identifier.trim()
        if (!accountIdValid(type, id)) return false
        val cleanSecret = secret?.trim().orEmpty()
        // 先加密再动任何字段，加密失败整单不写
        val enc = if (cleanSecret.isEmpty()) null
        else SecretStore.encrypt(cleanSecret) ?: return false
        val e = sp.edit()
            .putString("acct_${type}_id", id)
            .putString("acct_${type}_server", server.trim().take(200))
        when {
            enc != null -> e.putString("acct_${type}_secret_enc", enc)
            !sameAccountId(type, accountId(type), id) ->
                e.remove("acct_${type}_secret_enc")
        }
        return e.commit()
    }

    fun accountId(type: String): String =
        if (type in ACCOUNT_TYPES) str("acct_${type}_id", "") else ""

    fun accountServer(type: String): String =
        if (type in ACCOUNT_TYPES) str("acct_${type}_server", "") else ""

    fun accountSecret(type: String): String =
        if (type in ACCOUNT_TYPES) {
            str("acct_${type}_secret_enc", "").takeIf { it.isNotEmpty() }
                ?.let { SecretStore.decrypt(it) } ?: ""
        } else ""

    fun accountConfigured(type: String): Boolean =
        accountId(type).isNotEmpty() && accountSecret(type).isNotEmpty()

    fun clearAccount(type: String) {
        if (type !in ACCOUNT_TYPES) return
        sp.edit().remove("acct_${type}_id").remove("acct_${type}_server")
            .remove("acct_${type}_secret_enc").commit()
    }

    // ---- 云备份设置：自动周期 + 上次状态；备份密码加密存（自动备份要用）----
    var cloudAutoDays: Int
        get() = int("cloud_auto_days", 7).takeIf { it in CLOUD_AUTO_CHOICES } ?: 7
        set(v) {
            sp.edit().putInt(
                "cloud_auto_days", v.takeIf { it in CLOUD_AUTO_CHOICES } ?: 7
            ).apply()
        }
    var cloudLastAt: Long
        get() = long("cloud_last_at", 0L).coerceAtLeast(0L)
        set(v) { sp.edit().putLong("cloud_last_at", v.coerceAtLeast(0L)).apply() }
    var cloudLastStatus: String
        get() = str("cloud_last_status", "")
        set(v) { sp.edit().putString("cloud_last_status", v.take(200)).apply() }
    var backupPassword: String
        get() = str("backup_pw_enc", "").takeIf { it.isNotEmpty() }
            ?.let { SecretStore.decrypt(it) } ?: ""
        set(v) {
            val value = v.trim()
            if (value.isEmpty()) sp.edit().remove("backup_pw_enc").commit()
            else SecretStore.encrypt(value)?.let {
                sp.edit().putString("backup_pw_enc", it).commit()
            }
            // 加密失败不动旧密码，界面读回核对后明说，不假装已换新密码
        }

    // ---- 任务学习记录持久化（JSON 字符串进出，核心不碰存储）----
    fun saveLearning(json: String) {
        try {
            val a = JSONArray(json)
            val out = JSONArray()
            val start = maxOf(0, a.length() - 200)
            for (i in start until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                out.put(capJsonStrings(o, 500))
            }
            sp.edit().putString("task_learning", out.toString()).apply()
        } catch (_: Exception) { }
    }

    fun loadLearning(): String = try {
        JSONArray(str("task_learning", "[]")).toString()
    } catch (_: Exception) { "[]" }

    /** 把 JSON 对象里的字符串值封顶，防一条超长记录撑爆存储和备份。 */
    private fun capJsonStrings(o: JSONObject, maxChars: Int): JSONObject {
        val out = JSONObject()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = o.opt(k)
            out.put(k, if (v is String) v.take(maxChars) else v)
        }
        return out
    }

    /** 本地备份导出：设置（不含明文密钥，只带加密串）+ 历史 + 工作页 + 任务日志。 */
    fun exportBackup(): String {
        val backupObj = JSONObject()
        .put("app", "AP2").put("version", 1)
        .put("exportedAt", System.currentTimeMillis())
        .put("base", baseUrl).put("model", model).put("city", city)
        .put("autoRead", autoRead)
        .put("keyEnc", str("key_enc", ""))
        .put("history", str("history", "[]"))
        .put("workPages", str("work_pages", "[]"))
        .put("taskLog", str("task_log", "[]"))
        .put("taskLearning", loadLearning())
        .put("memories", str("memories", "[]"))
        .put("memoryDeleted", str("memory_deleted", "[]"))
        .put("autoMemory", autoMemory)
        .put("cloudAutoDays", cloudAutoDays)
        .put("toolSupport", JSONObject().apply {
            // 模型工具支持的学习结果也带走，恢复后不用再试错一次；键是摘要，不含密钥
            sp.all.forEach { (k, v) ->
                if (k.startsWith("tool_support_") && v is Boolean) put(k, v)
            }
        })
        .put("accounts", JSONObject().apply {
            ACCOUNT_TYPES.forEach { t ->
                put(t, JSONObject()
                    .put("id", accountId(t)).put("server", accountServer(t))
                    .put("secretEnc", str("acct_${t}_secret_enc", "")))
            }
        })
        return backupObj.toString()
    }

    /**
     * 导入本地备份：先把每段校验、清洗、封顶，全部过关才一次性写入；
     * 坏文件/未来版本/地址不安全一律返回 false，不覆盖现有数据。
     * 覆盖语义：备份里没有的密钥和账号清掉旧的，免得新地址/新账号配旧密钥。
     */
    fun importBackup(json: String): Boolean = try {
        if (json.length > 20_000_000) false else {
            val o = JSONObject(json)
            // 版本比本机新说明格式可能变了，宁可明说失败也不瞎恢复
            val versionOk = !o.has("version") || o.optInt("version", 0) == 1
            if (o.optString("app") != "AP2" || !versionOk) false else {
                fun strictMsgs(key: String): List<Msg> {
                    val a = JSONArray(o.optString(key, "[]"))
                    val out = mutableListOf<Msg>()
                    for (i in 0 until a.length()) {
                        val m = a.getJSONObject(i)
                        val role = m.opt("r") as? String
                            ?: throw IllegalArgumentException(key)
                        val text = m.opt("t") as? String
                            ?: throw IllegalArgumentException(key)
                        if (role !in VALID_ROLES) throw IllegalArgumentException(key)
                        if (text.isNotBlank()) out += Msg(role, text)
                    }
                    return cleanMsgs(out)
                }

                val history = strictMsgs("history")

                val workArr = JSONArray(o.optString("workPages", "[]"))
                val pages = mutableListOf<WorkPage>()
                for (i in 0 until workArr.length()) {
                    val p = workArr.getJSONObject(i)
                    val ctxArr = when {
                        !p.has("context") -> JSONArray()
                        else -> p.optJSONArray("context")
                            ?: throw IllegalArgumentException("workPages")
                    }
                    val ctx = mutableListOf<Msg>()
                    for (j in 0 until ctxArr.length()) {
                        val m = ctxArr.getJSONObject(j)
                        val role = m.opt("r") as? String
                            ?: throw IllegalArgumentException("workPages")
                        val text = m.opt("t") as? String
                            ?: throw IllegalArgumentException("workPages")
                        if (role !in VALID_ROLES) {
                            throw IllegalArgumentException("workPages")
                        }
                        if (text.isNotBlank()) ctx += Msg(role, text)
                    }
                    pages += WorkPage(
                        p.optLong("id"),
                        (p.opt("title") as? String)?.trim()?.take(100)
                            ?.ifEmpty { "工作页" } ?: "工作页",
                        (p.opt("created") as? String)?.take(50) ?: "",
                        cleanMsgs(ctx).takeLast(MAX_WORK_CONTEXT)
                    )
                }
                val cleanPages = pages.distinctBy { it.id }.take(MAX_WORK_PAGES)

                val logArr = JSONArray(o.optString("taskLog", "[]"))
                val logs = mutableListOf<String>()
                for (i in 0 until logArr.length()) {
                    val s = logArr.opt(i) as? String
                        ?: throw IllegalArgumentException("taskLog")
                    if (s.isNotBlank()) logs += s.take(500)
                }

                val learnArr = JSONArray(o.optString("taskLearning", "[]"))
                val learning = JSONArray()
                val learnStart = maxOf(0, learnArr.length() - 200)
                for (i in learnStart until learnArr.length()) {
                    learning.put(capJsonStrings(learnArr.getJSONObject(i), 500))
                }

                // 地址不安全（非 https/没主机名/带空格）整包拒绝，不把用户导到明文接口
                val newBase = cleanBaseUrl(o.optString("base", ""))
                val baseOk = newBase.isEmpty() ||
                    (newBase.startsWith("https://") &&
                        newBase.removePrefix("https://").substringBefore("/")
                            .isNotEmpty() &&
                        newBase.none { it.isWhitespace() })
                if (!baseOk) throw IllegalArgumentException("base")
                val newModel = o.optString("model", "").trim().take(100)
                if (o.has("autoRead") && o.opt("autoRead") !is Boolean) {
                    throw IllegalArgumentException("autoRead")
                }

                // 密钥加密串形状不对 = 备份损坏，整包拒绝；形状对但换机解不开是另一回事
                val keyEnc = o.optString("keyEnc", "")
                if (keyEnc.isNotEmpty() && !SecretStore.isValidFormat(keyEnc)) {
                    throw IllegalArgumentException("keyEnc")
                }

                // 账号：整段缺失或某类缺失都按覆盖语义清掉，不留旧账号配新数据
                val accts = when {
                    !o.has("accounts") -> null
                    else -> o.optJSONObject("accounts")
                        ?: throw IllegalArgumentException("accounts")
                }
                val parsedAccts = ACCOUNT_TYPES.associateWith { t ->
                    val a = accts?.optJSONObject(t)
                    if (a == null) {
                        if (accts != null && accts.has(t)) {
                            throw IllegalArgumentException("accounts")
                        }
                        ParsedAccount("", "", "")
                    } else {
                        val id = (a.opt("id") as? String)?.trim()
                            ?: if (a.has("id")) throw IllegalArgumentException("accounts")
                            else ""
                        val server = (a.opt("server") as? String)?.trim()?.take(200)
                            ?: if (a.has("server")) {
                                throw IllegalArgumentException("accounts")
                            } else ""
                        val secretEnc = (a.opt("secretEnc") as? String) ?: ""
                        if (!accountIdValid(t, id)) {
                            throw IllegalArgumentException("accounts")
                        }
                        if (secretEnc.isNotEmpty() &&
                            !SecretStore.isValidFormat(secretEnc)
                        ) throw IllegalArgumentException("accounts")
                        ParsedAccount(id, server, secretEnc)
                    }
                }

                // 工具支持学习结果：有就整套换，没有（旧备份）保留本机的，
                // 键含地址+模型摘要，留着不会配错模型
                val toolSupport = when {
                    !o.has("toolSupport") -> null
                    else -> o.optJSONObject("toolSupport")
                        ?: throw IllegalArgumentException("toolSupport")
                }
                if (toolSupport != null) {
                    val keys = toolSupport.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (!k.startsWith("tool_support_") ||
                            toolSupport.opt(k) !is Boolean
                        ) throw IllegalArgumentException("toolSupport")
                    }
                }

                // 自动记忆：备份里有就整套换，没有（旧备份）保留本机的
                val importedMemories = if (!o.has("memories")) null else {
                    val memArr = JSONArray(o.optString("memories", "[]"))
                    val memOut = mutableListOf<MemoryItem>()
                    for (i in 0 until memArr.length()) {
                        val m = memArr.getJSONObject(i)
                        val text = m.opt("t") as? String
                            ?: throw IllegalArgumentException("memories")
                        if (text.isNotBlank()) {
                            memOut += MemoryItem(m.optLong("id"), text, m.optLong("at"))
                        }
                    }
                    AutoMemory.cleanList(memOut)
                }
                val importedDeleted = if (!o.has("memoryDeleted")) null else {
                    val delArr = JSONArray(o.optString("memoryDeleted", "[]"))
                    val delOut = mutableListOf<String>()
                    for (i in 0 until delArr.length()) {
                        val h = delArr.opt(i) as? String
                            ?: throw IllegalArgumentException("memoryDeleted")
                        if (h.isNotBlank()) delOut += h.take(64)
                    }
                    delOut.take(300)
                }
                if (o.has("autoMemory") && o.opt("autoMemory") !is Boolean) {
                    throw IllegalArgumentException("autoMemory")
                }

                val editor = sp.edit()
                    .putString("base", newBase.ifEmpty { baseUrl })
                    .putString("model", newModel.ifEmpty { model })
                    .putString("city", o.optString("city", "").trim().take(50))
                    .putBoolean("auto_read", o.optBoolean("autoRead", true))
                    .putString("history", msgsToJson(history).toString())
                    .putString("work_pages", JSONArray().apply {
                        cleanPages.forEach { p ->
                            put(
                                JSONObject().put("id", p.id).put("title", p.title)
                                    .put("created", p.createdAt)
                                    .put("context", msgsToJson(p.context))
                            )
                        }
                    }.toString())
                    .putString("task_log", JSONArray().apply {
                        logs.takeLast(100).forEach { put(it) }
                    }.toString())
                    .putString("task_learning", learning.toString())
                    .putInt(
                        "cloud_auto_days",
                        o.optInt("cloudAutoDays", 7)
                            .takeIf { it in CLOUD_AUTO_CHOICES } ?: 7
                    )
                if (keyEnc.isNotEmpty()) editor.putString("key_enc", keyEnc)
                else editor.remove("key_enc")
                editor.remove("key")
                parsedAccts.forEach { (t, a) ->
                    editor.putString("acct_${t}_id", a.id)
                        .putString("acct_${t}_server", a.server)
                    if (a.secretEnc.isNotEmpty()) {
                        editor.putString("acct_${t}_secret_enc", a.secretEnc)
                    } else editor.remove("acct_${t}_secret_enc")
                }
                if (importedMemories != null) {
                    editor.putString("memories", JSONArray().apply {
                        importedMemories.forEach { m ->
                            put(JSONObject().put("id", m.id)
                                .put("t", m.text).put("at", m.createdAt))
                        }
                    }.toString())
                }
                if (importedDeleted != null) {
                    editor.putString("memory_deleted", JSONArray().apply {
                        importedDeleted.forEach { put(it) }
                    }.toString())
                }
                if (o.has("autoMemory")) {
                    editor.putBoolean("auto_memory", o.optBoolean("autoMemory", true))
                }
                if (toolSupport != null) {
                    sp.all.keys.filter { it.startsWith("tool_support_") }
                        .forEach { editor.remove(it) }
                    val keys = toolSupport.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        editor.putBoolean(k, toolSupport.optBoolean(k))
                    }
                }
                editor.commit()
            }
        }
    } catch (_: Exception) { false }
}

/**
 * 发给模型的历史截取：最近 30 条且总字数封顶，越聊越贵/超长的问题在源头拦住。
 * 保留最近的连续一段（不跳段拼凑），最新一条单独超长就截头尾明说，
 * 同角色连发合并、开头不留没头没尾的助手回复，严格接口也不容易报错。
 */
fun historyForModel(list: List<Msg>, maxMsgs: Int = 400, maxChars: Int = 120_000): List<Msg> {
    if (maxMsgs <= 0 || maxChars <= 0) return emptyList()
    // 前导（上一段对话核心）永远优先保留，转换成用户引用发给模型，不被截断挤掉
    val preamble = list.filter {
        it.role == "system" && it.text.startsWith(ContextBudget.PREAMBLE_PREFIX)
    }.takeLast(1).map { Msg("user", it.text) }
    val preambleChars = preamble.sumOf { it.text.length }
    val filtered = list.filter {
        it.text.isNotBlank() && it.role in listOf("user", "assistant")
    }.takeLast(maxMsgs)
    // 同角色连发合并成一条（工具结果+回复、连发几句都常见）
    val merged = mutableListOf<Msg>()
    for (m in filtered) {
        val last = merged.lastOrNull()
        if (last != null && last.role == m.role) {
            merged[merged.size - 1] = last.copy(text = last.text + "\n\n" + m.text)
        } else merged += m
    }
    // 从最新往前装，装不下的旧消息整段舍掉，不跳过中间去捡更旧的
    val picked = mutableListOf<Msg>()
    // 前导占的额度先扣掉，装不下时宁可少带旧消息也不丢前导
    var remaining = (maxChars - preambleChars).coerceAtLeast(0)
    for (m in merged.asReversed()) {
        when {
            m.text.length <= remaining -> {
                picked.add(0, m)
                remaining -= m.text.length
            }
            picked.isEmpty() && remaining > 0 -> {
                picked += m.copy(text = capText(m.text, remaining))
                remaining = 0
            }
            else -> break
        }
    }
    // 开头是助手回复、后面还有用户消息时舍掉开头，免得严格接口拒收；
    // 只剩助手消息（续写场景）就保留
    while (picked.size > 1 && picked.first().role == "assistant") picked.removeAt(0)
    return preamble + picked
}


/**
 * 超长上下文预算：按模型上下文规模给发送额度（字数近似，中文一字约一 token 从严估，
 * 预留系统提示/工具/回复空间）。未知模型保守给小额度，免得接口直接拒收。
 * 到上限不静默截断了事：界面弹选择——核心导入工作区作前导，或重新新对话。
 */
object ContextBudget {
    const val PREAMBLE_PREFIX = "【前导·上一段对话核心】"

    fun limitChars(model: String): Int {
        val m = model.trim().lowercase()
        return when {
            m.isEmpty() -> 48_000
            "glm-5" in m || "1m" in m || "1000k" in m -> 500_000
            "doubao-seed" in m || "qwen3" in m || "kimi-k2" in m -> 160_000
            "glm-4.7" in m || "glm-4-long" in m || "moonshot-v1-128k" in m -> 120_000
            "glm-4" in m || "deepseek" in m || "qwen" in m ||
                "gpt-4" in m || "claude" in m || "gemini" in m -> 80_000
            else -> 48_000
        }
    }

    fun usageChars(msgs: List<Msg>): Int =
        msgs.filter { it.text.isNotBlank() && it.role in listOf("user", "assistant", "system") }
            .sumOf { it.text.length }

    fun ratio(msgs: List<Msg>, model: String): Float =
        usageChars(msgs).toFloat() / limitChars(model).toFloat()

    fun nearLimit(msgs: List<Msg>, model: String): Boolean = ratio(msgs, model) >= 0.85f
    fun atLimit(msgs: List<Msg>, model: String): Boolean = ratio(msgs, model) >= 1.0f

    fun usageText(msgs: List<Msg>, model: String): String {
        val pct = (ratio(msgs, model) * 100).toInt()
        return "上下文已用约 $pct%（超长上下文，上限按当前模型估算）"
    }

    /**
     * 本机自动提取当前对话核心作前导：不靠模型、不联网、立刻完成。
     * 只摘用户目标/要求、最近结论、未完成事项和自动记忆，敏感串不进前导。
     */
    fun corePreamble(msgs: List<Msg>, memories: List<String> = emptyList()): Msg {
        fun clip(t: String, n: Int): String {
            val one = t.replace(Regex("\\s+"), " ").trim()
            return if (one.length <= n) one else one.take(n) + "…"
        }
        val clean = msgs.filter {
            it.text.isNotBlank() && it.role in listOf("user", "assistant") &&
                !it.text.startsWith(PREAMBLE_PREFIX)
        }
        val users = clean.filter { it.role == "user" }
        val assistants = clean.filter { it.role == "assistant" }
        val sb = StringBuilder()
        sb.append(PREAMBLE_PREFIX).append("\n")
        sb.append("这是上一段超长对话自动提取的核心，作为本工作区对话的前导引用；")
        sb.append("后续接着办，不要假装记得前导之外的细节。\n")
        users.firstOrNull()?.let { sb.append("最初目标：").append(clip(it.text, 300)).append("\n") }
        val recentUsers = users.takeLast(6)
        if (recentUsers.isNotEmpty()) {
            sb.append("最近要求：\n")
            recentUsers.forEach { sb.append("- ").append(clip(it.text, 220)).append("\n") }
        }
        assistants.lastOrNull()?.let {
            sb.append("最近结论：").append(clip(it.text, 600)).append("\n")
        }
        val openHints = clean.takeLast(40).filter { m ->
            listOf("还没", "未完成", "下一步", "待", "继续", "不要", "必须")
                .any { m.text.contains(it) }
        }.takeLast(5)
        if (openHints.isNotEmpty()) {
            sb.append("未完成/约束：\n")
            openHints.forEach { sb.append("- ").append(clip(it.text, 200)).append("\n") }
        }
        val mem = memories.filter { it.isNotBlank() }.takeLast(10)
        if (mem.isNotEmpty()) {
            sb.append("已记住：\n")
            mem.forEach { sb.append("- ").append(clip(it, 160)).append("\n") }
        }
        sb.append("原对话共 ").append(clean.size).append(" 条，核心已导入工作区。")
        val text = sb.toString()
        return Msg("system", if (text.length <= 6000) text else text.take(6000) + "…")
    }
}

/** 模型是否支持工具调用的自动判断。直达路由（第一层）永远不受影响。 */
object ModelToolSupport {
    enum class Verdict { SUPPORTED, UNSUPPORTED, UNKNOWN }

    // 已知纯聊天/非对话模型：不带工具，免得接口直接报错
    private val unsupportedExact = setOf(
        "glm-4-flash", "glm-4v-flash", "glm-4.6v-flash"
    )
    private val unsupportedPrefixes = listOf("glm-4v", "glm-4.6v")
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
        "gpt-4", "gpt-5",
        "claude", "gemini", "kimi", "moonshot", "minimax", "abab",
        "ernie", "hunyuan", "spark", "step-", "yi-", "llama-3", "llama-4",
        "mistral", "grok", "command-r"
    )

    fun verdict(model: String, learned: Boolean?): Verdict {
        val m = model.trim().lowercase()
        if (m.isEmpty()) return Verdict.UNKNOWN
        // 实测学到的「不支持」最优先：名字看着支持但接口拒绝过，就别每次重试浪费
        if (learned == false) return Verdict.UNSUPPORTED
        if (m in unsupportedExact || unsupportedPrefixes.any { m.startsWith(it) } ||
            unsupportedHints.any { it in m }
        ) return Verdict.UNSUPPORTED
        if (supportedHints.any { it in m }) return Verdict.SUPPORTED
        // o1/o3/o4 这类短名要整段对上，避免误伤名字里恰好含这几个字母的模型
        if (Regex("(^|[-_/])(o1|o3|o4)([-_]|$)").containsMatchIn(m)) return Verdict.SUPPORTED
        // 名字看不出来时用学到的结果；还没学到就先试（失败会自动关并记住）
        return if (learned == true) Verdict.SUPPORTED else Verdict.UNKNOWN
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

    /**
     * 接口报错是不是在明确说工具不支持：是的话自动关掉重试一次，不盲重试其他错误。
     * 必须有「工具/函数 + 不支持」这类明确说法；普通参数错误（如模型名写错、
     * 工具参数形状不对）不能误判，否则会把工具永久关掉还掩盖真错误。
     */
    fun looksLikeToolsUnsupported(code: Int, detail: String?): Boolean {
        if (code !in listOf(400, 404, 422)) return false
        val d = (detail ?: "").lowercase()
        if (d.isEmpty()) return false
        val patterns = listOf(
            Regex("(tool|function)[^\\n]{0,60}(not supported|unsupported|does not support|isn't supported|not allowed|not available)"),
            Regex("(does not support|do not support|not support|unsupported)[^\\n]{0,60}(tool|function)"),
            Regex("(unknown|unrecognized|unexpected) (parameter|field|argument)[: ]+\"?(tools|tool_choice|functions)\"?"),
            Regex("(tools|tool_choice|functions) (is|are) not (a )?(valid|supported|allowed|recognized)"),
            Regex("不支持[^\\n]{0,20}(工具|函数)"),
            Regex("(工具|函数)[^\\n]{0,20}不支持")
        )
        return patterns.any { it.containsMatchIn(d) }
    }
}
