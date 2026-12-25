package com.xlm.aperiolite.voice

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.os.Bundle
import android.speech.SpeechRecognizer
import com.xlm.aperiolite.core.AppLog

/**
 * WakeService 的识别文本处理与待命通知投递辅助逻辑。
 * 将纯转换逻辑从生命周期控制类拆出，行为与候选优先级保持不变。
 */
internal object WakeServiceHelpers {
    /** 唤醒词判定：只认句首、原字一次算；同音字连说两遍才算。 */
    fun isWakeWord(heard: String): Boolean =
        WakeWordMatcher.isWakeWord(heard)

    /** 连着唤醒词一起说时去掉开头唤醒词，只留指令。 */
    fun stripWakePrefix(heard: String): String =
        WakeWordMatcher.stripWakePrefix(heard)

    fun heardCandidates(bundle: Bundle?): List<String> =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.filter { it.isNotBlank() } ?: emptyList()

    fun heardText(bundle: Bundle?): String =
        heardCandidates(bundle).firstOrNull()?.trim().orEmpty()

    /** 多候选优先取命中唤醒词的最长文本，避免唤醒与指令串错。 */
    fun bestHeardText(bundle: Bundle?): String =
        WakeWordMatcher.bestCandidate(heardCandidates(bundle))

    fun anyWake(bundle: Bundle?): Boolean =
        heardCandidates(bundle).any { isWakeWord(it) }

    fun updateStandbyNotice(service: Service, notificationId: Int, notice: Notification) {
        runCatching {
            service.getSystemService(NotificationManager::class.java)
                .notify(notificationId, notice)
        }.onFailure { AppLog.swallowed("WakeService", it) }
    }
}
