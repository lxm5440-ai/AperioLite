package com.xlm.aperiolite.voice

import android.content.Context
import com.xlm.aperiolite.core.AppLog

/**
 * 唤醒分数/误唤醒计数（2026-12-24 修复批4，借头部开源
 * 唤醒的计数闭环思路自研：openWakeWord/sherpa-onnx 都
 * 靠命中分与误触发数调阈值，不靠体感）。
 *
 * 记什么：事件类别、命中分（有才记）、差一点峰值、时间、
 * 累计次数。绝不记音频、识别正文、指令内容——脱敏到只
 * 剩数字，日志与存储都一样。离线 KWS（sherpa）只给关键
 * 词不给分数，离线命中分数记「无分」，不拿阈值冒充分数
 * 编数；在线确认的分数是 WakeWordMatcher.score 分级
 * （0.55 弱/0.80 强/0.95 连说/1.00 原字），声纹拦下记
 * 声纹相似度，差一点记 VAD 窗口峰值分（与命中分不同
 * 量尺，单独存不混桶）。
 *
 * 与已有计数的分工：Store 的 wake_offline_hits 等三计数
 * 与声纹三计数照旧（设置页已显示），本文件补的是分数
 * 分布与误唤醒分类（噪声误触发/听到说话不是唤醒词/
 * 识别故障/声纹拦下/差一点），设置页可见后置——先把
 * 计数存下来，[WakeStatsLogic.summary] 已备好一行文案，
 * 接界面时直接用，不动 MainActivity 巨型文件。
 */
enum class WakeEventKind(val label: String) {
    /** 离线模型命中唤醒词（无分数）。 */
    OFFLINE_HIT("离线命中"),
    /** 在线确认识别命中（带 WakeWordMatcher 分）。 */
    ONLINE_HIT("在线命中"),
    /** 进了确认识别，没人说话：噪声误触发。 */
    FALSE_NOISE("噪声误触发"),
    /** 进了确认识别，听到说话但不是唤醒词。 */
    FALSE_SPEECH("说话非唤醒词"),
    /** 识别器自身故障/连不上，不算误唤醒。 */
    FAULT("识别故障"),
    /** 离线命中被严格声纹拦下（疑似旁人/电视）。 */
    VOICEPRINT_BLOCKED("声纹拦下"),
    /** VAD 攒过分又散掉，没进确认识别（喊太轻/太远）。
     *  与待命通知同走 15 秒节流，计数是下限不是全量。 */
    NEAR_MISS("差一点触发")
}

/** 纯逻辑：分桶、折叠累计、摘要文案，可单测。 */
object WakeStatsLogic {

    /** 分数桶数：与 WakeWordMatcher 分级对齐。 */
    const val BUCKET_COUNT = 4

    /**
     * 分数落哪个桶：-1=无分（离线命中/声纹无档案/异常值），
     * 0=<0.55，1=0.55~0.79（弱命中），2=0.80~0.94（强命中），
     * 3=>=0.95（连说/原字）。负分与 NaN 一律无分，不编。
     */
    fun scoreBucket(score: Double?): Int = when {
        score == null || score.isNaN() || score < 0.0 -> -1
        score < 0.55 -> 0
        score < 0.80 -> 1
        score < 0.95 -> 2
        else -> 3
    }

    data class Snapshot(
        val counts: Map<WakeEventKind, Int> = emptyMap(),
        /** 四个分数桶的累计（下标见 [scoreBucket]）。 */
        val buckets: List<Int> = List(BUCKET_COUNT) { 0 },
        /** 无分事件累计（多为离线命中）。 */
        val unknownScore: Int = 0,
        val lastKind: String = "",
        /** 上次事件分数×100，-1=无分/还没记过。 */
        val lastScoreX100: Int = -1,
        val lastAtMs: Long = 0L,
        /** 差一点峰值（VAD 窗口分×100）：上次/历史最大。 */
        val nearMissLastPeakX100: Int = 0,
        val nearMissMaxPeakX100: Int = 0
    ) {
        fun count(kind: WakeEventKind): Int = counts[kind] ?: 0
        val hits: Int get() = count(WakeEventKind.OFFLINE_HIT) +
            count(WakeEventKind.ONLINE_HIT)
        /** 误唤醒：进了确认却不是唤醒词 + 声纹拦下。
         *  识别故障与差一点不算——前者是引擎问题，
         *  后者根本没唤醒。 */
        val falseWakes: Int get() =
            count(WakeEventKind.FALSE_NOISE) +
                count(WakeEventKind.FALSE_SPEECH) +
                count(WakeEventKind.VOICEPRINT_BLOCKED)
    }

    /** 一次事件折进累计。nearMissPeak 只对 NEAR_MISS 传
     *  VAD 峰值分；score 只对带分的事件传。 */
    fun fold(prev: Snapshot, kind: WakeEventKind,
             score: Double? = null, nowMs: Long,
             nearMissPeak: Double? = null): Snapshot {
        val bucket = scoreBucket(score)
        val peakX100 = if (kind == WakeEventKind.NEAR_MISS &&
            nearMissPeak != null && !nearMissPeak.isNaN() &&
            nearMissPeak > 0.0)
            (nearMissPeak * 100).toInt() else 0
        return prev.copy(
            counts = prev.counts +
                (kind to (prev.count(kind) + 1)),
            buckets = prev.buckets.mapIndexed { i, v ->
                if (i == bucket) v + 1 else v
            },
            unknownScore = prev.unknownScore +
                if (bucket < 0) 1 else 0,
            lastKind = kind.name,
            lastScoreX100 = if (bucket < 0) -1
                else (score!! * 100).toInt(),
            lastAtMs = nowMs,
            nearMissLastPeakX100 = if (peakX100 > 0) peakX100
                else prev.nearMissLastPeakX100,
            nearMissMaxPeakX100 = maxOf(
                prev.nearMissMaxPeakX100, peakX100))
    }

    /** 一行摘要（设置页后置接线直接用）：只报真数，
     *  没记过就明说没记过，不编百分比。 */
    fun summary(s: Snapshot): String {
        if (s.lastAtMs <= 0L) return "唤醒计数还没记过"
        val sb = StringBuilder()
        sb.append("已唤醒 ").append(s.hits).append(" 次")
        sb.append("（离线 ").append(s.count(
            WakeEventKind.OFFLINE_HIT))
            .append("/在线 ").append(s.count(
                WakeEventKind.ONLINE_HIT)).append("）")
        sb.append(" · 误唤醒 ").append(s.falseWakes).append(" 次")
        sb.append("（噪声 ").append(s.count(
            WakeEventKind.FALSE_NOISE))
            .append("/说话非唤醒 ").append(s.count(
                WakeEventKind.FALSE_SPEECH))
            .append("/声纹拦 ").append(s.count(
                WakeEventKind.VOICEPRINT_BLOCKED)).append("）")
        sb.append(" · 差一点 ").append(s.count(
            WakeEventKind.NEAR_MISS)).append(" 次")
        if (s.nearMissMaxPeakX100 > 0)
            sb.append("（峰值分 ").append(
                s.nearMissMaxPeakX100 / 100.0).append("）")
        sb.append(" · 识别故障 ").append(s.count(
            WakeEventKind.FAULT)).append(" 次")
        val scored = s.buckets.sum()
        if (scored > 0)
            sb.append(" · 命中分 弱/强/连说 ")
                .append(s.buckets[1]).append("/")
                .append(s.buckets[2]).append("/")
                .append(s.buckets[3])
        return sb.toString()
    }
}

/**
 * 存储：与 Store 同一个 SharedPreferences（"lite"），
 * 键 wake_stats_*，只存数字与类别名。待命线程与主线程
 * 都可能记（差一点在待命线程、误触发收尾在主线程），
 * 读-折-写整段加锁，防并发记账互相覆盖丢数。
 * 记账失败只留痕不抛——计数是辅助，绝不能拖垮唤醒。
 */
object WakeStatsStore {
    private const val PREFS = "lite"
    private val lock = Any()

    fun record(ctx: Context, kind: WakeEventKind,
               score: Double? = null,
               nearMissPeak: Double? = null) {
        runCatching {
            val next = synchronized(lock) {
                val sp = ctx.applicationContext
                    .getSharedPreferences(PREFS,
                        Context.MODE_PRIVATE)
                val folded = WakeStatsLogic.fold(
                    readLocked(sp), kind, score,
                    System.currentTimeMillis(), nearMissPeak)
                writeLocked(sp, folded)
                folded
            }
            // 日志只记类别+分数+累计，不记正文/音频
            AppLog.log("唤醒", kind.label +
                (if (next.lastScoreX100 >= 0)
                    " 分=" + next.lastScoreX100 / 100.0
                else "") +
                " 累计唤醒" + next.hits +
                " 误唤醒" + next.falseWakes)
        }.onFailure { AppLog.swallowed("WakeStats", it) }
    }

    fun snapshot(ctx: Context): WakeStatsLogic.Snapshot =
        synchronized(lock) {
            readLocked(ctx.applicationContext
                .getSharedPreferences(PREFS,
                    Context.MODE_PRIVATE))
        }

    private fun readLocked(
        sp: android.content.SharedPreferences
    ): WakeStatsLogic.Snapshot {
        val counts = WakeEventKind.entries.associateWith {
            sp.getInt("wake_stats_" + it.name.lowercase(), 0)
        }.filterValues { it > 0 }
        return WakeStatsLogic.Snapshot(
            counts = counts,
            buckets = List(WakeStatsLogic.BUCKET_COUNT) {
                sp.getInt("wake_stats_bucket_$it", 0)
            },
            unknownScore = sp.getInt(
                "wake_stats_unknown_score", 0),
            lastKind = sp.getString(
                "wake_stats_last_kind", "") ?: "",
            lastScoreX100 = sp.getInt(
                "wake_stats_last_score", -1),
            lastAtMs = sp.getLong("wake_stats_last_at", 0L),
            nearMissLastPeakX100 = sp.getInt(
                "wake_stats_near_last", 0),
            nearMissMaxPeakX100 = sp.getInt(
                "wake_stats_near_max", 0))
    }

    private fun writeLocked(
        sp: android.content.SharedPreferences,
        s: WakeStatsLogic.Snapshot
    ) {
        val e = sp.edit()
        for (kind in WakeEventKind.entries)
            e.putInt("wake_stats_" + kind.name.lowercase(),
                s.count(kind))
        s.buckets.forEachIndexed { i, v ->
            e.putInt("wake_stats_bucket_$i", v)
        }
        e.putInt("wake_stats_unknown_score", s.unknownScore)
            .putString("wake_stats_last_kind", s.lastKind)
            .putInt("wake_stats_last_score", s.lastScoreX100)
            .putLong("wake_stats_last_at", s.lastAtMs)
            .putInt("wake_stats_near_last",
                s.nearMissLastPeakX100)
            .putInt("wake_stats_near_max",
                s.nearMissMaxPeakX100)
            .apply()
    }
}
