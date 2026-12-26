package com.xlm.aperiolite.ui

/**
 * 工具回复只在上屏时拆开：存档文本不改（后续追问还要用真结果），
 * 模型的回答放正文，工具原始结果折叠。
 */
internal object ToolReplySplit {
    private const val DONE = "\n模型解读（未核实，以上真结果为准）：\n"
    private const val LIVE = "\n（模型解读中，未核实，以上真结果为准）"

    data class Parts(val body: String, val raw: String)

    /** 复制/朗读/引用用：只取模型回答，普通消息原样返回。 */
    fun answer(text: String): String = split(text)?.body ?: text

    /** 不是工具汇总回复返回 null，按原样显示。 */
    fun split(text: String): Parts? {
        val done = text.lastIndexOf(DONE)
        if (done >= 0) {
            return Parts(text.substring(done + DONE.length), text.substring(0, done).trimEnd())
        }
        if (text.endsWith(LIVE)) {
            return Parts("正在整理结果…", text.removeSuffix(LIVE).trimEnd())
        }
        return null
    }
}
