package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.Msg
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 轻量三层上下文引擎（借鉴 Letta 分层记忆 + Mem0 事实提取 + Graphiti 时间失效）。
 *
 * 设计目标（针对真机长对话/短句追问/重复查天气定位痛点）：
 * 1. L1 核心状态永远置顶，不被历史压缩或长背景冲掉；
 * 2. 每轮零额外模型开销，自动规则抽取 3 类事实（用户确认 / 工具确定结论 / 用户纠正与叫停）；
 * 3. 每条事实带时间戳、有效期、来源与失效状态；用户纠正立即使旧冲突事实失效，禁止新旧混报；
 * 4. 刚成功且未过期的同主题结果标记“复用不重查”；刚失败的工具进入冷却，避免原样死循环重试；
 * 5. 按 [SessionScope] 会话隔离，切换对话自动清理，不串话。
 */
object ContextFactEngine {
    const val SOURCE_USER_CONFIRM = "user_confirm"
    const val SOURCE_USER_CORRECTION = "user_correction"
    const val SOURCE_TOOL_OK = "tool_ok"
    const val SOURCE_TOOL_FAIL = "tool_fail"

    const val TTL_LOCATION_MS = 10 * 60 * 1000L
    const val TTL_WEATHER_MS = 30 * 60 * 1000L
    const val TTL_PERMISSION_MS = 2 * 60 * 60 * 1000L
    const val TTL_STATUS_MS = 60 * 1000L
    const val TTL_CORRECTION_MS = 4 * 60 * 60 * 1000L
    const val TTL_TOOL_OK_MS = 5 * 60 * 1000L
    const val TTL_TOOL_FAIL_COOLDOWN_MS = 90 * 1000L

    private const val MAX_FACTS_PER_SESSION = 40
    private const val MAX_SESSIONS = 12
    private const val MAX_VALUE_CHARS = 180
    private const val MAX_BLOCK_CHARS = 960

    data class TemporalFact(
        val key: String,
        val value: String,
        val source: String,
        val atMs: Long,
        val ttlMs: Long,
        val valid: Boolean = true,
        val invalidatedReason: String = ""
    ) {
        fun isFresh(nowMs: Long): Boolean {
            if (!valid) return false
            if (ttlMs <= 0L) return true
            return nowMs - atMs in 0..ttlMs
        }
    }

    private class SessionBucket {
        val facts = LinkedHashMap<String, TemporalFact>()
        @Volatile var lastActiveMs: Long = 0L
        @Volatile var noReexecuteThisTurn: Boolean = false
        @Volatile var noReexecuteReason: String = ""

        @Synchronized
        fun put(fact: TemporalFact, nowMs: Long) {
            lastActiveMs = nowMs
            facts[fact.key] = fact
            while (facts.size > MAX_FACTS_PER_SESSION) {
                val oldestKey = facts.entries.firstOrNull()?.key ?: break
                facts.remove(oldestKey)
            }
        }

        @Synchronized
        fun invalidate(key: String, reason: String, nowMs: Long) {
            lastActiveMs = nowMs
            val old = facts[key] ?: return
            if (old.valid) {
                facts[key] = old.copy(valid = false, invalidatedReason = reason)
            }
        }

        @Synchronized
        fun invalidatePrefix(prefix: String, reason: String, nowMs: Long) {
            lastActiveMs = nowMs
            val keys = facts.keys.filter { it.startsWith(prefix) }
            keys.forEach { k ->
                val old = facts[k] ?: return@forEach
                if (old.valid) {
                    facts[k] = old.copy(valid = false, invalidatedReason = reason)
                }
            }
        }

        @Synchronized
        fun activeFacts(nowMs: Long): List<TemporalFact> {
            lastActiveMs = nowMs
            return facts.values.filter { it.isFresh(nowMs) }
                .sortedByDescending { it.atMs }
        }

        @Synchronized
        fun isEmpty(): Boolean = facts.isEmpty()

        @Synchronized
        fun get(key: String): TemporalFact? = facts[key]

        @Synchronized
        fun clear() {
            facts.clear()
            noReexecuteThisTurn = false
            noReexecuteReason = ""
        }
    }

    private val sessions = ConcurrentHashMap<String, SessionBucket>()
    @Volatile private var persistFile: File? = null
    private val persistLock = Any()

    /**
     * 可选挂接本地 JSON 持久化文件（例如 context.filesDir/context_facts_v1.json）。
     * 未挂接时仍作为纯内存会话引擎运行（兼容单元测试）。
     */
    fun attachPersistence(file: File, nowMs: Long = System.currentTimeMillis()) {
        synchronized(persistLock) {
            persistFile = file
            loadLocked(file, nowMs)
        }
    }

    private fun saveAsync() {
        val f = persistFile ?: return
        runCatching {
            synchronized(persistLock) {
                val root = JSONObject()
                sessions.forEach { (owner, b) ->
                    val arr = JSONArray()
                    val snapshot = synchronized(b) { b.facts.values.toList() }
                    snapshot.forEach { fact ->
                        arr.put(JSONObject()
                            .put("k", fact.key)
                            .put("v", fact.value)
                            .put("s", fact.source)
                            .put("t", fact.atMs)
                            .put("ttl", fact.ttlMs)
                            .put("ok", fact.valid)
                            .put("r", fact.invalidatedReason))
                    }
                    if (arr.length() > 0) root.put(owner, arr)
                }
                val tmp = File(f.parentFile, f.name + ".tmp")
                tmp.parentFile?.mkdirs()
                tmp.writeText(root.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(f)) {
                    f.writeText(root.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private fun loadLocked(file: File, nowMs: Long) {
        if (!file.exists() || !file.isFile) return
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val owner = keys.next()
                val arr = root.optJSONArray(owner) ?: continue
                val b = bucket(owner, nowMs)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val k = o.optString("k")
                    if (k.isBlank()) continue
                    val fact = TemporalFact(
                        key = k,
                        value = o.optString("v"),
                        source = o.optString("s"),
                        atMs = o.optLong("t", 0L),
                        ttlMs = o.optLong("ttl", 0L),
                        valid = o.optBoolean("ok", true),
                        invalidatedReason = o.optString("r")
                    )
                    if (fact.isFresh(nowMs)) b.put(fact, nowMs)
                }
            }
        }
    }

    private val COORDS_REGEX = Regex("""(-?\d{1,2}\.\d{3,})\s*[,，\s]\s*(-?\d{1,3}\.\d{3,})""")
    private val URL_REGEX = Regex("""https?://\S+""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val CITY_CORRECTION_REGEX = Regex("""(?:我在|其实在|不是这[里个]|换到|改成|纠正[为成]|定位错[了啦]?[，,、\s]*)(?:我在|在)?([\u4e00-\u9fa5]{2,12}(?:省|市|县|区|镇)?)""")
    private val CONFIRM_SHORT_SET = setOf(
        "打开了", "开了", "已打开", "已开启", "开启了",
        "允许了", "已允许", "给了", "授权了", "已授权",
        "开好了", "弄好了", "弄完了"
    )
    private val LOCATION_HINT_WORDS = listOf("位置", "定位", "gps", "权限", "天气", "预报")
    private val STATUS_HINT_WORDS = listOf("副屏", "vscreen", "电脑", "mcp", "连接", "在线", "离线")

    init {
        SessionScope.register("ContextFactEngine") { clearAll() }
    }

    private fun currentOwner(): String =
        SessionScope.currentOwner()?.takeIf { it.isNotBlank() } ?: "default"

    private fun bucket(owner: String, nowMs: Long): SessionBucket {
        val existing = sessions[owner]
        if (existing != null) return existing
        if (sessions.size >= MAX_SESSIONS) {
            val oldest = sessions.entries.minByOrNull { it.value.lastActiveMs }?.key
            if (oldest != null && oldest != owner) sessions.remove(oldest)
        }
        return sessions.getOrPut(owner) { SessionBucket().also { it.lastActiveMs = nowMs } }
    }

    /** 清理全部会话缓存（切对话/测试隔离用）。 */
    fun clearAll() {
        sessions.values.forEach { it.clear() }
        sessions.clear()
        saveAsync()
    }

    /** 清理指定会话。 */
    fun clearSession(owner: String = currentOwner()) {
        sessions[owner]?.clear()
        sessions.remove(owner)
    }

    /** 从已有历史冷启动回填最近几轮事实，避免切回旧对话或重启后 L1 为空。 */
    fun warmFromHistoryIfCold(
        history: List<Msg>,
        nowMs: Long = System.currentTimeMillis(),
        owner: String = currentOwner()
    ) {
        val b = bucket(owner, nowMs)
        if (!b.isEmpty()) return
        history.takeLast(14).forEach { msg ->
            val at = if (msg.at > 0L) msg.at else nowMs
            when (msg.role) {
                "user" -> observeUserTurn(msg.text, nowMs = at, owner = owner)
                "tool" -> observeToolOutcome(
                    toolName = "历史工具",
                    nameEn = inferToolNameEn(msg.text),
                    ok = !looksLikeToolFailure(msg.text),
                    rawText = msg.text,
                    nowMs = at,
                    owner = owner
                )
            }
        }
    }

    /** Mem0 抽取（用户侧）：确认 / 纠正（触发 Graphiti 失效）/ 吐槽叫停（触发本轮防重跑）。 */
    fun observeUserTurn(
        rawText: String,
        nowMs: Long = System.currentTimeMillis(),
        owner: String = currentOwner()
    ) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val b = bucket(owner, nowMs)
        // 每轮先重置本轮吐槽/叫停守卫，再按当前原话重新判定
        b.noReexecuteThisTurn = false
        b.noReexecuteReason = ""

        // 1) 吐槽/质问/叫停 -> 严禁本轮自动重跑工具
        if (FollowUpLogic.isNoRetryComplaint(text)) {
            b.noReexecuteThisTurn = true
            b.noReexecuteReason = cleanValue(text, 60)
            if (isExplicitStop(text)) {
                b.put(
                    TemporalFact(
                        key = "user.stop",
                        value = "用户已叫停：${cleanValue(text, 80)}",
                        source = SOURCE_USER_CORRECTION,
                        atMs = nowMs,
                        ttlMs = 30 * 60 * 1000L
                    ),
                    nowMs
                )
            }
            return
        }

        // 2) 用户确认（如「打开了」「允许了」「给了」）
        val bare = text.trimEnd('。', '！', '!', '，', ',', '啊', '呀', '啦', '呢', '吧')
        if (bare in CONFIRM_SHORT_SET || CONFIRM_SHORT_SET.any { bare.startsWith(it) && bare.length <= 12 }) {
            val active = b.activeFacts(nowMs)
            val mentionsLocation = LOCATION_HINT_WORDS.any { w ->
                active.any { w in it.value.lowercase() || w in it.key.lowercase() }
            }
            if (mentionsLocation) {
                b.put(
                    TemporalFact(
                        key = "permission.location",
                        value = "用户已确认打开/允许定位或位置权限（原话：${cleanValue(text, 40)}）",
                        source = SOURCE_USER_CONFIRM,
                        atMs = nowMs,
                        ttlMs = TTL_PERMISSION_MS
                    ),
                    nowMs
                )
                // 权限刚打开后，之前的定位失败冷却应立即失效，允许这一次真定位
                b.invalidatePrefix("tool.fail:locate", "用户已打开位置权限", nowMs)
                b.invalidatePrefix("tool.fail:get_location", "用户已打开位置权限", nowMs)
                b.invalidatePrefix("tool.fail:location", "用户已打开位置权限", nowMs)
            } else {
                b.put(
                    TemporalFact(
                        key = "user.confirm",
                        value = "用户已确认完成上一步操作（原话：${cleanValue(text, 40)}）",
                        source = SOURCE_USER_CONFIRM,
                        atMs = nowMs,
                        ttlMs = TTL_PERMISSION_MS
                    ),
                    nowMs
                )
            }
            return
        }

        // 3) 用户纠正地点/城市 -> 立即失效旧坐标、旧城市、旧天气，禁止新旧混报
        val lower = text.lowercase()
        val isCorrection = listOf("不是这个城市", "城市错了", "定位错了", "不对", "我在", "其实在", "换成", "改成")
            .any { it in lower }
        if (isCorrection) {
            val m = CITY_CORRECTION_REGEX.find(text)
            val correctedPlace = m?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (correctedPlace.length >= 2 &&
                (listOf("城市", "定位", "天气", "在").any { it in text } || b.get("location.city") != null || b.get("weather.summary") != null)
            ) {
                b.invalidate("location.city", "用户已纠正地点", nowMs)
                b.invalidate("location.coords", "用户已纠正地点", nowMs)
                b.invalidate("weather.summary", "地点已变更，旧天气失效", nowMs)
                b.put(
                    TemporalFact(
                        key = "location.city",
                        value = "$correctedPlace（用户纠正，优先于历史定位）",
                        source = SOURCE_USER_CORRECTION,
                        atMs = nowMs,
                        ttlMs = TTL_CORRECTION_MS
                    ),
                    nowMs
                )
            } else if (text.startsWith("不对") || "错了" in text) {
                b.put(
                    TemporalFact(
                        key = "user.correction",
                        value = cleanValue(text, 120),
                        source = SOURCE_USER_CORRECTION,
                        atMs = nowMs,
                        ttlMs = TTL_CORRECTION_MS
                    ),
                    nowMs
                )
            }
        }
        saveAsync()
    }

    /** Mem0 抽取（工具侧）：只保留确定结论+时间戳，不把整页原文/URL 灌入 L1。 */
    fun observeToolOutcome(
        toolName: String,
        nameEn: String,
        ok: Boolean,
        rawText: String,
        nowMs: Long = System.currentTimeMillis(),
        owner: String = currentOwner()
    ) {
        val b = bucket(owner, nowMs)
        val clean = cleanValue(rawText, MAX_VALUE_CHARS)
        val en = nameEn.trim().lowercase()
        val combined = "$toolName $en ${rawText.take(400)}".lowercase()

        if (!ok) {
            if (en.isNotBlank()) {
                b.put(
                    TemporalFact(
                        key = "tool.fail:$en",
                        value = "$toolName 失败：${clean.take(100)}",
                        source = SOURCE_TOOL_FAIL,
                        atMs = nowMs,
                        ttlMs = TTL_TOOL_FAIL_COOLDOWN_MS
                    ),
                    nowMs
                )
            }
            saveAsync()
            return
        }

        // 成功后自动解除该工具的失败冷却
        if (en.isNotBlank()) {
            b.invalidate("tool.fail:$en", "工具已成功恢复", nowMs)
        }

        // 1) 定位坐标 / 地址提取
        val coordMatch = COORDS_REGEX.find(rawText)
        if (coordMatch != null && (en.contains("locat") || en.contains("gps") || "经纬度" in rawText || "纬度" in rawText || "位置" in toolName)) {
            val coords = "${coordMatch.groupValues[1]}, ${coordMatch.groupValues[2]}"
            b.put(
                TemporalFact(
                    key = "location.coords",
                    value = coords,
                    source = SOURCE_TOOL_OK,
                    atMs = nowMs,
                    ttlMs = TTL_LOCATION_MS
                ),
                nowMs
            )
            // 如果没有更新的用户纠正，写入最新地址摘要
            val existingCity = b.get("location.city")
            val userCorrectedActive = existingCity != null &&
                existingCity.source == SOURCE_USER_CORRECTION &&
                existingCity.isFresh(nowMs)
            if (!userCorrectedActive) {
                b.put(
                    TemporalFact(
                        key = "location.city",
                        value = clean.take(120),
                        source = SOURCE_TOOL_OK,
                        atMs = nowMs,
                        ttlMs = TTL_LOCATION_MS
                    ),
                    nowMs
                )
            }
            return
        }

        // 2) 天气结果提取（如 open-meteo / weather / 天气预报）
        val looksWeather = en.contains("weather") || en.contains("meteo") ||
            ("weather_code" in combined || "温度" in combined || "降水" in combined || "℃" in rawText || "°c" in combined)
        if (looksWeather && clean.isNotBlank()) {
            b.put(
                TemporalFact(
                    key = "weather.summary",
                    value = clean.take(150),
                    source = SOURCE_TOOL_OK,
                    atMs = nowMs,
                    ttlMs = TTL_WEATHER_MS
                ),
                nowMs
            )
            return
        }

        // 3) 副屏 / 电脑 / 连接状态（短 TTL，以最新回执为准）
        if (STATUS_HINT_WORDS.any { it in combined }) {
            val key = if ("副屏" in combined || "vscreen" in combined) "status.vscreen" else "status.device"
            b.put(
                TemporalFact(
                    key = key,
                    value = clean.take(120),
                    source = SOURCE_TOOL_OK,
                    atMs = nowMs,
                    ttlMs = TTL_STATUS_MS
                ),
                nowMs
            )
            return
        }

        // 4) 通用工具成功摘要
        if (en.isNotBlank() && clean.isNotBlank()) {
            b.put(
                TemporalFact(
                    key = "tool.ok:$en",
                    value = "$toolName：${clean.take(110)}",
                    source = SOURCE_TOOL_OK,
                    atMs = nowMs,
                    ttlMs = TTL_TOOL_OK_MS
                ),
                nowMs
            )
        }
        saveAsync()
    }

    /** 当前轮是否为吐槽/质问/叫停（禁止盲目重跑工具）。 */
    fun shouldSuppressReexecute(owner: String = currentOwner()): Boolean =
        sessions[owner]?.noReexecuteThisTurn == true

    /** 查询指定工具是否仍在失败冷却期内。 */
    fun isInFailureCooldown(
        nameEn: String,
        nowMs: Long = System.currentTimeMillis(),
        owner: String = currentOwner()
    ): Boolean {
        val en = nameEn.trim().lowercase()
        if (en.isEmpty()) return false
        return sessions[owner]?.get("tool.fail:$en")?.isFresh(nowMs) == true
    }

    /** 查询指定主题（如 weather.summary / location.coords）是否已有未过期真结果。 */
    fun freshFact(
        key: String,
        nowMs: Long = System.currentTimeMillis(),
        owner: String = currentOwner()
    ): TemporalFact? = sessions[owner]?.get(key)?.takeIf { it.isFresh(nowMs) }

    /**
     * 只读结果新鲜复用查询：用于 ToolQueue 拦截重复的 locate / weather 联网请求。
     * 用户刚确认打开位置权限或刚纠正地点时，定位/天气事实已被主动失效，不会误拦。
     */
    fun freshReusableResultForTool(
        nameEn: String,
        toolName: String = "",
        nowMs: Long = System.currentTimeMillis(),
        owner: String = currentOwner()
    ): TemporalFact? {
        val en = nameEn.trim().lowercase()
        val tn = toolName.trim().lowercase()
        return when {
            en in setOf("locate", "get_location", "location", "gps") ||
                ("定位" in tn && "打开" !in tn && "设置" !in tn) ->
                freshFact("location.coords", nowMs, owner)
            en in setOf("weather", "get_weather", "open_meteo", "open-meteo") ->
                freshFact("weather.summary", nowMs, owner)
            else -> null
        }
    }

    /**
     * Letta L1 核心状态块：永远放在 system / contextHint 最前面。
     * 只输出当前仍有效的事实，绝不混入已过期/已失效的旧结论。
     */
    fun buildCoreBlock(
        currentUserText: String = "",
        nowMs: Long = System.currentTimeMillis(),
        owner: String = currentOwner()
    ): String {
        val b = sessions[owner] ?: return ""
        val active = b.activeFacts(nowMs)
        val suppress = b.noReexecuteThisTurn || (currentUserText.isNotBlank() && FollowUpLogic.isNoRetryComplaint(currentUserText))
        if (active.isEmpty() && !suppress) return ""

        val lines = mutableListOf<String>()
        if (suppress) {
            lines += "本轮守卫：用户正在催促、吐槽、质疑或叫停，直接简短回话/基于已有结论作答，严禁重复调用工具或重新定位重查。"
        }
        active.take(8).forEach { f ->
            val label = when (f.key) {
                "permission.location" -> "位置权限"
                "user.confirm" -> "用户确认"
                "user.stop" -> "任务叫停"
                "user.correction" -> "用户纠正"
                "location.coords" -> "当前坐标"
                "location.city" -> "当前地点"
                "weather.summary" -> "最新天气(有效)"
                "status.vscreen" -> "副屏状态"
                "status.device" -> "设备状态"
                else -> when {
                    f.key.startsWith("tool.fail:") -> "近期失败冷却(${f.key.removePrefix("tool.fail:")})"
                    f.key.startsWith("tool.ok:") -> "近期结果(${f.key.removePrefix("tool.ok:")})"
                    else -> f.key
                }
            }
            val ageSec = ((nowMs - f.atMs).coerceAtLeast(0L)) / 1000L
            val ageText = if (ageSec < 60L) "${ageSec}秒前" else "${ageSec / 60L}分钟前"
            lines += "$label[$ageText]：${f.value}"
        }
        return buildString {
            append("【L1核心状态·当前有效】")
            append(lines.joinToString("；"))
            append("。规则：先据此理解短句（如「打开了」「再试」「？」），已有有效结果直接复用不重查，旧的已失效地点/城市不得混报，工具原文与网址不上屏。")
        }.take(MAX_BLOCK_CHARS)
    }

    private fun isExplicitStop(text: String): Boolean =
        listOf("别查了", "不用查了", "别再查", "算了", "不用了", "停下", "别弄了", "不要弄了", "别试了", "不用试了")
            .any { it in text }

    private fun looksLikeToolFailure(text: String): Boolean {
        val t = text.lowercase()
        return listOf("失败", "错误", "超时", "未开启", "未授权", "权限不足", "error", "failed", "timeout")
            .any { it in t }
    }

    private fun inferToolNameEn(text: String): String {
        val t = text.lowercase()
        return when {
            "open-meteo" in t || "weather_code" in t || "天气" in t -> "weather"
            "定位" in t || COORDS_REGEX.containsMatchIn(text) -> "locate"
            "副屏" in t || "vscreen" in t -> "vscreen"
            else -> ""
        }
    }

    private fun cleanValue(raw: String, maxChars: Int): String {
        return raw.replace(URL_REGEX, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
            .take(maxChars)
    }
}
