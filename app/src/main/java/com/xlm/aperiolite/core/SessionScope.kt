package com.xlm.aperiolite.core

/**
 * 会话作用域：全局单例状态防串话的统一清场口
 * （2026-12-23 瘦身收口）。
 *
 * 问题形状：附图/附视频/框选区/本轮素材/刚用工具/播报
 * 磁带/屏幕元素快照都是进程级单例，只靠 5 分钟新鲜期
 * 兜底。用户切到另一个对话、或悬浮窗与主聊天轮流说话
 * 时，上一会话的素材会在新鲜期内被下一会话误用
 * （拿错图改、补错路径、重念错话），这就是串话。
 *
 * 用法：主界面在 currentChatId 变化（切换/新建/删除/
 * 恢复对话页）时调 [bind] 传对话页 id（不放用户
 * 内容）；标识变了就逐个调已注册单例的清场回调。
 * 首次 bind 不清场（状态可能是本会话刚登记的，
 * 清了反而丢附图）；同标识重复 bind 无副作用。
 * 底部窗/通话不切对话页、不走 bind：它们的任务级
 * 状态靠新一句开始时各自重置（如工具观察账本
 * resetToolLoopLedger），不靠这里清场。
 *
 * 已注册清场的任务级观察状态举例：工具观察账本+
 * 累计指纹（ToolQueue 的 ToolObservationLedger）——
 * 它只记已完成/成功只读名单供模型参考，清掉不放行
 * 任何执行，留着反而把上一对话的已完成串到新对话
 * 逼模型跳过该查的，所以注册清场。
 *
 * 不注册清场的（刻意保留全局语义，注册了反而降安全）：
 * - ExternalTaint 外部污染标记：跨对话也该继续拦
 *   外部内容触发的发送/删除，清掉等于开后门；
 * - Stop/Idempotency 等执行闸门：清掉会放行本该拦
 *   的重复/已停止任务（账本不是闸门，别混为一谈）；
 * - NodeServer/BluetoothHub/PluginRegistry 等设备级
 *   状态：与对话无关，切对话不该断设备/卸插件。
 *
 * 持久化口径：会话级状态默认不落盘（落盘会把陈旧
 * 素材在进程重启后复活串话，且附图/结果文本落盘
 * 扩大隐私面）。只有低敏、可校验新鲜度与归属的
 * 状态才许持久化（如 JustUsedTools 只存工具名，
 * 带归属+时刻，恢复时对不上/过期一律丢弃，
 * 见 [persistedFresh]）。
 */
object SessionScope {

    private val lock = Any()
    private var owner: String? = null
    private var generation = 0L
    private val clearers = LinkedHashMap<String, () -> Unit>()

    /** 当前会话标识；还没 bind 过返回 null。 */
    fun currentOwner(): String? = synchronized(lock) { owner }

    /** 切换代次：每真切换一次 +1，异步回调可拿它判过期。 */
    fun generation(): Long = synchronized(lock) { generation }

    /**
     * 注册一个单例的清场回调（同名重复注册只留最后一份，
     * 单例 init 时注册一次即可）。回调在切换线程同步执行，
     * 必须轻量、绝不抛异常——抛了也只记日志，不挡其余
     * 单例清场，更不挡界面切对话。
     */
    fun register(name: String, clear: () -> Unit) {
        synchronized(lock) { clearers[name] = clear }
    }

    /** 已注册清场名单（排查/单测用）。 */
    fun registeredNames(): List<String> =
        synchronized(lock) { clearers.keys.toList() }

    /**
     * 绑定当前会话。返回是否发生了真切换（并已清场）。
     * 空标识忽略（界面拿不到 id 时不许误清全场）。
     */
    fun bind(newOwner: String): Boolean {
        val clean = newOwner.trim()
        if (clean.isEmpty()) return false
        val toClear: List<Pair<String, () -> Unit>>
        synchronized(lock) {
            val old = owner
            owner = clean
            if (old == null || old == clean) return false
            generation++
            toClear = clearers.entries.map { it.key to it.value }
        }
        // 清场回调放锁外：回调里可能再读 SessionScope，
        // 拿着锁调会死锁/堵住别的线程 bind
        for ((name, clear) in toClear) {
            try {
                clear()
            } catch (e: Throwable) {
                AppLog.swallowed("会话清场", e)
                AppLog.log("会话清场", name + " 清场失败，已跳过")
            }
        }
        AppLog.log("会话", "已切换会话，单例状态清场 " +
            toClear.size + " 处")
        return true
    }

    /**
     * 持久化恢复的统一新鲜度+归属判定：保存时的归属
     * 必须与当前会话一致（当前还没 bind 时，只认保存
     * 时同样无归属的，带归属的一律不复活，防重启后
     * 串到别的对话），且没超过 [maxAgeMs]、时刻不
     * 在未来（时钟回拨不许让陈旧状态变新鲜）。
     */
    fun persistedFresh(savedOwner: String, savedAt: Long,
                       maxAgeMs: Long,
                       now: Long = System.currentTimeMillis()):
            Boolean {
        if (savedAt <= 0L || maxAgeMs < 0L) return false
        if (now - savedAt !in 0..maxAgeMs) return false
        val cur = currentOwner() ?: ""
        return savedOwner.trim() == cur
    }

    /** 状态快照：归属/代次/清场名单同一把锁内一次读齐，
     *  排查时不会读到切换一半的拼凑状态（归属是新对话、
     *  代次还是旧的）。归属只报有无+哈希，不报原文。 */
    data class Snapshot(val hasOwner: Boolean, val ownerHash: Int,
                        val generation: Long,
                        val clearers: List<String>)

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(owner != null, owner?.hashCode() ?: 0,
            generation, clearers.keys.toList())
    }

    /** 单测/排查复位：清归属与代次，不动已注册回调。 */
    fun resetForTest() = synchronized(lock) {
        owner = null
        generation = 0L
    }
}
