package com.xlm.aperiolite.ui

/**
 * 屏幕共享会话的进程内状态。只保留最新一帧，不缓存历史屏幕内容。
 * 只有用户发送消息时，MainActivity 才会把最新帧附加给当前 AI 请求。
 */
object ScreenShareSession {
    @Volatile var active: Boolean = false
        internal set
    @Volatile var latestImageDataUri: String = ""
        internal set
    @Volatile var lastFrameAt: Long = 0L
        internal set

    internal fun clear() {
        active = false
        latestImageDataUri = ""
        lastFrameAt = 0L
    }
}
