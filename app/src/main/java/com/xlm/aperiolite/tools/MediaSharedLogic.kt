package com.xlm.aperiolite.tools

import com.xlm.aperiolite.core.SessionScope

/**
 * 修图/视频共用的纯逻辑边界（2026-12-23 瘦身攒批）：
 * 原先图片去水印与视频去水印各写一份几乎相同的文件名拆解
 * 和「刚附的媒体暂存」，只差扩展名正则、前缀词表和兜底名。
 * 现抽到这里一份实现，两边保留原入口（WatermarkLogic.
 * fileKeyword / VideoWatermarkLogic.fileKeyword /
 * AttachedImageHolder / AttachedVideoHolder）委托进来，
 * 调用方与单测不改名、行为等价：正则与前缀词表仍由各
 * 工具自己传，不把图片/视频的差异抹平。
 */
internal object MediaFileKeyword {
    /**
     * 从指令里拆文件名关键词：带扩展名才认（[fileNameRegex]
     * 决定认哪些扩展名，不猜）；命中的文件名再反复剥掉
     * 开头的指令词（[prefixes]，如「去掉海边.jpg」只留
     * 文件名）。剥离条件与原两份实现一致：剥完至少还剩
     * 5 个字符才剥，避免把短文件名剥坏。
     */
    fun extract(text: String, fileNameRegex: Regex,
                prefixes: List<String>): String {
        var name = fileNameRegex.find(text)?.value.orEmpty()
        var changed = true
        while (changed) {
            changed = false
            for (p in prefixes) {
                if (name.startsWith(p) &&
                    name.length > p.length + 4) {
                    name = name.removePrefix(p); changed = true
                }
            }
        }
        return name
    }
}

/**
 * 「刚附的媒体」一次性暂存：5 分钟新鲜期，取走即清，
 * 过期/没有返回 null，名字空白时用 [fallbackName] 兜底。
 * 图片（AttachedImageHolder）与视频（AttachedVideoHolder）
 * 各持一个实例，互不串扰；语义与原两份实现逐条一致
 * （同步、过期判定边界、消费后清空）。
 */
internal class FreshAttachmentHolder(
    private val fallbackName: String
) {
    @Volatile private var uri: String = ""
    @Volatile private var name: String = ""
    @Volatile private var at: Long = 0L

    init {
        // 切会话清场：上一对话附的图/视频不许被下一
        // 对话的改图工具误用（见 SessionScope）
        SessionScope.register(
            "FreshAttachment:" + fallbackName) { clear() }
    }

    @Synchronized
    fun set(newUri: String, newName: String,
            now: Long = System.currentTimeMillis()) {
        uri = newUri; name = newName; at = now
    }

    /** 只看有没有新鲜附件（触发判定用，不消费）。 */
    @Synchronized
    fun hasFresh(now: Long = System.currentTimeMillis()): Boolean =
        uri.isNotEmpty() && now - at in 0..FRESH_MS

    /** 取走附件（一次性）；过期/没有返回 null。 */
    @Synchronized
    fun consume(now: Long = System.currentTimeMillis()):
        Pair<String, String>? {
        val u = uri; val n = name; val t = at
        uri = ""; name = ""; at = 0L
        if (u.isEmpty() || now - t !in 0..FRESH_MS) return null
        return u to n.ifBlank { fallbackName }
    }

    @Synchronized
    fun clear() { uri = ""; name = ""; at = 0L }

    private companion object {
        const val FRESH_MS = 5 * 60_000L
    }
}
