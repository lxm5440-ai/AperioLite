package com.xlm.aperiolite.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 限定词层（2026-12-17 用户点选方案）：三层分工——
 * 1 硬规矩写死在核心（付款确认/系统破坏拒绝/停止/工具真执行），
 *   限定词和记忆都改不了；
 * 2 限定词是用户亲手定的短规矩，带范围/重要程度/失效条件，
 *   每次走模型都注入；
 * 3 自动记忆是事实/偏好参考，与限定词冲突时以限定词为准。
 * 不恢复角色卡扮演：限定词只管怎么做事、怎么回复，不演人设。
 * 用户可自由添加任意条（封顶防把上下文塞爆），预置条目可改
 * 可删可关、可恢复默认。
 */
enum class QualifierScope(val label: String) {
    ALL("全部"), CHAT("聊天"), WORK("办事"),
    VOICE("语音"), BUILD("构建");

    companion object {
        fun of(name: String?): QualifierScope =
            entries.firstOrNull { it.name == name } ?: ALL
    }
}

enum class QualifierImportance(val label: String) {
    MUST("必须"), PREFER("尽量");

    companion object {
        fun of(name: String?): QualifierImportance =
            entries.firstOrNull { it.name == name } ?: PREFER
    }
}

/** 失效条件：长期一直生效；本次只在本次打开应用期间生效，
 *  应用进程重启后自动失效（不注入，界面里仍看得到可删）。 */
enum class QualifierExpiry(val label: String) {
    LONG("长期"), SESSION("本次");

    companion object {
        fun of(name: String?): QualifierExpiry =
            entries.firstOrNull { it.name == name } ?: LONG
    }
}

enum class QualifierSource(val label: String) {
    PRESET("预置"), USER("我加的"), IMPORTED("导入");

    companion object {
        fun of(name: String?): QualifierSource =
            entries.firstOrNull { it.name == name } ?: USER
    }
}

data class Qualifier(
    val id: String,
    val text: String,
    val scope: QualifierScope = QualifierScope.ALL,
    val importance: QualifierImportance = QualifierImportance.PREFER,
    val expiry: QualifierExpiry = QualifierExpiry.LONG,
    val enabled: Boolean = true,
    val source: QualifierSource = QualifierSource.USER,
    val presetKey: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
)

object Qualifiers {
    const val MAX_QUALIFIERS = 60
    const val MAX_TEXT = 240
    private const val HINT_MAX_CHARS = 1800

    /** 本次进程启动时刻：本次限定词只认这之后加的，
     *  进程重启后旧的本次条目自动失效。 */
    val sessionStartedAt: Long = System.currentTimeMillis()

    // 密钥类串不进限定词：限定词会进备份、会喂模型，
    // 密码密钥写进来等于到处发。命中直接拒加并明说。
    private val sensitive = Regex(
        "密码|口令|密钥|验证码|api\\s*key|access\\s*token|secret|" +
            "sk-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{8,}|" +
            "-----BEGIN|private\\s*key",
        RegexOption.IGNORE_CASE
    )

    /** 清洗一条限定词：压空格、去首尾标点、封顶；
     *  太短/敏感返回 null（调用方明说未添加）。 */
    fun cleanText(raw: String): String? {
        val text = raw.replace(Regex("\\s+"), " ").trim()
            .trim('。', '，', ',', '；', ';', '！', '!', '？', '?',
                '、', '：', ':', '"', '\'', '「', '」')
            .trim()
        if (text.length < 3 || sensitive.containsMatchIn(text))
            return null
        return if (text.length <= MAX_TEXT) text
        else text.take(MAX_TEXT)
    }

    fun normalize(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

    /** 预置：用户已亲口定下的规矩，可改可删可关。
     *  「除付款外不确认」与核心硬规矩同向，注入文案同时
     *  明说限定词关不掉付款确认/安全拒绝。 */
    fun presets(now: Long = 0L): List<Qualifier> = listOf(
        Qualifier("preset-full-answer",
            "说完整，不要只回几个字；一次说清现状、原因和下一步",
            QualifierScope.ALL, QualifierImportance.MUST,
            source = QualifierSource.PRESET,
            presetKey = "full-answer", createdAt = now, updatedAt = now),
        Qualifier("preset-chinese-gloss",
            "用中文回复，英文术语第一次出现要解释中文意思",
            QualifierScope.ALL, QualifierImportance.MUST,
            source = QualifierSource.PRESET,
            presetKey = "chinese-gloss", createdAt = now, updatedAt = now),
        Qualifier("preset-direct-address",
            "下载和地址给直达链接，并附可复制的纯文本地址，不要只让去应用商店搜",
            QualifierScope.ALL, QualifierImportance.MUST,
            source = QualifierSource.PRESET,
            presetKey = "direct-address", createdAt = now, updatedAt = now),
        Qualifier("preset-exact-counts",
            "进度汇报给精确计数：已做、已有或不成立、故意不做、未做，不要含糊说差不多",
            QualifierScope.WORK, QualifierImportance.MUST,
            source = QualifierSource.PRESET,
            presetKey = "exact-counts", createdAt = now, updatedAt = now),
        Qualifier("preset-finish-before-build",
            "先补完再构建：都加完优化完才构建，不半截交付、不突然说还差什么",
            QualifierScope.BUILD, QualifierImportance.MUST,
            source = QualifierSource.PRESET,
            presetKey = "finish-before-build",
            createdAt = now, updatedAt = now),
        Qualifier("preset-stable-fast-strong",
            "以稳、快、功能强为准；能直达就直达，不模拟一步步点界面",
            QualifierScope.ALL, QualifierImportance.PREFER,
            source = QualifierSource.PRESET,
            presetKey = "stable-fast-strong",
            createdAt = now, updatedAt = now),
        Qualifier("preset-no-confirm-except-payment",
            "除付款购买类外不确认、直接执行，语音也一样；付款购买和系统破坏仍按硬规矩",
            QualifierScope.WORK, QualifierImportance.MUST,
            source = QualifierSource.PRESET,
            presetKey = "no-confirm-except-payment",
            createdAt = now, updatedAt = now),
        Qualifier("preset-think-three-steps",
            "想一步想三步：提前想下游问题、备好退路、先验安装和验收路径",
            QualifierScope.ALL, QualifierImportance.PREFER,
            source = QualifierSource.PRESET,
            presetKey = "think-three-steps",
            createdAt = now, updatedAt = now),
        Qualifier("preset-no-empty-shell",
            "每个入口必须真能用，不做空架子；补不了就去掉并明说",
            QualifierScope.BUILD, QualifierImportance.MUST,
            source = QualifierSource.PRESET,
            presetKey = "no-empty-shell",
            createdAt = now, updatedAt = now)
    )

    /** 清洗清单：坏条目跳过、同文同范围去重留最新、封顶、
     *  编号撞车改号。一条坏不让整份陪葬。 */
    fun cleanList(list: List<Qualifier>): List<Qualifier> {
        val cleaned = list.mapNotNull { q ->
            cleanText(q.text)?.let { q.copy(text = it) }
        }.asReversed()
            .distinctBy { normalize(it.text) + "|" + it.scope.name }
            .asReversed().takeLast(MAX_QUALIFIERS)
        val seen = mutableSetOf<String>()
        var seq = 0
        return cleaned.map { q ->
            if (q.id.isNotBlank() && seen.add(q.id)) q
            else q.copy(id = "q-" + (++seq) + "-" +
                normalize(q.text).hashCode().toString(16))
                .also { seen += it.id }
        }
    }

    fun encode(list: List<Qualifier>): String {
        val a = JSONArray()
        cleanList(list).forEach { q ->
            a.put(JSONObject()
                .put("id", q.id).put("t", q.text)
                .put("scope", q.scope.name)
                .put("imp", q.importance.name)
                .put("exp", q.expiry.name)
                .put("on", q.enabled)
                .put("src", q.source.name)
                .put("pk", q.presetKey)
                .put("at", q.createdAt).put("up", q.updatedAt))
        }
        return a.toString()
    }

    /** 解码容错：整串坏返回空，单条坏跳过，枚举认不出退默认值，
     *  旧备份没有这个字段时调用方保留本机（不在这里处理）。 */
    fun decode(raw: String?): List<Qualifier> {
        if (raw.isNullOrBlank()) return emptyList()
        val a = try { JSONArray(raw) } catch (_: Exception) {
            return emptyList()
        }
        val out = mutableListOf<Qualifier>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val text = o.opt("t") as? String ?: continue
            if (text.isBlank()) continue
            out += Qualifier(
                id = o.optString("id"),
                text = text,
                scope = QualifierScope.of(o.optString("scope")),
                importance = QualifierImportance.of(o.optString("imp")),
                expiry = QualifierExpiry.of(o.optString("exp")),
                enabled = o.optBoolean("on", true),
                source = QualifierSource.of(o.optString("src")),
                presetKey = o.optString("pk"),
                createdAt = o.optLong("at"),
                updatedAt = o.optLong("up"))
        }
        return cleanList(out)
    }

    /** 恢复预置：缺的补回、被改过的预置条目还原默认文案并
     *  重新开启；用户自己加的原样保留。 */
    fun restorePresets(
        existing: List<Qualifier>, now: Long
    ): List<Qualifier> {
        val user = existing.filter { it.presetKey.isBlank() }
        val restored = presets(now).map { p ->
            val old = existing.firstOrNull {
                it.presetKey == p.presetKey }
            if (old == null) p
            else p.copy(createdAt = old.createdAt, updatedAt = now)
        }
        return cleanList(restored + user)
    }

    private val buildHints = listOf(
        "构建", "编译", "打包", "发版", "版本号", "签名", "增量更新")

    /** 当前场景适用的限定词：开启、没过期、范围对得上。
     *  构建类在聊天里提到构建时也带上（用户在聊天里交代
     *  构建规矩的场景很常见）；其余范围严格过滤。 */
    fun applicable(
        list: List<Qualifier>, scope: QualifierScope,
        query: String = "",
        sessionStart: Long = sessionStartedAt
    ): List<Qualifier> = list.filter { q ->
        q.enabled &&
            (q.expiry == QualifierExpiry.LONG ||
                q.createdAt >= sessionStart) &&
            (q.scope == QualifierScope.ALL || q.scope == scope ||
                (q.scope == QualifierScope.BUILD &&
                    buildHints.any { it in query }))
    }.sortedWith(
        compareBy<Qualifier> {
            if (it.importance == QualifierImportance.MUST) 0 else 1
        }.thenBy { it.createdAt })

    /**
     * 注入文案：标明层级和冲突优先级——硬规矩最高，限定词
     * 其次，记忆只是事实参考；用户当前明确说法可临时覆盖
     * 「尽量」级限定词，但覆盖不了「必须」级和硬规矩，
     * 限定词也关不掉付款确认/安全拒绝/停止。
     */
    fun hintForModel(
        list: List<Qualifier>, scope: QualifierScope,
        query: String = "",
        sessionStart: Long = sessionStartedAt
    ): String {
        val hit = applicable(list, scope, query, sessionStart)
        if (hit.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("用户限定词（用户亲手定的规矩，每次都按这个来；")
            .append("优先级：系统硬规矩最高，限定词其次，")
            .append("自动记忆只是事实参考、与限定词冲突时以限定词为准。")
            .append("用户当前明确说法可临时覆盖标「尽量」的限定词，")
            .append("但覆盖不了标「必须」的限定词，更覆盖不了硬规矩：")
            .append("付款购买确认、系统破坏拒绝、停止立刻停、")
            .append("工具必须真执行不许假成功，限定词关不掉这些）：")
        var total = sb.length
        hit.forEachIndexed { i, q ->
            val line = (i + 1).toString() + ".[" +
                q.importance.label + "]" + q.text + "；"
            if (total + line.length > HINT_MAX_CHARS && i > 0)
                return@forEachIndexed
            sb.append(line); total += line.length
        }
        return sb.toString()
    }

    /* ---------- 说话增删：解析与执行（纯逻辑可单测） ---------- */

    sealed class Command {
        data class Add(val text: String) : Command()
        data class Delete(val keyword: String) : Command()
        data class SetEnabled(
            val keyword: String, val enabled: Boolean) : Command()
        object ListAll : Command()
        object Restore : Command()
    }

    private val questionHints = listOf(
        "吗", "么", "？", "?", "怎么", "如何", "为什么",
        "什么意思", "是什么", "能不能", "可不可以")
    private val negationHeads = listOf(
        "不要", "别", "不用", "无需", "禁止", "不许", "不想",
        "取消", "先不")

    /**
     * 解析「记住这条限定：…/加一条限定词…/删掉限定词X/
     * 关掉限定词X/列出限定词/恢复默认限定词」。
     * 疑问句（怎么加限定词）和否定句（不要删掉限定词X）
     * 不误触发，返回 null 交回正常聊天/直达。
     */
    fun parseCommand(raw: String): Command? {
        var s = raw.trim().trim('。', '！', '!', '；', ';')
        if (s.isEmpty() || s.length > 500) return null
        s = s.removePrefix("请帮我").removePrefix("帮我")
            .removePrefix("麻烦你").removePrefix("请").trim()
        if ("限定" !in s) return null
        // 否定句首不执行：不要/别加、不要删、取消添加…
        if (negationHeads.any { s.startsWith(it) }) return null
        if (listOf("恢复默认限定词", "恢复限定词默认",
                "重置限定词").any { s.startsWith(it) })
            return Command.Restore
        if (s in listOf("限定词", "列出限定词", "查看限定词",
                "全部限定词", "限定词列表", "有哪些限定词",
                "限定词有哪些", "看看限定词"))
            return Command.ListAll
        // 疑问/概念问不执行（列出已在上面放行）
        if (questionHints.any { it in s }) return null
        val addHeads = listOf(
            "记住这条限定", "记住限定词", "加一条限定词",
            "添加一条限定词", "添加限定词", "新增限定词",
            "加限定词", "新加限定词", "记一条限定")
        for (head in addHeads) {
            if (s.startsWith(head)) {
                val body = s.removePrefix(head)
                    .trim().trim('：', ':', '，', ',', '「', '」')
                    .trim()
                return if (body.isEmpty()) null
                else Command.Add(body)
            }
        }
        val deleteHeads = listOf("删掉限定词", "删除限定词",
            "去掉限定词", "移除限定词")
        for (head in deleteHeads) {
            if (s.startsWith(head)) {
                val kw = s.removePrefix(head)
                    .trim().trim('：', ':', '「', '」', ' ')
                return Command.Delete(kw)
            }
        }
        val disableHeads = listOf("关掉限定词", "关闭限定词",
            "停用限定词", "禁用限定词")
        for (head in disableHeads) {
            if (s.startsWith(head)) {
                val kw = s.removePrefix(head)
                    .trim().trim('：', ':', '「', '」', ' ')
                return Command.SetEnabled(kw, false)
            }
        }
        val enableHeads = listOf("打开限定词", "开启限定词",
            "启用限定词")
        for (head in enableHeads) {
            if (s.startsWith(head)) {
                val kw = s.removePrefix(head)
                    .trim().trim('：', ':', '「', '」', ' ')
                return Command.SetEnabled(kw, true)
            }
        }
        return null
    }

    /** 按关键词找条目：支持「第N条」序号；子串命中多条
     *  全部返回，调用方明说候选不猜着删。 */
    fun matchKeyword(
        list: List<Qualifier>, keyword: String
    ): List<Qualifier> {
        val kw = keyword.trim().trim('「', '」', '"', '\'')
        if (kw.isBlank()) return emptyList()
        Regex("^第\\s*(\\d+)\\s*条$").find(kw)?.let { m ->
            val idx = m.groupValues[1].toIntOrNull() ?: 0
            return list.getOrNull(idx - 1)?.let { listOf(it) }
                ?: emptyList()
        }
        val normKw = normalize(kw)
        if (normKw.isEmpty()) return emptyList()
        val exact = list.filter { normalize(it.text) == normKw }
        if (exact.isNotEmpty()) return exact
        return list.filter { normalize(it.text).contains(normKw) }
    }

    data class Applied(
        val list: List<Qualifier>,
        val message: String,
        val changed: Boolean
    )

    /** 界面自由添加：任意文本+范围/重要程度/失效选择。
     *  太短/敏感/重复/满额都明说未添加，不假成功。 */
    fun add(
        list: List<Qualifier>, rawText: String,
        scope: QualifierScope, importance: QualifierImportance,
        expiry: QualifierExpiry, now: Long
    ): Applied {
        val text = cleanText(rawText)
            ?: return Applied(list,
                "这条没加上：太短或带密码密钥类内容，限定词不存这类。未添加",
                false)
        if (list.size >= MAX_QUALIFIERS) return Applied(list,
            "限定词已满 " + MAX_QUALIFIERS + " 条，先删几条再加。未添加",
            false)
        if (list.any {
                normalize(it.text) == normalize(text) &&
                    it.scope == scope
            }) return Applied(list,
            "这条限定词已经有了：「" + text.take(80) + "」", false)
        val item = Qualifier(
            id = "q-" + now + "-" +
                normalize(text).hashCode().toString(16),
            text = text, scope = scope, importance = importance,
            expiry = expiry, source = QualifierSource.USER,
            createdAt = now, updatedAt = now)
        return Applied(cleanList(list + item),
            "限定词已添加：「" + text.take(120) + "」", true)
    }

    /** 界面编辑一条：改文本/范围/重要程度/失效，来源与
     *  开关保留；改成与另一条同文同范围时明说未保存。 */
    fun edit(
        list: List<Qualifier>, id: String, rawText: String,
        scope: QualifierScope, importance: QualifierImportance,
        expiry: QualifierExpiry, now: Long
    ): Applied {
        val old = list.firstOrNull { it.id == id }
            ?: return Applied(list, "这条限定词已经不在了，未保存", false)
        val text = cleanText(rawText)
            ?: return Applied(list,
                "没保存：太短或带密码密钥类内容，限定词不存这类", false)
        if (list.any {
                it.id != id &&
                    normalize(it.text) == normalize(text) &&
                    it.scope == scope
            }) return Applied(list,
            "没保存：已经有同文同范围的限定词了", false)
        return Applied(
            list.map {
                if (it.id == id) old.copy(
                    text = text, scope = scope,
                    importance = importance, expiry = expiry,
                    updatedAt = now)
                else it
            },
            "限定词已保存：「" + text.take(120) + "」", true)
    }

    /** 执行一条限定词命令并给回执文案；不确定指哪条时
     *  列候选、一条不动，不假成功。 */
    fun applyCommand(
        list: List<Qualifier>, cmd: Command, now: Long,
        sessionStart: Long = sessionStartedAt
    ): Applied = when (cmd) {
        is Command.Add -> {
            val text = cleanText(cmd.text)
            when {
                text == null -> Applied(list,
                    "这条没加上：太短或带密码密钥类内容，限定词不存这类。未添加",
                    false)
                list.size >= MAX_QUALIFIERS -> Applied(list,
                    "限定词已满 " + MAX_QUALIFIERS +
                        " 条，先删几条再加。未添加", false)
                list.any {
                    normalize(it.text) == normalize(text) &&
                        it.scope == QualifierScope.ALL
                } -> Applied(list,
                    "这条限定词已经有了：「" + text.take(80) + "」",
                    false)
                else -> {
                    val item = Qualifier(
                        id = "q-" + now + "-" +
                            normalize(text).hashCode().toString(16),
                        text = text,
                        createdAt = now, updatedAt = now)
                    Applied(cleanList(list + item),
                        "限定词已添加：「" + text.take(120) +
                            "」（全部范围·尽量·长期，记忆界面可改）",
                        true)
                }
            }
        }
        is Command.Delete -> {
            val hit = matchKeyword(list, cmd.keyword)
            when {
                cmd.keyword.isBlank() -> Applied(list,
                    "没说清删哪条限定词，未删除。说「列出限定词」看清单",
                    false)
                hit.isEmpty() -> Applied(list,
                    "没找到带「" + cmd.keyword.take(40) +
                        "」的限定词，未删除", false)
                hit.size > 1 -> Applied(list,
                    "带「" + cmd.keyword.take(40) + "」的限定词有 " +
                        hit.size + " 条，不确定删哪条，未删除：\n" +
                        hit.joinToString("\n") {
                            "- " + it.text.take(80) } +
                        "\n说具体点，或说「删掉限定词第N条」",
                    false)
                else -> Applied(
                    list.filter { it.id != hit[0].id },
                    "限定词已删除：「" + hit[0].text.take(120) + "」",
                    true)
            }
        }
        is Command.SetEnabled -> {
            val hit = matchKeyword(list, cmd.keyword)
            val verb = if (cmd.enabled) "打开" else "关掉"
            when {
                cmd.keyword.isBlank() -> Applied(list,
                    "没说清" + verb + "哪条限定词，未改动", false)
                hit.isEmpty() -> Applied(list,
                    "没找到带「" + cmd.keyword.take(40) +
                        "」的限定词，未改动", false)
                hit.size > 1 -> Applied(list,
                    "带「" + cmd.keyword.take(40) + "」的限定词有 " +
                        hit.size + " 条，不确定" + verb +
                        "哪条，未改动：\n" +
                        hit.joinToString("\n") {
                            "- " + it.text.take(80) },
                    false)
                hit[0].enabled == cmd.enabled -> Applied(list,
                    "这条限定词本来就" +
                        (if (cmd.enabled) "开着" else "关着") +
                        "：「" + hit[0].text.take(80) + "」", false)
                else -> Applied(
                    list.map {
                        if (it.id == hit[0].id)
                            it.copy(enabled = cmd.enabled,
                                updatedAt = now)
                        else it
                    },
                    "限定词已" + verb + "：「" +
                        hit[0].text.take(120) + "」", true)
            }
        }
        is Command.ListAll -> {
            if (list.isEmpty()) Applied(list,
                "现在没有限定词。说「加一条限定词 …」就能加，" +
                    "或去记忆界面添加", false)
            else Applied(list,
                "限定词共 " + list.size + " 条：\n" +
                    list.mapIndexed { i, q ->
                        (i + 1).toString() + ". " +
                            (if (q.enabled) "" else "（关）") +
                            "[" + q.scope.label + "·" +
                            q.importance.label + "·" +
                            q.expiry.label + "] " + q.text
                    }.joinToString("\n"), false)
        }
        is Command.Restore -> {
            val restored = restorePresets(list, now)
            Applied(restored,
                "预置限定词已恢复默认（共 " + presets().size +
                    " 条），你自己加的保留。现有 " +
                    restored.size + " 条", true)
        }
    }
}
