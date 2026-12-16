package com.xlm.aperiolite.core

import android.content.Context
import android.content.Intent
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 内部指令令牌：MainActivity 是 exported（桌面入口必须），别的
 * 应用/网页能显式拉起它并塞 wake_text/shortcut_id 等参数，
 * 以前会照单自动发送/执行（intent 注入，高危）。
 * 现在内部发送方（悬浮云朵/桌面小组件/唤醒服务/小组件输入窗）
 * 都带这个随机令牌，MainActivity 验对了才认指令参数；
 * 没令牌/令牌不对只打开界面、不执行，并明说已忽略。
 *
 * 令牌首次生成后存私有 prefs（独立文件，不进备份、不外传），
 * 长期不变：桌面小组件的 PendingIntent 是提前建好存在桌面
 * 启动器里的，令牌若每次启动换新，旧 PendingIntent 就全失效；
 * 持久令牌让小组件/通知的旧 PendingIntent 一直可用。
 * 别的进程读不到本应用私有 prefs，也读不出 PendingIntent
 * 里塞的 extras，拿不到令牌就伪造不了。
 */
object InternalIntent {
    const val EXTRA_TOKEN = "internal_token"
    private const val PREFS = "internal_intent"
    private const val KEY_TOKEN = "token"
    private val lock = Any()
    @Volatile private var cached: String? = null

    /** 取令牌，没有就生成并同步落盘（commit）：PendingIntent
     *  建好后进程立刻被杀，令牌也不能丢，否则小组件点开
     *  会被当外部注入拦掉。 */
    fun token(ctx: Context): String {
        cached?.let { return it }
        synchronized(lock) {
            cached?.let { return it }
            val sp = ctx.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var t = sp.getString(KEY_TOKEN, null).orEmpty()
            if (t.length < 32) {
                val bytes = ByteArray(32)
                SecureRandom().nextBytes(bytes)
                t = bytes.joinToString("") { "%02x".format(it) }
                // commit 同步写：apply 异步落盘前进程被杀会丢，
                // 已发出去的 PendingIntent 带的令牌就对不上了
                sp.edit().putString(KEY_TOKEN, t).commit()
            }
            cached = t
            return t
        }
    }

    /** 内部发送方给 Intent 带上令牌（原地改并返回，方便链式）。 */
    fun attach(ctx: Context, intent: Intent): Intent =
        intent.putExtra(EXTRA_TOKEN, token(ctx))

    /** 验令牌：常数时间比较，不给逐字猜的机会。 */
    fun isValid(ctx: Context, intent: Intent?): Boolean {
        val given = intent?.getStringExtra(EXTRA_TOKEN) ?: return false
        if (given.isEmpty()) return false
        return MessageDigest.isEqual(
            given.toByteArray(Charsets.UTF_8),
            token(ctx).toByteArray(Charsets.UTF_8))
    }
}
