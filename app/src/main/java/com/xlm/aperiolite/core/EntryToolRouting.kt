package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.ModelCapabilities

/**
 * 各入口（助手面板/重新生成/通话）工具接线决策
 * （2026-12-24 融合缺口 D 路）：主聊天早有「纯聊天
 * 模型经选工具模型先选、队列真执行、账本回模型」
 * 的完整循环，三个入口却各缺一段——面板只有单件
 * 直达、重新生成/通话纯聊天时工具不下发。本文件
 * 只定「这轮工具从哪来」，不选工具、不执行：用不
 * 用、选哪个仍由模型决定（模型是主工具辅助），
 * 执行仍走 ToolPipeline 队列与三例外确认闸门。
 *
 * - [Mode.PICK_FIRST]：先问选工具模型（自动路由
 *   配对的 toolcall/绑定模型，或入口没有原生工具
 *   通道时说话模型自己当选工具模型），选了真执行、
 *   观察入账本再问下一步，选不用工具才说话答；
 * - [Mode.NATIVE_TOOLS]：说话模型自己带 tools
 *   （streamChat 原生 tool_calls 循环），不多发
 *   一次选工具请求；
 * - [Mode.TEXT_ONLY]：这轮不调工具且必须明说原因
 *   （带屏幕文字问答防外部内容带偏、纯聊天又没
 *   配选工具模型、本地模型），不假装能办。
 */
object EntryToolRouting {

    enum class Mode { PICK_FIRST, NATIVE_TOOLS, TEXT_ONLY }

    data class Decision(val mode: Mode, val reason: String)

    /**
     * @param screenBound 本轮带了外部屏幕文字（一键
     *   问屏幕/勾了带上当前屏幕/通话看屏）：屏幕是
     *   资料不是指令，这轮只答不调工具，防页面里的
     *   文字带偏去发送/删除；自由提问不带屏幕照常
     *   调工具。
     * @param hasAutoRoute AutoToolRouter.resolve 配对
     *   成功（纯聊天+toolcall 或用户绑定选工具）。
     * @param speakingToolsCap 说话模型工具能力标签
     *   （ModelCapabilities 的 yes/no/unknown…）。
     * @param entryHasNativeTools 入口有没有原生工具
     *   通道（重新生成/通话走 streamChat 有；助手
     *   面板走 OneShotChat 没有，靠选工具模型补）。
     * @param localModel 本地模型：没有工具通道，
     *   明说不假装（直达已在入口先办）。
     */
    fun decide(screenBound: Boolean,
               hasAutoRoute: Boolean,
               speakingToolsCap: String,
               entryHasNativeTools: Boolean,
               localModel: Boolean = false): Decision = when {
        screenBound -> Decision(Mode.TEXT_ONLY,
            "带了当前屏幕文字，这轮只根据屏幕回答、不调" +
                "工具，免得页面里的文字带偏操作；不带" +
                "屏幕自由问就能真调工具办。")
        localModel -> Decision(Mode.TEXT_ONLY,
            "本地模型没有工具通道，这轮只能回答、没" +
                "真执行；直达说法仍可办。")
        // 已配对自动路由：与主聊天同口径先选工具。
        // 绑定选工具时哪怕说话模型自己能调工具也照
        // 绑定走（用户明确选择），不擅自改回原生。
        hasAutoRoute -> Decision(Mode.PICK_FIRST,
            "自动工具路由已配对，先让选工具模型判断。")
        speakingToolsCap == ModelCapabilities.NO ->
            Decision(Mode.TEXT_ONLY,
                "当前是纯聊天模型、又没配选工具模型，" +
                    "这轮调不了工具、只能回答，没真" +
                    "执行；配一份 toolcall 选工具配置" +
                    "后自动配对就能办。")
        entryHasNativeTools -> Decision(Mode.NATIVE_TOOLS,
            "说话模型自己带工具。")
        else -> Decision(Mode.PICK_FIRST,
            "入口没有原生工具通道，说话模型自己先选" +
                "工具再回答。")
    }
}
