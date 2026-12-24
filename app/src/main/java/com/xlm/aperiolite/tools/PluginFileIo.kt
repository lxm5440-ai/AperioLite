package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.AppLog

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.xlm.aperiolite.core.AtomicFileStore
import com.xlm.aperiolite.core.Plugin
import com.xlm.aperiolite.core.PluginManifest
import com.xlm.aperiolite.data.Store
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexPluginFileIo1 by lazy { Regex("[\\\\/:*?\"<>|]") }

/**
 * 代码插件文件出入口后端（界面集成另接，函数都可在后台线程直接调用）：
 * - 批量导入：多文件内容逐个走 CodePluginStore 已有校验
 *   （parseImportedMany：格式/权限/校验和/查重/版本），汇总成败，
 *   坏的明说跳过，好的照常进；批内重名、同名撞已有、超上限都明说。
 * - 导出：全部插件导出为一个 JSON 合集文件内容（可整批导回），
 *   或单个插件 json/js/toolpkg；可直接写到系统下载目录/Aperio插件。
 * - 附带直达工具「插件文件」：说「导出全部插件到文件」就写下载目录，
 *   不依赖界面入口也能用；导入必须选文件，走界面调 importMany。
 *
 * 界面集成示例（导入）：
 *   val outcome = PluginFileIo.importMany(files, BuiltinPlugins.codePlugins(store))
 *   if (outcome.plugins.isNotEmpty())
 *       BuiltinPlugins.saveCodePlugins(store,
 *           PluginFileIo.mergeInto(existing, outcome))
 *   显示 outcome.summaryText()，再刷新注册（registerAll/重进插件页）。
 * 界面集成示例（导出）：PluginFileIo.exportAllToDownloads(ctx, plugins)
 *   或 exportAllFile(plugins) 拿字节走系统另存为。
 */

data class PluginFileInput(val fileName: String, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is PluginFileInput && fileName == other.fileName &&
            bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = 31 * fileName.hashCode() + bytes.contentHashCode()
}

/** 单个文件的导入结果：加了哪些、更新了哪些、为什么跳过。 */
data class PluginFileImportResult(
    val fileName: String,
    val addedNames: List<String> = emptyList(),
    val updatedNames: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList()
) {
    val ok: Boolean get() = addedNames.isNotEmpty() || updatedNames.isNotEmpty()
}

/** 一批文件的导入汇总：plugins 是校验通过待合并的，逐文件结果在 files。 */
data class PluginBatchImportOutcome(
    val plugins: List<CodePlugin>,
    val files: List<PluginFileImportResult>,
    val fatalError: String = ""
) {
    val addedCount: Int get() = files.sumOf { it.addedNames.size }
    val updatedCount: Int get() = files.sumOf { it.updatedNames.size }
    val errorCount: Int get() = files.sumOf { it.errors.size }

    /**
     * 给界面/聊天直接显示的汇总。importMany 只解析不落盘，
     * 这里只能报「解析通过、可新增/可更新」，不能报已新增/已更新；
     * 真正合并进清单的数量看 PluginFileIo.mergeReport。
     */
    fun summaryText(): String {
        if (fatalError.isNotEmpty()) return fatalError
        val head = "批量导入解析通过：可新增 $addedCount 个、" +
            "可更新 $updatedCount 个（尚未保存，合并保存后才生效）" +
            if (errorCount > 0) "、跳过 $errorCount 处" else ""
        val lines = files.map { f ->
            val parts = mutableListOf<String>()
            if (f.addedNames.isNotEmpty())
                parts += "可新增 " + f.addedNames.joinToString("、")
            if (f.updatedNames.isNotEmpty())
                parts += "可更新 " + f.updatedNames.joinToString("、")
            if (f.errors.isNotEmpty())
                parts += "跳过：" + f.errors.joinToString("；")
            if (f.warnings.isNotEmpty())
                parts += "提醒：" + f.warnings.distinct().take(3)
                    .joinToString("；")
            "· " + f.fileName + "：" +
                parts.ifEmpty { listOf("没有可导入的插件") }.joinToString("；")
        }
        return (listOf(head) + lines).joinToString("\n")
    }
}

/** 导出文件内容：界面另存为/分享/写下载目录都用它。 */
data class PluginExportFile(
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray,
    val pluginCount: Int,
    /** 截断等必须明说的事（如超上限只导了前 N 个），空=没有。 */
    val note: String = ""
) {
    val text: String get() = String(bytes, Charsets.UTF_8)
    override fun equals(other: Any?): Boolean =
        other is PluginExportFile && fileName == other.fileName &&
            bytes.contentEquals(other.bytes)
    override fun hashCode(): Int =
        31 * fileName.hashCode() + bytes.contentHashCode()
}

object PluginFileIo {
    const val PACK_ID = "pluginfile"
    /** 一批最多选多少个文件、总大小上限，超了明说跳过后面的。 */
    const val MAX_FILES = 50
    const val MAX_TOTAL_BYTES = 20 * 1024 * 1024
    const val DOWNLOAD_SUBDIR = "Aperio插件"

    fun packs(): List<Pair<PluginManifest, Plugin>> = listOf(
        PluginManifest(PACK_ID, "插件文件", "1.0.0", 1, 1,
            permissions = listOf("写下载目录"),
            description = "这样说：导出全部插件到文件（写到下载目录/Aperio插件）",
            source = "内置") to object : Plugin {
            override val name = "插件文件"
            override fun tools() = listOf(PluginFileTool())
        }
    )

    /**
     * 批量导入解析：files 是界面选文件后读出的 (文件名, 内容)，
     * existing 是当前已装插件。逐文件校验，跨文件查重，
     * 总数不超 CodePluginStore.MAX_PLUGINS，超了后面的明说跳过。
     * 只解析不落盘：合并保存由调用方用 mergeInto + saveCodePlugins。
     */
    fun importMany(files: List<PluginFileInput>,
                   existing: List<CodePlugin>): PluginBatchImportOutcome {
        if (files.isEmpty())
            return PluginBatchImportOutcome(emptyList(), emptyList(),
                "没选文件，未导入")
        val accepted = mutableListOf<CodePlugin>()
        val results = mutableListOf<PluginFileImportResult>()
        var totalBytes = 0L
        files.forEachIndexed { index, input ->
            val name = input.fileName.ifBlank { "未命名文件" }
            when {
                index >= MAX_FILES -> results += PluginFileImportResult(
                    name, errors = listOf(
                        "一批最多 $MAX_FILES 个文件，这个没处理"))
                totalBytes + input.bytes.size > MAX_TOTAL_BYTES ->
                    results += PluginFileImportResult(name, errors = listOf(
                        "这批文件总大小超过 ${MAX_TOTAL_BYTES / 1024 / 1024}MB" +
                            "，这个没处理"))
                else -> {
                    totalBytes += input.bytes.size
                    results += importOne(input, existing, accepted)
                }
            }
        }
        return PluginBatchImportOutcome(accepted, results)
    }

    private fun importOne(input: PluginFileInput,
                          existing: List<CodePlugin>,
                          accepted: MutableList<CodePlugin>):
        PluginFileImportResult {
        val outcome = try {
            CodePluginStore.parseImportedMany(
                input.fileName, input.bytes, existing + accepted)
        } catch (apErr: Exception) { AppLog.swallowed("PluginFileIo", apErr);
            return PluginFileImportResult(input.fileName,
                errors = listOf("文件读不懂（格式不对或已损坏），未添加"))
        }
        val added = mutableListOf<String>()
        val updated = mutableListOf<String>()
        val errors = outcome.errors.toMutableList()
        for (p in outcome.plugins) {
            val isUpdate = existing.any { it.id == p.id } ||
                accepted.any { it.id == p.id }
            // 上限按合并后总数算：更新不占新名额，新增超限明说跳过
            val mergedCount = (existing.map { it.id } +
                accepted.map { it.id }).distinct().size
            if (!isUpdate && mergedCount >= CodePluginStore.MAX_PLUGINS) {
                errors += "「${p.name}」插件已满 " +
                    CodePluginStore.MAX_PLUGINS + " 个，未添加"
                continue
            }
            // 同批后面文件带来的同编号更新，顶掉先前接受的版本
            accepted.removeAll { it.id == p.id }
            accepted += p
            if (isUpdate) updated += p.name else added += p.name
        }
        return PluginFileImportResult(input.fileName, added, updated,
            errors, outcome.warnings)
    }

    /**
     * 把导入结果合并进现有清单：同编号替换（更新），新编号追加，
     * 总数封顶 MAX_PLUGINS。调用方拿返回值 saveCodePlugins 落盘。
     */
    fun mergeInto(existing: List<CodePlugin>,
                  outcome: PluginBatchImportOutcome): List<CodePlugin> {
        val merged = existing.toMutableList()
        for (p in outcome.plugins) {
            val i = merged.indexOfFirst { it.id == p.id }
            if (i >= 0) merged[i] = p
            else if (merged.size < CodePluginStore.MAX_PLUGINS) merged += p
        }
        return merged
    }

    /**
     * 按当前清单实际合并一遍的计数文案：解析通过不等于合并成功，
     * 合并时超上限被丢的在这里明说。界面保存后应显示这个，
     * 而不是只显示 summaryText 的解析计数。
     */
    fun mergeReport(existing: List<CodePlugin>,
                    outcome: PluginBatchImportOutcome): String {
        var added = 0; var updated = 0; val dropped = mutableListOf<String>()
        val ids = existing.map { it.id }.toMutableSet()
        var size = existing.size
        for (p in outcome.plugins) {
            when {
                p.id in ids -> updated++
                size < CodePluginStore.MAX_PLUGINS -> {
                    added++; size++; ids += p.id
                }
                else -> dropped += p.name
            }
        }
        return "实际合并：新增 $added 个、更新 $updated 个" +
            if (dropped.isEmpty()) ""
            else "；超上限未合并 " + dropped.size + " 个：" +
                dropped.joinToString("、")
    }

    /** 全部插件导出为 JSON 合集文件内容；没有插件返回 null，调用方明说。 */
    fun exportAllFile(plugins: List<CodePlugin>): PluginExportFile? {
        if (plugins.isEmpty()) return null
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.CHINA).format(Date())
        val capped = plugins.take(CodePluginStore.MAX_PLUGINS)
        val bytes = CodePluginStore.exportAllJson(capped)
            .toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) return null
        return PluginExportFile(
            "aperio-plugins-$stamp.json", "application/json",
            bytes, capped.size,
            note = if (plugins.size > capped.size)
                "插件共 " + plugins.size + " 个，超过上限 " +
                    CodePluginStore.MAX_PLUGINS + " 个，只导出了前 " +
                    capped.size + " 个，其余 " +
                    (plugins.size - capped.size) + " 个未导出"
            else "")
    }

    /** 单个插件导出文件内容：format 取 json / js / toolpkg，其它按 json。 */
    fun exportOneFile(plugin: CodePlugin,
                      format: String = "json"): PluginExportFile =
        when (format.lowercase()) {
            "js" -> PluginExportFile(
                CodePluginStore.exportFileName(plugin, "js"),
                "text/javascript",
                CodePluginStore.exportJs(plugin).toByteArray(Charsets.UTF_8), 1)
            "toolpkg" -> PluginExportFile(
                CodePluginStore.exportFileName(plugin, "toolpkg"),
                "application/zip",
                CodePluginStore.exportToolPkgBytes(plugin), 1)
            else -> PluginExportFile(
                CodePluginStore.exportFileName(plugin, "json"),
                "application/json",
                CodePluginStore.exportJson(plugin).toByteArray(Charsets.UTF_8), 1)
        }

    /** 导出全部插件并写到下载目录/Aperio插件，结果明说成败和位置。 */
    fun exportAllToDownloads(ctx: Context,
                             plugins: List<CodePlugin>): ToolResult {
        val file = exportAllFile(plugins) ?: return ToolResult(false,
            "还没有代码插件，没有可导出的，未导出")
        val written = writeToDownloads(ctx, file)
        // 位置/文件名/大小以落盘回查为准（written.text），
        // 不拿计划中的文件名冒充实际文件；有截断则降级明说
        return if (written.ok) ToolResult(file.note.isEmpty(),
            (if (file.note.isEmpty()) "已导出 " else "部分导出：") +
                file.pluginCount + " 个插件，" + written.text +
                "，批量导入选这个文件能整批导回" +
                if (file.note.isEmpty()) "" else "。" + file.note)
        else written
    }

    /**
     * 把导出文件写进系统下载目录/Aperio插件。
     * Android 10+ 走 MediaStore（IS_PENDING 先占位，写完再公开，
     * 失败删掉半成品）；更旧系统直写公开目录，原子改名不留半截。
     */
    fun writeToDownloads(ctx: Context, file: PluginExportFile): ToolResult {
        if (file.bytes.isEmpty())
            return ToolResult(false, "导出内容是空的，未导出")
        val safeName = file.fileName
            .replace(cachedRegexPluginFileIo1, "-").take(80)
            .ifBlank { "aperio-plugins.json" }
        val renamedNote = if (safeName != file.fileName)
            "（文件名已改：原「" + file.fileName.take(60) +
                "」→「" + safeName + "」）" else ""
        return try {
            var actualName = safeName
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, file.mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/" + DOWNLOAD_SUBDIR)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return ToolResult(false,
                        "下载目录写不进去，未导出，检查存储权限")
                try {
                    ctx.contentResolver.openOutputStream(uri)?.use {
                        it.write(file.bytes)
                    } ?: throw IllegalStateException("write")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    if (ctx.contentResolver.update(
                            uri, values, null, null) != 1)
                        throw IllegalStateException("publish")
                    // 回查实际文件名/大小：系统可能改名（重名加后缀），
                    // 大小对不上就是没写完整，不能报成功
                    ctx.contentResolver.query(uri, arrayOf(
                        MediaStore.Downloads.DISPLAY_NAME,
                        MediaStore.Downloads.SIZE), null, null, null)
                        ?.use { c ->
                            if (!c.moveToFirst())
                                throw IllegalStateException("verify")
                            actualName = c.getString(0) ?: safeName
                            if (c.getLong(1) != file.bytes.size.toLong())
                                throw IllegalStateException("size")
                        } ?: throw IllegalStateException("verify")
                } catch (e: Exception) {
                    runCatching { ctx.contentResolver.delete(uri, null, null) }.onFailure { AppLog.swallowed("PluginFileIo", it) }
                    throw e
                }
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), DOWNLOAD_SUBDIR)
                    .apply { mkdirs() }
                var dest = File(dir, safeName)
                var i = 1
                while (dest.exists()) {
                    val base = safeName.substringBeforeLast('.', safeName)
                    val ext = safeName.substringAfterLast('.', "")
                    dest = File(dir, base + "(" + i + ")" +
                        if (ext.isNotEmpty()) ".$ext" else "")
                    i++
                }
                // 临时文件写满核长度再改名（实现见 AtomicFileStore）；
                // 写本身抛异常仍走外层 catch 的原话术。
                if (!AtomicFileStore.writeBytes(dest, file.bytes,
                        AtomicFileStore.Options(
                            verifyLength = true, rethrow = true,
                            replaceMode = AtomicFileStore
                                .ReplaceMode.RENAME_ONLY))) {
                    return ToolResult(false, "下载目录写不进去，未导出")
                }
                if (!dest.isFile ||
                    dest.length() != file.bytes.size.toLong()) {
                    dest.delete()
                    return ToolResult(false, "导出文件没写完整，未导出")
                }
                actualName = dest.name
            }
            ToolResult(true, "已写到下载目录/$DOWNLOAD_SUBDIR/" +
                actualName + "（" + file.bytes.size + " 字节）" +
                renamedNote +
                if (actualName != safeName)
                    "（重名，系统实际存为这个名字）" else "")
        } catch (_: Exception) {
            ToolResult(false, "导出文件没写上，检查存储权限，未导出")
        }
    }
}

/** 插件文件直达工具：导出全部插件到下载目录；导入要选文件，走界面。 */
class PluginFileTool : Tool {
    override val name = "插件文件"
    override val nameEn = "plugin_file_io"
    override val description =
        "把全部代码插件导出为一个 JSON 合集文件写到下载目录/Aperio插件，" +
            "之后批量导入选这个文件可整批导回。text 填「导出全部插件到文件」。" +
            "导入插件需要选文件，在设置→脚本与包里批量导入。"
    override val paramsSchema =
        """{"type":"object","properties":{"text":{"type":"string","description":"如：导出全部插件到文件"}},"required":["text"]}"""
    override val risk: Risk get() = Risk.CONFIRM

    override fun match(text: String): Boolean {
        val s = text.trim()
        if (s.length > 60) return false
        // 问句不触发导出：「导出全部插件到文件吗」
        // 「导出插件有什么用」「是否导出全部插件」都是在问。
        // 吗/？疑问尾巴原漏在词表外，注释举的「…吗」句
        // 反而 match=true：直达层虽有疑问守卫 defer 模型，
        // 模型空参误调时 match 又是退回原话的前提，会真导出。
        // 这里只守 match/run 意图形状，模型真要办填规范
        // 说法「导出全部插件到文件」照常执行，不拦模型。
        if (listOf("怎么", "为什么", "如何", "能不能", "可不可以",
                "教程", "是否", "会不会", "要不要", "有什么用",
                "什么意思", "区别").any { it in s }) return false
        val bare = s.trimEnd('。', '！', '!', ' ', '～', '~')
        if (listOf("吗", "？", "?", "行不行", "成不成",
                "好不好", "对不对", "可以吗")
                .any { bare.endsWith(it) }) return false
        if (com.xlm.aperiolite.core.DirectRouter.isNegated(s))
            return false
        return "插件" in s && "导出" in s &&
            listOf("全部", "所有", "文件", "下载目录", "备份")
                .any { it in s }
    }

    override fun describe(text: String): String = "导出全部插件到下载目录"

    override fun run(ctx: Context, text: String): ToolResult {
        // 意图校验：模型误调/问句不真导出（match 已排除问句）
        if (!match(text)) return ToolResult(false,
            "没听清是不是要导出全部插件，没导出。" +
                "是的话告诉我一声就导出")
        val plugins = CodePluginStore.parse(Store(ctx).codePluginsJson())
        return PluginFileIo.exportAllToDownloads(ctx, plugins)
    }
}
