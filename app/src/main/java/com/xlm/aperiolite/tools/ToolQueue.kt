package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.data.RestoreGate
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 多工具顺序执行队列（主聊天/工作/通话/唤醒窗/自动路由共用）。
 *
 * 以前模型一次返回多个 tool_calls 时各路径都只执行第一个，
 * 其余明说未执行或直接丢掉。现在逐个真执行：
 * - 顺序执行，一个失败/不认识/禁止都不吞其余，结果逐条留痕汇总；
 * - 支付类确认闸门不变：碰到要确认的先暂停队列交给界面确认，
 *   确认后从它接着跑，取消只作废它一个、其余照跑；
 * - 停止能中断：每件开跑前查停止，剩余明说未执行；
 * - 防循环/防撑爆：一次最多 [MAX_TOOL_CALLS] 个，超了明说其余
 *   未执行；汇总限长，不把几万字结果塞回界面/模型。
 * 结果回传方式由调用方定：主聊天直接汇总成一条消息，自动路由
 * 把汇总喂回聊天模型说话，通话/唤醒窗念/显示汇总。
 */
const val MAX_TOOL_CALLS = 8

/**
 * 全局工具串行锁：主聊天/工作/通话/唤醒窗等不同路径的队列
 * 不能并发跑工具（同开两个应用、同时写文件会互相打架），
 * 先到的队列整段跑完，后到的排队。公平锁，先排先跑。
 * 例外：队列暂停等支付类确认时先释放锁再回调界面，确认期间
 * 别的队列能跑；用户确认后带着剩余队列重新进本函数重新排队，
 * 不会拿着锁堵死确认后的续跑。可重入：工具内部同线程嵌套
 * 跑队列不会自锁。
 */
private val toolExecLock = ReentrantLock(true)

sealed class ToolQueueItem {
    data class Run(val tool: Tool, val arg: String) : ToolQueueItem()
    /** 不认识/禁止这类开跑前就定性的失败，占位保顺序，不拖其余。 */
    data class Failed(val name: String, val text: String) : ToolQueueItem()
}

/** 一条结果：(工具名， 成败， 结果文字)；工具名空 = 队列说明行。 */
typealias ToolQueueResult = Triple<String, Boolean, String>

data class ToolQueueOutcome(
    val results: List<ToolQueueResult>,
    /** 暂停等支付类确认：界面确认/取消后带着剩余队列续跑。 */
    val paused: Boolean = false,
    /** 被停止中断：剩余已在结果里明说未执行。 */
    val aborted: Boolean = false
)

/** 模型 tool_calls → 队列项：不认识/禁止变失败占位，其余真执行项。 */
fun toolQueueItemsFromCalls(
    tools: List<Tool>, calls: List<Pair<String, String>>, userText: String
): List<ToolQueueItem> = calls.map { (nameEn, args) ->
    val hit = toolFromModelCall(tools, nameEn, args, userText)
    // 已有的工具只是参数没给清时不许报「不认识」误导排查
    val knownName = normalizeModelToolName(tools, nameEn)
    val known = tools.map { it.safe() }
        .firstOrNull { it.nameEn == knownName }
    when {
        hit == null && known != null -> ToolQueueItem.Failed(known.name,
            "模型调用了「" + known.name + "」（" + nameEn +
                "），但参数没给清，未执行")
        hit == null -> ToolQueueItem.Failed(nameEn.ifBlank { "未知工具" },
            "模型想调用不认识的工具（" + nameEn + "），未执行")
        hit.first.risk == Risk.BLOCK -> ToolQueueItem.Failed(hit.first.name,
            "「" + hit.first.name + "」属于禁止操作，未执行")
        else -> ToolQueueItem.Run(hit.first, hit.second)
    }
}

/**
 * 同步顺序跑队列（放后台线程）。[onNeedConfirm] 在本线程被调用，
 * 界面层负责切回主线程弹确认，并保存 remaining/results 续跑。
 * [confirmedFirst] = 第一件已确认过（续跑时传），不再重复确认。
 * [onEach] 每件真执行完回调（记日志/学习用），失败占位不回调。
 */
fun runToolQueueSequential(
    ctx: Context,
    items: List<ToolQueueItem>,
    // 任务开始时领的停止令牌，逐件传给 runToolSafely 必传版；
    // 默认现领只为兼容还没传的主界面调用（防不住排队复活，主界面待改传）
    token: Long = Stop.token(),
    confirmedFirst: Boolean = false,
    priorResults: List<ToolQueueResult> = emptyList(),
    isAborted: () -> Boolean = { Stop.stopped },
    onProgress: (tool: Tool, arg: String, index: Int, total: Int) -> Unit =
        { _, _, _, _ -> },
    onEach: (tool: Tool, arg: String, result: ToolResult) -> Unit =
        { _, _, _ -> },
    onNeedConfirm: (item: ToolQueueItem.Run,
                    remaining: List<ToolQueueItem>,
                    resultsSoFar: List<ToolQueueResult>) -> Unit
): ToolQueueOutcome {
    // 令牌作废同样算中断：排队/等确认期间停了又发新任务，剩余不许复活
    val abortedNow = { isAborted() || Stop.isStopped(token) }
    // 恢复门闩代次：队列开跑时捕获，期间恢复过（epoch 变）
    // 剩余工具全部作废明说，不拿旧上下文继续执行
    val epoch = RestoreGate.capture()
    val results = priorResults.toMutableList()
    val total = priorResults.count { it.first.isNotEmpty() } + items.size
    val capped = items.take(MAX_TOOL_CALLS)
    val overCap = items.size - capped.size
    if (items.isEmpty()) return ToolQueueOutcome(results)
    // 排队等全局串行锁；等待期间被停止就直接明说未执行，
    // 不傻等别的队列跑完才发现自己已被取消
    var locked = false
    while (!locked) {
        if (abortedNow()) {
            results += ToolQueueResult("", false,
                "已停止，剩余 " + items.size + " 个工具未执行")
            return ToolQueueOutcome(results, aborted = true)
        }
        locked = try {
            toolExecLock.tryLock(200, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            results += ToolQueueResult("", false,
                "已停止，剩余 " + items.size + " 个工具未执行")
            return ToolQueueOutcome(results, aborted = true)
        }
    }
    try {
    var firstConfirmed = confirmedFirst
    var doneCount = priorResults.count { it.first.isNotEmpty() }
    for ((i, item) in capped.withIndex()) {
        if (!RestoreGate.check(epoch)) {
            val left = capped.size - i + overCap
            results += ToolQueueResult("", false,
                RestoreGate.BLOCKED_TEXT + "，剩余 " + left +
                    " 个工具未执行")
            return ToolQueueOutcome(results, aborted = true)
        }
        if (abortedNow()) {
            val left = capped.size - i + overCap
            results += ToolQueueResult("", false,
                "已停止，剩余 " + left + " 个工具未执行")
            return ToolQueueOutcome(results, aborted = true)
        }
        when (item) {
            is ToolQueueItem.Failed -> {
                results += ToolQueueResult(item.name, false, item.text)
                doneCount++
            }
            is ToolQueueItem.Run -> {
                val tool = item.tool
                when {
                    tool.risk == Risk.BLOCK -> {
                        results += ToolQueueResult(tool.name, false,
                            "「" + tool.name + "」属于禁止操作，未执行")
                        doneCount++
                    }
                    gateDecision(tool) == GateDecision.NEED_CONFIRM &&
                        !firstConfirmed -> {
                        // 没配好/没说清的生成确认了也办不了：
                        // 直接记失败接着跑其余，不弹确认卡
                        val desc = tool.describe(item.arg)
                        if (desc.startsWith("现在没有能") ||
                            desc.startsWith("还没说清")) {
                            results += ToolQueueResult(
                                tool.name, false, desc)
                            doneCount++
                        } else {
                            // 暂停等确认：先释放串行锁再回调，
                            // 确认期间别的队列能跑，确认后剩余
                            // 队列重新进本函数重新排队续跑
                            toolExecLock.unlock()
                            locked = false
                            onNeedConfirm(item,
                                capped.drop(i + 1) +
                                    items.drop(MAX_TOOL_CALLS),
                                results.toList())
                            return ToolQueueOutcome(results,
                                paused = true)
                        }
                    }
                    else -> {
                        onProgress(tool, item.arg, doneCount + 1, total)
                        val r = runToolSafely(tool, ctx, item.arg, token)
                        onEach(tool, item.arg, r)
                        results += ToolQueueResult(tool.name, r.ok,
                            r.text.ifBlank {
                                if (r.ok) "办好了" else "没办成" })
                        doneCount++
                    }
                }
            }
        }
        firstConfirmed = false
    }
    if (overCap > 0) results += ToolQueueResult("", false,
        "一次最多执行 " + MAX_TOOL_CALLS + " 个工具，其余 " +
            overCap + " 个未执行；需要的话再说一次")
    return ToolQueueOutcome(results)
    } finally {
        if (locked) toolExecLock.unlock()
    }
}

/**
 * 结果汇总限长：单件保持原文（和以前单工具一致），多件编号逐条，
 * 每件按总预算截断并明说截断，不让长结果把汇总/模型上下文撑爆。
 */
fun formatToolQueueResults(results: List<ToolQueueResult>): String {
    if (results.isEmpty()) return "没有工具结果，未执行"
    val real = results.filter { it.first.isNotEmpty() }
    if (real.size == 1 && results.size == 1) {
        val text = results[0].third
        return if (text.length <= 8000) text
        else text.take(8000) + "\n…（结果太长，只显示前 8000 字）"
    }
    val perItem = (6000 / maxOf(real.size, 1)).coerceIn(500, 2000)
    var n = 0
    return results.joinToString("\n") { (name, ok, text) ->
        if (name.isEmpty()) text
        else {
            n++
            val body = if (text.length <= perItem) text
            else text.take(perItem) + "…（结果太长，已截断）"
            n.toString() + ". 「" + name + "」" +
                (if (ok) "" else "失败：") + body
        }
    }
}

/**
 * 过程状态文案：执行时活动条/通话胶囊/唤醒窗实时显示在干什么，
 * 不只笼统「思考中」。文件类说清打开/删除/移动/修改等动作并带
 * 目标文件名（认得出时），其余说「正在调用工具「名」」。
 */
fun toolActionLabel(tool: Tool, arg: String = ""): String {
    val t = tool.safe()
    val action = when (t.nameEn) {
        "find_file" -> "正在查找文件"
        "list_files" -> "正在打开目录"
        "read_file" -> "正在打开文件"
        "write_file" -> "正在修改文件"
        "delete_files" -> "正在删除文件"
        "move_file" -> "正在移动文件"
        "copy_file" -> "正在复制文件"
        "make_directory" -> "正在新建文件夹"
        "file_info" -> "正在查看文件信息"
        "file_unzip" -> "正在解压文件"
        "file_zip" -> "正在压缩文件"
        "make_doc" -> "正在生成文档"
        "web_search" -> "正在联网搜索"
        "read_url" -> "正在打开链接读取"
        "github_query" -> "正在查询 GitHub"
        "open_app" -> "正在打开应用"
        "generate_image" -> "正在生成图片"
        "generate_video", "resume_video" -> "正在生成视频"
        "terminal", "root_cmd" -> "正在执行命令"
        "screenshot_save" -> "正在截屏保存"
        "navigate" -> "正在打开导航"
        "dial" -> "正在拨号"
        "sms_compose" -> "正在准备短信"
        else -> when {
            "删除" in t.name -> "正在删除"
            "移动" in t.name -> "正在移动"
            "复制" in t.name -> "正在复制"
            "修改" in t.name || "写入" in t.name || "编辑" in t.name ->
                "正在修改"
            "打开" in t.name -> "正在打开"
            "下载" in t.name -> "正在下载"
            "上传" in t.name -> "正在上传"
            "搜索" in t.name || "查找" in t.name -> "正在搜索"
            "生成" in t.name -> "正在生成"
            "发送" in t.name -> "正在发送"
            "读取" in t.name || "读" in t.name -> "正在读取"
            else -> "正在调用工具「" + t.name + "」"
        }
    }
    // 文件类带上目标名，过程看得见在动哪个文件
    val fileTool = t.nameEn in listOf("find_file", "list_files",
        "read_file", "write_file", "delete_files", "move_file",
        "copy_file", "make_directory", "file_info", "file_unzip",
        "file_zip") || "文件" in t.name
    val target = if (!fileTool) "" else Regex(
        "[^\\s，。；、\"']*(?:/[^\\s，。；、\"']+|\\.[A-Za-z0-9]{2,5})")
        .find(arg)?.value?.substringAfterLast('/')
        ?.take(40).orEmpty()
    return action + (if (target.isEmpty()) "" else "「" + target + "」") + "…"
}

/** 单件完成/失败状态（多工具时带第几个/共几个，失败也接着下一个）。 */
fun toolDoneLabel(tool: Tool, ok: Boolean,
                  index: Int = 0, total: Int = 0): String {
    val t = tool.safe()
    val pos = if (total > 1) "（" + index + "/" + total + "）" else ""
    return if (ok) "✓「" + t.name + "」完成" + pos
    else "✗「" + t.name + "」失败" + pos +
        if (total > 1 && index < total) "，接着下一个" else ""
}
