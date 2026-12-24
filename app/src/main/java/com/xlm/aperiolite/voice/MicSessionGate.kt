package com.xlm.aperiolite.voice

/**
 * 麦克风占用分工（纯逻辑可单测）：
 * - 待命低功耗监听：唤醒开关开着时 AudioRecord 本机听唤醒词，
 *   这是用户开的功能本身，麦克风指示在待命时亮是正常的，
 *   通知栏明示「待命低功耗听唤醒词」；
 * - 会话占用：底部窗/主界面听一句、生成、朗读、等确认期间，
 *   待命必须整段让开。旧版只给 15 秒暂停租约，生成/朗读/
 *   等确认超过 15 秒租约到期，待命自己回来和识别器/插话
 *   监听双开占麦（自己声音触发自己、识别忙、指示灯不灭）。
 *   现在按令牌持有：谁开会话谁持有，全部释放待命才回来；
 *   同令牌重复持有只续期不叠计数，释放别人的令牌不动自己。
 * - 插话监听：只在生成/朗读且识别器没在听时录音，录音期间
 *   待命同样让开（WakeService 里计数，旧线程迟到释放不清
 *   新一轮的让开标志）。
 */
internal class StandbyHoldOwners {
    private val owners = LinkedHashMap<Any, Long>()

    /** 持有/续期。返回是否第一个持有者。 */
    @Synchronized fun acquire(token: Any, now: Long): Boolean {
        val first = owners.isEmpty()
        owners[token] = now
        return first
    }

    /** 释放。返回释放后是否已无人持有（待命可以回来）。 */
    @Synchronized fun release(token: Any): Boolean {
        owners.remove(token)
        return owners.isEmpty()
    }

    @Synchronized fun isHeld(): Boolean = owners.isNotEmpty()

    @Synchronized fun count(): Int = owners.size

    @Synchronized fun contains(token: Any): Boolean =
        owners.containsKey(token)

    /**
     * 清掉太久没续期的持有（持有者已销毁却漏释放的残留）：
     * 返回清掉几个。正常会话靠结束路径释放，这里只是兜底，
     * 不让一次漏释放把待命永久关在门外、二次唤不醒。
     */
    @Synchronized fun pruneStale(now: Long, maxAgeMs: Long): Int {
        val stale = owners.entries
            .filter { now - it.value > maxAgeMs }
            .map { it.key }
        stale.forEach { owners.remove(it) }
        return stale.size
    }
}

/**
 * 听一句看门狗（纯逻辑可单测）：识别引擎偶尔不回结果也不
 * 报错（绑定卡死/服务被杀），旧版没有超时，listening 永远
 * 为真、麦克风一直占用、闲置收窗也被 listening 挡住。
 * 判定：整轮超过上限且一段时间没有任何活动（临时文字/
 * 开始说话/音量）才强制收尾；用户持续说话活动不断刷新，
 * 长句不被误砍。
 */
internal object MicListenWatchdogLogic {
    const val MAX_LISTEN_MS = 45_000L
    const val NO_ACTIVITY_MS = 12_000L

    fun shouldForceStop(startedAt: Long, lastActivityAt: Long,
                        now: Long): Boolean =
        startedAt > 0L && now - startedAt > MAX_LISTEN_MS &&
            now - maxOf(lastActivityAt, startedAt) > NO_ACTIVITY_MS
}

/**
 * 说完静默收尾时长（底部窗/通话/手动语音/助手面板统一，
 * 2026-12-24 入口统一）：旧值各入口不一致（底部窗
 * 650/400ms、应用内识别 900/600ms），说话中间停顿想
 * 一下就被截断，前半句先发给模型、后半句成新一轮。
 * 统一放宽到完整静默 1.2 秒/可能说完 0.8 秒：停顿想词
 * 不截断，说完多等这一截换整句完整。唤醒词确认轮只听
 * 「小欧小欧」保持 WakeService 自己的 800/500 快收尾，
 * 不在这里管。
 */
object SpeechSilence {
    const val COMPLETE_MS = 1_200L
    const val POSSIBLY_COMPLETE_MS = 800L
}
