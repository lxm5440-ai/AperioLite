package com.xlm.aperiolite.core

import org.json.JSONObject

/**
 * Top3 参数自动补齐+单次纠错（2026-12-22 Gemini+克劳德评审）。
 * 能由代码确定性得到的参数一律不让模型填：附件、最近文件、
 * 上一轮结果由代码补齐并回显来源；模型自带支付确认一律剥离
 * （真确认只由界面点击注入）；缺参只精准重试 1 次，
 * 仍缺只问用户 1 个点，不整篇重发、不教换说法。
 */
data class TurnArtifacts(
    val attachedImagePath: String? = null,
    val lastImagePath: String? = null,
    val attachedFilePath: String? = null,
    val lastFilePath: String? = null,
    val attachedVideoPath: String? = null,
    val lastVideoPath: String? = null,
    val lastOutputPath: String? = null,
    val lastOutputText: String? = null)

data class BackfillResult(
    val args: JSONObject,
    /** 补齐来源回显（如「已使用本条消息附带的图片」）。 */
    val autoFilledNotes: List<String>,
    val missingRequired: List<String>,
    /** 被剥离的模型伪造确认字段。 */
    val strippedConfirmFields: List<String>)

object ArgBackfill {
    /** 模型无权自带的确认字段：出现即剥离，永不采信。 */
    val CONFIRM_FIELDS = listOf(
        "confirmedPayment", "paymentConfirmed", "confirmed",
        "userConfirmed", "confirmPayment", "paid")

    private val IMAGE_KEYS = listOf(
        "imagePath", "image_path", "photoPath", "picturePath")
    private val FILE_KEYS = listOf(
        "filePath", "file_path", "path", "documentPath")
    private val VIDEO_KEYS = listOf(
        "videoPath", "video_path", "mediaPath", "media_path")
    private val OUTPUT_KEYS = listOf(
        "lastOutputPath", "outputPath", "resultPath")
    private val TEXT_KEYS = listOf("lastOutputText", "prevText")

    fun apply(rawArgs: JSONObject, requiredFields: Set<String>,
              ctx: TurnArtifacts): BackfillResult {
        val out = JSONObject(rawArgs.toString())
        val notes = mutableListOf<String>()
        val stripped = mutableListOf<String>()
        for (f in CONFIRM_FIELDS)
            if (out.has(f)) { out.remove(f); stripped += f }
        // 参数文本里的付款确认标记同样剥（防模型伪造已确认）
        for (k in listOf("text", "input", "content")) {
            val v = out.optString(k)
            if (v.contains("[已确认付款]"))
                out.put(k, v.replace("[已确认付款]", "").trim())
        }
        fun blank(key: String): Boolean =
            !out.has(key) || out.isNull(key) ||
                out.optString(key).isBlank()
        fun fill(keys: List<String>, attached: String?,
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
        fill(IMAGE_KEYS, ctx.attachedImagePath,
            ctx.lastImagePath, "图片")
        fill(VIDEO_KEYS, ctx.attachedVideoPath,
            ctx.lastVideoPath, "视频")
        fill(FILE_KEYS, ctx.attachedFilePath,
            ctx.lastFilePath, "文件")
        fill(OUTPUT_KEYS, null, ctx.lastOutputPath, "上一轮结果文件")
        // 上一轮结果文本：只补明确要求的字段，不塞正文
        for (key in TEXT_KEYS) {
            if ((key in requiredFields || out.has(key)) &&
                blank(key) && !ctx.lastOutputText.isNullOrBlank()) {
                out.put(key, ctx.lastOutputText.take(4000))
                notes += "已带上上一轮结果"
            }
        }
        val missing = requiredFields.filter { blank(it) }
        return BackfillResult(out, notes.distinct(), missing, stripped)
    }

    /** 单次精准纠错提示：只点缺失字段+合法示例，不整篇重发。 */
    fun retryHint(toolName: String,
                  missingFields: List<String>): String =
        "调用 " + toolName + " 缺少必要参数：" +
            missingFields.joinToString("、") +
            "。请只补齐这些字段后重新调用一次；" +
            "用户确实没提供就不要编造。"

    /** 纠错后仍缺：只问 1 个点，说人话。 */
    fun askOneMissing(toolLabel: String,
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
 * 执行防重复/超时核对（克劳德独有点）：
 * - 同工具同参短窗内不重复执行（成功过更不重跑）；
 * - 有副作用操作超时先核对再重试，不盲目重跑防重复录入；
 * - 空握手只说明文件在，填入成功以回执/回读为准。
 * 纯判定逻辑，执行层调用；进程内有效。
 */
object ExecutionDedupe {
    const val WINDOW_MS = 90_000L
    private data class Entry(val atMs: Long, val ok: Boolean)
    private val entries = HashMap<String, Entry>()

    fun keyFor(toolNameEn: String, arg: String): String =
        toolNameEn + "|" + arg.trim()
            .replace(Regex("\\s+"), " ").take(300)

    /** true=刚成功办过同一件，不重复执行。 */
    @Synchronized
    fun alreadyDone(key: String,
                    now: Long = System.currentTimeMillis()): Boolean {
        val e = entries[key] ?: return false
        if (now - e.atMs > WINDOW_MS) {
            entries.remove(key); return false
        }
        return e.ok
    }

    @Synchronized
    fun record(key: String, ok: Boolean,
               now: Long = System.currentTimeMillis()) {
        entries[key] = Entry(now, ok)
        if (entries.size > 300)
            entries.entries.removeAll { now - it.value.atMs > WINDOW_MS }
    }

    @Synchronized
    fun clear() = entries.clear()

    /** 防重复只管录入/导入/外装插件：重复录入最伤，
     *  普通重复指令（再删一次/再提醒）不拦。 */
    fun dedupeApplies(toolNameEn: String): Boolean {
        val n = toolNameEn.lowercase()
        return n.startsWith("script_") ||
            listOf("record", "entry", "import", "register")
                .any { it in n }
    }

    /** 有副作用判定：写/删/发/录入类超时不许直接重试。 */
    fun hasSideEffect(toolNameEn: String): Boolean {
        val n = toolNameEn.lowercase()
        if (n.startsWith("script_")) return true
        return listOf("delete", "remove", "send", "write",
            "edit", "create", "save", "install", "record",
            "entry", "import", "upload", "pay", "order")
            .any { it in n }
    }

    /** 超时后给用户/模型的话：先核对，不假报、不盲重试。 */
    fun timeoutVerifyText(toolLabel: String,
                          sideEffect: Boolean): String =
        if (sideEffect)
            "「" + toolLabel + "」超时了，还没确认办成。" +
                "这类操作可能已经生效，我先核对结果再决定" +
                "要不要重试，不直接重跑免得重复录入。"
        else
            "「" + toolLabel + "」超时了，没办成，可以再试一次。"

    /**
     * 填入成功判定：空握手/文件存在不算成功，
     * 必须有回执或回读证据（结果里带已填内容/回执字样）。
     */
    fun entryConfirmed(resultText: String,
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
 * 工具结果分两路（克劳德独有点）：给模型保留失败恢复指导，
 * 给用户剥内部过程。复用既有 stripInternalHints 口径，
 * 这里统一入口防各路径漏剥。
 */
object ToolResultRoutes {
    private val INTERNAL_PATTERNS = listOf(
        Regex("【失败恢复】[^\\n]*(\\n(?!\\d+\\. 「)[^\\n]*)*"),
        Regex("\\n?（系统计数：[^）]*）"),
        Regex("【上一轮摘要】[^\\n]*\\n?"),
        Regex("【本轮追问】[^\\n]*\\n?"))

    fun forUser(text: String): String {
        var t = text
        for (p in INTERNAL_PATTERNS) t = t.replace(p, "")
        return t.replace(Regex("\\n{3,}"), "\n\n").trim()
    }

    fun forModel(text: String): String = text.trim()
}
