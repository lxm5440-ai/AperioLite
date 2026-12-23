package com.xlm.aperiolite.core

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexLargeFile1 by lazy { Regex("^第[0-9零一二三四五六七八九十百千]+[章节卷回]") }

/**
* 大文件分段（核心逻辑，不走插件）：
* 丢入文件直接自动分析，不问目标；先看结构，再分段汇总，最后合并，
* 并明说覆盖范围。不把整份大文件塞进一次请求（会超长/超贵/被截断还不自知）。
*/
data class FileSegment(val index: Int, val total: Int, val text: String)

data class LargeFilePlan(
val name: String,
val totalChars: Int,
val totalLines: Int,
val structure: String,
val segments: List<FileSegment>,
val truncated: Boolean = false
) {
val isLarge: Boolean get() = segments.size > 1
fun coverageText(): String =
(if (segments.size <= 1) "共 $totalLines 行、$totalChars 字，一遍直接分析"
else "共 $totalLines 行、$totalChars 字，分 ${segments.size} 段逐段汇总后合并") +
if (truncated) "（文件太长，只取了前 " +
segments.sumOf { it.text.length } + " 字，后面未分析）" else ""
}

object LargeFileSegmenter {
/** 超过这个字数就分段；单段上限按普通模型上下文保守取。 */
const val DIRECT_LIMIT = 6000
const val SEGMENT_LIMIT = 6000
const val MAX_SEGMENTS = 40
const val SEGMENT_MAX = 30000
const val MAX_FILE_BYTES = 20L * 1024 * 1024

private val textExts = setOf(
"txt", "md", "markdown", "log", "csv", "tsv", "json", "jsonl", "ndjson",
"xml", "html", "htm", "svg", "kt", "kts", "java", "py", "js", "ts",
"tsx", "jsx", "dart", "rs", "c", "cpp", "h", "hpp", "cs", "go", "rb",
"php", "swift", "sql", "sh", "bat", "ps1", "yml", "yaml", "toml",
"ini", "cfg", "conf", "properties", "env", "gradle", "srt", "ass",
"vtt", "tex", "rst", "adoc", "diff", "patch", "gitignore"
)

fun looksLikeText(name: String, mime: String?): Boolean {
if (mime!= null && mime.startsWith("text/")) return true
if (mime != null && (mime == "application/json" ||
mime == "application/xml" || mime.endsWith("+json") || mime.endsWith("+xml") ||
mime in setOf("application/javascript", "application/x-sh",
"application/sql", "image/svg+xml"))) return true
val ext = name.substringAfterLast('.', "").lowercase()
return ext in textExts
}

/** 结构速览：标题行/章节行优先，帮模型先知道全貌再读段。 */
fun structureOf(text: String): String {
// 流式扫行，不把全部行物化成列表（大文件省一份内存）
var first: String? = null
var last: String? = null
val heads = mutableListOf<String>()
text.lineSequence().forEach { raw ->
val line = raw.trim()
if (line.isEmpty()) return@forEach
if (first == null) first = line
last = line
if (heads.size < 20 && (line.startsWith("#") ||
cachedRegexLargeFile1
.containsMatchIn(line) ||
(line.length in 2..30 &&
(line.endsWith("：") || line.endsWith(":"))))) {
heads += line
}
}
return buildString {
append("开头：").append(first?.take(80) ?: "（空）")
if (heads.isNotEmpty()) append("\n章节/标题：")
.append(heads.joinToString("；") { it.take(40) })
append("\n结尾：").append(last?.take(80) ?: "（空）")
}
}

/**
* 按行切段（不切碎一行），段间不重叠；超 MAX_SEGMENTS 时放大单段，
* 保证整份都被覆盖而不是悄悄丢尾巴。
*/
fun plan(name: String, text: String): LargeFilePlan {
// 总量封顶边切边截：超过 40 段上限的部分不切、不复制，
// coverageText 明说只取了前面，不假装整份都分析了
val cap = MAX_SEGMENTS * SEGMENT_MAX
val truncated = text.length > cap
val body = if (truncated) text.take(cap) else text
val lines = body.split("\n")
val segLimit = minOf(SEGMENT_MAX, maxOf(SEGMENT_LIMIT, (body.length + MAX_SEGMENTS - 1) / MAX_SEGMENTS))
val raw = mutableListOf<String>()
val cur = StringBuilder()
for (line in lines) {
if (cur.isNotEmpty() && cur.length + line.length + 1 > segLimit) {
raw += cur.toString(); cur.setLength(0)
}
// 单行本身超长（压缩 JSON 等）：硬切，保证不丢
var rest = line
while (rest.length > segLimit) {
if (cur.isNotEmpty()) { raw += cur.toString(); cur.setLength(0)}
raw += rest.substring(0, segLimit)
rest = rest.substring(segLimit)
}
if (cur.isNotEmpty()) cur.append('\n')
cur.append(rest)
}
if (cur.isNotEmpty()) raw += cur.toString()
if (raw.isEmpty()) raw += ""
val segments = raw.mapIndexed { i, t -> FileSegment(i + 1, raw.size, t)}
return LargeFilePlan(name, text.length, lines.size,
structureOf(body), segments, truncated)
}

/** 每段给模型的指令：只汇总本段，注明段号，方便最后合并对齐。 */
fun segmentPrompt(plan: LargeFilePlan, seg: FileSegment,
instruction: String = ""): String =
"文件「${plan.name}」${plan.coverageText()}。\n结构速览：\n${plan.structure}\n\n" +
(if (instruction.isBlank()) "" else
"用户对这份文件的要求：$instruction\n汇总时把与要求有关的内容优先保留。\n\n") +
"下面是第 ${seg.index}/${seg.total} 段。请只汇总这一段的要点（人物/情节/关键数据/结论），" +
"不要编造段外内容，控制在 300 字内：\n\n${seg.text}"

fun mergePrompt(plan: LargeFilePlan, summaries: List<String>,
instruction: String = ""): String =
"文件「${plan.name}」${plan.coverageText()}。结构速览：\n${plan.structure}\n\n" +
(if (instruction.isBlank()) ""
else "用户对这份文件的要求：$instruction\n请按这个要求回答，不要只做泛泛总结。\n\n") +
"各段汇总如下，请合并成一份完整分析：先一句话说清这是什么，" +
"再按顺序讲主要内容，最后给结论。覆盖范围要如实说明，不要编造：\n\n" +
summaries.mapIndexed { i, s -> "第 ${i + 1} 段汇总：$s"}.joinToString("\n\n")

/** 短文件不用分段：一遍直接分析，省一次模型调用、快一截。 */
fun directPrompt(plan: LargeFilePlan, instruction: String = ""): String =
"文件「${plan.name}」${plan.coverageText()}。\n结构速览：\n${plan.structure}\n\n" +
(if (instruction.isBlank())
"请直接分析这份文件：先一句话说清这是什么，再讲主要内容，最后给结论。"
else "用户对这份文件的要求：$instruction\n请按这个要求回答，依据只用文件内容。") +
"不要编造文件外内容：\n\n${plan.segments.firstOrNull()?.text ?: ""}"
}

/** 分段并发失败：message 是给人看的中文（哪段、为什么），可直接显示。 */
class LargeFileSegmentException(message: String) : Exception(message)

/**
 * 大文件分段并发汇总：2-3 段同时调模型，总时长约降到逐段的
 * 三分之一。顺序保真（结果按段号排），任一段失败/被停止
 * 立刻取消其余段并明说哪段失败，不假装分析完。
 * [summarize] 是一次性调用（供主界面传 OneShotChat.chat 包装），
 * 不能传单飞的 streamChat——并发会互相顶掉。
 * 必须在后台线程调用；[onProgress] 在工作线程回调（已完成数, 总段数），
 * 界面层自己切回主线程刷进度。
 */
object LargeFileRunner {

    fun summarizeSegments(
        plan: LargeFilePlan,
        instruction: String = "",
        parallelism: Int = 3,
        token: Long,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        summarize: (prompt: String) -> String
    ): List<String> {
        val segments = plan.segments
        if (segments.isEmpty()) return emptyList()
        if (Stop.isStopped(token))
            throw LargeFileSegmentException("已停止")
        val pool = AppExecutors.newFixed(
            parallelism.coerceIn(1, 3), "aperio-largefile")
        val doneCount = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            val futures = segments.map { seg ->
                pool.submit<String> {
                    if (Stop.isStopped(token))
                        throw LargeFileSegmentException("已停止")
                    val reply = summarize(
                        LargeFileSegmenter.segmentPrompt(
                            plan, seg, instruction))
                    if (Stop.isStopped(token))
                        throw LargeFileSegmentException("已停止")
                    if (reply.isBlank()) throw LargeFileSegmentException(
                        "第 " + seg.index + " 段模型没返回，分析未完成")
                    val done = doneCount.incrementAndGet()
                    runCatching { onProgress(done, segments.size) }
                        .onFailure { AppLog.log("大文件",
                            "进度回调失败：" + it.javaClass.simpleName) }
                    reply
                }
            }
            val out = ArrayList<String>(segments.size)
            for ((i, f) in futures.withIndex()) {
                try {
                    out += f.get()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    futures.forEach { it.cancel(true) }
                    throw LargeFileSegmentException("已停止")
                } catch (e: java.util.concurrent.ExecutionException) {
                    futures.forEach { it.cancel(true) }
                    val cause = e.cause ?: e
                    if (cause is LargeFileSegmentException) throw cause
                    throw LargeFileSegmentException(
                        "第 " + (i + 1) + " 段分析失败：" +
                            ErrorText.userMessage(cause.message,
                                ErrorText.of(cause, "模型没返回")))
                }
            }
            if (Stop.isStopped(token))
                throw LargeFileSegmentException("已停止")
            return out
        } finally {
            pool.shutdownNow()
        }
    }
}
