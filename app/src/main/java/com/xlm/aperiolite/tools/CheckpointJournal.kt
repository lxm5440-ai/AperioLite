package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.Context
import com.xlm.aperiolite.core.AtomicFileStore
import com.xlm.aperiolite.data.LogRedact
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexCheckpointJournal1 by lazy { Regex("(?:/storage/emulated/0|/sdcard)" +
            "(/[^\\s\"'，。；、<>]+)") }
private val cachedRegexCheckpointJournal2 by lazy { Regex("(?:Download|Documents|DCIM|Pictures|Movies|" +
            "Music)/[^\\s\"'，。；、<>]+") }
private val cachedRegexCheckpointJournal3 by lazy { Regex("\\d{6,}") }

/**
 * 检查点撤销整轮（借鉴编码代理的 checkpoint 设计，只借
 * 设计不抄代码，能做多少做多少）：
 *
 * - 轮次 journal：写类工具（ToolRiskLevels 的 MUTATE /
 *   DANGER）真执行前，在 runToolSafely 统一入口记一条
 *   journal（轮次号 = 任务 Stop 令牌，同一轮多件工具
 *   同号），执行后回填成败；journal 落盘，进程重启后
 *   仍能撤销上一轮。
 * - before 镜像：从工具参数里认出目标文件，执行前复用
 *   ChangeReview.snapshot 留底（快照号记进 journal）；
 *   目标还不存在的记「原本没有」，撤销时删掉本轮新建的。
 * - 整轮撤销入口：「撤销整轮」工具按 journal 倒序恢复
 *   每个 before 镜像（后改的先恢复，最终回到轮次开始前）。
 * - 不可逆副作用明说：发送/拨号/终端命令/界面点击/
 *   偏好设置/外部服务这类不是文件镜像能回滚的，journal
 *   里逐条标注，撤销回执里逐条列出「没撤销什么」，
 *   不假装整轮全回去了。
 *
 * 做不到的部分（明说）：参数里认不出目标文件的写工具
 * 没有 before 镜像；目录过大（>200 个文件或 >50MB）
 * 不镜像；界面层若每批工具换一个 Stop 令牌，轮次就
 * 按批算（本文件只能改 tools/，改不了界面传令牌方式）。
 */
object CheckpointJournal {
    private const val MAX_ROUNDS = 20
    private const val MAX_MIRROR_FILES = 8
    private val SNAP_ID_RE = Regex("\\d{4}-\\d{6}-\\d{3}")

    private fun dir(ctx: Context) =
        File(ctx.filesDir, "ap1-checkpoint").apply { mkdirs() }

    private fun roundFile(ctx: Context, roundId: Long) =
        File(dir(ctx), "round-" + roundId + ".json")

    /* ---------- 纯逻辑：分类与路径认领 ---------- */

    /** 不参与 journal 的工具：撤销工具自己、变更审阅自己。 */
    fun excluded(nameEn: String): Boolean =
        nameEn in listOf("checkpoint_undo", "change_review")

    /** 写类才记 journal（只读/纯导航不记）。 */
    fun isWriteTool(tool: Tool): Boolean {
        val level = ToolRiskLevels.levelOf(tool)
        return (level == ToolRiskLevel.MUTATE ||
            level == ToolRiskLevel.DANGER) &&
            !excluded(tool.nameEn)
    }

    /**
     * 不可逆/非文件副作用说明：空串 = 纯文件类（有镜像
     * 就能回滚）。按工具名与参数关键词分类，宁可多标
     * 不可漏标——标了只是回执里多说一句，漏标是假装
     * 能撤销。
     */
    fun irreversibleNote(nameEn: String, arg: String): String {
        val n = nameEn.lowercase()
        return when {
            n.startsWith("browser_") || n.startsWith("pc_") ||
                n.startsWith("mcp_") ->
                "外部服务/网页/电脑操作，文件镜像回滚不了"
            n in listOf("terminal", "terminal_session",
                "root_cmd", "shizuku_cmd", "linux_env",
                "ssh_remote") || n.startsWith("script_") ||
                n == "userscript_manage" ->
                "命令/脚本执行，副作用未知，文件镜像回滚不了"
            listOf("send", "sms", "dial", "call", "share",
                "upload").any { it in n } ->
                "已发送/拨出/上传的内容收不回"
            listOf("generate_image", "generate_video").any {
                it in n } ->
                "生成已消耗额度/费用，撤销不退额度"
            listOf("install", "uninstall", "app_manager")
                .any { it in n } ->
                "应用安装/卸载/停止状态，文件镜像回滚不了"
            listOf("open_app", "app_operate", "ui_operate",
                "screen").any { it in n } ->
                "界面操作已发生，撤销不回退界面状态"
            listOf("reminder", "todo", "habit", "ledger",
                "bookmarks", "countdown", "pomodoro",
                "goal_plan", "coding_suite", "context_limiter",
                "custom_prompt", "workspace_bind", "chat_manage",
                "memory_tools", "skill_manage", "worldbook_manage",
                "qualifier", "agent_mode", "system_setting",
                "bluetooth", "dnd", "flashlight", "volume",
                "clipboard", "proactive", "per_app_notes",
                "capture_privacy", "app_snapshot_watch",
                "workflow").any { it in n } ->
                "应用内状态/设置变更，不是文件镜像能回滚的"
            else -> ""
        }
    }

    /**
     * 从参数文本里认候选目标路径（纯文本认领，不保证
     * 认全）：绝对存储路径、Download/Documents 等相对
     * 路径、工作区改文件的相对路径。返回去重后的候选串，
     * 调用方再解析成真文件并校验在手机存储内。
     */
    fun candidatePaths(nameEn: String, arg: String): List<String> {
        val out = LinkedHashSet<String>()
        cachedRegexCheckpointJournal1.findAll(arg)
            .forEach { out += it.value }
        cachedRegexCheckpointJournal2.findAll(arg)
            .forEach { out += it.value.trimEnd('.', '。') }
        if (nameEn == "workspace_edit") {
            val head = arg.lineSequence().firstOrNull()
                ?.trim().orEmpty()
            val rel = head.removePrefix("请帮我").removePrefix("帮我")
                .trim().removePrefix("工作区改文件")
                .removePrefix("工作区编辑").trim()
                .trim('「', '」', '"', '\'')
                .substringBefore(' ').trim()
            if (rel.isNotEmpty()) out += "workspace:" + rel
        }
        if (nameEn == "project_memory") out += "workspace:MEMORY.md"
        // /sdcard/Download/x 会同时命中绝对与相对两条规则，
        // 相对的那条是绝对路径的后缀时去掉，免得同一文件
        // 镜像两遍
        val list = out.toList()
        return list.filter { cand ->
            cand.startsWith("/") || cand.startsWith("workspace:") ||
                list.none { it.startsWith("/") &&
                    it.endsWith("/" + cand) }
        }
    }

    /* ---------- journal 存取 ---------- */

    data class Entry(
        val seq: Int, val at: Long, val toolName: String,
        val nameEn: String, val argRedacted: String,
        /** before 镜像快照号（ChangeReview）。 */
        val snapshotIds: List<String>,
        /** 执行前不存在、撤销时要删掉的路径。 */
        val absentPaths: List<String>,
        /** 没镜像成的原因（认不出目标/过大等），空=已镜像或无需。 */
        val mirrorNote: String,
        val irreversible: String,
        /** started / ok / failed */
        var status: String = "started"
    )

    data class Round(
        val roundId: Long, val startedAt: Long,
        val entries: MutableList<Entry>,
        var undoneAt: Long = 0L
    )

    private fun entryToJson(e: Entry): JSONObject = JSONObject()
        .put("seq", e.seq).put("at", e.at)
        .put("tool", e.toolName).put("nameEn", e.nameEn)
        .put("arg", e.argRedacted)
        .put("snapshots", JSONArray(e.snapshotIds))
        .put("absent", JSONArray(e.absentPaths))
        .put("mirrorNote", e.mirrorNote)
        .put("irreversible", e.irreversible)
        .put("status", e.status)

    private fun entryFromJson(o: JSONObject): Entry {
        fun strList(key: String): List<String> {
            val arr = o.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull {
                arr.optString(it).takeIf { s -> s.isNotEmpty() }
            }
        }
        return Entry(
            seq = o.optInt("seq", 0), at = o.optLong("at", 0L),
            toolName = o.optString("tool"),
            nameEn = o.optString("nameEn"),
            argRedacted = o.optString("arg"),
            snapshotIds = strList("snapshots"),
            absentPaths = strList("absent"),
            mirrorNote = o.optString("mirrorNote"),
            irreversible = o.optString("irreversible"),
            status = o.optString("status", "started"))
    }

    @Synchronized
    fun loadRound(ctx: Context, roundId: Long): Round? {
        val f = roundFile(ctx, roundId)
        if (!f.isFile) return null
        return runCatching {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            val arr = o.optJSONArray("entries") ?: JSONArray()
            Round(
                roundId = o.optLong("roundId", roundId),
                startedAt = o.optLong("startedAt", 0L),
                entries = (0 until arr.length()).mapNotNull {
                    arr.optJSONObject(it)?.let(::entryFromJson)
                }.toMutableList(),
                undoneAt = o.optLong("undoneAt", 0L))
        }.getOrNull()
    }

    @Synchronized
    private fun saveRound(ctx: Context, round: Round): Boolean {
        val o = JSONObject()
            .put("roundId", round.roundId)
            .put("startedAt", round.startedAt)
            .put("undoneAt", round.undoneAt)
            .put("entries", JSONArray().also { arr ->
                round.entries.forEach { arr.put(entryToJson(it)) }
            })
        return try {
            val f = roundFile(ctx, round.roundId)
            // 临时文件改名顶替，改名覆盖不了退回直写
            // （实现见 AtomicFileStore）
            val ok = AtomicFileStore.writeText(f, o.toString(),
                AtomicFileStore.Options(
                    rethrow = true,
                    replaceMode = AtomicFileStore
                        .ReplaceMode.RENAME_ONLY,
                    fallback = AtomicFileStore
                        .Fallback.DIRECT_WRITE))
            if (!ok) return false
            pruneRounds(ctx)
            true
        } catch (_: Exception) { false }
    }

    private fun pruneRounds(ctx: Context) {
        dir(ctx).listFiles()
            ?.filter { it.name.startsWith("round-") &&
                it.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_ROUNDS)
            ?.forEach { it.delete() }
    }

    /** 最近的轮次（新在前），撤销/查看用。 */
    fun recentRounds(ctx: Context): List<Round> =
        dir(ctx).listFiles()
            ?.filter { it.name.startsWith("round-") &&
                it.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            ?.mapNotNull { f ->
                f.name.removePrefix("round-")
                    .removeSuffix(".json").toLongOrNull()
                    ?.let { loadRound(ctx, it) }
            }.orEmpty()

    /* ---------- 执行前镜像 / 执行后回填 ---------- */

    /**
     * 写工具执行前调用：认目标文件、留 before 镜像、
     * 写 journal。任何一步失败都不拦工具执行（直接执行
     * 是规矩），只把没镜像成的原因记进 journal，撤销时
     * 明说。返回条目序号（回填用），非写工具返回 -1。
     */
    @Synchronized
    fun before(ctx: Context, tool: Tool, arg: String,
               roundId: Long): Int {
        if (!isWriteTool(tool)) return -1
        return try {
            val snapshots = mutableListOf<String>()
            val absent = mutableListOf<String>()
            var mirrorNote = ""
            val candidates = candidatePaths(tool.nameEn, arg)
            var mirrored = 0
            for (cand in candidates) {
                if (mirrored >= MAX_MIRROR_FILES) {
                    mirrorNote = "目标文件超过 " +
                        MAX_MIRROR_FILES + " 个，只镜像了前 " +
                        MAX_MIRROR_FILES + " 个"
                    break
                }
                val file = resolveCandidate(ctx, cand)
                    ?: continue
                when {
                    !file.exists() -> {
                        // 只对新建/写入类工具记「原本没有」：
                        // 删除类工具目标不存在时记了，撤销会
                        // 误删之后别人新建的同名文件
                        if (listOf("write", "create", "save",
                                "edit", "download", "generate",
                                "copy", "move", "make", "append",
                                "project_memory", "workspace_edit")
                                .any { it in tool.nameEn })
                            absent += file.absolutePath
                    }
                    file.isDirectory -> {
                        val count = countFiles(file, 201)
                        if (count > 200) mirrorNote =
                            "目录「" + file.name +
                                "」文件太多（>200），未做 before 镜像"
                        else {
                            val snap = ChangeReview.snapshot(
                                ctx, file)
                            val id = SNAP_ID_RE.find(snap.text)
                                ?.value
                            if (snap.ok && id != null) {
                                snapshots += id; mirrored++
                            } else mirrorNote =
                                "目录「" + file.name +
                                    "」镜像失败：" + snap.text
                        }
                    }
                    file.isFile -> {
                        if (WorkspaceFiles.isSecretFile(file.name)) {
                            mirrorNote = "「" + file.name +
                                "」是密钥类文件，不镜像"
                        } else {
                            val snap = ChangeReview.snapshot(
                                ctx, file)
                            val id = SNAP_ID_RE.find(snap.text)
                                ?.value
                            if (snap.ok && id != null) {
                                snapshots += id; mirrored++
                            } else mirrorNote =
                                "「" + file.name + "」镜像失败：" +
                                    snap.text
                        }
                    }
                }
            }
            val irreversible = irreversibleNote(tool.nameEn, arg)
            if (candidates.isEmpty() && irreversible.isEmpty() &&
                mirrorNote.isEmpty()) {
                mirrorNote = "参数里没认出目标文件，未做 before 镜像"
            }
            val round = loadRound(ctx, roundId)
                ?: Round(roundId, System.currentTimeMillis(),
                    mutableListOf())
            val entry = Entry(
                seq = round.entries.size + 1,
                at = System.currentTimeMillis(),
                toolName = tool.name, nameEn = tool.nameEn,
                argRedacted = LogRedact.redact(arg).take(200),
                snapshotIds = snapshots,
                absentPaths = absent,
                mirrorNote = mirrorNote,
                irreversible = irreversible)
            round.entries += entry
            saveRound(ctx, round)
            entry.seq
        } catch (_: Throwable) {
            // journal 坏了不拖死工具执行
            -1
        }
    }

    /** 执行后回填成败（序号来自 before，-1 表示没记）。 */
    @Synchronized
    fun after(ctx: Context, roundId: Long, seq: Int, ok: Boolean) {
        if (seq <= 0) return
        try {
            val round = loadRound(ctx, roundId) ?: return
            round.entries.firstOrNull { it.seq == seq }
                ?.status = if (ok) "ok" else "failed"
            saveRound(ctx, round)
        } catch (e: Throwable) { AppLog.swallowed("CheckpointJournal", e) }
    }

    private fun resolveCandidate(ctx: Context,
                                 cand: String): File? {
        if (cand.startsWith("workspace:")) {
            val root = boundWorkspace(ctx) ?: return null
            return WorkspaceFiles.resolveIn(
                root, cand.removePrefix("workspace:"))
        }
        return ap1StorageFile(cand)
    }

    private fun countFiles(dir: File, cap: Int): Int {
        var count = 0
        dir.walkTopDown().forEach { f ->
            if (f.isFile) {
                count++
                if (count >= cap) return count
            }
        }
        return count
    }

    /* ---------- 整轮撤销 ---------- */

    /**
     * 撤销一整轮：倒序恢复 before 镜像、删本轮新建文件，
     * 不可逆/没镜像成的逐条列出。已撤销过的轮次不重复
     * 撤销（防把撤销之后的新改动又盖掉）。
     */
    @Synchronized
    fun undoRound(ctx: Context, round: Round): ToolResult {
        if (round.undoneAt > 0) return ToolResult(false,
            "这一轮（" + fmtTime(round.startedAt) +
                "）已经撤销过了，不重复撤销")
        if (round.entries.isEmpty()) return ToolResult(false,
            "这一轮没有写工具记录，没什么可撤销")
        var restored = 0
        var deletedNew = 0
        val failed = mutableListOf<String>()
        val notUndone = mutableListOf<String>()
        for (entry in round.entries.asReversed()) {
            for (id in entry.snapshotIds.asReversed()) {
                val r = ChangeReview.undo(ctx, id)
                if (r.ok) restored++
                else failed += "「" + entry.toolName +
                    "」快照 " + id + " 恢复失败：" + r.text
            }
            for (path in entry.absentPaths) {
                val f = ap1StorageFile(path)
                when {
                    f == null -> failed += "「" + entry.toolName +
                        "」新建文件路径不在手机存储内，未删：" + path
                    !f.exists() -> Unit // 本来就没建出来
                    f.isFile && f.delete() -> deletedNew++
                    else -> failed += "「" + entry.toolName +
                        "」本轮新建的「" + f.name + "」删不掉"
                }
            }
            if (entry.irreversible.isNotEmpty())
                notUndone += "「" + entry.toolName + "」：" +
                    entry.irreversible
            if (entry.mirrorNote.isNotEmpty())
                notUndone += "「" + entry.toolName + "」：" +
                    entry.mirrorNote + "，这部分没法自动撤销"
            if (entry.status == "started")
                notUndone += "「" + entry.toolName +
                    "」执行结果没回填（可能中途被停/进程重启），" +
                    "副作用不确定"
        }
        // 有恢复失败就不标记已撤销：修好原因后可再说
        // 「撤销整轮」重试（已恢复的重复恢复无害）
        if (failed.isEmpty()) {
            round.undoneAt = System.currentTimeMillis()
            saveRound(ctx, round)
        }
        val sb = StringBuilder()
        sb.append("整轮撤销完成（轮次 ")
            .append(fmtTime(round.startedAt)).append("，共 ")
            .append(round.entries.size).append(" 件写工具）：")
            .append("恢复 before 镜像 ").append(restored)
            .append(" 份，删掉本轮新建文件 ").append(deletedNew)
            .append(" 个")
        if (failed.isNotEmpty()) sb.append("\n没撤销成 ")
            .append(failed.size).append(" 处：\n")
            .append(failed.joinToString("\n") { "- " + it })
        if (notUndone.isNotEmpty()) sb.append(
            "\n以下副作用撤销不回来（明说，不假装全回去了）：\n")
            .append(notUndone.distinct()
                .joinToString("\n") { "- " + it })
        return ToolResult(failed.isEmpty(), sb.toString())
    }

    fun describeRound(round: Round): String {
        val sb = StringBuilder()
        sb.append("轮次 ").append(fmtTime(round.startedAt))
            .append("（号 ").append(round.roundId).append("）")
            .append(if (round.undoneAt > 0) "，已撤销" else "")
            .append("，写工具 ").append(round.entries.size)
            .append(" 件：")
        round.entries.forEach { e ->
            sb.append("\n").append(e.seq).append(". 「")
                .append(e.toolName).append("」")
                .append(when (e.status) {
                    "ok" -> "成功"
                    "failed" -> "失败"
                    else -> "结果未回填"
                })
            if (e.snapshotIds.isNotEmpty()) sb.append("，镜像 ")
                .append(e.snapshotIds.size).append(" 份")
            if (e.absentPaths.isNotEmpty()) sb.append("，新建文件 ")
                .append(e.absentPaths.size).append(" 个")
            if (e.irreversible.isNotEmpty()) sb.append("，")
                .append(e.irreversible)
            if (e.mirrorNote.isNotEmpty()) sb.append("，")
                .append(e.mirrorNote)
        }
        return sb.toString()
    }

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
            .format(Date(ms))
}

/**
 * 整轮撤销入口：挂现有「变更审阅」插件包。不弹确认
 * （确认只留支付类）；撤销本身不进 journal。
 */
internal fun checkpointUndoTool() = Ap1Tool(
    "撤销整轮", "checkpoint_undo",
    "检查点：查看最近轮次的写工具 journal，或把最近一轮的" +
        "文件改动整轮撤销（恢复执行前镜像、删本轮新建文件；" +
        "发送/命令/设置等不可逆副作用会明说没撤销什么）。" +
        "例：「撤销整轮」「查看检查点」「撤销整轮 轮次号」",
    listOf("撤销整轮", "检查点", "整轮撤销"),
    Risk.SAFE, contentBody = true
) { ctx, text ->
    val t = text.trim()
    val rounds = CheckpointJournal.recentRounds(ctx)
    when {
        rounds.isEmpty() -> ToolResult(true,
            "还没有检查点记录。写类工具执行前会自动留 " +
                "before 镜像并记 journal，之后说「撤销整轮」" +
                "就能把那一轮文件改动退回去")
        listOf("查看", "列出", "看看").any { it in t } &&
            "撤销" !in t -> ToolResult(true,
            "最近检查点轮次共 " + rounds.size + " 轮：\n" +
                rounds.take(5).joinToString("\n\n") {
                    CheckpointJournal.describeRound(it)
                } + "\n说「撤销整轮」撤销最近一轮未撤销的")
        else -> {
            val idInText = cachedRegexCheckpointJournal3.find(t)?.value
                ?.toLongOrNull()
            val target = if (idInText != null)
                rounds.firstOrNull { it.roundId == idInText }
            else rounds.firstOrNull { it.undoneAt == 0L }
            when {
                idInText != null && target == null ->
                    ToolResult(false,
                        "没找到轮次号 " + idInText +
                            " 的检查点，未撤销。告诉我轮次号就行，" +
                            "不记得我先列给你看")
                target == null -> ToolResult(true,
                    "最近的轮次都已经撤销过了，没有可撤销的整轮")
                else -> CheckpointJournal.undoRound(ctx, target)
            }
        }
    }
}
