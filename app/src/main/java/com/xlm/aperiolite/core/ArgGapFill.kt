package com.xlm.aperiolite.core

import org.json.JSONObject

/**
 * 模型填参数时，代码能确定性补上的不让模型猜。
 *
 * AP 的真实形状先说清：工具执行吃的是文本
 * （Tool.run(ctx, text)），模型给的结构化参数在
 * toolFromModelCall 里归一成文本；附图走
 * AttachedImageHolder（本条消息附的图，5 分钟新鲜期，
 * 改图工具自己取），空参内容型工具拿用户原话兜底。
 * 本文件管的是结构化参数这一层里三件确定的事：
 * 1. 模型自带的「已确认付款」类字段一律剥掉——真确认
 *    只由界面点击注入，模型说了不算（生产已在用）；
 * 2. 参数缺图片/文件/视频路径时，用本条附带的、没有
 *    就用最近一份补，并回显来源，不让模型编路径；
 * 3. 补完还缺，只精准重试 1 次、再缺只问用户 1 个点，
 *    不整篇重发、不教用户换说法。
 */
data class TurnMaterial(
    val attachedImagePath: String? = null,
    val lastImagePath: String? = null,
    val attachedFilePath: String? = null,
    val lastFilePath: String? = null,
    val attachedVideoPath: String? = null,
    val lastVideoPath: String? = null,
    val lastOutputPath: String? = null,
    val lastOutputText: String? = null)

data class FilledArgs(
    val args: JSONObject,
    /** 补了什么的回显（如「已使用本条消息附带的图片」），
     *  给用户看，让他知道用的是哪一份。 */
    val filledNotes: List<String>,
    /** 补完还缺的必填字段。 */
    val stillMissing: List<String>,
    /** 被剥掉的模型伪造确认字段。 */
    val strippedConfirms: List<String>)

object ArgGapFill {
    /** 模型无权自带的确认字段：出现即剥，永不采信。 */
    val FAKE_CONFIRM_FIELDS = listOf(
        "confirmedPayment", "paymentConfirmed", "confirmed",
        "userConfirmed", "confirmPayment", "paid")

    // 同一种素材模型可能填的字段名，逐个认，别只认一个
    private val IMAGE_KEYS = listOf(
        "imagePath", "image_path", "photoPath", "picturePath")
    private val FILE_KEYS = listOf(
        "filePath", "file_path", "path", "documentPath")
    private val VIDEO_KEYS = listOf(
        "videoPath", "video_path", "mediaPath", "media_path")
    private val OUTPUT_KEYS = listOf(
        "lastOutputPath", "outputPath", "resultPath")
    private val TEXT_KEYS = listOf("lastOutputText", "prevText")

    fun fill(rawArgs: JSONObject, requiredFields: Set<String>,
             material: TurnMaterial): FilledArgs {
        val out = JSONObject(rawArgs.toString())
        val notes = mutableListOf<String>()
        val stripped = mutableListOf<String>()
        for (f in FAKE_CONFIRM_FIELDS)
            if (out.has(f)) { out.remove(f); stripped += f }
        // 参数文本里混的付款确认标记同样剥（防模型伪造已确认）
        for (k in listOf("text", "input", "content")) {
            val v = out.optString(k)
            if (v.contains("[已确认付款]"))
                out.put(k, v.replace("[已确认付款]", "").trim())
        }
        fun blank(key: String): Boolean =
            !out.has(key) || out.isNull(key) ||
                out.optString(key).isBlank()
        // 只补工具真要的字段（必填或模型已留了空位），
        // 不往参数里乱塞用不上的路径；本条附带的优先，
        // 没有才用最近一份，两种都回显来源
        fun fillFrom(keys: List<String>, attached: String?,
                     recent: String?, label: String) {
            for (key in keys) {
                if (key !in requiredFields && !out.has(key)) continue
                if (!blank(key)) continue
                when {
                    !attached.isNullOrBlank() -> {
                        out.put(key, attached)
                        notes += "已使用本条消息附带的" + label
                    }
                    !recent.isNullOrBlank() -> {
                        out.put(key, recent)
                        notes += "没附新" + label +
                            "，已自动使用最近一份"
                    }
                }
            }
        }
        fillFrom(IMAGE_KEYS, material.attachedImagePath,
            material.lastImagePath, "图片")
        fillFrom(VIDEO_KEYS, material.attachedVideoPath,
            material.lastVideoPath, "视频")
        fillFrom(FILE_KEYS, material.attachedFilePath,
            material.lastFilePath, "文件")
        fillFrom(OUTPUT_KEYS, null,
            material.lastOutputPath, "上一轮结果文件")
        // 上一轮结果文本：只补明确要求的字段，不塞正文
        for (key in TEXT_KEYS) {
            if ((key in requiredFields || out.has(key)) &&
                blank(key) &&
                !material.lastOutputText.isNullOrBlank()) {
                out.put(key, material.lastOutputText.take(4000))
                notes += "已带上上一轮结果"
            }
        }
        val missing = requiredFields.filter { blank(it) }
        return FilledArgs(out, notes.distinct(), missing, stripped)
    }

    /** 缺参时给模型的一次精准纠错：只点缺的字段，
     *  不整篇重发；用户没提供的许编造这条写死。 */
    fun oneRetryHint(toolName: String,
                     missingFields: List<String>): String =
        "调用 " + toolName + " 缺少必要参数：" +
            missingFields.joinToString("、") +
            "。请只补齐这些字段后重新调用一次；" +
            "用户确实没提供就不要编造。"

    /** 纠错后还缺：只问用户 1 个点，说人话，
     *  发来就能直接办，不教换说法。 */
    fun askForOneGap(toolLabel: String,
                     missingFields: List<String>): String {
        val first = missingFields.firstOrNull() ?: "要办的信息"
        val human = when (first) {
            in IMAGE_KEYS -> "哪张图片"
            in VIDEO_KEYS -> "哪个视频"
            in FILE_KEYS -> "哪个文件"
            "text", "content", "input" -> "要处理的内容"
            "app", "app_name", "name" -> "哪个应用"
            else -> first
        }
        return "「" + toolLabel + "」还差" + human +
            "，发我就能直接办。"
    }
}

/**
 * 同一件别办两遍（填入/录入最怕重复）。
 * - 同工具同内容短窗内刚成功过，不重复执行；
 * - 会改真数据的操作超时，先核对再决定重试，
 *   不盲目重跑，免得重复录入；
 * - 填入成没成以回执/回读为准，空握手只说明连通，
 *   不算填进去了。
 * 纯判定，执行层（runToolSafely）调用；进程内有效。
 */
object RepeatRunGuard {
    const val RECENT_WINDOW_MS = 90_000L
    private data class Entry(val atMs: Long, val ok: Boolean)
    private val entries = HashMap<String, Entry>()

    /** 同一件的指纹：工具名+内容归一（空白压成一个空格）。 */
    fun fingerprint(toolNameEn: String, arg: String): String =
        toolNameEn + "|" + arg.trim()
            .replace(Regex("\\s+"), " ").take(300)

    /** true=刚成功办过同一件，不重复执行。 */
    @Synchronized
    fun justSucceeded(key: String,
                      now: Long = System.currentTimeMillis()): Boolean {
        val e = entries[key] ?: return false
        if (now - e.atMs > RECENT_WINDOW_MS) {
            entries.remove(key); return false
        }
        return e.ok
    }

    @Synchronized
    fun record(key: String, ok: Boolean,
               now: Long = System.currentTimeMillis()) {
        entries[key] = Entry(now, ok)
        if (entries.size > 300)
            entries.entries.removeAll {
                now - it.value.atMs > RECENT_WINDOW_MS }
    }

    @Synchronized
    fun clear() = entries.clear()

    /** 防重复只管录入/导入/外装插件：重复录入最伤；
     *  普通重复指令（再删一次/再提醒）是用户真要的，不拦。 */
    fun guardApplies(toolNameEn: String): Boolean {
        val n = toolNameEn.lowercase()
        return n.startsWith("script_") ||
            listOf("record", "entry", "import", "register")
                .any { it in n }
    }

    /** 会不会改真数据：写/删/发/录入类超时不许直接重试，
     *  可能已经生效了，先核对。 */
    fun changesRealData(toolNameEn: String): Boolean {
        val n = toolNameEn.lowercase()
        if (n.startsWith("script_")) return true
        return listOf("delete", "remove", "send", "write",
            "edit", "create", "save", "install", "record",
            "entry", "import", "upload", "pay", "order")
            .any { it in n }
    }

    /** 超时后说的话：改真数据的先核对、不假报、不盲重试；
     *  只读的明说没办成、可以再试。 */
    fun timeoutCheckText(toolLabel: String,
                         changesData: Boolean): String =
        if (changesData)
            "「" + toolLabel + "」超时了，还没确认办成。" +
                "这类操作可能已经生效，我先核对结果再决定" +
                "要不要重试，不直接重跑免得重复录入。"
        else
            "「" + toolLabel + "」超时了，没办成，可以再试一次。"

    /**
     * 填入成功判定：空握手/文件存在/连通只说明通道在，
     * 不算填进去了；必须有回执或回读证据（结果里带
     * 已填内容或回执字样）才算数，绝不假报成功。
     */
    fun fillReceiptSeen(resultText: String,
                        contentHint: String = ""): Boolean {
        val t = resultText.trim()
        if (t.isEmpty()) return false
        if (listOf("握手", "已连通", "文件存在", "连接成功")
                .any { it in t } &&
            listOf("已填", "已录", "已登记", "回执", "已保存",
                "成功录入").none { it in t })
            return false
        if (contentHint.isNotBlank() &&
            contentHint.take(12) in t) return true
        return listOf("已填入", "已录入", "已登记", "回执",
            "已保存", "录入成功", "登记成功").any { it in t }
    }
}

/**
 * 工具结果分两路给：给模型的保留失败恢复指导（它靠
 * 这个换方法重试），给用户上屏/朗读的剥掉内部过程。
 * 剥的口径复用 AP 已有的 stripInternalHints，这里只
 * 补剥追问承接的内部标记（【上一轮摘要】【本轮追问】），
 * 统一入口防各条路径漏剥、内部提示外露。
 */
object ResultAudience {
    private val FOLLOW_UP_MARKERS = listOf(
        Regex("【上一轮摘要】[^\\n]*\\n?"),
        Regex("【本轮追问】[^\\n]*\\n?"))

    fun forScreen(text: String): String {
        var t = com.xlm.aperiolite.tools.stripInternalHints(text)
        for (p in FOLLOW_UP_MARKERS) t = t.replace(p, "")
        return t.replace(Regex("\\n{3,}"), "\n\n").trim()
    }

    fun keepForModel(text: String): String = text.trim()
}
