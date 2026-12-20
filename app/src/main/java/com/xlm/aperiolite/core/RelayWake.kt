package com.xlm.aperiolite.core

import java.security.MessageDigest

/**
 * 长连接唤醒（直通加速第二档）：ntfy.sh 公共主题免注册长连接。
 * 只发/收「有新指令/有回执」唤醒信号，不承载明文指令、不上密钥；
 * 指令与回执仍走现有加密中转队列。主题名由配对 secret 单向派生，
 * 不可猜、不可反推 secret；外人即使撞到主题也只能发假唤醒，
 * AP 收到只会去拉一次加密队列，无指令就空跑一轮，无害。
 */
object RelayWake {
    const val BASE = "https://ntfy.sh"
    const val KIND_COMMAND = "cmd"
    const val KIND_RECEIPT = "rcpt"

    /** 主题名：SHA-256(secret|ap2-wake-v1|kind) 前 32 位十六进制。 */
    fun topic(secret: String, kind: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$secret|ap2-wake-v1|$kind".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "ap2wake-" + hex.take(32)
    }

    fun subscribeUrl(secret: String, kind: String): String =
        "$BASE/${topic(secret, kind)}/json"

    fun publishUrl(secret: String, kind: String): String =
        "$BASE/${topic(secret, kind)}"

    /** 断线重连退避：2→4→8→16→32→60 秒封顶，成功清零。 */
    fun reconnectDelayMs(failStreak: Int): Long {
        if (failStreak <= 0) return 0L
        val shift = minOf(failStreak - 1, 5)
        return minOf(2_000L shl shift, 60_000L)
    }

    /**
     * 解析 ntfy /json 流的一行：event=message 才算真唤醒，
     * open/keepalive 只是保活不触发拉队列。解析失败返回 false，
     * 不让一行坏数据打断长连接。
     */
    fun isWakeLine(line: String): Boolean {
        val s = line.trim()
        if (!s.startsWith("{")) return false
        // 轻量判定，避免为一行流数据引入完整 JSON 解析开销；
        // ntfy 固定字段顺序不保证，故只认 event 字段值
        val m = Regex("\"event\"\\s*:\\s*\"([a-z_]+)\"").find(s)
            ?: return false
        return m.groupValues[1] == "message"
    }
}
