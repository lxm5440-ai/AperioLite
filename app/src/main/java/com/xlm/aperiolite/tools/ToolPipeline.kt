package com.xlm.aperiolite.tools

import android.content.Context
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.DeviceStateSummary
import com.xlm.aperiolite.core.Stop
import com.xlm.aperiolite.core.TaskFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * 工具统一管道（重构第三步的安全部分，2026-12-23）。
 *
 * 现状：真执行层已经统一——单件走 runToolSafely（禁止/可用/停止/
 * 恢复门闩/串行锁/幂等/熔断/回执都在里面），多件走
 * runToolQueueSequential（上限/支付与注入确认暂停/防绕圈/汇总）。
 * 缺的只是调用方入口散：主界面、悬浮球/唤醒、直控、工作流各直连
 * 两个函数，以后加统一观测或改签名要改十几处。
 *
 * 本管道只做三件事，不多做：
 * 1. 统一入口：所有外部调用方只进 runSingle/runQueue，参数与
 *    现有函数逐项对齐、原样转发，闸门顺序与文案一字不改；
 * 2. 队列计划收口：上限截断/超额/总数只算一处（planQueue），
 *    ToolQueue 真用它，不再各算一份防漂移；
 * 3. 结果计数/定性收口：成功/失败/说明行计数与暂停/中断定性
 *    只算一处（counts/classify），界面汇总真用它。
 *
 * 明确不做（用户 2026-12-23 定死：工具是辅助、模型是主）：
 * 管道不选工具、不抢答、不塞工具清单、不新增确认、不改模型
 * 是否调用工具的决定。用不用工具仍由模型/直达路由决定，管道
 * 只在决定之后把执行送进现有闸门。
 */
object ToolPipeline {

    /**
     * 记录上次动作供状态摘要注入（短句指代靠它+最近对话）。
     * 只在真执行拿到结果后记；记录失败绝不影响执行结果。
     * arg 不整段存，摘要器只提取 open_app 的短应用名。
     */
    private fun recordState(ctx: Context, tool: Tool, arg: String, ok: Boolean) {
        runCatching {
            val safe = tool.safe()
            DeviceStateSummary.record(safe.nameEn, safe.name,
                arg, ok)
        }.onFailure { AppLog.swallowed("ToolPipeline", it) }
        // 只统计工具名与成败，不保存原始参数/结果，避免把网页、
        // 邮件、文件路径或个人数据写进学习库。
        runCatching {
            val toolName = tool.safe().nameEn.take(40)
            AppExecutors.launch("learning") {
                runCatching {
                    com.xlm.aperiolite.data.LearningStore(ctx)
                        .recordOutcome(toolName, ok, "工具执行结果")
                }.onFailure {
                    AppLog.swallowed("ToolPipeline.learning", it)
                }
            }
        }.onFailure { AppLog.swallowed("ToolPipeline.learning", it) }
    }

    /** 单件执行：与 runToolSafely 同一内核（它本身就是
     *  强类型版转旧文本），token 必须任务开始时领。
     *  走强类型定性记录状态：被闸门拒绝/已停止=没真
     *  执行，不记成上次动作失败误导模型（与
     *  runSingleTyped 同一口径，旧版一律记录是漏网）。 */
    fun runSingle(ctx: Context, tool: Tool, arg: String,
                  token: Long): ToolResult =
        runSingleTyped(ctx, tool,
            ToolCallRequest(tool.safe().nameEn,
                ToolArgs.EMPTY, arg, token), token).toLegacy()

    /** 可测转发芯：参数不加工、结果不加工、异常不吞（与旧直连一致）。 */
    internal fun runSingle(
        tool: Tool, arg: String, token: Long,
        executor: (Tool, String, Long) -> ToolResult
    ): ToolResult = executor(tool, arg, token)

    /** 多件顺序执行：原样转发 runToolQueueSequential，回调不变。 */
    fun runQueue(
        ctx: Context,
        items: List<ToolQueueItem>,
        token: Long = Stop.token(),
        confirmedFirst: Boolean = false,
        userText: String = "",
        priorResults: List<ToolQueueResult> = emptyList(),
        isAborted: () -> Boolean = { Stop.stopped },
        onProgress: (Tool, String, Int, Int) -> Unit =
            { _, _, _, _ -> },
        onEach: (Tool, String, ToolResult) -> Unit =
            { _, _, _ -> },
        priorTypedResults: List<ToolOutcome> = emptyList(),
        // 入口槽（账本/刹车隔离），默认底部窗旧接线
        entry: ToolLoopEntry = ToolLoopEntry.WAKE,
        loopBrake: Boolean = true,
        round: Int = 1,
        onNeedConfirm: (ToolQueueItem.Run, List<ToolQueueItem>,
                        List<ToolQueueResult>, String) -> Unit
    ): ToolQueueOutcome = runQueue(
        items, token, confirmedFirst, userText, priorResults,
        isAborted, onProgress,
        // 逐件真执行完才回调 onEach（暂停等确认的件不回调），
        // 借它记录上次动作：未执行的绝不记成功，回调参数与
        // 时机不变；priorResults 是已记过的旧件，不重复记
        { t, a, r -> recordState(ctx, t, a, r.ok); onEach(t, a, r) },
        onNeedConfirm
    ) { its, tk, cf, ut, prior, aborted, progress, each, confirm ->
        runToolQueueSequential(ctx, its, tk, cf, ut, prior,
            aborted, progress, each,
            priorTypedResults = priorTypedResults,
            entry = entry, loopBrake = loopBrake,
            round = round,
            onNeedConfirm = confirm)
    }

    /** 强类型单件执行：同一闸门，结果四态。 */
    fun runSingleTyped(ctx: Context, tool: Tool,
                       call: ToolCallRequest,
                       token: Long): ToolOutcome {
        val outcome = runToolSafelyTyped(tool, ctx, call, token)
        // 已停止/被闸门拒绝 = 没真执行，不记成上次动作；
        // 成功/真失败才记，模型才分得清办没办成
        if (outcome is ToolOutcome.Success ||
            outcome is ToolOutcome.Failure)
            recordState(ctx, tool, call.legacyText, outcome.ok)
        return outcome
    }

    /**
     * 可取消单件执行（技术点 4）：在共享池上跑，
     * 用户停止经 TaskFlow 级联取消当前协程——挂起
     * 等待立刻醒、子协程全停；正在跑的阻塞工具
     * 不硬杀（防半截写入），跑完按停止作废，
     * 结果以 Cancelled 四态返回不假报成功。
     * 父协程因其它原因取消时 CancellationException
     * 原样传播，不吞成假结果。
     */
    suspend fun runSingleCancellable(
        ctx: Context, tool: Tool, call: ToolCallRequest,
        token: Long
    ): ToolOutcome {
        var outcome: ToolOutcome? = null
        return try {
            TaskFlow.withStopCancellation(token) {
                withContext(AppExecutors.ioDispatcher) {
                    outcome = runSingleTyped(ctx, tool, call, token)
                    outcome!!
                }
            }
        } catch (e: CancellationException) {
            // 停止引起的取消：阻塞段已跑完/已作废，
            // 把真定性交回调用方；其余取消原样传播
            val done = outcome
            if (Stop.isStopped(token) && done != null) done
            else if (Stop.isStopped(token))
                ToolOutcome.Cancelled(
                    "已停止，「" + tool.safe().name + "」未完成")
            else throw e
        }
    }

    /**
     * 可取消队列执行：同 [runSingleCancellable] 口径。
     * 停止后剩余件由队列自身明说未执行并以
     * aborted=true 返回，不抛异常丢掉已定性结果；
     * 父协程其它原因取消才传播 CancellationException。
     */
    suspend fun runQueueCancellable(
        ctx: Context,
        items: List<ToolQueueItem>,
        token: Long,
        confirmedFirst: Boolean = false,
        userText: String = "",
        priorResults: List<ToolQueueResult> = emptyList(),
        priorTypedResults: List<ToolOutcome> = emptyList(),
        onProgress: (Tool, String, Int, Int) -> Unit =
            { _, _, _, _ -> },
        onEach: (Tool, String, ToolResult) -> Unit =
            { _, _, _ -> },
        entry: ToolLoopEntry = ToolLoopEntry.WAKE,
        onNeedConfirm: (ToolQueueItem.Run, List<ToolQueueItem>,
                        List<ToolQueueResult>, String) -> Unit
    ): ToolQueueOutcome {
        var outcome: ToolQueueOutcome? = null
        return try {
            TaskFlow.withStopCancellation(token) {
                withContext(AppExecutors.ioDispatcher) {
                    outcome = runQueue(
                        ctx, items, token, confirmedFirst,
                        userText, priorResults,
                        onProgress = onProgress, onEach = onEach,
                        priorTypedResults = priorTypedResults,
                        entry = entry,
                        onNeedConfirm = onNeedConfirm)
                    outcome!!
                }
            }
        } catch (e: CancellationException) {
            val done = outcome
            if (Stop.isStopped(token) && done != null) done
            else throw e
        }
    }

    /**
     * 严格只读安全工具白名单前缀/名：
     * 仅允许确定无副作用、无 UI/设备状态冲突的查询类工具参与并发，
     * 任何写/删/发/打开应用/浏览器点击操作一律保持串行。
     */
    private val PARALLEL_SAFE_READ_EXACT = setOf(
        "web_search", "read_url", "get_time", "get_date", "get_weather",
        "get_battery", "device_status", "list_reminders", "list_notes",
        "list_files", "search_files", "search_memory", "search_contacts"
    )
    private val PARALLEL_SAFE_READ_PREFIXES = listOf(
        "search_", "read_url", "fetch_", "lookup_", "query_"
    )

    /** 判断单个队列项是否可安全参与同批只读并行。 */
    fun isParallelSafeReadItem(item: ToolQueueItem): Boolean {
        val run = item as? ToolQueueItem.Run ?: return false
        val safe = run.tool.safe()
        if (safe.risk != Risk.SAFE) return false
        val name = safe.nameEn.trim().lowercase()
        if (name.isEmpty()) return false
        return name in PARALLEL_SAFE_READ_EXACT ||
            PARALLEL_SAFE_READ_PREFIXES.any { name.startsWith(it) }
    }

    /**
     * 安全只读并行队列执行：
     * - 仅当入队项 >= 2 且全部满足 [isParallelSafeReadItem] 时并发执行（上限 4）；
     * - 只要包含任意非只读/写操作/需确认项，立即无缝回退到原 [runQueue] 严格串行；
     * - 所有结果严格按原顺序返回，并在结束后按原口径记录状态。
     */
    fun runQueueReadParallel(
        ctx: Context,
        items: List<ToolQueueItem>,
        token: Long = Stop.token(),
        confirmedFirst: Boolean = false,
        userText: String = "",
        priorResults: List<ToolQueueResult> = emptyList(),
        isAborted: () -> Boolean = { Stop.stopped },
        onProgress: (Tool, String, Int, Int) -> Unit = { _, _, _, _ -> },
        onEach: (Tool, String, ToolResult) -> Unit = { _, _, _ -> },
        priorTypedResults: List<ToolOutcome> = emptyList(),
        entry: ToolLoopEntry = ToolLoopEntry.WAKE,
        loopBrake: Boolean = true,
        round: Int = 1,
        maxParallel: Int = 4,
        onNeedConfirm: (ToolQueueItem.Run, List<ToolQueueItem>,
                        List<ToolQueueResult>, String) -> Unit
    ): ToolQueueOutcome {
        val canParallel = items.size in 2..maxParallel.coerceIn(2, 6) &&
            priorResults.isEmpty() &&
            !confirmedFirst &&
            items.all { isParallelSafeReadItem(it) }
        if (!canParallel) {
            return runQueue(
                ctx, items, token, confirmedFirst, userText, priorResults,
                isAborted, onProgress, onEach, priorTypedResults, entry,
                loopBrake, round, onNeedConfirm
            )
        }
        val runs = items.map { it as ToolQueueItem.Run }
        val total = runs.size
        runs.forEachIndexed { idx, r ->
            runCatching { onProgress(r.tool, r.arg, idx + 1, total) }
                .onFailure { AppLog.swallowed("ToolPipeline.parallelProgress", it) }
        }
        val futures = runs.map { run ->
            val call = ToolCallRequest(
                run.tool.safe().nameEn, run.typedArgs, run.arg, token
            )
            AppExecutors.io.submit(java.util.concurrent.Callable {
                if (isAborted() || Stop.isStopped(token)) {
                    ToolOutcome.Cancelled("已停止，「" + run.tool.safe().name + "」未执行")
                } else {
                    runSingleTyped(ctx, run.tool, call, token)
                }
            })
        }
        val results = ArrayList<ToolQueueResult>(total)
        val typed = ArrayList<ToolOutcome>(total)
        var aborted = false
        for (idx in runs.indices) {
            val run = runs[idx]
            val outcome = try {
                futures[idx].get(45_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                futures[idx].cancel(true)
                ToolOutcome.Failure("工具「" + run.tool.safe().name + "」执行超时")
            } catch (e: InterruptedException) {
                futures[idx].cancel(true)
                Thread.currentThread().interrupt()
                aborted = true
                ToolOutcome.Cancelled("已中断，「" + run.tool.safe().name + "」未完成")
            } catch (e: Exception) {
                ToolOutcome.Failure("工具「" + run.tool.safe().name + "」执行异常")
            }
            val legacy = outcome.toLegacy()
            if (outcome is ToolOutcome.Cancelled) aborted = true
            typed += outcome
            results += Triple(run.tool.safe().name, legacy.ok, legacy.text)
            runCatching { onEach(run.tool, run.arg, legacy) }
                .onFailure { AppLog.swallowed("ToolPipeline.parallelEach", it) }
        }
        return ToolQueueOutcome(
            results = results,
            paused = false,
            aborted = aborted,
            typedResults = typed
        )
    }

    /** 可测转发芯：全部参数原样交给执行层，不增删不重排。 */
    internal fun runQueue(
        items: List<ToolQueueItem>,
        token: Long,
        confirmedFirst: Boolean,
        userText: String,
        priorResults: List<ToolQueueResult>,
        isAborted: () -> Boolean,
        onProgress: (Tool, String, Int, Int) -> Unit,
        onEach: (Tool, String, ToolResult) -> Unit,
        onNeedConfirm: (ToolQueueItem.Run, List<ToolQueueItem>,
                        List<ToolQueueResult>, String) -> Unit,
        executor: (List<ToolQueueItem>, Long, Boolean, String,
                   List<ToolQueueResult>, () -> Boolean,
                   (Tool, String, Int, Int) -> Unit,
                   (Tool, String, ToolResult) -> Unit,
                   (ToolQueueItem.Run, List<ToolQueueItem>,
                    List<ToolQueueResult>, String) -> Unit)
            -> ToolQueueOutcome
    ): ToolQueueOutcome = executor(items, token, confirmedFirst,
        userText, priorResults, isAborted, onProgress, onEach,
        onNeedConfirm)

    /** 本段队列计划：能跑的、超额未执行的、进度总数（含超额）。 */
    data class QueuePlan(
        val capped: List<ToolQueueItem>,
        val overCap: Int,
        val total: Int
    )

    /**
     * 与旧 ToolQueue 内联算法等价：已跑件数算进上限，确认暂停
     * 续跑不重新计数；total 含超额件，进度「第几/共几」不变。
     */
    fun planQueue(items: List<ToolQueueItem>,
                  priorRealCount: Int): QueuePlan {
        // 删限制：一次多少件都全跑，不再最多 8 件
        val prior = priorRealCount.coerceAtLeast(0)
        return QueuePlan(items, 0, prior + items.size)
    }

    /** 结果计数：工具名空的是队列说明行，不算成功也不算失败。 */
    data class Counts(val ok: Int, val failed: Int, val notes: Int)

    fun counts(results: List<ToolQueueResult>): Counts = Counts(
        ok = results.count { it.first.isNotEmpty() && it.second },
        failed = results.count { it.first.isNotEmpty() && !it.second },
        notes = results.count { it.first.isEmpty() }
    )

    /** 真结果件数（说明行不算）：进度/上限计数统一走这里。 */
    fun realCount(results: List<ToolQueueResult>): Int =
        counts(results).let { it.ok + it.failed }

    enum class OutcomeKind {
        PAUSED_FOR_CONFIRM, ABORTED,
        COMPLETED_WITH_FAILURES, COMPLETED
    }

    /** 定性优先级：暂停等确认 > 已中断 > 有失败 > 全完成。 */
    fun classify(outcome: ToolQueueOutcome): OutcomeKind = when {
        outcome.paused -> OutcomeKind.PAUSED_FOR_CONFIRM
        outcome.aborted -> OutcomeKind.ABORTED
        counts(outcome.results).failed > 0 ->
            OutcomeKind.COMPLETED_WITH_FAILURES
        else -> OutcomeKind.COMPLETED
    }
}
