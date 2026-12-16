package com.xlm.aperiolite.core

/**
 * Shell/命令执行超时常量表（秒，除注明毫秒外）。
 *
 * 以前各处散写魔法数字：根通道 15、Shizuku 20、截屏 15/7、
 * 验根 25/12、终端默认 15、下载 600、工作流命令 90，
 * 同一类命令在不同入口等多久没人说得清，调一处漏一处。
 * 现在统一从这里取，数值与原来一致（只收拢不改行为），
 * 以后调超时只改这一张表。
 */
object ShellTimeouts {
    /** 根通道单条命令（runRoot）。 */
    const val ROOT_CMD_SEC = 15L

    /** Shizuku 单条命令。 */
    const val SHIZUKU_CMD_SEC = 20L

    /** 二进制输出命令总预算（截屏 PNG/界面树，根+Shizuku 共用）。 */
    const val SHELL_BYTES_SEC = 20L

    /** 截屏默认预算。 */
    const val SCREENSHOT_SEC = 15L

    /** 通话中截屏预算（要快，宁可失败不卡通话）。 */
    const val CALL_SCREENSHOT_SEC = 7L

    /** 验根授权（可能弹 KernelSU 授权框，给用户点的时间）。 */
    const val ROOT_AUTH_SEC = 25L

    /** 后台静默恢复根授权（以前授权过，不该久等）。 */
    const val ROOT_RESTORE_SEC = 12L

    /** 杀进程后等它真退出的宽限。 */
    const val KILL_GRACE_SEC = 1L

    /** 命令结束后等输出读线程收尾（毫秒）。 */
    const val READER_JOIN_MS = 2_000L
    const val READER_JOIN_SHORT_MS = 1_500L
    const val READER_JOIN_TINY_MS = 1_000L
    const val READER_JOIN_ERR_MS = 500L

    /** 手机终端默认超时（用户可在设置里调 3~60 秒）。 */
    const val TERMINAL_DEFAULT_SEC = 15
    const val TERMINAL_MIN_SEC = 3
    const val TERMINAL_MAX_SEC = 60

    /** 终端下载类命令的超时下限（下载慢，不按普通命令掐）。 */
    const val TERMINAL_DOWNLOAD_MIN_SEC = 600

    /** 工作流单条命令（多步办事，给足时间）。 */
    const val WORKFLOW_CMD_SEC = 90L
}
