package com.xlm.aperiolite.voice

import android.content.Context
import android.media.AudioManager
import android.os.Handler

/**
 * 识别提示音静音管理（从 WakeService 抽出，职责单一）：
 * 系统识别开始/结束各响一声，环境声反复触发时就「叮叮叮」不停。
 * 识别期间把媒体流临时静音，结束后延时恢复（盖住结束提示音）。
 * 正在放歌/打电话/用户自己已静音时不动，不打断歌也不抢通话。
 * 静音标记落盘：识别中途进程被杀，下次启动服务会恢复，
 * 不会一直静音。注意只静音媒体流：提示音若走别的流
 * （如通知/通话流）这一招不生效，靠屏蔽期+误触发退避兜底。
 *
 * 只在主线程调用（mute/unmute/延时恢复都走主线程 Handler）。
 * [log] 只收结构化事件名+原因码，不含音频/正文。
 */
class WakeEarconMuteManager(
    private val appContext: Context,
    private val main: Handler,
    private val log: (event: String, detail: String) -> Unit = { _, _ -> }
) {
    private var muted = false
    private var volumeBefore = -1
    private val unmuteRunnable = Runnable { unmute() }

    fun mute() {
        main.removeCallbacks(unmuteRunnable)
        if (muted) return
        runCatching {
            val am = appContext.getSystemService(AudioManager::class.java)
            if (am.mode == AudioManager.MODE_IN_CALL ||
                am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                log("earcon_mute_skip", "reason=call_mode")
                return
            }
            if (am.isMusicActive ||
                am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                log("earcon_mute_skip", "reason=music_or_user_muted")
                return
            }
            volumeBefore = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            am.adjustStreamVolume(
                AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            // 没真静音上就不记标记，免得恢复时把用户自己的静音解掉
            if (!am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                log("earcon_mute_failed", "volumeBefore=$volumeBefore")
                volumeBefore = -1
                return
            }
            muted = true
            // commit 同步落盘（带时间和原音量）：apply 异步，刚静音
            // 就被杀标记可能没写上；时间用来判标记是否过期——
            // 很久以前的残留标记不许解掉用户后来自己设的静音
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("muted", true)
                .putLong("muted_at", System.currentTimeMillis())
                .putInt("volume_before", volumeBefore).commit()
            log("earcon_muted", "volumeBefore=$volumeBefore")
        }.onFailure {
            log("earcon_mute_failed", "error=${it.javaClass.simpleName}")
        }
    }

    /** 延时恢复（盖住结束提示音）；下一轮识别更早开始时
     *  [mute] 会取消这个延时，整轮保持静音不闪断。 */
    fun scheduleUnmute(delayMs: Long) {
        main.removeCallbacks(unmuteRunnable)
        main.postDelayed(unmuteRunnable, delayMs)
    }

    fun unmute() {
        main.removeCallbacks(unmuteRunnable)
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val persisted = prefs.getBoolean("muted", false)
        if (!muted && !persisted) return
        val wasOurs = muted
        muted = false
        // 只恢复自己改的：本进程静的直接恢复；跨进程残留标记
        // 只认 5 分钟内的（识别中途被杀重启），过期的多半是
        // 用户后来自己静的音，不许解掉。音量被用户改过也不动
        // （判定见 shouldRestoreMute）。
        val mutedAt = prefs.getLong("muted_at", 0L)
        val before = if (wasOurs) volumeBefore
            else prefs.getInt("volume_before", -1)
        val fresh = wasOurs ||
            (mutedAt > 0 &&
                System.currentTimeMillis() - mutedAt < FRESH_MS)
        runCatching {
            val am = appContext.getSystemService(AudioManager::class.java)
            val isMuted = am.isStreamMute(AudioManager.STREAM_MUSIC)
            val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (shouldRestoreMute(fresh, isMuted, before, curVol)) {
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_UNMUTE, 0)
                log("earcon_unmuted",
                    "volumeBefore=$before curVol=$curVol ours=$wasOurs")
            } else {
                // 静默失败留痕：分清是标记过期、已被解静音，
                // 还是音量被用户改过（不许误恢复用户静音）
                log("earcon_unmute_skip",
                    "reason=" + when {
                        !fresh -> "stale_mark"
                        !isMuted -> "not_muted"
                        else -> "volume_changed"
                    } + " volumeBefore=$before curVol=$curVol")
            }
        }.onFailure {
            log("earcon_unmute_failed", "error=${it.javaClass.simpleName}")
        }
        volumeBefore = -1
        // 清标记走 apply（本函数在主线程，commit 同步写盘
        // 卡界面）：万一落盘前被杀，残留标记有 5 分钟新鲜
        // 期+音量未被改动双重判定兜底，不会误解用户静音；
        // 静音时写标记仍 commit（那笔丢了会一直哑）
        prefs.edit().putBoolean("muted", false)
            .remove("muted_at").remove("volume_before").apply()
    }

    companion object {
        private const val PREFS = "wake_earcon"
        private const val FRESH_MS = 5 * 60_000L

        /**
         * 是否该解除静音（纯逻辑，可单测）。
         *
         * 关键：ADJUST_MUTE 后不少机型 getStreamVolume 直接返回 0
         * （静音即音量归零），旧判定只认 curVol==volumeBefore，
         * 于是永远解不了静音、媒体流一直哑。curVol==0 也是
         * 「我们静的音还没被动过」的形态，必须放行；
         * ADJUST_UNMUTE 会恢复系统记住的静音前音量。
         * 用户中途把音量改成别的非零值（curVol 既不是 0 也不是
         * volumeBefore）说明他接管了音量，不许误恢复。
         * volumeBefore<0 是旧标记没记音量，只认新鲜+仍静音。
         */
        fun shouldRestoreMute(
            fresh: Boolean,
            isMuted: Boolean,
            volumeBefore: Int,
            curVol: Int
        ): Boolean =
            fresh && isMuted &&
                (volumeBefore < 0 || curVol == 0 || curVol == volumeBefore)
    }
}
