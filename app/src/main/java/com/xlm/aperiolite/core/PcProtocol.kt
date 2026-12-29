package com.xlm.aperiolite.core

// 本文件由 tools/gen_pc_protocol.py 从 pc/protocol.json 生成，勿手改。
// 改 kind/参数/确认/协议常量先改 pc/protocol.json，再跑生成脚本；
// CI 的 tools/check_pc_protocol.py 校验本文件与 protocol.json 一致。
object PcProtocol {
    const val PROTOCOL_VERSION = 2
    const val LAN_PORT = 8765
    const val PAIR_CODE_LENGTH = 16
    const val PAIR_CODE_MIN = 6
    const val CLOUD_TEXT_MAX = 4000
    const val P2P_TEXT_MAX = 55000
    const val UDP_PAYLOAD_MAX = 60000
    const val COMMAND_EXPIRE_MS = 180000L
    const val REPLY_WAIT_MS = 120000L
    const val RESULT_MAX = 8000
    const val BATCH_MAX = 200
    const val LAN_AUTH_WINDOW_MS = 300000L
    const val LAN_AUTH_ITERATIONS = 120000
    const val FILE_GET_MAX = 200000

    // 电脑端要求 confirmed=true 的 kind（14 种）
    val CONFIRM_KINDS: Set<String> = setOf(
        "type-text", "key", "mouse", "kill-process", "shutdown", "restart",
        "lock", "sleep", "trash-file", "service-control", "delete-file",
        "ui-click", "ui-set-text", "plugin-run")

    // 只读 kind：疑问句问这些是正当查询，不拦（33 种）
    val READ_KINDS: Set<String> = setOf(
        "ping", "status", "capabilities", "help", "list", "file-get",
        "clipboard-get", "clipboard-image", "processes", "process-info",
        "window-list", "sysinfo", "disk", "battery", "network", "wifi",
        "net-ping", "uptime", "file-search", "file-hash", "dir-size",
        "recent-files", "services", "ui-tree", "ui-read", "browser-fetch",
        "voice-wake-status", "memory-get", "memory-list", "plugin-list",
        "model-config-export", "voice-call-status", "clash")

    // 内容型 kind：内容原样带入（13 种）
    val CONTENT_KINDS: Set<String> = setOf(
        "clipboard-set", "file-put", "notify", "type-text", "agent-chat",
        "agent-chat-confirm", "agent-chat-cancel", "ui-set-text",
        "browser-search", "voice-command", "memory-put",
        "model-config-import", "voice-speak")

    // 全部 kind（78 种）
    val ALL_KINDS: Set<String> = setOf(
        "ping", "batch", "status", "capabilities", "help", "list",
        "file-get", "open", "reveal", "clipboard-get", "clipboard-set",
        "clipboard-image", "processes", "process-info", "screenshot",
        "download", "file-put", "volume", "brightness", "media", "notify",
        "type-text", "key", "mouse", "window-list", "kill-process",
        "sysinfo", "disk", "battery", "network", "wifi", "net-ping",
        "uptime", "shutdown", "restart", "shutdown-cancel", "lock",
        "sleep", "file-search", "file-hash", "dir-size", "recent-files",
        "zip", "unzip", "mkdir", "rename", "copy-file", "trash-file",
        "services", "service-control", "delete-file", "wake", "agent-chat",
        "agent-chat-confirm", "agent-chat-cancel", "shell", "ui-tree",
        "ui-click", "ui-set-text", "ui-read", "browser-open",
        "browser-search", "browser-fetch", "voice-command",
        "voice-wake-status", "screenshot-translate", "memory-put",
        "memory-get", "memory-list", "plugin-list", "plugin-run",
        "model-config-export", "model-config-import", "voice-call-start",
        "voice-call-stop", "voice-call-status", "voice-speak", "clash")

    // kind -> text 参数形状（与电脑端 help 同源）
    val TEXT_SHAPES: Map<String, String> = mapOf(
        "ping" to "空",
        "batch" to "JSON数组[{kind,text,confirmed}]，件数不限（防失控顶200件），逐件回执",
        "status" to "空",
        "capabilities" to "空",
        "help" to "空",
        "list" to "目录（空=用户目录）",
        "file-get" to "文件路径（≤200KB，返回base64）",
        "open" to "文件/文件夹/网址/程序名",
        "reveal" to "文件/文件夹路径",
        "clipboard-get" to "空",
        "clipboard-set" to "文本（clear=清空）",
        "clipboard-image" to "空=取剪贴板图片 / 图片路径=设为剪贴板图片",
        "processes" to "空 / 关键词过滤",
        "process-info" to "进程名或PID",
        "screenshot" to "空",
        "download" to "http(s)网址",
        "file-put" to "文件名|base64（≤2MB）",
        "volume" to "空=查 / 0-100 / up / down / mute / unmute",
        "brightness" to "空=查 / 0-100",
        "media" to "play-pause / next / prev / stop",
        "notify" to "标题|内容",
        "type-text" to "文本（≤2000字）",
        "key" to "组合键，如 ctrl+c / alt+tab / win+d",
        "mouse" to "tap-rel x y [left|right|middle] / double-tap-rel x y / drag-rel x1 y1 x2 y2 / down-rel x y [left|right|middle] / up-rel [x y] [left|right|middle] / mouse-down [left|right|middle] / mouse-up [left|right|middle] / move-rel x y / move x y / click [left|right|middle] / move-click x y / scroll n",
        "window-list" to "空",
        "kill-process" to "进程名或PID",
        "sysinfo" to "空",
        "disk" to "空",
        "battery" to "空",
        "network" to "空",
        "wifi" to "空",
        "net-ping" to "主机或IP（可加|次数1-10）",
        "uptime" to "空",
        "shutdown" to "空",
        "restart" to "空",
        "shutdown-cancel" to "空",
        "lock" to "空",
        "sleep" to "空",
        "file-search" to "关键词 或 目录|关键词",
        "file-hash" to "路径（可加|md5/sha1/sha512，默认sha256）",
        "dir-size" to "目录（空=用户目录）",
        "recent-files" to "[目录][|天数]（默认用户目录/7天）",
        "zip" to "文件/文件夹路径",
        "unzip" to "zip文件路径",
        "mkdir" to "目录路径",
        "rename" to "旧路径|新路径",
        "copy-file" to "源路径|目标路径",
        "trash-file" to "文件/文件夹路径",
        "services" to "空 / 关键词",
        "service-control" to "start|服务名（或stop/restart）",
        "delete-file" to "文件路径",
        "wake" to "MAC地址（可加|广播地址）",
        "agent-chat" to "自然语言对话（由电脑端 AP 模型处理）",
        "agent-chat-confirm" to "手机一次性确认令牌（仅执行原操作）",
        "agent-chat-cancel" to "要停止的原手机对话 requestId",
        "shell" to "命令（危险词需确认）",
        "ui-tree" to "[窗口标题关键词]",
        "ui-click" to "元素名字或编号",
        "ui-set-text" to "元素名字|要填的文本",
        "ui-read" to "[元素名字]（空=读整个窗口文本）",
        "browser-open" to "网址",
        "browser-search" to "关键词",
        "browser-fetch" to "网址",
        "voice-command" to "小欧小欧+指令",
        "voice-wake-status" to "空",
        "screenshot-translate" to "空",
        "memory-put" to "qualifier|内容 或 memory|内容",
        "memory-get" to "空",
        "memory-list" to "空",
        "plugin-list" to "空",
        "plugin-run" to "插件名[|参数]",
        "model-config-export" to "空",
        "model-config-import" to "JSON（密钥不明文）",
        "voice-call-start" to "空",
        "voice-call-stop" to "空",
        "voice-call-status" to "空",
        "voice-speak" to "要朗读的文本",
        "clash" to "status/start/stop/update/test/proxy-on/proxy-off/update-core/help" )
}
