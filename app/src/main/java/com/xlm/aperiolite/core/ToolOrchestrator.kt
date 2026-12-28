package com.xlm.aperiolite.core

import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.ToolResult
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * P2 工具调度与任务编排器。
 *
 * 完整流水线：
 * 用户请求 → 意图识别（IntentClassifier）→ 能力目录筛选（CandidateRanker）
 * → 任务规划（TaskPlanner）→ 权限确认（PermissionGate）→ 防循环（LoopGuard）
 * → 工具执行（超时 / 有界重试 / 取消 / 回退）→ 结果验证（ResultVerifier）
 * → 学习反馈（SelfEvolutionEngine）
 */
object ToolOrchestrator {

    enum class ActionType { READ, WRITE, EXTERNAL_MUTATION, ANALYZE }

    enum class VerifyStatus { VERIFIED_SUCCESS, FAILURE, UNVERIFIED }

    data class ClassifiedIntent(
        val rawText: String,
        val domain: String,
        val actionType: ActionType,
        val requiresNetwork: Boolean,
        val isMultiStep: Boolean,
        val keywords: Set<String>
    )

    data class ToolCandidate(
        val toolName: String,
        val domain: String,
        val capabilities: Set<String>,
        val risk: Risk = Risk.SAFE,
        val costScore: Int = 0, // 0=免费, 1=计量, 2=付费
        val basePriority: Int = 0,
        val estimatedLatencyMs: Long = 1000L
    )

    data class RankedCandidate(
        val candidate: ToolCandidate,
        val totalScore: Double,
        val historicalSuccessRate: Int?,
        val reason: String
    )

    data class PlanStep(
        val id: String,
        val toolName: String,
        val input: String,
        val domain: String,
        val risk: Risk,
        val dependsOn: List<String> = emptyList(),
        val fallbackTools: List<String> = emptyList(),
        val timeoutMs: Long = 20_000L,
        val maxRetries: Int = 1,
        val requiresConfirmation: Boolean = risk != Risk.SAFE,
        /** 候选回退工具各自的风险，避免回退时继承主工具的低风险。 */
        val fallbackRiskByTool: Map<String, Risk> = emptyMap()
    )

    data class ExecutionPlan(
        val intent: ClassifiedIntent,
        val steps: List<PlanStep>,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    data class StepOutcome(
        val stepId: String,
        val executedTool: String,
        val ok: Boolean,
        val verifyStatus: VerifyStatus,
        val output: String,
        val attempts: Int,
        val latencyMs: Long,
        val usedFallback: Boolean = false,
        val blockedReason: String = ""
    )

    data class PlanReport(
        val plan: ExecutionPlan,
        val outcomes: List<StepOutcome>,
        val allVerified: Boolean,
        val aborted: Boolean,
        val totalLatencyMs: Long
    )

    /** 1. 轻量确定性意图识别（零模型成本、离线可用）。 */
    fun classifyIntent(text: String): ClassifiedIntent {
        val t = text.trim()
        val lower = t.lowercase()
        val domain = when {
            listOf("github", "issue", "pr", "pull request", "仓库", "代码").any { it in lower } -> "github"
            listOf("gmail", "outlook", "邮件", "邮箱", "发信", "收件箱").any { it in lower } -> "mail"
            listOf("mcp", "工具服务", "服务器").any { it in lower } -> "mcp"
            listOf("记住", "记忆", "忘记", "偏好").any { it in lower } -> "memory"
            listOf("搜索", "查一下", "联网", "新闻", "最新").any { it in lower } -> "web_search"
            listOf("文件", "文档", "表格", "pdf", "读取").any { it in lower } -> "document"
            else -> "general"
        }
        val isMutation = listOf("创建", "新建", "发送", "发给", "删除", "移除", "修改", "提交", "发布", "更新", "create", "send", "delete")
            .any { it in lower }
        val actionType = when {
            isMutation && domain in setOf("github", "mail", "mcp") -> ActionType.EXTERNAL_MUTATION
            isMutation -> ActionType.WRITE
            listOf("总结", "分析", "比较", "规划").any { it in lower } -> ActionType.ANALYZE
            else -> ActionType.READ
        }
        val requiresNetwork = domain in setOf("github", "mail", "mcp", "web_search")
        // 识别器与拆分器使用同一组分隔符，避免「再」/英文分号
        // 被判成多步却没有真正拆开。
        val isMultiStep = listOf("然后", "并且", "再", "接着", "同时",
            "；", ";", "\n").any { it in t }
        val keywords = lower.split(Regex("[\\s,，。；;、：:!?！？/()（）]+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
            .toSet()
        return ClassifiedIntent(t, domain, actionType, requiresNetwork, isMultiStep, keywords)
    }

    /** 2. 候选工具评分：结合能力匹配、历史成功率、成本、耗时。 */
    fun rankCandidates(
        intent: ClassifiedIntent,
        candidates: List<ToolCandidate>,
        allowPaid: Boolean = false
    ): List<RankedCandidate> {
        val profiles = SelfEvolutionEngine.profiles().associateBy { it.toolName }
        return candidates
            .filter { it.risk != Risk.BLOCK }
            .filter { allowPaid || it.costScore < 2 }
            .map { c ->
                val domainScore = when {
                    c.domain == intent.domain -> 40.0
                    c.capabilities.any { cap -> cap.lowercase() in intent.keywords } -> 25.0
                    else -> 0.0
                }
                val capOverlap = c.capabilities.count { cap ->
                    intent.keywords.any { kw -> kw.contains(cap.lowercase()) || cap.lowercase().contains(kw) }
                }.coerceAtMost(5) * 6.0
                val profile = profiles[c.toolName]
                val historyScore = when {
                    profile == null || profile.samples < 5 -> 5.0
                    else -> ((profile.successRate ?: 50) - 50) * 0.4
                }
                val costPenalty = c.costScore * 10.0
                val latencyPenalty = (c.estimatedLatencyMs / 2000.0).coerceAtMost(10.0)
                val total = domainScore + capOverlap + c.basePriority + historyScore - costPenalty - latencyPenalty
                val reason = buildString {
                    append(if (c.domain == intent.domain) "领域匹配" else "泛用")
                    if (profile?.successRate != null && profile.samples >= 5) {
                        append(" · 成功率").append(profile.successRate).append("%")
                    }
                    if (c.costScore == 0) append(" · 免费")
                }
                RankedCandidate(c, total, profile?.successRate, reason)
            }
            .sortedWith(compareByDescending<RankedCandidate> { it.totalScore }.thenBy { it.candidate.toolName })
    }

    /** 3. 任务规划：支持单步与多步拆分；每步固定使用选定工具，不自动换工具。 */
    fun buildPlan(
        intent: ClassifiedIntent,
        rankedCandidates: List<RankedCandidate>,
        maxSteps: Int = Int.MAX_VALUE
    ): ExecutionPlan {
        if (rankedCandidates.isEmpty()) {
            return ExecutionPlan(intent, emptyList())
        }
        val splitPattern = Regex("(然后|接着|并且|同时|再|[；;\\n])+")
        val rawSegments = if (intent.isMultiStep) {
            intent.rawText.split(splitPattern)
                .map { it.trim() }
                .filter { it.length >= 2 }
                .take(maxSteps.coerceAtLeast(1))
        } else listOf(intent.rawText)
        val separators = if (intent.isMultiStep) {
            splitPattern.findAll(intent.rawText).map { it.value.trim() }.toList()
        } else emptyList()
        // 「同时/并且」加入当前并行组；「然后/接着/再/分号」开启下一组，
        // 下一组依赖上一整组完成，而不是错误地把所有动作串成单链。
        val dependencies = ArrayList<List<String>>(rawSegments.size)
        var currentGroup = mutableListOf<String>()
        var currentGroupBase = emptyList<String>()
        rawSegments.forEachIndexed { idx, _ ->
            if (idx == 0) {
                dependencies.add(emptyList())
                currentGroup = mutableListOf("step_1")
                currentGroupBase = emptyList()
            } else {
                val separator = separators.getOrNull(idx - 1).orEmpty()
                if (separator == "同时" || separator == "并且") {
                    dependencies.add(currentGroupBase)
                    currentGroup.add("step_${idx + 1}")
                } else {
                    val deps = currentGroup.toList()
                    dependencies.add(deps)
                    currentGroupBase = deps
                    currentGroup = mutableListOf("step_${idx + 1}")
                }
            }
        }
        val segments = rawSegments
        val steps = segments.mapIndexed { idx, seg ->
            val segIntent = if (segments.size == 1) intent else classifyIntent(seg)
            val segCandidates = rankedCandidates.filter {
                it.candidate.domain == segIntent.domain || segIntent.domain == "general"
            }.ifEmpty { rankedCandidates }
            val primary = segCandidates.first().candidate
            PlanStep(
                id = "step_${idx + 1}",
                toolName = primary.toolName,
                input = seg,
                domain = primary.domain,
                risk = primary.risk,
                dependsOn = dependencies.getOrElse(idx) { emptyList() },
                // 只读/分析任务预留同领域备选工具；写入和外部修改不自动换法，
                // 避免主工具结果不确定时重复产生副作用。
                fallbackTools = if (segIntent.actionType == ActionType.READ ||
                    segIntent.actionType == ActionType.ANALYZE) {
                    segCandidates.drop(1).map { it.candidate }
                        .filter { it.risk != Risk.BLOCK }
                        .map { it.toolName }.distinct()
                } else emptyList(),
                fallbackRiskByTool = if (segIntent.actionType == ActionType.READ ||
                    segIntent.actionType == ActionType.ANALYZE) {
                    segCandidates.drop(1).map { it.candidate }
                        .associate { it.toolName to it.risk }
                } else emptyMap(),
                requiresConfirmation = primary.risk != Risk.SAFE ||
                    segIntent.actionType == ActionType.EXTERNAL_MUTATION
            )
        }
        return ExecutionPlan(intent, steps)
    }

    /** 4. 防止工具调用死循环的滑动窗口检测器。 */
    class LoopGuard(private val maxSameCall: Int = 1) {
        private val counts = HashMap<String, Int>()

        fun fingerprint(toolName: String, input: String): String =
            toolName.trim().lowercase() + "::" + input.trim().lowercase().replace(Regex("\\s+"), " ")

        fun allow(toolName: String, input: String): Pair<Boolean, String> {
            val key = fingerprint(toolName, input)
            val next = (counts[key] ?: 0) + 1
            counts[key] = next
            return if (next > maxSameCall) {
                false to "检测到重复调用「$toolName」超过 $maxSameCall 次，已拦截循环"
            } else {
                true to ""
            }
        }
    }

    /** 5. 结果验证器：区分 VERIFIED_SUCCESS / FAILURE / UNVERIFIED。 */
    fun verifyResult(result: ToolResult): VerifyStatus {
        val text = result.text.trim()
        // 超时/中断后底层操作可能已经发生，不能当普通失败
        // 自动换工具重做，否则会重复发送/创建/修改。
        if (listOf("执行状态可能未知", "执行状态需核实",
                "结果状态未知").any { it in text })
            return VerifyStatus.UNVERIFIED
        if (!result.ok) return VerifyStatus.FAILURE
        if (text.isEmpty()) return VerifyStatus.UNVERIFIED
        // 部分成功/长报告也可能含失败项；不能因为文本较长
        // 就把它误判成整步已验证成功。兼容常见的「失败 0 件」
        // 汇总，只有明确非零/未说明数量的失败才降为未验证。
        val hardUnverified = listOf("未完成", "报错", "异常",
            "无法核实", "待确认操作", "尚未连接")
        if (hardUnverified.any { it in text }) {
            return VerifyStatus.UNVERIFIED
        }
        val hasFailure = "失败" in text
        val positiveFailureCount =
            Regex("失败\\s*[:：=]?\\s*[1-9]\\d*").containsMatchIn(text) ||
            Regex("[1-9]\\d*\\s*(?:项|件|个)?失败").containsMatchIn(text)
        val zeroFailureCount =
            Regex("失败\\s*[:：=]?\\s*0(?:\\D|$)").containsMatchIn(text) ||
            Regex("0\\s*(?:项|件|个)?失败").containsMatchIn(text)
        if (positiveFailureCount || (hasFailure && !zeroFailureCount)) {
            return VerifyStatus.UNVERIFIED
        }
        return VerifyStatus.VERIFIED_SUCCESS
    }

    /** 6. 执行完整计划：权限确认、防循环、超时、单次执行与学习反馈；失败不换工具、不自动重试。 */
    fun executePlan(
        plan: ExecutionPlan,
        permissionApprover: (PlanStep) -> Boolean = {
            !it.requiresConfirmation && it.risk != Risk.CONFIRM
        },
        isCancelled: () -> Boolean = { Stop.shouldAbort() },
        executor: (toolName: String, input: String) -> ToolResult
    ): PlanReport {
        val startAll = System.currentTimeMillis()
        val invalidPlanReason = validatePlan(plan)
        if (invalidPlanReason != null) {
            // 计划在执行前整体拒绝：重复 ID、未知依赖或前向依赖
            // 会破坏 completed 账本的唯一性/顺序语义，不能边跑边猜。
            val rejected = plan.steps.map { step ->
                StepOutcome(
                    stepId = step.id,
                    executedTool = step.toolName,
                    ok = false,
                    verifyStatus = VerifyStatus.UNVERIFIED,
                    output = invalidPlanReason,
                    attempts = 0,
                    latencyMs = 0L,
                    blockedReason = "invalid_plan"
                )
            }
            return PlanReport(
                plan = plan,
                outcomes = rejected,
                allVerified = false,
                aborted = true,
                totalLatencyMs = (System.currentTimeMillis() - startAll).coerceAtLeast(0L)
            )
        }
        val guard = LoopGuard()
        val outcomes = ArrayList<StepOutcome>()
        var aborted = false

        val completed = LinkedHashMap<String, StepOutcome>()
        for (step in plan.steps) {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                aborted = true
                outcomes += StepOutcome(
                    stepId = step.id,
                    executedTool = step.toolName,
                    ok = false,
                    verifyStatus = VerifyStatus.FAILURE,
                    output = "任务已取消",
                    attempts = 0,
                    latencyMs = 0L,
                    blockedReason = "cancelled"
                )
                break
            }
            if (step.risk == Risk.BLOCK) {
                val blocked = StepOutcome(
                    stepId = step.id, executedTool = step.toolName,
                    ok = false, verifyStatus = VerifyStatus.FAILURE,
                    output = "该工具被安全策略禁止，未执行。",
                    attempts = 0, latencyMs = 0L,
                    blockedReason = "risk_blocked"
                )
                outcomes += blocked
                completed[step.id] = blocked
                continue
            }

            val unmetDependencies = step.dependsOn.filter { dependencyId ->
                completed[dependencyId]?.verifyStatus != VerifyStatus.VERIFIED_SUCCESS
            }
            if (unmetDependencies.isNotEmpty()) {
                val skipped = StepOutcome(
                    stepId = step.id, executedTool = step.toolName,
                    ok = false, verifyStatus = VerifyStatus.UNVERIFIED,
                    output = "前置步骤未验证成功，已跳过本步骤：" +
                        unmetDependencies.joinToString("、"),
                    attempts = 0, latencyMs = 0L,
                    blockedReason = "dependency_failed"
                )
                outcomes += skipped
                completed[step.id] = skipped
                continue
            }

            // Risk.CONFIRM 是硬门槛，不能通过手动把
            // requiresConfirmation=false 降成普通安全步骤。
            val requiresApproval = step.requiresConfirmation ||
                step.risk == Risk.CONFIRM
            if (requiresApproval && !permissionApprover(step)) {
                val blocked = StepOutcome(
                    stepId = step.id,
                    executedTool = step.toolName,
                    ok = false,
                    verifyStatus = VerifyStatus.UNVERIFIED,
                    output = "该操作涉及敏感或外部修改，等待用户确认后执行。",
                    attempts = 0,
                    latencyMs = 0L,
                    blockedReason = "confirmation_required"
                )
                outcomes += blocked
                completed[step.id] = blocked
                continue
            }

            // 混合计划按每个步骤自身的动作类型决定回退；
            // 不能因整句里包含一个写操作，就连带禁用前面只读步骤的安全回退。
            // 写入/外部修改即使工具风险标记为 SAFE，也不自动重试或换工具。
            val stepActionType = classifyIntent(step.input).actionType
            val mayFallback = stepActionType == ActionType.READ ||
                stepActionType == ActionType.ANALYZE
            val candidates = (listOf(step.toolName) +
                if (mayFallback) step.fallbackTools else emptyList()).distinct()
            var finalOutcome: StepOutcome? = null

            for ((idx, toolName) in candidates.withIndex()) {
                if (idx > 0) {
                    val fallbackRisk = step.fallbackRiskByTool[toolName]
                        ?: step.risk
                    if (fallbackRisk == Risk.BLOCK) {
                        // 回退工具未获准时，保留主工具真实失败结果；
                        // 不把未执行的回退工具记成 executedTool。
                        break
                    }
                    val fallbackNeedsApproval = step.requiresConfirmation ||
                        fallbackRisk == Risk.CONFIRM
                    if (fallbackNeedsApproval && !permissionApprover(
                            step.copy(toolName = toolName, risk = fallbackRisk,
                                requiresConfirmation = true))) {
                        // 回退工具未获单独确认：停止候选链，最终报告
                        // 仍指向已执行失败的主工具，而非未执行的回退项。
                        break
                    }
                }
                val (allowed, guardMsg) = guard.allow(toolName, step.input)
                if (!allowed) {
                    finalOutcome = StepOutcome(
                        stepId = step.id,
                        executedTool = toolName,
                        ok = false,
                        verifyStatus = VerifyStatus.FAILURE,
                        output = guardMsg,
                        attempts = 0,
                        latencyMs = 0L,
                        blockedReason = "loop_guard"
                    )
                    break
                }

                // 写操作即使被错误标为 SAFE，也绝不自动重试；
                // 只有只读/分析步骤允许有限重试，避免重复创建/发送/修改。
                val allowedRetries = if (mayFallback && !requiresApproval)
                    step.maxRetries.coerceIn(0, 2) else 0
                var attempts = 0
                var lastRes: ToolResult? = null
                var stepLatency = 0L

                while (attempts <= allowedRetries) {
                    if (isCancelled() || Thread.currentThread().isInterrupted) {
                        aborted = true
                        break
                    }
                    attempts++
                    val t0 = System.currentTimeMillis()
                    lastRes = runWithTimeout(step.timeoutMs) { executor(toolName, step.input) }
                    stepLatency += (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                    // Future.get 被中断时 runWithTimeout 会恢复线程中断标记；
                    // 必须把它提升为任务取消态，不能只留下 UNVERIFIED 结果。
                    if (Thread.currentThread().isInterrupted) {
                        aborted = true
                        break
                    }
                    // 结果未验证/状态未知时禁止自动重试；
                    // 可能已产生副作用，重试会造成重复操作。
                    if (lastRes.ok ||
                        verifyResult(lastRes) == VerifyStatus.UNVERIFIED) break
                    if (attempts <= allowedRetries) {
                        val backoff = (150L * attempts).coerceAtMost(600L)
                        try {
                            Thread.sleep(backoff)
                        } catch (interrupted: InterruptedException) {
                            // 中断必须作为取消向上传递，不能吞掉后继续重试/执行回退。
                            Thread.currentThread().interrupt()
                            aborted = true
                            break
                        }
                    }
                }

                if (aborted) {
                    finalOutcome = StepOutcome(
                        step.id, toolName, false, VerifyStatus.FAILURE,
                        "任务已取消", attempts, stepLatency, idx > 0, "cancelled"
                    )
                    break
                }

                val res = lastRes ?: ToolResult(false, "工具未返回结果")
                val status = verifyResult(res)
                // 真实执行结果回流至 SelfEvolutionEngine
                SelfEvolutionEngine.observe(
                    toolName = toolName,
                    domain = step.domain,
                    ok = res.ok,
                    verified = status == VerifyStatus.VERIFIED_SUCCESS,
                    latencyMs = stepLatency
                )

                val candidateOutcome = StepOutcome(
                    stepId = step.id,
                    executedTool = toolName,
                    ok = res.ok,
                    verifyStatus = status,
                    output = res.text,
                    attempts = attempts,
                    latencyMs = stepLatency,
                    usedFallback = idx > 0
                )
                finalOutcome = candidateOutcome
                // 未知状态不可触发回退：底层动作可能已发生，
                // 只能让上层明示需核实，不能再换工具重复执行。
                if (status == VerifyStatus.UNVERIFIED ||
                    (res.ok && status != VerifyStatus.FAILURE)) break
            }

            if (finalOutcome != null) {
                outcomes += finalOutcome
                completed[step.id] = finalOutcome
            }
            if (aborted) break
        }

        val totalMs = (System.currentTimeMillis() - startAll).coerceAtLeast(0L)
        return PlanReport(
            plan = plan,
            outcomes = outcomes,
            allVerified = outcomes.isNotEmpty() &&
                outcomes.all { it.verifyStatus == VerifyStatus.VERIFIED_SUCCESS },
            aborted = aborted,
            totalLatencyMs = totalMs
        )
    }

    /**
     * 执行前校验依赖图：ID 必须非空且唯一；每个依赖必须存在并且
     * 位于当前步骤之前。拒绝循环/前向引用，避免部分动作已经执行
     * 后才发现计划结构无效。
     */
    internal fun validatePlan(plan: ExecutionPlan): String? {
        val ids = plan.steps.map { it.id.trim() }
        if (ids.any { it.isEmpty() }) return "任务计划包含空步骤 ID，已整体拒绝执行。"
        if (ids.toSet().size != ids.size) return "任务计划包含重复步骤 ID，已整体拒绝执行。"
        val indexById = ids.withIndex().associate { it.value to it.index }
        plan.steps.forEachIndexed { index, step ->
            if (step.toolName.isBlank())
                return "步骤 ${step.id} 未指定执行工具，已整体拒绝执行。"
            if (step.toolName != step.toolName.trim())
                return "步骤 ${step.id} 的工具名称包含首尾空格，已整体拒绝执行。"
            if (step.fallbackTools.any { it.isBlank() || it != it.trim() })
                return "步骤 ${step.id} 包含空白或格式错误的回退工具名称，已整体拒绝执行。"
            if (step.fallbackTools.size != step.fallbackTools.distinct().size ||
                step.toolName in step.fallbackTools)
                return "步骤 ${step.id} 的回退工具重复或与主工具相同，已整体拒绝执行。"
            if (step.fallbackRiskByTool.keys.any { it !in step.fallbackTools })
                return "步骤 ${step.id} 的回退风险配置引用了未声明的回退工具，已整体拒绝执行。"
            if (step.timeoutMs <= 0L)
                return "步骤 ${step.id} 的超时时间必须大于 0，已整体拒绝执行。"
            val dependencies = step.dependsOn.map { it.trim() }
            if (dependencies.any { it.isEmpty() })
                return "步骤 ${step.id} 包含空依赖 ID，已整体拒绝执行。"
            val unknown = dependencies.firstOrNull { it !in indexById }
            if (unknown != null)
                return "步骤 ${step.id} 引用了不存在的前置步骤 $unknown，已整体拒绝执行。"
            val forward = dependencies.firstOrNull { (indexById[it] ?: Int.MAX_VALUE) >= index }
            if (forward != null)
                return "步骤 ${step.id} 依赖尚未执行的步骤 $forward，可能形成循环，已整体拒绝执行。"
        }
        return null
    }

    /** 判断步骤是否可安全参与同批只读并行（严格排除写操作、需确认及高风险工具）。 */
    fun isParallelSafeReadStep(step: PlanStep): Boolean {
        if (step.risk != Risk.SAFE || step.requiresConfirmation) return false
        val action = classifyIntent(step.input).actionType
        return action == ActionType.READ || action == ActionType.ANALYZE
    }

    /**
     * 按依赖图与风险等级把计划拆成可执行的有序批次：
     * - 同一批内无相互依赖且均为只读安全的步骤可并行执行；
     * - 写入、外部修改、需要确认或有未完成依赖的步骤单独成批严格串行。
     */
    fun groupParallelBatches(steps: List<PlanStep>, maxBatchSize: Int = 4): List<List<PlanStep>> {
        if (steps.isEmpty()) return emptyList()
        val cap = maxBatchSize.coerceIn(1, 8)
        val batches = ArrayList<List<PlanStep>>()
        val remaining = steps.toMutableList()
        val placedIds = HashSet<String>()

        while (remaining.isNotEmpty()) {
            val ready = remaining.filter { step ->
                step.dependsOn.all { it in placedIds }
            }
            if (ready.isEmpty()) {
                // 异常/循环依赖兜底：按原序逐个串行，交给 executePlan 的校验拦截
                val first = remaining.removeAt(0)
                batches += listOf(first)
                placedIds += first.id
                continue
            }
            val first = ready.first()
            if (!isParallelSafeReadStep(first)) {
                remaining.remove(first)
                batches += listOf(first)
                placedIds += first.id
            } else {
                val parallel = ready.filter { isParallelSafeReadStep(it) }.take(cap)
                remaining.removeAll(parallel)
                batches += parallel
                parallel.forEach { placedIds += it.id }
            }
        }
        return batches
    }

    /**
     * 支持只读无依赖步骤安全并行的计划执行器：
     * 写操作、外部修改与确认步骤仍严格串行；同批并行完成后按原顺序写入 outcomes。
     */
    fun executePlanParallel(
        plan: ExecutionPlan,
        maxBatchSize: Int = 4,
        permissionApprover: (PlanStep) -> Boolean = {
            !it.requiresConfirmation && it.risk != Risk.CONFIRM
        },
        isCancelled: () -> Boolean = { Stop.shouldAbort() },
        executor: (toolName: String, input: String) -> ToolResult
    ): PlanReport {
        val startAll = System.currentTimeMillis()
        val invalidPlanReason = validatePlan(plan)
        if (invalidPlanReason != null) {
            return executePlan(plan, permissionApprover, isCancelled, executor)
        }
        val batches = groupParallelBatches(plan.steps, maxBatchSize)
        if (batches.all { it.size <= 1 }) {
            return executePlan(plan, permissionApprover, isCancelled, executor)
        }
        val guard = LoopGuard()
        val completed = LinkedHashMap<String, StepOutcome>()
        val outcomes = ArrayList<StepOutcome>()
        var aborted = false

        for (batch in batches) {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                aborted = true
                for (step in batch) {
                    outcomes += StepOutcome(
                        stepId = step.id,
                        executedTool = step.toolName,
                        ok = false,
                        verifyStatus = VerifyStatus.FAILURE,
                        output = "任务已取消",
                        attempts = 0,
                        latencyMs = 0L,
                        blockedReason = "cancelled"
                    )
                }
                break
            }
            if (batch.size == 1) {
                val step = batch[0]
                // 必须先核对依赖，再进入 executePlan；否则清空 dependsOn 后
                // 会先执行副作用，随后才发现前置步骤失败，造成越权执行。
                val unmet = step.dependsOn.filter {
                    completed[it]?.verifyStatus != VerifyStatus.VERIFIED_SUCCESS
                }
                val singleReport = if (unmet.isEmpty()) {
                    executePlan(
                        plan.copy(steps = listOf(step.copy(dependsOn = emptyList()))),
                        permissionApprover,
                        isCancelled,
                        executor
                    )
                } else null
                val outcome = if (unmet.isNotEmpty()) {
                    StepOutcome(
                        stepId = step.id, executedTool = step.toolName,
                        ok = false, verifyStatus = VerifyStatus.UNVERIFIED,
                        output = "前置步骤未验证成功，已跳过本步骤：" + unmet.joinToString("、"),
                        attempts = 0, latencyMs = 0L,
                        blockedReason = "dependency_failed"
                    )
                } else {
                    singleReport?.outcomes?.firstOrNull() ?: StepOutcome(
                        stepId = step.id, executedTool = step.toolName,
                        ok = false, verifyStatus = VerifyStatus.UNVERIFIED,
                        output = "单步执行未返回结果，已阻止后续步骤。",
                        attempts = 0, latencyMs = 0L,
                        blockedReason = "missing_execution_result"
                    )
                }
                outcomes += outcome
                completed[step.id] = outcome
                if (singleReport?.aborted == true && unmet.isEmpty()) {
                    aborted = true
                    break
                }
                continue
            }

            // 多步骤只读安全并行批次
            val futures = batch.map { step ->
                val unmet = step.dependsOn.filter {
                    completed[it]?.verifyStatus != VerifyStatus.VERIFIED_SUCCESS
                }
                val (allowed, guardMsg) = if (unmet.isEmpty()) {
                    guard.allow(step.toolName, step.input)
                } else true to ""
                val future = AppExecutors.io.submit(Callable {
                    if (unmet.isNotEmpty()) {
                        return@Callable StepOutcome(
                            stepId = step.id, executedTool = step.toolName,
                            ok = false, verifyStatus = VerifyStatus.UNVERIFIED,
                            output = "前置步骤未验证成功，已跳过本步骤：" + unmet.joinToString("、"),
                            attempts = 0, latencyMs = 0L,
                            blockedReason = "dependency_failed"
                        )
                    }
                    if (!allowed) {
                        return@Callable StepOutcome(
                            stepId = step.id, executedTool = step.toolName,
                            ok = false, verifyStatus = VerifyStatus.FAILURE,
                            output = guardMsg, attempts = 0, latencyMs = 0L,
                            blockedReason = "loop_guard"
                        )
                    }
                    val t0 = System.currentTimeMillis()
                    val res = runWithTimeout(step.timeoutMs) { executor(step.toolName, step.input) }
                    val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                    val status = verifyResult(res)
                    SelfEvolutionEngine.observe(
                        toolName = step.toolName,
                        domain = step.domain,
                        ok = res.ok,
                        verified = status == VerifyStatus.VERIFIED_SUCCESS,
                        latencyMs = elapsed
                    )
                    StepOutcome(
                        stepId = step.id,
                        executedTool = step.toolName,
                        ok = res.ok,
                        verifyStatus = status,
                        output = res.text,
                        attempts = 1,
                        latencyMs = elapsed
                    )
                })
                step to future
            }

            for ((step, future) in futures) {
                val outcome = try {
                    future.get((step.timeoutMs + 2_000L).coerceAtMost(125_000L), TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    future.cancel(true)
                    StepOutcome(
                        stepId = step.id, executedTool = step.toolName,
                        ok = false, verifyStatus = VerifyStatus.UNVERIFIED,
                        output = "并行工具执行超时，执行状态需核实",
                        attempts = 1, latencyMs = step.timeoutMs
                    )
                } catch (e: InterruptedException) {
                    future.cancel(true)
                    Thread.currentThread().interrupt()
                    aborted = true
                    StepOutcome(
                        stepId = step.id, executedTool = step.toolName,
                        ok = false, verifyStatus = VerifyStatus.FAILURE,
                        output = "任务已取消", attempts = 1, latencyMs = 0L,
                        blockedReason = "cancelled"
                    )
                } catch (e: Exception) {
                    StepOutcome(
                        stepId = step.id, executedTool = step.toolName,
                        ok = false, verifyStatus = VerifyStatus.FAILURE,
                        output = "并行工具执行异常：${ErrorText.of(e, "未知错误")}",
                        attempts = 1, latencyMs = 0L
                    )
                }
                outcomes += outcome
                completed[step.id] = outcome
            }
            if (aborted) break
        }

        val totalMs = (System.currentTimeMillis() - startAll).coerceAtLeast(0L)
        return PlanReport(
            plan = plan,
            outcomes = outcomes,
            allVerified = outcomes.isNotEmpty() &&
                outcomes.all { it.verifyStatus == VerifyStatus.VERIFIED_SUCCESS },
            aborted = aborted,
            totalLatencyMs = totalMs
        )
    }

    private fun runWithTimeout(timeoutMs: Long, block: () -> ToolResult): ToolResult {
        val safeTimeout = timeoutMs.coerceIn(500L, 120_000L)
        val pool = AppExecutors.newSerial("tool-orch")
        var future: java.util.concurrent.Future<ToolResult>? = null
        return try {
            val submitted = pool.submit(Callable { block() })
            future = submitted
            submitted.get(safeTimeout, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future?.cancel(true)
            ToolResult(false, "工具执行超时（超过 ${safeTimeout}ms），已请求中断；若工具不响应中断，执行状态可能未知")
        } catch (e: InterruptedException) {
            future?.cancel(true)
            Thread.currentThread().interrupt()
            ToolResult(false, "工具执行等待被中断，执行状态需核实")
        } catch (e: Exception) {
            ToolResult(false, "工具执行异常：${ErrorText.of(e, "未知错误")}")
        } finally {
            pool.shutdownNow()
        }
    }
}
