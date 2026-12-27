package com.xlm.aperiolite.core

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

// 2026-12-23 重架构第一步：自 Core.kt 机械搬移（同包，行为不变）。

/**
 * 长工具进度（生成视频要等几分钟这类）：工具在后台线程 report，
 * 界面层执行前挂 listener 把进度刷到活动条/通话胶囊，用户不用对着
 * 「正在做…」干等猜是不是卡死了。带停止代次：旧任务被停后迟到的
 * 进度不许串进新任务；没挂 listener 时 report 是空操作。
 */
object ToolProgress {
    private data class Listener(val token: Long,
                                val callback: (String) -> Unit)

    // 运行状态流（技术点 4）：每任务代次一份状态，
    // 新界面 collect 它看进度/终局，不再挂回调；
    // 旧 listen 回调保留，存量界面一字不改。
    // 只留最近 32 个任务的终局状态，长期用不涨。
    private val _states =
        MutableStateFlow<Map<Long, ToolRunState>>(emptyMap())
    val states: StateFlow<Map<Long, ToolRunState>> =
        _states.asStateFlow()

    /** 最近一件工具的状态（活动条类界面直接读）。 */
    private val _latest = MutableStateFlow<ToolRunState?>(null)
    val latest: StateFlow<ToolRunState?> = _latest.asStateFlow()

    private fun publish(state: ToolRunState) {
        _latest.value = state
        _states.update { cur ->
            val next = LinkedHashMap(cur)
            next[state.token] = state
            while (next.size > 32) {
                val oldest = next.keys.first()
                if (oldest == state.token) break
                next.remove(oldest)
            }
            next
        }
    }

    /** 执行层开跑时登记（runToolSafely 调用）。 */
    fun begin(token: Long, toolName: String) {
        publish(ToolRunState.Running(token, toolName))
    }

    /** 执行层收尾登记：成功/失败/已停止三态分开，
     *  collect 方不用读文案猜终局。 */
    fun finish(token: Long, toolName: String,
               ok: Boolean, text: String,
               cancelled: Boolean = false) {
        publish(if (cancelled)
            ToolRunState.Cancelled(token, toolName, text)
        else ToolRunState.Finished(token, toolName, ok, text))
    }

    /** 本任务的进度文字流（只发 Running 的进度，
     *  与旧 listen 回调同口径：已清洗、已节流）。 */
    fun progressFlow(token: Long): Flow<String> =
        states.map { map ->
            (map[token] as? ToolRunState.Running)?.progress
        }.distinctUntilChanged()
            .map { it.orEmpty() }
            .distinctUntilChanged()

    private val listeners = CopyOnWriteArrayList<Listener>()
    // 进度节流：同任务 200ms 内中间进度合并丢弃，首条与终局
    // （完成/失败/已停止/未执行）必达，不刷界面不丢结果
    private val lastReportAt = java.util.concurrent
        .ConcurrentHashMap<Long, Long>()
    private val NEWLINE_RE = Regex("[\\r\\n]+")
    private val TERMINAL_WORDS = listOf(
        "完成", "失败", "已停止", "未执行", "已办成")
    internal fun shouldPass(token: Long, text: String,
                            now: Long): Boolean {
        if (TERMINAL_WORDS.any { text.contains(it) }) {
            lastReportAt[token] = now; return true
        }
        val last = lastReportAt[token] ?: 0L
        if (now - last < 200L) return false
        lastReportAt[token] = now
        // 没注销干净的旧代次顺手清：只留最近一分钟的记录
        if (lastReportAt.size > 64) {
            lastReportAt.entries.removeIf {
                it.key != token && now - it.value > 60_000L
            }
        }
        return true
    }

    /** 界面层执行工具前挂上；返回注销函数，执行完必须注销。 */
    fun listen(onProgress: (String) -> Unit): () -> Unit {
        val listener = Listener(Stop.token(), onProgress)
        listeners += listener
        return {
            listeners -= listener
            // 本任务没监听者了就清节流记录：以前 lastReportAt
            // 按任务代次只增不减，长期用一直涨
            if (listeners.none { it.token == listener.token })
                lastReportAt.remove(listener.token)
        }
    }

    fun report(text: String, tokenOverride: Long? = null) {
        if (Stop.shouldAbort()) return
        // 进度是任意插件文本：压成一行封顶；冒充直达标注/已办成
        // 的进度不许上屏（进度不是结果），换成中性说法
        val clean = text.replace(NEWLINE_RE, " ")
            .trim().take(120)
        if (clean.isEmpty()) return
        val shown = if (com.xlm.aperiolite.data.FakeToolCallGuard
                .hasDirectLabel(clean) ||
            com.xlm.aperiolite.data.FakeToolCallGuard
                .containsCompletionClaim(clean))
            "正在执行工具…" else clean
        // 只报给本任务的监听者：以前全局只有一个 listener，
        // 主聊天/通话/唤醒窗同时挂时后挂的顶掉先挂的，
        // 进度串到别的界面、原界面对着「正在做」干等。
        // 执行线程绑了任务令牌就按令牌对，没绑才按当前代次。
        val token = tokenOverride ?: Stop.boundToken() ?: Stop.token()
        if (!shouldPass(token, shown, System.currentTimeMillis()))
            return
        // 状态流与回调同源同节流：collect 方看到的
        // 进度与旧界面回调逐字一致，不两套口径
        val running = _states.value[token]
            as? ToolRunState.Running
        publish(ToolRunState.Running(
            token, running?.toolName.orEmpty(), shown,
            running?.startedAt ?: System.currentTimeMillis()))
        for (listener in listeners) {
            if (listener.token != token) continue
            try { listener.callback(shown) } catch (e: Exception) { AppLog.swallowed("ToolProgress", e) }
        }
    }
}
