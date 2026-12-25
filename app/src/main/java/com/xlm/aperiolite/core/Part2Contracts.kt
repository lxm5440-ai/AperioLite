package com.xlm.aperiolite.core

/**
 * AperioLite 第二部分（长期记忆与 Agent 系统）与第一部分（AI Core 与工具系统）之间的最小稳定契约。
 *
 * 边界约定：
 * - 第一部分负责多模型路由、超时重试、流式输出、底层工具执行、网络与密钥安全。
 * - 第二部分仅通过本文件定义的接口调用底层能力，不重复实现底层引擎。
 */
data class ToolExecutionRequest(
    val toolName: String,
    val argsJson: String,
    val timeoutMs: Long = 30_000L,
    val idempotencyKey: String,
    val isHighRisk: Boolean = false
)

data class ToolExecutionResult(
    val success: Boolean,
    val output: String,
    val errorCode: String? = null,
    val retryable: Boolean = false,
    val durationMs: Long = 0L
)

/** 第一部分提供的统一模型调用接口 */
interface Part2ModelCaller {
    fun complete(
        systemPrompt: String,
        userPrompt: String,
        requireJson: Boolean = false
    ): Result<String>
}

/** 第一部分提供的统一工具执行接口 */
interface Part2ToolExecutor {
    fun listAvailableTools(): List<String>
    fun execute(request: ToolExecutionRequest): ToolExecutionResult
}

/** 风险授权门控：敏感或不可逆操作必须经用户确认 */
interface Part2ApprovalGate {
    fun requestApproval(
        actionTitle: String,
        riskReason: String,
        detail: String
    ): Boolean
}

/** 任务取消信号，由上层 UI 或调度器传入 */
interface Part2CancelSignal {
    fun isCancelled(): Boolean
}
